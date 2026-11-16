# Q1：APK 体积从 99.8 MB 涨到 110.2 MB —— 那 10 MB 是什么

> **结论：那 10 MB 不是任何文件。它是增量构建在 zip 里留下的 12.10 MB 空洞（全零填充），
> 没有任何中央目录条目引用它。ctx 文件从未进入 APK。**
> 一次 `clean` 重打包后，v224 变成 **98.1 MB**，比 v223.2 **还小 1.72 MB**。

---

## 一、先看数字

```
v223.2（上一版）   99,836,272 B  = 99.8 MB
v224（第一版）    110,175,515 B  = 110.2 MB     ← 用户看到的就是这个
delta             +10,339,243 B  = +10.34 MB
```

---

## 二、逐项对比：APK 内的条目几乎没变

用 `zipfile` 逐条读中央目录（207 条，两版条目数相同、无新增/删除）：

```
=== 差异（新包 - 旧包，按 |delta| 排序，全部）===
entry                                                       old          new          delta
classes3.dex                                            1830716      1899960       +69244
assets/chaquopy/app.imy                                  191848       196699        +4851
assets/chaquopy/requirements-common.imy                12170373     12169931         -442

总计: old=166020850 new=166094503 delta=+73653
条目数: old=207 new=207
```

**未压缩内容只多了 73,653 B ≈ 72 KB。**
（`classes3.dex` 涨的是本轮新增的 `offline_run` / `HtpDeploy` / `EngineModeLine`
等 Kotlin 代码；`app.imy` 是 Chaquopy 的 Python 字节码归档，含新加的 `offline_run`。）

压缩后（真实占位）：

```
old: 压缩后总计=97,968,290    stored=51,189,796 (87 条)  deflate=46,778,494 (120 条)
new: 压缩后总计=98,041,943    stored=51,263,449 (87 条)  deflate=46,778,494 (120 条)
```

**压缩后只多 73,653 B，与未压缩增量一致。** 两版的压缩方式分布完全相同
（87 条 stored / 120 条 deflate，没有任何条目从 deflate 变成 stored）。

---

## 三、那 10 MB 到底在哪：zip 条目之间的空洞

zip 的物理布局是 `[条目1][条目2]...[中央目录][EOCD]`。若某个条目写入后
下一步失败重试，或某些构建路径用了可续写的 writer，就会在条目之间留下空隙。
**这些空隙不计入任何 `compress_size`，但占据文件长度。**

逐条计算 `下一个 header_offset − (本 header_offset + 30 + 名字长 + extra 长 + compress_size)`：

```
=== old v223.2 ===
  空隙   +1,830,630 B  after classes2.dex           零字节占比 100.0%
  空隙       +4,098 B  after classes3.dex           零字节占比 66.7%
  条目实际占用 = 97,983,184   中央目录 = 18,206   合计 = 98,001,390
  文件大小     = 99,836,272   →  填充 = 1,834,882 B (1.83 MB)

=== new v224（第一版）===
  空隙   +1,633,057 B  after assets/chaquopy/build.json     零字节占比 100.0%
  空隙     +191,903 B  after lib/arm64-v8a/log_bridge.so    零字节占比 100.0%
  空隙  +10,270,441 B  after classes3.dex                   零字节占比 100.0%   ← 就是它
  空隙       +4,099 B  after assets/chaquopy/requirements-common.imy
  条目实际占用 = 98,056,837   中央目录 = 18,206   合计 = 98,075,043
  文件大小     = 110,175,515  →  填充 = 12,100,472 B (12.10 MB)
```

`classes3.dex` 之后那段空洞首尾字节：

```
前 64: 50 4b 03 04 00 00 00 00 00 00 21 08 21 02 00 00 00 00 ...
后 64: 00 00 00 00 00 00 00 00 ... （全零）
不同字节种类: 12   最常见: (0, 10,268,871 次)
```

**10,270,441 字节里 10,268,871 是 0x00。** 这不是数据，是空白。

> 补充：那段空白开头有个 `50 4b 03 04`（zip local header 魔数）+ 全零字段——
> 这是被中断/重试的写入残留，中央目录里没有对应条目（207 条已逐一验证
> local header 与中央目录一致，`testzip()` 也通过）。

---

## 四、验证：clean 重打包

```bash
./gradlew clean
./gradlew assembleDebug --offline --max-workers=1 --no-daemon
BUILD SUCCESSFUL in 1m 24s
```

```
clean build APK:
  文件大小 = 98,116,640 B (98.1 MB)
  条目数   = 207
  填充     = 4,259 B        ← 可忽略
  testzip  = OK
```

| | v223.2 | v224（增量，旧） | v224（clean 重打） |
|---|---|---|---|
| 文件大小 | 99,836,272 | 110,175,515 | **98,116,640** |
| 填充 | 1,834,882 | **12,100,472** | **4,259** |
| 条目数 | 207 | 207 | 207 |

**结论：那 10 MB 纯粹是构建残留，重打包即消失。**

v224 clean 版比 v223.2 小 1.72 MB 的原因不是代码变小了（代码反而多了 101 KB），
而是 **v223.2 自己带了 1.83 MB 填充，v224 clean 版只剩 4 KB**。

> 顺带发现：**v223.2 自己就带了 1.83 MB 填充**。也就是说这个"增量构建留洞"的
> 行为不是本轮才有的，只是这次特别大。

---

## 五、ctx 文件有没有被打进 APK 或 assets

**没有。**

对 207 个条目做关键词扫描（`_ctx` / `ctx.bin` / `hubert_mix` / `rmvpe_fp32` /
`fromhar` / `contentvec_20480` / `shared-v79`）：

```
命中 0 个
```

`assets/testdata/` 下确实有 `.bin`，但它们是**测试向量**，不是 ctx：

```
assets/testdata/gf_phone.bin        688,128 B   （生成器前向的固定输入）
assets/testdata/rmvpe_ref.bin       368,640 B   （rmvpe 参考输出）
assets/testdata/gf_sine.bin         358,400 B
assets/testdata/gya_ref_audio.raw   358,400 B
assets/testdata/gf_pitch_emb.bin    172,032 B
assets/testdata/gf_rnd.bin          172,032 B
```

五个 ctx 合计 **617.4 MiB**，最大的单个 `contentvec_20480_ctx.bin` 是 201 MB ——
如果打进 APK，包体会变成 ~718 MB，而不是 110 MB。数字上也不成立。

**它们的位置仍然是外部存储 → `filesDir/models/`（由 `HtpDeploy` 复制）。**

---

## 六、前 20 项（按未压缩大小，clean v224）

```
entry                                                              size   compressed
lib/arm64-v8a/libonnxruntime.so                                18120344      7088891
classes.dex                                                    16113780     16113780
classes4.dex                                                   14244984     14244984
lib/arm64-v8a/libQnnHtpV81Skel.so                              12322384      4490000
assets/chaquopy/requirements-common.imy                        12169931     12169931
lib/arm64-v8a/libQnnHtpV79Skel.so                              11491912      4124831
lib/arm64-v8a/libQnnHtpV75Skel.so                              11314428      4076104
lib/arm64-v8a/libQnnHtpV69Skel.so                              11308048      4066053
lib/arm64-v8a/libQnnHtpV73Skel.so                              11277560      4053614
lib/arm64-v8a/libpython3.12.so                                  6698808      2037215
lib/arm64-v8a/librnnoise.so                                     5602320      5095274
assets/chaquopy/stdlib-common.imy                               4320326      4320326
lib/arm64-v8a/libQnnSystem.so                                   3931536      1581232
lib/arm64-v8a/libcrypto_python.so                               3721048      1530653
lib/arm64-v8a/libQnnHtp.so                                      3664480      1537407
classes3.dex                                                    1899960      1899960
assets/chaquopy/stdlib-arm64-v8a.imy                            1496361      1496361
lib/arm64-v8a/libc++_shared.so                                  1423696       515936
lib/arm64-v8a/libQnnHtpNetRunExtensions.so                      1032696       434081
lib/arm64-v8a/libsqlite3_python.so                               886520       484949
```

### 可以省的体积（观察，不是本轮任务）

| 项 | 未压缩 | 说明 |
|---|---|---|
| `libQnnHtpV69/V73/V75/V81*Skel.so` 四个 | 46.1 MB | SM8750 是 **v79**，其他四个 SoC 版本的 skel 在本机永远用不到 |
| `libQnnHtpV69/V73/V75/V81*Stub.so` 四个 | ~2.9 MB | 同上 |
| `librnnoise.so` | 5.6 MB | 只在 `rnnoiseEnabled=true` 时用 |

**只做第一项，APK 就能降到约 52 MB。** 但这属于发布配置优化，需用户确认
（万一以后要支持别的机型）。本轮不动。

---

## 七、方法存档

```bash
# 逐条对比两个 APK
python3 - <<'PY'
import zipfile
def e(p): return {i.filename:(i.file_size,i.compress_size) for i in zipfile.ZipFile(p).infolist()}
a,b=e('old.apk'),e('new.apk')
for k in sorted(set(a)|set(b)):
    if a.get(k)!=b.get(k): print(k, a.get(k), '->', b.get(k))
PY

# 算"未计入任何条目的填充"
python3 - <<'PY'
import zipfile, struct
p='app.apk'; d=open(p,'rb').read()
z=zipfile.ZipFile(p); infos=z.infolist()
used=sum(i.compress_size+30+len(i.filename)+len(i.extra) for i in infos)
cd=struct.unpack_from('<I', d, d.rfind(b'PK\x05\x06')+12)[0]
print('填充 =', len(d)-(used+cd))
PY
```

**教训**：APK 体积异常增长时，先算"条目占用 vs 文件大小"，
而不是猜"是不是被打包了某个大文件"。这次差 10 MB，条目侧只差 72 KB。
