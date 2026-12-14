/* ==============================================================
   Terminals: real shells on this computer, driven from the phone.

   Each terminal is a pseudo-terminal (node-pty) running the user's shell. It keeps
   running whether or not a phone is attached, like a tmux session: the bridge keeps
   the last SCROLLBACK_BYTES of output and replays them on attach, then streams live.
   Output is raw terminal bytes, sent base64 so escape sequences and UTF-8 split
   across chunks survive JSON.

   Requests (see index.mjs for the framing):
     { t:"terms" }                              -> { terms:[Term] }
     { t:"term_open", cols, rows, cwd? }        -> { term:Term }
     { t:"term_attach", term, cols?, rows? }    -> { term:Term, data } then live { t:"term_out", term, data }
                                                data: the recent output (base64) to replay
     { t:"term_input", term, data }             data: base64 bytes typed on the phone
     { t:"term_resize", term, cols, rows }
     { t:"term_detach", term }
     { t:"term_close", term }                   kills the shell
   Pushed: { t:"term_out", term, data }, { t:"term_exit", term, code }, { t:"terms_changed" } (to every phone)
   (term: a terminal's id; `id` is the request id, as for every request)
   Term: { id, title, cwd, shell, process, cols, rows, created, lastActive, alive, code }
         title: the window title the shell sets (often user@host: dir), else the shell's name
         process: the program in the foreground (e.g. "vim"), where the platform reports it
   ============================================================== */
import os from 'node:os';
import path from 'node:path';
import fs from 'node:fs';
import { randomUUID } from 'node:crypto';

const SCROLLBACK_BYTES = Number(process.env.TERM_SCROLLBACK_BYTES || 512 * 1024);
const MAX_TERMS = Number(process.env.MAX_TERMS || 20);
const FLUSH_MS = 8;                          // batch output into fewer frames
const EXITED_TTL_MS = 10 * 60_000;           // keep an exited terminal's output around this long
const MAX_INPUT = 64 * 1024;                 // base64 chars per input frame

let pty = null;
let ptyError = null;
try {
  pty = await import('@lydell/node-pty');
} catch (err) {
  ptyError = `Terminals aren't available on this computer: ${err.message}`;
}

const terms = new Map();   // id -> Term
let onListChanged = () => {};

/** Called with no arguments whenever terminals open, exit, close or retitle. */
export function setListChangedHandler(fn) { onListChanged = fn; }

function defaultShell() {
  if (process.platform === 'win32') {
    const pwsh = (process.env.PATH || '').split(';').map(d => path.join(d, 'pwsh.exe')).find(f => fs.existsSync(f));
    return { file: pwsh || 'powershell.exe', args: ['-NoLogo'] };
  }
  const file = process.env.SHELL || (fs.existsSync('/bin/bash') ? '/bin/bash' : '/bin/sh');
  return { file, args: ['-l'] };
}

const clampSize = (n, def, max) => Math.max(2, Math.min(Number(n) || def, max));

/** Window title from OSC 0/2 sequences in this chunk (the last one wins). */
function titleIn(text) {
  let title = null;
  const re = /\x1b\][02];([^\x07\x1b]*)(?:\x07|\x1b\\)/g;
  for (let m; (m = re.exec(text));) title = m[1];
  return title;
}

class Term {
  constructor({ cols, rows, cwd }) {
    const { file, args } = defaultShell();
    this.id = randomUUID().slice(0, 8);
    this.shell = path.basename(file).replace(/\.exe$/i, '');
    this.cwd = cwd && fs.existsSync(cwd) ? cwd : os.homedir();
    this.cols = clampSize(cols, 80, 500);
    this.rows = clampSize(rows, 24, 300);
    this.created = Date.now();
    this.lastActive = this.created;
    this.title = '';
    this.alive = true;
    this.code = null;
    this.chunks = [];          // recent output, newest last
    this.bytes = 0;
    this.watchers = new Set(); // sockets attached
    this.pending = [];         // output not yet flushed to watchers
    this.flushTimer = null;
    this.decoder = new TextDecoder('utf-8', { fatal: false });

    const env = { ...process.env, TERM: 'xterm-256color', COLORTERM: 'truecolor' };
    delete env.CLAUDECODE;
    this.proc = pty.spawn(file, args, {
      name: 'xterm-256color', cols: this.cols, rows: this.rows, cwd: this.cwd, env,
      ...(process.platform === 'win32' ? { useConpty: true } : { encoding: null }),
    });
    this.proc.onData(d => this.output(typeof d === 'string' ? Buffer.from(d, 'utf8') : Buffer.from(d)));
    this.proc.onExit(({ exitCode }) => this.exited(exitCode));
  }

  output(buf) {
    this.lastActive = Date.now();
    this.chunks.push(buf);
    this.bytes += buf.length;
    while (this.bytes > SCROLLBACK_BYTES && this.chunks.length > 1) this.bytes -= this.chunks.shift().length;
    const t = titleIn(this.decoder.decode(buf, { stream: true }));
    if (t !== null && t !== this.title) {
      this.title = t;
      onListChanged();
    }
    if (!this.watchers.size) return;
    this.pending.push(buf);
    this.flushTimer ??= setTimeout(() => this.flush(), FLUSH_MS);
  }

  flush() {
    this.flushTimer = null;
    if (!this.pending.length) return;
    const data = Buffer.concat(this.pending).toString('base64');
    this.pending = [];
    this.broadcast({ t: 'term_out', term: this.id, data });
  }

  broadcast(frame) {
    const text = JSON.stringify(frame);
    for (const ws of this.watchers) if (ws.readyState === ws.OPEN) ws.send(text);
  }

  exited(code) {
    if (!this.alive) return;
    this.flush();
    this.alive = false;
    this.code = code;
    this.lastActive = Date.now();
    this.broadcast({ t: 'term_exit', term: this.id, code });
    onListChanged();
    setTimeout(() => { if (terms.get(this.id) === this) terms.delete(this.id); onListChanged(); }, EXITED_TTL_MS).unref();
  }

  /** Recent output, starting at a line boundary when it was trimmed, so a replay starts cleanly. */
  replay() {
    const all = Buffer.concat(this.chunks);
    if (all.length < SCROLLBACK_BYTES) return all;
    const nl = all.indexOf(0x0a);
    return nl >= 0 && nl < 4096 ? all.subarray(nl + 1) : all;
  }

  resize(cols, rows) {
    cols = clampSize(cols, this.cols, 500);
    rows = clampSize(rows, this.rows, 300);
    if (!this.alive || (cols === this.cols && rows === this.rows)) return;
    this.cols = cols;
    this.rows = rows;
    try { this.proc.resize(cols, rows); } catch { /* exited meanwhile */ }
  }

  write(base64) {
    if (!this.alive || typeof base64 !== 'string' || base64.length > MAX_INPUT) return;
    this.lastActive = Date.now();
    const bytes = Buffer.from(base64, 'base64');
    // node-pty on Windows only takes strings; elsewhere pass the bytes through untouched.
    this.proc.write(process.platform === 'win32' ? bytes.toString('utf8') : bytes);
  }

  kill() {
    if (this.alive) {
      this.alive = false;   // so the exit that follows isn't announced a second time
      try { this.proc.kill(); } catch { /* gone */ }
    }
    clearTimeout(this.flushTimer);
    terms.delete(this.id);
    this.broadcast({ t: 'term_exit', term: this.id, code: this.code ?? -1 });
    onListChanged();
  }

  info() {
    let fg = null;
    try { fg = this.alive && process.platform !== 'win32' ? this.proc.process : null; } catch { /* gone */ }
    return {
      id: this.id, title: this.title || this.shell, cwd: this.cwd, shell: this.shell,
      process: fg && fg !== this.shell && !fg.endsWith('/' + this.shell) ? path.basename(fg) : null,
      cols: this.cols, rows: this.rows, created: this.created, lastActive: this.lastActive,
      alive: this.alive, code: this.code,
    };
  }
}

function need(id) {
  const t = terms.get(String(id ?? ''));
  if (!t) throw new Error('This terminal is no longer open');
  return t;
}

/** Handles a terminal request; returns the reply fields, or undefined if msg isn't one. */
export function handleTerminal(ws, msg) {
  switch (msg.t) {
    case 'terms':
      return { terms: [...terms.values()].sort((a, b) => a.created - b.created).map(t => t.info()), available: !!pty, error: ptyError };
    case 'term_open': {
      if (!pty) throw new Error(ptyError);
      if ([...terms.values()].filter(t => t.alive).length >= MAX_TERMS) throw new Error(`At most ${MAX_TERMS} terminals can be open`);
      const t = new Term({ cols: msg.cols, rows: msg.rows, cwd: msg.cwd ? String(msg.cwd) : null });
      terms.set(t.id, t);
      onListChanged();
      return { term: t.info() };
    }
    case 'term_attach': {
      const t = need(msg.term);
      t.flush();
      t.watchers.add(ws);
      if (msg.cols && msg.rows) t.resize(msg.cols, msg.rows);
      return { term: t.info(), data: t.replay().toString('base64') };
    }
    case 'term_input':
      need(msg.term).write(msg.data);
      return {};
    case 'term_resize':
      need(msg.term).resize(msg.cols, msg.rows);
      return {};
    case 'term_detach':
      terms.get(String(msg.term ?? ''))?.watchers.delete(ws);
      return {};
    case 'term_close':
      terms.get(String(msg.term ?? ''))?.kill();
      return {};
    default:
      return undefined;
  }
}

/** A socket went away: stop sending it output. */
export function dropWatcher(ws) {
  for (const t of terms.values()) t.watchers.delete(ws);
}

export function killAllTerminals() {
  for (const t of terms.values()) if (t.alive) try { t.proc.kill(); } catch { /* gone */ }
}

export const terminalCount = () => terms.size;
export const terminalsAvailable = !!pty;
