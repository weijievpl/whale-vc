#!/usr/bin/env node
/**
 * 初始化消息桥目录与角色 token。
 *
 *   node setup.mjs [--dir /root/.dsh-msg-bridge]
 *
 * 产出（目录权限 700，文件 600）：
 *   tokens.json   { role: sha256(token) }   ← daemon 只读这个
 *   tokens.env    DSH_MSG_TOKEN_MAIN=... 等明文，供各 profile 注入
 *
 * 明文 token 只在 tokens.env 里出现一次，不打印到 stdout。
 */

import { mkdirSync, writeFileSync, chmodSync, existsSync } from 'node:fs';
import { join } from 'node:path';
import { randomBytes, createHash } from 'node:crypto';

const args = process.argv.slice(2);
let dir = '/root/.dsh-msg-bridge';
for (let i = 0; i < args.length; i++) if (args[i] === '--dir') dir = args[++i];

if (existsSync(join(dir, 'tokens.json'))) {
  console.error(`已存在 ${dir}/tokens.json，拒绝覆盖（避免使现有实例失效）。如需轮换请先备份并显式删除。`);
  process.exit(1);
}

mkdirSync(dir, { recursive: true, mode: 0o700 });

const roles = ['main', 'brain', 'auditor'];
const hashes = {};
const envLines = ['# 各 DSH profile 注入对应的 DSH_MSG_TOKEN；不要提交到仓库'];

for (const role of roles) {
  const token = randomBytes(32).toString('base64url');
  hashes[role] = createHash('sha256').update(token, 'utf8').digest('hex');
  envLines.push(`DSH_MSG_TOKEN_${role.toUpperCase()}=${token}`);
}

writeFileSync(join(dir, 'tokens.json'), JSON.stringify(hashes, null, 2) + '\n', { mode: 0o600 });
writeFileSync(join(dir, 'tokens.env'), envLines.join('\n') + '\n', { mode: 0o600 });
chmodSync(dir, 0o700);

console.log(`已初始化：${dir}`);
console.log(`  tokens.json  （仅哈希，daemon 用）`);
console.log(`  tokens.env   （明文，供各 profile 注入；不要再分发）`);
console.log('下一步：启动 daemon，并把 tokens.env 里对应角色的 token 配到各 profile 的 DSH_MSG_TOKEN。');
