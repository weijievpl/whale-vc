#!/usr/bin/env node
/**
 * 零 token 文档同步：docs/ai 下的工作日志/流程/验收记录变化时，
 * 自动覆盖到手机可见目录 /sdcard/Download/DSH-Go/。
 * 每 3 秒比对一次 mtime+size，变了才拷。不调用任何模型。
 */
import { statSync, copyFileSync, existsSync } from 'node:fs';
import { join } from 'node:path';

const SRC = '/workspace/rvc-mobile/rvc-mobile/docs/ai';
const DEST = '/sdcard/Download/DSH-Go';
import { readdirSync } from 'node:fs';
// 同步 docs/ai 下所有 .md；文件名加 WhaleVC- 前缀，避免和别的文件混淆
const PRETTY = {
  'WORKLOG.md': 'WhaleVC-工作日志.md',
  'AUTOMATION_LOOP.md': 'WhaleVC-自动化流程.md',
};
function mapping() {
  try {
    return readdirSync(SRC).filter((f) => f.endsWith('.md'))
      .map((f) => [f, PRETTY[f] || ('WhaleVC-' + f)]);
  } catch { return []; }
}
const last = new Map();

function syncOne(srcName, dstName) {
  const src = join(SRC, srcName);
  if (!existsSync(src)) return;
  const st = statSync(src);
  const sig = `${st.mtimeMs}:${st.size}`;
  if (last.get(srcName) === sig) return;
  try {
    copyFileSync(src, join(DEST, dstName));
    last.set(srcName, sig);
    console.log(`[sync] ${srcName} -> ${dstName} @ ${new Date().toISOString()}`);
  } catch (e) {
    console.error(`[sync] 复制失败 ${srcName}: ${e.message}`);
  }
}

console.log(`[sync] 监控 ${SRC}/*.md -> ${DEST}，每 3s 检查`);
for (const [s, d] of mapping()) syncOne(s, d);
setInterval(() => { for (const [s, d] of mapping()) syncOne(s, d); }, 3000);
