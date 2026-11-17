# R12 修改前线程/风险分析

基线 eab82fd。AppAudioPreview.kt:350 创建 rvc-app-preview；671/673 read；907-909 持 PreviewSession.pyLock 调 RvcCore.pyOnnxPush(224)，同步进入 Python push→block→Capture；929 才 WRITE_BLOCKING 输出，随后注入。
PreviewSession.kt:208-230 的 pyLock 覆盖整个 Python 调用。Capture.append 同步 raw/WAV/JSON open/write/close 及 WAV 头 seek；window 另存 AGC/model。因此磁盘停顿延长采集循环及 pyLock 占用。转换、tobytes、RMS、JSON亦在调用线程。_logln 内部吞异常，但错误时也同步触盘。没有诊断独立锁。

## 设计（不改变音频调度）
只把诊断接收器改成异步 writer，生产 read/push/write 的线程和顺序保持不变。队列最多128事件且音频载荷最多4MiB；每个事件先不可变复制，put_nowait，不等磁盘。不允许覆盖旧事件/静默丢样本；容量用尽即关闭本次取证并在内存标记 incomplete。writer异常同样 fail-closed，后续诊断调用无操作，不能改返回音频或模型feed。退出音频路径只发关闭信号、不join；审计工具才允许等待排空。单次事件>4MiB拒绝，不为大包申请无界队列。默认关闭；测试会话显式 on/fail。关闭时不分配Capture、不写诊断文件。

异步仅调整诊断写盘，不调整音频调度；CPU复制、GIL、锁极短临界区仍有成本，不能宣称零干扰。队列/写入/哈希统计保存在内存，磁盘失败无法保证落盘告警。进程杀死或shutdown未排空的会话不完整。真机性能与完整性须独立验证，不以CPython结果替代。
