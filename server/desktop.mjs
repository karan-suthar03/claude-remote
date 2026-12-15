/* ==============================================================
   Desktop: a screen of this computer on the phone, as H.264 video, with touch and keys
   sent back. Linux (wlroots compositors: desktop-linux.mjs) and Windows (desktop-windows.mjs).

   The phone either mirrors an existing display or gets a separate one of its own (sway's
   virtual outputs; the Virtual Display Driver on Windows), sized to it. Mirroring needs a
   display to exist; a computer without one only offers the separate display.

   Video is cut into access units and sent as binary WebSocket frames: byte 0 = 1, then the
   access unit (Annex B).

   Requests:
     { t:"desktop_info" }   -> { available, error, displays:[{id, name, width, height, primary}], separate }
         displays: what can be mirrored; separate: whether the phone can get its own display
     { t:"desktop_start", display?, width?, height?, scale?, fps?, kbps? }
                            -> { width, height, fps, display }, then binary video frames
         display: an id from displays (mirror; default the first), or "separate".
         width, height, scale: the separate display's size; for a mirror, the largest video
         the phone takes (the screen is scaled down to fit).
     { t:"desktop_stop" }   -> {}
     { t:"desktop_pointer", x, y, buttons }  no reply; x, y in video pixels; buttons: 1 left,
                            2 middle, 4 right, 8 wheel up, 16 wheel down
     { t:"desktop_key", keysym, down }        no reply; an X11 keysym
     { t:"desktop_text", text }               no reply; types the text
   Pushed: { t:"desktop_stopped", message } when the video ends on its own
   ============================================================== */
import { spawn } from 'node:child_process';
import { EventEmitter } from 'node:events';

const backend = process.platform === 'win32' ? await import('./desktop-windows.mjs')
  : process.platform === 'linux' ? await import('./desktop-linux.mjs') : null;

const FRAME_GAP_MS = 4;          // output pause that ends an access unit
const MAX_DIM = 3840;

const viewers = new Set();      // sockets receiving video
let stream = null;              // { proc, width, height, fps, display }

const even = n => Math.max(160, Math.min(MAX_DIM, Math.round(Number(n) / 2) * 2));

async function info() {
  if (!backend) return { available: false, error: 'The desktop needs Linux (wlroots) or Windows.' };
  return backend.info();
}

async function startStream(msg) {
  stopStream();
  const st = await info();
  if (!st.available) throw new Error(st.error);
  const fps = [15, 30, 60].includes(Number(msg.fps)) ? Number(msg.fps) : 30;
  const kbps = Math.max(500, Math.min(Number(msg.kbps) || 6000, 50_000));
  // Mirror by default; a separate display when asked, or when there's nothing to mirror.
  let display = msg.display === 'separate' || !st.displays?.length ? 'separate'
    : st.displays.find(d => d.id === msg.display)?.id ?? st.displays[0].id;
  if (display === 'separate' && !st.separate) throw new Error("This computer can't add a display for the phone.");
  const prepared = await backend.prepare({
    display, width: even(msg.width || 1920), height: even(msg.height || 1080), scale: msg.scale, fps, kbps,
  });

  // A process to run, or (Windows' SYSTEM broker) a stream already running.
  const proc = prepared.stream ? streamProcess(prepared.stream)
    : spawn(prepared.command, prepared.args, { env: prepared.env, stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true });
  const s = { proc, width: prepared.width, height: prepared.height, fps, display, error: '', msg };
  stream = s;

  // Cut the byte stream into access units: a frame is complete when the encoder pauses (it
  // writes each frame at once, and frames are tens of milliseconds apart).
  let pending = Buffer.alloc(0);
  let timer = null;
  const flush = () => {
    timer = null;
    if (!pending.length) return;
    const frame = Buffer.concat([Buffer.from([1]), pending]);
    pending = Buffer.alloc(0);
    for (const ws of viewers) if (ws.readyState === ws.OPEN && ws.bufferedAmount < 4 * 1024 * 1024) ws.send(frame, { binary: true });
  };
  proc.stdout.on('data', chunk => {
    pending = pending.length ? Buffer.concat([pending, chunk]) : chunk;
    clearTimeout(timer);
    timer = setTimeout(flush, FRAME_GAP_MS);
  });
  proc.stderr.on('data', d => { s.error = (s.error + d.toString()).slice(-4000); });
  proc.on('error', err => { s.error += err.message; });
  proc.on('exit', code => {
    clearTimeout(timer);
    if (stream !== s) return;
    stream = null;
    // Ended by itself while someone watches (the computer locked or unlocked, a display
    // changed): start again, a few times at most.
    restarts = restarts.filter(t => Date.now() - t < 30_000);
    if (viewers.size && restarts.length < 5) {
      restarts.push(Date.now());
      setTimeout(() => {
        if (stream || !viewers.size) return;
        startStream(s.msg).catch(err => {
          for (const ws of viewers) if (ws.readyState === ws.OPEN) ws.send(JSON.stringify({ t: 'desktop_stopped', message: err.message }));
          viewers.clear();
        });
      }, 500);
      return;
    }
    const message = code === 0 || code === null ? 'The desktop stream ended.' : `The desktop stream stopped: ${lastLine(s.error) || `exit ${code}`}`;
    console.error(`[desktop] ${message}`);
    for (const ws of viewers) if (ws.readyState === ws.OPEN) ws.send(JSON.stringify({ t: 'desktop_stopped', message }));
    viewers.clear();
    backend.idle();
  });
  return s;
}

let restarts = [];

/** A child-process look-alike over a stream (its data is the video). */
function streamProcess(sock) {
  const proc = new EventEmitter();
  proc.stdout = sock;
  proc.stderr = new EventEmitter();
  proc.kill = () => sock.destroy();
  let done = false;
  const end = () => { if (!done) { done = true; proc.emit('exit', 1); } };
  sock.on('close', end);
  sock.on('error', err => { proc.stderr.emit('data', Buffer.from(err.message)); end(); });
  return proc;
}

const lastLine = text => text.trim().split(/\r?\n/).filter(l => l && !/^\[libx264|^frame=|^\s/.test(l)).pop() ?? '';

function stopStream() {
  if (!stream) return;
  const s = stream;
  stream = null;
  try { s.proc.kill(process.platform === 'win32' ? undefined : 'SIGINT'); } catch { /* gone */ }
}

export async function handleDesktop(ws, msg) {
  switch (msg.t) {
    case 'desktop_info':
      return info();
    case 'desktop_start': {
      viewers.add(ws);
      // One stream for everyone watching: restarting it gives the newcomer a keyframe.
      try {
        const s = await startStream(msg);
        return { width: s.width, height: s.height, fps: s.fps, display: s.display };
      } catch (err) {
        viewers.delete(ws);
        throw err;
      }
    }
    case 'desktop_stop':
      dropDesktopViewer(ws);
      return {};
    case 'desktop_pointer':
      backend?.pointer(Number(msg.x) || 0, Number(msg.y) || 0, Number(msg.buttons) || 0);
      return {};
    case 'desktop_key':
      backend?.key(Number(msg.keysym) || 0, !!msg.down);
      return {};
    case 'desktop_text':
      backend?.text(String(msg.text ?? '').slice(0, 4096));
      return {};
    default:
      return undefined;
  }
}

/** A phone stopped watching (or went away): end the stream when nobody is left. */
export function dropDesktopViewer(ws) {
  if (!viewers.delete(ws) || viewers.size) return;
  stopStream();
  backend?.idle();
}

export function stopDesktop() {
  viewers.clear();
  stopStream();
  backend?.shutdown();
}
