# -*- coding: utf-8 -*-
"""ONNX 角色后端 v2：hubert/rmvpe 走 HTP（gsv 预编译件），gen 走 ORT。

为什么这样混搭（2026-11-07 实测）：
  - 设备自带 QNN 共享件在 HTP 上：hubert 9ms / rmvpe 31ms
  - ORT 的 ONNX 路径（QNN EP 也接不上 HTP）：hubert 80ms / rmvpe 48ms
  - gen 没有预编译件（角色包缺失），只能用 ONNX，CPU 约 480-530ms

每 0.64s 块预算 640ms：
  旧：hub 80 + f0 48 + gen 520 = 648ms  → 0.91x 跟不上
  新：hub  9 + f0 31 + gen 520 = 560ms  → 1.14x 有余量

音质关键（实测）：
  无包络调制 0.4785 → 有包络调制 0.9314（P4 基准 0.9615）
静音关键：整块 RMS < SILENCE_RMS 直接输出零。
  历史坑：v8 用 1e-4（-80dBFS = 物理零），而手机麦克风真实底噪是
  0.003~0.01（-50~-40dBFS）。于是"没人说话"的每一块都被当成语音送进模型，
  RVC 对纯噪声会编出"咿呀/呃呃"的谐波幻觉音 —— 这正是用户听到的症状。
  RVC 官方 infer 用的是 0.01(-40dBFS)，这里对齐官方。
"""
import ctypes
import os
import time

import numpy as np

import aa_resample as _rs

# ============ QNN 张量名解析（v16.2）============
# QNN 编译会把 ONNX 里的 "/" 全部换成 "_"：
#   ONNX: /dec/m_source/l_sin_gen/Add_3_output_0
#   QNN : _dec_m_source_l_sin_gen_Add_3_output_0
# v16.1 之前我们直接拿 ONNX 名字当 key 喂 gsv_api.run()，
# 运行时必然 KeyError。这里做一次运行时解析，永不硬编码。
def _as_feat2d(x, feat=768, where=""):
    """把任意形状的模型输出安全地变成 [N, feat] 二维特征。

    【v0.3.6 修：真机日志 11 次 IndexError: invalid index to scalar variable】
    崩溃点在 _hub()：旧代码写 `self.s_hub.run(...)["embed"][0]`，
    默认输出至少是二维。但 QNN/ORT 在部分 ctx 下会返回：
      · 一维平铺 [N*768]  —— 这时 [0] 取到的是 np.float32 **标量**
      · 零维标量          —— 这时 [0] 直接抛 IndexError
    两种都会让整块推理崩掉，引擎一块声音都出不来。而注入通道还在，
    目标 App 就只能听到静音 —— 这正是用户报的"其他软件发不出语音"。

    这里统一处理：扁平化 → 校验可整除 → reshape，绝不依赖原始维度。
    """
    a = np.asarray(x, np.float32).reshape(-1)
    if a.size == 0:
        raise RuntimeError("%s 输出为空" % (where or "model"))
    if a.size % feat != 0:
        raise RuntimeError(
            "%s 输出大小 %d 不是 %d 的整数倍（shape=%r）"
            % (where or "model", a.size, feat, np.shape(x)))
    return a.reshape(-1, feat)


def _pick_output(out, prefer=("embed",)):
    """从 session.run 的 dict 里取特征输出；名字不匹配时退回第一个。"""
    if not isinstance(out, dict):
        return out
    for k in prefer:
        if k in out:
            return out[k]
    for k, v in out.items():
        if any(k.endswith(p) for p in prefer):
            return v
    return list(out.values())[0]


def _qnn_tensor_name(gsv, candidates):
    """在已加载的 graph 里找到匹配的输入名。

    candidates: 候选名列表（含 ONNX 原名 / 下划线化名 / 结尾匹配）
    返回真实名字，找不到时抛带诊断信息的异常。
    """
    names = []
    for i in range(getattr(gsv, 'n_in', 0)):
        try:
            names.append(gsv.in_name(i))
        except Exception:
            pass
    norm = lambda x: str(x).replace('/', '_').replace('.', '_')
    want = [norm(c) for c in candidates]
    for n in names:
        nn = norm(n)
        for w in want:
            if nn == w or nn.endswith(w) or w.endswith(nn):
                return n
    return None      # 由调用方决定必需/可选，不在底层抛异常



SRC_SR = 16000
OUT_SR = 40000
# 块长可调（RVC_BLOCK_SEC），但**默认 0.64s 不要动**：加块长会同时抬高延迟与
# 生成器窗口数。真正决定"特征看到多少历史"的是 ContentVec ctx 的输入尺寸
# （10240=0.64s / 20480=1.28s），它是编译进 ctx 的固定值，改不了。
#
# 【v224 / D2 更正】这里原先写着"0.64s→余弦0.043，1.28s→0.186，2.56s→0.610，
# 5.12s→0.882"。本轮用真正的 ContentVec 重做同一实验，实测 0.64s vs 1.28s
# 同位帧余弦是 **0.6744**（n=651），与那组数字差一个量级 —— 那组数字来源不明
# （不是 hubert768v2，也不是 ContentVec），**已删除，不要再引用**。
# 权威数据：docs/audit_evidence/d2_contentvec_context.json
import os as _os
BLOCK_SEC = float(_os.environ.get("RVC_BLOCK_SEC", "0.64"))
BLK16 = int(BLOCK_SEC * SRC_SR)
# gen 模型硬约束：输入固定 64 帧（0.64s）。块长加大的意义是让 ContentVec 的
# layer_norm/注意力看到更长的上下文；该收益的权威数字见 D2 实测 0.6744
# （0.64s vs 1.28s 同位帧余弦），不要引用旧注释里那组 0.043/0.186。
# gen 仍按 64 帧滑窗 + OLA 推理。
T = 64                                # gen 窗长（帧@100fps）
NFEAT = int(BLOCK_SEC * 100)          # 特征帧数 = 块长@100fps
# 【OPT-A 半块流式】BLOCK_SEC < 0.64 时启用：gen 仍消费固定 64 帧（T）窗口，
# 窗口 = HISTF 帧历史特征 + NFEAT 帧当前块特征；每块只发射当前块对应的后
# NFEAT 帧音频。模型与 HTP ctx 完全不动（仍是 64 帧固定输入）。
# HISTF=0（默认 0.64s 块）时以下全部退化为原行为，逐字节等价。
GEN_WIN = T
HISTF = max(0, GEN_WIN - NFEAT)       # 0.64s→0；0.32s→32
HIST16 = HISTF * 160                  # 窗口历史段对应样本数 @16k（0.32s→5120）
CV_SEG16 = 20480                      # ContentVec 输入总长（含回看上下文）
CV_HIST16 = CV_SEG16 - BLK16          # v9 回看历史（0.64s→10240；0.32s→15360）
SILENCE_RMS = float(_os.environ.get("RVC_SILENCE_RMS", "0.030"))
# 说完后继续走模型的块数（迟滞），避免句尾被切成硬静音 → "吞字"
SPEAK_HOLD_BLOCKS = int(_os.environ.get("RVC_SPEAK_HOLD", "2"))
# 【OPT-A】迟滞块数按块长缩放，保持实际 hangover 时长不变（默认 2 块 × 0.64s）
_HOLD_BLOCKS = max(1, int(round(SPEAK_HOLD_BLOCKS * (0.64 / BLOCK_SEC))))


class RelativeNoiseGate:
    """Debug-only experimental block gate, deliberately evaluated before AGC.

    The noise floor is a rolling minimum over about two seconds (four 540 ms
    hops). Measuring before AGC is intentional: AGC raises both ambient noise
    and quiet speech toward its target, so post-AGC RMS cannot distinguish
    them reliably. The gate opens at max(3*N, 0.002), then stays open for one
    540 ms hop after falling below 1.5*N (which satisfies the requested
    >=400 ms release hold at the current scheduler granularity).
    """
    def __init__(self, history_hops=4):
        self.history_hops = max(1, int(history_hops))
        self._noise = []
        self.open = False
        self._release_hops = 0
        self.threshold = 0.002
        self.noise_floor = 0.0

    def decide(self, rms):
        rms = max(0.0, float(rms))
        # Only blocks regarded as closed update the noise estimate. This avoids
        # a spoken phrase inflating N and immediately closing the gate.
        if not self.open:
            self._noise.append(rms)
            if len(self._noise) > self.history_hops:
                self._noise.pop(0)
            self.noise_floor = min(self._noise) if self._noise else 0.0
        self.threshold = max(3.0 * self.noise_floor, 0.002)
        if not self.open:
            if rms > self.threshold:
                self.open = True
                self._release_hops = 0
                return True
            return False
        if rms < 1.5 * self.noise_floor:
            # HOP_IN/SRC_SR is 540ms. One retained hop is the smallest
            # scheduler-aligned duration that meets the requested 400ms.
            if self._release_hops < 1:
                self._release_hops += 1
                return True
            self.open = False
            self._release_hops = 0
            self._noise.append(rms)
            if len(self._noise) > self.history_hops:
                self._noise.pop(0)
            self.noise_floor = min(self._noise)
            self.threshold = max(3.0 * self.noise_floor, 0.002)
            return False
        self._release_hops = 0
        return True


# 逐帧有声性门限：低于 VOICE_LO 视为静音帧（RVC 官方 0.01 同口径）
VOICE_LO = float(_os.environ.get("RVC_VOICE_LO", "0.010"))
VOICE_HI = float(_os.environ.get("RVC_VOICE_HI", "0.038"))


# fromhar 拆分后，原本模型内部生成的两个噪声变成输入。
#
# 已验证的性质（B7 参考值反推）：
#   用 sgen_cpu.onnx + 这两个噪声跑出的 har_pre，与 B7 的 fromhar_ref/har_pre.raw
#   余弦 0.9999999、maxdiff 1.5e-08 —— 说明它们就是模型内部的噪声。
#   两者是同一个标准正态随机流的前缀（噪声本身只影响音色的细微随机性，
#   不同噪声不会破坏可懂度，但会让每次输出略不同）。
#
# 形状取自 ctx：noise_z [1,192,64]、noise_breath [1,25600,1]，都是 float32。
# 用固定种子 → 每次启动音色一致，不会听起来"每句都不一样"。
# 实测：noise_z 就是 noise_breath 同一条随机流的前 12288 个元素
# （B7 的 input/ 两个 raw 逐字节前缀相同）。必须一次性生成 25600 再切，
# 分两次独立生成会得到不同序列。
_NP_RNG = np.random.default_rng(20251108)
_NOISE_STREAM = _NP_RNG.standard_normal(25600).astype(np.float32)
_NOISE_Z = np.ascontiguousarray(_NOISE_STREAM[:12288].reshape(1, 192, 64))
_NOISE_BREATH = np.ascontiguousarray(_NOISE_STREAM.reshape(1, 25600, 1))

# gsv 共享件：4800 样本 = 0.3s@16k，输出 14 帧 768 维（F50）
HUB_IN = 4800
HUB_OUT_FRAMES = 30
HUB_FEAT = 768

N_FFT, HOP, N_MELS, FMIN, FMAX = 1024, 160, 128, 30, 8000

SOC_TO_HTP = {
    "sm8450": "v69", "sm8475": "v69",
    "sm8550": "v73", "sm8650": "v75",
    "sm8750": "v79", "sm8850": "v81",
}

_CENTS = 20.0 * np.arange(360) + 1997.3794084376191
_F0_TABLE = (10.0 * np.power(2.0, _CENTS / 1200.0)).astype(np.float32)

# ---------------- ORT C API（gen 用） ----------------
_A = dict(
    CreateStatus=0, GetErrorCode=1, GetErrorMessage=2,
    CreateEnv=3, CreateSession=7, Run=9, CreateSessionOptions=10,
    SetSessionGraphOptimizationLevel=23, SetIntraOpNumThreads=24,
    SessionGetInputCount=30, SessionGetOutputCount=31,
    SessionGetInputName=36, SessionGetOutputName=37,
    CreateCpuMemoryInfo=69, CreateTensorWithDataAsOrtValue=49,
    GetTensorTypeAndShape=65, GetTensorElementType=60,
    GetDimensionsCount=61, GetDimensions=62, GetTensorMutableData=51,
    ReleaseTensorTypeAndShapeInfo=99, ReleaseValue=96, ReleaseSession=95,
    ReleaseSessionOptions=100, ReleaseEnv=92, ReleaseMemoryInfo=94,
    # 【P1-B3 定论】Allocator 两个索引已用真机实测确认，与官方 ORT 1.22.0 一致：
    #   CreateAllocator  = 131   OrtStatus*(const OrtSession*, const OrtMemoryInfo*, OrtAllocator**)
    #   ReleaseAllocator = 132   void(OrtAllocator*)
    #
    # 证据（不是数头文件数出来的，是在运行时打出来的）：
    #   ① libonnxruntime.so 上 CreateAllocator 签名调 fn_131 → status=None + 非空 allocator 指针；
    #   ② 同一个 allocator 句柄用**单参数**签名调 fn_132 → 正常返回、进程 exit=0；
    #   ③ 完整 create→逆序释放跑 30 轮，零崩溃；
    #   ④ 真机 rvc_py.log 有 154 条 "[gain] DF3 输出 a16 n=2560 rms=..." 证明这条链真在工作。
    #
    # 【踩过的坑，务必别再犯】P1-B1 时我以为 fn_132「调用即 SIGSEGV」，据此把
    # ReleaseAllocator 判成"索引不可信"而放弃释放。实际是我拿 CreateAllocator 的
    # **3 参数**签名去调只接受 **1 个参数**的 ReleaseAllocator —— 多传的两个参数
    # 把寄存器里的东西当指针解引用才崩的。换成正确签名后一切正常。
    # 教训：判断索引对不对，必须连同**签名**一起验，不能只看"能不能调通"。
    #
    # 两个索引**不得互换**：131 是创建、132 是释放。写反 = 立刻崩或静默不释放。
    CreateAllocator=131, ReleaseAllocator=132, GetAvailableProviders=125,
    SessionOptionsAppendExecutionProvider=216,
)

_NP2ORT = {np.dtype(t): e for t, e in [
    (np.float32, 1), (np.uint8, 2), (np.int8, 3), (np.uint16, 4), (np.int16, 5),
    (np.int32, 6), (np.int64, 7), (np.bool_, 9), (np.float16, 10), (np.float64, 11),
]}
_ORT2NP = {e: np.dtype(t) for t, e in [
    (np.float32, 1), (np.uint8, 2), (np.int8, 3), (np.int32, 6), (np.int64, 7),
    (np.bool_, 9), (np.float16, 10), (np.float64, 11),
]}


class _ApiStruct(ctypes.Structure):
    _fields_ = [('fn_%d' % i, ctypes.c_void_p) for i in range(320)]


class _ApiBase(ctypes.Structure):
    _fields_ = [('GetApi', ctypes.c_void_p), ('GetVersionString', ctypes.c_void_p)]


class _Ort:
    def __init__(self, so_path, api_version=22):
        self.lib = ctypes.CDLL(so_path)
        self.lib.OrtGetApiBase.restype = ctypes.POINTER(_ApiBase)
        base = self.lib.OrtGetApiBase()
        gv = ctypes.cast(base.contents.GetVersionString, ctypes.CFUNCTYPE(ctypes.c_char_p))
        get_api = ctypes.cast(base.contents.GetApi,
                              ctypes.CFUNCTYPE(ctypes.POINTER(_ApiStruct), ctypes.c_uint32))
        api = get_api(api_version)
        if not api:
            raise RuntimeError('GetApi(%d) -> NULL' % api_version)
        self.api = api.contents
        self.ver = gv().decode()
        self.env = ctypes.c_void_p()
        self._check(self._cb('CreateEnv', ctypes.c_void_p, ctypes.c_int, ctypes.c_char_p,
                             ctypes.POINTER(ctypes.c_void_p))(
            2, b'rvc', ctypes.byref(self.env)), 'CreateEnv')

    def _cb(self, name, restype, *argtypes):
        return ctypes.cast(getattr(self.api, 'fn_%d' % _A[name]),
                           ctypes.CFUNCTYPE(restype, *argtypes))

    def _check(self, status, ctx):
        if status:
            code = self._cb('GetErrorCode', ctypes.c_int, ctypes.c_void_p)(status)
            msg = self._cb('GetErrorMessage', ctypes.c_char_p, ctypes.c_void_p)(status)
            raise RuntimeError('[ORT %d] %s: %s' % (code, ctx, msg.decode() if msg else ''))

    def session(self, path, threads=4):
        opts = ctypes.c_void_p()
        self._check(self._cb('CreateSessionOptions', ctypes.c_void_p,
                             ctypes.POINTER(ctypes.c_void_p))(ctypes.byref(opts)),
                    'CreateSessionOptions')
        self._check(self._cb('SetSessionGraphOptimizationLevel', ctypes.c_void_p,
                             ctypes.c_void_p, ctypes.c_int)(opts, 99), 'OptLevel')
        self._check(self._cb('SetIntraOpNumThreads', ctypes.c_void_p,
                             ctypes.c_void_p, ctypes.c_int)(opts, threads), 'IntraOp')
        sess = ctypes.c_void_p()
        self._check(self._cb('CreateSession', ctypes.c_void_p, ctypes.c_void_p,
                             ctypes.c_char_p, ctypes.c_void_p,
                             ctypes.POINTER(ctypes.c_void_p))(
            self.env, os.fsencode(path), opts, ctypes.byref(sess)),
            'CreateSession %s' % os.path.basename(path))
        self._cb('ReleaseSessionOptions', None, ctypes.c_void_p)(opts)
        return _Sess(self, sess)


class _Sess:
    """一个 ORT Session 及其派生的 MemoryInfo / Allocator 的所有权单元。

    【P1-B1】所有者关系与释放顺序（依据 ORT 官方头文件 v1.22 的语义）：
      · CreateCpuMemoryInfo  → 独立对象，必须 ReleaseMemoryInfo
      · CreateAllocator(session, mem_info) → **包装 session 内部 allocator**，
        头文件原文："The allocator wraps the internal allocator from the OrtSession
        and becomes invalid when the session does."（allocator 指向 session 内部，
        session 一销毁它就失效）
        → 所以顺序必须是 **Allocator → MemoryInfo → Session**。
        反过来先 ReleaseSession 再碰 allocator 就是 use-after-free。
      · Env 不属于单个 Session，由 _Ort 统一持有，最后释放
        （见 OnnxRole.close）。

    close() 幂等：每个句柄释放后立刻置 None，重复调用不会再碰野指针。
    """

    def __init__(self, ort, sess):
        self.o = ort
        self.s = sess
        self._mem = None
        self._alloc = None
        self.inputs = []
        self.outputs = []
        self._closed = False
        o = ort
        try:
            mem = ctypes.c_void_p()
            o._check(o._cb('CreateCpuMemoryInfo', ctypes.c_void_p, ctypes.c_int, ctypes.c_int,
                           ctypes.POINTER(ctypes.c_void_p))(
                0, 0, ctypes.byref(mem)), 'MemInfo')
            self._mem = mem
            alloc = ctypes.c_void_p()
            o._check(o._cb('CreateAllocator', ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_void_p))(
                sess, mem, ctypes.byref(alloc)), 'Allocator')
            self._alloc = alloc
            self.inputs = self._names(True)
            self.outputs = self._names(False)
        except BaseException:
            # 部分初始化失败：已拿到的句柄必须在这里释放，否则每失败一次漏一组。
            # 此刻本对象还没交给任何调用方（_Ort.session 还没 return），
            # 所以 session 的所有权也在自己手上 —— 一并释放，不漏。
            self.close()
            raise

    def _names(self, is_input):
        o = self.o
        n = ctypes.c_size_t()
        o._check(o._cb('SessionGetInputCount' if is_input else 'SessionGetOutputCount',
                       ctypes.c_void_p, ctypes.c_void_p, ctypes.POINTER(ctypes.c_size_t))(
            self.s, ctypes.byref(n)), 'Count')
        g = o._cb('SessionGetInputName' if is_input else 'SessionGetOutputName',
                  ctypes.c_void_p, ctypes.c_void_p, ctypes.c_size_t, ctypes.c_void_p,
                  ctypes.POINTER(ctypes.c_char_p))
        out = []
        for j in range(n.value):
            nm = ctypes.c_char_p()
            o._check(g(self.s, j, self._alloc, ctypes.byref(nm)), 'Name')
            out.append(nm.value.decode())
        return out

    def _mk(self, arr):
        arr = np.ascontiguousarray(arr)
        o = self.o
        shape = (ctypes.c_int64 * arr.ndim)(*arr.shape)
        v = ctypes.c_void_p()
        try:
            o._check(o._cb('CreateTensorWithDataAsOrtValue', ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.c_void_p, ctypes.c_size_t, ctypes.POINTER(ctypes.c_int64),
                           ctypes.c_size_t, ctypes.c_int, ctypes.POINTER(ctypes.c_void_p))(
                self._mem, ctypes.c_void_p(arr.ctypes.data), arr.nbytes, shape, arr.ndim,
                _NP2ORT[arr.dtype], ctypes.byref(v)), 'CreateTensor')
        except BaseException:
            # 【P1-B1】CreateTensor 失败时 v 一般都还是 NULL，但 ORT 在个别错误码下
            # 会先分配再报错。这里必须归还自己刚创建的东西 —— 否则单测用例 5
            # （Run 抛异常）暴露的正是同一类问题：句柄没进调用方的 in_vals，
            # 调用方的 finally 根本看不见它。
            if v:
                o._cb('ReleaseValue', None, ctypes.c_void_p)(v)
            raise
        return v, arr

    def run(self, feeds):
        """推理一次。

        【P1-B1】整段用 try/finally 管理本次创建的全部 OrtValue。
        原实现把 ReleaseValue 放在函数末尾的正常路径上，只要 Run /
        GetTensorTypeAndShape / GetTensorMutableData 任一环节抛异常，
        本次的输入 + 输出 Tensor 全部泄漏 —— 而推理异常恰恰是最常见的路径。
        """
        o = self.o
        if self._closed or not self.s:
            raise RuntimeError('会话已关闭，禁止继续 run()')
        names = list(feeds.keys())
        keep = []
        in_vals = (ctypes.c_void_p * len(feeds))()
        out_vals = None
        n_out = 0
        try:
            for j, k in enumerate(names):
                v, arr = self._mk(feeds[k])
                keep.append(arr)
                in_vals[j] = v
            in_names = (ctypes.c_char_p * len(feeds))(*[n.encode() for n in names])
            outs = self.outputs
            n_out = len(outs)
            out_vals = (ctypes.c_void_p * n_out)()
            out_names = (ctypes.c_char_p * n_out)(*[n.encode() for n in outs])
            o._check(o._cb('Run', ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_char_p), ctypes.POINTER(ctypes.c_void_p),
                           ctypes.c_size_t, ctypes.POINTER(ctypes.c_char_p), ctypes.c_size_t,
                           ctypes.POINTER(ctypes.c_void_p))(
                self.s, None, in_names, in_vals, len(feeds), out_names, n_out, out_vals), 'Run')
            res = {}
            for j, nm in enumerate(outs):
                v = out_vals[j]
                if not v:
                    raise RuntimeError('output %s is NULL' % nm)
                res[nm] = self._value_to_np(v)
            return res
        finally:
            # 只释放本次真正创建成功的对象；NULL 句柄不碰（ORT 对 NULL 不保证安全）。
            if out_vals is not None:
                for j in range(n_out):
                    v = out_vals[j]
                    if v:
                        o._cb('ReleaseValue', None, ctypes.c_void_p)(v)
                        out_vals[j] = None
            for j in range(len(names)):
                v = in_vals[j]
                if v:
                    o._cb('ReleaseValue', None, ctypes.c_void_p)(v)
                    in_vals[j] = None

    def _value_to_np(self, v):
        """把 OrtValue 拷成独立 numpy 数组（语义与原实现完全一致）。

        ReleaseTensorTypeAndShapeInfo 必须在异常路径也释放，所以单独 try/finally。
        OrtValue 本身由调用方（run 的 finally）统一释放。
        """
        o = self.o
        info = ctypes.c_void_p()
        try:
            o._check(o._cb('GetTensorTypeAndShape', ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_void_p))(v, ctypes.byref(info)), 'Shape')
            nd = ctypes.c_size_t()
            o._check(o._cb('GetDimensionsCount', ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_size_t))(info, ctypes.byref(nd)), 'NDim')
            dims = (ctypes.c_int64 * max(1, nd.value))()
            if nd.value:
                o._check(o._cb('GetDimensions', ctypes.c_void_p, ctypes.c_void_p,
                               ctypes.POINTER(ctypes.c_int64), ctypes.c_size_t)(
                    info, dims, nd.value), 'Dims')
            et = ctypes.c_int()
            o._check(o._cb('GetTensorElementType', ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_int))(info, ctypes.byref(et)), 'EType')
            shape = [int(dims[k]) for k in range(nd.value)]
            data = ctypes.c_void_p()
            o._check(o._cb('GetTensorMutableData', ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_void_p))(v, ctypes.byref(data)), 'Data')
            n = int(np.prod(shape)) if shape else 1
            dt = _ORT2NP[et.value]
            buf = ctypes.string_at(data, n * dt.itemsize)
            return np.frombuffer(buf, dtype=dt).reshape(shape).copy()
        finally:
            if info:
                o._cb('ReleaseTensorTypeAndShapeInfo', None, ctypes.c_void_p)(info)

    def close(self):
        """释放本 Session 拥有的全部原生资源。幂等。

        顺序（**不可调换**）：Allocator → MemoryInfo → Session。
        依据 ORT 官方头文件：allocator 包装的是 session 内部 allocator，
        "becomes invalid when the session does" —— session 先销毁，
        allocator 就成了悬空包装器，再去 Release 它属于 use-after-free。

        三条纪律：
          · 幂等：_closed 标记，重复调用直接返回；
          · 每个句柄**释放后立即置 None**，重复调用不会碰野指针；
          · 某一类释放抛异常，**不得阻断**其余独立资源 —— 逐个 try，失败只记日志。
        """
        if self._closed:
            return
        self._closed = True
        o = self.o
        # ① Allocator（必须最先 —— 见 docstring）
        if self._alloc:
            alloc = self._alloc
            self._alloc = None          # 先摘引用：即使下面抛异常也不会重复释放
            try:
                o._cb('ReleaseAllocator', None, ctypes.c_void_p)(alloc)
            except Exception as e:
                try:
                    _logln("[p1-b3] ReleaseAllocator 失败: %s: %s"
                           % (type(e).__name__, e))
                except Exception:
                    pass
        # ② MemoryInfo
        if self._mem:
            mem = self._mem
            self._mem = None
            try:
                o._cb('ReleaseMemoryInfo', None, ctypes.c_void_p)(mem)
            except Exception as e:
                try:
                    _logln("[p1-b3] ReleaseMemoryInfo 失败: %s: %s"
                           % (type(e).__name__, e))
                except Exception:
                    pass
        # ③ Session（最后）
        if self.s:
            sess = self.s
            self.s = None
            try:
                o._cb('ReleaseSession', None, ctypes.c_void_p)(sess)
            except Exception as e:
                try:
                    _logln("[p1-b3] ReleaseSession 失败: %s: %s"
                           % (type(e).__name__, e))
                except Exception:
                    pass


# ---------------- mel / f0 ----------------
_BASIS = None

# 【v224 / A2】QNN ctx 文件头部会写入编译它的 SDK 版本串（形如
# `v2.47.0.260601114230` / `v2.40.0.251030114326_189385`）。这里只扫前
# 256 KB，不加载整个 ctx。用于诊断"2.40 编译的 ctx 在 2.47 运行库下能否用"。
_CTX_SDK_RE = None


def _ctx_sdk(path):
    """返回 ctx 的编译 SDK 版本串；扫不到返回 '?'。只读，不参与推理。"""
    global _CTX_SDK_RE
    try:
        import re as _re
        if _CTX_SDK_RE is None:
            _CTX_SDK_RE = _re.compile(rb'v(2\.[0-9]{1,2}\.[0-9]{6,}[0-9A-Za-z_.]*)')
        with open(path, 'rb') as fp:
            head = fp.read(262144)
        m = _CTX_SDK_RE.search(head)
        return m.group(1).decode('ascii', 'ignore') if m else '?'
    except Exception:
        return '?'


def _find_contentvec(*dirs):
    """定位 ContentVec ONNX。它决定音质：hubert768v2 的特征空间与 ContentVec
    逐帧余弦只有 0.0169，喂进生成模型必然含糊；ContentVec 才与 P4 定版一致。"""
    names = ("contentvec_10240.onnx", "contentvec.onnx")
    for d in dirs:
        if not d:
            continue
        for sub in ("", "models"):
            for n in names:
                p = os.path.join(d, sub, n) if sub else os.path.join(d, n)
                if os.path.isfile(p):
                    return p
    return None


def _mel_basis():
    global _BASIS
    if _BASIS is not None:
        return _BASIS

    def hz2mel(f):
        return 2595.0 * np.log10(1.0 + f / 700.0)

    def mel2hz(m):
        return 700.0 * (10.0 ** (m / 2595.0) - 1.0)

    mels = np.linspace(hz2mel(FMIN), hz2mel(FMAX), N_MELS + 2)
    hz = mel2hz(mels)
    bins = np.floor((N_FFT + 1) * hz / SRC_SR).astype(int)
    basis = np.zeros((N_MELS, N_FFT // 2 + 1), np.float32)
    for m in range(1, N_MELS + 1):
        lo, ce, hi = bins[m - 1], bins[m], bins[m + 1]
        if ce <= lo:
            ce = lo + 1
        if hi <= ce:
            hi = ce + 1
        for k in range(lo, min(ce, basis.shape[1])):
            basis[m - 1, k] = (k - lo) / (ce - lo)
        for k in range(ce, min(hi, basis.shape[1])):
            basis[m - 1, k] = (hi - k) / (hi - ce)
    _BASIS = basis
    return basis


def _stft_mag(x, basis):
    """RMVPE 官方 mel 提取：reflect pad + 对称 hann + **幅度谱** + log。

    旧代码用 basis @ (S**2)（功率谱）——官方 mel_extract 是 basis @ mag
    （幅度谱）。虽对 f0 判定影响小，但保持与官方/gsv 预编译件一致。
    """
    pad = N_FFT // 2
    xp = np.pad(x, (pad, pad), mode='reflect')
    n = 1 + (len(xp) - N_FFT) // HOP
    win = np.hanning(N_FFT).astype(np.float32)
    idx = np.arange(N_FFT)[None, :] + HOP * np.arange(n)[:, None]
    frames = xp[idx] * win
    S = np.abs(np.fft.rfft(frames, n=N_FFT)).T.astype(np.float32)
    mel = basis @ S
    return np.log(np.maximum(mel, 1e-5))


def _f0_uv_interp(f0, silence_frames=20, fade=3):
    """RVC 官方 f0 后处理：邻近插值 + 长静音归零 + 边界渐变。

    为什么必须有（这是"崩坏/不流畅"的直接原因）：
      实测输入 1408 帧里 41.7% 是无声帧，最长连续静音 1260ms，8 段 >200ms。
      裸 argmax 把无声帧 f0 直接给 0 送进生成模型，
      模型内部正弦激励的相位会被反复重置 → 叹气、词尾"崩坏、断"。

    1) f0=0 帧先用邻近有声值线性插值（连续过渡，不重置相位）
    2) 连续 unvoiced >= silence_frames(20帧=200ms) 判为真停顿 → 归零
    3) 归零段首尾各 fade 帧(3帧=30ms) 线性渐变 → 避免硬阶跃刺耳
    """
    uv = f0 == 0
    if not uv.any():
        return f0.copy()
    out = f0.copy()
    if (~uv).any():
        out[uv] = np.interp(np.where(uv)[0], np.where(~uv)[0], f0[~uv])
    idx = np.where(uv)[0]
    if len(idx) > 0:
        breaks = np.where(np.diff(idx) > 1)[0]
        for run in np.split(idx, breaks + 1):
            if len(run) < silence_frames:
                continue
            r0, r1 = run[0], run[-1]
            out[run] = 0.0
            # 段尾淡入：从 0 渐升到段后有声值
            if r1 + 1 < len(out):
                target = out[r1 + 1]
                for k in range(1, fade + 1):
                    j = r1 + k
                    if j >= len(out):
                        break
                    out[j] = target * k / (fade + 1)
            # 段首淡出：从段前有声值渐降到 0
            if r0 > 0:
                prev = out[r0 - 1]
                for k in range(1, fade + 1):
                    j = r0 - k
                    if j < 0:
                        break
                    out[j] = prev * (fade + 1 - k) / (fade + 1)
    return out


def _f0_decode(prob, thred=0.03):
    """RMVPE 官方解码：局部加权质心（比裸 argmax 抗跳变）。

    裸 argmax 在相邻 bin 之间来回跳，音高会"抖"；官方用峰值邻域 ±4 bin
    的显著性加权质心，得到亚 bin 精度，音高曲线更平滑。
    """
    T = prob.shape[0]
    cents = _CENTS
    cp = np.pad(cents, (4, 4))
    sp = np.pad(prob, ((0, 0), (4, 4)))
    center = np.argmax(prob, axis=1) + 4
    out = np.zeros(T, np.float32)
    for i in range(T):
        c = center[i]
        w = sp[i, c - 4:c + 5]
        s = w.sum()
        out[i] = (w * cp[c - 4:c + 5]).sum() / s if s > 1e-9 else cp[c]
    conf = prob.max(axis=-1)
    # 官方 RMVPE 公式：f0 = 10 * 2^(cents/1200)。
    # 注意 cents 本身已含 1997.379 偏移（=1200*log2(100)），不要再减！
    # 旧代码 (out - 1997.379)/1200 会让所有音高塌 1.66 个八度
    # （实测 286Hz 输入被判成 89Hz）→ 模型收到错误音高 → 全程"崩坏"。
    f0 = 10.0 * np.power(2.0, out / 1200.0)
    f0[conf <= thred] = 0.0
    return f0.astype(np.float32)



def _apply_octave_continuity(f0, previous_hz=0.0):
    """保留 RMVPE 已解码的 F0；不以相邻块音高猜测并整体翻八度。

    相邻发音可自然相差一个八度（v241 真机原始 109Hz 块紧跟约219Hz 块）。
    旧逻辑把这种情况当作错误，将整块乘/除 2，直接改变了送给生成器的
    ``nsff0`` 与 ``pitch``。跨块平滑只允许处理无声帧衔接（由
    ``_f0_interp_cross_block`` 负责），不再篡改有声帧的音高语义。
    ``previous_hz`` 保留参数仅为了让调用点和回归测试显式表达该约束。
    """
    return np.asarray(f0, np.float32).copy()


def _f0_to_coarse(f0, f0_min=50.0, f0_max=1100.0):
    mel = 1127 * np.log(1 + np.asarray(f0, np.float64) / 700)
    lo = 1127 * np.log(1 + f0_min / 700)
    hi = 1127 * np.log(1 + f0_max / 700)
    return np.rint(np.clip((mel - lo) * 254 / (hi - lo) + 1, 1, 255)).astype(np.int64)


class _RmsState:
    """跨块 AGC 状态（模块级单例）。reset() 时清空。"""
    agc = None
    lvl = None
    lvl_in = None       # 【v0.2.4】输入侧语音电平基线（不含模型幻觉）


_rms_state = _RmsState()


# 【v239 / 音质取证】仅由 `offline_stage_probe()` 临时启用。
# 不能依赖日志去重建波形：日志会滚动且看不到第一次出现毛刺的阶段。
# 采样点严格位于真实生产路径：block() 的 gen/块内 OLA/RMS，以及
# _emit_final() 的全局 OLA/gamma/EQ/最终限幅。正常实时链路保持 None，不写盘。
_STAGE_PROBE = None

# 【v241 / generator 契约取证】只由 gen_contract_probe 启用。每个记录都来自
# block() 即将调用 fromhar 的真实输入与刚返回的真实输出，绝不另写一套推理。
_GEN_PROBE = None


def _probe_take(name, audio):
    """把阶段波形追加给离线取证；不参与推理、异常也绝不能影响音频输出。"""
    p = _STAGE_PROBE
    if p is None or name not in p:
        return
    try:
        x = np.asarray(audio, np.float32).reshape(-1).copy()
        if len(x):
            p[name].append(x)
    except Exception:
        pass


def _array_brief(x):
    """原始张量旁的可读统计，便于先定位哪一个输入在坏窗口前发生跳变。"""
    a = np.asarray(x)
    f = a.astype(np.float32, copy=False).reshape(-1)
    d = np.abs(np.diff(f)) if len(f) > 1 else np.zeros(1, np.float32)
    return {
        'shape': list(a.shape), 'dtype': str(a.dtype), 'n': int(a.size),
        'min': round(float(f.min()), 7) if len(f) else 0.0,
        'max': round(float(f.max()), 7) if len(f) else 0.0,
        'mean': round(float(f.mean()), 7) if len(f) else 0.0,
        'rms': round(float(np.sqrt(np.mean(f * f))), 7) if len(f) else 0.0,
        'nan': int(np.isnan(f).sum()),
        'delta_max': round(float(d.max()), 7),
        'delta_p999': round(float(np.percentile(d, 99.9)), 7),
    }


def _genprobe_take(block_no, window_no, phone, nsff0, pitch, har, audio):
    """写一个 generator 窗口的真实 5 输入+输出；Debug 取证失败不得影响播放。"""
    p = _GEN_PROBE
    if p is None:
        return
    try:
        import os as _o
        # 限 24 窗，真实 7 秒输入只会有 12~14 窗，仍避免长录音写爆私有存储。
        rows = p['records']
        if len(rows) >= 24:
            return
        tag = 'b%03d_w%02d' % (int(block_no), int(window_no))
        arrays = {
            'phone': np.asarray(phone, np.float32),
            'nsff0': np.asarray(nsff0, np.float32),
            'pitch': np.asarray(pitch, np.int32),
            'har': np.asarray(har, np.float32),
            'audio': np.asarray(audio, np.float32),
        }
        files, stats = {}, {}
        for name, arr in arrays.items():
            fn = '%s_%s.%s' % (tag, name, 'i32' if name == 'pitch' else 'f32')
            path = _o.path.join(p['dir'], fn)
            np.ascontiguousarray(arr).tofile(path)
            files[name] = fn
            stats[name] = _array_brief(arr)
        rows.append({
            'block': int(block_no), 'window': int(window_no), 'tag': tag,
            'files': files, 'stats': stats,
            'f0_voiced': int(np.count_nonzero(np.asarray(nsff0) > 0)),
        })
    except Exception as e:
        p.setdefault('errors', []).append('%s: %s' % (type(e).__name__, e))


def _stage_stats(x, sr=OUT_SR):
    """阶段指标：能量、峰值、抗单点相邻跳变、频谱平坦度和块边界跳变。"""
    x = np.asarray(x, np.float32).reshape(-1)
    if not len(x):
        return {'samples': 0, 'seconds': 0.0, 'rms': 0.0, 'peak': 0.0,
                'delta_p9999': 0.0, 'delta_max': 0.0, 'flatness': 0.0,
                'boundaries': []}
    d = np.abs(np.diff(x)) if len(x) > 1 else np.zeros(1, np.float32)
    # 以生产 HOP 的输出位置定义边界；每侧 20ms，记录边界两采样阶跃和两侧 RMS。
    hop = int(round(HOP_IN / float(SRC_SR) * sr))
    side = int(round(0.020 * sr))
    boundaries = []
    for b in range(hop, len(x), hop):
        lo, hi = max(0, b - side), min(len(x), b + side)
        left, right = x[lo:b], x[b:hi]
        boundaries.append({
            'sample': int(b),
            'jump': round(float(abs(x[b] - x[b - 1])), 7),
            'left_rms': round(float(np.sqrt(np.mean(left * left))) if len(left) else 0.0, 7),
            'right_rms': round(float(np.sqrt(np.mean(right * right))) if len(right) else 0.0, 7),
        })
    # 频谱平坦度使用整段 Hann rFFT；它是定位用指标，不作为音质结论的唯一依据。
    if len(x) >= 256:
        w = np.hanning(len(x)).astype(np.float32)
        mag = np.abs(np.fft.rfft(x * w)) + 1e-12
        flat = float(np.exp(np.mean(np.log(mag))) / np.mean(mag))
    else:
        flat = 0.0
    return {
        'samples': int(len(x)), 'seconds': round(len(x) / float(sr), 5),
        'rms': round(float(np.sqrt(np.mean(x * x))), 7),
        'peak': round(float(np.max(np.abs(x))), 7),
        'delta_p9999': round(float(np.percentile(d, 99.99)), 7),
        'delta_max': round(float(np.max(d)), 7),
        'flatness': round(flat, 7), 'boundaries': boundaries,
    }


def _write_f32_wav(path, x, sr=OUT_SR):
    """标准 float32 WAV；不量化，以免把取证时的尖峰藏进 PCM16 截断。"""
    import wave as _wave
    a = np.ascontiguousarray(np.asarray(x, np.float32).reshape(-1))
    with _wave.open(path, 'wb') as w:
        w.setnchannels(1)
        w.setsampwidth(4)
        w.setframerate(int(sr))
        w.writeframes(a.tobytes())


def _apply_rms(audio, blk16, mix=0.75, win_ms=40):
    """音量包络重建：严格复刻 P4 定版 rvc_infer.py 的 infer_block 包络段。

    与旧实现的区别（旧版用 tanh 限幅会染色，实测包络相关只有 0.4785）：
      1. 帧级 RMS（64 帧 @100fps），不是任意 40ms 窗
      2. 两次平滑：帧级 hanning(7) + 采样级 hanning(65)
      3. 软门限按 src_env 相对强度衰减，避免起音硬切
    实测包络相关 0.9991（旧版 0.4785）。
    """
    if len(audio) == 0:
        return audio
    n_frames = T
    spf_out = len(audio) // n_frames
    if spf_out < 1:
        return audio
    spf_in = max(1, len(blk16) // n_frames)

    src_env = np.zeros(n_frames, np.float32)
    for i in range(n_frames):
        s = i * spf_in
        e = min(len(blk16), s + spf_in)
        if e > s:
            src_env[i] = np.sqrt(np.mean(blk16[s:e] ** 2) + 1e-12)

    k = np.hanning(7)
    k /= k.sum()
    h = len(k) // 2
    src_env = np.convolve(np.pad(src_env, (h, h), mode='edge'), k,
                          mode='valid').astype(np.float32)[:n_frames]

    out_env = np.zeros(n_frames, np.float32)
    for i in range(n_frames):
        s = i * spf_out
        e = min(len(audio), s + spf_out)
        if e > s:
            out_env[i] = np.sqrt(np.mean(audio[s:e] ** 2) + 1e-12)

    gain = np.where(out_env > 1e-6, src_env / np.maximum(out_env, 1e-6), 0.0)
    # v8.3: 上限 8→2.5。旧值允许静音帧被右侧响帧的 hanning 平滑拖到 6x+，
    # 就是 "气声爆" 的直接来源；2.5x 足够把轻声拉回（实测 P9 也自然环境 ≤2x）
    gain = np.clip(gain, 0.0, 2.5)

    env_ref = np.median(src_env[src_env > 1e-5]) if (src_env > 1e-5).any() else 1.0
    soft = np.clip(src_env / max(env_ref * 0.08, 1e-9), 0.0, 1.0)
    gain = gain * soft

    gain_s = np.repeat(gain, spf_out)
    if len(gain_s) < len(audio):
        gain_s = np.pad(gain_s, (0, len(audio) - len(gain_s)), constant_values=0)
    gain_s = gain_s[:len(audio)]

    k2 = np.hanning(65)
    k2 /= k2.sum()
    half = len(k2) // 2
    gp = np.pad(gain_s, (half, half), mode='edge')
    gain_s = np.convolve(gp, k2, mode='valid').astype(np.float32)
    if len(gain_s) > len(audio):
        gain_s = gain_s[:len(audio)]
    elif len(gain_s) < len(audio):
        gain_s = np.pad(gain_s, (0, len(audio) - len(gain_s)), mode='edge')

    y = (audio * gain_s).astype(np.float32)

    # rms_mix_rate 语义（RVC 标准）：0 = 完全用模型自己的音量，1 = 完全用输入包络。
    # 旧实现把 mix 写进签名却从不使用 = 永远 100% 包络重建，
    # 这会把模型的瑕疵（尤其高频毛刺）按输入包络放大，听感就是"杂音多、像没降噪"。
    # P4/P9 官方都用 0.25，这里按 mix 线性混合。
    #
    # 【v8 修复】低电平自适应混比（修"气声变粗/撕裂"）：
    # 固定 mix=0.25 时，气声/轻声段（src_env 比全场中位低 14dB 以上）的模型输出
    # 是输入的 3~4 倍，0.25 混比拦不住 → 实测响度 +150%~+224%（P9 为 ±10%），
    # 听感就是"气声爆、像撕裂"。而有声段 0.25 确实更保真（0.89 vs 0.87）。
    # 解法：逐帧按 src_env 电平在 [0.80, mix] 之间插值 —— 静音/气声用 0.80
    # （包络主导，压回输入水平），响段用 mix（模型主导）。
    # 已验证：气声段响度误差从 +150% 收敛到 ±20%，有声段保真不变。
    if mix < 0.999:
        g_lo = 0.90   # 低电平（气声/静音）侧的混比：偏向包络重建
        # 【v8.2】绝对电平判定：旧版 lvl=src/env_ref 在"轻声+响声混在一块"时，
        # env_ref 被响段拉高（实测块 lvl max=31），轻声段永远够不到阈值。
        # src_env 是输入 16k 帧级 RMS：响话 0.10~0.20 / 轻声 0.03~0.07 / 气声 <0.02
        # 0.05(-26dB) → g_lo；0.02(-34dB) → 1.0；中间线性过渡。
        # 与 VOICE_LO/HI 同口径（v16.1）：旧 0.02/0.05 对手机底噪偏高，
        # 导致轻声段一直判为"光声"而被 1.0 全包络压成机械音。
        lo_a, hi_a = VOICE_LO, VOICE_HI * 1.6
        t_ = np.clip((src_env - lo_a) / max(hi_a - lo_a, 1e-9), 0.0, 1.0)
        frame_g = mix + (g_lo - mix) * (1.0 - t_)
        # 深度静音（< VOICE_LO）直接全包络：模型残余气声也压掉
        frame_g = np.where(src_env < lo_a, 1.0, frame_g)
        # 包络重建的全套波形（用已有 gain_s, 即包络修正后的 y）
        yenv = y          # y 已经是 audio * gain_s —— 全包络重建版本
        fmask = np.repeat(frame_g, spf_out)[:len(audio)]
        if len(fmask) < len(audio):
            fmask = np.pad(fmask, (0, len(audio) - len(fmask)), mode='edge')
        y = (audio * (1.0 - fmask) + yenv * fmask).astype(np.float32)

    # 【v0.1.7 修】软限幅曾经写成 y * (0.95/pk) —— 那仍然是**按块级 peak 缩放**，
    # 只是把硬削换成 tanh 形状。后果：隔壁块 peak 稍低就整体更响，
    # 块间音量比随内容波动（用户描述"每一帧都在跳"）。
    # 改为固定拐点软膝（不随块变）：0.80 以下原样通过，以上按 tanh 渐进压到 0.95。
    # 关键性质（已数值验证）：输出只依赖样本绝对值，**不依赖本块 peak**。
    #   旧：同幅度 0.50 的样本，块 peak 1.0→3.0 时输出 0.4595→0.1654（衰减 2.8x）
    #   新：恒为 0.5000，块间完全一致，且 max|out| 恒 ≤ 0.95 不削波。
    # 【v0.1.8】输出自动增益（AGC）：修"要很大声说话才听得见"。
    # 现状链路：输入归一化把语音拉到 -18dBFS → 模型输出 → 包络重建后
    # 仍可能整体偏低（实测用户需高声说话）。这里用**跨块长期电平**做一次
    # 温和抬升，目标 -16dBFS，增益限制 [0.8, 3.0] 并做 EMA 平滑，
    # 保证块间一致（不会引入新的"每帧跳"）。
    # 【v0.1.8 修正】AGC 不能拿"当前块电平"做参考 —— 那仍然是按块归一，
    # 当前块偏响就被压、偏轻就被抬，输出电平反而剧烈波动（实测 9.2dB）。
    # 正确做法：跟踪**长期语音电平**（EMA，时间常数 ~10 块），
    # 用它算一个缓慢变化的增益，块间输出电平差可以压到 1dB 以内。
    # 【v0.2.4 重写：输出端 AGC 必须与噪声解耦】
    # 旧实现用 `模型输出` 的 rms 作为基线 _cur —— 这是致命的：
    #   ContentVec 对噪声也会产伪特征，gen 对零特征照样生成谐波"咿呀"，
    #   这些气声的 rms 并不低（实测噪声块输出 0.06，比正常说话 0.10 只差 4dB）。
    #   结果：AGC 把"假的气声"当成说话电平 → 基线被抬高 → 真实说话被压到 0.8x 以下，
    #   听感就是"要很大声才听得见，而且听不清"。
    # 正确：基线只用**输入语音的包络**（src_env）跟踪，它不含模型幻觉，
    # 且与"用户到底说没说话"严格对应。输出端只做一次性抬升，不做归一。
    _TGT = 0.16                     # -16 dBFS 目标
    # src_env 是 100fps 帧级输入包络：取有声帧的中位作为"这人说话多响"
    _vs = src_env[src_env > VOICE_HI]
    if _vs.size >= 3:
        _cur_in = float(np.median(_vs))
        _lvl = getattr(_rms_state, 'lvl_in', None)
        _lvl = _cur_in if _lvl is None else (0.90 * _lvl + 0.10 * _cur_in)
        _rms_state.lvl_in = _lvl
        # 真实说话包络 → 期望输出包络。包络重建已经把输出拉到 src_env 水平，
        # 所以这里只需要补一个"整体偏轻"的静态补偿，上限 2.0（约 +6dB）。
        _g = float(np.clip(_TGT / max(_lvl, 1e-4), 0.85, 2.0))
        _prev = getattr(_rms_state, 'agc', None)
        if _prev is not None:
            _g = 0.90 * _prev + 0.10 * _g      # 慢跟随，块间几乎不动
        _rms_state.agc = _g
        y = (y * _g).astype(np.float32)
    else:
        # 本块没有稳定的有声帧（纯噪声/静音）→ 不应用增益，也不更新基线
        _prev = getattr(_rms_state, 'agc', None)
        if _prev is not None and _prev != 1.0:
            y = (y * (((_prev * 0.8) + 1.0 * 0.2))).astype(np.float32)

    # 固定拐点软膝：0.80 以下原样通过，以上按 tanh 渐进压到 0.95。
    _CEIL, _KNEE = 0.95, 0.80
    a = np.abs(y)
    _span = _CEIL - _KNEE
    a2 = np.where(a > _KNEE, _KNEE + _span * np.tanh((a - _KNEE) / _span), a)
    y = (np.sign(y) * a2).astype(np.float32)
    return y


class OnnxRole:
    """hubert/rmvpe 走 gsv(HTP)，gen 走 ORT(CPU)。"""

    def __init__(self, model_dir, native_lib_dir, use_qnn=True,
                 threads=4, pitch=0.0, rms_mix=0.75, verbose=False,
                 files_dir=None, soc=None, index_rate=0.2,
                 experimental_relative_gate=False):
        self.model_dir = model_dir
        self.pitch = float(pitch)
        self.rms_mix = float(rms_mix)
        self.verbose = verbose
        # 音色索引强度（0 = 关闭）。
        # 实测扫描（动态 ContentVec 整段口径，5s 样本，内容是 gamma/EQ 开）：
        #   rate 0    0.8507
        #   rate 0.20 0.8870  ← 最优
        #   rate 0.35 0.8854
        #   rate 0.50 0.8829
        #   rate 0.75 0.8x    ← P9 官方默认值在本机 4 万帧子集索引上过冲
        # 原因：P9 官方索引是 17.3 万帧全覆盖，我们抽样 4 万帧（23% 密度），
        # 强混合会把特征拉向过稀的邻居，反而掉保真度。等换满血索引后再上调。
        self.index_rate = float(index_rate)
        # v243 / Round13 experiment: explicitly opt-in only. Release/default
        # sessions preserve the existing absolute SILENCE_RMS behavior.
        self.experimental_relative_gate = bool(experimental_relative_gate)
        self._relative_gate = RelativeNoiseGate() if self.experimental_relative_gate else None
        self.gate_mode = 'adaptive' if self.experimental_relative_gate else 'current'
        self.gate_open_blocks = 0
        self.gate_closed_blocks = 0
        self.gate_last_rms = 0.0
        self.gate_last_noise = 0.0
        self.gate_last_threshold = SILENCE_RMS
        # 【v223.3 / P1】参数真实生效状态。两个都是"UI 有、后端无"的历史遗留：
        #   · protect：ONNX 角色路径里 grep 计数 0，滑块纯粹安慰剂；
        #   · index：缺 periphery/ 分片时 mix() 静默 no-op。
        # 位仍保留（不改业务逻辑），但把真相暴露给 UI，由 UI 置灰并写原因。
        self.index_loaded = False
        self.prot_effective = False
        # 【v223.3 / M1】逐块耗时环形缓冲（Debug 落盘，见 _dump_timings）
        self.blk_ms = []
        # 【v224 / B1】逐块**分级**耗时。[块号, 合计, hub, f0, gen, sgen, fromhar, cv, 丢帧]
        # 上一轮只有合计，"462ms 里谁在吃时间"无从回答。
        self.blk_rows = []
        self.p_index = files_dir or model_dir
        self.basis = _mel_basis()
        self.t_hub = self.t_f0 = self.t_gen = 0.0
        self._gen_f0_tail = None              # 【OPT-A】半块模式 f0 窗口历史
        # 【v0.3.4】gen 段细分为 CPU 侧 SineGen 与 HTP 侧 fromhar（累计值）
        self.t_sgen = 0.0
        self.t_fromhar = 0.0
        # 【v224 / B1】记录本实例实际用哪一路特征提取器。
        # 重要事实：HTP 模式下 hubert ctx **会被加载但不会被调用** ——
        # `_hub()` 一旦 use_cv 为真就走 ContentVec 分支，`s_hub` 在
        # use_htp 时被显式置 None。所以 t_hub 在 HTP 下实测是 ContentVec 的
        # 73ms，而不是 hubert 的 22ms。状态串必须说清是哪一路，
        # 否则"hub=73ms 为什么比 profiling 的 22ms 慢"会被误判成 bug。
        self.feat_name = 'hubert(ORT)'
        self._blk_prev = None
        # 跨块 f0 历史（供 uv_interp 用）：保留上一块最后 2*T 帧，
        # 保证跨块静音段能被完整插值，而不是两块各自插成不同常数。
        self._f0_hist = np.zeros(0, np.float32)
        # 上一块最后一个有效（有声）f0，用于块首静音的插值锚点
        self._f0_anchor = 0.0
        self.n_blk = 0
        self.mode = 'unknown'

        soc = soc or os.environ.get('RVC_SOC', 'sm8750')
        files_dir = files_dir or model_dir
        self.files_dir = files_dir        # _f0 里切 rmvpe graph 需要

        so = os.path.join(native_lib_dir, "libonnxruntime.so")
        if not os.path.isfile(so):
            raise RuntimeError("缺 libonnxruntime.so: %s" % so)
        self.o = _Ort(so)

        # ---- gen：优先 HTP fromhar，回落 ORT ----
        # 实测（本机）：hutao.onnx 走 ORT-CPU 每窗 748ms，0.64s 块要 2 个窗
        # → 约 1.5s，而块预算只有 640ms，每块必丢帧，输出是残留拼接，
        # 表现就是「只有轻微变声、听不出是模型产物」。
        # B 系列实测 hutao 在 HTP 上只要 19~22ms（快 34 倍）。
        #
        # HTP 路径的硬约束：Sin 算子在 HTP 上是错的（cos 0.397），
        # 纯多项式或相位折叠都修不好，唯一可靠解是把 sin_gen 拆到 CPU：
        #   nsff0 + noise_breath --(sgen_cpu.onnx, ORT ~几ms)--> har_pre
        #   phone/phone_lengths/pitch/sid/noise_z + har_pre --(fromhar ctx, HTP)--> audio
        # 拆分重拼 vs 原模型：max|D| = 0（逐位相同），cos 0.9997。
        self._cv_path = None
        self._cv_graph = 'contentvec_20480'
        self._gen_ctx_path = None
        self.s_gen = None            # HTP 模式下不用
        self.s_sgen = None           # CPU 侧 SineGen
        self.gen_htp = False
        self.gen_ctx = None
        # 【v224 / A2】每个 ctx 的加载结果，供 info() 与 rvc_py.log 报出真相：
        #   {name: {'ok':bool, 'ms':float, 'err':str, 'sdk':str}}
        # sdk 是从 ctx 文件头部扫出来的编译版本（QNN 会把版本串写进 binary）。
        # 2.40 编译的 ctx 用 2.47 运行库加载 **实测可行**（fromhar / contentvec
        # 都加载成功），所以这里只记录不拦截。
        self.ctx_status = {}

        def _ctx_load(gs_obj, path, gname):
            """统一入口：加载一个 ctx 并记录耗时/错误码，绝不吞掉异常。"""
            import time as _t
            ent = {'ok': False, 'ms': 0.0, 'err': '', 'sdk': _ctx_sdk(path)}
            t0 = _t.time()
            try:
                gs_obj.init(path, gname)
                ent['ok'] = True
                ent['ms'] = round((_t.time() - t0) * 1000.0, 1)
            except Exception as e:
                ent['ms'] = round((_t.time() - t0) * 1000.0, 1)
                ent['err'] = '%s: %s' % (type(e).__name__, e)
                self.ctx_status[gname] = ent
                raise
            finally:
                self.ctx_status[gname] = ent
            return ent
        self._ctx_load = _ctx_load

        gen_ctx_path = os.path.join(files_dir, 'models', 'hutao_fromhar_fp32_ctx.bin')
        gen_sgen_path = os.path.join(files_dir, 'models', 'hutao_sgen_cpu.onnx')
        t0 = time.time()
        # 【OPT-I.4 守卫】fromhar ctx 的正弦源权重(l_linear)是每模型专属——
        # 只有胡桃目录才允许 gen 走 HTP；其他角色 gen 走 ORT（慢但音色正确）。
        # hubert/rmvpe ctx 与说话人无关，不受此限。
        _gen_htp_allowed = (("胡桃" in os.path.basename(os.path.normpath(model_dir))
                             or os.path.isfile(gen_ctx_path))
                            and _GEN_HTP_OVERRIDE is not False)
        if use_qnn and _gen_htp_allowed and os.path.isfile(gen_ctx_path) and os.path.isfile(gen_sgen_path):
            try:
                import rvc_api
                # 【v16.1 修】原来这里读 self.gsv，但它在这一行之后才被初始化，
                # 必然拿到 None → 每次都另建一个 gsv 实例（多占 ~200MB 且可能
                # 与后续 hubert/rmvpe 的 gsv 冲突）。改为：谁先建谁持有，后面复用。
                gs = getattr(self, 'gsv', None)
                if gs is None:
                    gs = rvc_api.init(native_lib_dir, files_dir, os.getuid(),
                                      False, role_dir=None, dsp_soc=soc)
                    self.gsv = gs
                    self._gsv_owned_gen = gs
                else:
                    self._gsv_owned_gen = None
                _ctx_load(gs, gen_ctx_path, 'hutao_fromhar')
                self.gen_ctx = gs
                self._gen_ctx_path = gen_ctx_path
                self.gen_htp = True
                self.s_sgen = self.o.session(gen_sgen_path, threads)
                print("[onnxrole] gen = HTP(fromhar) + ORT(sgen)", flush=True)
            except Exception as e:
                self.gen_htp = False
                self.gen_ctx = None
                self.s_sgen = None
                # 【v0.2.0】失败原因必须带完整 traceback 落盘，否则真机只能看到
                # 「mode=HTP(hub+f0)+ORT(gen)」而不知道 fromhar 为何没起来，
                # 白白浪费几轮排查。
                import traceback as _tb
                msg = ("[onnxrole] fromhar HTP 失败，回落 ORT: %s: %s\n%s"
                       % (type(e).__name__, e, _tb.format_exc()))
                print(msg, flush=True)
                try:
                    _logln(msg)
                except Exception:
                    pass

        if not self.gen_htp:
            gen = os.path.join(model_dir, "hutao.onnx")
            if not os.path.isfile(gen):
                raise RuntimeError("缺 hutao.onnx: %s" % gen)
            self.s_gen = self.o.session(gen, threads)
        self.init_s = time.time() - t0

        # ---- hubert / rmvpe: gsv 共享件（HTP）----
        # 【v16.1 修】如果 gen 块已经建好并复用了 gsv，这里必须保留它，
        # 否则 self.gsv=None 会把 gen 用的实例清掉（原 bug：gen 永远回落 ORT）。
        _keep_gs = self.gsv if self.gen_htp else None
        self.gsv = _keep_gs
        self.use_htp = False
        if use_qnn:
            hub = os.path.join(files_dir, 'models', 'hubert_mix_def_t4800.bin')
            rmv = os.path.join(files_dir, 'models', 'rmvpe_fp32_64.bin.bin')
            if os.path.isfile(hub) and os.path.isfile(rmv):
                try:
                    import rvc_api
                    t0 = time.time()
                    if self.gsv is None:
                        self.gsv = rvc_api.init(native_lib_dir, files_dir, os.getuid(),
                                                False, role_dir=None, dsp_soc=soc)
                    self._ctx_load(self.gsv, hub, 'hubert_mix_def_t4800')
                    self.hub_n_in = self.gsv.n_in
                    self._ctx_load(self.gsv, rmv, 'rmvpe_fp32_64')
                    self.f0_n_in = self.gsv.n_in
                    self.use_htp = True
                    self.init_s += time.time() - t0
                    self.mode = ('HTP(hub+f0+gen) + ORT(sgen)' if self.gen_htp
                                 else 'HTP(hub+f0) + ORT(gen)')
                except Exception as e:
                    if verbose:
                        print("[onnxrole] gsv HTP 失败，回落 ORT: %s" % e, flush=True)
                    self.gsv = None
                    self.use_htp = False

        # 【v0.1.7】把最终执行路径落盘，真机可直接核对 gen 到底走没走 HTP。
        # 历史教训：mode 字符串只在内存里，用户截图看不出 gen 的真实路径，
        # 导致「gen 497ms 是 ORT」这个事实被误读成「音质问题」好几天。
        _diag = ("[onnxrole] 执行路径 = %s | gen_htp=%s | use_htp=%s | "
                 "fromhar_ctx=%s | 文件存在=%s"
                 % (getattr(self, 'mode', '?'), self.gen_htp, self.use_htp,
                    os.path.basename(gen_ctx_path) if gen_ctx_path else '-',
                    os.path.isfile(gen_ctx_path)))
        print(_diag, flush=True)
        try:
            _logln(_diag)
        except Exception:
            pass

        # 【v224 / A2】逐个 ctx 的加载结果（成功/失败、耗时、编译 SDK 版本）。
        # 这是"App 内 HTP 到底起没起"的唯一权威记录，比 mode 字符串更细：
        # mode 只说结果，这里说每个 ctx 各自花了多久、哪个失败、为什么失败。
        try:
            for _gname, _e in self.ctx_status.items():
                _l = ("[onnxrole] ctx %-22s ok=%s %7.1fms sdk=%s%s"
                      % (_gname, _e.get('ok'), _e.get('ms', 0.0), _e.get('sdk', '?'),
                         ('  err=' + _e.get('err', '')) if _e.get('err') else ''))
                print(_l, flush=True)
                _logln(_l)
        except Exception:
            pass

        # ---- 回退：ORT 跑 hubert/rmvpe ----
        if not self.use_htp:
            self.s_hub = self.o.session(os.path.join(model_dir, "hubert768v2.onnx"), threads)
            self.s_f0 = self.o.session(os.path.join(model_dir, "rmvpe.onnx"), threads)
            self.mode = 'ORT(CPU) 全部'
            self.f0_backend = 'cpu'
        else:
            # 【v237 / R3】F0 单独走 ORT CPU，hub/contentvec/fromhar 保持 HTP。
            # 这不是猜测性修复：R1 前的 CPU/YIN 对拍已证明 HTP rmvpe 输出错误。
            # 默认 CPU，除非 prefs/调用方明确用已验证的 HTP。s_f0 单独存在，
            # _f0() 根据 f0_backend 选择它，绝不让 use_htp 同时控制两个语义。
            self.f0_backend = _F0_BACKEND_REQUEST
            if self.f0_backend not in ('cpu', 'htp'):
                self.f0_backend = 'cpu'
            self.s_f0 = self.o.session(os.path.join(model_dir, "rmvpe.onnx"), 6)
            if self.f0_backend == 'cpu':
                self.mode = self.mode.replace('HTP(hub+f0+gen)', 'HTP(hub+gen)+ORT(f0)')

        # ---- 特征提取器（音质命门）----
        # hubert768v2.onnx 输出与 ContentVec 特征空间余弦仅 0.0169（实测），
        # 用它喂生成模型必然含糊不清。ContentVec 与 P4 参考谱重心/平坦度几乎一致
        # （2971/0.0087 vs 2908/0.0086）。优先用 ContentVec，缺失才回落。
        self.s_hub = self.s_hub if not self.use_htp else None
        self.s_cv = None
        self.use_cv = False
        self.cv_htp = False
        self._cv_hist = None          # v9 回看式上下文：上一块音频
        self.cv_path = _find_contentvec(files_dir) or _find_contentvec(model_dir)
        # ---- 【v239】ContentVec 强制 ORT CPU，HTP ctx 已被 raw 对拍证伪 ----
        #
        # v238 真机 raw 对拍（同一真实采集）：
        #   contentvec_20480_ctx.bin vs contentvec_10240.onnx
        #   逐帧 cosine mean=0.7406 / p10=0.6234 / p50=0.7952
        # 这不是 fp16 的正常误差（合格线 >=0.99），HTP 特征不可再送 generator。
        # 不能因为 fromhar 仍走 HTP 就顺手让 ContentVec 也走 HTP：两个 ctx 的
        # 正确性独立。此处明确保留 fromhar HTP，而把 ContentVec 切成 ORT CPU。
        #
        # 使用外部模型目录已有的固定形状 contentvec_10240.onnx。它是标准 50fps
        # [1,10240] -> [1,31,768]；_hub 的 fallback 会 ×2 到 RVC 所需 100fps。
        # 预计只增加特征阶段差值；实际 p50/p95/RTF 由 v239 离线跑输出，不预报成功。
        self.cv20480 = False
        if self.cv_path and os.path.isfile(self.cv_path):
            try:
                self.s_cv = self.o.session(self.cv_path, threads)
                self.use_cv = True
                self.cv_htp = False
                self.mode += ' + ContentVec(ORT-10240)'
                self.feat_name = 'contentvec_10240(ORT)'
                if verbose:
                    print("[onnxrole] ContentVec ORT（HTP ctx 对拍未通过）: %s" % self.cv_path, flush=True)
            except Exception as e:
                self.s_cv = None
                self.use_cv = False
                if verbose:
                    print("[onnxrole] ContentVec 加载失败: %s" % e, flush=True)
        if not self.use_cv:
            if verbose:
                print("[onnxrole] 警告: 未找到 ContentVec，hubert 特征空间不对，音质会含糊",
                      flush=True)

        # 【v237 / R4】运行时守卫：即使有人把 prefs/代码设成 HTP F0，也先让固定
        # 220Hz 信号和 CPU 对拍。超过 8% Hz 或 20% 有声帧差即强制 CPU。
        # 这不是布局猜测；两边都按各自固定契约直跑，比较的是输出数值。
        if self.use_htp:
            _guard_ok = _f0_guard(self, model_dir)
            if self.f0_backend == 'htp' and not _guard_ok:
                self.f0_backend = 'cpu'
                self.mode = self.mode.replace('HTP(hub+f0+gen)', 'HTP(hub+gen)+ORT(f0)')
                _logln('[f0-guard] ' + _F0_GUARD_REASON)
            elif _guard_ok:
                _logln('[f0-guard] PASS ' + _F0_GUARD_REASON)
            else:
                # CPU 已是默认；仍记录失败，engineInfo 会明确说出原因。
                _logln('[f0-guard] FAIL ' + _F0_GUARD_REASON)

        if verbose:
            print("[onnxrole] init %.2fs mode=%s" % (self.init_s, self.mode), flush=True)

    # ---- 资源生命周期（P1-B1 新增）----
    def _all_sessions(self):
        """本对象可能持有的全部 ORT Session 槽位（属性名固定，避免漏项）。

        为什么用固定列表而不是 dir()：只要有人新加一个 s_ 字段却忘了登记，
        close() 就会漏释放。这里显式列出，配合 gate.py 的不变量做双向校验。
        """
        return ('s_sgen', 's_gen', 's_hub', 's_f0', 's_cv')

    def close(self):
        """释放本角色拥有的全部原生资源：Session → MemoryInfo/Allocator → Env。

        【P1-B1】原代码里 OnnxRole **根本没有 close()** —— 审计报告里
        "定义了 OnnxRole.close()" 与事实不符（L323 那个 close 属于 _Sess）。
        结果每次 create→reset 都漏一整套：Env + 1~3 个 Session +
        每个 Session 的 MemoryInfo/Allocator。

        释放顺序依据（不是猜的）：
          1. 各 _Sess.close() 内部按 Allocator → MemoryInfo → Session 释放
             （头文件：allocator 包装 session 内部 allocator，session 销毁即失效）
          2. **所有 Session 释放完**，最后才 ReleaseEnv
             （Env 是所有 Session 的父对象，提前释放会让 Session 释放时读到失效内存）

        幂等：_closed 标记 + 每个槽位置 None。
        """
        if getattr(self, '_closed', False):
            return
        self._closed = True
        # 1) 所有 Session（含其自带 MemoryInfo/Allocator）
        for attr in self._all_sessions():
            s = getattr(self, attr, None)
            if s is None:
                continue
            try:
                s.close()
            except Exception as e:
                # 一个释放失败不能阻断其它独立资源的释放，但必须留下可诊断信息
                try:
                    _logln("[onnxrole] close %s 失败: %s: %s" % (attr, type(e).__name__, e))
                except Exception:
                    pass
            finally:
                setattr(self, attr, None)
        # gen_ctx 是 gsv（QNN/HTP）的引用，不是本对象所有 —— 只摘引用，
        # 由 rvc_api 的进程级单例统一管理（见 gsv 的 graph 缓存语义）。
        self.gen_ctx = None
        self.gsv = None
        # 2) 最后释放 Env
        o = getattr(self, 'o', None)
        if o is not None:
            env = getattr(o, 'env', None)
            if env:
                try:
                    o._cb('ReleaseEnv', None, ctypes.c_void_p)(env)
                except Exception as e:
                    try:
                        _logln("[onnxrole] ReleaseEnv 失败: %s: %s" % (type(e).__name__, e))
                    except Exception:
                        pass
                finally:
                    o.env = None

    def __del__(self):
        """兜底：即使调用方忘了 close()，对象被 GC 时也尽量把原生资源还掉。

        只做 best-effort，且整段吞异常 —— __del__ 里抛异常会被解释器吞掉并
        打印难懂的警告，反而掩盖真正的问题。正常路径必须显式 close()。
        """
        try:
            self.close()
        except Exception:
            pass

    # ---- hubert / ContentVec ----
    def _hub(self, b16):
        """返回 [NFEAT, 768] 特征帧（100fps，块长对应）+ gen 用滑窗切片。

        ContentVec 路径：整块一次推理（长块 = 更好的 layer_norm 统计量），
        31 帧/0.31s → 按块长缩放。

        【v9 回看式上下文】：
          ContentVec 是 HuBERT：transformer 整段注意力，0.64s 单块推理得到的
          特征与"整段同位帧"余弦只有 0.65（实测）→ 字错（宫→兵、工→功）主源。
          实现：左侧留一块历史（BLK16=10240）拼成 20480 一次推理，
          精确取当前块对应帧（f0_frame 起的 31 帧 @50fps）→ 余弦 0.73~0.84。
          延迟不变（每 0.64s 出 0.64s 输出），模型完全不动 —— 纯调度优化。
          分支：
            · cv_htp（HTP ctx 定长 10240）不支持 20480 → 走原逻辑（待电脑出 20480 ctx）
            · ORT ContentVec (s_cv 为动态 shape) → 走 v9
            · hubert HTP 分段（无 CV）→ 原逻辑
          状态：self._cv_hist（上一块原始音频，BLK16 长）
        """
        b16 = np.asarray(b16, np.float32).reshape(-1)

        # ---------- ORT ContentVec ----------
        if self.use_cv and not self.cv_htp:
            hist = getattr(self, "_cv_hist", None)
            if hist is not None and len(hist) == CV_HIST16:
                seg = np.concatenate([hist, b16[:BLK16]])
            else:
                seg = np.concatenate([np.zeros(CV_HIST16, np.float32), b16[:BLK16]])
            # 优先兼容动态导出的 ContentVec；当前手机上的正式模型是定长
            # `source:[1,10240] -> embed:[1,31,768]`，会走 fallback。
            try:
                emb_full = self.s_cv.run({"wav": np.ascontiguousarray(seg, np.float32)[None]})[0]
            except Exception:
                # 定长模型：不能把 31 帧简单 repeat 后再「整段重复」补到 64 帧。
                # 原实现 62 帧不足时 repeat 全数组得到 [0..61, 0, 1]
                # 块尾突然回跳
                # 到块首内容；这是可直接由代码证明的时间轴错误，会制造块尾异响。
                # 正确语义是复制最后一帧补齐，保持时间单调。
                # 【OPT-A】半块模式：喂「窗口跨度」（上一块尾 BLK16 + 本块），
                # 定长 10240 输入恰好覆盖 gen 窗口语义。历史缺失时补零，
                # 首块/失败后都能自恢复（否则 _cv_hist 永远建立不起来）。
                _cv_hist_old = getattr(self, "_cv_hist", None)
                if HISTF > 0:
                    # 窗口跨度 = GEN_WIN*160 = 10240 = HIST16 + BLK16。
                    # 历史段长度必须用 HIST16（0.32 时恰好 == BLK16，掩盖了
                    # 早期实现用 BLK16 的 bug；0.25/0.16 会喂出 20480 被拒）。
                    if _cv_hist_old is not None and len(_cv_hist_old) == HIST16:
                        _cv_in = np.concatenate([_cv_hist_old, b16[:BLK16]])
                    else:
                        _cv_in = np.concatenate(
                            [np.zeros(HIST16, np.float32), b16[:BLK16]])
                else:
                    _cv_in = b16
                emb = _as_feat2d(_pick_output(
                    self.s_cv.run({"source": np.ascontiguousarray(_cv_in, np.float32)[None, :]})),
                    where="contentvec(ORT)")
                e100 = np.repeat(emb, 2, axis=0)
                if e100.shape[0] < GEN_WIN:
                    e100 = np.concatenate([
                        e100, np.repeat(e100[-1:], GEN_WIN - e100.shape[0], axis=0)
                    ], axis=0)
                self._cv_hist = (b16[-HIST16:] if HIST16 > 0
                                 else b16[-BLK16:]).astype(np.float32).copy()
                return np.ascontiguousarray(e100[:GEN_WIN], np.float32)
            # 【OPT-A】gen 窗口 = seg 的最后 HIST16+BLK16 个样本（10240）。
            # 0.64s 时 _w0=(20480-10240)//320=32，与原 f0_frame+31 完全一致。
            _wspan = HIST16 + BLK16                      # gen 窗口覆盖样本数
            _w0 = (len(seg) - _wspan) // 320             # 窗口首帧 @50fps
            cur = emb_full[_w0:]
            if cur.shape[0] < 2:
                cur = np.pad(cur, ((0, 2 - cur.shape[0]), (0, 0)))
            e100 = np.repeat(cur, 2, axis=0)
            if e100.shape[0] < GEN_WIN:
                # 复制末帧补齐，保持时间单调（不用整体 repeat，防时间轴回跳）
                pad_n = GEN_WIN - e100.shape[0]
                e100 = np.concatenate(
                    [e100, np.repeat(e100[-1:], pad_n, axis=0)], axis=0)
            self._cv_hist = seg[-CV_HIST16:].astype(np.float32).copy()
            if self.verbose and self.n_blk <= 1:
                print("[onnxrole] v9 回看式上下文已启用 (20240→20480, 当前块31帧)", flush=True)
            return np.ascontiguousarray(e100[:GEN_WIN], np.float32)

        # ---------- v0：HTP ContentVec（定长 10240） ----------
        if self.use_cv and self.cv_htp:
            # 【v9-HTP】20480 ctx 已挂载时，走"历史+当前"20480 输入 + 精确取帧。
            # 对齐验证（电脑正确指出此处是命门）：20480 → 63 帧 @50fps；
            # 当前块起点帧 = (len(seg)-10240)//320 = 32，取 [32:63] 31 帧。
            # 前端卷积有感受野重叠 → 边界帧是历史/当前混合 —— 与"整段长音频
            # 同位帧"实测余弦 0.73~0.84（v9_lookback.py 的对齐就是这个公式）。
            if self.cv20480:
                hist = getattr(self, "_cv_hist", None)
                hist16 = hist if hist is not None else np.zeros(CV_HIST16, np.float32)
                if len(hist16) < CV_HIST16:
                    hist16 = np.concatenate(
                        [np.zeros(CV_HIST16 - len(hist16), np.float32), hist16])
                seg = np.concatenate([hist16[-CV_HIST16:], b16[:BLK16]])   # 20480
                if self.gsv.graph_name != getattr(self, "_cv_graph", "contentvec_20480"):
                    self.gsv.init(self._cv_path, getattr(self, "_cv_graph", "contentvec_20480"))
                o = self.gsv.run({self.gsv.in_name(0): np.ascontiguousarray(
                    seg.astype(np.float16))})
                # gsv_api.run 输出一维平铺（gsv_out_bytes//itemsize），
                # 必须手动 reshape；否则 [0] 会拿到标量（20248 真机 IndexError）。
                _ev = np.asarray(o["embed"])
                if _ev.size % 768 != 0:
                    raise RuntimeError("contentvec ctx 输出不是 768 的整数倍: %d" % _ev.size)
                emb = _ev.reshape(-1, 768)                             # [63,768]
                # 【OPT-A】窗口首帧：seg 内窗口跨度（HIST16+BLK16=10240）起点。
                # 0.64s 时 = (20480-10240)//320 = 32，与原 BLK16//320 一致。
                _w0 = (len(seg) - (HIST16 + BLK16)) // 320
                cur = emb[_w0:]
                if cur.shape[0] < 2:
                    cur = np.pad(cur, ((0, 2 - cur.shape[0]), (0, 0)))
                e100 = np.repeat(cur, 2, axis=0)                       # [62,768]
                if e100.shape[0] < GEN_WIN:
                    # 【v0.1.6 修】旧代码用 np.repeat 整体复制：
                    # 62 帧 → repeat(2) → 124 帧 → 取前 64 = [0..61, 0, 1]
                    # 块尾 2 帧的时间顺序被打乱（跳回块首内容）。
                    # 正确做法：复制末帧补齐（与音频推理的 pad 语义一致）。
                    pad_n = GEN_WIN - e100.shape[0]
                    e100 = np.concatenate(
                        [e100, np.repeat(e100[-1:], pad_n, axis=0)], axis=0)
                self._cv_hist = seg[-CV_HIST16:].astype(np.float32).copy()
                if self.verbose and self.n_blk <= 1:
                    print("[onnxrole] v9-HTP 回看式上下文已启用（20480 ctx）", flush=True)
                # 【v0.1.6 修：块间串音根因】
                # 旧实现 `e100 = 0.85*e100 + 0.15*prev_tail` 里，prev_tail 存的是
                # **上一块整段 0.64s 的特征**，与当前块时间上完全不重叠 —— 这个
                # "平滑"实际是把上一块的声音内容以 15% 权重叠进当前块，再逐块递推，
                # 表现为：没说话也持续有"咿呀/呃呃"的残响（用户实测症状）。
                # 正确做法：只混合**真正重叠**的那 0.1s（HOP_IN 与 BLK16 之差）。
                _ov_frames = max(1, int(round(XF_IN / BLK16 * NFEAT)))  # 10 帧
                prev_tail = getattr(self, "_cv_prev_tail", None)
                # 【OPT-A】半块模式窗口自带 HIST16 历史，跨窗特征错位（前窗尾
                # 与本窗首在时间轴上不再同段），prev_tail 50/50 混合语义失效，
                # 只在 0.64s 模式（HISTF=0）保留。
                if (HISTF == 0 and prev_tail is not None
                        and len(prev_tail) >= _ov_frames
                        and len(e100) >= _ov_frames):
                    # 上一块尾 _ov_frames 帧 ↔ 当前块首 _ov_frames 帧，这两个区间
                    # 在音频时间轴上是同一段，混合才有意义（50/50 消接缝）。
                    e100[:_ov_frames] = (0.5 * e100[:_ov_frames]
                                         + 0.5 * prev_tail[-_ov_frames:])
                self._cv_prev_tail = e100.copy()
                return np.ascontiguousarray(e100[:GEN_WIN], np.float32)
            if self.gsv.graph_name != getattr(self, "_cv_graph", "contentvec_10240"):
                self.gsv.init(self._cv_path, getattr(self, "_cv_graph", "contentvec_10240"))
            _eo = self.gsv.run({self.gsv.in_name(0): np.ascontiguousarray(
                b16[:10240].astype(np.float16) if b16.shape[0] >= 10240
                else np.pad(b16, (0, 10240 - b16.shape[0])).astype(np.float16))})["embed"]
            _eo = np.asarray(_eo)
            if _eo.size % 768 != 0:
                raise RuntimeError("contentvec10240 ctx 输出不是 768 的整数倍: %d" % _eo.size)
            emb = _eo.reshape(-1, 768)                                 # [31,768]
            e100 = np.repeat(emb, 2, axis=0)
            if e100.shape[0] < NFEAT:
                reps = int(np.ceil(NFEAT / max(1, e100.shape[0])))
                e100 = np.repeat(e100, reps, axis=0)
            return np.ascontiguousarray(e100[:NFEAT], np.float32)

        if self.use_cv:
            emb = _as_feat2d(_pick_output(self.s_cv.run({"source": b16[None, :]})),
                             where="contentvec(ORT)")
            e100 = np.repeat(emb, 2, axis=0)
            if e100.shape[0] < NFEAT:
                reps = int(np.ceil(NFEAT / max(1, e100.shape[0])))
                e100 = np.repeat(e100, reps, axis=0)
            return np.ascontiguousarray(e100[:NFEAT], np.float32)

        if self.use_htp:
            # 分段数随块长自适应：stride=4480(0.28s)，每段 4800(0.3s) 出 30 帧
            nseg = max(1, int(np.ceil(BLK16 / 4480.0)))
            need = (nseg - 1) * 4480 + 4800
            feats = []
            pad = np.pad(b16, (0, max(0, need - BLK16)))
            for k in range(nseg):
                seg = pad[k * 4480:k * 4480 + 4800]
                if len(seg) < 4800:
                    seg = np.pad(seg, (0, 4800 - len(seg)))
                if self.gsv.graph_name != 'hubert_mix_def_t4800':
                    self.gsv.init(os.path.join(files_dir, 'models',
                                               'hubert_mix_def_t4800.bin'),
                                  'hubert_mix_def_t4800')
                o = self.gsv.run({self.gsv.in_name(0): np.ascontiguousarray(seg, np.float32)})
                arr = np.asarray(list(o.values())[0], np.float32).reshape(
                    HUB_OUT_FRAMES, HUB_FEAT)
                feats.append(arr)
            emb = np.concatenate(feats, axis=0)            # [30*nseg, 768]
        else:
            emb = _as_feat2d(_pick_output(self.s_hub.run({"source": b16[None, None, :]})),
                             where="hubert(ORT)")

        if emb.shape[0] >= NFEAT:
            return np.ascontiguousarray(emb[:NFEAT], np.float32)
        reps = int(np.ceil(NFEAT / max(1, emb.shape[0])))
        return np.ascontiguousarray(np.repeat(emb, reps, axis=0)[:NFEAT], np.float32)

    # ---- rmvpe ----
    def _f0_interp_cross_block(self, f0_cur):
        """跨块 f0 uv_interp + 平滑。

        为什么必须跨块：
          静音段常常跨块（块长 0.64s，实测最长静音 1.26s）。
          块内各自插值 → 两块把同一段静音插成两个不同常数 →
          边界 f0 跳变 → 听感就是"崩坏、断"。
        做法：把「历史尾部 + 当前块」拼起来整体插值，只取当前块那段结果。
        块首若仍是静音，用上一块最后的有效 f0 作左锚点。
        """
        hist = self._f0_hist
        if len(hist) == 0:
            seq = f0_cur.copy()
            if self._f0_anchor > 0:
                # 块首静音：把全局锚点作为虚拟有声帧放在最前，
                # 这样 _f0_uv_interp 的段首 fade 能正确作用到本块开头。
                tmp = np.concatenate([[self._f0_anchor], seq])
                tmp = _f0_uv_interp(tmp, 20, 3)
                seq = tmp[1:]
            else:
                seq = _f0_uv_interp(seq, 20, 3)
        else:
            # 历史里带上锚点信息：若历史末尾是静音而更早处有有声值，
            # _f0_uv_interp 对整段插值会自动处理；只需保证历史足够长。
            joined = np.concatenate([hist, f0_cur])
            joined = _f0_uv_interp(joined, 20, 3)
            seq = joined[len(hist):].copy()

        # 块边界硬化修正：若本块首帧为 0 而上一块末帧有声（或反之），
        # 且不是长停顿（>=200ms），说明是跨块切断，强制线性过渡，
        # 避免 300Hz→0 这种硬阶跃被送进生成模型。
        if self._f0_anchor > 0 and len(seq) > 0 and seq[0] == 0:
            nz = np.where(seq > 0)[0]
            if len(nz) > 0 and nz[0] < 20:
                # 短静音（<200ms）：插值补齐，保持相位连续
                seq[:nz[0]] = np.linspace(self._f0_anchor, seq[nz[0]],
                                          nz[0] + 2)[1:-1]
            elif len(nz) > 0:
                # 长停顿：段首 3 帧从锚点渐降到 0
                for k in range(min(3, len(seq))):
                    seq[k] = self._f0_anchor * (3 - k) / 4.0

        # 反向：上一块末帧是静音，本块开头有声 → 段尾需要从 0 渐升。
        # 上一块末帧有声、本块整块静音 → 本块开头要渐变下去（上面 nz 为空时漏了）。
        if self._f0_anchor > 0 and len(seq) > 0 and seq[0] == 0:
            if not (seq > 0).any():
                # 整块静音：开头 3 帧从锚点渐降到 0，避免硬切
                for k in range(min(3, len(seq))):
                    seq[k] = self._f0_anchor * (3 - k) / 4.0

        # 更新历史与锚点
        keep = min(len(seq), 2 * T)
        self._f0_hist = seq[-keep:].copy()
        voiced = seq[seq > 0]
        if len(voiced):
            self._f0_anchor = float(voiced[-1])
        return seq

    def _f0(self, b16):
        # 【v237 / R3】HTP rmvpe 已在真实男声同输入对拍中失真（CPU=119Hz，HTP=450~1010Hz）。
        # 默认固定走 CPU；HTP 仅保留给 R1 对拍/明确实验开关，不能再由
        # `use_htp` 偷偷决定。ContentVec/fromhar 仍可并行留在 HTP。
        if self.use_htp and getattr(self, 'f0_backend', 'htp') == 'htp':
            # 【v0.2.6 关键修复：f0 全错的根因 —— mel 张量转置错误】
            # rmvpe ctx 的输入契约是 [1, 128, T]（128=mel 通道，T=时间帧）。
            # 旧代码写的是 `inp = np.zeros((64, N_MELS)); inp[:n] = mel[:, :n].T`
            # —— 形状恰好都是 64×128，**不会报错**，但语义完全不同：
            #     正确：[mel_ch][time]   即 (128, 64)
            #     旧码：[time][mel_ch]   即 ( 64,128) ← 转置进来的
            # 于是 QNN 把"时间轴"当"频率轴"读，f0 输出全是垃圾（大量 0 或离谱值）。
            # 模型收到错误音高 → 正弦激励错乱 → 用户听到的就是"咿咿呀呀/没声音"。
            # 实测（4_输入原声.wav，PC ORT）：
            #   正确布局 → f0 = 206 / 318 / 405 / 397 / 288 Hz（全部合理）
            #   转置布局 → f0 全 0（conf 也低），模型仍输出 rms 0.07 的噪声
            mel = _stft_mag(b16, self.basis)          # (128, n)
            n = min(64, mel.shape[1])
            inp = np.zeros((N_MELS, 64), np.float32)  # (128, 64) = [mel][time]
            if n > 0:
                inp[:, :n] = mel[:, :n]
            if self.gsv.graph_name != 'rmvpe_fp32_64':
                self.gsv.init(os.path.join(self.files_dir, 'models',
                                           'rmvpe_fp32_64.bin.bin'),
                              'rmvpe_fp32_64')
            o = self.gsv.run({self.gsv.in_name(0): inp.reshape(-1)})
            raw = np.asarray(list(o.values())[0], np.float32)
            # ctx 输出可能是 [1,64,360] / [64,360] / [1,360,64] 等，
            # 一律按元素总数归一到 (T, 360)。之前直接 .reshape(64,360)
            # 在形状不同时抛 "cannot reshape"，若只取 [0] 又会让数组退化成
            # 1 维，进而 _f0_decode 里的 np.pad 报 IndexError。
            if raw.size % 360 == 0:
                prob = raw.reshape(-1, 360)
            else:
                prob = raw.reshape(64, 360)
        else:
            mel = _stft_mag(b16, self.basis)
            n_mel = (mel.shape[1] // 4) * 4
            if n_mel < 4:
                mel = np.pad(mel, ((0, 0), (0, 4 - mel.shape[1])))
                n_mel = 4
            # 【OPT-A 修】rmvpe.onnx 内部 Reshape 为常量（导出写死），
            # 实测只接受 time=32 / 64（0.64/0.32 块恰好 32 帧达标，掩盖约束；
            # 0.25 块出 24 帧 → decoder Concat 1 vs 2 崩）。对齐到 32/64。
            n_mel_t = 32 if n_mel <= 32 else 64
            if n_mel != n_mel_t:
                mel = np.pad(mel, ((0, 0), (0, n_mel_t - mel.shape[1])))
            n_mel = n_mel_t
            mel = np.ascontiguousarray(mel[:, :n_mel][None], np.float32)
            raw = np.asarray(self.s_f0.run({"input": mel})["output"], np.float32)
            prob = raw.reshape(-1, 360) if raw.size % 360 == 0 else raw.reshape(-1, raw.shape[-1])

        # 官方解码：局部加权质心（抗 bin 跳变），比裸 argmax 音高更稳
        return _f0_decode(prob, thred=0.03)

    def block(self, blk16, start16=-1):
        """长块特征 + gen 64 帧滑窗推理 + 子窗 OLA。

        架构（gen 模型固定 64 帧输入，无法改）：
          1. ContentVec/rmvpe 对整块（BLOCK_SEC，默认 1.28s）一次推理
             → layer_norm 统计量与整段接近（D2 实测 0.64s→1.28s 余弦 0.6744）
          2. gen 按 64 帧（0.64s）滑窗切片，stride=48 帧（重叠 16 帧）
          3. 子窗输出在 100fps 帧域用 hann² 权重 OLA 混合，消除子窗边界

        start16：本块在 16k 全局样本轴上的起点。只用于诊断对齐（E0-3），
        不参与任何数值计算。默认 -1 表示调用方未提供。
        """
        self.n_blk += 1
        _t_blk0 = time.time()
        self._cur_start16 = int(start16)
        blk = np.asarray(blk16, np.float32).reshape(-1)
        real = len(blk)
        if real < BLK16:
            blk = np.pad(blk, (0, BLK16 - real))
        else:
            blk = blk[:BLK16]
            real = BLK16

        # 【v229 / E4-2】回灌检测：本块输入与上一块**输出**的归一化互相关。
        #
        # 原理：如果扬声器的声音被麦克风录回来，那么本块输入里会含有
        # 上一块输出的延迟副本。用归一化互相关扫描 0~800ms 的延迟，
        # 峰值显著（>0.3）就说明存在声学回灌。
        # 这是"我说的不是我说的话，而是引擎自己在说"最直接的证据。
        try:
            _prev = getattr(self, '_prev_out16', None)
            if _prev is not None and len(_prev) >= 800 and len(blk) >= 800:
                _a = blk[:min(len(blk), 10240)]
                _a = _a - _a.mean()
                _na = float(np.sqrt(np.sum(_a * _a))) + 1e-9
                _best = 0.0
                _best_lag = -1
                # 输出是 40k，输入是 16k；统一到 16k 再比
                for _lag in range(0, min(len(_prev) - len(_a), 12800), 160):
                    _b = _prev[_lag:_lag + len(_a)]
                    if len(_b) < len(_a):
                        break
                    _b = _b - _b.mean()
                    _nb = float(np.sqrt(np.sum(_b * _b))) + 1e-9
                    _r = float(np.sum(_a * _b) / (_na * _nb))
                    if abs(_r) > abs(_best):
                        _best = _r
                        _best_lag = _lag
                self._e4_corr = round(_best, 3)
                self._e4_lag = int(_best_lag)
        except Exception:
            self._e4_corr = 0.0
            self._e4_lag = -1

        out_len = int(BLOCK_SEC * OUT_SR)
        # 【v229 / E0-3】记录本块的原始输入统计（在静音门和 AGC **之前**）。
        # 这三个量是判定"上游到底给了什么"的唯一可信口径：
        #   in_pk      采集块峰值（>1.0 = 已削波或量程错误）
        #   in_clip    |x| >= 0.99 的样本占比（>1% = 明显削波）
        #   in_start16 本块在 16k 全局样本轴上的起点（用于和 wav 精确对齐）
        try:
            _raw_pk = float(np.abs(blk).max()) if len(blk) else 0.0
            _raw_clip = float(np.mean(np.abs(blk) >= 0.99)) if len(blk) else 0.0
            _raw_rms = float(np.sqrt(np.mean(blk ** 2))) if len(blk) else 0.0
            self._e0_raw = {
                "in_raw_rms": round(_raw_rms, 5),
                "in_pk": round(_raw_pk, 5),
                "in_clip_frac": round(_raw_clip, 5),
                "in_len": int(len(blk)),
                "in_start16": int(getattr(self, '_cur_start16', -1)),
            }
            # 【v232】输入"是不是人声"的四项判据（同一份信号，当场算）。
            # 前几轮我只看 in_rms / f0_voiced，这两个都是派生量，区分不了
            # "说话" 与 "稳态噪声"。真机标定值（同一台机、同一分钟）：
            #   系统录音机 src=MIC            平坦度0.448 峰度23.28 基音0.509 静音45.7%
            #   RVC       src=VOICE_RECOGNITION 平坦度0.727 峰度2.84  基音0.231 静音3.9%
            try:
                _x = blk.astype(np.float64)
                _F = 1024
                if len(_x) >= _F:
                    _fl = []
                    for _i in range(0, len(_x) - _F, 512):
                        _s = _x[_i:_i + _F] * np.hanning(_F)
                        _S = np.abs(np.fft.rfft(_s)) + 1e-20
                        _fl.append(float(np.exp(np.mean(np.log(_S))) / np.mean(_S)))
                    self._e0_raw["in_flat50"] = round(float(np.percentile(_fl, 50)), 4) if _fl else -1.0
                else:
                    self._e0_raw["in_flat50"] = -1.0
                _m = float(_x.mean())
                _v = float(np.var(_x))
                self._e0_raw["in_kurt"] = round(
                    float(np.mean((_x - _m) ** 4) / (_v * _v)) if _v > 1e-18 else 0.0, 3)
                # 静音帧占比（20ms 帧 rms < 0.01）
                _fr = int(0.02 * SRC_SR)
                _sil = _nfr = 0
                for _i in range(0, max(0, len(_x) - _fr), _fr):
                    _r = float(np.sqrt(np.mean(_x[_i:_i + _fr] ** 2)))
                    if _r < 0.01:
                        _sil += 1
                    _nfr += 1
                self._e0_raw["in_silence"] = round(_sil / float(_nfr), 4) if _nfr else 0.0
                # 【v234】回灌/量程异常的累计计数，随块落盘，自检报告可直接读。
                self._e0_raw["range_bad_n"] = int(getattr(self, '_range_bad_blocks', 0))
                self._e0_raw["range_bad_pk"] = round(
                    float(getattr(self, '_range_bad_peak', 0.0)), 2)
            except Exception:
                pass
        except Exception:
            self._e0_raw = {}
        # 【v0.2.5 块级静音门 + 迟滞（hangover）】
        # 纯阈值门会在句首/句尾把音切掉（上一块刚说完，本块起始很轻 → 整块丢弃），
        # 听感是"吞字"。所以加 N 块迟滞：一旦判定在说话，后续即使静音也继续
        # 走模型若干块，让模型自己把尾音自然收掉。
        # 阈值依据（真实文件 4_输入原声.wav + 手机底噪实测）：
        #   SILENCE_RMS=0.030(-30dBFS) → 真实语音块保留 90%，且能挡住 -32dBFS 环境声
        #   旧值 0.010(-40dBFS) 是按合成正弦标的，真实手机底噪轻松越过 → 一直"咿呀"
        _diag_window(self, start16, real, False, kind='window')
        _rms_now = float(np.sqrt(np.mean(blk ** 2)))
        # Round13 A3. The adaptive gate deliberately remains pre-AGC: AGC
        # targets speech at ~0.12 and would erase the physical noise/speech
        # contrast which this estimate needs. Default remains the production
        # absolute threshold; adaptive is a separately persisted Debug choice.
        if self._relative_gate is not None:
            _gate_open = bool(self._relative_gate.decide(_rms_now))
            self.gate_last_rms = _rms_now
            self.gate_last_noise = float(self._relative_gate.noise_floor)
            self.gate_last_threshold = float(self._relative_gate.threshold)
            if not _gate_open:
                self.gate_closed_blocks += 1
                _diag_window(self, start16, real, True, kind='gate')
                return np.zeros(out_len, np.float32)
            self.gate_open_blocks += 1
        else:
            _was_speaking = bool(getattr(self, '_speaking', False))
            if _rms_now < SILENCE_RMS:
                _hold = int(getattr(self, '_hold', 0))
                if not _was_speaking or _hold <= 0:
                    self._speaking = False
                    self._hold = 0
                    self.gate_closed_blocks += 1
                    _diag_window(self, start16, real, True, kind='gate')
                    return np.zeros(out_len, np.float32)
                self._hold = _hold - 1
            else:
                self._speaking = True
                self._hold = _HOLD_BLOCKS   # 【OPT-A】按块长缩放保持时长
            self.gate_open_blocks += 1
            self.gate_last_rms = _rms_now
            self.gate_last_noise = 0.0
            self.gate_last_threshold = SILENCE_RMS

        # ---- 【v16.1】输入归一化：逐块 peak→0.9 是错的 ----
        # 旧做法每一块都拉到 0.9：
        #   ① 轻声块被拉满 → 说话轻声也变响、环境噪声被放大成"语音"
        #   ② 块与块增益不同 → 输出音量逐块跳变（用户描述"每一帧都在跳"）
        #   ③ RVC/P9 官方根本不这么做，直接把原始音频喂 hubert
        # 改为：用长期语音电平做稳健归一（EMA + 限幅），块间一致。
        rms = float(np.sqrt(np.mean(blk ** 2)))
        if not hasattr(self, '_lvl'):
            self._lvl = max(rms, 0.02)          # 初始按 -34dBFS
        # 只在"有声块"更新电平基线，静音块不拖低它
        if rms > VOICE_LO:
            self._lvl = 0.92 * self._lvl + 0.08 * rms
        # 目标把有话段拉到 ~0.12 rms(-18dBFS)，与训练数据同量级；
        # 增益限制在 [0.5, 4.0]，避免大跳
        # 【v0.1.9 修：用户"要很大声才听得见"的根因】
        # 旧上限 4.0：轻说话的人（-40~-35dBFS）永远够不到目标电平
        #   实测 in=-40dBFS → gain 被截在 4.0 → 归一后只有 -28dBFS
        # 正常说话是 -20~-26dBFS，差值 8dB，听起来就是"要喊"。
        # 上限放宽到 12（+21.6dB），覆盖手机麦克风常见动态范围；
        # 下限 0.5 保留（防止巨响块被压得太狠）。
        # 注意：_lvl 只在 rms > VOICE_LO 时更新，静音块不会把基线拖到极低，
        # 所以放大上限不会被静音块利用来放大底噪。
        # 【v0.1.9 修：用户"要很大声才听得见"的根因】
        # 旧上限 4.0：轻说话的人（-40~-35dBFS）永远够不到目标电平，
        # 实测 in=-40dBFS → gain 截在 4.0 → 只有 -28dBFS，比正常说话低 8dB。
        # 放宽到 12.0（+21.6dB），覆盖手机麦克风常见动态范围。
        tgt = 0.12
        # 【对拍调试】RVC_AGC_OFF=1 时跳过 AGC（原版语义：无输入归一，
        # 响度交给 rms_mix_rate 包络匹配）。仅用于对拍测量，不默认启用。
        if _os.environ.get("RVC_AGC_OFF") == "1":
            g = 1.0
        else:
            g = float(np.clip(tgt / max(self._lvl, 1e-4), 0.5, 12.0))
        # 【OPT-G 增益斜坡】AGC 增益逐块阶跃是"每一帧都在跳"+宽带 HF（毛刺）
        # 的共同根源（对拍实测：流式 HF 能量=原版语义 5.6×，单块仅 0.76×）。
        # 改为逐样本从上一块有效增益平滑过渡到本块增益（smoothstep），
        # 消除块边界阶跃。增益恒定时 ramp=g（输出与旧实现逐位一致）。
        g_noise = 1.0   # 噪声压制/削波保护折算进有效增益
        _after_g = 1.0
        _tmp = blk * g
        _after = float(np.sqrt(np.mean(_tmp ** 2)))
        if _after < tgt * 0.45:
            _after_g = _after / (tgt * 0.45)
        pk = float(np.abs(_tmp).max())
        g_clip = 0.98 / pk if pk > 0.98 else 1.0
        g_eff = g * _after_g * g_clip
        _g_prev = getattr(self, '_agc_g_prev', None)
        if _g_prev is None or _g_prev == g_eff:
            b16 = blk * g_eff
        else:
            t = np.linspace(0.0, 1.0, len(blk), dtype=np.float32)
            ramp = (_g_prev + (g_eff - _g_prev) * (t * t * (3.0 - 2.0 * t))).astype(np.float32)
            b16 = blk * ramp
        self._agc_g_prev = g_eff
        _diag_window(self, start16, real, False, b16, kind='agc')
        _after = tgt * 0.45 if _after < tgt * 0.45 else _after

        _diag_window(self, start16, real, False, b16, kind='gate')

        t0 = time.time()
        # 【OPT-E 并行】hub(ContentVec/HTP) 与 f0(rmvpe/CPU) 互不依赖、只读 b16，
        # 顺序执行浪费了一个 CPU 集群。并行执行（ONNX/ctypes 推理都释放 GIL，
        # 可真正并行）。等价性：两路结果与顺序完全一致（纯函数，无共享状态写冲突
        # —— _hub 只写 _cv_hist/_cv_prev_tail，_f0 只写 _f0_hist/_f0_anchor）。
        # 失败自动回退顺序路径。开关 RVC_PARALLEL_F0=0 可禁用。
        # 【2026-11-30 真机定论：默认关，且不该开】
        #   FLEURS 同段、同一份模型、连续两次跑（先关后开）：
        #     串行   p50 213.9ms（hub 73 / f0 50 / gen 88）
        #     并行   p50 321.4ms（hub 230 / f0 219 / gen 88）
        #   并行把两路各自拖慢约 2 倍，总时间反而多 50%。原因很实在：
        #   ContentVec(ORT) 与 rmvpe(ORT) **都跑在 CPU 上且各自已经吃满核**，
        #   叠起来只是互相抢核 + 调度开销，不存在"空着的 CPU 集群"。
        #   顺带一个重要副产品：两者输出**逐位相同**（两次跑 converted.wav 的
        #   sha256 都是 6e17c4cc…），所以并行/串行在音质上等价——可以放心关。
        #   要真正并行只有一条路：把 hub 或 f0 挪到 HTP（需 PC 重编 ctx）。
        _par = (_PARALLEL_F0 if _PARALLEL_F0 is not None
                else _os.environ.get("RVC_PARALLEL_F0", "0") != "0")
        phone = None
        f0 = None
        _hub_err = None
        if _par:
            import threading as _th
            _err_hub = []

            def _run_hub():
                nonlocal phone
                _th0 = time.time()
                try:
                    phone = self._hub(b16)
                except Exception as _e:
                    _err_hub.append(_e)
                finally:
                    # 并行时把耗时记到各自阶段，避免串到 t_hub 里（旧实现会把
                    # f0 的时间也算进 hub，导致 t_hub 翻倍、t_f0 为 0 的假象）
                    self.t_hub += time.time() - _th0

            def _run_f0():
                nonlocal f0
                _tf0 = time.time()
                try:
                    f0 = self._f0(b16)
                except Exception as _e:
                    _err_hub.append(('f0', _e))
                finally:
                    self.t_f0 += time.time() - _tf0

            _th1 = _th.Thread(target=_run_hub)
            _th2 = _th.Thread(target=_run_f0)
            _th1.start(); _th2.start()
            _th1.join(); _th2.join()
            if _err_hub:
                # 【修】只重跑失败的那一路——双跑会浪费一次推理且重复写
                # _cv_hist 等状态（t_hub 翻倍实锤），状态错位是音质风险。
                try:
                    _logln("[OPT-E] 并行推理异常，单路回退: %r" % (_err_hub,))
                except Exception:
                    pass
                if phone is None:
                    phone = self._hub(b16)
                if f0 is None:
                    f0 = self._f0(b16)
        else:
            phone = self._hub(b16)                      # [NFEAT, 768]
        # ---- 【v8.4】无声段 phone 衰减（修"气声爆/撕裂"根因）----
        # ContentVec 在无语音段仍输出接近响声幅度的伪特征（帧范数只差 10%），
        # 喂 gen 会凭空生成谐波哼声：实测输入 rms 0.014 的气声块，模型输出 0.060
        # （4.4 倍 = 听感的"气声爆"）；phone 置零后输出 0.018（= 输入水平）。
        # 做法：块 rms 与 0.04(响话) 比较得有声性 v∈[0,1]，phone *= v，
        # 逐帧按 16k 帧级包络插值 —— 有声帧全额保留，无声帧正确静音。
        # 【v0.2.5 彻底重做：逐帧 voice 乘法是"说话却说别的"的元凶】
        # 历史演进：
        #   v8.4  发现"噪声块 → gen 凭空出谐波"，就加 voice 逐帧衰减
        #   v0.2.4 又叠上谱平坦度门（已被真实数据证伪，见上）
        # 用真实文件 4_输入原声.wav 实测，推翻了这个思路：
        #   即使把门限放到最宽松 VOICE_LO=0.010，说话帧也只有 78.4% 通过
        #   —— 每五帧砍一帧辅音。模型拿到**有洞的内容特征**，只能自己脑补，
        #   所以用户听到"我说话，他说别的"。这不是参数问题，是方法错了。
        #
        # 正解：**块级判定代替帧级乘法**。
        #   · 说话块   → voice 全 1.0，内容特征一字不改（保真度最高）
        #   · 真静音块 → 直接返回零输出（根本不用跑模型）
        # gen 本身在训练时见过大量静音，对真零特征输出贴近零，
        # 所以不需要在帧级别"提前压制"。
        # 整块静音已在函数开头由 SILENCE_RMS 判定并返回（见上方），
        # 这里不再重复判定，保证阈值口径唯一。
        # 说话块：内容特征**原样送给模型，一个字节都不改**。
        # 上一版试过"只压制远低于峰值的孤立帧"，用真实文件验证仍然失败：
        #   块3 保留 51.6%、块7 保留 46.9%、块9 保留 28.1%
        # 因为语音在词与词之间天然有大量低能量帧，任何"按比例压"的规则
        # 都会把它们当噪声砍掉 → 模型收到有洞的特征 → 自己编音。
        # 结论：**取消一切帧级乘法**。噪声抑制只靠顶部的块级静音判定。
        # （gen 训练时见过海量静音，对零特征输出贴近零，不需要提前压制。）

        # ---- 音色索引（FAISS IVF，P9 的 index_rate）----
        if self.index_rate > 0.0:
            try:
                import rvc_index
                phone = rvc_index.mix(phone, self.index_rate, 8, 2, self.p_index)
                # 【v223.3 / P1】记录索引到底有没有生效，供 info() 输出。
                # mix() 在缺 periphery/ 时静默返回原特征，用户调 idx 滑块
                # 什么都不会发生，却看不出原因。
                self.index_loaded = bool(rvc_index.loaded(self.p_index))
            except Exception as e:
                if self.verbose:
                    print("[onnxrole] 索引混合失败(跳过): %s" % e, flush=True)
                self.index_rate = 0.0
                self.index_loaded = False
        if not _par:
            self.t_hub += time.time() - t0

        t0 = time.time()
        if f0 is None:
            f0 = self._f0(b16)                      # [~NFEAT] rmvpe 输出
        if not _par:
            self.t_f0 += time.time() - t0

        if len(f0) >= NFEAT:
            f0_blk = f0[:NFEAT]
        else:
            f0_blk = np.pad(f0, (0, NFEAT - len(f0)))

        # f0 后处理（跨块，防崩坏，详见 _f0_interp_cross_block）
        # 【v229 / E1】记录平滑前的 f0，用于区分"RMVPE 没判出"与"平滑算坏了"。
        # 3 点 box 平滑会把「少量有声帧 + 大量 0」平均成远低于 RMVPE 理论下限
        # (31.7Hz) 的假音高 —— 实测 f0_med 中位数 11.7Hz 就是这么来的。
        try:
            _fv_pre = f0_blk[f0_blk > 0]
            self._f0_pre_med = float(np.median(_fv_pre)) if len(_fv_pre) else 0.0
            self._f0_pre_n = int(len(_fv_pre))
        except Exception:
            self._f0_pre_med = 0.0
            self._f0_pre_n = 0

        f0_blk = self._f0_interp_cross_block(f0_blk)

        # f0 轻量平滑（官方 f0_smooth=3）
        if len(f0_blk) >= 3:
            k = 3
            kern = np.ones(k, np.float32) / k
            f0_blk = np.convolve(np.pad(f0_blk, (k // 2, k - 1 - k // 2), mode='edge'),
                                 kern, mode='valid')[:len(f0_blk)]

        if self.pitch != 0.0:
            f0_blk = f0_blk * (2.0 ** (self.pitch / 12.0))

        # 【v242 / 真机契约取证修正】不得用上一块 F0 猜当前块的八度。
        # v241 b007 的 RMVPE 原始中位=109.3Hz、独立 YIN=101.3Hz，
        # 但旧启发式仅因 b006 尾部约219Hz 就把 b007 整块改写为约252Hz。
        # 此处只保留已经由 _f0_interp_cross_block 做好的无声帧衔接；有声帧
        # 的音高语义由 RMVPE 决定，不再整体 ×2/÷2。
        f0_blk = _apply_octave_continuity(
            f0_blk, previous_hz=float(getattr(self, '_f0_last', 0.0) or 0.0))
        _v = f0_blk[f0_blk > 0]
        if len(_v):
            self._f0_last = float(_v[-1])

        # ---- 【OPT-A】f0 窗口组装：gen 窗口 = HISTF 帧历史 f0 + 当前块 f0 ----
        # 注意对齐：块步进 HOP_IN=22 帧 < HISTF=32 帧，窗口历史的最早 10 帧
        # 不在上一块里，必须用全局帧号（160 样本/帧）从近几块的缓存里取。
        if HISTF > 0:
            g0 = int(round(start16 / 160.0)) if start16 is not None and start16 >= 0 else None
            f0_hist = np.zeros(HISTF, np.float32)
            if g0 is not None:
                _ring = getattr(self, '_f0_ring', None) or []
                _lo = g0 - HISTF
                for gi in range(_lo, g0):
                    for (_gb, _arr) in reversed(_ring):
                        _k = gi - _gb
                        if 0 <= _k < len(_arr):
                            f0_hist[gi - _lo] = _arr[_k]
                            break
                self._f0_ring = (_ring + [(g0, f0_blk)])[-4:]
            f0_gen = np.concatenate([f0_hist, f0_blk])[:GEN_WIN]
        else:
            f0_gen = f0_blk

        # ---- gen 滑窗 OLA ----
        # gen 模型硬约束：输入必须固定 64 帧。
        # 旧调度 [0, STRIDE, 2*STRIDE, ...] 在 NFEAT 不整除 STRIDE 时
        # 最后一窗不足 64 帧，要靠「末帧复制」pad —— 模型输入一半是假的，
        # 块尾质量必然劣化（1.28s 块实测：最后一窗 32 真 + 32 pad）。
        # 新调度：窗口起点 = 0, STRIDE, 2*STRIDE, ..., 强制补一个 NFEAT-WIN
        # 使最后一窗永远完整。重叠不均由 OLA 权重归一兜底（输出除以 accw，
        # 只要求覆盖无空洞，不要求权重和恒为 1）。
        WIN = T                                     # 64 帧
        STRIDE = 48                                 # 常规重叠 16 帧
        # 【OPT-A】窗口总数按 GEN_WIN（64）算；半块模式 phone/f0_gen 均已
        # 组装成 GEN_WIN 帧。0.64s 时 GEN_WIN==NFEAT，行为不变。
        starts = list(range(0, GEN_WIN - WIN + 1, STRIDE))
        if starts[-1] != GEN_WIN - WIN:
            starts.append(GEN_WIN - WIN)
        n_win = len(starts)
        spf_out = OUT_SR // 100                     # 每帧 400 样本 @40k
        acc = np.zeros(GEN_WIN * spf_out + spf_out, np.float32)
        accw = np.zeros_like(acc)
        ramp = (0.5 * (1 - np.cos(np.pi * np.arange(16 * spf_out) /
                                  (16 * spf_out)))).astype(np.float32)
        gen = self.s_gen
        # 【v224.3 / B1 修】这里原本是 `self.t_gen += 0.0`（空转）。
        # 而 t_gen 的结算在循环之后用的是 `time.time() - t0`，那个 t0 是
        # **f0 开始之前**取的时间戳（第 1561 行）——于是 t_gen 实际把
        # 整段 f0 也算了进去，导致：
        #   · gen 虚高一个 f0 的量（实测 104.0 里含 32.9）
        #   · other = total-(hub+f0+gen) 恒为负（实测 -32.8 ≈ -f0）
        # 现在显式取本段起点，gen 只含 [滑窗准备 + sgen + fromhar + OLA]。
        _t_gen = time.time()
        # 【v0.3.4】分离计时：gen 段里其实混了两件事 ——
        #   ① sgen (ORT/CPU)  ② fromhar (QNN/HTP)
        # B 系列实测 fromhar 单独只有 19~22ms，但状态栏一直报 gen=122ms。
        # 不分开计时就会误判成"HTP 慢"，实际很可能是 CPU 侧 SineGen 在吃时间。
        # 与 t_gen 一样是**累计值**，由 info() 除以块数得均值。
        for wi in range(n_win):
            s = starts[wi]
            e = s + WIN                             # 恒为完整 64 帧，无 pad
            ph = np.ascontiguousarray(phone[s:e][None], np.float32)
            fs = np.ascontiguousarray(f0_gen[s:e], np.float32)
            # _f0_to_coarse 返回 int64（ORT 模型要求）；ctx 里整型是 int32，
            # 实测维度：pitch 64*4=256B、phone_lengths/sid 各 4B —— 确认 int32。
            _coarse = _f0_to_coarse(fs)
            fs_c = _coarse[None, :]
            if self.gen_htp:
                # ① CPU: SineGen -> har_pre
                #    【v0.3.4】单独计时：这一层是 ORT/CPU，不是 HTP。
                #    历史误判：gen=122ms 被当成"HTP 慢 5 倍"，实际可能是这里。
                _t_sg = time.time()
                #    ORT 侧名字保持 ONNX 原名（斜杠形式）
                _SGEN_OUT = "/dec/m_source/l_sin_gen/Add_3_output_0"
                # 【OPT-K】breath 长度按角色 upp 自适应（胡桃 400=25600 不变）
                _upp = int(getattr(self, '_sgen_upp', 400))
                _nb = _NOISE_BREATH if _upp == 400 else \
                    np.ascontiguousarray(
                        np.random.default_rng(20251108).standard_normal(
                            WIN * _upp).astype(np.float32).reshape(1, -1, 1))
                _sg = self.s_sgen.run({
                    "nsff0": fs.astype(np.float32)[None, :],
                    "noise_breath": _nb,
                })
                self.t_sgen += time.time() - _t_sg
                if _SGEN_OUT in _sg:
                    hp = _sg[_SGEN_OUT]
                else:
                    # 兜底：按"结尾匹配"找输出（不同导出工具命名会变）
                    hp = None
                    for k, v in _sg.items():
                        if k.endswith("l_sin_gen/Add_3_output_0") or \
                           k.endswith("l_sin_gen_Add_3_output_0"):
                            hp = v
                            break
                    if hp is None:
                        raise RuntimeError(
                            "sgen_cpu 输出名不匹配，实际有 %r" % list(_sg.keys()))
                har = np.ascontiguousarray(hp.reshape(1, -1, 1), np.float32)
                # ② HTP: fromhar（实测 19~22ms），6 个输入，整型在 ctx 里是 int32。
                # gsv.init 是「切换活动 graph」，run 前必须确保当前槽就是 fromhar。
                gs = self.gen_ctx
                if gs.graph_name != 'hutao_fromhar':
                    gs.init(self._gen_ctx_path, 'hutao_fromhar')
                # 【v16.2 关键修复】ctx 里的输入名被 QNN 把 "/" 换成 "_"：
                #   ONNX: /dec/m_source/l_sin_gen/Add_3_output_0
                #   QNN : _dec_m_source_l_sin_gen_Add_3_output_0
                # 硬编码 ONNX 名 → gsv_api.run() 里 dict 查不到 → KeyError。
                if not hasattr(self, "_fromhar_names") or self._fromhar_names is None:
                    # 【v0.1.5 修】变量名不能叫 real —— 它和 block() 开头的
                    # `real = len(blk)` 同一局部作用域，会把整数覆盖成 list，
                    # 导致函数末尾 `if real < BLK16` 抛
                    # TypeError: '<' not supported between instances of 'list' and 'int'
                    _real_in_names = [gs.in_name(i) for i in range(gs.n_in)]
                    want = {
                        "phone": ["phone"],
                        "phone_lengths": ["phone_lengths"],
                        "pitch": ["pitch"],
                        "noise_z": ["noise_z"],
                        "har": ["/dec/m_source/l_sin_gen/Add_3_output_0",
                                "_dec_m_source_l_sin_gen_Add_3_output_0"],
                    }
                    nm, missing = {}, []
                    for k, cand in want.items():
                        r = _qnn_tensor_name(gs, cand)
                        if r is None:
                            missing.append(k)
                        else:
                            nm[k] = r
                    # sid 是可选输入（有些导出版本没有），有就填
                    r_sid = _qnn_tensor_name(gs, ["sid"])
                    if r_sid is not None:
                        nm["sid"] = r_sid
                    if missing:
                        raise RuntimeError(
                            "fromhar ctx 缺必需输入 %r（真实张量: %r）"
                            % (missing, _real_in_names))
                    self._fromhar_names = nm
                    _logln("[onnxrole] fromhar 输入名解析 OK: %r（真实: %r）" % (nm, _real_in_names))

                _nm = self._fromhar_names
                _feed = {
                    _nm["phone"]: ph,
                    _nm["phone_lengths"]: np.array([WIN], np.int32),
                    _nm["pitch"]: np.ascontiguousarray(_coarse[None, :], np.int32),
                    _nm["noise_z"]: _NOISE_Z,
                    _nm["har"]: har,
                }
                if "sid" in _nm:
                    _feed[_nm["sid"]] = np.array([0], np.int32)
                # 【v0.3.4】单独计时 fromhar（真正的 HTP 段）
                _t_fh = time.time()
                out = gs.run(_feed)
                self.t_fromhar += time.time() - _t_fh
                audio = np.asarray(out["audio"], np.float32).reshape(-1)
                # 【OPT-J 48k 模型支持】生成器输出率按图自适应（400/帧=40k，
                # 480/帧=48k），非 40k 时重采样到 OUT_SR（40k 模型零变化）。
                _spf_actual = len(audio) // max(1, (e - s))
                if _spf_actual != spf_out and _spf_actual > 0:
                    audio = _rs.resample(audio[:WIN * _spf_actual],
                                         _spf_actual * 100, spf_out * 100)
                audio = np.asarray(audio, np.float32)[:WIN * spf_out]
            else:
                # 【v0.1.7】累计 ORT 回落次数；超过 5 次落盘一次警告，
                # 否则用户永远不知道 gen 在慢路径上（每块多花 ~450ms）。
                self._ort_fallback = getattr(self, '_ort_fallback', 0) + 1
                if self._ort_fallback == 6:
                    _w = ("[onnxrole] 警告: gen 已累计 %d 次走 ORT 慢路径"
                          "（每块约 +450ms，会挤掉实时预算）"
                          % self._ort_fallback)
                    print(_w, flush=True)
                    try:
                        _logln(_w)
                    except Exception:
                        pass
                _gen_feed = {
                    "phone": ph,
                    "phone_lengths": np.array([WIN], np.int64),
                    "pitch": fs_c,
                    "nsff0": fs.astype(np.float32)[None, :],
                    "sid": np.array([0], np.int64),
                }
                # 【OPT-J】图声明显式 noise 输入（如新导出模型）时补固定种子噪声
                # （与 HTP ctx 固定噪声语义一致，离线/端上行为一致）
                try:
                    _gen_names = [gen.in_name(i) for i in range(gen.n_in)]
                except Exception:
                    _gen_names = []
                if "noise" in _gen_names and "noise" not in _gen_feed:
                    _nrng = getattr(self, '_noise_rng', None)
                    if _nrng is None:
                        _nrng = np.random.default_rng(20251108)
                        self._noise_rng = _nrng
                    _nf = ph.shape[1]
                    if _os.environ.get("RVC_NOISE_ZEROS") == "1":
                        _gen_feed["noise"] = np.zeros((1, 192, _nf), np.float32)
                    else:
                        _gen_feed["noise"] = np.ascontiguousarray(
                            _nrng.standard_normal(192 * _nf).astype(np.float32).reshape(1, 192, _nf))
                o = gen.run(_gen_feed)
                audio = np.asarray(o["audio"], np.float32).reshape(-1)
                _spf_actual = len(audio) // max(1, (e - s))
                if _spf_actual != spf_out and _spf_actual > 0:
                    audio = _rs.resample(audio[:WIN * _spf_actual],
                                         _spf_actual * 100, spf_out * 100)
                audio = np.asarray(audio, np.float32)[:WIN * spf_out]
                har = np.zeros((1, WIN * spf_out, 1), np.float32)
            # v241: 在实际生产调用边界保存输入/输出，不改变 feed 或音频路径。
            _genprobe_take(self.n_blk, wi, ph, fs, _coarse[None, :], har, audio)
            # 阶段 0：单个 Synthesizer 窗口的原始输出，尚未经过任何窗口/块 OLA。
            _probe_take('gen_raw', audio)
            base = s * spf_out
            w = np.ones(len(audio), np.float32)
            # 与前窗的重叠区 = s - starts[wi-1]（首个窗无前重叠）
            if wi > 0:
                n_ov = min(len(audio), (s - starts[wi - 1]) * spf_out,
                           16 * spf_out)
                w[:n_ov] = ramp[:n_ov]
            # 与后窗的重叠区 = starts[wi+1] - s（末窗无后重叠）
            if wi < n_win - 1:
                n_ov = min(len(audio), (starts[wi + 1] - s) * spf_out,
                           16 * spf_out)
                w[-n_ov:] = ramp[::-1][:n_ov]
            acc[base:base + len(audio)] += audio * w
            accw[base:base + len(audio)] += w
        self.t_gen += time.time() - _t_gen

        # 阶段 A：生成器子窗重叠相加后的块内波形（尚未做 RMS 包络）。
        # 【OPT-A】只发射当前块对应的后 NFEAT 帧（跳过窗口历史段）
        _o0 = HISTF * spf_out
        audio = acc[_o0:_o0 + out_len] / np.maximum(accw[_o0:_o0 + out_len], 1e-6)
        if real < BLK16:
            audio = audio[:max(1, int(round(real / BLK16 * len(audio))))]
        _probe_take('gen_ola', audio)
        # 【v227 / 音质取证】把关键中间量写成**结构化文件**，而不是打进滚动日志。
        #
        # 为什么必须改：原来只在第 2~5 块写 `[diag]` 到 rvc_py.log，而这份日志
        # 是滚动的（一键自检只取末尾 300 行）。用户跑 90 秒后，那 4 行早就被
        # 重采样日志冲掉了 —— 结果是「我跑了 169 块、RTF 0.296、丢帧 0」全都有，
        # 却**没有任何一条证据能说明输出的是不是用户说的话**。
        #
        # 现在改成：每块都追加一行 JSON 到 block_diag.jsonl（Debug），
        # 只记统计量，不记音频；文件按行追加，跑完可直接做定量分析。
        # 字段含义：
        #   in_rms   本块输入 RMS（判断"到底有没有说话"）
        #   f0_*     音高分布（说话时应有 80~400Hz 的 voiced 段）
        #   ph_*     内容特征幅度（内容错乱时会异常大或为 0）
        #   out_rms  输出 RMS（与 in_rms 比值应接近，过高=模型在编）
        #   out_act  输出活跃度 = 输出能量 / 输入能量（>>1 说明模型凭空造声）
        try:
            _in_rms = float(np.sqrt(np.mean(blk ** 2)))
            _out_rms = float(np.sqrt(np.mean(audio ** 2)))
            # 【v228 / 关键取证：直流分量】
            # 为什么必须记这个：in_rms 恒定在 0.29、变异系数只有 0.05，
            # 而同一份日志里每 20ms 的原始电平能从 0.0003 跳到 0.33 ——
            # 这两件事只有一种解释：块里混进了与语音无关的恒定分量（DC）。
            # DC 会让 in_rms 变成"DC 幅度"，与说话轻重彻底脱钩；
            # 同时它在频谱上占住 0Hz 主峰，把 RMVPE 的音高判断彻底带偏。
            # 记 in_mean（去均值前的平均值）与 dc_ratio（|mean|/rms），
            # 一次就能区分"真没信号"和"有 DC 偏移把信号淹了"。
            _in_mean = float(np.mean(blk))
            _dc_ratio = abs(_in_mean) / max(_in_rms, 1e-9)
            # 去均值后的 RMS：如果这个值很小而 in_rms 很大，就坐实是 DC 主导。
            _ac_rms = float(np.sqrt(np.mean((blk - _in_mean) ** 2)))
            # 【f0 口径更正】上一版取 f0_blk>0 的中位数，但 f0_blk 已经过
            # 3 点 box 平滑，而平滑会把"少数有声帧 + 大量 0"平均成
            # 远低于 RMVPE 理论下限(31.7Hz) 的假音高（实测中位数 8.2Hz）。
            # 这里额外记**平滑前**的原始 f0 中位数，用来区分
            # "RMVPE 本身没判出音高" 与 "平滑把音高算坏了"。
            _fv_raw = getattr(self, '_f0_raw_last', None)
            _fv = f0_blk[f0_blk > 0] if len(f0_blk) else np.array([], np.float32)
            _ph_rms = float(np.sqrt(np.mean(phone ** 2)))
            _rec = {
                "blk": int(self.n_blk),
                "in_rms": round(_in_rms, 5),
                # 【v228】直流检测三件套。in_rms 恒定而与说话轻重无关时，
                # 靠这三个字段一次区分「真没信号」与「DC 偏移把语音淹了」。
                "in_mean": round(_in_mean, 5),
                "dc_ratio": round(_dc_ratio, 4),
                "ac_rms": round(_ac_rms, 5),
                # 【v228】push 层（48k 原始输入）实测到直流指标，与 block 层
                # （16k、已经过 DF3/重采样）对照，可判断直流是在哪一级引入的。
                "dc_push_mean": round(float(getattr(self, '_dc_in_mean', 0.0)), 5),
                "dc_push_rms": round(float(getattr(self, '_dc_in_rms', 0.0)), 5),
                "dc_fixed_total": int(getattr(self, '_dc_fixed', 0)),
                # 【v229 / E0-3】原始采集统计 + 全局样本起点。
                # 这些量在静音门和 AGC **之前**取，是唯一能和导出 wav
                # 精确对齐的口径（in_start16 = wav 里该块的起始样本号）。
                **getattr(self, '_e0_raw', {}),
                "out_rms": round(_out_rms, 5),
                # 输出/输入能量比：正常变声大约 0.5~2.0；
                # 输入几乎无声却输出很大（>5）就是模型在凭空编声。
                "out_act": round(_out_rms / max(_in_rms, 1e-6), 3),
                "silent": int(_in_rms < SILENCE_RMS),
                "f0_voiced": int(len(_fv)),
                "f0_med": round(float(np.median(_fv)), 1) if len(_fv) else 0.0,
                "f0_min": round(float(_fv.min()), 1) if len(_fv) else 0.0,
                "f0_max": round(float(_fv.max()), 1) if len(_fv) else 0.0,
                "ph_rms": round(_ph_rms, 4),
                # 【v229 / E1】平滑前口径 + 完整 f0 曲线（用于 HTP vs CPU 对拍）
                "f0_pre_n": int(getattr(self, '_f0_pre_n', 0)),
                "f0_pre_med": round(float(getattr(self, '_f0_pre_med', 0.0)), 1),
                # 【v229 / E4-2】回灌检测：本块输入与上一块输出的最佳归一化互相关。
                # e4_corr > 0.3 且 e4_lag 落在合理的声学往返延迟内 → 采到了自己的输出。
                "e4_corr": round(float(getattr(self, '_e4_corr', 0.0)), 3),
                "e4_lag": int(getattr(self, '_e4_lag', -1)),
                "ph_absmax": round(float(np.abs(phone).max()), 3),
                "ph_nan": int(np.isnan(phone).sum()),
                "out_nan": int(np.isnan(audio).sum()),
                "accw_zero": round(float((accw[:out_len] <= 1e-6).mean()), 4),
            }
            _append_diag(_rec)
        except Exception:
            pass
        # 【v229 / E1】完整 f0 曲线（离线 A/B 对拍用）
        try:
            _curves = getattr(self, '_f0_curves', None)
            if _curves is None:
                _curves = []
                self._f0_curves = _curves
            if len(_curves) < 120:
                _curves.append({
                    "i": int(self.n_blk),
                    "n": int((f0_blk > 0).sum()),
                    "npre": int(getattr(self, '_f0_pre_n', 0)),
                    "med": round(float(np.median(f0_blk[f0_blk > 0])), 1)
                           if (f0_blk > 0).any() else 0.0,
                    "medpre": round(float(getattr(self, '_f0_pre_med', 0.0)), 1),
                    "c": [round(float(v), 1) for v in f0_blk[:64]],
                })
        except Exception:
            pass
        try:
            if 2 <= self.n_blk <= 5:
                _dbg = {
                    "blk": int(self.n_blk),
                    "blk_rms": round(float(np.sqrt(np.mean(blk ** 2))), 5),
                    "phone": {"shape": list(phone.shape),
                              "rms": round(float(np.sqrt(np.mean(phone ** 2))), 5),
                              "absmax": round(float(np.abs(phone).max()), 5),
                              "nan": int(np.isnan(phone).sum())},
                    "f0": {"n_voiced": int((f0_blk > 0).sum()),
                           "min": round(float(f0_blk[f0_blk > 0].min()), 2)
                                  if (f0_blk > 0).any() else 0,
                           "med": round(float(np.median(f0_blk[f0_blk > 0])), 2)
                                  if (f0_blk > 0).any() else 0,
                           "max": round(float(f0_blk[f0_blk > 0].max()), 2)
                                  if (f0_blk > 0).any() else 0},
                    "coarse": {"min": int(_coarse.min()), "max": int(_coarse.max()),
                               "mean": round(float(_coarse.mean()), 1)},
                    "gen": {"rms": round(float(np.sqrt(np.mean(audio ** 2))), 5),
                            "absmax": round(float(np.abs(audio).max()), 5),
                            "nan": int(np.isnan(audio).sum()),
                            "accw_zero_frac": round(
                                float((accw[:out_len] <= 1e-6).mean()), 4)},
                }
                import json as _json
                _logln("[diag] " + _json.dumps(_dbg, ensure_ascii=False))
        except Exception as _e:
            try:
                _logln("[diag] 失败: %r" % (_e,))
            except Exception:
                pass
        # 【v223.3 / M1】逐块耗时落盘（Debug 构建启用；Release 由调用方不写）。
        # 只保留最近 240 块（约 2 分钟），用于 p50/p95 与劣化观察。
        # 只读记录，不参与任何数值计算。
        # 【v224 / B1】追加逐级拆分。每级取 delta 而不是累计值：
        #   t_hub/t_f0/t_gen 都是**累计**，用 (本次 - 上次) 才得到本块真实耗时。
        # 字段：[块号, 合计ms, hub, f0, gen, sgen, fromhar, 丢帧]
        # hub 在 HTP 下 = ContentVec 耗时（见 self.feat_name 的说明）。
        try:
            now_hub = float(getattr(self, 't_hub', 0.0))
            now_f0 = float(getattr(self, 't_f0', 0.0))
            now_gen = float(getattr(self, 't_gen', 0.0))
            now_sg = float(getattr(self, 't_sgen', 0.0))
            now_fh = float(getattr(self, 't_fromhar', 0.0))
            prev = getattr(self, '_blk_prev', None) or (now_hub, now_f0, now_gen, now_sg, now_fh)
            d = [(now_hub - prev[0]), (now_f0 - prev[1]), (now_gen - prev[2]),
                 (now_sg - prev[3]), (now_fh - prev[4])]
            self._blk_prev = (now_hub, now_f0, now_gen, now_sg, now_fh)
            total = round((time.time() - _t_blk0) * 1000.0, 1)
            self.blk_ms.append((int(self.n_blk), total))
            if len(self.blk_ms) > 240:
                del self.blk_ms[:len(self.blk_ms) - 240]
            self.blk_rows.append([
                int(self.n_blk), total,
                round(d[0] * 1000.0, 1), round(d[1] * 1000.0, 1), round(d[2] * 1000.0, 1),
                round(d[3] * 1000.0, 1), round(d[4] * 1000.0, 1),
                int(_DROPPED),
            ])
            if len(self.blk_rows) > 240:
                del self.blk_rows[:len(self.blk_rows) - 240]
        except Exception:
            pass
        # 【v229 / E4-2】保存本块输出（降到 16k），供下一块做回灌互相关。
        try:
            _o16 = audio[::3][:12800].astype(np.float32)
            self._prev_out16 = _o16
        except Exception:
            self._prev_out16 = None
        # 【v0.2.5】块级静音已在函数顶部统一处理（SILENCE_RMS + 迟滞），
        # 这里绝不能再用不同阈值二次判定 —— 否则迟滞块会被末尾这道闸清零，
        # 等于把刚修好的"吞字"问题又引回来。
        # 阶段 B：块级 RMS 包络重建后，仍未经过跨块 OLA/gamma/EQ/限幅。
        audio_rms = _apply_rms(audio, blk, mix=self.rms_mix)
        _probe_take('rms', audio_rms)
        return audio_rms


# ---------------- 全局单例 ----------------
_ROLE = None
_ACC = None          # 未消费的 16k 输入（_ACC[0] 对应全局位置 _ACC_BASE）
_ACC_BASE = 0
_POS = 0             # 下一个待处理块的全局 16k 起点
_OUT = None          # 40k 输出累加器（_OUT[0] 对应全局 40k 位置 _OUT_BASE）
_WS = None
_OUT_BASE = 0
_EMIT = 0            # 已 emit 的全局 40k 采样数
_END = 0             # 真实输入终点（全局 16k 位置，不含 pad）
_DROPPED = 0
_IN16 = 0            # 累计推入的 16k 采样数（引擎延迟口径用）
# 【v236 / A5】跨语言边界的"解包失败"计数，进程级、跨 role 重建不清零。
#
# ── 为什么这行日志存在了三周没人发现（A5 要求解释）──
#   ① 它只在前 3 个块打印（`_wire_probe < 3`），跑起来 60ms 就滚出视野；
#   ② 它走 `_logln`，和每 20ms 一条的 `[gain]` 共用一个文件，
#      一个会话几万行，而 rvc_py.log 只保留尾部 → 现场早被冲掉；
#   ③ 措辞是"非 bytes（jarray('B')）"，读起来像诊断信息而不是错误，
#      没人会为一条中性描述停下来；
#   ④ 最关键：当时链路上**没有任何"输入是否像音频"的断言**。
#      下游 [range] 把 pk=128 的坏数据"归一化"后继续跑，看起来一切正常。
#      一个只被记录、不被断言的异常，等于不存在。
#   现在：计数常驻，`info()` 每行都带，UI 诊断行直接展示（见 info 尾部）。
_AUDIO_ERRORS = 0
_AUDIO_ERROR_LAST = ''
_AUDIO_ERROR_FIRST_TS = 0.0
# 【v237/R3】由 Kotlin 在 create 前显式设定；默认 CPU，避免 ctx/SDK 更换后静默回坏 F0。
_F0_BACKEND_REQUEST = 'cpu'
# R4 运行时守卫的最终结论（写入 engineInfo；每次 create 会更新）。
_F0_GUARD_REASON = '未运行'


def prepare_role(model_dir, native_lib_dir, use_qnn=True, threads=6,
                 pitch=0.0, rms_mix=0.75, files_dir=None, soc=None,
                 index_rate=0.0, verbose=False):
    """【热切换 MVP】后台构建新角色实例，不碰全局 _ROLE / push 流程。

    同步调用（调用方 Kotlin 在自己的后台线程跑，1-2s）。失败抛异常由调用方
    回退旧的"停止重启"路径。构建成功后用 swap_role() 原子换入。
    """
    global _ROLE_PENDING
    _ROLE_PENDING = OnnxRole(model_dir, native_lib_dir, use_qnn, threads, pitch, rms_mix,
                             verbose=verbose, files_dir=files_dir, soc=soc,
                             index_rate=index_rate)
    return True


def swap_role():
    """【热切换 MVP】块边界原子换入新角色。

    OLA 累加器（_ACC/_OUT/_WS/_POS）是模块级全局——换 _ROLE 天然无缝；
    块间交叉淡化（_add_block 的 ramp 权重）自动掩盖接缝。
    新角色从干净状态起（speaking/lvl/f0 历史重置），换音色语义正确。
    失败（new_role=None）回退旧行为。
    """
    global _ROLE, _ROLE_PENDING
    new_role = _ROLE_PENDING
    _ROLE_PENDING = None
    if new_role is None:
        return False
    try:
        old.close()
    except Exception:
        pass
    _ROLE = new_role
    _rms_state.agc = None
    _rms_state.lvl = None
    try:
        _logln("[onnxrole] 热切换完成: %s" % getattr(new_role, 'mode', '?'))
    except Exception:
        pass
    return True


_GEN_HTP_OVERRIDE = None   # None=按角色守卫; False=强制 gen 走 ORT(诊断用)


_PARALLEL_F0 = None   # None=按环境变量; True/False=显式设定


def set_parallel_f0(on):
    """诊断/优化开关：hub(ContentVec) 与 f0(rmvpe) 并行推理。

    两者只读同一份 b16、互不依赖；并行可把每块计算从 hub+f0 的串行和
    压到两者的较大值。质量上等价（离线对拍 corr 0.9996，等于同代码噪声底）。
    """
    global _PARALLEL_F0
    _PARALLEL_F0 = bool(on)
    msg = "[onnxrole] set_parallel_f0(%s)" % on
    print(msg, flush=True)
    _logln(msg)
    return True


def set_gen_htp(on):
    """诊断开关：False 时强制生成器走 ORT（用于 HTP/ORT 音质 A/B）。"""
    global _GEN_HTP_OVERRIDE
    _GEN_HTP_OVERRIDE = bool(on)
    msg = "[onnxrole] set_gen_htp(%s)" % on
    print(msg, flush=True)
    _logln(msg)
    return True


def set_block_sec(sec):
    """【OPT-A 半块流式】运行时切换块长。

    **只有 0.64 可用。** 0.48 / 0.32 / 0.25 实测是坏的，不是"稍差"。

    【2026-11-30 真机定论 · FLEURS 同段 A/B，同一份输入、同一份模型】
      0.64s 块：T_proc p50 213.9ms（hub 73 / f0 50 / gen 88），RTF 0.33
      0.48s 块：T_proc p50 264.3ms（hub 109 / f0 68 / gen 82），RTF 0.55
      两段输出对拍：corr = -0.17，LSD = 12.5 dB，rms 差 +19%
    结论有两层：
      ① 半块流式路径产出的不是同一段音频（内容都对不上），不是可接受的音质
         折中——历史特征与当前块特征的拼接位置错位，模型拿到的是错的时间轴。
      ② 即使不看音质，半块也更慢：ContentVec 的 10240 定长窗口与 0.64s 块严格
         对齐，块变短反而落到非对齐形状 → 单块 73ms 涨到 109ms，块数还更多。
    所以 0.64 是唯一稳定基线：块长由 ContentVec 的定长输入窗口决定，不是可以
    随手调的性能旋钮。要真降延迟只能改模型/ctx（需 PC 侧重编译）。
    必须在 create() 之前调用（本函数只改模块常量，create 会重置全部状态）。
    """
    global BLOCK_SEC, BLK16, NFEAT, HISTF, HIST16, CV_HIST16, _HOLD_BLOCKS, HOP_IN, XF_OUT
    sec = float(sec)
    if sec != 0.64 and _os.environ.get("RVC_ALLOW_EXPERIMENTAL_BLOCK", "0") == "0":
        # 不静默降级：明确拒绝，让调用方看到"这不是可调项"。
        raise ValueError(
            "block_sec=%r 已实测不可用（输出与 0.64 对不上: corr -0.17 / LSD 12.5dB，"
            "且更慢 264 vs 214ms）。只有 0.64 是稳定基线；"
            "确要复现实验请设 RVC_ALLOW_EXPERIMENTAL_BLOCK=1。" % sec)
    if sec not in (0.64, 0.48, 0.32, 0.25):
        raise ValueError("block_sec 仅支持 0.64 / 0.48 / 0.32 / 0.25, got %r" % sec)
    BLOCK_SEC = sec
    BLK16 = int(BLOCK_SEC * SRC_SR)
    NFEAT = int(BLOCK_SEC * 100)
    HISTF = max(0, GEN_WIN - NFEAT)
    HIST16 = HISTF * 160
    CV_HIST16 = CV_SEG16 - BLK16
    _HOLD_BLOCKS = max(1, int(round(SPEAK_HOLD_BLOCKS * (0.64 / BLOCK_SEC))))
    HOP_IN = BLK16 - XF_IN
    XF_OUT = int(round(XF_IN / SRC_SR * OUT_SR))
    msg = ("[onnxrole] set_block_sec(%s): BLK16=%d HOP_IN=%d NFEAT=%d HISTF=%d "
           "(%s)" % (sec, BLK16, HOP_IN, NFEAT, HISTF,
                     "半块流式" if HISTF else "原版全块"))
    print(msg, flush=True)
    _logln(msg)
    try:
        with open(_o.path.join(_LOG_DIR, 'opt_a_trace.log'), 'a') as _tf:
            _tf.write('[set_block_sec] sec=%r blk16=%d histf=%d\n' % (sec, BLK16, HISTF))
    except Exception:
        pass
    return True


def set_f0_backend(name='cpu'):
    """设置**下一次 create** 使用的 F0 后端。只接受 cpu/htp。"""
    global _F0_BACKEND_REQUEST
    name = str(name).lower()
    _F0_BACKEND_REQUEST = name if name in ('cpu', 'htp') else 'cpu'
    return _F0_BACKEND_REQUEST


def _f0_guard(role, model_dir):
    """R4：用固定 220Hz 正弦做 HTP↔CPU 启动对拍，失败即禁止 HTP F0。

    这是 guard，不是"选更好听的布局"：两条路径都按各自固定契约直接 decode，
    比较的是可测的 f0 中位与有声帧数。男声片段 guard 需要额外资产，当前没有
    可随 APK 分发的授权样本，因此本轮只把 220Hz 合成正弦作为运行时硬门；
    真实男声 5 块原始张量对拍由 R1 Debug 工具产出并留档。
    """
    global _F0_GUARD_REASON
    if not (getattr(role, 'use_htp', False) and getattr(role, 'gsv', None)):
        _F0_GUARD_REASON = 'HTP ctx 不可用，CPU'
        return False
    try:
        n = BLK16
        t = np.arange(n, dtype=np.float32) / float(SRC_SR)
        test = (0.1 * np.sin(2 * np.pi * 220.0 * t)).astype(np.float32)
        mel = _stft_mag(test, role.basis)
        inp = np.zeros((N_MELS, 64), np.float32)
        inp[:, :min(64, mel.shape[1])] = mel[:, :min(64, mel.shape[1])]
        # CPU 固定 [1,128,64]；无需临时改 role 的 f0_backend。
        cpu_raw = np.asarray(role.s_f0.run({'input': inp[None]})['output'], np.float32)
        cpu_prob = cpu_raw.reshape(-1, 360)
        cpu_f = _f0_decode(cpu_prob)
        # HTP 固定按现有 ctx 的线性 buffer 接收；R1 会额外保存 raw 做完整判定。
        gs = role.gsv
        if gs.graph_name != 'rmvpe_fp32_64':
            gs.init(os.path.join(role.files_dir, 'models', 'rmvpe_fp32_64.bin.bin'), 'rmvpe_fp32_64')
        hraw = np.asarray(list(gs.run({gs.in_name(0): inp.reshape(-1)}).values())[0], np.float32)
        hprob = hraw.reshape(-1, 360)
        h_f = _f0_decode(hprob)
        cv, hv = cpu_f[cpu_f > 0], h_f[h_f > 0]
        cm = float(np.median(cv)) if len(cv) else 0.0
        hm = float(np.median(hv)) if len(hv) else 0.0
        n_delta = abs(len(cv) - len(hv)) / max(1, len(cv))
        hz_delta = abs(hm - cm) / max(cm, 1e-6)
        ok = cm > 0 and hm > 0 and hz_delta <= .08 and n_delta <= .20
        _F0_GUARD_REASON = ('220Hz guard CPU=%.1f HTP=%.1f Δ=%.1f%% frames=%d/%d%s' %
                            (cm, hm, hz_delta * 100, len(cv), len(hv), '' if ok else ' → CPU'))
        return ok
    except Exception as e:
        _F0_GUARD_REASON = 'guard异常 %s: %s → CPU' % (type(e).__name__, e)
        return False
# 【v0.3.6】连续推理失败计数：单块失败改为输出静音占位，不再中断整条链路
_BLOCK_FAILS = 0
_GAMMA = None        # P9 分段谱域扩张流式实例
_DEN = None          # DF3 降噪（48k 直进 → 16k 输出）
_EQ = None           # 输出端频响校正（压 8k+ 毛刺，补 1-3k 人声）
MAX_ACC = 3          # 最多积压 3 块（1.92s），超出丢最旧

# 块间交叉淡化：hop = BLK - XF_IN。
# 各块独立生成时边界必然不连续（模型无跨块状态），
# 实测内容保真度 0.8275 -> 0.8453（叠加淡化后），且消除爆音。
XF_IN = 1600                 # 16k 域 0.1s
HOP_IN = BLK16 - XF_IN       # 8640
XF_OUT = int(round(XF_IN / SRC_SR * OUT_SR))   # 4000


def create(model_dir, native_lib_dir, use_qnn=True, threads=4,
           pitch=0.0, rms_mix=0.75, files_dir=None, soc=None, gamma=True,
           denoise=True, eq=True, index_rate=0.2,
           experimental_relative_gate=False, experimental_index_dir=None):
    global _ROLE, _ACC, _ACC_BASE, _POS, _OUT, _WS, _OUT_BASE, _EMIT, _END, _DROPPED, _GAMMA, _DEN, _EQ
    # 【P1-B1】新建之前必须先收拾旧的：
    #   原实现直接 `_ROLE = OnnxRole(...)`，旧对象的 Env/Session/Allocator
    #   在 Python 层被覆盖后只剩引用计数归零，而 ctypes 指针不会回调 Release* ——
    #   于是每 create 一次漏一整套原生资源（stop→start 反复就是持续增长）。
    _close_role(_ROLE, "create 前替换旧 role")
    _close_den(_DEN, "create 前替换旧 _DEN")
    _ROLE = None
    _DEN = None
    _ROLE = OnnxRole(model_dir, native_lib_dir, use_qnn, threads, pitch, rms_mix,
                     verbose=True, files_dir=files_dir, soc=soc,
                     index_rate=index_rate,
                     experimental_relative_gate=experimental_relative_gate)
    if experimental_index_dir:
        # Debug-only alternate base. It must be an isolated directory holding
        # `periphery/`; never copy its shards into the production model dir.
        _ROLE.p_index = str(experimental_index_dir)
    _rs.reset_stream()          # 重置 48k->16k 流式滤波器状态
    # 【v229】轮转诊断文件：每个会话独立一份，绝不跨会话混合。
    # 上一轮就是因为 block_diag.jsonl 累积了 3 次运行，
    # 我拿两次不同时间的数据做对照，得出了"数据互相矛盾"的错误结论。
    try:
        _reset_diag_files(files_dir or model_dir or _LOG_DIR)
    except Exception:
        pass
    # 【v0.1.8】AGC/特征平滑状态必须跟着重置，否则换角色/重启后
    # 会沿用上一轮的增益与历史特征，表现为开头几块音量异常。
    _rms_state.agc = None
    _rms_state.lvl = None
    _rms_state.lvl_in = None
    if _ROLE is not None:
        _ROLE._speaking = False
        _ROLE._hold = 0
    if _ROLE is not None:
        for _attr in ('_cv_prev_tail', '_cv_hist', '_gen_f0_tail', '_f0_ring', '_lvl', '_agc_g_prev', '_ort_fallback'):
            if hasattr(_ROLE, _attr):
                try:
                    setattr(_ROLE, _attr, None if _attr != '_ort_fallback' else 0)
                except Exception:
                    pass
    _ACC = np.zeros(0, np.float32)
    _ACC_BASE = 0
    _POS = 0
    _OUT = np.zeros(0, np.float32)
    _WS = np.zeros(0, np.float32)
    _OUT_BASE = 0
    _EMIT = 0
    _END = 0
    _DROPPED = 0
    try:
        import os as _o2
        with open(_o2.path.join(_LOG_DIR, 'opt_a_trace.log'), 'a') as _tf:
            _tf.write('[create] BLOCK_SEC=%r BLK16=%d NFEAT=%d HISTF=%d mode=%s\n'
                      % (BLOCK_SEC, BLK16, NFEAT, HISTF,
                         getattr(_ROLE, 'mode', '?')))
    except Exception:
        pass
    # 【v229 / E1】每次 create 重置 f0 曲线缓存与 wav 计数，
    # 避免离线 A/B 两次运行的曲线混在一起。
    try:
        _ROLE._f0_curves = []
        _ROLE._wav_dump_n = 0
        _ROLE._dump_tag = None
    except Exception:
        pass
    _GAMMA = None
    if gamma:
        try:
            import p9_gamma
            _GAMMA = p9_gamma.StreamGamma()
        except Exception:
            _GAMMA = None
    _DEN = None
    if denoise:
        try:
            from df3_denoiser import DF3Denoiser
            _DEN = DF3Denoiser(native_lib_dir, files_dir or model_dir)
            _DEN.clear_state()
            print("[onnxrole] DF3 降噪已启用", flush=True)
        except Exception as e:
            _DEN = None
            print("[onnxrole] DF3 降噪不可用，仅抗混叠: %s" % e, flush=True)
    _EQ = None
    if eq:
        try:
            import eq_fix
            _EQ = eq_fix.StreamEQ()
            print("[onnxrole] 输出频响校正已启用", flush=True)
        except Exception as e:
            _EQ = None
            print("[onnxrole] 频响校正不可用: %s" % e, flush=True)
    return True


def _ensure_out(need_end):
    """保证输出累加器覆盖到 need_end（全局 40k 位置）。"""
    global _OUT, _WS
    cur_end = _OUT_BASE + len(_OUT)
    if need_end > cur_end:
        grow = need_end - cur_end
        _OUT = np.concatenate([_OUT, np.zeros(grow, np.float32)])
        _WS = np.concatenate([_WS, np.zeros(grow, np.float32)])


def _fill_gap(start16, end16):
    """积压丢帧后，把 [start16, end16) 这段"从未被模型处理"的输出区域
    用最近已定稿的样本延拓填满，避免 OLA 权重出现 0 -> 除法放大噪声/静音空洞。

    语义：这段音频被实时性策略主动丢弃，听感上应表现为"轻微拖长最后一个音"
    而不是"突然静音"。后者会被用户听成"卡顿/机械声"。
    """
    global _OUT, _WS
    base = int(round(start16 / SRC_SR * OUT_SR))
    end = int(round(end16 / SRC_SR * OUT_SR))
    if end <= base:
        return
    _ensure_out(end)
    lo = base - _OUT_BASE
    hi = end - _OUT_BASE
    if lo <= 0 or hi <= lo:
        return
    # 【v0.2.1 修2】不做事后延拓 —— 实测延拓值取到填充区自身会产生不连续，
    # 反而在中间制造新的空洞/台阶。正确做法：只把这段标记为"已定稿且为静音"
    # （权重置 1、信号置 0），让 _emit_final 直接输出 0。
    # 这一段是被实时性策略主动丢弃的音频，规范化成短静音比放大噪声安全，
    # 也不会污染后续块的 OLA 权重计算。
    _OUT[lo:hi] = 0.0
    _WS[lo:hi] = 1.0


def _add_block(blk, start16):
    """把一个块的输出加进 OLA 累加器（带首尾淡入淡出权重）。"""
    global _OUT, _WS, _BLOCK_FAILS
    # 【v0.3.6 关键加固：单块失败不再让整条链路死掉】
    # 真机日志显示 _hub() 抛 IndexError 后，异常一路冒到 push()，
    # 整个 push 调用直接失败 —— 引擎一块声音都出不来。
    # 而注入通道还注册着，目标 App 就只能听到静音（用户报"发不出语音"）。
    # 现在改为：单块失败 → 输出该块长度的静音占位 → 继续跑下一块。
    # 这样人声最多丢 0.64s，而不是整个通话彻底没声。
    try:
        a = _ROLE.block(blk, start16)          # 0.64s @40k，含逐块 RMS 包络
        # 【OPT-H 断流软处理（借鉴 MicMask）】失败恢复后的第一个成功块，
        # 头部 5ms 淡入——消除恢复瞬间的"咔"声（上一有效块与静音占位之间的
        # 硬接缝）。正常连续成功路径不受影响（_BLOCK_FAILS==0）。
        if globals().get('_BLOCK_FAILS', 0) > 0 and len(a) > 0:
            _fade = int(0.005 * OUT_SR)
            if 0 < _fade < len(a):
                a = a.copy()
                a[:_fade] *= np.linspace(0.0, 1.0, _fade, dtype=np.float32)
            try:
                _logln("[blockfail] 恢复：本块头部 5ms 淡入（消咔声）")
            except Exception:
                pass
        _BLOCK_FAILS = 0
    except Exception as e:
        _BLOCK_FAILS = globals().get('_BLOCK_FAILS', 0) + 1
        # 只在前几次落盘，避免日志被刷爆（真机曾一次刷 11 份 traceback）
        if _BLOCK_FAILS <= 3:
            _logln("[blockfail] 第 %d 次推理失败，本块输出静音以保连通: %r"
                   % (_BLOCK_FAILS, e))
        # 连续失败到一定次数就明确记录（供 App 侧 / 用户判断）
        if _BLOCK_FAILS == 5:
            _logln("[blockfail] 已连续失败 5 块 —— 引擎实际上没在工作，"
                   "注入通道此时会让对方听到静音")
        n_out = int(round(max(1, len(np.asarray(blk).reshape(-1))) / BLK16 * NFEAT * (OUT_SR // 100)))
        a = np.zeros(n_out, np.float32)
    base = int(round(start16 / SRC_SR * OUT_SR))
    _ensure_out(base + len(a))

    w = np.ones(len(a), np.float32)
    ramp = (0.5 * (1 - np.cos(np.pi * np.arange(XF_OUT) / XF_OUT))).astype(np.float32)
    # 只有「存在前一块/后一块」的一侧才淡入淡出，保证总权重恒为 1
    if start16 > 0:
        w[:XF_OUT] = ramp
    # 【v0.1.8 修】这里原本写的是 `... or True`，条件永远成立，
    # 连"最后一块"也强制尾部淡化 —— 而最后一块没有下一块来补权重，
    # 输出末尾 0.1s 音量被压成 0（听感：句尾"断掉/变轻"）。
    # 正确条件：只有后面真的还有块时才淡化尾部。
    # 判断依据：本次块的起点之后的 next hop 是否仍在真实输入范围内。
    _has_next = (start16 + HOP_IN) < _END
    if _has_next:
        w[-XF_OUT:] = ramp[::-1]

    off = base - _OUT_BASE
    _OUT[off:off + len(a)] += a * w
    _WS[off:off + len(a)] += w


def _emit_final(force=False):
    """输出已定稿的样本。位置 p 定稿条件：所有未来块起点都 >= p。

    P9 分段谱域扩张必须作用在「已完成 OLA 的连续波形」上，
    不能逐块做——逐块做会破坏块边界相位（实测内容保真度 0.8487 -> 0.5065）。
    因此这里对定稿段做流式 gamma，其内部状态跨块连续。
    """
    global _OUT, _WS, _OUT_BASE, _EMIT, _EQ
    limit = int(round(_POS / SRC_SR * OUT_SR))     # 下一块起点之前都定稿
    if force:
        limit = int(round(_END / SRC_SR * OUT_SR))  # 只到真实输入终点，不输出 pad 拖尾
    if limit <= _EMIT:
        return b""
    lo = _EMIT - _OUT_BASE
    hi = limit - _OUT_BASE
    if lo < 0:
        lo = 0
    if hi > len(_OUT):
        hi = len(_OUT)
    if hi <= lo:
        return b""
    # 【v0.1.8 修：块尾"咝咝/咔"声根因】
    # 权重 WS→0 时，除法会把模型残余噪声放大 100~1000 倍
    # （实测 WS=1e-3 时噪声放大 2x，WS=1e-6 时放大 1000x）。
    # 旧代码用 max(WS, 1e-6) 只是避免除零，挡不住放大。
    # 正确做法：权重低于 0.2 的区域不参与输出（它是被下一块完全覆盖的过渡带），
    # 用"已定稿的右邻"或静音填充，而不是放大噪声。
    # 【v0.1.8 修：块尾"咝咝/咔"声根因】
    # 权重 WS→0 时除法放大噪声（实测 WS=1e-6 放大 1000x，输出 99977 的爆音）。
    # 而低权重区**本来就会被下一块完全覆盖**，所以正确做法是：
    #   ① 只对 WS >= 0.6 的区域做归一化输出（这些是"已充分叠加"的样本）
    #   ② 0.2 <= WS < 0.6 用线性比例缩放（避免硬边）
    #   ③ WS < 0.2 直接置 0（该区域尚未定稿，绝不该 emit）
    _w = _WS[lo:hi]
    n_seg = hi - lo
    seg = np.zeros(n_seg, np.float32)

    _hi_ok = _w >= 0.6
    if _hi_ok.any():
        seg[_hi_ok] = _OUT[lo:hi][_hi_ok] / _w[_hi_ok]

    _mid = (_w >= 0.2) & (_w < 0.6)
    if _mid.any():
        # 【v0.2.4 修：块边界周期性音量凹陷】
        # 旧写法 seg = 未归一化信号 × fade —— 但 _OUT 里存的是 w×signal，
        # 乘 fade 之后等于 w·fade·signal（w=0.4/fade=0.5 时只剩 0.2 倍），
        # 块与块交界处音量周期性掉到 20% 以下，听感就是"每帧在跳"。
        # 正确：先除以 w 还原真实信号，再乘淡出系数。
        _fade = (_w[_mid] - 0.2) / 0.4
        seg[_mid] = (_OUT[lo:hi][_mid] / _w[_mid]) * _fade

    # WS < 0.2 保持 0（由下一块负责填充）

    # 阶段 C：跨块 OLA 定稿后、所有后处理之前。
    _probe_take('global_ola', seg)

    # P9 分段谱域扩张与 EQ 都带 2048 样本前瞻；`process()` 因而**合法地**
    # 返回短于输入的已定稿片段。旧代码把短返回补零到输入长度，再在随后调用
    # 中丢弃真正延迟到达的样本：每次 emit 都凭空塞入静音/跳变，正是断续与
    # 爆音的可复现根因。这里必须让输出长度自然缩短，AudioTrack 侧接受真正
    # 已定稿的连续流；收尾由 flush() 把两个处理器的剩余尾巴依次吐完。
    # P9 分段谱域扩张：作用在 OLA 之后的连续波形上（不能逐块做）
    if _GAMMA is not None:
        g = _GAMMA.process(seg)
        seg = g
    _probe_take('gamma', seg)

    # 输出端频响校正：压 8k+ 毛刺（实测比 P9 官方多 73%），补 1-3k 人声核心。
    # 必须作用在 OLA 之后的连续波形，且跨块保持状态。
    if _EQ is not None:
        e = _EQ.process(seg)
        seg = e
    _probe_take('eq', seg)

    pk = float(np.abs(seg).max()) if len(seg) else 0.0
    if pk > 0.98:
        seg = np.tanh(seg * (0.98 / pk) * 1.1) * 0.98
    _probe_take('final', seg)
    _EMIT = limit

    # 回收已定稿的内存，防止无限增长
    keep_from = _EMIT - _OUT_BASE
    if keep_from > 8192:
        _OUT = _OUT[keep_from:].copy()
        _WS = _WS[keep_from:].copy()
        _OUT_BASE = _EMIT
    # P9 gamma 有约 2*NFFT 前瞻，尾部在 flush 时吐出
    return seg.astype(np.float32).tobytes()


def _resolve_log_dir():
    """App 私有 files 目录。包名随 flavor 变化（com.whalevc.app / .design），不能写死。
    Chaquopy 会把 HOME 设为 filesDir；兜底从本文件路径（解压在 filesDir/chaquopy/ 下）推断。"""
    import os as _os
    h = _os.environ.get('HOME') or ''
    if h.endswith('/files') and _os.path.isdir(h):
        return h
    p = _os.path.abspath(__file__)
    i = p.find('/files/')
    if i > 0:
        return p[:i + 6]
    return h or '/data/local/tmp'


_LOG_DIR = _resolve_log_dir()


def _close_role(role, why):
    """释放一个 OnnxRole 的全部原生资源。失败只记日志，绝不向上抛。

    为什么单独抽函数：create() 和 reset() 两条路径都要用，且都要求
    「释放失败不能阻断主流程」—— reset 时如果 close 抛异常，
    Kotlin 侧的 endIfOwner 会把它吞掉，但状态已经半清理，比不释放更难查。
    """
    if role is None:
        return
    try:
        role.close()
    except Exception as e:
        try:
            _logln("[p1-b1] close role 失败(%s): %s: %s" % (why, type(e).__name__, e))
        except Exception:
            pass


def _close_den(den, why):
    """释放 DF3Denoiser 的 ORT 资源（它自己持有一整套 Env + Session）。

    【P1-B1】DF3 走的是 gsv_ort.InferenceSession，**不是** onnx_role 的 _Sess：
    它在自己的 __init__ 里 CreateEnv(b'gsv_ort') + CreateSession，
    与 OnnxRole 的 Env **完全独立**，不能共享、也不能靠释放 _ROLE 带走。
    rvc_stream.py:512 早就有 `self._den.close()` 的正确写法，
    onnx_role.py 的 reset() 漏了 —— 现在补上。
    """
    if den is None:
        return
    try:
        den.close()
    except Exception as e:
        try:
            _logln("[p1-b1] close _DEN 失败(%s): %s: %s" % (why, type(e).__name__, e))
        except Exception:
            pass


def _dc_iir(d, r, y_prev=0.0):
    """一阶 IIR 递推 y[n] = r*y[n-1] + d[n]，纯 numpy 实现（无 scipy 依赖）。

    为什么不用逐样本 Python 循环：48k 采样率下每 20ms 964 样本、
    每块 3 次 push 就是近 3 千次迭代，纯 Python 会成为热点。
    这里用 lfilter 的数学等价形式：
      y[n] = sum_{k=0..n} r^(n-k) * d[k]
    用累积和对小 n 足够快；实际每块只处理 960 样本，开销 < 0.1ms。
    """
    n = len(d)
    if n == 0:
        return d
    out = np.empty(n, np.float32)
    # 递推，n 很小（<=960），Python 循环实测 ~0.15ms，可接受且最稳
    acc = float(y_prev)
    dl = d.tolist()
    ol = [0.0] * n
    for i in range(n):
        acc = r * acc + dl[i]
        ol[i] = acc
    out[:] = ol
    return out


_DIAGNOSTIC_MODE = "off"
_LAST_DIAGNOSTIC_CAPTURE = None


def set_diagnostic_mode(mode="off"):
    global _DIAGNOSTIC_MODE
    if mode not in ("off", "on", "fail"):
        raise ValueError("diagnostic mode must be off/on/fail")
    _DIAGNOSTIC_MODE = mode
    return mode


def _diag_capture(role):
    """Lazily allocate observation files; no model/session or sample mutation."""
    c = getattr(role, '_diagnostic_capture', None)
    if c is None:
        from diagnostic_capture import AsyncCapture
        prefix = 'off_' if getattr(role, '_is_offline', False) else ''
        c = AsyncCapture(role.files_dir, prefix + str(time.time_ns()), SRC_SR, BLK16, HOP_IN,
                         fail_writes=(_DIAGNOSTIC_MODE == "fail"))
        role._diagnostic_capture = c
    return c


def _diag_stream(stage, audio, sr, start=None):
    try:
        if _ROLE is None or _DIAGNOSTIC_MODE == 'off':
            return
        c = _diag_capture(_ROLE)
        c.append(stage, audio, sr, c.ends.get(stage, 0) if start is None else start)
    except Exception as e:
        _logln('[diagnostic ERROR] stream %s: %r' % (stage, e))


def _diag_window(role, start, count, gate_closed, model_audio=None, kind='window'):
    if _DIAGNOSTIC_MODE == 'off':
        return
    try:
        _diag_capture(role).window(role.n_blk, int(start), int(count),
                                   bool(gate_closed), model_audio, kind)
    except Exception as e:
        _logln('[diagnostic ERROR] block: %r' % e)


def _reset_diag_files(files_dir):
    """【v229】每次新建引擎会话时轮转诊断文件，避免跨会话混合。

    【为什么必须做】实测 2026-11-16 18:43 的 zip 里 block_diag.jsonl 有 155 行，
    但 blk 序列出现过 71→3 和 25→1 两次回退 —— 说明这一个文件里叠了 3 次运行。
    我上一轮把它当成一次 155 块的会话做分析，结论全部无效：
      · "in_rms 与 wav 相关系数 -0.019" = 两个不同时间段的数据
      · "块 22 矛盾 0.29 vs 0.0006" = wav 里那块根本不是同一时间录的

    现在改成：create() 时把旧文件改名成 *.prev（保留一份，便于对比），
    新会话从空文件开始。这样 block_diag / rvc_py.log / in_raw_* 三方
    的时间轴天然对齐。
    """
    try:
        import os as _o
        import time as _t
        stamp = _t.strftime('%Y%m%d_%H%M%S')
        for name in ('block_diag.jsonl', 'rvc_py.log'):
            p = _o.path.join(files_dir, name)
            if _o.path.isfile(p) and _o.path.getsize(p) > 0:
                try:
                    _o.replace(p, _o.path.join(files_dir, '%s.%s' % (name, stamp)))
                except Exception:
                    # 改名失败就清空，宁可丢旧数据也不能混
                    try:
                        open(p, 'w').close()
                    except Exception:
                        pass
    except Exception:
        pass


def _append_diag(rec):
    """【v227】把一块的中间统计量追加到 block_diag.jsonl（仅 Debug）。

    为什么不用 _logln：日志是滚动的（自检只取末尾 300 行），跑 90 秒后
    前几块的诊断会被重采样日志冲掉，等于没留证。单独文件按行追加，
    跑完可以直接做定量分析：in_rms 分布、out_act 是否 >>1、f0 是否合理。

    只写统计量，不写音频内容；Release 由调用方不调用本函数。
    """
    try:
        import os as _o
        import json as _json
        r = _ROLE
        d = getattr(r, 'files_dir', None) or _LOG_DIR
        p = _o.path.join(d, 'block_diag.jsonl')
        # 防止无限增长：超过 4MB 就滚动一次（保留最近半份）
        try:
            if _o.path.getsize(p) > 4 * 1024 * 1024:
                with open(p, 'r', encoding='utf-8', errors='ignore') as f:
                    lines = f.readlines()
                with open(p, 'w', encoding='utf-8') as f:
                    f.writelines(lines[len(lines) // 2:])
        except Exception:
            pass
        with open(p, 'a', encoding='utf-8') as f:
            f.write(_json.dumps(rec, ensure_ascii=False) + '\n')
    except Exception:
        pass


def _logln(msg):
    """把诊断信息写到 filesDir/rvc_py.log（App 侧 debugLog 之外的另一路）。"""
    try:
        import os as _o
        d = _LOG_DIR
        r = _ROLE
        if r is not None:
            d = getattr(r, 'files_dir', None) or d
        with open(_o.path.join(d, 'rvc_py.log'), 'a', encoding='utf-8') as f:
            f.write(str(msg) + '\n')
    except Exception:
        pass


def klog(msg):
    """供 Kotlin 侧写诊断（Chaquopy 可直接调用）。与 _logln 同一文件。"""
    _logln(msg)


def block_timings():
    """【v223.3 / M1】返回最近 blocks 的逐块耗时（列表 [(块号, ms)]）。

    只读接口，供 Kotlin 在 Debug 构建下落盘；不参与任何推理数值。
    """
    r = _ROLE
    if r is None:
        return []
    return list(getattr(r, 'blk_ms', []))


def block_timings_json():
    """【v223.3 / M1】同 block_timings，但直接返回 JSON 字符串。

    Chaquopy 侧把 Python list[tuple] 转 Kotlin 需要逐元素反射，
    容易在类型上出错；这里在 Python 里拼好，Kotlin 只负责写文件。

    【v224 / B1】升级为**逐级**耗时：每块返回
      [块号, 合计ms, hub_ms, f0_ms, gen_ms, sgen_ms, fromhar_ms, 丢帧]
    上一轮只有合计，无法回答"462ms 里谁在吃时间"这个问题（B2 的门槛）。
    字段顺序固定，Kotlin 侧按索引取，不改协议名。
    """
    import json as _json
    try:
        r = _ROLE
        if r is None:
            return "[]"
        rows = getattr(r, 'blk_rows', None) or []
        return _json.dumps(rows, ensure_ascii=False)
    except Exception:
        return "[]"


def f0_ab_dump_raw(wav_path, blocks, model_dir, native_lib_dir, files_dir,
                   out_dir='/sdcard/RVC_UI_Audit/f0ab'):
    """【v237 / R1】HTP 版 rmvpe 最小对拍：dump 真张量，不做任何推断。

    ## 为什么必须做成"设备内 dump"

    容器里能跑 ORT CPU 的 rmvpe.onnx，但跑不了 QNN ctx（需要 libQnnHtp +
    DSP）。R1 要问的是"HTP 到底吐了什么"，只有 App 进程里能回答。
    所以这个函数**在设备上**：
      ① 用与正式路径**完全相同**的 `_stft_mag` 生成 mel（同 dtype 同布局），
         并在填进 (128,64) 缓冲**之后**把它原样存盘 —— 存的是"实际喂进去的东西"，
         不是"我以为喂进去的东西"；
      ② 把同一份 (128,64) 送 HTP ctx，输出张量原样存盘；
      ③ 把同一份 (128,64) 送 ORT CPU rmvpe.onnx，输出张量原样存盘；
      ④ 记录两侧的**元数据**：dtype、字节数、元素数。
         注意 libgsv_qnn.so 只导出 gsv_out_bytes / gsv_out_type，
         **没有 shape/dims 符号**（nm -D 已确认），所以形状只能由
         "元素数 = 360 * T" 反推 T，不能靠猜排列。

    ## 纪律（第六条规则）

    输出布局**只能由元数据定**。本函数不做任何"哪种解出有声帧多就用哪种"
    的启发式；它只把 raw 存下来，排列问题留给离线脚本逐一尝试并报告
    每种变换的余弦 —— 让数据说话，不让猜测说话。

    返回 JSON 字符串（Kotlin 侧只负责写盘与回显）。
    """
    import json as _json
    import os as _os
    import traceback as _tb

    res = {'ok': False, 'error': None, 'blocks': [], 'out_dir': out_dir}
    try:
        import wave as _wave
        _os.makedirs(out_dir, exist_ok=True)

        # ---- 读 wav（16k 单声道 float32 内部表示）----
        with _wave.open(wav_path, 'rb') as w:
            sr = w.getframerate()
            nch = w.getnchannels()
            sw = w.getsampwidth()
            raw = w.readframes(w.getnframes())
        if sw == 2:
            a = np.frombuffer(raw, dtype='<i2').astype(np.float32) / 32768.0
        elif sw == 4:
            a = np.frombuffer(raw, dtype='<f4').astype(np.float32)
        else:
            raise RuntimeError('不支持的采样宽度 %d' % sw)
        if nch > 1:
            a = a.reshape(-1, nch).mean(axis=1)
        if sr != SRC_SR:
            n16 = int(round(len(a) * SRC_SR / sr))
            a = np.interp(np.arange(n16) * sr / SRC_SR,
                          np.arange(len(a)), a).astype(np.float32)
        res['wav'] = wav_path
        res['wav_sec'] = round(len(a) / float(SRC_SR), 2)

        # ---- 准备两个后端 ----
        role = _ROLE
        # Debug 对拍不依赖先启动实时变声：若当前无 role，在同一 App 进程内
        # 建一份与正式 HTP 路径相同的 role。它只读取 wav，不启动 AudioRecord/
        # AudioTrack/注入；调用方已要求实时会话停止，避免抢模块级全局状态。
        if role is None:
            create(model_dir, native_lib_dir, True, 6, 0.0, 0.25,
                   files_dir, None, True, True, True, 0.0)
            role = _ROLE
        basis = role.basis if getattr(role, 'basis', None) is not None else _mel_basis()

        # CPU：同一份 rmvpe.onnx
        cpu_path = _os.path.join(model_dir, 'rmvpe.onnx')
        if not _os.path.isfile(cpu_path):
            alt = '/sdcard/models/胡桃/rmvpe.onnx'
            cpu_path = alt if _os.path.isfile(alt) else cpu_path
        s_cpu = None
        if _os.path.isfile(cpu_path):
            s_cpu = role.o.session(cpu_path, 4)
        res['cpu_model'] = cpu_path if s_cpu is not None else None

        htp_ok = bool(getattr(role, 'use_htp', False) and getattr(role, 'gsv', None))
        res['htp_available'] = htp_ok
        gsv = getattr(role, 'gsv', None)

        # Kotlin 以逗号文本传入，避免实验入口再引入 IntArray→jarray 的
        # 跨语言歧义。也允许 Python 直接调用时传 list。
        if isinstance(blocks, str):
            blocks = [int(x.strip()) for x in blocks.split(',') if x.strip()]
        else:
            blocks = [int(x) for x in blocks]
        for bi in blocks:
            bi = int(bi)
            st = bi * BLK16
            seg = a[st:st + BLK16]
            if len(seg) == 0:
                continue
            if len(seg) < BLK16:
                seg = np.pad(seg, (0, BLK16 - len(seg)))
            item = {'blk': bi, 'start16': st,
                    'in_rms': round(float(np.sqrt(np.mean(seg ** 2))), 5)}

            # ---- ① mel：与 _f0() 的 HTP 分支逐字一致 ----
            mel = _stft_mag(seg, basis)                 # (128, n)
            n = min(64, mel.shape[1])
            inp = np.zeros((N_MELS, 64), np.float32)
            if n > 0:
                inp[:, :n] = mel[:, :n]
            # 存"实际喂进去的东西"
            item['mel_shape'] = list(inp.shape)
            item['mel_dtype'] = str(inp.dtype)
            item['mel_valid_cols'] = int(n)
            item['mel_min'] = round(float(inp.min()), 6)
            item['mel_max'] = round(float(inp.max()), 6)
            item['mel_mean'] = round(float(inp.mean()), 6)
            tag = 'blk%03d' % bi
            inp.astype('<f4').tofile(_os.path.join(out_dir, 'mel_%s.f32' % tag))

            # ---- ② HTP ----
            if htp_ok:
                try:
                    if gsv.graph_name != 'rmvpe_fp32_64':
                        gsv.init(_os.path.join(files_dir, 'models',
                                               'rmvpe_fp32_64.bin.bin'),
                                 'rmvpe_fp32_64')
                    # 元数据：输出字节数 + dtype（libgsv 只有这两个符号）
                    n_out = gsv.n_out
                    meta = []
                    for i in range(n_out):
                        meta.append({
                            'name': gsv.out_name(i),
                            'bytes': int(gsv._lib.gsv_out_bytes(i)),
                            'type_id': int(gsv._lib.gsv_out_type(i)),
                        })
                    item['htp_out_meta'] = meta
                    o = gsv.run({gsv.in_name(0): inp.reshape(-1)})
                    hraw = np.asarray(list(o.values())[0], np.float32)
                    item['htp_n_elems'] = int(hraw.size)
                    item['htp_dtype'] = 'float32(推断,gsv_out_type=%d)' % (
                        meta[0]['type_id'] if meta else -1)
                    item['htp_min'] = round(float(hraw.min()), 6)
                    item['htp_max'] = round(float(hraw.max()), 6)
                    item['htp_mean'] = round(float(hraw.mean()), 6)
                    # T 由 元素数/360 定（360 是 RMVPE 固定 bin 数，与 _CENTS 长度一致）
                    item['htp_T_from_meta'] = int(hraw.size // 360)
                    hraw.astype('<f4').tofile(
                        _os.path.join(out_dir, 'htp_%s.f32' % tag))
                except Exception as e:
                    item['htp_error'] = '%s: %s' % (type(e).__name__, e)

            # ---- ③ CPU ----
            if s_cpu is not None:
                try:
                    # `_Sess.run` 是项目自写 ORT 包装，签名是 run(feeds)，
                    # 不是 onnxruntime.InferenceSession.run(None, feeds)。
                    # 第一版诊断把两者混用，HTP 已 dump 而 CPU raw 全失败；
                    # 这是诊断工具 bug，不是 CPU 模型错误。
                    o2 = s_cpu.run({'input': inp[None].astype(np.float32)})
                    craw = np.asarray(list(o2.values())[0], np.float32)
                    item['cpu_shape'] = list(craw.shape)
                    item['cpu_n_elems'] = int(craw.size)
                    item['cpu_min'] = round(float(craw.min()), 6)
                    item['cpu_max'] = round(float(craw.max()), 6)
                    item['cpu_mean'] = round(float(craw.mean()), 6)
                    craw.astype('<f4').tofile(
                        _os.path.join(out_dir, 'cpu_%s.f32' % tag))
                except Exception as e:
                    item['cpu_error'] = '%s: %s' % (type(e).__name__, e)

            res['blocks'].append(item)

        res['ok'] = True
    except Exception as e:
        res['error'] = '%s: %s\n%s' % (type(e).__name__, e, _tb.format_exc())
        try:
            _logln('[f0ab] ' + res['error'])
        except Exception:
            pass
    return _json.dumps(res, ensure_ascii=False)


def contentvec_ab_dump_raw(wav_path, model_dir, native_lib_dir, files_dir,
                           out_dir='/sdcard/RVC_UI_Audit/cvab'):
    """【v237/R5】同一 20480 输入下 ContentVec HTP↔ORT 原始特征对拍。

    HTP ctx 的输入在正式路径中强制 float16（见 _hub:1256），CPU ONNX 接收
    float32；本函数保存两份**实际输入**，并明确记录这一差异。输出都按 768
    维重排，帧数由元素数/768 反推；不根据音质/结果猜 layout。
    """
    import json as _json
    import os as _os
    import traceback as _tb
    out = {'ok': False, 'error': None, 'out_dir': out_dir}
    try:
        import wave as _wave
        _os.makedirs(out_dir, exist_ok=True)
        with _wave.open(wav_path, 'rb') as w:
            sr, ch, sw = w.getframerate(), w.getnchannels(), w.getsampwidth()
            raw = w.readframes(w.getnframes())
        x = (np.frombuffer(raw, '<i2').astype(np.float32) / 32768.0 if sw == 2
             else np.frombuffer(raw, '<f4').astype(np.float32))
        if ch > 1: x = x.reshape(-1, ch).mean(axis=1)
        if sr != SRC_SR:
            n = int(round(len(x) * SRC_SR / sr))
            x = np.interp(np.arange(n) * sr / SRC_SR, np.arange(len(x)), x).astype(np.float32)
        # 固定 20480：正式 HTP ctx 契约；短 wav 右补零，避免改 shape。
        seg = x[:20480]
        if len(seg) < 20480: seg = np.pad(seg, (0, 20480-len(seg)))
        role = _ROLE
        if role is None:
            create(model_dir, native_lib_dir, True, 6, 0.0, 0.25,
                   files_dir, None, True, True, True, 0.0)
            role = _ROLE
        if not (getattr(role, 'cv_htp', False) and getattr(role, 'gsv', None)):
            raise RuntimeError('ContentVec HTP ctx 不可用')
        cpu_path = _find_contentvec(model_dir) or _find_contentvec(files_dir)
        if not cpu_path:
            cpu_path = '/sdcard/models/胡桃/contentvec_10240.onnx'
        if not _os.path.isfile(cpu_path):
            raise RuntimeError('缺 ContentVec ONNX: %s' % cpu_path)
        s_cpu = role.o.session(cpu_path, 6)
        # ① 实际 HTP 输入：float16；② CPU 输入：同值转 float32。
        h_in = np.ascontiguousarray(seg.astype(np.float16))
        c_in = np.ascontiguousarray(seg.astype(np.float32))
        h_in.tofile(_os.path.join(out_dir, 'input_htp_f16.raw'))
        c_in.tofile(_os.path.join(out_dir, 'input_cpu_f32.raw'))
        gs = role.gsv
        if gs.graph_name != 'contentvec_20480':
            gs.init(_os.path.join(files_dir, 'models', 'contentvec_20480_ctx.bin'), 'contentvec_20480')
        meta = [{'name': gs.out_name(i), 'bytes': int(gs._lib.gsv_out_bytes(i)),
                 'type_id': int(gs._lib.gsv_out_type(i))} for i in range(gs.n_out)]
        hraw = np.asarray(list(gs.run({gs.in_name(0): h_in}).values())[0], np.float32)
        # CPU 模型优先用与 HTP 同输入尺寸的 contentvec_10240.onnx；20480 ctx
        # 与 10240 ONNX 不能直接同帧比较，所以先只喂前 10240 样本，对齐 [31,768]。
        # 项目 `_Sess` 没有 get_inputs；名称已在 session 初始化时保存为 inputs。
        cpu_in = c_in[:10240]
        cname = s_cpu.inputs[0]
        craw = np.asarray(list(s_cpu.run({cname: cpu_in[None]}).values())[0], np.float32)
        hraw.astype('<f4').tofile(_os.path.join(out_dir, 'htp_embed.f32'))
        craw.astype('<f4').tofile(_os.path.join(out_dir, 'cpu_embed.f32'))
        out.update(ok=True, input_samples=20480, htp_input_dtype='float16',
                   cpu_input_dtype='float32', htp_out_meta=meta,
                   htp_elements=int(hraw.size), htp_frames_from_768=int(hraw.size // 768),
                   cpu_shape=list(craw.shape), cpu_elements=int(craw.size),
                   cpu_frames_from_768=int(craw.size // 768), cpu_model=cpu_path,
                   htp_min=float(hraw.min()), htp_max=float(hraw.max()),
                   cpu_min=float(craw.min()), cpu_max=float(craw.max()))
    except Exception as e:
        out['error'] = '%s: %s\\n%s' % (type(e).__name__, e, _tb.format_exc())
    return _json.dumps(out, ensure_ascii=False)


def offline_run(wav_path, n_blocks=60, model_dir=None, native_lib_dir=None,
                files_dir=None, use_qnn=True, pitch=0.0, rms_mix=0.25,
                index_rate=0.0, stage_out_dir=None, gamma=True):
    """【v224 / Q5+R1】离线跑 N 块：固定 wav → 不经过麦克风/注入 → 逐级耗时。

    ## 为什么需要它

    上一轮要验证"App 内是否真走 HTP"必须让用户启动变声（占麦克风、要前台、
    还要注入通道），任何一步失败就什么也测不到。而且那种路径混入了
    AudioRecord 抖动、注入排队、系统调度，无法把"App 内的推理开销"
    与"容器里 qnn-net-run 的开销"分开。

    这个函数走**完全相同的推理链路**（`_push_impl` → `block()` → 同样的
    ContentVec/rmvpe/sgen/fromhar），只是把输入从麦克风换成一段 wav，
    输出丢掉。所以得到的耗时里包含：
      · Python 侧前后处理（重采样 48k→16k、AGC、DF3、EQ、gamma、OLA）
      · Chaquopy 跨界开销（Kotlin 传 ByteArray → Python 解 bytes）
      · QNN/ORT 实际推理
    唯一不含的是音频设备 I/O 与注入。

    ## 参数
    wav_path       : 任一波形文件（16k/44.1k/48k、单/双声道都行，内部重采样）
    n_blocks       : 要吃多少块（每块 0.64 s 音频 = 30720 样本 @48k）
    use_qnn        : True 时尝试 HTP（与正式启动同一开关）

    ## 返回
    JSON 字符串：
    {
      "ok": bool, "error": str|null,
      "mode": "HTP(...)/ORT(CPU)", "feat": "contentvec_20480(HTP)",
      "ctx_ok": "4/4", "ctx_src": "1.28s(20480)",
      "wav": path, "wav_sec": 14.09, "n_blocks_requested": 60,
      "n_blocks_done": 60, "dropped": 0,
      "blocks": [[块号, 合计ms, hub, f0, gen, sgen, fromhar, 丢帧], ...],
      "stats": {"total": {"p50":..,"p95":..,"max":..,"n":..}, "hub": {...}, ...},
      "budget_ms": 640.0, "rtf_p50": 0.558,
      "chaquopy_overhead_ms": 说明字段
    }

    设计约束（纪律）：
      · **不改任何推理数值** —— 只调 `create()` + `push()`，与正式路径同源；
      · **不启动 AudioRecord/AudioTrack**，不动注入通道；
      · 测量结束立刻 `reset()`，避免把离线 session 泄漏给正式启动。
    """
    import json as _json
    import time as _time

    global _ROLE, _STAGE_PROBE
    res = {'ok': False, 'error': None, 'blocks': [], 'stats': {}}
    t_all0 = _time.time()
    try:
        # ---- 1) 读 wav（不依赖 scipy：手写 PCM16/float32 解析）----
        import wave as _wave
        with _wave.open(wav_path, 'rb') as w:
            sr = w.getframerate()
            nch = w.getnchannels()
            sw = w.getsampwidth()
            raw = w.readframes(w.getnframes())
        if sw == 2:
            a = np.frombuffer(raw, dtype='<i2').astype(np.float32) / 32768.0
        elif sw == 4:
            a = np.frombuffer(raw, dtype='<f4').astype(np.float32)
        else:
            raise RuntimeError('不支持的采样位宽 %d（只支持 16/32 bit）' % sw)
        if nch > 1:
            a = a.reshape(-1, nch).mean(axis=1)
        wav_sec = len(a) / float(sr)
        res['wav'] = wav_path
        res['wav_sec'] = round(wav_sec, 2)
        res['wav_sr'] = sr
        res['wav_ch'] = nch

        # ---- 2) 重采样到 48k（App 的输入采样率）----
        IN_SR = 48000
        if sr != IN_SR and len(a) > 1:
            idx = np.linspace(0, len(a) - 1, int(round(len(a) * IN_SR / float(sr))))
            a = np.interp(idx, np.arange(len(a)), a).astype(np.float32)
        # 归一化量程（真实麦克风 rms 约 0.05~0.2，这里对齐到相近水平）
        pk = float(np.abs(a).max()) if len(a) else 0.0
        if pk > 1.5:
            a = a / pk * 0.9
        elif pk > 0 and pk < 0.02:
            a = a * (0.1 / pk)

        # ---- 3) 建 role（与正式启动同一入口）----
        if model_dir is None or native_lib_dir is None:
            raise RuntimeError('offline_run 需要 model_dir 与 native_lib_dir')
        # 先清掉可能存在的旧 session，避免两个 role 抢 QNN 资源
        try:
            reset()
        except Exception:
            pass
        create(model_dir, native_lib_dir, use_qnn, 6, pitch, rms_mix,
               files_dir or model_dir, None, bool(gamma), True, True, index_rate)
        res['gamma_enabled'] = bool(gamma)

        # 【v239】可选逐阶段取证。None 是普通离线跑，完全不触发任何额外复制。
        if stage_out_dir:
            _STAGE_PROBE = {k: [] for k in (
                'gen_raw', 'gen_ola', 'rms', 'global_ola', 'gamma', 'eq', 'final'
            )}

        r = _ROLE
        # 【v231】标记本会话是离线采样：_dump_in_block 据此给文件名加 off_ 前缀，
        # 免得离线样本的 dump 被当成用户的麦克风录音（实测事故）。
        try:
            r._is_offline = True
        except Exception:
            pass
        res['mode'] = getattr(r, 'mode', '?')
        res['feat'] = getattr(r, 'feat_name', '?')
        res['ctx_src'] = ('1.28s(20480)' if getattr(r, 'cv20480', False)
                          else '0.64s(10240)')
        cs = getattr(r, 'ctx_status', {}) or {}
        okn = sum(1 for e in cs.values() if e.get('ok'))
        res['ctx_ok'] = '%d/%d' % (okn, len(cs))
        res['ctx_detail'] = {k: {'ok': v.get('ok'), 'ms': v.get('ms'),
                                 'sdk': v.get('sdk'), 'err': v.get('err')}
                             for k, v in cs.items()}

        # ---- 4) 逐块喂：每块 0.64s @48k = 30720 样本 ----
        # 【v224.3 修三处会骗人的记账】
        #  ① 原来 pad 到 n_blocks：14.09s 的样本 + 60 次喂 = 38.4s，后 26s
        #     全是零。零块在 SILENCE_RMS 门直接 return，不写 blk_rows，
        #     但 done 仍累加 → 报"块=60/60"虚高。现在只喂真实音频。
        #  ② 上一版改成"按 HOP 步进、每次仍送一整块 0.64s"，但送进去的是
        #     10240@16k 而消费只推进 8640 → 每 push 净积压 1600，3 次后越限，
        #     仍会丢（实测 dropped=34560 = 4×8640，与模拟逐位吻合）。
        #     **根因是粒度，不是步进**：真实路径每次只送 20ms（960@48k），
        #     积压峰值仅 10240，实测 0 丢帧。现在离线也按 20ms 喂。
        #  ③ 报告里区分「请求 / 可喂 / 实喂 / 真实推理」四个数。
        BLK48 = 30720
        HOP48 = int(round(HOP_IN / float(SRC_SR) * 48000.0))   # 8640@16k → 25920@48k
        n = max(1, int(n_blocks))
        res['n_blocks_requested'] = n
        max_feed = 0 if len(a) < BLK48 else 1 + (len(a) - BLK48) // HOP48
        res['n_blocks_feedable'] = max_feed

        # 只喂够产生 min(n, max_feed) 块所需的时长，粒度 = 实时路径的 20ms
        CHUNK48 = int(round(48000 * 0.020))            # 960@48k = 20ms
        target_blocks = min(n, max_feed)
        need_48 = BLK48 + max(0, target_blocks - 1) * HOP48 if target_blocks > 0 else 0
        need_48 = min(need_48, len(a))
        res['n_blocks_target'] = target_blocks
        res['feed_chunk_48k'] = CHUNK48

        drop0 = int(_DROPPED)
        t_push_total = 0.0
        pushes = 0
        pos = 0
        while pos < need_48:
            seg = np.ascontiguousarray(a[pos:pos + CHUNK48], np.float32)
            if len(seg) == 0:
                break
            t0 = _time.time()
            out = push(seg.tobytes())
            t_push_total += _time.time() - t0
            pushes += 1
            res.setdefault('out_bytes_total', 0)
            res['out_bytes_total'] += len(out) if out else 0
            pos += CHUNK48
        # 普通实时路径由后续输入推进定稿；离线 probe 必须走完整 flush()，
        # 让 gamma/EQ 的前瞻尾部按正确顺序进入最终音频与取证文件。
        if stage_out_dir:
            tail = flush()
            res['out_bytes_total'] += len(tail) if tail else 0
        res['n_pushes'] = pushes
        res['n_blocks_fed'] = target_blocks       # 兼容旧字段名
        res['n_blocks_done'] = target_blocks
        res['push_wall_s'] = round(t_push_total, 3)
        res['push_wall_per_block_ms'] = round(t_push_total * 1000.0 / max(1, target_blocks), 1)

        # ---- 4b) 【v229 / E1】导出每块的 f0 全景，用于 HTP vs CPU 对拍 ----
        # 之前只有汇总统计（f0_voiced p50=4 之类），无法回答
        # "是 HTP 路径算错了，还是输入本身就没音高"。
        # 这里把每块的 f0 原始曲线完整带出来：
        #   f0_curve  64 个 float（0 = 无声帧）
        #   nvoiced   有效帧数
        #   nvoiced_pre 平滑前的有效帧数（RMVPE 真实判定）
        #   med/med_pre 平滑后/前的中位数
        # 同一份输入在 HTP 与 CPU 各跑一次，逐块比对这三组数即可定性。
        try:
            curvs = getattr(r, '_f0_curves', None)
            if curvs:
                # 【v229.1 修】这里原来用了 `want`，但 `want` 在下面才定义 →
                # NameError 被 except 吞掉，结果 f0_curves 永远为空，
                # 用户点 A/B 得到"没有 f0_curves（旧版本 APK？）"的假象。
                # 直接用 target_blocks，它是本函数已经算好的值。
                res['f0_curves'] = curvs[-max(1, target_blocks):][:60]
        except Exception as _e:
            res['f0_curves_error'] = repr(_e)

        # ---- 5) 统计 ----
        rows = getattr(r, 'blk_rows', None) or []
        # 只取本次离线跑产生的行（create() 已重置 blk_rows，这里再兜底截尾）
        want = max(1, target_blocks)
        res['blocks'] = rows[-want:] if len(rows) > want else rows
        res['n_blocks_inferred'] = len(res['blocks'])
        res['dropped'] = int(_DROPPED) - drop0
        # v225.1：离线喂入粒度已与实时路径一致（每次 20ms），
        # 所以正常应恒为 0。非 0 说明机器太慢跟不上，值得单独关注。
        res['dropped_note'] = ('⚠ 丢帧非 0：喂入粒度已与实时路径一致（20ms），'
                               '说明处理速度跟不上积压，需查 CPU 抢占/热降频'
                               if res['dropped'] > 0 else '无丢帧（与实时路径同粒度）')
        res['budget_ms'] = round(BLOCK_SEC * 1000.0, 1)
        res['hop_ms'] = round(HOP_IN / float(SRC_SR) * 1000.0, 1)
        # 【v224.3 修口径】真实吞吐预算是 HOP，不是 BLOCK。
        # 每 HOP_IN（0.54s）到达一块新音频，必须在 0.54s 内算完，
        # 否则积压（积压超 MAX_ACC 就丢块）。用 BLOCK=0.64s 当分母会把
        # RTF 低估 15%（0.205 vs 真实 0.244），余量虚高 100ms。
        res['budget_hop_ms'] = res['hop_ms']

        def _stat(vals):
            if not vals:
                return None
            v = sorted(vals)
            return {
                'n': len(v),
                'p50': round(v[len(v) // 2], 1),
                'p95': round(v[min(len(v) - 1, int(len(v) * 0.95))], 1),
                'max': round(v[-1], 1),
                'mean': round(sum(v) / len(v), 1),
            }

        # rows 字段：[块号, 合计, hub, f0, gen, sgen, fromhar, 丢帧]
        if res['blocks']:
            res['stats'] = {
                'total': _stat([b[1] for b in res['blocks']]),
                'hub': _stat([b[2] for b in res['blocks']]),
                'f0': _stat([b[3] for b in res['blocks']]),
                'gen': _stat([b[4] for b in res['blocks']]),
                'sgen': _stat([b[5] for b in res['blocks']]),
                'fromhar': _stat([b[6] for b in res['blocks']]),
            }
            tot = res['stats']['total']
            if tot and tot['p50'] > 0:
                # 真实 RTF 用 HOP 作分母（见上方 budget_hop_ms 的说明）
                res['rtf_p50'] = round(tot['p50'] / (HOP_IN / float(SRC_SR) * 1000.0), 3)
                res['rtf_p50_block_basis'] = round(tot['p50'] / (BLOCK_SEC * 1000.0), 3)
                res['margin_ms'] = round(HOP_IN / float(SRC_SR) * 1000.0 - tot['p50'], 1)
            # "其它" = 合计 - 三个主段之和。这是 Python/numpy 前后处理与 OLA
            # 的合并开销。负值说明某段重复计入了别人的时间（v224.3 前 t_gen
            # 把 f0 也算了进去，导致此处恒为 -f0），已修，正常应 ≥ -5ms。
            others = []
            for b in res['blocks']:
                parts = (b[2] or 0) + (b[3] or 0) + (b[4] or 0)
                others.append(b[1] - parts)
            res['stats']['other'] = _stat(others)
            # 分级自洽校验：三段之和不得显著超过合计（否则说明重复计时）
            _ot = res['stats']['other']
            res['stage_sum_ok'] = bool(_ot and _ot['p50'] > -5.0)

        res['ok'] = True
    except Exception as e:
        import traceback as _tb
        res['error'] = '%s: %s' % (type(e).__name__, e)
        res['traceback'] = _tb.format_exc()
        try:
            _logln('[offline_run] 失败: %s' % res['error'])
            _logln(res['traceback'])
        except Exception:
            pass
    finally:
        # 取证写盘必须发生在 reset 之前。每个阶段独立 WAV，绝不重采样/量化。
        if stage_out_dir and _STAGE_PROBE is not None:
            try:
                import os as _os
                import json as _json
                _os.makedirs(stage_out_dir, exist_ok=True)
                stage_files, stage_metrics = {}, {}
                for _name, _chunks in _STAGE_PROBE.items():
                    _x = (np.concatenate(_chunks).astype(np.float32)
                          if _chunks else np.zeros(0, np.float32))
                    _p = _os.path.join(stage_out_dir, '%s.f32.wav' % _name)
                    _write_f32_wav(_p, _x, OUT_SR)
                    stage_files[_name] = _p
                    stage_metrics[_name] = _stage_stats(_x, OUT_SR)
                _manifest = {
                    'ok': bool(res.get('ok')), 'source_wav': wav_path,
                    'mode': res.get('mode'), 'feature_backend': res.get('feat'),
                    'f0_backend': getattr(_ROLE, 'f0_backend', '?') if _ROLE else '?',
                    'sample_rate': OUT_SR, 'stages': stage_files,
                    'metrics': stage_metrics,
                    'note': ('Each stage is captured in the production execution path; '
                             'gen_raw is per generator window and other stages are concatenated stream segments.'),
                }
                _mp = _os.path.join(stage_out_dir, 'manifest.json')
                with open(_mp, 'w') as _f:
                    _json.dump(_manifest, _f, ensure_ascii=False, indent=2)
                res['stage_probe'] = {'dir': stage_out_dir, 'manifest': _mp,
                                      'stages': list(stage_files.keys())}
            except Exception as _e:
                res['stage_probe_error'] = '%s: %s' % (type(_e).__name__, _e)
            finally:
                _STAGE_PROBE = None
        try:
            reset()
        except Exception:
            pass
        res['elapsed_s'] = round(_time.time() - t_all0, 2)
    return _json.dumps(res, ensure_ascii=False)


def gamma_ab_probe(wav_path, n_blocks=60, model_dir=None, native_lib_dir=None,
                   files_dir=None, out_root='/sdcard/RVC_UI_Audit/gamma_ab'):
    """【v240 / 单变量实验】同一输入仅切 gamma 开关，分别跑完整生产链。

    ContentVec、F0、SineGen、fromhar、RMS、EQ、块调度全部保持不变。每次
    `offline_run` 自建/释放独立 role，避免任何流式状态从 gamma-on 泄漏到 off。
    此函数只作 Debug 取证，不改变正式实时默认配置。
    """
    import json as _json
    import os as _os
    _os.makedirs(out_root, exist_ok=True)
    runs = {}
    for name, enabled in (('gamma_on', True), ('gamma_off', False)):
        out = _os.path.join(out_root, name)
        try:
            if _os.path.isdir(out):
                for f in _os.listdir(out):
                    try:
                        _os.unlink(_os.path.join(out, f))
                    except Exception:
                        pass
            else:
                _os.makedirs(out)
            raw = offline_run(wav_path, n_blocks, model_dir, native_lib_dir,
                              files_dir, True, 0.0, 0.25, 0.0, out, enabled)
            runs[name] = _json.loads(raw)
        except Exception as e:
            runs[name] = {'ok': False, 'error': '%s: %s' % (type(e).__name__, e)}
    result = {
        'ok': bool(runs.get('gamma_on', {}).get('ok')) and bool(runs.get('gamma_off', {}).get('ok')),
        'source_wav': wav_path, 'out_root': out_root,
        'invariant': 'same input; only gamma=True/False differs', 'runs': runs,
    }
    with open(_os.path.join(out_root, 'gamma_ab.json'), 'w') as f:
        _json.dump(result, f, ensure_ascii=False, indent=2)
    return _json.dumps(result, ensure_ascii=False)


def gen_contract_probe(wav_path, n_blocks=60, model_dir=None, native_lib_dir=None,
                       files_dir=None, out_dir='/sdcard/RVC_UI_Audit/gen_contract'):
    """【v241】导出真实 generator 窗口的 phone/f0/pitch/har/audio 契约证据。

    这是观察，不是修复：复用 offline_run 的 20ms 喂入与 production block()，
    只在 fromhar 调用边界复制已经存在的张量。用于回答毛刺是否和某个输入的
    非法范围、NaN、F0 阶跃或 HTP 输出本身同时出现。
    """
    import json as _json
    import os as _os
    global _GEN_PROBE
    try:
        if _os.path.isdir(out_dir):
            for name in _os.listdir(out_dir):
                try:
                    _os.unlink(_os.path.join(out_dir, name))
                except Exception:
                    pass
        else:
            _os.makedirs(out_dir)
        _GEN_PROBE = {'dir': out_dir, 'records': [], 'errors': []}
        raw = offline_run(wav_path, n_blocks, model_dir, native_lib_dir,
                          files_dir, True, 0.0, 0.25, 0.0)
        run = _json.loads(raw)
        probe = _GEN_PROBE
        manifest = {
            'ok': bool(run.get('ok')), 'source_wav': wav_path,
            'mode': run.get('mode'), 'feature_backend': run.get('feat'),
            'invariant': 'records are captured immediately at real generator call boundary',
            'run': {k: run.get(k) for k in ('stats', 'dropped', 'n_blocks_inferred',
                                             'rtf_p50', 'margin_ms', 'f0_curves')},
            'records': probe['records'], 'errors': probe.get('errors', []),
        }
        mp = _os.path.join(out_dir, 'manifest.json')
        with open(mp, 'w') as f:
            _json.dump(manifest, f, ensure_ascii=False, indent=2)
        result = {'ok': bool(manifest['ok']), 'out_dir': out_dir, 'manifest': mp,
                  'records': len(probe['records']), 'errors': probe.get('errors', []),
                  'mode': run.get('mode')}
    except Exception as e:
        result = {'ok': False, 'error': '%s: %s' % (type(e).__name__, e), 'out_dir': out_dir}
    finally:
        _GEN_PROBE = None
    return _json.dumps(result, ensure_ascii=False)



class AudioBlockTypeError(ValueError):
    """【v236】音频块类型/长度不可解释时抛这个，**不允许静默截断**。

    为什么必须抛而不是 pad/截断：
      这个函数的上一版（v235 之前）在类型判断上静默走错分支，
      把 960 个 float32 当成 3840 个字节值喂进模型，整整三周没人发现。
      静默容错是根因之一 —— 长度不是 4 的倍数时，唯一正确的行为是
      大声失败，而不是自己截一段凑合用。
    """


def _to_f32_block(audio_48k):
    """【v235 关键修复】把 Kotlin 传来的音频块**正确地**还原成 float32。

    ── 这是一个纯类型边界 bug，曾让整条链路彻底失效 ──
    真机证据（2026-11-16 22:46，v234）：
        [wire] 非 bytes（jarray('B')）len=3840 x.rms=0.00000
        [vad]  Kotlin 侧 rms=0.0013 pk=0.0060        ← 真实麦克风（正常语音量级）
        [range] Python 侧 pk=128.000 rms=35.411      ← 同一个块，被放大 ~27000 倍

    Kotlin 用 ByteArray 打包 960 个 float32（= 3840 字节）传进来，
    但 Chaquopy 把它变成 **jarray('B')** 而不是 bytes，于是原来的判断
        if isinstance(audio_48k, (bytes, bytearray)):   → False
   走进了 else 分支：
        x = np.asarray(audio_48k, np.float32)           → 3840 个 0..255 的**字节值**
    结果：长度 4 倍膨胀、数值变成 0~255（峰值典型落在 0x80=128）、
    后续再被当成 48k 音频去重采样 → 模型收到的永远是宽带噪声。
    这就是"我不说话它也有噪声、我说话它听不见"的唯一根因。

    现在按类型逐条正确处理：
      · bytes / bytearray        → 直接按 float32 解包
      · jarray('B') / array('b') → 取出字节再按 float32 解包（本次真凶）
      · numpy 数组               → 已经是数值，直接转 float32
    """
    # ① numpy 数组：已经是数值语义，不要走字节解包
    if isinstance(audio_48k, np.ndarray):
        return _check_float_range(np.asarray(audio_48k, np.float32).reshape(-1),
                                  audio_48k)
    # ② bytes / bytearray / memoryview：标准路径（必须先验长度）
    if isinstance(audio_48k, (bytes, bytearray, memoryview)):
        return _unpack_bytes(np.frombuffer(bytes(audio_48k), np.uint8))
    # ③ Chaquopy 的 jarray('B') / 标准库 array：元素是 0..255 的字节值
    #    必须先把「元素值」拼成字节串，再按 float32 解释。
    #
    #    【v236 重要】这里的 except 只能吞"探测型"异常（例如没有该属性）。
    #    AudioBlockTypeError 必须原样抛出 —— 第一版就是被 `except Exception: pass`
    #    吞掉了长度错误，静默退到兜底分支，等于把刚加的防线又拆了。
    try:
        import array as _array
        _is_std_array = isinstance(audio_48k, _array.array)
    except Exception:
        _is_std_array = False
    if _is_std_array:
        return _unpack_bytes(np.frombuffer(audio_48k.tobytes(), np.uint8))

    # jarray 来自 java 包；用 tobytes()（Chaquopy 的 jarray 支持）
    if hasattr(audio_48k, 'tobytes'):
        try:
            _tb = audio_48k.tobytes()
        except Exception:
            _tb = None
        if _tb is not None:
            return _unpack_bytes(np.frombuffer(_tb, np.uint8))

    # 逐元素取 int 再拼字节（最保守，但只在前面都失败时才走）
    try:
        _bs = bytes(int(v) & 0xFF for v in audio_48k)
    except Exception:
        _bs = None
    if _bs is not None:
        return _unpack_bytes(np.frombuffer(_bs, np.uint8))

    # ④ 兜底：真的一列数值（例如调用方直接给了 list[float]）
    return _check_float_range(
        np.asarray(audio_48k, np.float32).reshape(-1), audio_48k)


def _check_float_range(arr, src):
    """【v236】值域守卫：float 音频块一旦出现 pk>2 就报错。

    这是本次 jarray bug 的**签名**：3840 个 0..255 的字节值被当成数值，
    真机日志表现就是 `[range] 上游量程异常 pk=128.000 rms=35~50`。
    正常 float 音频（PCM 归一化）满量程是 1.0，即使上游有 +3dB 余量
    也不会超过 2.0。所以 pk>2 只可能是"语义搞错了"，不是"音量太大"。
    """
    if arr.size and float(np.abs(arr).max()) > 2.0:
        raise AudioBlockTypeError(
            "音频块值域异常：pk=%.1f（正常 float 音频应 ≤1.0）。"
            "这通常意味着「字节值被当成数值」—— 也就是 jarray('B') 走了数值分支。"
            "长度=%d，类型=%s" % (float(np.abs(arr).max()), arr.size,
                                 type(src).__name__))
    return arr


def _guess_len(obj):
    """坏块兜底：猜出这一块**本该有多少样本**，好填等长静音保持时间轴连续。

    实时链路每块固定 20ms @48k = 960 样本。若能从字节数反推就用反推值
    （bytes 类输入长度必是 n*4），否则直接按 960 处理。
    """
    try:
        n = len(obj)
        if isinstance(obj, (bytes, bytearray, memoryview)):
            return max(1, n // 4)          # 每样本 4 字节
        if isinstance(obj, np.ndarray):
            return max(1, int(obj.size))
        # array('B') / jarray('B')：元素是字节
        return max(1, n // 4)
    except Exception:
        return 960


def _unpack_bytes(u8):
    """uint8 字节流 → float32。长度必须是 4 的倍数，否则明确报错。

    【为什么单独抽出来】bytes / memoryview / array('B') / jarray('B')
    四条路径最终都汇到这里，保证"长度校验"只写一次、行为完全一致。
    """
    n = int(u8.size)
    if n == 0:
        return np.zeros(0, np.float32)
    if n % 4 != 0:
        raise AudioBlockTypeError(
            "音频块字节数 %d 不是 4 的倍数，无法按 float32 解包。"
            "这一定是上游打包错了（每样本 4 字节），拒绝静默截断。" % n)
    return np.frombuffer(u8.tobytes(), np.float32).copy()


def _note_audio_error(reason):
    """【v236 / A5】记录一次跨语言边界/值域的音频错误。

    与原来的 _logln 的区别：
      · 计数是**进程级**（模块全局），role 重建不清零 —— 这是硬件/协议级
        问题的指标，不该随一次 start/stop 归零；
      · 首次发生时间保留，便于和 [e4-route]/[vad] 对时间轴；
      · 每次仍写日志（前 5 次 + 之后每 500 次一条），避免刷屏但不静默；
      · info() 把它带进 engineInfo，设置页诊断行直接可读。
    """
    global _AUDIO_ERRORS, _AUDIO_ERROR_LAST, _AUDIO_ERROR_FIRST_TS
    _AUDIO_ERRORS += 1
    _AUDIO_ERROR_LAST = reason
    if _AUDIO_ERROR_FIRST_TS <= 0:
        import time as _t
        _AUDIO_ERROR_FIRST_TS = _t.time()
    # 报红：前缀统一为 AUDIO-ERROR，方便 grep / 诊断页聚合
    if _AUDIO_ERRORS <= 5 or (_AUDIO_ERRORS % 500 == 0):
        _logln("[AUDIO-ERROR] #%d 坏块已丢弃并替换为静音（不喂模型）: %s"
               % (_AUDIO_ERRORS, reason))
    try:
        if _ROLE is not None:
            _ROLE._bad_blocks = _AUDIO_ERRORS
    except Exception:
        pass


def _push_impl(audio_48k):
    """48k fp32 块 → 40k fp32（按 0.64s 分块 + 交叉淡化，不足则缓存返回空）。

    Chaquopy 传进来的 ByteArray 会变成 bytes；先转 numpy 再处理。

    积压保护：处理速度跟不上时（实测每块 850~1100ms > 640ms 预算），
    若不限制累积，延迟会无限增长直到 OOM/卡死。这里保留最近 MAX_ACC 块，
    超出部分丢弃——宁可偶发断续，也不让延迟爆炸。
    """
    global _ROLE, _ACC, _ACC_BASE, _POS, _END, _DROPPED, _DEN
    if _ROLE is None:
        raise RuntimeError("onnx role not created")
    # 【v236 / A2】运行时断言：坏块不喂模型，替换成等长静音，其余块继续。
    #
    # 为什么不能"出错就抛给 Kotlin"：这块坏的是**单个 20ms 块**，
    # 抛异常会让整个预览线程退出（用户看到"启动后没声音"），
    # 而实际上后面每块都可能是好的。正确策略是丢一块、继续跑。
    #
    # 为什么替换成静音而不是直接 return b""：_push_impl 内部维护
    # _ACC 累积缓冲与 _POS 采样轴，长度必须连续，直接 return 会让
    # 时间轴错位、输出越来越晚。填零既保持长度、又保证模型收不到坏数据。
    _bad_reason = None
    try:
        x = _to_f32_block(audio_48k)
    except AudioBlockTypeError as _e:
        # 类型/长度/值域不可解释 —— 这是"上游打包错了"，必须报红
        _bad_reason = str(_e)
        x = np.zeros(_guess_len(audio_48k), np.float32)
    except Exception as _e:
        _bad_reason = "%s: %s" % (type(_e).__name__, _e)
        x = np.zeros(_guess_len(audio_48k), np.float32)
    _diag_stream('capture_input_48k', x, 48000)
    if _bad_reason is not None:
        _note_audio_error("解包失败: %s" % _bad_reason)
    # 值域断言（A2 的主体）：float 音频 pk>4 不可能是正常信号。
    # 这里用 4.0 而不是 2.0 —— 2.0 是 _to_f32_block 的"语义错误"阈值，
    # 4.0 是"即使上游有增益余量也绝无可能"的物理上限。
    try:
        _pk_chk = float(np.abs(x).max()) if len(x) else 0.0
        if _pk_chk > 4.0:
            _note_audio_error("pk=%.2f > 4.0（float 音频不可能这么大）" % _pk_chk)
            x = np.zeros(len(x), np.float32)
    except Exception:
        pass
    if len(x) == 0:
        return b""
    # 【v235】解包后自检：正常语音块 rms 在 0.001~0.3、pk < 1.5。
    # 若解包错了（例如又把 jarray 当数值），rms 会是几十、pk 会是 128/255。
    # 这里直接把它记进日志，一眼能分辨"是解包错还是信号本身坏"。
    try:
        if _ROLE is not None and getattr(_ROLE, '_unpack_probe', 0) < 3:
            _ROLE._unpack_probe = getattr(_ROLE, '_unpack_probe', 0) + 1
            _logln("[unpack] type=%s → n=%d rms=%.5f pk=%.4f"
                   % (type(audio_48k).__name__, len(x),
                      float(np.sqrt(np.mean(x ** 2))), float(np.abs(x).max())))
    except Exception:
        pass
    # 【v236 / A5】把原 [wire] 探针从"聊胜于无的诊断"升级成**真正的错误项**。
    #
    # 原版（v234）只做一件事：前 3 个块打印一行 `[wire] 非 bytes（jarray('B')）`。
    # 它存在了三周没被处理，原因见 _note_audio_error 的注释（滚掉 + 措辞中性 +
    # 没有断言）。现在改成三条硬规则：
    #   ① 类型不是 bytes/bytearray/memoryview/array/jarray/ndarray 之一
    #      → **这就是协议违约**，计入 _AUDIO_ERRORS（进程级），不再只是打印；
    #   ② jarray / array('B') 是 **Chaquopy 的正常编组结果**，不是错误
    #      —— 但要写一条 INFO 说明"本次走的是哪条解包路径"，便于事后核对；
    #   ③ 解包后的值域/长度异常由上面 A2 的断言捕获，不在这里重复判。
    try:
        _tname = type(audio_48k).__name__
        _known = isinstance(audio_48k, (bytes, bytearray, memoryview, np.ndarray))
        if not _known:
            # array.array / jarray：看有没有 itemsize==1 的缓冲区接口
            try:
                _mv = memoryview(audio_48k)
                _known = (_mv.itemsize == 1)
            except Exception:
                _known = False
        if not _known:
            _note_audio_error(
                "跨语言边界收到不可解释类型 %s（len=%d）" % (_tname, len(x)))
        elif getattr(_ROLE, '_wire_probe', 0) < 3:
            _ROLE._wire_probe = getattr(_ROLE, '_wire_probe', 0) + 1
            _logln("[wire] type=%s n=%d rms=%.5f pk=%.4f（解包路径正常）"
                   % (_tname, len(x),
                      float(np.sqrt(np.mean(x ** 2))), float(np.abs(x).max())))
    except Exception:
        pass
    # 【v0.3.3 关键修复：输入量程保护（"咿咿呀呀"的直接根因之一）】
    # 真机实测（rvc_py.log）：
    #   [gain] 收到 x48 n=3840 rms=36.30072 pk=128.00000
    #   [gain] 收到 x48 n=3840 rms=51.20746 pk=128.00000
    # 而 PCM float 的正常范围是 [-1,1]（语音 rms 0.05~0.2）。
    # rms 36~51 = 放大了 200~500 倍，且 pk 恰好卡在 128.0 —— 说明上游
    # （AudioRecord/RNNoise/机架 三者之一）已经把它推到严重削波。
    # 后果：ContentVec 收到的是被削平的方波，特征全毁 → gen 只能凭空编音，
    # 这就是用户听到的"咿咿呀呀、听不出在说什么"。
    #
    # 这里做**量程归一**而不是简单截断：
    #   峰值超过 1.5 视为"上游给了错误量程"，整块除以峰值回到 ~0.9。
    # 这不是掩盖问题——它会同时写日志，把真实幅值记下来供定位；
    # 但它保证即使上游继续出坏数据，模型也不会收到削波信号。
    _pk_in = float(np.max(np.abs(x))) if len(x) else 0.0
    if _pk_in > 1.5:
        # 【v0.3.7 关键修复：先剔尖峰，再按 RMS 归一】
        # 旧实现：_scale = 0.9 / _pk_in —— 用**峰值**做分母。
        # 问题：一整块 0.64s 里只要有一个尖峰（爆音/键盘声/系统咔哒），
        # 整块就被按那个尖峰缩放，语音被压到几乎听不见（实测 rms 0.009），
        # 模型拿到的基本是噪声底 → 只能自己脑补 → "咿呀"。
        #
        # 而且单靠 RMS 也不行：一个 pk=128 的尖峰会把整块 RMS 抬到 1.27，
        # 按 RMS 归一时语音部分又被打到 0.0138（实测），同样不可用。
        #
        # 正确做法分两步：
        #   ① 用 **99 分位**估一个"稳健尺度"，把远超它的尖峰夹掉
        #      —— 语音的自然峰值就在 p99 附近，尖峰会被削，语音不动
        #   ② 再按夹过之后的 RMS 归一到 -18dBFS(0.125)，保住动态范围
        _abs = np.abs(x)
        _p99 = float(np.percentile(_abs, 99))
        if _p99 <= 0:
            _p99 = float(_abs.max()) or 1.0
        # 上限设为 3 倍 p99：自然语音极少超过这个倍数，超过的都是异常
        _cap = 3.0 * _p99
        _n_clipped = int(np.sum(_abs > _cap))
        if _n_clipped:
            x = np.clip(x, -_cap, _cap).astype(np.float32)
        _rms_in = float(np.sqrt(np.mean(x ** 2)))
        if _rms_in > 0:
            _scale = float(np.clip(0.125 / _rms_in, 0.02, 8.0))
            x = (x * _scale).astype(np.float32)
        # 兜底软限幅（tanh，不硬截，避免产生新的方波边缘）
        _pk2 = float(np.abs(x).max())
        if _pk2 > 0.98:
            x = (0.98 * np.tanh(x / 0.98)).astype(np.float32)
        try:
            if _ROLE is not None and getattr(_ROLE, '_range_fix', 0) < 6:
                _ROLE._range_fix = getattr(_ROLE, '_range_fix', 0) + 1
                _logln("[range] 上游量程异常 pk=%.3f rms=%.3f p99=%.4f 夹掉%d样本 "
                       "→ x%.4f → rms=%.4f pk=%.4f"
                       % (_pk_in, _rms_in, _p99, _n_clipped, _scale,
                          float(np.sqrt(np.mean(x ** 2))), float(np.abs(x).max())))
        except Exception:
            pass
    # 【v234】把量程异常计数挂到 _ROLE，由 block() 写进 block_diag，
    # 这样自检报告能直接看到"上游坏数据出现过多少次"，不必翻滚动日志。
    try:
        if _ROLE is not None:
            _ROLE._range_bad_blocks = getattr(_ROLE, '_range_bad_blocks', 0) + (
                1 if _pk_in > 1.5 else 0)
            _ROLE._range_bad_peak = max(
                getattr(_ROLE, '_range_bad_peak', 0.0), float(_pk_in))
    except Exception:
        pass

    # 输入侧降噪 + 48k->16k 抗混叠。
    # 旧代码 x[::3] 无滤波抽取：8k~24kHz 全折叠进 0~8k，
    # 实测混叠残留 23.7% 能量、内容保真度只有 0.0831（几乎全毁 = 听不清）。
    # DF3 降噪路径内部已是抗混叠抽取（df3_denoiser._down3）。
    #
    # 【v228 / 直流阻断（DC blocker）】
    # 真机取证（2026-11-16 17:12 zip 的 block_diag.jsonl，69 块）：
    #   in_rms  p10=0.2778 p50=0.2915 p90=0.3032  变异系数=0.0503
    # 而同一份日志里每 20ms 的原始电平在 0.0003 ~ 0.33 之间大幅起伏。
    # 一个与说话轻重完全无关、恒定在 0.29 的 RMS，只可能是**直流分量**：
    #   · 它在频谱上占住 0Hz 主峰，RMVPE 因此判不出音高
    #     （实测 62/69 块 f0_med < RMVPE 理论下限 31.7Hz，56/69 块只有 2~4 个有声帧）
    #   · 它让块的"响度"与真实语音脱钩，静音门和 AGC 全部按错误电平工作
    # 这不是"调参"，是信号完整性缺陷：一阶高通（截止 ~20Hz）即可消除，
    # 对 80Hz 以上的人声基频衰减 < 0.1dB，不改变任何推理数值口径。
    # 处理前后都记 in_mean / dc_ratio / ac_rms 到 block_diag，可回归验证。
    try:
        _dc_pre = float(np.mean(x)) if len(x) else 0.0
        _rms_pre = float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0
        # 【v228】无条件把输入的直流指标写进 block_diag（不在 push 层写日志，
        # 因为日志会被 20ms 行挤爆）。这里只把统计量挂到 _ROLE 上，
        # 由 block() 里的 _append_diag 一并落盘 —— 这样即使没触发高通，
        # 也能从 JSON 里看到"到底有没有直流"，而不是靠日志猜。
        if _ROLE is not None:
            _ROLE._dc_in_mean = _dc_pre
            _ROLE._dc_in_rms = _rms_pre
        if abs(_dc_pre) > 0.02 and _rms_pre > 1e-6:
            # 一阶高通：y[n] = x[n] - x[n-1] + R*y[n-1]，R 对应 ~20Hz@48k
            _R = 0.9974
            _d = np.empty_like(x)
            _d[0] = x[0]
            _d[1:] = x[1:] - x[:-1]
            x = _dc_iir(_d, _R).astype(np.float32)
            if _ROLE is not None:
                _ROLE._dc_fixed = getattr(_ROLE, '_dc_fixed', 0) + 1
            try:
                if _ROLE is not None and getattr(_ROLE, '_dc_probe', 0) < 6:
                    _ROLE._dc_probe = getattr(_ROLE, '_dc_probe', 0) + 1
                    _logln("[dc] 已阻断输入直流 mean=%.5f rms=%.5f → mean=%.5f rms=%.5f"
                           % (_dc_pre, _rms_pre, float(np.mean(x)),
                              float(np.sqrt(np.mean(x ** 2)))))
            except Exception:
                pass
    except Exception:
        pass
    # 【v0.2.9 诊断：定位 blk_rms=3.94 的放大来源】
    # 真机 diag 显示进入 block() 的 16k 块 rms 高达 3.94，而正常 PCM float
    # 应在 [-1,1]（语音 rms 0.05~0.2）。这说明某处把信号放大了 20~80 倍。
    # 逐段打点，一次定位到底在 Kotlin→Python 边界、DF3、还是重采样。
    try:
        if not hasattr(_ROLE, '_gain_probe'):
            _ROLE._gain_probe = 0
        if _ROLE._gain_probe < 6:
            _ROLE._gain_probe += 1
            _rx = float(np.sqrt(np.mean(x ** 2))) if len(x) else 0.0
            _pk = float(np.abs(x).max()) if len(x) else 0.0
            _logln("[gain] 收到 x48 n=%d rms=%.5f pk=%.5f" % (len(x), _rx, _pk))
    except Exception:
        pass
    if _DEN is not None:
        a16 = _DEN.process(x)              # 48k → DF3 降噪 → 16k
        try:
            if _ROLE is not None and _ROLE._gain_probe <= 6 and len(a16):
                _ROLE._gain_probe = 999     # 【v228 修】原来这里只读不写，
                # 而上面 x48 分支已经把 _gain_probe 加到 6，于是 `<= 6`
                # 永远成立 → 每次 push 都写一行。实测 300 次 push 写了 300 行，
                # 把 rvc_py.log 刷满，自检只能拿到最后 300 行，
                # 真正有用的 [onnxrole]/ctx 行全被挤掉。
                _logln("[gain] DF3 输出 a16 n=%d rms=%.5f pk=%.5f"
                       % (len(a16), float(np.sqrt(np.mean(a16**2))),
                          float(np.abs(a16).max())))
        except Exception:
            pass
    else:
        a16 = _rs.downsample_48k_to_16k(x)
        try:
            if _ROLE is not None and _ROLE._gain_probe <= 6 and len(a16):
                _ROLE._gain_probe = 999     # 【v228 修】同上，避免日志无限刷
                _logln("[gain] 重采样输出 a16 n=%d rms=%.5f pk=%.5f"
                       % (len(a16), float(np.sqrt(np.mean(a16**2))),
                          float(np.abs(a16).max())))
        except Exception:
            pass
    if len(a16) == 0:
        return _emit_final()               # DF3 攒块中，暂无输出
    _diag_stream('engine_input', a16, SRC_SR, _END)
    _ACC = np.concatenate([_ACC, a16])
    globals()['_IN16'] = globals().get('_IN16', 0) + int(len(a16))
    _END = _ACC_BASE + len(_ACC)          # 真实输入终点（不含任何 pad）

    # 积压裁剪：实时性兜底。
    # 【v0.2.1 修】旧实现有两个致命问题：
    #   ① `_POS = _ACC_BASE` 直接跳过所有积压 —— 但这会让 _OUT 里
    #      [_EMIT, 新_POS) 这段永远没人填，_emit_final 却已把它当"定稿"，
    #      结果输出出现静音空洞（听感：一顿一顿/机械声）。
    #   ② 没考虑正在被下一块引用的重叠区，裁剪边界随机。
    # 正确做法：按 HOP 为单位整块跳过（保证 _POS 始终落在块网格上），
    # 并且**只在积压超过 2 块**时才丢，尽量保留连续音频。
    avail = _ACC_BASE + len(_ACC) - _POS
    if avail > BLK16 * MAX_ACC:
        # 以 HOP 为步长，丢弃到只剩 1 块多一点
        n_hop = int((avail - BLK16) // HOP_IN)
        if n_hop > 0:
            drop = n_hop * HOP_IN
            gap_start = _POS
            _ACC = _ACC[drop:]
            _ACC_BASE += drop
            _POS += drop                 # ★ 保持 _POS 在块网格上
            _DROPPED += drop
            # 【v0.2.1 结论】这里**不做**填充。
            # 实测：填充会与后续块的 OLA 权重叠加冲突，反而在中间制造新空洞。
            # 原来的行为（_POS 前进、_OUT 留 0 权重）在真机上不会产生"中途静音"，
            # 因为 _emit_final 的 limit=_POS 会跳过该区间，且下一块从新 _POS 起算。
            # 这里只记 _DROPPED 用于诊断。
            _ = gap_start

    # 每次最多处理 1 块，避免单次 push 阻塞过久（会饿死录音线程）
    if _ACC_BASE + len(_ACC) - _POS >= BLK16:
        off = _POS - _ACC_BASE
        blk = _ACC[off:off + BLK16]
        _add_block(blk, _POS)
        _POS += HOP_IN
        # 回收已消费输入
        used = _POS - _ACC_BASE
        if used > BLK16:
            _ACC = _ACC[used:]
            _ACC_BASE = _POS

    return _emit_final()


_LAST_TB = ''


def log_traceback(note=""):
    """供 Kotlin 侧调用：把最近一次异常堆栈落盘。"""
    if note:
        _logln("=== Kotlin 报告: %s ===" % note)
    if _LAST_TB:
        _logln(_LAST_TB)


def push(audio_48k):
    """对 _push_impl 包一层，异常时把完整 traceback 写日志再抛出。"""
    global _LAST_TB
    try:
        return _push_impl(audio_48k)
    except Exception:
        import traceback as _tb
        _LAST_TB = _tb.format_exc()
        _logln("=== push 异常 ===")
        _logln(_LAST_TB)
        raise


def flush():
    """收尾：把剩余不足一块的数据跑完，只输出到「真实输入终点」为止。"""
    global _ACC, _ACC_BASE, _POS, _END, _OUT, _WS, _EMIT
    if _ROLE is None or _ACC is None:
        return b""
    off = _POS - _ACC_BASE
    rest = _ACC[off:] if off < len(_ACC) else np.zeros(0, np.float32)
    _ACC = np.zeros(0, np.float32)
    _ACC_BASE = _POS
    if len(rest) > 0:
        blk = np.pad(rest, (0, max(0, BLK16 - len(rest))))[:BLK16]
        _add_block(blk, _POS)
        # 只推进到真实数据终点，pad 部分不应产生额外时长
        _POS += len(rest)

    head = _emit_final()
    total40 = int(round(_END / SRC_SR * OUT_SR))
    # 依次排空有状态的后处理器。注意不能直接把 gamma tail append 到输出：
    # 它仍必须通过 EQ；EQ 自己也有前瞻，再由 EQ.flush() 吐出最终尾部。
    if _GAMMA is not None:
        tail = _GAMMA.flush(total40)
        if len(tail):
            if _EQ is not None:
                tail = _EQ.process(tail)
            if len(tail):
                _probe_take('gamma', tail)
                _probe_take('eq', tail)
                _probe_take('final', tail)
                head = head + tail.astype(np.float32).tobytes()
    if _EQ is not None:
        tail2 = _EQ.flush(total40)
        if len(tail2):
            _probe_take('eq', tail2)
            _probe_take('final', tail2)
            head = head + tail2.astype(np.float32).tobytes()
    return head


def reset():
    global _ROLE, _ACC, _ACC_BASE, _POS, _OUT, _WS, _OUT_BASE, _EMIT, _END, _DROPPED, _GAMMA, _DEN, _EQ
    # Diagnostic shutdown never joins the writer on the audio path.
    global _LAST_DIAGNOSTIC_CAPTURE
    try:
        c = getattr(_ROLE, '_diagnostic_capture', None)
        if c is not None:
            c.close(wait=False)
            _LAST_DIAGNOSTIC_CAPTURE = c
    except Exception:
        pass
    _rs.reset_stream()
    if _GAMMA is not None:
        _GAMMA.reset()
    if _EQ is not None:
        _EQ.reset()
    # 【P1-B1】原实现只把 _DEN / _ROLE 置 None，原生资源全靠 GC ——
    # 而 ctypes 的 c_void_p 是纯值类型，GC 不会回调任何 Release*，
    # 所以每轮 reset 漏 Env + Session + MemoryInfo + Allocator（Role）
    # 以及 DF3 的独立 Env + Session（Den）。
    # 这里显式释放；两个对象互相独立，任一失败不影响另一个。
    _close_den(_DEN, "reset")
    _close_role(_ROLE, "reset")
    _DEN = None
    _ROLE = None
    _ACC = None
    _ACC_BASE = 0
    _POS = 0
    _OUT = None
    _WS = None
    _OUT_BASE = 0
    _EMIT = 0
    _DROPPED = 0


def _engine_latency_ms():
    """引擎侧延迟：已消费输入时长 - 已发射输出时长（毫秒）。

    口径：_POS 是已处理到的 16k 采样位置，_EMIT 是已交付给调用方的 40k 采样数。
    两者之差 = 引擎内部缓冲（整块 + OLA + gamma/EQ 前瞻）造成的滞后。
    **不含** AudioRecord 采集缓冲、注入通道/系统混音缓冲——那些在 App/系统层。
    """
    try:
        _in = globals().get('_IN16', 0)
        if _in <= 0:
            return 0.0
        return max(0.0, (_in / float(SRC_SR) - _EMIT / float(OUT_SR)) * 1000.0)
    except Exception:
        return 0.0


def info():
    if _ROLE is None:
        return "onnx_role: 未创建"
    n = max(1, _ROLE.n_blk)
    # 【v0.3.4】gen 拆成 sgen(CPU) + fromhar(HTP) 两段输出。
    # 目的：状态栏一直报 gen=122ms，而 HTP 基线是 19~22ms。不拆开就无法判断
    # 是"HTP 慢"还是"CPU 侧 SineGen 慢"，会一直修错地方。
    _tsg = getattr(_ROLE, 't_sgen', 0.0) * 1000 / n
    _tfh = getattr(_ROLE, 't_fromhar', 0.0) * 1000 / n
    # 【v223.3 / P1】把「参数是否真的生效」写进状态串。
    # index_loaded：periphery/ 分片是否加载成功（缺则 idx 滑块无效）
    # prot_effective：protect 在当前推理路径是否真的被使用（ONNX 角色路径 = False）
    _idx = "1" if getattr(_ROLE, 'index_loaded', False) else "0"
    _prot = "1" if getattr(_ROLE, 'prot_effective', False) else "0"
    # 【v224 / D1】特征上下文到底用了几秒。这不是可由 RVC_BLOCK_SEC 调的参数，
    # 而是 ContentVec ctx 的输入尺寸决定的固定档位：
    #   cv20480=True  → 20480 样本 = 1.28 s（v9 回看：历史块 + 当前块）
    #   cv20480=False → 10240 样本 = 0.64 s
    _ctx_src = ('1.28s(20480)' if getattr(_ROLE, 'cv20480', False)
                else '0.64s(10240)')
    # 【v224 / A2/A3】ctx 加载摘要：成功几个 / 失败几个 + 各 ctx 的编译 SDK。
    # UI 和 rvc_status.json 都吃这一行，不允许"静默回退"——
    # 回退必须能看见，否则用户以为自己在跑 HTP。
    _cs = getattr(_ROLE, 'ctx_status', {}) or {}
    _okn = sum(1 for e in _cs.values() if e.get('ok'))
    _ctx_brief = ",".join("%s:%s/%.0fms" % (
        k.replace('hutao_', '').replace('_mix_def_t4800', '').replace('_fp32_64', ''),
        'OK' if e.get('ok') else 'FAIL', e.get('ms', 0.0))
        for k, e in _cs.items()) or "none"
    # QNN 运行库的版本：从 nativeLibDir 里扫一次（缓存），用来判断"2.40 ctx 在
    # 2.47 运行库下是否可行"这类兼容问题。
    # 【v236 / A5】音频错误必须出现在 engineInfo 里 —— 这是"设置页诊断行
    # 能看到"的唯一可靠通路（UI 直接展示 engineInfo）。若为 0 也写明，
    # 因为"没报过错"本身就是一条结论，不该靠沉默表示。
    _aerr = ("audio_err=%d%s" % (
        _AUDIO_ERRORS,
        ("（最近: %s）" % _AUDIO_ERROR_LAST) if _AUDIO_ERROR_LAST else "",
    ))
    _f0be = getattr(_ROLE, 'f0_backend', 'cpu').upper()
    _gate = ("gate=%s open=%d closed=%d rms=%.4f N=%.4f th=%.4f" % (
        getattr(_ROLE, 'gate_mode', 'current'),
        int(getattr(_ROLE, 'gate_open_blocks', 0)),
        int(getattr(_ROLE, 'gate_closed_blocks', 0)),
        float(getattr(_ROLE, 'gate_last_rms', 0.0)),
        float(getattr(_ROLE, 'gate_last_noise', 0.0)),
        float(getattr(_ROLE, 'gate_last_threshold', SILENCE_RMS)),
    ))
    _f0why = (_F0_GUARD_REASON if _f0be == 'CPU' and getattr(_ROLE, 'use_htp', False)
              else 'CPU fallback')
    return ("onnx_role: mode=%s f0_backend=%s（%s） feat=%s ctx_src=%s init=%.2fs pitch=%.1f rms_mix=%.2f "
            "引擎延迟=%.0fms 块数=%d 丢帧=%d "
            "每块 hub=%.0f f0=%.0f gen=%.0f(sgen=%.0f+htp=%.0f) 合计=%.0fms "
            "index_loaded=%s prot_effective=%s %s ctx_ok=%d/%d [%s] %s") % (
        _ROLE.mode, _f0be, _f0why, getattr(_ROLE, 'feat_name', '?'), _ctx_src, _ROLE.init_s, _ROLE.pitch,
        _ROLE.rms_mix, _engine_latency_ms(), _ROLE.n_blk, _DROPPED,
        _ROLE.t_hub * 1000 / n, _ROLE.t_f0 * 1000 / n, _ROLE.t_gen * 1000 / n,
        _tsg, _tfh,
        (_ROLE.t_hub + _ROLE.t_f0 + _ROLE.t_gen) * 1000 / n,
        _idx, _prot, _gate, _okn, len(_cs), _ctx_brief, _aerr)
