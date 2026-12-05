#!/usr/bin/env node
/**
 * 消息桥事件看门狗（零模型成本）
 *
 * 它以固定间隔**只读 SQLite**，发现发给本角色的新消息（queued）时，
 * 调用一次外部命令（默认打印），由外部命令决定如何"唤醒"处理者。
 *
 * 关键点：看门狗本身不调用任何模型；只有真的有新消息时才触发一次处理，
 * 所以 token 成本与"消息条数"成正比，而不是与"运行时长"成正比。
 *
 * 用法：
 *   node watcher.mjs --role main --dir /root/.dsh-msg-bridge \
 *        --interval 2 --on-message '/path/to/handle.sh'
 *
 * 环境变量传给 on-message 命令：
 *   DSH_MSG_TASK_ID  新消息 task_id
 *   DSH_MSG_FROM     发送方角色
 *   DSH_MSG_PREVIEW  正文前 200 字
 *
 * 状态文件记录已触发过的 task_id，避免重复唤醒。
 */

import { DatabaseSync } from 'node:sqlite';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { spawn } from 'node:child_process';
import { connect } from 'node:net';

const args = process.argv.slice(2);
const opt = { role: 'main', dir: '/root/.dsh-msg-bridge', interval: 5, onMessage: 'echo', db: null, daemon: null, tokenFile: null, skipBacklog: false };
for (let i = 0; i < args.length; i++) {
  const a = args[i];
  if (a === '--role') opt.role = args[++i];
  else if (a === '--dir') opt.dir = args[++i];
  else if (a === '--interval') opt.interval = Number(args[++i]);
  else if (a === '--on-message') opt.onMessage = args[++i];
  else if (a === '--db') opt.db = args[++i];
  else if (a === '--daemon') opt.daemon = args[++i];
  else if (a === '--token-file') opt.tokenFile = args[++i];
  else if (a === '--skip-backlog') opt.skipBacklog = true;
}
let firstTick = true;
const DB = opt.db || join(opt.dir, 'msg.db');
const STATE = join(opt.dir, `watcher-${opt.role}.state`);

function loadState() {
  try { return new Set(JSON.parse(readFileSync(STATE, 'utf8'))); } catch { return new Set(); }
}
function saveState(set) {
  try { writeFileSync(STATE, JSON.stringify([...set].slice(-2000)), { mode: 0o600 }); } catch {}
}

function runHandler(taskId, from, preview) {
  const child = spawn(opt.onMessage, [], {
    shell: true,
    detached: true,
    stdio: 'inherit',
    env: { ...process.env, DSH_MSG_TASK_ID: taskId, DSH_MSG_FROM: from, DSH_MSG_PREVIEW: preview },
  });
  child.unref();
}

const seen = loadState();

/** 远程模式：通过 daemon 的 TCP JSON-line 查收件箱，不需要本地消息库。 */
function daemonRpc(op, args) {
  return new Promise((resolve, reject) => {
    const [host, port] = opt.daemon.split(':');
    const token = opt.tokenFile ? readFileSync(opt.tokenFile, 'utf8').trim() : (process.env.DSH_MSG_TOKEN || '');
    const sock = connect(Number(port), host);
    let buf = '';
    sock.setTimeout(8000, () => { sock.destroy(); reject(new Error('daemon 超时')); });
    sock.on('connect', () => sock.write(JSON.stringify({ op, token, args }) + '\n'));
    sock.on('data', (c) => {
      buf += c.toString('utf8');
      const i = buf.indexOf('\n');
      if (i >= 0) { try { sock.destroy(); resolve(JSON.parse(buf.slice(0, i))); } catch (e) { reject(e); } }
    });
    sock.on('error', reject);
  });
}

let db = null;
if (!opt.daemon) {
  try { db = new DatabaseSync(DB); } catch (e) {
    console.error(`[watcher] 打不开消息库 ${DB}: ${e.message}`);
    console.error('[watcher] 若消息库在另一个 App，请改用 --daemon 127.0.0.1:8799 --token-file <你自己 token>');
    process.exit(1);
  }
}

console.log(`[watcher] role=${opt.role} ${opt.daemon ? 'daemon=' + opt.daemon : 'db=' + DB} interval=${opt.interval}s on-message=${opt.onMessage}`);
console.log('[watcher] 只看队列、不调模型；仅新消息触发一次外部命令。');

async function tickRemote() {
  try {
    const res = await daemonRpc('list_inbox', { status: 'queued', limit: 50 });
    if (!res.ok) { console.error(`[watcher] daemon 返回错误: ${res.error}`); return; }
    for (const m of res.result.messages || []) {
      if (seen.has(m.task_id)) continue;
      seen.add(m.task_id);
      saveState(seen);
      if (firstTick && opt.skipBacklog) { console.log(`[watcher] 跳过存量 ${m.task_id}`); continue; }
      console.log(`[watcher] 新消息 ${m.task_id} from=${m.sender_role}`);
      runHandler(m.task_id, m.sender_role, m.preview || '');
    }
  } catch (e) {
    console.error(`[watcher] 轮询 daemon 出错: ${e.message}`);
  }
}

function tickLocal() {
  try {
    const rows = db.prepare(
      `SELECT task_id, sender_role, substr(body,1,200) AS preview
       FROM messages WHERE recipient_role=? AND status='queued' ORDER BY created_at ASC`
    ).all(opt.role);
    for (const r of rows) {
      if (seen.has(r.task_id)) continue;
      seen.add(r.task_id);
      saveState(seen);
      if (firstTick && opt.skipBacklog) { console.log(`[watcher] 跳过存量 ${r.task_id}`); continue; }
      console.log(`[watcher] 新消息 ${r.task_id} from=${r.sender_role}`);
      runHandler(r.task_id, r.sender_role, r.preview);
    }
  } catch (e) {
    console.error(`[watcher] 轮询出错: ${e.message}`);
  }
}

function tick() {
  if (opt.daemon) tickRemote(); else tickLocal();
  firstTick = false;
}

tick();
setInterval(tick, Math.max(1, opt.interval) * 1000);
