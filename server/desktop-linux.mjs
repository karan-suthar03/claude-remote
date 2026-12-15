/* Desktop backend for Linux with a wlroots compositor (sway, Hyprland, labwc, river...).
   See desktop.mjs for the protocol.

   Mirror: an existing output, captured as it is (scaled down to fit the phone).
   Separate (sway only): a virtual output of the phone's own (create_output), sized to it each
   time it starts watching and kept while sway runs, so windows left there stay put. It sits
   far from the other outputs, so the pointer can't wander onto it.

   Video: wf-recorder (wlr-screencopy) and libx264 for latency. Input: the bridge runs its
   own wayvnc on the shown output, on a private unix socket, and sends it VNC PointerEvent and
   KeyEvent messages; wayvnc injects them with the compositor's virtual pointer and keyboard. */
import { spawn, execFileSync } from 'node:child_process';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';

const FAR_X = 100_000;

const runtimeDir = () => process.env.XDG_RUNTIME_DIR || `/run/user/${process.getuid?.() ?? 1000}`;

function waylandDisplay() {
  if (process.env.WAYLAND_DISPLAY) return process.env.WAYLAND_DISPLAY;
  try {
    return fs.readdirSync(runtimeDir()).find(f => /^wayland-\d+$/.test(f)) ?? null;
  } catch {
    return null;
  }
}

function swaySocket() {
  if (process.env.SWAYSOCK) return process.env.SWAYSOCK;
  try {
    const f = fs.readdirSync(runtimeDir()).find(n => /^sway-ipc\..*\.sock$/.test(n));
    return f ? path.join(runtimeDir(), f) : null;
  } catch {
    return null;
  }
}

const which = bin => (process.env.PATH || '').split(':').some(d => d && fs.existsSync(path.join(d, bin)));

function env() {
  const e = { ...process.env, WAYLAND_DISPLAY: waylandDisplay() ?? '' };
  const sock = swaySocket();
  if (sock) e.SWAYSOCK = sock;
  return e;
}

/** sway's active outputs, or null when this isn't sway. */
function swayOutputs() {
  if (!swaySocket() || !which('swaymsg')) return null;
  try {
    return JSON.parse(execFileSync('swaymsg', ['-t', 'get_outputs', '-r'], { env: env(), timeout: 3000 }).toString())
      .filter(o => o.active);
  } catch {
    return null;
  }
}

const swaymsg = (...args) => execFileSync('swaymsg', ['-q', ...args], { env: env(), timeout: 3000 });

/* The phone's own output, remembered in the runtime dir: it resets with the compositor
   (on logout or reboot), as the output itself does. */
const stateFile = () => path.join(runtimeDir(), 'claude-remote-desktop.json');

function savedPhoneOutput() {
  try { return JSON.parse(fs.readFileSync(stateFile(), 'utf8')).output; } catch { return null; }
}

function phoneOutput() {
  const outputs = swayOutputs() ?? [];
  const existing = outputs.find(o => o.name === savedPhoneOutput());
  if (existing) return existing;
  const before = new Set(outputs.map(o => o.name));
  swaymsg('create_output');
  const added = swayOutputs()?.find(o => !before.has(o.name));
  if (!added) throw new Error("Couldn't add a display for the phone.");
  fs.writeFileSync(stateFile(), JSON.stringify({ output: added.name }));
  return added;
}

export async function info() {
  if (!waylandDisplay()) return { available: false, error: 'No Wayland desktop is running on this computer.' };
  if (!which('wf-recorder')) return { available: false, error: 'Install wf-recorder to show the desktop.' };
  if (!which('wayvnc')) return { available: false, error: 'Install wayvnc for touch and keys on the desktop.' };
  const outputs = swayOutputs();
  const phone = savedPhoneOutput();
  const displays = outputs
    ? outputs.filter(o => o.name !== phone).map((o, i) => ({
      id: o.name,
      name: [o.make, o.model].filter(m => m && m !== 'Unknown' && m !== 'headless').join(' ') || o.name,
      width: o.current_mode.width,
      height: o.current_mode.height,
      primary: i === 0,
    }))
    : [{ id: process.env.DESKTOP_OUTPUT ?? '', name: process.env.DESKTOP_OUTPUT || 'Screen', width: null, height: null, primary: true }];
  return { available: true, error: null, displays, separate: !!outputs };
}

/* ---------------------------------------------------------------
   Video
   --------------------------------------------------------------- */
let shown = null;   // { output, scaleX, scaleY }: video pixels -> output pixels

/**
 * Gets [display] ready to stream and returns the capture command. display: an output name to
 * mirror, or "separate" for the phone's own. width/height: the phone's wish (separate) or the
 * largest video it takes (mirror).
 */
export async function prepare({ display, width, height, scale, fps, kbps }) {
  const outputs = swayOutputs();
  let output;
  let video;
  const filters = [];
  if (display === 'separate') {
    if (!outputs) throw new Error('A separate display needs sway.');
    output = phoneOutput().name;
    const sc = Math.max(0.5, Math.min(Number(scale) || 1, 4));
    try {
      swaymsg('output', output, 'mode', `${width}x${height}@${fps}Hz`, 'scale', String(sc), 'position', String(FAR_X), '0');
    } catch (err) {
      throw new Error(`Couldn't size the phone's display to ${width}x${height}: ${err.message}`);
    }
    video = { width, height };
    shown = { output, scaleX: 1, scaleY: 1 };
  } else {
    const out = outputs?.find(o => o.name === display) ?? outputs?.find(o => o.name !== savedPhoneOutput()) ?? null;
    output = out?.name ?? (display || process.env.DESKTOP_OUTPUT || null);
    const sw = out?.current_mode?.width ?? width, sh = out?.current_mode?.height ?? height;
    video = fitInside(sw, sh, width, height);
    if (video.width !== sw || video.height !== sh) filters.push(`scale=${video.width}:${video.height}`);
    shown = { output, scaleX: sw / video.width, scaleY: sh / video.height };
  }
  startInput(output);
  const args = ['-y', '--no-dmabuf', '-c', 'libx264', '-m', 'h264', '-x', 'yuv420p', '-r', String(fps),
    '-p', 'preset=ultrafast', '-p', 'tune=zerolatency', '-p', `g=${fps * 2}`,
    '-p', 'crf=23', '-p', `maxrate=${kbps}k`, '-p', `bufsize=${Math.round(kbps / 2)}k`,
    // pipe:1, not /dev/stdout: Node's stdio is a socket, which can't be opened by path.
    '-f', 'pipe:1'];
  if (filters.length) args.unshift('-F', filters.join(','));
  if (output) args.unshift('-o', output);
  return { command: 'wf-recorder', args, env: env(), ...video };
}

/** [w]x[h] scaled down (never up) to fit inside [maxW]x[maxH], even dimensions. */
export function fitInside(w, h, maxW, maxH) {
  const f = Math.min(1, maxW / w, maxH / h);
  return { width: Math.max(2, Math.round((w * f) / 2) * 2), height: Math.max(2, Math.round((h * f) / 2) * 2) };
}

export function idle() {}

export function shutdown() {
  stopInput();
}

/* ---------------------------------------------------------------
   Input: our own wayvnc on the shown output, on a unix socket only this user can reach
   (RFB 3.8, no authentication)
   --------------------------------------------------------------- */
let vncServer = null;   // { proc, output, socket }
let vnc = null;         // { sock, ready, queue }

function startInput(output) {
  if (vncServer && vncServer.output === output && vncServer.proc.exitCode === null) return;
  stopInput();
  const socket = path.join(runtimeDir(), 'claude-remote-vnc.sock');
  try { fs.unlinkSync(socket); } catch { /* not there */ }
  const args = ['-C', '/dev/null', '-u', '-f', '1', '-S', path.join(runtimeDir(), 'claude-remote-wayvncctl')];
  if (output) args.push('-o', output);
  args.push(socket);
  const proc = spawn('wayvnc', args, { env: env(), stdio: ['ignore', 'ignore', 'pipe'] });
  proc.stderr.on('data', d => console.error(`[desktop] wayvnc: ${d.toString().trim()}`));
  vncServer = { proc, output, socket };
}

function stopInput() {
  vnc?.sock.destroy();
  vnc = null;
  if (!vncServer) return;
  try { vncServer.proc.kill(); } catch { /* gone */ }
  vncServer = null;
}

function vncSocket() {
  if (vnc) return vnc;
  const v = { sock: null, ready: false, queue: [] };
  vnc = v;
  const sock = net.connect(vncServer?.socket ?? path.join(runtimeDir(), 'claude-remote-vnc.sock'));
  v.sock = sock;
  sock.setNoDelay(true);
  let buf = Buffer.alloc(0);
  let stage = 'version';
  const fail = msg => {
    console.error(`[desktop] ${msg}`);
    sock.destroy();
  };
  sock.on('data', d => {
    buf = Buffer.concat([buf, d]);
    for (;;) {
      if (stage === 'version') {
        if (buf.length < 12) return;
        buf = buf.subarray(12);
        sock.write('RFB 003.008\n');
        stage = 'security';
      } else if (stage === 'security') {
        if (buf.length < 1 || buf.length < 1 + buf[0]) return;
        const types = [...buf.subarray(1, 1 + buf[0])];
        buf = buf.subarray(1 + buf[0]);
        if (!types.includes(1)) return fail('wayvnc asks for a password; the bridge runs it without one, on a private socket.');
        sock.write(Buffer.from([1]));
        stage = 'result';
      } else if (stage === 'result') {
        if (buf.length < 4) return;
        if (buf.readUInt32BE(0) !== 0) return fail('wayvnc refused the connection.');
        buf = buf.subarray(4);
        sock.write(Buffer.from([1]));   // ClientInit: shared
        stage = 'init';
      } else if (stage === 'init') {
        if (buf.length < 24) return;
        const nameLen = buf.readUInt32BE(20);
        if (buf.length < 24 + nameLen) return;
        buf = buf.subarray(24 + nameLen);
        stage = 'open';
        v.ready = true;
        for (const m of v.queue) sock.write(m);
        v.queue = [];
      } else {
        buf = Buffer.alloc(0);   // we never ask for screen updates; ignore anything else
        return;
      }
    }
  });
  sock.on('error', err => console.error(`[desktop] input: ${err.message}`));
  sock.on('close', () => { if (vnc === v) vnc = null; });
  return v;
}

function sendVnc(msg) {
  const v = vncSocket();
  if (v.ready) v.sock.write(msg);
  else if (v.queue.length < 256) v.queue.push(msg);
}

export function pointer(x, y, buttons) {
  const m = Buffer.alloc(6);
  m[0] = 5;
  m[1] = buttons & 0xff;
  m.writeUInt16BE(Math.max(0, Math.min(65535, Math.round(x * (shown?.scaleX ?? 1)))), 2);
  m.writeUInt16BE(Math.max(0, Math.min(65535, Math.round(y * (shown?.scaleY ?? 1)))), 4);
  sendVnc(m);
}

export function key(keysym, down) {
  const m = Buffer.alloc(8);
  m[0] = 4;
  m[1] = down ? 1 : 0;
  m.writeUInt32BE(keysym >>> 0, 4);
  sendVnc(m);
}

/** X11 keysym for a character: Latin-1 maps directly, the rest use Unicode keysyms. */
const keysymOf = cp => cp === 10 || cp === 13 ? 0xff0d : cp < 0x100 ? cp : 0x01000000 + cp;

export function text(s) {
  for (const ch of s) {
    const ks = keysymOf(ch.codePointAt(0));
    key(ks, true);
    key(ks, false);
  }
}
