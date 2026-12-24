# 归档：早期过程文件

0.1–0.9 开发期间留在仓库根目录的笔记、计划和一次性脚本。内容原样保留，只供查历史；里面的路径、包名和性能数字多数已经过时。

现在的情况看根目录 [`README.md`](../../README.md)、[`CHANGELOG.md`](../../CHANGELOG.md) 和 [`CLAUDE.md`](../../CLAUDE.md)。

| 文件 | 是什么 |
|---|---|
| [`HANDOVER.md`](HANDOVER.md) | 架构与交接文档，最后复核于 0.9.0 |
| [`DEVELOPMENT.md`](DEVELOPMENT.md) | 早期真机调试手册，五个「探针能跑、App 跑不通」问题的教训 |
| [`ENGINEERING.md`](ENGINEERING.md) | 早期工程化与验收规范 |
| [`LOOP_VERIFY.md`](LOOP_VERIFY.md) | 早期闭环验收规范（L0–L5） |
| [`RELEASE.md`](RELEASE.md) | 0.1.1a 的发布检查清单，已被 `release.yml` 取代 |
| [`ENV_RECOVERY.md`](ENV_RECOVERY.md) | 旧构建环境里 aapt2 包装器的修复记录 |
| [`task_plan.md`](task_plan.md) | v84–v200 界面复刻计划 |
| [`findings.md`](findings.md) | 上述复刻的原型测量笔记 |
| [`progress.md`](progress.md) | 2026-11 的执行流水账 |
| [`audit_task_plan.md`](audit_task_plan.md) | 后端全量审计的计划，结论见 [`BACKEND_AUDIT.md`](../BACKEND_AUDIT.md) |
| [`audit_progress.md`](audit_progress.md) | 同一次审计的进度记录 |
| [`l4_full.py`](l4_full.py) | v0.2.0 的音频验收脚本（纯 numpy） |
| [`tools_l4_audio.py`](tools_l4_audio.py) | 从旧推理脚本抽出的音频判据 |
| [`native/build_gsv.bat`](native/build_gsv.bat) | `libgsv_qnn.so` 的旧构建脚本；这个库已不再随包发布 |

`docs/` 里的审计记录写到的 `HANDOVER.md:13`、`ENGINEERING.md:209` 这类出处，指的就是这里的同名文件，行号没有变。
