#!/usr/bin/env node
/**
 * WhaleVC 同机双 Harness 消息桥 · 守护进程
 *
 * 单进程、只绑 loopback，持有唯一消息箱（SQLite）。各实例通过 mcp-shim.mjs
 * 用 TCP JSON-line 协议接入；身份由 token 决定，而不是请求体里的 sender。
 *
 * 启动：
 *   node bridge-daemon.mjs --port 8799 --db /root/.dsh-msg-bridge/msg.db \
 *        --tokens /root/.dsh-msg-bridge/tokens.json
 *
 * tokens.json 形如（只存 sha256，不存明文）：
 *   { "main": "<sha256hex>", "brain": "<sha256hex>", "auditor": "<sha256hex>" }
 */

import { createServer } from 'node:net';
import { DatabaseSync } from 'node:sqlite';
import { createHash, randomUUID, randomBytes } from 'node:crypto';
import { readFileSync, writeFileSync, mkdirSync, openSync, closeSync, unlinkSync } from 'node:fs';
import { dirname } from 'node:path';

const MAX_ROUND_TRIPS = 8;
const MAX_BODY_BYTES = 8 * 1024;
const MAX_INBOUND_BYTES = 64 * 1024; // 单条 TCP JSON 行上限

// 明确拒绝把密钥写进消息
const SECRET_PATTERNS = [
  /\bsk-[A-Za-z0-9_-]{16,}/,
  /\bBearer\s+[A-Za-z0-9._-]{16,}/i,
  /-----BEGIN [A-Z ]*PRIVATE KEY-----/,
  /\.git-credentials/i,
  /\bkeystore\b/i,
  /\bpassword\s*[:=]\s*\S+/i,
];

function parseArgs(argv) {
  const out = { port: 8799, db: '/root/.dsh-msg-bridge/msg.db', tokens: '/root/.dsh-msg-bridge/tokens.json', host: '127.0.0.1' };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--port') out.port = Number(argv[++i]);
    else if (a === '--db') out.db = argv[++i];
    else if (a === '--tokens') out.tokens = argv[++i];
    else if (a === '--host') out.host = argv[++i];
  }
  return out;
}

function sha256(s) {
  return createHash('sha256').update(s, 'utf8').digest('hex');
}

export function loadTokens(path) {
  const raw = JSON.parse(readFileSync(path, 'utf8'));
  const map = new Map();
  for (const [role, hash] of Object.entries(raw)) {
    if (typeof hash !== 'string' || !/^[0-9a-f]{64}$/.test(hash)) {
      throw new Error(`tokens.json: role ${role} 的哈希不是 64 位 hex`);
    }
    if (!['main', 'brain', 'auditor'].includes(role)) {
      throw new Error(`tokens.json: 未知角色 ${role}（只允许 main/brain/auditor）`);
    }
    map.set(hash, role);
  }
  return map;
}

/** 读取一次性配对码表；不存在时返回空表。 */
export function loadPairCodes(path) {
  try { return JSON.parse(readFileSync(path, 'utf8')); } catch { return {}; }
}

function scanSecret(text) {
  for (const re of SECRET_PATTERNS) {
    if (re.test(text)) return re.source;
  }
  return null;
}

export function openStore(dbPath) {
  mkdirSync(dirname(dbPath), { recursive: true });
  const db = new DatabaseSync(dbPath);
  db.exec(`
    PRAGMA journal_mode = WAL;
    PRAGMA busy_timeout = 5000;
    CREATE TABLE IF NOT EXISTS messages (
      task_id       TEXT PRIMARY KEY,
      sender_role   TEXT NOT NULL,
      recipient_role TEXT NOT NULL,
      kind          TEXT NOT NULL,
      body          TEXT NOT NULL,
      github_ref    TEXT,
      created_at    INTEGER NOT NULL,
      expires_at    INTEGER NOT NULL,
      status        TEXT NOT NULL,
      ack_at        INTEGER,
      reply_id      TEXT,
      parent_id     TEXT,
      round_trip    INTEGER NOT NULL DEFAULT 0
    );
    CREATE INDEX IF NOT EXISTS idx_recipient ON messages(recipient_role, status);
    CREATE TABLE IF NOT EXISTS consumed (
      idem_key TEXT PRIMARY KEY,
      task_id  TEXT NOT NULL,
      created_at INTEGER NOT NULL
    );
  `);
  return db;
}

function now() { return Date.now(); }

function expireSweep(db) {
  const t = now();
  db.prepare(`UPDATE messages SET status='expired' WHERE status IN ('queued','delivered','acknowledged') AND expires_at < ?`).run(t);
}

function requireRole(role) {
  if (!role) throw new Error('unauthorized: token 无效或缺失');
  return role;
}

function validateRecipient(to) {
  if (!['main', 'brain', 'auditor'].includes(to)) throw new Error('收件角色必须是 main/brain/auditor');
}

function getMessage(db, taskId) {
  return db.prepare(`SELECT * FROM messages WHERE task_id=?`).get(taskId);
}

function canSee(msg, role) {
  return msg && (msg.sender_role === role || msg.recipient_role === role);
}

/* ---------------------------- 业务操作 ---------------------------- */

export function sendTask(db, role, args) {
  requireRole(role);
  const to = args.to;
  validateRecipient(to);
  const kind = String(args.kind || 'task');
  if (!['task', 'question', 'notice'].includes(kind)) throw new Error('kind 必须是 task/question/notice');

  let body = String(args.body ?? '');
  if (body.length > MAX_BODY_BYTES) throw new Error('body 超过 8KB');
  const hit = scanSecret(body);
  if (hit) throw new Error('body 命中敏感信息模式，拒绝发送（不要通过消息桥传密钥）');

  const githubRef = args.github_ref ? String(args.github_ref) : null;
  if (githubRef && githubRef.length > 2048) throw new Error('github_ref 过长');

  // 幂等：同一 idem_key 不重复建
  const idem = args.idem_key ? String(args.idem_key) : null;
  if (idem) {
    const prev = db.prepare(`SELECT task_id FROM consumed WHERE idem_key=?`).get(idem);
    if (prev) return { task_id: prev.task_id, status: getMessage(db, prev.task_id).status, deduplicated: true };
  }

  const ttl = Math.min(Math.max(Number(args.ttl_sec ?? 86400), 60), 7 * 86400);
  const taskId = randomUUID();
  const t = now();

  let parentId = args.reply_to ? String(args.reply_to) : null;
  let round = 0;
  if (parentId) {
    const parent = getMessage(db, parentId);
    if (!parent) throw new Error('reply_to 指向的 task 不存在');
    if (!canSee(parent, role)) throw new Error('无权回复该 task');
    round = (parent.round_trip || 0) + 1;
    if (round > MAX_ROUND_TRIPS) {
      db.prepare(`UPDATE messages SET status='expired' WHERE task_id=?`).run(parentId);
      throw new Error(`往返次数超过上限 ${MAX_ROUND_TRIPS}，已转人工接管`);
    }
  }

  db.prepare(`INSERT INTO messages
    (task_id,sender_role,recipient_role,kind,body,github_ref,created_at,expires_at,status,parent_id,round_trip)
    VALUES (?,?,?,?,?,?,?,?,?,?,?)`)
    .run(taskId, role, to, kind, body, githubRef, t, t + ttl * 1000, 'queued', parentId, round);

  if (idem) db.prepare(`INSERT INTO consumed (idem_key,task_id,created_at) VALUES (?,?,?)`).run(idem, taskId, t);
  return { task_id: taskId, status: 'queued', round_trip: round };
}

export function listInbox(db, role, args) {
  requireRole(role);
  expireSweep(db);
  // 默认查询「待处理」= queued（未读新消息）+ delivered（已读未 ack）。
  // 关键：新消息插入时是 queued，若默认只查 delivered 会漏掉所有新任务。
  const status = args.status || 'pending';
  const limit = Math.min(Math.max(Number(args.limit ?? 20), 1), 50);
  let rows;
  if (status === 'pending' || status === 'all') {
    const cond = status === 'pending'
      ? "status IN ('queued','delivered')"
      : "1=1";
    rows = db.prepare(`SELECT task_id,sender_role,kind,substr(body,1,120) AS preview,created_at,expires_at,status
                       FROM messages WHERE recipient_role=? AND ${cond} ORDER BY created_at ASC LIMIT ?`)
      .all(role, limit);
  } else {
    rows = db.prepare(`SELECT task_id,sender_role,kind,substr(body,1,120) AS preview,created_at,expires_at,status
                       FROM messages WHERE recipient_role=? AND status=? ORDER BY created_at ASC LIMIT ?`)
      .all(role, status, limit);
  }
  return { role, status, messages: rows };
}

export function readMessage(db, role, args) {
  requireRole(role);
  expireSweep(db);
  const msg = getMessage(db, String(args.task_id || ''));
  if (!msg) throw new Error('task 不存在');
  if (!canSee(msg, role)) throw new Error('无权读取该消息');
  if (msg.status === 'queued') {
    db.prepare(`UPDATE messages SET status='delivered' WHERE task_id=? AND status='queued'`).run(msg.task_id);
    msg.status = 'delivered';
  }
  return msg;
}

export function ackMessage(db, role, args) {
  requireRole(role);
  expireSweep(db);
  const msg = getMessage(db, String(args.task_id || ''));
  if (!msg) throw new Error('task 不存在');
  if (msg.recipient_role !== role) throw new Error('只有收件方可以 ack');
  if (['queued', 'delivered'].includes(msg.status)) {
    db.prepare(`UPDATE messages SET status='acknowledged', ack_at=? WHERE task_id=?`).run(now(), msg.task_id);
  }
  return { task_id: msg.task_id, status: getMessage(db, msg.task_id).status };
}

export function replyMessage(db, role, args) {
  requireRole(role);
  expireSweep(db);
  const taskId = String(args.task_id || '');
  const body = String(args.body ?? '');
  if (!body) throw new Error('回复正文为空');
  const hit = scanSecret(body);
  if (hit) throw new Error('回复命中敏感信息模式，拒绝发送');

  // 原子抢占：用条件 UPDATE 把「未回复」变「已回复」，changes 决定谁赢。
  // SQLite 的 BEGIN IMMEDIATE + busy_timeout 保证多进程并发下只有一个成功。
  db.exec('BEGIN IMMEDIATE');
  try {
    const parent = getMessage(db, taskId);
    if (!parent) throw new Error('task 不存在');
    if (parent.recipient_role !== role) throw new Error('只有收件方可以回复');
    if (parent.status === 'expired') throw new Error('任务已过期');
    if ((parent.round_trip || 0) + 1 > MAX_ROUND_TRIPS) {
      db.prepare("UPDATE messages SET status='expired' WHERE task_id=?").run(taskId);
      db.exec('COMMIT');
      throw new Error(`往返次数超过上限 ${MAX_ROUND_TRIPS}，已转人工接管`);
    }

    const claim = db.prepare(
      "UPDATE messages SET status='replied' WHERE task_id=? AND status IN ('queued','delivered','acknowledged')"
    ).run(taskId);
    if (claim.changes === 0) {
      const cur = getMessage(db, taskId);
      db.exec('COMMIT');
      return { task_id: taskId, status: 'replied', reply_id: cur.reply_id, duplicate: true };
    }

    const childId = randomUUID();
    const t = now();
    db.prepare(`INSERT INTO messages
      (task_id,sender_role,recipient_role,kind,body,github_ref,created_at,expires_at,status,parent_id,round_trip)
      VALUES (?,?,?,?,?,?,?,?,?,?,?)`)
      .run(childId, role, parent.sender_role, 'notice', body, args.github_ref ? String(args.github_ref) : null,
           t, t + 86400 * 1000, 'queued', taskId, (parent.round_trip || 0) + 1);
    db.prepare('UPDATE messages SET reply_id=? WHERE task_id=?').run(childId, taskId);
    db.exec('COMMIT');
    return { task_id: taskId, status: 'replied', reply_id: childId };
  } catch (e) {
    try { db.exec('ROLLBACK'); } catch {}
    throw e;
  }
}

export function getTaskStatus(db, role, args) {
  requireRole(role);
  expireSweep(db);
  const msg = getMessage(db, String(args.task_id || ''));
  if (!msg) throw new Error('task 不存在');
  if (!canSee(msg, role)) throw new Error('无权查看该任务');
  return {
    task_id: msg.task_id,
    sender_role: msg.sender_role,
    recipient_role: msg.recipient_role,
    kind: msg.kind,
    status: msg.status,
    created_at: msg.created_at,
    expires_at: msg.expires_at,
    ack_at: msg.ack_at,
    reply_id: msg.reply_id,
    round_trip: msg.round_trip,
  };
}

// 简单节流：每分钟最多 5 次配对失败，防止暴力猜码
let pairFails = [];
function pairThrottle() {
  const t = Date.now();
  pairFails = pairFails.filter((x) => t - x < 60000);
  if (pairFails.length >= 5) throw new Error('配对尝试过于频繁，请稍后再试');
}
function sleepMs(ms) { try { Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms); } catch {} }
function withFileLock(lockPath, fn) {
  let fd;
  for (let i = 0; i < 100; i++) {
    try { fd = openSync(lockPath, 'wx'); break; } catch (e) {
      if (e.code !== 'EEXIST') throw e;
      sleepMs(20);
    }
  }
  if (fd === undefined) throw new Error('配对锁超时');
  try { return fn(); } finally { try { closeSync(fd); } catch {} try { unlinkSync(lockPath); } catch {} }
}

/**
 * 验证并消费配对码、轮换 token —— 整个过程放在跨进程文件锁里，
 * 保证同一个码最多成功一次，避免两个并发 pair 各自生成不同 token。
 */
function pairRole(tokens, pairCtx, args) {
  if (!pairCtx) throw new Error('pair 未启用');
  const raw = String(args.code || '');
  if (!raw) throw new Error('缺少配对码');
  return withFileLock(pairCtx.codesPath + '.lock', () => {
    pairThrottle();
    const codes = loadPairCodes(pairCtx.codesPath);
    const entry = codes[raw];
    if (!entry) { pairFails.push(Date.now()); throw new Error('配对码无效'); }
    if (Number(entry.expires || 0) < Date.now()) { pairFails.push(Date.now()); throw new Error('配对码已过期'); }
    const role = entry.role;
    if (!['main', 'brain', 'auditor'].includes(role)) throw new Error('配对码角色非法');

    // 先消费配对码（同一把锁内），再轮换 token
    delete codes[raw];
    writeFileSync(pairCtx.codesPath, JSON.stringify(codes, null, 2) + '\n', { mode: 0o600 });

    const token = randomBytes(32).toString('base64url');
    const hash = sha256(token);
    const cur = JSON.parse(readFileSync(pairCtx.tokensPath, 'utf8'));
    cur[role] = hash;
    writeFileSync(pairCtx.tokensPath, JSON.stringify(cur, null, 2) + '\n', { mode: 0o600 });

    for (const [h, r] of [...tokens.entries()]) if (r === role) tokens.delete(h);
    tokens.set(hash, role);

    return { ok: true, result: { role, token } };
  });
}

const HANDLERS = {
  send_task: sendTask,
  list_inbox: listInbox,
  read_message: readMessage,
  ack_message: ackMessage,
  reply_message: replyMessage,
  get_task_status: getTaskStatus,
};

export function handle(db, tokens, req, pairCtx) {
  try {
    if (!req || typeof req.op !== 'string') throw new Error('bad request');
    if (req.op === 'pair') return pairRole(tokens, pairCtx, req.args || {});
    const role = tokens.get(sha256(String(req.token ?? '')));
    if (!role) throw new Error('unauthorized: token 无效或缺失');
    const fn = HANDLERS[req.op];
    if (!fn) throw new Error(`未知操作 ${req.op}`);
    const result = fn(db, role, req.args || {});
    return { ok: true, result };
  } catch (e) {
    return { ok: false, error: String(e.message || e) };
  }
}

export function startServer({ port, host, db, tokens, pairCtx }) {
  const server = createServer((sock) => {
    let buf = '';
    let httpChecked = false;
    sock.on('data', (chunk) => {
      buf += chunk.toString('utf8');
      if (buf.length > MAX_INBOUND_BYTES) { sock.destroy(); return; }
      // 兼容用 HTTP GET /health 探活（例如 curl）。本服务主协议是 TCP JSON-line，
      // 但 /health 返回 200 + JSON，避免探活被误判成「bad json」。
      if (!httpChecked) {
        httpChecked = true;
        if (/^(GET|HEAD|POST) /.test(buf)) {
          const body = JSON.stringify({ ok: true, service: 'dsh-msg-bridge', protocol: 'tcp-jsonline', time: Date.now() });
          sock.write(`HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${Buffer.byteLength(body)}\r\nConnection: close\r\n\r\n${body}`);
          sock.end();
          return;
        }
      }
      let idx;
      while ((idx = buf.indexOf('\n')) >= 0) {
        const line = buf.slice(0, idx); buf = buf.slice(idx + 1);
        if (!line.trim()) continue;
        let req;
        try { req = JSON.parse(line); } catch { sock.write(JSON.stringify({ ok: false, error: 'bad json' }) + '\n'); continue; }
        const res = handle(db, tokens, req, pairCtx);
        sock.write(JSON.stringify(res) + '\n');
      }
    });
    sock.on('error', () => {});
  });
  return new Promise((resolve) => server.listen(port, host, () => resolve(server)));
}

/* ---------------------------- CLI 入口 ---------------------------- */

if (import.meta.url === `file://${process.argv[1]}`) {
  const cfg = parseArgs(process.argv.slice(2));
  const db = openStore(cfg.db);
  const tokens = loadTokens(cfg.tokens);
  const pairCtx = {
    tokensPath: cfg.tokens,
    codesPath: cfg.tokens.replace(/tokens\.json$/, 'pair-codes.json'),
  };
  startServer({ port: cfg.port, host: cfg.host, db, tokens, pairCtx }).then(() => {
    console.log(`[dsh-msg-bridge] listening on ${cfg.host}:${cfg.port} db=${cfg.db}`);
  });
}
