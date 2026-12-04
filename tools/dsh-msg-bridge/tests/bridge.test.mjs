import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { mkdtempSync, writeFileSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { createHash } from 'node:crypto';
import { fileURLToPath } from 'node:url';

import { openStore, loadTokens, handle } from '../bridge-daemon.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
const ROOT = join(HERE, '..');
const sha = (s) => createHash('sha256').update(s, 'utf8').digest('hex');

const TOKENS = { main: 'tok-main', brain: 'tok-brain', auditor: 'tok-auditor' };

function freshStore() {
  const dir = mkdtempSync(join(tmpdir(), 'dshmsg-'));
  const dbPath = join(dir, 'msg.db');
  const tokensPath = join(dir, 'tokens.json');
  const map = {};
  for (const [role, tok] of Object.entries(TOKENS)) map[role] = sha(tok);
  writeFileSync(tokensPath, JSON.stringify(map));
  const db = openStore(dbPath);
  const tokens = loadTokens(tokensPath);
  return { dir, dbPath, tokensPath, db, tokens };
}

function call(ctx, role, op, args = {}) {
  return handle(ctx.db, ctx.tokens, { op, token: TOKENS[role], args });
}

/* ----------------------------- 单元测试 ----------------------------- */

test('A→B→A：发送、列出、读取、确认、回复、查状态', () => {
  const ctx = freshStore();
  const sent = call(ctx, 'main', 'send_task', { to: 'brain', kind: 'task', body: '检查路由文档' });
  assert.equal(sent.ok, true);
  const id = sent.result.task_id;

  const inbox = call(ctx, 'brain', 'list_inbox', { status: 'queued' });
  assert.equal(inbox.result.messages.length, 1);

  const read = call(ctx, 'brain', 'read_message', { task_id: id });
  assert.equal(read.result.body, '检查路由文档');
  assert.equal(read.result.status, 'delivered');

  const ack1 = call(ctx, 'brain', 'ack_message', { task_id: id });
  const ack2 = call(ctx, 'brain', 'ack_message', { task_id: id }); // 幂等
  assert.equal(ack1.result.status, 'acknowledged');
  assert.equal(ack2.result.status, 'acknowledged');

  const reply = call(ctx, 'brain', 'reply_message', { task_id: id, body: '已完成' });
  assert.equal(reply.result.status, 'replied');

  const st = call(ctx, 'main', 'get_task_status', { task_id: id });
  assert.equal(st.result.status, 'replied');
  assert.equal(st.result.reply_id, reply.result.reply_id);
});

test('身份由 token 决定：伪造 sender 字段无效', () => {
  const ctx = freshStore();
  const sent = call(ctx, 'main', 'send_task', { to: 'brain', body: 'x', sender: 'brain' });
  assert.equal(sent.ok, true);
  const msg = call(ctx, 'brain', 'read_message', { task_id: sent.result.task_id });
  assert.equal(msg.result.sender_role, 'main'); // 仍是 main，未被伪造
});

test('角色隔离：auditor 读不到 main↔brain 的消息', () => {
  const ctx = freshStore();
  const sent = call(ctx, 'main', 'send_task', { to: 'brain', body: '秘密?不是密钥' });
  const r = call(ctx, 'auditor', 'read_message', { task_id: sent.result.task_id });
  assert.equal(r.ok, false);
  assert.match(r.error, /无权/);
});

test('敏感信息拒绝：body 含 sk- 密钥不发', () => {
  const ctx = freshStore();
  const r = call(ctx, 'main', 'send_task', { to: 'brain', body: 'key=sk-ABCDEFGHIJKLMNOPQRST' });
  assert.equal(r.ok, false);
  assert.match(r.error, /敏感/);
});

test('无效 token 被拒', () => {
  const ctx = freshStore();
  const r = handle(ctx.db, ctx.tokens, { op: 'list_inbox', token: 'wrong', args: {} });
  assert.equal(r.ok, false);
  assert.match(r.error, /unauthorized/);
});

test('TTL 过期：过期后状态变 expired', () => {
  const ctx = freshStore();
  const sent = call(ctx, 'main', 'send_task', { to: 'brain', body: '会过期' });
  const id = sent.result.task_id;
  // 直接把到期时间改到过去，模拟时间流逝
  ctx.db.prepare('UPDATE messages SET expires_at=? WHERE task_id=?').run(Date.now() - 1000, id);
  const st = call(ctx, 'main', 'get_task_status', { task_id: id });
  assert.equal(st.result.status, 'expired');
});

test('幂等投递：同 idem_key 不产生第二条', () => {
  const ctx = freshStore();
  const a = call(ctx, 'main', 'send_task', { to: 'brain', body: 'x', idem_key: 'k1' });
  const b = call(ctx, 'main', 'send_task', { to: 'brain', body: 'x', idem_key: 'k1' });
  assert.equal(a.result.task_id, b.result.task_id);
  assert.equal(b.result.deduplicated, true);
  const cnt = ctx.db.prepare('SELECT COUNT(*) AS n FROM messages').get().n;
  assert.equal(cnt, 1);
});

test('循环上限：往返超过 8 次被拦截', () => {
  const ctx = freshStore();
  let id = call(ctx, 'main', 'send_task', { to: 'brain', body: 'round0' }).result.task_id;
  let sender = 'brain', recipient = 'main';
  for (let i = 1; i <= 8; i++) {
    const r = call(ctx, sender, 'reply_message', { task_id: id, body: `round${i}` });
    assert.equal(r.ok, true, `round ${i} 应成功`);
    id = r.result.reply_id;
    [sender, recipient] = [recipient, sender];
  }
  // 第 9 次应被拒
  const over = call(ctx, sender, 'reply_message', { task_id: id, body: 'round9' });
  assert.equal(over.ok, false);
  assert.match(over.error, /往返次数超过上限/);
});

/* --------------------------- 协议级集成测试 --------------------------- */

function rpcClient(shimPath, env) {
  const child = spawn(process.execPath, [shimPath], { env: { ...process.env, ...env }, stdio: ['pipe', 'pipe', 'inherit'] });
  const pending = new Map();
  let buf = '';
  child.stdout.on('data', (c) => {
    buf += c.toString('utf8');
    let i;
    while ((i = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, i); buf = buf.slice(i + 1);
      if (!line.trim()) continue;
      const msg = JSON.parse(line);
      if (msg.id && pending.has(msg.id)) { pending.get(msg.id)(msg); pending.delete(msg.id); }
    }
  });
  let seq = 0;
  return {
    child,
    request(method, params) {
      const id = ++seq;
      return new Promise((resolve) => { pending.set(id, resolve); child.stdin.write(JSON.stringify({ jsonrpc: '2.0', id, method, params }) + '\n'); });
    },
    close() { child.stdin.end(); child.kill(); },
  };
}

test('协议集成：两个 stdio 客户端经 daemon 完成 A→B→A（模拟客户端）', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'dshmsg-int-'));
  const tokensPath = join(dir, 'tokens.json');
  const map = {}; for (const [r, t] of Object.entries(TOKENS)) map[r] = sha(t);
  writeFileSync(tokensPath, JSON.stringify(map));
  const port = 18000 + Math.floor(Math.random() * 2000);

  const daemon = spawn(process.execPath, [join(ROOT, 'bridge-daemon.mjs'), '--port', String(port), '--db', join(dir, 'msg.db'), '--tokens', tokensPath], { stdio: ['ignore', 'pipe', 'inherit'] });
  await new Promise((res) => daemon.stdout.once('data', res));

  const A = rpcClient(join(ROOT, 'mcp-shim.mjs'), { DSH_MSG_TOKEN: TOKENS.main, DSH_MSG_DAEMON: `127.0.0.1:${port}` });
  const B = rpcClient(join(ROOT, 'mcp-shim.mjs'), { DSH_MSG_TOKEN: TOKENS.brain, DSH_MSG_DAEMON: `127.0.0.1:${port}` });
  try {
    await A.request('initialize', { protocolVersion: '2025-06-18' });
    const tools = await A.request('tools/list', {});
    assert.equal(tools.result.tools.length, 6);

    const sent = await A.request('tools/call', { name: 'send_task', arguments: { to: 'brain', body: '集成测试任务' } });
    const payload = JSON.parse(sent.result.content[0].text);
    const id = payload.task_id;

    const inbox = await B.request('tools/call', { name: 'list_inbox', arguments: { status: 'queued' } });
    assert.equal(JSON.parse(inbox.result.content[0].text).messages.length, 1);

    await B.request('tools/call', { name: 'read_message', arguments: { task_id: id } });
    await B.request('tools/call', { name: 'ack_message', arguments: { task_id: id } });
    await B.request('tools/call', { name: 'reply_message', arguments: { task_id: id, body: '收到并完成' } });

    const st = await A.request('tools/call', { name: 'get_task_status', arguments: { task_id: id } });
    assert.equal(JSON.parse(st.result.content[0].text).status, 'replied');
  } finally {
    A.close(); B.close(); daemon.kill();
  }
});
