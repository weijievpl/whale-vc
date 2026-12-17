#!/usr/bin/env node
/**
 * WhaleVC 同机双 Harness 消息桥 · MCP stdio 适配器
 *
 * 由各 DSH 实例的 dsh-mcp-client 以 stdio 方式拉起。它只做一件事：
 * 把 MCP tools/call 转发给本机 loopback 上的 bridge-daemon（TCP JSON-line），
 * 并把 identity 交给 daemon 用 token 判定（本进程不信任任何 sender 字段）。
 *
 * 环境变量：
 *   DSH_MSG_TOKEN   本实例角色的 token（main / brain / auditor 之一）
 *   DSH_MSG_DAEMON  daemon 地址，默认 127.0.0.1:8799
 */

import { createInterface } from 'node:readline';
import { connect } from 'node:net';
import { readFileSync, writeFileSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

// 优先从 token 文件读（600，按 profile 各自一份），其次环境变量。
// 两者都不打印到 stdout/stderr。
function loadToken() {
  const f = process.env.DSH_MSG_TOKEN_FILE;
  if (f) {
    try {
      const t = readFileSync(f, 'utf8').trim();
      if (t) return t;
    } catch (e) {
      process.stderr.write(`[mcp-shim] 读取 DSH_MSG_TOKEN_FILE 失败: ${e.message}\n`);
    }
  }
  return process.env.DSH_MSG_TOKEN || '';
}

function pairExchange(code) {
  return new Promise((resolve, reject) => {
    const sock = connect(Number(DPORT), DHOST);
    let buf = '';
    sock.setTimeout(15000, () => { sock.destroy(); reject(new Error('pair 超时')); });
    sock.on('connect', () => sock.write(JSON.stringify({ op: 'pair', args: { code } }) + '\n'));
    sock.on('data', (c) => {
      buf += c.toString('utf8');
      const i = buf.indexOf('\n');
      if (i >= 0) { try { sock.destroy(); resolve(JSON.parse(buf.slice(0, i))); } catch (e) { reject(e); } }
    });
    sock.on('error', reject);
  });
}

let TOKEN = loadToken();
const DAEMON = process.env.DSH_MSG_DAEMON || '127.0.0.1:8799';
const [DHOST, DPORT] = DAEMON.split(':');
const HERE = dirname(fileURLToPath(import.meta.url));

const TOOLS = [
  {
    name: 'send_task',
    description: '给另一个角色发送任务/问题/通知，返回唯一 task_id。发送方由本实例 token 决定。',
    inputSchema: {
      type: 'object',
      properties: {
        to: { type: 'string', enum: ['main', 'brain', 'auditor'] },
        kind: { type: 'string', enum: ['task', 'question', 'notice'] },
        body: { type: 'string' },
        github_ref: { type: 'string' },
        ttl_sec: { type: 'number' },
        idem_key: { type: 'string' },
        reply_to: { type: 'string' },
      },
      required: ['to', 'body'],
    },
  },
  {
    name: 'list_inbox',
    description: '列出发给本角色的消息。',
    inputSchema: {
      type: 'object',
      properties: {
        status: { type: 'string', enum: ['queued', 'delivered', 'acknowledged', 'replied', 'expired'] },
        limit: { type: 'number' },
      },
    },
  },
  {
    name: 'read_message',
    description: '读取一条发给本角色的消息全文。',
    inputSchema: { type: 'object', properties: { task_id: { type: 'string' } }, required: ['task_id'] },
  },
  {
    name: 'ack_message',
    description: '确认收到某条消息（幂等）。',
    inputSchema: { type: 'object', properties: { task_id: { type: 'string' } }, required: ['task_id'] },
  },
  {
    name: 'reply_message',
    description: '回复某条消息，关联原 task_id。',
    inputSchema: {
      type: 'object',
      properties: { task_id: { type: 'string' }, body: { type: 'string' }, github_ref: { type: 'string' } },
      required: ['task_id', 'body'],
    },
  },
  {
    name: 'get_task_status',
    description: '查看任务状态（queued/delivered/acknowledged/replied/expired）。',
    inputSchema: { type: 'object', properties: { task_id: { type: 'string' } }, required: ['task_id'] },
  },
];

/**
 * daemon 可能随引擎/proot 重启而消失。首次连接被拒时，自动以脱离进程组的
 * 方式拉起一个（不随 shim 退出而死）。这样重启引擎后第一次调用工具即可自愈，
 * 不必手工跑 start-bridge.sh。
 */
function ensureDaemon() {
  if (process.env.DSH_MSG_NO_AUTOSTART === '1') return;
  const dir = process.env.DSH_MSG_DIR || '/root/.dsh-msg-bridge';
  try {
    const child = spawn(process.execPath, [
      join(HERE, 'bridge-daemon.mjs'),
      '--port', String(DPORT),
      '--db', join(dir, 'msg.db'),
      '--tokens', join(dir, 'tokens.json'),
    ], { detached: true, stdio: 'ignore', env: process.env });
    child.unref();
    try { writeFileSync(join(dir, 'daemon.pid'), String(child.pid)); } catch {}
  } catch (e) {
    process.stderr.write(`[mcp-shim] 自动拉起 daemon 失败: ${e.message}\n`);
  }
}

function sleep(ms) { return new Promise((r) => setTimeout(r, ms)); }

function forward(op, args, retried = false) {
  return new Promise((resolve, reject) => {
    const sock = connect(Number(DPORT), DHOST);
    let buf = '';
    const done = (fn, v) => { try { sock.destroy(); } catch {} fn(v); };
    sock.setTimeout(15000, () => done(reject, new Error('daemon 超时')));
    sock.on('connect', () => sock.write(JSON.stringify({ op, token: TOKEN, args }) + '\n'));
    sock.on('data', (c) => {
      buf += c.toString('utf8');
      const i = buf.indexOf('\n');
      if (i >= 0) {
        const line = buf.slice(0, i);
        try { done(resolve, JSON.parse(line)); } catch (e) { done(reject, e); }
      }
    });
    sock.on('error', async (e) => {
      if (!retried && (e.code === 'ECONNREFUSED' || e.code === 'ECONNRESET')) {
        try { sock.destroy(); } catch {}
        ensureDaemon();
        await sleep(500);
        try { resolve(await forward(op, args, true)); } catch (e2) { reject(e2); }
        return;
      }
      done(reject, e);
    });
  });
}

function send(obj) {
  process.stdout.write(JSON.stringify(obj) + '\n');
}

const cancelled = new Set();

async function handle(msg) {
  const { id, method, params } = msg;

  if (method === 'notifications/cancelled') {
    const rid = params?.requestId;
    if (rid !== undefined) cancelled.add(String(rid));
    return;
  }
  if (method === 'resources/list') { send({ jsonrpc: '2.0', id, result: { resources: [] } }); return; }
  if (method === 'prompts/list') { send({ jsonrpc: '2.0', id, result: { prompts: [] } }); return; }
  if (method === 'logging/setLevel') { send({ jsonrpc: '2.0', id, result: {} }); return; }

  if (method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id,
      result: {
        protocolVersion: params?.protocolVersion || '2025-06-18',
        capabilities: { tools: {} },
        serverInfo: { name: 'whalemsg', version: '0.1.0' },
      },
    });
    return;
  }
  if (method === 'notifications/initialized' || method === 'initialized') return;
  if (method === 'ping') { send({ jsonrpc: '2.0', id, result: {} }); return; }
  if (method === 'tools/list') { send({ jsonrpc: '2.0', id, result: { tools: TOOLS } }); return; }

  if (method === 'tools/call') {
    const name = params?.name;
    const args = params?.arguments || {};
    const progressToken = params?._meta?.progressToken;
    if (!TOOLS.some((t) => t.name === name)) {
      send({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: `未知工具 ${name}` }], isError: true } });
      return;
    }
    if (progressToken !== undefined) {
      send({ jsonrpc: '2.0', method: 'notifications/progress', params: { progressToken, progress: 0, total: 1 } });
    }
    try {
      const res = await forward(name, args);
      // 已被客户端取消：不再回 result，避免对已取消请求写回复
      if (cancelled.has(String(id))) { cancelled.delete(String(id)); return; }
      if (progressToken !== undefined) {
        send({ jsonrpc: '2.0', method: 'notifications/progress', params: { progressToken, progress: 1, total: 1 } });
      }
      if (!res.ok) {
        send({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: `错误: ${res.error}` }], isError: true } });
      } else {
        send({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: JSON.stringify(res.result) }], isError: false } });
      }
    } catch (e) {
      send({ jsonrpc: '2.0', id, result: { content: [{ type: 'text', text: `桥接失败: ${e.message}` }], isError: true } });
    }
    return;
  }

  send({ jsonrpc: '2.0', id, error: { code: -32601, message: `method not found: ${method}` } });
}

async function ensureToken() {
  if (TOKEN) return;
  const code = process.env.DSH_MSG_PAIR_CODE;
  if (!code) return;
  try {
    const res = await pairExchange(code);
    if (res.ok && res.result?.token) {
      TOKEN = res.result.token;
      const f = process.env.DSH_MSG_TOKEN_FILE;
      if (f) { try { writeFileSync(f, TOKEN + '\n', { mode: 0o600 }); } catch {} }
      process.stderr.write(`[mcp-shim] 配对成功，角色=${res.result.role}\n`);
    } else {
      process.stderr.write(`[mcp-shim] 配对失败: ${res.error}\n`);
    }
  } catch (e) {
    process.stderr.write(`[mcp-shim] 配对异常: ${e.message}\n`);
  }
}

await ensureToken();

const rl = createInterface({ input: process.stdin });
rl.on('line', (line) => {
  const s = line.trim();
  if (!s) return;
  let msg;
  try { msg = JSON.parse(s); } catch { return; }
  handle(msg).catch(() => {});
});
