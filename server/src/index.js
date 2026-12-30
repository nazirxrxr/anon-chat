// PN ROOM server, version 7.
// One Worker route ("/ws") hands every WebSocket to one Durable Object ("global"),
// which keeps the single shared chat room in SQLite storage.
//
// Wire format: every frame is a JSON object with a "t" field (the message type).
// Sender IDs never leave the server except in the admin list, and only to admin sockets.

const ALLOWED_ROOMS = new Set([
  'call-1', 'call-2', 'call-3', 'call-4', 'call-5',
  'video-1', 'video-2', 'video-3', 'video-4', 'video-5',
]);
const HOUR = 60 * 60 * 1000;
const DAY = 24 * HOUR;
const VISIBLE_MS = HOUR;          // normal messages disappear after 1 hour
const KEEP_MS = 7 * DAY;          // deleted and edited copies are kept 7 days
const TOKEN_MS = 30 * DAY;        // admin session lifetime
const TEXT_MAX = 3500;            // the page splits long text at 3000 characters
const IMG_MAX = 260000;           // photo as base64 text (about 190 KB of JPEG)
const IMG_RE = /^data:image\/jpeg;base64,[A-Za-z0-9+/=]+$/;
const FRAME_MAX = 300000;         // bigger frames are refused
const HIST_CAP = 3500000;         // bytes of history sent on connect
const CHAT_PER_MIN = 40;          // chat, edit and delete per socket per minute
const RELAY_PER_MIN = 600;        // call signalling relays per socket per minute
const FAIL_MAX = 10;              // wrong admin codes allowed per 15 minutes
const FAIL_WINDOW = 15 * 60 * 1000;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === '/ws') {
      if ((request.headers.get('Upgrade') || '').toLowerCase() !== 'websocket') {
        return new Response('Expected a WebSocket connection.\n', { status: 426 });
      }
      const stub = env.CHAT.get(env.CHAT.idFromName('global'));
      return stub.fetch(request);
    }
    if (url.pathname === '/') {
      return new Response('PN ROOM server is running.\n', {
        headers: { 'content-type': 'text/plain; charset=utf-8' },
      });
    }
    return new Response('Not found.\n', { status: 404 });
  },
};

export class ChatRoom {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.sql = state.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS msgs (
      id TEXT PRIMARY KEY,
      sid TEXT NOT NULL,
      name TEXT NOT NULL,
      ts INTEGER NOT NULL,
      kind TEXT NOT NULL,
      body TEXT NOT NULL,
      deleted INTEGER NOT NULL DEFAULT 0,
      dts INTEGER NOT NULL DEFAULT 0,
      edited INTEGER NOT NULL DEFAULT 0)`);
    this.sql.exec('CREATE INDEX IF NOT EXISTS msgs_ts ON msgs(ts)');
    this.sql.exec('CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT NOT NULL)');
  }

  async fetch(request) {
    if ((request.headers.get('Upgrade') || '').toLowerCase() !== 'websocket') {
      return new Response('Expected a WebSocket connection.\n', { status: 426 });
    }
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    this.state.acceptWebSocket(server);
    server.serializeAttachment({ id: '', name: '', admin: false, rooms: [], rc: 0, rt: 0, rr: 0, rrt: 0 });
    await this.scheduleAlarm();
    return new Response(null, { status: 101, webSocket: client });
  }

  // Runs every 10 minutes while someone is connected: drops old messages and expired admin tokens.
  async alarm() {
    this.purge();
    if (this.sockets().length > 0) {
      await this.state.storage.setAlarm(Date.now() + 10 * 60 * 1000);
    }
  }

  async scheduleAlarm() {
    const cur = await this.state.storage.getAlarm();
    if (!cur) {
      await this.state.storage.setAlarm(Date.now() + 10 * 60 * 1000);
    }
  }

  async webSocketMessage(ws, message) {
    if (typeof message !== 'string' || message.length > FRAME_MAX) {
      return this.err(ws, 'size', 'That message is too large.');
    }
    let d;
    try {
      d = JSON.parse(message);
    } catch (e) {
      return this.err(ws, 'json', 'Bad message.');
    }
    if (!d || typeof d !== 'object') return;
    const a = this.att(ws);
    try {
      switch (d.t) {
        case 'ping': this.send(ws, { t: 'pong' }); break;
        case 'hello': await this.hello(ws, a, d); break;
        case 'admin': await this.adminLogin(ws, a, d); break;
        case 'chat': this.chat(ws, a, d); break;
        case 'edit': this.edit(ws, a, d); break;
        case 'del': this.del(ws, a, d); break;
        case 'join': this.room(ws, a, d, true); break;
        case 'leave': this.room(ws, a, d, false); break;
        case 'rm': this.relay(ws, a, d); break;
        case 'adm_list': this.adminList(ws, a); break;
        default: break;
      }
    } finally {
      this.save(ws, a);
    }
  }

  webSocketClose(ws, code) {
    try { ws.close(code || 1000, 'bye'); } catch (e) { /* already closed */ }
    this.broadcastCounts(ws);
  }

  webSocketError(ws) {
    try { ws.close(1011, 'error'); } catch (e) { /* already closed */ }
    this.broadcastCounts(ws);
  }

  // ---- helpers ----

  att(ws) {
    const a = ws.deserializeAttachment();
    return a || { id: '', name: '', admin: false, rooms: [], rc: 0, rt: 0, rr: 0, rrt: 0 };
  }

  save(ws, a) {
    try {
      ws.serializeAttachment(a);
    } catch (e) {
      // socket already gone
    }
  }

  send(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
    } catch (e) {
      // socket already gone
    }
  }

  err(ws, code, msg) {
    this.send(ws, { t: 'err', code, msg });
  }

  allow(a, key, startKey, max) {
    const now = Date.now();
    if (now - (a[startKey] || 0) > 60000) {
      a[startKey] = now;
      a[key] = 0;
    }
    a[key] = (a[key] || 0) + 1;
    return a[key] <= max;
  }

  sockets() {
    return this.state.getWebSockets();
  }

  broadcast(obj, except) {
    for (const ws of this.sockets()) {
      if (ws !== except) this.send(ws, obj);
    }
  }

  one(id) {
    const rows = this.sql.exec(
      'SELECT id, sid, name, ts, kind, body, deleted, dts, edited FROM msgs WHERE id = ?', id
    ).toArray();
    return rows[0] || null;
  }

  // What one recipient sees: never the sender ID, only whether it is their own message.
  view(r, recipientId) {
    const out = { id: r.id, name: r.name, ts: r.ts, own: r.sid === recipientId, edited: !!r.edited };
    if (r.kind === 'img') out.img = r.body;
    else out.text = r.body;
    return out;
  }

  purge() {
    const now = Date.now();
    this.sql.exec('DELETE FROM msgs WHERE deleted = 0 AND ts < ?', now - VISIBLE_MS);
    this.sql.exec('DELETE FROM msgs WHERE deleted = 1 AND dts < ?', now - KEEP_MS);
    this.sql.exec("DELETE FROM kv WHERE k LIKE 'tok:%' AND CAST(v AS INTEGER) < ?", now);
  }

  history(recipientId) {
    const rows = this.sql.exec(
      'SELECT id, sid, name, ts, kind, body, edited FROM msgs WHERE deleted = 0 AND ts >= ? ORDER BY ts ASC LIMIT 300',
      Date.now() - VISIBLE_MS
    ).toArray();
    let total = 0;
    const out = [];
    for (const r of rows) {
      total += r.body.length;
      if (total > HIST_CAP) break;
      out.push(this.view(r, recipientId));
    }
    return out;
  }

  counts(exclude) {
    const c = {};
    for (const ws of this.sockets()) {
      if (ws === exclude) continue;
      for (const r of this.att(ws).rooms || []) {
        c[r] = (c[r] || 0) + 1;
      }
    }
    return c;
  }

  broadcastCounts(exclude) {
    this.broadcast({ t: 'counts', c: this.counts(exclude) }, exclude);
  }

  kvGet(k) {
    const rows = this.sql.exec('SELECT v FROM kv WHERE k = ?', k).toArray();
    return rows[0] ? rows[0].v : null;
  }

  kvPut(k, v) {
    this.sql.exec('INSERT OR REPLACE INTO kv (k, v) VALUES (?, ?)', k, v);
  }

  failCount() {
    const raw = this.kvGet('fails');
    let list = [];
    try {
      list = raw ? JSON.parse(raw) : [];
    } catch (e) {
      list = [];
    }
    const now = Date.now();
    return list.filter((t) => now - t < FAIL_WINDOW).length;
  }

  addFail() {
    const raw = this.kvGet('fails');
    let list = [];
    try {
      list = raw ? JSON.parse(raw) : [];
    } catch (e) {
      list = [];
    }
    const now = Date.now();
    list = list.filter((t) => now - t < FAIL_WINDOW);
    list.push(now);
    this.kvPut('fails', JSON.stringify(list.slice(-20)));
  }

  async tokenOk(tok) {
    if (!/^[a-f0-9]{64}$/.test(tok)) return false;
    const hash = await sha256hex(tok);
    const v = this.kvGet('tok:' + hash);
    return !!v && Number(v) > Date.now();
  }

  // ---- handlers ----

  async hello(ws, a, d) {
    const id = cleanId(d.id);
    if (!id) return this.err(ws, 'id', 'Bad id.');
    a.id = id;
    a.name = cleanName(d.name) || 'Guest';
    a.admin = typeof d.admtok === 'string' ? await this.tokenOk(d.admtok) : false;
    this.purge();
    this.send(ws, {
      t: 'welcome',
      admin: a.admin,
      hist: this.history(a.id),
      counts: this.counts(null),
      now: Date.now(),
    });
  }

  async adminLogin(ws, a, d) {
    if (this.failCount() >= FAIL_MAX) {
      return this.send(ws, { t: 'admin_no', why: 'wait' });
    }
    const want = this.env.ADMIN_CODE || '';
    if (!want) {
      return this.send(ws, { t: 'admin_no', why: 'notset' });
    }
    const code = typeof d.code === 'string' ? d.code : '';
    if (code.length > 200 || !safeEq(code, want)) {
      this.addFail();
      return this.send(ws, { t: 'admin_no', why: 'wrong' });
    }
    const token = randomHex(32);
    const hash = await sha256hex(token);
    this.kvPut('tok:' + hash, String(Date.now() + TOKEN_MS));
    a.admin = true;
    this.send(ws, { t: 'admin_ok', token });
  }

  chat(ws, a, d) {
    if (!a.id) return this.err(ws, 'hello', 'Say hello first.');
    if (!this.allow(a, 'rc', 'rt', CHAT_PER_MIN)) return this.err(ws, 'slow', 'Too many messages. Wait a moment.');
    const m = d.m && typeof d.m === 'object' ? d.m : {};
    const id = cleanMsgId(m.id);
    if (!id) return this.err(ws, 'id', 'Bad message id.');
    let kind;
    let body;
    if (typeof m.text === 'string') {
      kind = 'text';
      body = m.text;
      if (!body.trim()) return;
      if (body.length > TEXT_MAX) return this.err(ws, 'long', 'Message is too long.');
    } else if (typeof m.img === 'string') {
      if (m.img.length > IMG_MAX || !IMG_RE.test(m.img)) return this.err(ws, 'img', 'Photo is too large or not a JPEG.');
      kind = 'img';
      body = m.img;
    } else {
      return this.err(ws, 'bad', 'Empty message.');
    }
    const dup = this.one(id);
    if (dup) {
      // A resend of a message we already have: confirm it to the sender again, send nothing else.
      if (dup.sid === a.id) this.send(ws, { t: 'ack', id, ts: dup.ts });
      return;
    }
    const ts = Date.now();
    this.sql.exec(
      'INSERT INTO msgs (id, sid, name, ts, kind, body, deleted, dts, edited) VALUES (?, ?, ?, ?, ?, ?, 0, 0, 0)',
      id, a.id, a.name, ts, kind, body
    );
    this.purge();
    const row = { id, sid: a.id, name: a.name, ts, kind, body, edited: 0 };
    for (const other of this.sockets()) {
      if (other === ws) {
        this.send(ws, { t: 'ack', id, ts });
      } else {
        this.send(other, { t: 'chat', m: this.view(row, this.att(other).id) });
      }
    }
  }

  edit(ws, a, d) {
    if (!a.id) return this.err(ws, 'hello', 'Say hello first.');
    if (!this.allow(a, 'rc', 'rt', CHAT_PER_MIN)) return this.err(ws, 'slow', 'Too many messages. Wait a moment.');
    const id = cleanMsgId(d.id);
    const nid = cleanMsgId(d.nid);
    const text = typeof d.text === 'string' ? d.text : '';
    if (!id || !nid || !text.trim() || text.length > TEXT_MAX) return this.err(ws, 'bad', 'Bad edit.');
    const row = id ? this.one(id) : null;
    if (!row || row.deleted || row.kind !== 'text') return;
    if (row.sid !== a.id) return this.err(ws, 'forbidden', 'You can edit only your own messages.');
    if (this.one(nid)) return;
    const now = Date.now();
    // the old text is kept as a copy for the admin and leaves the chat for everyone
    this.sql.exec('UPDATE msgs SET deleted = 1, dts = ?, edited = 1 WHERE id = ?', now, id);
    this.sql.exec(
      'INSERT INTO msgs (id, sid, name, ts, kind, body, deleted, dts, edited) VALUES (?, ?, ?, ?, ?, ?, 0, 0, 1)',
      nid, row.sid, row.name, row.ts, 'text', text
    );
    this.purge();
    const fresh = { id: nid, sid: row.sid, name: row.name, ts: row.ts, kind: 'text', body: text, edited: 1 };
    for (const other of this.sockets()) {
      this.send(other, { t: 'edit', id, m: this.view(fresh, this.att(other).id) });
    }
  }

  del(ws, a, d) {
    if (!a.id) return this.err(ws, 'hello', 'Say hello first.');
    if (!this.allow(a, 'rc', 'rt', CHAT_PER_MIN)) return this.err(ws, 'slow', 'Too many messages. Wait a moment.');
    const id = cleanMsgId(d.id);
    const row = id ? this.one(id) : null;
    if (!row || row.deleted) return;
    if (row.sid !== a.id && !a.admin) {
      return this.err(ws, 'forbidden', 'You can delete only your own messages.');
    }
    this.sql.exec('UPDATE msgs SET deleted = 1, dts = ? WHERE id = ?', Date.now(), id);
    this.broadcast({ t: 'del', id });
  }

  room(ws, a, d, on) {
    const r = typeof d.room === 'string' ? d.room : '';
    if (!ALLOWED_ROOMS.has(r)) return;
    const set = new Set(a.rooms || []);
    if (on) set.add(r);
    else set.delete(r);
    a.rooms = [...set];
    this.save(ws, a);
    this.broadcastCounts(null);
  }

  // Call signalling: the payload is opaque to the server and goes to the other members of the room.
  relay(ws, a, d) {
    const r = typeof d.room === 'string' ? d.room : '';
    if (!(a.rooms || []).includes(r)) return;
    if (typeof d.d !== 'string' || d.d.length > 60000) return;
    if (!this.allow(a, 'rr', 'rrt', RELAY_PER_MIN)) return;
    for (const other of this.sockets()) {
      if (other === ws) continue;
      if ((this.att(other).rooms || []).includes(r)) {
        this.send(other, { t: 'rm', room: r, d: d.d });
      }
    }
  }

  adminList(ws, a) {
    if (!a.admin) return this.err(ws, 'forbidden', 'Admin only.');
    this.purge();
    const rows = this.sql.exec(
      'SELECT id, sid, name, ts, kind, body, deleted, dts, edited FROM msgs ORDER BY ts DESC LIMIT 400'
    ).toArray();
    let total = 0;
    const items = [];
    for (const r of rows) {
      let body = r.body;
      if (r.kind === 'img') {
        total += body.length;
        if (total > HIST_CAP) body = '';
      }
      items.push({
        id: r.id,
        sid: r.sid,
        name: r.name,
        ts: r.ts,
        kind: r.kind,
        body,
        deleted: !!r.deleted,
        edited: !!r.edited,
        dts: r.dts,
      });
    }
    this.send(ws, { t: 'adm_list', items });
  }
}

function cleanId(v) {
  return typeof v === 'string' && /^[A-Za-z0-9_-]{8,64}$/.test(v) ? v : '';
}

function cleanMsgId(v) {
  return typeof v === 'string' && /^[A-Za-z0-9_-]{6,64}$/.test(v) ? v : '';
}

function cleanName(v) {
  if (typeof v !== 'string') return '';
  const t = v.replace(/[\u0000-\u001f\u007f]/g, '').trim();
  return Array.from(t).slice(0, 40).join('');
}

function safeEq(a, b) {
  const enc = new TextEncoder();
  const x = enc.encode(a);
  const y = enc.encode(b);
  const n = Math.max(x.length, y.length);
  let diff = x.length ^ y.length;
  for (let i = 0; i < n; i++) {
    diff |= (x[i] || 0) ^ (y[i] || 0);
  }
  return diff === 0;
}

async function sha256hex(s) {
  const buf = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(s));
  return [...new Uint8Array(buf)].map((x) => x.toString(16).padStart(2, '0')).join('');
}

function randomHex(n) {
  const b = new Uint8Array(n);
  crypto.getRandomValues(b);
  return [...b].map((x) => x.toString(16).padStart(2, '0')).join('');
}
