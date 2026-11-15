# 后端全量审计计划（只读）

## 约束
- 不修改产品源码、模型、参数或业务行为。
- 只允许新增 `docs/audit_evidence/`、`docs/BACKEND_AUDIT.md` 和 `tools/audit_*`。
- 各 Q 章完成后单独提交 audit-only 产物。

## 阶段
1. [进行中] Q1 工程基线、历史、构建链。
2. [待办] Q2 推理管线、模型、ONNX/Provider。
3. [待办] Q3 实时流式；Q4 性能与压力可测项。
4. [待办] Q5 音质；Q6 I/O/注入；Q7 生命周期；Q8 模型数据；Q9 测试；Q10 风险。
5. [待办] 汇总、导出 `/sdcard/RVC_UI_Audit/backend_audit/`、最终核验。

## 阻塞记录
- 尚无。
