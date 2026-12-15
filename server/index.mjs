/* ==============================================================
   Claude Remote bridge: lets a phone drive Claude Code on this computer.

   Claude Code runs through the Claude Agent SDK on this computer's own Claude
   Code login. Each session is one long-lived Claude Code process in streaming
   input mode; it keeps running (background tasks, subagents and all) whether or
   not a phone is connected. Phones attach to a session to get a snapshot of the
   chat so far and then its live events.

   Requests (phone -> bridge) carry an `id`; the reply has the same t and id:
     { t:"info" }                         -> { name, platform, home, sep }
     { t:"roots" }                        -> { roots:[{name, path}] }        drives / filesystem roots
     { t:"ls", path }                     -> { path, parent, dirs:[{name, path}] }
     { t:"sessions", cwd? }               -> { open:[Session], closed:[Session] }
                                          cwd: only that folder's sessions (closed up to FOLDER_LIMIT,
                                          else CLOSED_LIMIT across all folders, symlinked project
                                          directories included: see linked-projects.mjs)
     { t:"open", cwd } | { t:"open", resume, cwd? }
                                          -> { key }                          an open session's handle
     { t:"attach", key }                  -> { session:Session, items:[Item], start } then live { t:"ev", key, e }
                                          items: the latest SNAPSHOT_ITEMS; start: index of items[0]
     { t:"history", key, before, limit? } -> { items:[Item], start }      earlier items (indexes < before)
     { t:"image", key, ref }              -> { mediaType, data }           an image left out of a snapshot
     { t:"detach", key }
     { t:"send", key, text, images?:[{mediaType, data}], model?, effort? }
                                          images: base64 JPEG/PNG/GIF/WebP attached from the phone
     { t:"interrupt", key }
     { t:"background", key, toolUseId? } -> { ok }   like Ctrl+B: running Bash commands and subagents
                                          (or just the one toolUseId started) move to the background;
                                          ok false when nothing was running in the foreground
     { t:"task_output", key, taskId }     -> { output, totalBytes, truncated }   a background shell
                                          task's output: the last 8 KB (Session.tasks lists them)
     { t:"stop_task", key, taskId }       stops one background task
     { t:"close", key }                   ends the Claude Code process; the session becomes closed
     { t:"set_model", key, model?, effort? }   -> { session }   applied live
     { t:"models" }                       -> { models:[{value, displayName, description, efforts}] }
     { t:"usage" }                        -> { subscription, available, limits:[{name, utilization, resetsAt}] }
     { t:"account" }                      -> { loggedIn, email, org, plan, method }
     { t:"login_start", console? }        -> { url }                 sign-in link to open on the phone
     { t:"login_code", code }             -> { ok, account }         the code the sign-in page shows
     { t:"login_cancel" } / { t:"logout" }
     Terminals (real shells, kept running like tmux): terms, term_open, term_attach, term_input,
                                          term_resize, term_detach, term_close; see terminals.mjs
     Desktop (the Wayland screen as H.264 video, touch and keys back): desktop_info, desktop_start,
                                          desktop_stop, desktop_pointer, desktop_key, desktop_text;
                                          video arrives as binary frames. See desktop.mjs
     { t:"peers" }                        -> { peers:[{name, host, address, url}] }
                                          other computers on this tailnet running the bridge
                                          (online peers from `tailscale status` that answer GET /)
   Errors: { t:"error", id, message }. Pushed: { t:"ev", key, e }, { t:"closed", key }.

   Session: { key?, sessionId, cwd, title, state:"running"|"idle", lastActive, model, effort,
              costUsd, contextTokens, background, origin:"bridge"|"terminal", turnMs, turnTokens }
            tasks: background tasks running now, [{id, type, description, agent}]
            (type e.g. "local_bash", "local_agent"; agent: the subagent type)
            turnMs: how long the current turn has run (0 when idle); turnTokens: its output tokens
            so far (estimated while a message streams). Pushed in meta about once a second.
            origin "terminal": a Claude Code session running in a terminal on this computer
            (found by its transcript being written in the last ACTIVE_MS). It is mirrored live
            from its transcript; sending a message continues it in the bridge seamlessly.
   Item (in the order they happened, like Claude Code's transcript):
            { role:"user", text, images?:[{mediaType, data}] }
            { role:"assistant", text }                 Markdown reply text
            { role:"thinking", text }
            { role:"step", id, name, label, detail, detailLang, sub, done, error, output, images? }
            { role:"note", text }
            detail: the call in full (command, diff, file content, JSON input); detailLang: "bash"|"diff"|"json"|ext|""
            output: the tool result as text (trimmed to OUTPUT_LIMIT), like `claude --verbose` shows
            images: images in the tool result (e.g. Read on a PNG), [{mediaType, data}]
            In attach/history replies, images are sent as [{mediaType, ref}] and fetched with "image".
   Event e: { k:"user"|"text"|"thinking"|"sep"|"step"|"stepDone"|"note"|"state"|"meta", ... }
            applied to the items with the same rules on both sides (applyEvent).
   ============================================================== */
import fs from 'node:fs';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import { randomUUID } from 'node:crypto';
import { execFile, spawn } from 'node:child_process';
import { createRequire } from 'node:module';
import { getSessionInfo, getSessionMessages, query } from '@anthropic-ai/claude-agent-sdk';
import { sessionsReply } from './session-list.mjs';
import { dropWatcher, handleTerminal, killAllTerminals, setListChangedHandler, terminalsAvailable } from './terminals.mjs';
import { dropDesktopViewer, handleDesktop, stopDesktop } from './desktop.mjs';
import { WebSocketServer } from 'ws';

const PORT = Number(process.env.PORT || 8000);
// Listen only on this machine's Tailscale address by default: the bridge has no login of
// its own and Claude Code can do anything here, so it must not be reachable from the LAN.
const HOST = process.env.HOST || tailscaleAddress();
const NAME = process.env.BRIDGE_NAME || os.hostname();
// Unset: Claude Code's own default model and effort (its settings), exactly as in a terminal.
const DEFAULT_MODEL = process.env.DEFAULT_MODEL || null;
const DEFAULT_EFFORT = process.env.DEFAULT_EFFORT || null;
// An idle session's process is stopped after this long; the session stays open and
// resumes on the next message. Open sessions untouched for SESSION_TTL_MS are closed.
const IDLE_PROCESS_MS = Number(process.env.IDLE_PROCESS_MS || 30 * 60_000);
const SESSION_TTL_MS = Number(process.env.SESSION_TTL_MS || 24 * 3600_000);
const CLOSED_LIMIT = Number(process.env.CLOSED_LIMIT || 50);
// Saved sessions returned when the phone asks for one folder's sessions.
const FOLDER_LIMIT = Number(process.env.FOLDER_LIMIT || 200);
// A saved session whose transcript changed this recently is treated as running in a terminal.
const ACTIVE_MS = Number(process.env.ACTIVE_MS || 2 * 60_000);
const CLAUDE_DIR = process.env.CLAUDE_CONFIG_DIR || path.join(os.homedir(), '.claude');
// Images: the API accepts these types; each one is capped so chats stay light to sync.
const IMAGE_TYPES = new Set(['image/jpeg', 'image/png', 'image/gif', 'image/webp']);
const IMAGE_LIMIT = Number(process.env.IMAGE_LIMIT || 5 * 1024 * 1024);   // base64 chars per image
const MAX_IMAGES = 10;
// Long chats load in pages: the latest SNAPSHOT_ITEMS on attach, older ones on request.
const SNAPSHOT_ITEMS = Number(process.env.SNAPSHOT_ITEMS || 150);
// Tool output kept per step (characters); longer output keeps its start and end.
const OUTPUT_LIMIT = Number(process.env.OUTPUT_LIMIT || 20_000);

const EFFORTS = new Set(['low', 'medium', 'high', 'xhigh', 'max']);
const validModel = m => (typeof m === 'string' && /^[\w.:\[\]-]{1,80}$/.test(m) ? m : undefined);
const validEffort = e => (EFFORTS.has(e) ? e : undefined);

/** This machine's Tailscale IPv4 address (in 100.64.0.0/10), or null if Tailscale isn't up. */
function tailscaleAddress() {
  for (const addrs of Object.values(os.networkInterfaces())) {
    for (const a of addrs ?? []) {
      if (a.family !== 'IPv4' && a.family !== 4) continue;
      const [x, y] = a.address.split('.').map(Number);
      if (x === 100 && y >= 64 && y <= 127) return a.address;
    }
  }
  return null;
}

/** The tailscale CLI: on PATH, or where the Windows and macOS apps install it. */
function tailscaleBin() {
  const known = process.platform === 'win32'
    ? [path.join(process.env.ProgramFiles || 'C:\Program Files', 'Tailscale', 'tailscale.exe')]
    : process.platform === 'darwin' ? ['/Applications/Tailscale.app/Contents/MacOS/Tailscale'] : [];
  return known.find(f => fs.existsSync(f)) || 'tailscale';
}

/** GET / on host:port; the bridge's health reply, or null if it isn't a bridge. */
function probeBridge(host, port, timeoutMs = 2500) {
  return new Promise(resolve => {
    const req = http.get({ host, port, path: '/', timeout: timeoutMs }, res => {
      let body = '';
      res.setEncoding('utf8');
      res.on('data', d => { body += d; if (body.length > 4096) req.destroy(); });
      res.on('end', () => {
        try { const j = JSON.parse(body); resolve(j?.service === 'claude-remote' ? j : null); } catch { resolve(null); }
      });
    });
    req.on('timeout', () => req.destroy());
    req.on('error', () => resolve(null));
  });
}

// Ports to look for other bridges on: 8000-8010, this bridge's own, and any in PEER_PORTS ("8020,9000").
const PEER_PORTS = [...new Set([
  ...Array.from({ length: 11 }, (_, i) => 8000 + i), PORT,
  ...String(process.env.PEER_PORTS || '').split(',').map(Number).filter(n => n > 0 && n < 65536),
])];
let peersCache = null;   // { at, peers }
const PEERS_TTL_MS = 30_000;

/** Other computers on this tailnet running the bridge, for the app to offer to add. */
async function peers() {
  if (peersCache && Date.now() - peersCache.at < PEERS_TTL_MS) return peersCache.peers;
  const status = await new Promise((resolve, reject) => {
    execFile(tailscaleBin(), ['status', '--json'], { timeout: 10_000, maxBuffer: 16 * 1024 * 1024, windowsHide: true }, (err, out) => {
      if (err) return reject(new Error('Could not ask Tailscale for the other devices on this tailnet'));
      try { resolve(JSON.parse(out)); } catch { reject(new Error('Unexpected reply from Tailscale')); }
    });
  });
  const ports = PEER_PORTS;
  const candidates = Object.values(status.Peer ?? {})
    .filter(p => p.Online && !['android', 'iOS'].includes(p.OS))
    .map(p => ({ ip: (p.TailscaleIPs ?? []).find(a => a.includes('.')), host: p.HostName }))
    .filter(p => p.ip && p.ip !== HOST);
  const found = await Promise.all(candidates.flatMap(c => ports.map(async port => {
    const health = await probeBridge(c.ip, port);
    if (!health) return null;
    const address = port === 8000 ? c.ip : `${c.ip}:${port}`;
    return { name: health.name || c.host, host: c.host, address, url: `ws://${c.ip}:${port}/ws` };
  })));
  const list = found.filter(Boolean).sort((a, b) => a.name.localeCompare(b.name));
  peersCache = { at: Date.now(), peers: list };
  return list;
}

function log(...args) {
  console.log(new Date().toISOString(), ...args);
}

/* ---------------------------------------------------------------
   Chat items and events (mirrored in the app)
   --------------------------------------------------------------- */
function applyEvent(items, e) {
  // Items stay in the order things happened, like Claude Code's own transcript: text, thinking
  // and each tool step are separate items, so a reply reads text -> command -> text -> ...
  const last = items[items.length - 1];
  switch (e.k) {
    case 'user': items.push({ role: 'user', text: e.text, ...(e.images?.length ? { images: e.images } : {}) }); break;
    case 'text':
      if (last?.role === 'assistant') last.text += e.text;
      else items.push({ role: 'assistant', text: e.text });
      break;
    case 'thinking':
      if (last?.role === 'thinking') last.text += e.text;
      else items.push({ role: 'thinking', text: e.text });
      break;
    case 'sep': if (last?.role === 'assistant' && last.text && !last.text.endsWith('\n\n')) last.text += '\n\n'; break;
    case 'step':
      items.push({
        role: 'step', id: e.id, name: e.name ?? '', label: e.label, detail: e.detail ?? '', detailLang: e.detailLang ?? '',
        sub: !!e.sub, done: false, error: false, output: '',
      });
      break;
    case 'stepDone':
      for (let i = items.length - 1; i >= 0; i--) {
        const s = items[i];
        if (s.role === 'step' && s.id === e.id) {
          s.done = true; s.error = !!e.error; s.output = e.output ?? '';
          if (e.images?.length) s.images = e.images;
          break;
        }
      }
      break;
    case 'note': items.push({ role: 'note', text: e.text }); break;
    default: break;   // state, meta: session fields, not items
  }
}

/** A chat line for one Claude Code tool call. */
function stepLabel(name, input = {}) {
  const short = s => { s = String(s ?? '').replace(/\s+/g, ' '); return s.length > 80 ? `${s.slice(0, 77)}…` : s; };
  switch (name) {
    case 'Bash': return `${input.run_in_background ? 'Background: ' : ''}$ ${short(input.command)}`;
    case 'PowerShell': return `${input.run_in_background ? 'Background: ' : ''}PS> ${short(input.command)}`;
    case 'Read': return `Read ${short(input.file_path)}`;
    case 'Write': return `Write ${short(input.file_path)}`;
    case 'Edit': case 'MultiEdit': return `Edit ${short(input.file_path)}`;
    case 'NotebookEdit': return `Edit ${short(input.notebook_path)}`;
    case 'Glob': return `Find ${short(input.pattern)}`;
    case 'Grep': return `Search ${short(input.pattern)}`;
    case 'WebFetch': return `Fetch ${short(input.url)}`;
    case 'WebSearch': return `Web search: ${short(input.query)}`;
    case 'Task': case 'Agent': return `Agent${input.subagent_type ? ` (${input.subagent_type})` : ''}: ${short(input.description || input.prompt)}`;
    case 'TodoWrite': return `Todos: ${(input.todos ?? []).map(t => `${t.status === 'completed' ? '✓' : t.status === 'in_progress' ? '▸' : '·'} ${t.content}`).join('  ')}`;
    default: return name.startsWith('mcp__') ? name.split('__').slice(1).join(': ') : name;
  }
}

/** The full tool call, for the expandable step: [text, language]. */
function stepDetail(name, input = {}) {
  switch (name) {
    case 'Bash': return [String(input.command ?? ''), 'bash'];
    case 'PowerShell': return [String(input.command ?? ''), 'powershell'];
    case 'Edit': return [diffText(input.old_string, input.new_string), 'diff'];
    case 'MultiEdit': return [(input.edits ?? []).map(e => diffText(e.old_string, e.new_string)).join('\n@@\n'), 'diff'];
    case 'Write': return [trimText(String(input.content ?? '')), langOf(input.file_path)];
    case 'Read': case 'Glob': case 'Grep': case 'WebFetch': case 'WebSearch': case 'TodoWrite': return ['', ''];
    case 'Task': case 'Agent': return [String(input.prompt ?? ''), ''];
    default: return [trimText(JSON.stringify(input, null, 2)), 'json'];
  }
}

function diffText(oldS = '', newS = '') {
  const minus = String(oldS).split('\n').map(l => `-${l}`);
  const plus = String(newS).split('\n').map(l => `+${l}`);
  return trimText([...minus, ...plus].join('\n'));
}

function langOf(file = '') {
  const ext = path.extname(String(file)).slice(1).toLowerCase();
  return ext || '';
}

function trimText(t) {
  if (t.length <= OUTPUT_LIMIT) return t;
  const half = Math.floor(OUTPUT_LIMIT / 2);
  return `${t.slice(0, half)}\n… ${t.length - OUTPUT_LIMIT} characters not shown …\n${t.slice(-half)}`;
}

/** Image blocks (API shape) -> [{mediaType, data}] for the phone, within the size caps. */
function imagesOf(blocks) {
  if (!Array.isArray(blocks)) return [];
  return blocks
    .filter(b => b?.type === 'image' && b.source?.type === 'base64' && IMAGE_TYPES.has(b.source.media_type) && (b.source.data?.length ?? 0) <= IMAGE_LIMIT)
    .slice(0, MAX_IMAGES)
    .map(b => ({ mediaType: b.source.media_type, data: b.source.data }));
}

/** A tool result's content as plain text. */
function resultText(content) {
  if (typeof content === 'string') return trimText(content);
  if (!Array.isArray(content)) return '';
  return trimText(content.map(b => (b.type === 'text' ? b.text : b.type === 'image' ? '[image]' : '')).filter(Boolean).join('\n'));
}

function stepEvent(b, sub) {
  const [detail, detailLang] = stepDetail(b.name, b.input);
  return { k: 'step', id: b.id, name: b.name, label: stepLabel(b.name, b.input), detail, detailLang, sub };
}

/** One transcript entry (saved message) -> chat events. */
function entryEvents(m) {
  const out = [];
  if (m.isSidechain) return out;
  const msg = m.message ?? {};
  const sub = m.parent_tool_use_id != null;
  const content = typeof msg.content === 'string' ? [{ type: 'text', text: msg.content }] : (msg.content ?? []);
  if (m.type === 'user') {
    for (const b of content) if (b.type === 'tool_result') out.push({ k: 'stepDone', id: b.tool_use_id, error: !!b.is_error, output: resultText(b.content), images: imagesOf(b.content) });
    if (sub || m.isMeta) return out;
    const text = content.filter(b => b.type === 'text').map(b => b.text).join('\n').trim();
    const images = imagesOf(content);
    // Skip Claude Code's own injected notes (command output, reminders).
    if ((text && !text.startsWith('<')) || images.length) out.push({ k: 'user', text: text.startsWith('<') ? '' : text, images });
  } else if (m.type === 'assistant') {
    if (!sub) out.push({ k: 'sep' });
    for (const b of content) {
      if (b.type === 'tool_use') out.push(stepEvent(b, sub));
      else if (sub) continue;
      else if (b.type === 'text' && b.text) out.push({ k: 'text', text: b.text });
      else if (b.type === 'thinking' && b.thinking) out.push({ k: 'thinking', text: b.thinking });
    }
  }
  return out;
}

/** Saved transcript -> chat items (what a terminal session or an earlier run left on disk). */
function transcriptItems(messages) {
  const items = [];
  for (const m of messages) for (const e of entryEvents(m)) applyEvent(items, e);
  return items;
}

/** Where Claude Code keeps a session's transcript, or null. */
function transcriptFile(sessionId) {
  const root = path.join(CLAUDE_DIR, 'projects');
  let dirs = [];
  try { dirs = fs.readdirSync(root, { withFileTypes: true }).filter(d => d.isDirectory()); } catch { return null; }
  for (const d of dirs) {
    const f = path.join(root, d.name, `${sessionId}.jsonl`);
    if (fs.existsSync(f)) return f;
  }
  return null;
}

/* ---------------------------------------------------------------
   An open session: one Claude Code process (started on demand)
   --------------------------------------------------------------- */
class Session {
  constructor({ cwd, sessionId = null, title = '', items = [], key = null, origin = 'bridge' }) {
    this.key = key ?? randomUUID();
    this.origin = origin;
    this.tail = null;            // terminal mirror: { file, offset, rest, timer }
    this.cwd = cwd;
    this.sessionId = sessionId;
    this.title = title;
    this.items = items;
    this.state = 'idle';
    this.model = DEFAULT_MODEL;
    this.effort = DEFAULT_EFFORT;
    this.lastActive = Date.now();
    this.costUsd = 0;
    this.contextTokens = 0;
    this.background = 0;         // live background tasks
    this.tasks = [];             // and what they are: [{id, type, description, agent}]
    // The current turn, for the phone's "Working… (1m 20s · ↓ 3.2k tokens)" line.
    this.turnStart = 0;          // when the session last started running
    this.turnTokens = 0;         // output tokens of the turn's finished messages
    this.msgTokens = 0;          // the message being written: estimated, then the API's count
    this.msgChars = 0;
    this.tokensPushed = 0;       // when the token count was last pushed to phones
    this.watchers = new Set();   // sockets attached to this session
    this.q = null;
    this.box = null;
  }

  info() {
    return {
      key: this.key, sessionId: this.sessionId, cwd: this.cwd, title: this.title || path.basename(this.cwd) || this.cwd,
      state: this.state, lastActive: this.lastActive, model: this.model ?? 'default', effort: this.effort,
      costUsd: this.costUsd, contextTokens: this.contextTokens, background: this.background,
      tasks: this.tasks, origin: this.origin,
      turnMs: this.state === 'running' && this.turnStart ? Date.now() - this.turnStart : 0,
      turnTokens: this.turnTokens + this.msgTokens,
    };
  }

  emit(e) {
    applyEvent(this.items, e);
    const frame = JSON.stringify({ t: 'ev', key: this.key, e });
    for (const ws of this.watchers) if (ws.readyState === ws.OPEN) ws.send(frame);
  }

  /**
   * Mirrors a session that is running in a terminal: follows its transcript file and turns
   * each new entry into chat events, so the phone watches it live.
   */
  startTail(file) {
    let offset = 0;
    try { offset = fs.statSync(file).size; } catch { /* gone */ }
    this.tail = { file, offset, rest: '' };
    const poll = () => {
      if (!this.tail) return;
      let st;
      try { st = fs.statSync(file); } catch { return; }
      const age = Date.now() - st.mtimeMs;
      this.lastActive = Math.min(Date.now(), st.mtimeMs);
      if (st.size > this.tail.offset) {
        const fd = fs.openSync(file, 'r');
        try {
          const buf = Buffer.alloc(Math.min(st.size - this.tail.offset, 8 * 1024 * 1024));
          fs.readSync(fd, buf, 0, buf.length, this.tail.offset);
          this.tail.offset += buf.length;
          const lines = (this.tail.rest + buf.toString('utf8')).split('\n');
          this.tail.rest = lines.pop();
          for (const line of lines) {
            if (!line.trim()) continue;
            let entry;
            try { entry = JSON.parse(line); } catch { continue; }
            for (const e of entryEvents(entry)) this.emit(e);
            if (entry.type === 'summary' && entry.summary && !this.title) this.title = entry.summary;
          }
        } finally { fs.closeSync(fd); }
      }
      this.setState(age < 8_000 ? 'running' : 'idle');
    };
    this.tail.timer = setInterval(poll, 1000);
    this.tail.timer.unref?.();
  }

  stopTail() {
    if (this.tail) { clearInterval(this.tail.timer); this.tail = null; }
  }

  /** The turn's token count changed: pushed at most once a second (or now, when [now]). */
  pushTokens(now = false) {
    if (!now && Date.now() - this.tokensPushed < 1000) return;
    this.tokensPushed = Date.now();
    this.meta();
  }

  /** Pushes the session's changing fields (model, cost, context, background tasks) to attached phones. */
  meta() {
    this.emit({ k: 'meta', session: this.info() });
  }

  setState(state) {
    if (state === this.state) return;
    if (state === 'running') {
      this.turnStart = Date.now();
      this.turnTokens = this.msgTokens = this.msgChars = 0;
    }
    this.state = state;
    this.emit({ k: 'state', state });
  }

  #spawn() {
    const box = { queue: [], wake: null, closed: false };
    this.box = box;
    const input = (async function* () {
      while (!box.closed) {
        if (box.queue.length) { yield box.queue.shift(); continue; }
        await new Promise(resolve => { box.wake = resolve; });
      }
    })();
    const q = query({
      prompt: input,
      options: {
        ...(this.model ? { model: this.model } : {}),
        ...(this.effort ? { effort: this.effort } : {}),
        thinking: { type: 'adaptive', display: 'summarized' },
        // Plain Claude Code: its own prompt and tools, plus this computer's and the folder's
        // settings and CLAUDE.md, exactly like running `claude` in that folder.
        systemPrompt: { type: 'preset', preset: 'claude_code' },
        settingSources: ['user', 'project', 'local'],
        // TODO: approve permissions from the phone. For now nothing asks.
        permissionMode: 'bypassPermissions',
        allowDangerouslySkipPermissions: true,
        // Nobody can answer its multiple-choice prompt yet; Claude asks in plain text instead.
        disallowedTools: ['AskUserQuestion'],
        includePartialMessages: true,
        // The phone stops background tasks one at a time, so Stop only ends the turn (like Esc).
        perTaskStopAffordance: true,
        // Stream subagents' own steps too, so the phone shows them nested under their Agent step.
        forwardSubagentText: true,
        cwd: this.cwd,
        stderr: () => {},
        ...(this.sessionId ? { resume: this.sessionId } : {}),
      },
    });
    this.q = q;
    this.#pump(q).catch(err => {
      log(`session ${this.key.slice(0, 8)} failed:`, err.message);
      this.emit({ k: 'note', text: `Claude Code stopped: ${err.message}` });
    }).finally(() => {
      if (this.q === q) { this.q = null; this.box = null; this.background = 0; this.tasks = []; }
      this.setState('idle');
    });
  }

  /** Reads everything Claude Code emits for as long as the process lives: turns, background tasks, subagents. */
  async #pump(q) {
    const it = q[Symbol.asyncIterator]();
    for (;;) {
      const { value: msg, done } = await it.next();
      if (done) return;
      this.lastActive = Date.now();
      const sub = msg.parent_tool_use_id != null;
      if (msg.session_id && msg.session_id !== this.sessionId) {
        this.sessionId = msg.session_id;
        this.meta();
      }
      switch (msg.type) {
        case 'stream_event': {
          if (sub) break;
          const ev = msg.event;
          if (ev?.type === 'message_start') {
            this.emit({ k: 'sep' });
            this.turnTokens += this.msgTokens;
            this.msgTokens = this.msgChars = 0;
          } else if (ev?.type === 'content_block_delta') {
            if (ev.delta?.type === 'text_delta' && ev.delta.text) this.emit({ k: 'text', text: ev.delta.text });
            else if (ev.delta?.type === 'thinking_delta' && ev.delta.thinking) this.emit({ k: 'thinking', text: ev.delta.thinking });
            // About 4 characters a token until the message's real count arrives.
            this.msgChars += (ev.delta?.text ?? ev.delta?.thinking ?? ev.delta?.partial_json ?? '').length;
            this.msgTokens = Math.round(this.msgChars / 4);
            this.pushTokens();
          } else if (ev?.type === 'message_delta' && ev.usage?.output_tokens != null) {
            this.msgTokens = ev.usage.output_tokens;
            this.pushTokens(true);
          }
          break;
        }
        case 'assistant':
          for (const b of msg.message?.content ?? []) {
            if (b.type === 'tool_use') this.emit(stepEvent(b, sub));
          }
          break;
        case 'user':
          for (const b of Array.isArray(msg.message?.content) ? msg.message.content : []) {
            if (b.type === 'tool_result') this.emit({ k: 'stepDone', id: b.tool_use_id, error: !!b.is_error, output: resultText(b.content), images: imagesOf(b.content) });
          }
          break;
        case 'result': {
          if (msg.subtype !== 'success') {
            const why = this.interrupted ? 'Stopped'
              : msg.subtype === 'error_max_turns' ? 'Stopped: reached the turn limit'
              : msg.subtype === 'error_max_budget_usd' ? 'Stopped: reached the budget limit'
              : msg.result || 'The turn ended with an error';
            this.emit({ k: 'note', text: why });
          }
          this.interrupted = false;
          if (typeof msg.total_cost_usd === 'number') this.costUsd = msg.total_cost_usd;
          const u = msg.usage ?? {};
          const ctx = (u.input_tokens ?? 0) + (u.cache_read_input_tokens ?? 0) + (u.cache_creation_input_tokens ?? 0);
          if (ctx) this.contextTokens = ctx;
          // Totals first, then idle: a phone treating idle as "turn over" already has them.
          this.meta();
          this.setState('idle');
          break;
        }
        case 'rate_limit_event': {
          const r = msg.rate_limit_info ?? {};
          if (r.status === 'rejected' || r.status === 'allowed_warning') {
            const when = r.resetsAt ? ` (resets ${new Date(r.resetsAt * 1000).toLocaleString()})` : '';
            const kind = r.rateLimitType ? `: ${r.rateLimitType.replace(/_/g, ' ')}` : '';
            this.emit({ k: 'note', text: `${r.status === 'rejected' ? 'Usage limit reached' : 'Close to your usage limit'}${kind}${when}` });
          }
          break;
        }
        case 'auth_status':
          if (msg.error) this.emit({ k: 'note', text: `Sign-in problem: ${msg.error}. Sign in again from the device screen.` });
          break;
        case 'system':
          if (msg.subtype === 'session_state_changed') this.setState(msg.state === 'idle' ? 'idle' : 'running');
          else if (msg.subtype === 'background_tasks_changed') {
            this.tasks = (msg.tasks ?? []).filter(t => !t.ambient).map(t => ({
              id: t.task_id, type: t.task_type, description: t.description ?? '', agent: t.subagent_type ?? null,
            }));
            this.background = this.tasks.length;
            this.meta();
          }
          else if (msg.subtype === 'compact_boundary') this.emit({ k: 'note', text: 'Conversation compacted to free up context' });
          else if (/^task_/.test(msg.subtype ?? '')) {
            const text = msg.summary || msg.description || msg.status;
            if (text) this.emit({ k: 'note', text: `Background task: ${text}` });
          }
          break;
        default: break;
      }
    }
  }

  async send(text, model, effort, images = []) {
    this.lastActive = Date.now();
    // Continuing a terminal session from the phone: stop mirroring and resume it here.
    if (this.origin === 'terminal') {
      this.stopTail();
      this.origin = 'bridge';
      this.emit({ k: 'note', text: 'Continued from the phone. The terminal on the computer won\'t see these new messages.' });
      this.meta();
    }
    if (!this.title) this.title = (text || 'Image').slice(0, 80);
    if (this.q) {
      if (model && model !== this.model) { await this.q.setModel(model).catch(() => {}); this.model = model; }
      if (effort && effort !== this.effort) { await this.q.applyFlagSettings({ effortLevel: effort }).catch(() => {}); this.effort = effort; }
    } else {
      if (model) this.model = model;
      if (effort) this.effort = effort;
      this.#spawn();
    }
    this.emit({ k: 'user', text, images });
    this.setState('running');
    const content = [
      ...images.map(i => ({ type: 'image', source: { type: 'base64', media_type: i.mediaType, data: i.data } })),
      ...(text ? [{ type: 'text', text }] : []),
    ];
    this.box.queue.push({
      type: 'user',
      message: { role: 'user', content },
      parent_tool_use_id: null,
      session_id: this.sessionId ?? '',
    });
    this.box.wake?.();
    this.box.wake = null;
  }

  async setModel(model, effort) {
    if (model) { if (this.q) await this.q.setModel(model).catch(() => {}); this.model = model; }
    if (effort) { if (this.q) await this.q.applyFlagSettings({ effortLevel: effort }).catch(() => {}); this.effort = effort; }
    this.meta();
  }

  /** The end of a background shell task's output (the last 8 KB), like /tasks in the terminal. */
  async taskOutput(taskId) {
    if (!this.q) throw new Error('This session has no running process');
    const r = await this.q.getTaskOutput(taskId);
    return { output: r?.output ?? '', totalBytes: r?.total_bytes ?? 0, truncated: !!r?.truncated };
  }

  async stopTask(taskId) {
    if (!this.q) throw new Error('This session has no running process');
    await this.q.stopTask(taskId);
  }

  /** Moves running Bash commands and subagents to the background, like Ctrl+B in the terminal. */
  async moveToBackground(toolUseId) {
    if (!this.q || this.state !== 'running') return false;
    return !!(await this.q.backgroundTasks(toolUseId || undefined));
  }

  interrupt() {
    if (this.q && this.state === 'running') this.interrupted = true;
    this.q?.interrupt?.().catch(() => {});
  }

  /** Stops the Claude Code process; the chat stays and resumes on the next message. */
  stopProcess() {
    this.stopTail();
    if (this.box) { this.box.closed = true; this.box.wake?.(); }
    try { this.q?.close?.(); } catch { /* already gone */ }
    this.q = null;
    this.box = null;
  }
}

/* ---------------------------------------------------------------
   Snapshots: paged items, images by reference
   --------------------------------------------------------------- */
/** Items [from, to) of a session, with each image replaced by a reference the phone can fetch. */
function itemsPage(session, from, to) {
  const out = [];
  for (let i = from; i < to; i++) {
    const item = session.items[i];
    if (!item.images?.length) { out.push(item); continue; }
    out.push({ ...item, images: item.images.map((img, j) => ({ mediaType: img.mediaType, ref: `${i}:${j}` })) });
  }
  return out;
}

/* ---------------------------------------------------------------
   Registry
   --------------------------------------------------------------- */
const open = new Map();   // key -> Session
// sessionId -> when the bridge stopped running it. Its transcript was last written by us then,
// so only writes after that mean someone continued it in a terminal.
const releasedAt = new Map();
const touchedSince = (sessionId, mtime) => mtime > (releasedAt.get(sessionId) ?? 0) + 2_000;

async function openSession({ cwd, resume, key }) {
  if (resume) {
    for (const s of open.values()) if (s.sessionId === resume) return s;
    const info = await getSessionInfo(resume, cwd ? { dir: cwd } : {}).catch(() => undefined)
      ?? (cwd ? await getSessionInfo(resume).catch(() => undefined) : undefined);
    const dir = cwd || info?.cwd;
    if (!dir) throw new Error('Unknown session');
    const messages = await getSessionMessages(resume, { dir }).catch(() => []);
    const file = transcriptFile(resume);
    const mtime = file ? fs.statSync(file).mtimeMs : 0;
    const inTerminal = file && Date.now() - mtime < ACTIVE_MS && touchedSince(resume, mtime);
    const s = new Session({
      cwd: dir, sessionId: resume, title: info?.customTitle || info?.summary || '', items: transcriptItems(messages),
      // Keep the key the phone asked for, so its live events reach it even if the terminal went quiet.
      ...(inTerminal ? { key: `term:${resume}`, origin: 'terminal' } : key ? { key } : {}),
    });
    if (inTerminal) { s.lastActive = Math.min(Date.now(), mtime); s.startTail(file); }
    open.set(s.key, s);
    return s;
  }
  if (!cwd) throw new Error('No folder given');
  const dir = path.resolve(String(cwd));
  if (!fs.statSync(dir, { throwIfNoEntry: false })?.isDirectory()) throw new Error(`Not a folder: ${cwd}`);
  const s = new Session({ cwd: dir });
  open.set(s.key, s);
  return s;
}

function closeSession(s) {
  if (s.sessionId && s.origin === 'bridge') releasedAt.set(s.sessionId, Date.now());
  s.stopProcess();
  open.delete(s.key);
  for (const ws of s.watchers) if (ws.readyState === ws.OPEN) ws.send(JSON.stringify({ t: 'closed', key: s.key }));
}

setInterval(() => {
  const now = Date.now();
  for (const s of open.values()) {
    if (s.origin === 'terminal' && !s.watchers.size && now - s.lastActive > ACTIVE_MS) { closeSession(s); continue; }
    if (s.state === 'running') continue;
    if (now - s.lastActive > SESSION_TTL_MS) closeSession(s);
    else if (s.q && now - s.lastActive > IDLE_PROCESS_MS) s.stopProcess();
  }
}, 60_000).unref();

/* ---------------------------------------------------------------
   Folders
   --------------------------------------------------------------- */
function roots() {
  const home = [{ name: 'Home', path: os.homedir() }];
  // WORK_DIR, if set, is offered first as a shortcut to where you usually work.
  if (process.env.WORK_DIR && fs.existsSync(process.env.WORK_DIR)) home.unshift({ name: 'Default folder', path: path.resolve(process.env.WORK_DIR) });
  if (process.platform !== 'win32') return [...home, { name: '/', path: '/' }];
  const drives = [];
  for (let c = 65; c <= 90; c++) {
    const p = `${String.fromCharCode(c)}:\\`;
    try { fs.accessSync(p); drives.push({ name: p, path: p }); } catch { /* no such drive */ }
  }
  return [...home, ...drives];
}

// Operating-system folders nobody runs Claude Code in.
const SYSTEM_DIRS = process.platform === 'win32'
  ? /^(\$.*|System Volume Information|Config\.Msi|Recovery|PerfLogs|Documents and Settings)$/i
  : /^(lost\+found)$/;

function listDirs(dir) {
  const full = path.resolve(dir);
  const dirs = [];
  for (const d of fs.readdirSync(full, { withFileTypes: true })) {
    let isDir = d.isDirectory();
    if (!isDir && d.isSymbolicLink()) {
      try { isDir = fs.statSync(path.join(full, d.name)).isDirectory(); } catch { /* broken link */ }
    }
    if (isDir && !SYSTEM_DIRS.test(d.name)) dirs.push({ name: d.name, path: path.join(full, d.name) });
  }
  // Ordinary folders first, then hidden ones; each alphabetical.
  dirs.sort((a, b) => (a.name.startsWith('.') - b.name.startsWith('.')) || a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }));
  const parent = path.dirname(full);
  return { path: full, parent: parent === full ? null : parent, dirs };
}

/* ---------------------------------------------------------------
   Account, models and plan usage
   --------------------------------------------------------------- */
/** The Claude Code executable the SDK runs, so login applies to exactly what the sessions use. */
function claudeBinary() {
  const require = createRequire(import.meta.url);
  try {
    const dir = path.dirname(require.resolve(`@anthropic-ai/claude-agent-sdk-${process.platform}-${process.arch}/package.json`));
    const exe = path.join(dir, process.platform === 'win32' ? 'claude.exe' : 'claude');
    if (fs.existsSync(exe)) return exe;
  } catch { /* fall back to PATH */ }
  return 'claude';
}

function runClaude(args, timeoutMs = 30_000) {
  return new Promise((resolve, reject) => {
    const p = spawn(claudeBinary(), args, { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true });
    let out = '';
    p.stdout.on('data', d => { out += d; });
    p.stderr.on('data', d => { out += d; });
    const timer = setTimeout(() => { p.kill(); reject(new Error('Claude Code did not answer in time')); }, timeoutMs);
    p.on('error', err => { clearTimeout(timer); reject(err); });
    p.on('close', code => { clearTimeout(timer); resolve({ code, out }); });
  });
}

async function account() {
  const { out } = await runClaude(['auth', 'status', '--json']);
  let s;
  try { s = JSON.parse(out); } catch { return { loggedIn: false }; }
  return { loggedIn: !!s.loggedIn, email: s.email ?? null, org: s.orgName ?? null, plan: s.subscriptionType ?? null, method: s.authMethod ?? null };
}

/** Runs fn against a Claude Code process: a live session's if there is one, else a short-lived one. */
async function withProbe(fn) {
  const live = [...open.values()].find(s => s.q);
  if (live) return fn(live.q);
  const box = { closed: false, wake: null };
  const input = (async function* () { while (!box.closed) await new Promise(r => { box.wake = r; }); })();
  const q = query({ prompt: input, options: { cwd: os.homedir(), settingSources: ['user'], stderr: () => {} } });
  try {
    return await fn(q);
  } finally {
    box.closed = true;
    box.wake?.();
    try { q.close(); } catch { /* gone */ }
  }
}

let modelCache = null;   // { at, models }
async function models() {
  if (modelCache && Date.now() - modelCache.at < 10 * 60_000) return modelCache.models;
  const list = await withProbe(q => q.supportedModels());
  const result = list.map(m => ({
    value: m.value, displayName: m.displayName, description: m.description ?? '',
    efforts: m.supportedEffortLevels ?? (m.supportsEffort ? ['low', 'medium', 'high'] : []),
  }));
  modelCache = { at: Date.now(), models: result };
  return result;
}

let usageCache = null;      // { at, value }
let usageInFlight = null;
/** Plan usage, answered from a cache (refreshed in the background) so the phone never waits seconds. */
async function usage() {
  const fresh = () => {
    usageInFlight ??= usageNow().then(v => { usageCache = { at: Date.now(), value: v }; return v; }).finally(() => { usageInFlight = null; });
    return usageInFlight;
  };
  if (usageCache) {
    if (Date.now() - usageCache.at > 30_000) fresh().catch(() => {});
    return usageCache.value;
  }
  return fresh();
}

async function usageNow() {
  const u = await withProbe(q => q.usage_EXPERIMENTAL_MAY_CHANGE_DO_NOT_RELY_ON_THIS_API_YET({ skipBehaviors: true }));
  const names = {
    five_hour: 'Current session (5 h)', seven_day: 'This week', seven_day_opus: 'This week (Opus)',
    seven_day_sonnet: 'This week (Sonnet)', seven_day_oauth_apps: 'This week (apps)',
  };
  const limits = Object.entries(u?.rate_limits ?? {})
    .filter(([, v]) => v && v.utilization != null)
    .map(([k, v]) => ({ name: names[k] ?? k.replace(/_/g, ' '), utilization: v.utilization, resetsAt: v.resets_at }));
  return { subscription: u?.subscription_type ?? null, available: !!u?.rate_limits_available, limits };
}

/* Login: `claude auth login` prints a link, then waits for the code the sign-in page shows. */
let login = null;   // { proc, out, done }

function loginStart(consoleLogin) {
  loginCancel();
  const proc = spawn(claudeBinary(), ['auth', 'login', consoleLogin ? '--console' : '--claudeai'], {
    stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true, env: { ...process.env, BROWSER: 'none' },
  });
  const state = { proc, out: '' };
  state.done = new Promise(resolve => proc.on('close', code => resolve(code)));
  login = state;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { loginCancel(); reject(new Error('Claude Code did not show a sign-in link')); }, 20_000);
    const onData = d => {
      state.out += d;
      const m = state.out.match(/https:\/\/\S+/);
      if (m) { clearTimeout(timer); resolve({ url: m[0] }); }
    };
    proc.stdout.on('data', onData);
    proc.stderr.on('data', onData);
    proc.on('error', err => { clearTimeout(timer); reject(err); });
    state.done.then(code => { clearTimeout(timer); reject(new Error(`Sign-in ended early (${code}): ${state.out.trim().slice(-200)}`)); });
  });
}

async function loginCode(code) {
  if (!login) throw new Error('No sign-in in progress. Start again.');
  const state = login;
  const before = state.out.length;
  state.proc.stdin.write(`${String(code ?? '').trim()}\n`);
  const exit = await Promise.race([state.done, new Promise(r => setTimeout(() => r('timeout'), 60_000))]);
  // eslint-disable-next-line no-control-regex
  const said = state.out.slice(before).replace(/\x1b\[[0-9;]*[A-Za-z]/g, '').trim();
  if (exit === 'timeout') { loginCancel(); throw new Error('Sign-in timed out. Start again.'); }
  login = null;
  modelCache = null;
  usageCache = null;
  const acct = await account().catch(() => ({ loggedIn: false }));
  if (exit !== 0 || !acct.loggedIn) throw new Error(said.split('\n').pop() || 'Sign-in failed. Check the code and start again.');
  // Running sessions keep the old login until their process restarts.
  for (const s of open.values()) if (s.state !== 'running') s.stopProcess();
  return { ok: true, account: acct };
}

function loginCancel() {
  if (login) {
    try { login.proc.kill(); } catch { /* gone */ }
    login = null;
  }
}

/* ---------------------------------------------------------------
   Requests
   --------------------------------------------------------------- */
async function handle(ws, msg) {
  switch (msg.t) {
    case 'info':
      return { name: NAME, platform: process.platform, home: os.homedir(), sep: path.sep, protocol: 2, terminals: terminalsAvailable };
    case 'roots':
      return { roots: roots() };
    case 'ls':
      return listDirs(String(msg.path || os.homedir()));
    case 'sessions':
      return sessionsReply({
        live: [...open.values()].map(s => s.info()),
        cwd: msg.cwd ? String(msg.cwd) : null,
        limit: msg.cwd ? FOLDER_LIMIT : CLOSED_LIMIT,
        activeMs: ACTIVE_MS, touchedSince, claudeDir: CLAUDE_DIR,
      });
    case 'open':
      return { key: (await openSession({ cwd: msg.cwd, resume: msg.resume })).key };
    case 'attach': {
      let s = open.get(msg.key);
      // A terminal session's key opens its live mirror on demand (or a normal session if it went quiet).
      if (!s && String(msg.key).startsWith('term:')) s = await openSession({ resume: String(msg.key).slice(5), key: msg.key });
      if (!s) throw new Error('This session is no longer open');
      s.watchers.add(ws);
      const start = Math.max(0, s.items.length - SNAPSHOT_ITEMS);
      return { session: s.info(), items: itemsPage(s, start, s.items.length), start };
    }
    case 'history': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      const before = Math.max(0, Math.min(Number(msg.before) || 0, s.items.length));
      const limit = Math.max(1, Math.min(Number(msg.limit) || SNAPSHOT_ITEMS, 500));
      const start = Math.max(0, before - limit);
      return { items: itemsPage(s, start, before), start };
    }
    case 'image': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      const [i, j] = String(msg.ref ?? '').split(':').map(Number);
      const img = s.items[i]?.images?.[j];
      if (!img) throw new Error('Image not found');
      return { mediaType: img.mediaType, data: img.data };
    }
    case 'detach':
      open.get(msg.key)?.watchers.delete(ws);
      return {};
    case 'send': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      const text = String(msg.text ?? '').trim();
      const images = (Array.isArray(msg.images) ? msg.images : [])
        .filter(i => i && IMAGE_TYPES.has(i.mediaType) && typeof i.data === 'string' && i.data.length <= IMAGE_LIMIT)
        .slice(0, MAX_IMAGES)
        .map(i => ({ mediaType: i.mediaType, data: i.data }));
      if (Array.isArray(msg.images) && images.length < msg.images.length) throw new Error(`Images must be JPEG, PNG, GIF or WebP under ${Math.round(IMAGE_LIMIT / 1024 / 1024 * 0.75)} MB, at most ${MAX_IMAGES}`);
      if (!text && !images.length) throw new Error('Empty message');
      await s.send(text, validModel(msg.model), validEffort(msg.effort), images);
      return {};
    }
    case 'set_model': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      await s.setModel(validModel(msg.model), validEffort(msg.effort));
      return { session: s.info() };
    }
    case 'models':
      return { models: await models() };
    case 'usage':
      return await usage();
    case 'account':
      return await account();
    case 'login_start':
      return await loginStart(!!msg.console);
    case 'login_code':
      return await loginCode(msg.code);
    case 'login_cancel':
      loginCancel();
      return {};
    case 'logout': {
      await runClaude(['auth', 'logout']);
      for (const s of open.values()) s.stopProcess();
      modelCache = null;
      usageCache = null;
      return await account();
    }
    case 'peers':
      return { peers: await peers() };
    case 'task_output': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      return await s.taskOutput(String(msg.taskId ?? ''));
    }
    case 'stop_task': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      await s.stopTask(String(msg.taskId ?? ''));
      return {};
    }
    case 'background': {
      const s = open.get(msg.key);
      if (!s) throw new Error('This session is no longer open');
      return { ok: await s.moveToBackground(typeof msg.toolUseId === 'string' ? msg.toolUseId : undefined) };
    }
    case 'interrupt':
      open.get(msg.key)?.interrupt();
      return {};
    case 'close': {
      const s = open.get(msg.key);
      if (s) closeSession(s);
      return {};
    }
    default: {
      const reply = handleTerminal(ws, msg) ?? (String(msg.t).startsWith('desktop_') ? await handleDesktop(ws, msg) : undefined);
      if (reply === undefined) throw new Error(`Unknown request: ${msg.t}`);
      return reply;
    }
  }
}

/* ---------------------------------------------------------------
   HTTP (health) + WebSocket
   --------------------------------------------------------------- */
if (!HOST) {
  console.error('No Tailscale address found on this machine. Start Tailscale and sign in, or set HOST to the address to listen on.');
  process.exit(1);
}

const server = http.createServer((req, res) => {
  res.writeHead(200, { 'content-type': 'application/json' });
  res.end(JSON.stringify({ service: 'claude-remote', name: NAME, status: 'ok', open: open.size, uptime_s: Math.round(process.uptime()) }));
});

const wss = new WebSocketServer({ server, path: '/ws', perMessageDeflate: false });

// Drop phones that went away without closing the socket (network change, sleep).
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.alive === false) { ws.terminate(); continue; }
    ws.alive = false;
    ws.ping();
  }
}, 30_000);
wss.on('close', () => clearInterval(heartbeat));

// Every phone keeps its terminal tabs current, whichever phone opened or closed one.
setListChangedHandler(() => {
  const text = JSON.stringify({ t: 'terms_changed' });
  for (const ws of wss.clients) if (ws.readyState === ws.OPEN) ws.send(text);
});

wss.on('connection', (ws, req) => {
  log('connect', req.socket.remoteAddress);
  ws._socket.setNoDelay(true);
  ws.alive = true;
  ws.on('pong', () => { ws.alive = true; });
  const reply = frame => { if (ws.readyState === ws.OPEN) ws.send(JSON.stringify(frame)); };
  reply({ t: 'ready', name: NAME });

  ws.on('message', async raw => {
    let msg;
    try { msg = JSON.parse(raw); } catch { return reply({ t: 'error', message: 'bad frame' }); }
    // Frames without an id (keystrokes, resizes) are fire-and-forget: no reply, even on error.
    const wantsReply = msg.id !== undefined;
    try {
      const out = await handle(ws, msg);
      if (wantsReply) reply({ t: msg.t, id: msg.id, ...out });
    } catch (err) {
      if (wantsReply) reply({ t: 'error', id: msg.id, message: err.message });
    }
  });

  ws.on('close', () => {
    log('disconnect', req.socket.remoteAddress);
    for (const s of open.values()) s.watchers.delete(ws);
    dropWatcher(ws);
    dropDesktopViewer(ws);
  });
  ws.on('error', err => log('socket error:', err.message));
});

server.on('error', err => {
  console.error(err.code === 'EADDRINUSE' ? `Port ${PORT} is already in use. Is another bridge running? Set PORT to use another.` : err.message);
  process.exit(1);
});

server.listen(PORT, HOST, () => {
  log(`claude-remote bridge "${NAME}" on ${HOST}:${PORT}`);
  log(`Add it in the app with the address ${HOST}${PORT === 8000 ? '' : `:${PORT}`}`);
  // Warm the slow answers (each needs a Claude Code process) so the first phone doesn't wait.
  models().catch(() => {});
  usage().catch(() => {});
  account().then(a => log(a.loggedIn ? `Claude Code signed in as ${a.email ?? 'unknown'} (${a.plan ?? a.method ?? 'unknown plan'})` : 'Claude Code is NOT signed in: sign in from the app, or run `claude` here once')).catch(() => {});
});

// One misbehaving session must not take the whole bridge (and every other session) down.
process.on('unhandledRejection', err => log('unhandled:', err?.message ?? err));
process.on('uncaughtException', err => log('uncaught:', err?.stack ?? err));

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.on(signal, () => {
    for (const s of open.values()) s.stopProcess();
    killAllTerminals();
    stopDesktop();
    process.exit(0);
  });
}
