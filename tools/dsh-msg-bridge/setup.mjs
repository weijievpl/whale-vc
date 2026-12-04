#!/usr/bin/env node
/**
 * 初始化消息桥目录与**按角色分离**的 token 文件。
 *
 *   node setup.mjs [--dir /root/.dsh-msg-bridge]
 *
 * 产出（目录 700，文件 600）：
 *   tokens.json        { role: sha256(token) }        ← 只有 daemon 读
 *   token-main         明文 token（只给主体 profile）
 *   token-brain        明文 token（只给大脑 profile）
 *   token-auditor      明文 token（只给审计 profile）
 *
 * 设计意图：**每个 profile 只拿自己那一个 token 文件**，不要把三个 token
 * 放在同一个文件里跨机器/跨 App 复制（那样两个实例会拿到同一份全集）。
 * 明文 token 不会打印到 stdout。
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
chmodSync(dir, 0o700);

const roles = ['main', 'brain', 'auditor'];
const hashes = {};

for (const role of roles) {
  const token = randomBytes(32).toString('base64url');
  hashes[role] = createHash('sha256').update(token, 'utf8').digest('hex');
  const file = join(dir, `token-${role}`);
  writeFileSync(file, token + '\n', { mode: 0o600 });
  chmodSync(file, 0o600);
}

writeFileSync(join(dir, 'tokens.json'), JSON.stringify(hashes, null, 2) + '\n', { mode: 0o600 });

// 一次性配对码：供另一个 App 通过 loopback 换取自己的 token（无需手工传 token 文件）
const codes = {};
const lines = ['# 一次性配对码（24h 有效，用后即焚）。只把对应角色那一行给对方。'];
for (const role of roles) {
  const code = randomBytes(16).toString("hex");
  codes[code] = { role, expires: Date.now() + 24 * 3600 * 1000 };
  lines.push(`${role}\t${code}`);
}
writeFileSync(join(dir, 'pair-codes.json'), JSON.stringify(codes, null, 2) + '\n', { mode: 0o600 });
writeFileSync(join(dir, 'pair-codes.txt'), lines.join('\n') + '\n', { mode: 0o600 });

console.log(`已初始化：${dir}`);
console.log('  tokens.json    （仅哈希，daemon 用）');
console.log('  token-main / token-brain / token-auditor （600，按 profile 各取其一）');
console.log('  pair-codes.json / pair-codes.txt （一次性配对码，24h，用后即焚）');
console.log('下一步：daemon 用 tokens.json；每个 profile 只引用自己角色的 token-<role>。');
