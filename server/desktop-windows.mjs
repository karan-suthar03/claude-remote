/* Desktop backend for Windows. See desktop.mjs for the protocol.

   Mirror: an existing monitor. Separate: a virtual monitor from the Virtual Display Driver
   (VirtualDrivers/Virtual-Display-Driver, installed by install.ps1), added while the phone
   watches and removed a while after it leaves, so no unseen monitor keeps catching windows.

   Video: ffmpeg's ddagrab (Desktop Duplication), the GPU's H.264 encoder when there is one
   (NVENC, Quick Sync, AMF), else x264. Input, displays and modes: desktop-win-helper.ps1,
   kept running.

   Locked computer: only SYSTEM processes in the user's session can capture and type into the
   lock screen. When the SYSTEM broker is installed (desktop-win-broker.ps1, a startup task),
   ffmpeg and the helper run through it; else they run as the user and the lock screen shows
   nothing. */
import { spawn, execFile } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import readline from 'node:readline';
import { fileURLToPath } from 'node:url';
import { fitInside } from './desktop-linux.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const VDD_DIR = 'C:\\VirtualDisplayDriver';
const SEPARATE_TTL_MS = 2 * 60_000;   // keep the phone's monitor this long after it leaves
const BROKER = '\\\\.\\pipe\\claude-remote-desktop';

/** A connection to the broker with [request] sent, or null when there's no broker. */
function broker(request) {
  return new Promise(resolve => {
    const sock = net.connect(BROKER);
    sock.once('connect', () => { sock.write(JSON.stringify(request) + '\n'); resolve(sock); });
    sock.once('error', () => resolve(null));
  });
}

/** Everything the broker sends back for [request], as text. */
async function brokerText(request) {
  const sock = await broker(request);
  if (!sock) return null;
  return new Promise(resolve => {
    let out = '';
    sock.on('data', d => { out += d; });
    sock.on('close', () => resolve(out));
    sock.on('error', () => resolve(out));
  });
}

function ffmpegPath() {
  const candidates = [process.env.FFMPEG, path.join(here, 'ffmpeg', 'ffmpeg.exe'), path.join(here, '..', 'ffmpeg', 'ffmpeg.exe')];
  return candidates.find(p => p && fs.existsSync(p))
    ?? (process.env.PATH || '').split(';').map(d => path.join(d, 'ffmpeg.exe')).find(p => fs.existsSync(p)) ?? null;
}

/* ---------------------------------------------------------------
   The helper: JSON lines in and out
   --------------------------------------------------------------- */
let helper = null;   // { write, waiting, alive, close }

async function startHelper() {
  if (helper?.alive) return helper;
  const h = { waiting: [], alive: true };
  const gone = () => {
    h.alive = false;
    for (const w of h.waiting) w.reject(new Error('The desktop helper stopped.'));
    h.waiting = [];
  };
  const sock = await broker({ op: 'helper' });
  let lines;
  if (sock) {
    h.write = s => sock.write(s);
    h.close = () => sock.destroy();
    lines = sock;
    sock.on('close', gone);
    sock.on('error', gone);
  } else {
    const proc = spawn('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', path.join(here, 'desktop-win-helper.ps1')],
      { stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true });
    h.write = s => proc.stdin.write(s);
    h.close = () => proc.kill();
    lines = proc.stdout;
    proc.stderr.on('data', d => console.error(`[desktop] helper: ${d.toString().trim()}`));
    proc.on('exit', gone);
  }
  readline.createInterface({ input: lines }).on('line', line => {
    const w = h.waiting.shift();
    if (!w) return;
    try { w.resolve(JSON.parse(line)); } catch (err) { w.reject(err); }
  });
  helper = h;
  return h;
}

/** Sends a request the helper answers. */
async function ask(msg, timeoutMs = 15_000) {
  const h = await startHelper();
  return new Promise((resolve, reject) => {
    const w = { resolve, reject };
    h.waiting.push(w);
    h.write(JSON.stringify(msg) + '\n');
    setTimeout(() => {
      const i = h.waiting.indexOf(w);
      if (i >= 0) { h.waiting.splice(i, 1); reject(new Error('The desktop helper took too long.')); }
    }, timeoutMs);
  }).then(r => { if (r.error) throw new Error(r.error); return r; });
}

/** Sends input (no reply). */
const tell = msg => {
  if (helper?.alive) helper.write(JSON.stringify(msg) + '\n');
  else startHelper().then(h => h.write(JSON.stringify(msg) + '\n')).catch(() => {});
};

const vddInstalled = () => fs.existsSync(path.join(VDD_DIR, 'vdd_settings.xml'));

export async function info() {
  if (!ffmpegPath()) return { available: false, error: 'ffmpeg is missing: run the installer again.' };
  let all;
  try {
    all = (await ask({ op: 'displays' })).displays;
  } catch (err) {
    return { available: false, error: `Couldn't read the displays: ${err.message}` };
  }
  // The virtual monitor on the desktop with nobody using it (left over): take it off.
  if (!separateActive && all.some(d => d.virtual)) {
    virtualDevice = all.find(d => d.virtual).device;
    detach();
  }
  const displays = all.filter(d => !d.virtual).map(d => ({
    id: d.device, name: d.name || d.device, width: d.width, height: d.height, primary: d.primary,
  })).sort((a, b) => b.primary - a.primary);
  return { available: true, error: null, displays, separate: vddInstalled() };
}

/* ---------------------------------------------------------------
   Separate display (Virtual Display Driver)
   The driver keeps one monitor; the bridge attaches it to the desktop while the phone uses
   it and detaches it after. (Changing the driver's monitor count to 0 crashes it.)
   --------------------------------------------------------------- */
let separateActive = false;
let removeTimer = null;
let virtualDevice = null;

/** The sizes the driver offers (its settings file), closest to [w]x[h] first. */
function closestResolution(w, h) {
  let xml = '';
  try { xml = fs.readFileSync(path.join(VDD_DIR, 'vdd_settings.xml'), 'utf8'); } catch { /* defaults */ }
  const sizes = [...xml.matchAll(/<width>(\d+)<\/width>\s*<height>(\d+)<\/height>/g)].map(m => ({ width: +m[1], height: +m[2] }));
  if (!sizes.length) return { width: 1920, height: 1080 };
  const aspect = w / h;
  return sizes.sort((a, b) => (Math.abs(a.width / a.height - aspect) - Math.abs(b.width / b.height - aspect)) * 10
    + (Math.abs(a.width - w) - Math.abs(b.width - w)) / 1000)[0];
}

async function virtualDisplay(w, h, hz) {
  clearTimeout(removeTimer);
  const v = await ask({ op: 'virtual' });
  if (!v.device) throw new Error('The Virtual Display Driver has no monitor: run the installer again.');
  virtualDevice = v.device;
  const size = closestResolution(w, h);
  await ask({ op: 'attach', device: v.device, width: size.width, height: size.height, hz });
  separateActive = true;
  for (let i = 0; i < 20; i++) {
    const d = (await ask({ op: 'displays' })).displays.find(x => x.device === v.device);
    if (d) return d;
    await new Promise(r => setTimeout(r, 250));
  }
  throw new Error("The virtual display didn't come up.");
}

function detach() {
  separateActive = false;
  if (virtualDevice) ask({ op: 'detach', device: virtualDevice }).catch(() => {});
}

export function idle() {
  if (!separateActive) return;
  clearTimeout(removeTimer);
  removeTimer = setTimeout(detach, SEPARATE_TTL_MS);
}

export function shutdown() {
  clearTimeout(removeTimer);
  if (separateActive) detach();
  setTimeout(() => helper?.close(), 500);
}

/* ---------------------------------------------------------------
   Video
   --------------------------------------------------------------- */
const run = (file, args, timeout = 15_000) => new Promise(resolve => {
  execFile(file, args, { timeout, windowsHide: true }, (err, stdout, stderr) => resolve({ ok: !err, out: `${stdout}${stderr}` }));
});

/** ddagrab picks a monitor by DXGI adapter and output index: the helper knows which is which. */
async function ddagrabIndex(d) {
  const { outputs } = await ask({ op: 'outputs' });
  const found = outputs.find(o => o.device === d.device);
  if (!found) throw new Error(`Couldn't capture ${d.name || d.device}.`);
  return found;
}

/** The first H.264 encoder that works here, GPU first. */
let encoder = null;
async function pickEncoder(ffmpeg) {
  if (encoder) return encoder;
  for (const name of ['h264_nvenc', 'h264_qsv', 'h264_amf', 'libx264']) {
    const viaBroker = await brokerText({ op: 'encoder', encoder: name });
    const ok = viaBroker !== null ? viaBroker.trim() === 'ok'
      : (await run(ffmpeg, ['-hide_banner', '-v', 'error', '-f', 'lavfi', '-i', 'color=s=640x360:d=0.2', '-frames:v', '2', '-c:v', name, '-f', 'null', '-'])).ok;
    if (ok) return (encoder = name);
  }
  return (encoder = 'libx264');
}

function encoderArgs(name, fps, kbps) {
  const rate = ['-b:v', `${kbps}k`, '-maxrate', `${kbps}k`, '-bufsize', `${Math.round(kbps / 2)}k`, '-g', String(fps * 2), '-bf', '0'];
  switch (name) {
    case 'h264_nvenc': return ['-c:v', name, '-preset', 'p1', '-tune', 'ull', '-zerolatency', '1', '-rc', 'cbr', '-profile:v', 'high', ...rate];
    case 'h264_qsv': return ['-c:v', name, '-preset', 'veryfast', '-low_power', '0', ...rate];
    case 'h264_amf': return ['-c:v', name, '-usage', 'ultralowlatency', '-quality', 'speed', ...rate];
    default: return ['-c:v', 'libx264', '-preset', 'ultrafast', '-tune', 'zerolatency', ...rate];
  }
}

let shown = null;   // { x, y, scaleX, scaleY }: video pixels -> virtual-desktop pixels

export async function prepare({ display, width, height, fps, kbps }) {
  const ffmpeg = ffmpegPath();
  let d;
  if (display === 'separate') {
    if (!vddInstalled()) throw new Error('The Virtual Display Driver isn\'t installed: run the installer again.');
    d = await virtualDisplay(width, height, 60);
  } else {
    d = (await ask({ op: 'displays' })).displays.find(x => x.device === display);
    if (!d) throw new Error('That display is gone.');
  }
  const [{ adapter, output }, enc, { desktop }] = await Promise.all([ddagrabIndex(d), pickEncoder(ffmpeg), ask({ op: 'desk' })]);
  const video = fitInside(d.width, d.height, display === 'separate' ? d.width : width, display === 'separate' ? d.height : height);
  shown = { x: d.x, y: d.y, scaleX: d.width / video.width, scaleY: d.height / video.height };
  const scaled = video.width !== d.width || video.height !== d.height;
  // Through the SYSTEM broker when it's installed (works on the lock screen too).
  const sock = await broker({ op: 'video', adapter, output, fps, kbps, encoder: enc, desktop: String(desktop).toLowerCase(), ...(scaled ? video : {}) });
  if (sock) return { stream: sock, ...video };
  const scale = scaled ? `,scale=${video.width}:${video.height}` : '';
  const args = ['-hide_banner', '-v', 'error', '-fflags', 'nobuffer',
    '-init_hw_device', `d3d11va=d:${adapter}`, '-filter_hw_device', 'd',
    '-f', 'lavfi', '-i', `ddagrab=output_idx=${output}:framerate=${fps}:draw_mouse=1`,
    '-vf', `hwdownload,format=bgra${scale},format=yuv420p`,
    ...encoderArgs(enc, fps, kbps),
    '-flush_packets', '1', '-f', 'h264', 'pipe:1'];
  return { command: ffmpeg, args, env: process.env, ...video };
}

/* ---------------------------------------------------------------
   Input
   --------------------------------------------------------------- */
export function pointer(x, y, buttons) {
  if (!shown) return;
  tell({ op: 'pointer', x: Math.round(shown.x + x * shown.scaleX), y: Math.round(shown.y + y * shown.scaleY), buttons });
}

export function key(keysym, down) {
  tell({ op: 'key', keysym, down });
}

export function text(s) {
  if (s) tell({ op: 'text', text: s });
}
