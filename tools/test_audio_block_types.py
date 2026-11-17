#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""【v236 / A1】音频块解包回归测试 —— 不依赖 Android，纯 CPython + numpy 可跑。

═══════════════════════════════════════════════════════════════════
为什么这个测试必须存在
═══════════════════════════════════════════════════════════════════
2026-11-16 的 jarray('B') 事故：Kotlin 用 ByteArray 打包 960 个 float32
（3840 字节）传进 Python，Chaquopy 编组出来的对象**不是 bytes**，而是
jarray('B')。旧代码只判断 `isinstance(x, (bytes, bytearray))`：

    if isinstance(audio_48k, (bytes, bytearray)):   → False
        x = np.frombuffer(bytes(audio_48k), np.float32)
    else:
        x = np.asarray(audio_48k, np.float32)       → 3840 个 0..255 的字节值

后果：长度 4 倍膨胀、数值变成 0..255（峰值典型 128 = 0x80）、
再被当 48k 音频重采样 → 模型三周收到的全是宽带噪声。
用户听到的是"我不说话也有噪声、我说话它听不见"。

这个 bug 能活三周，是因为**没有任何测试直接喂真实的跨语言对象**。
所以这里不测"算法对不对"，只测**类型边界**：
每一种现实里可能出现的传入类型，都必须解出同一个结果。

═══════════════════════════════════════════════════════════════════
为什么可以用 array.array('B') 代表真实 jarray('B')
═══════════════════════════════════════════════════════════════════
真实 jarray 在本机无法构造（需要 Chaquopy/JVM）。但回归测试只关心
**被测代码依赖的那部分行为契约**，而这一点可以直接对照：

  · Chaquopy 的 jarray('B') 对外表现：
      - `isinstance(x, bytes)` False、`isinstance(x, bytearray)` False
      - `len(x)` = 字节个数
      - 可迭代，每个元素是 0..255 的 int
      - 有 `tobytes()`（Chaquopy 4.x 起实现）
  · `array.array('B', ...)` 同时满足以上全部四条。

因此用 array('B') 覆盖「元素是字节、但不是 bytes」这一关键契约是成立的。
为了更严格，本文件还构造了一个 FakeJArray，故意**只**实现
`__len__ / __iter__`（不给 tobytes），用来验证"没有 tobytes 时的兜底路径"
也能正确工作 —— 这比真实 jarray 更苛刻。

═══════════════════════════════════════════════════════════════════
被测对象如何在不启动 Android 的情况下加载
═══════════════════════════════════════════════════════════════════
onnx_role.py 在模块级 `import aa_resample as _rs` 与 numpy/ctypes。
测试前把 aa_resample 注入 sys.modules 作为空壳替身，再用
importlib.util.spec_from_file_location 直接加载源文件即可。
这样测的就是**仓库里的真实代码**，不是复制品。

用法：
    python3 tools/test_audio_block_types.py        # 直接跑，assert 失败即退 1
    python3 tools/test_audio_block_types.py -v     # 详细
"""
import array
import importlib.util
import os
import sys
import types
import unittest

import numpy as np

REPO = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PY_DIR = os.path.join(REPO, "android", "app", "src", "main", "python")
ONNX_ROLE = os.path.join(PY_DIR, "onnx_role.py")

N_SAMPLES = 960          # 20ms @ 48k，与实时链路一致
SR = 48000


# ---------------------------------------------------------------- 加载被测模块
def _load_onnx_role():
    """把仓库里的 onnx_role.py 当普通模块加载，绕过 Android 依赖。"""
    # 1) aa_resample 在 Android 上由 Chaquopy 提供；这里给一个行为等价的空壳。
    #    测试只调 _to_f32_block，不会碰重采样，所以留空实现即可。
    stub = types.ModuleType("aa_resample")

    def _down(x, *a, **k):
        return np.asarray(x, np.float32)

    def _reset(*a, **k):
        return None

    stub.downsample_48k_to_16k = _down
    stub.reset_stream = _reset
    sys.modules.setdefault("aa_resample", stub)

    spec = importlib.util.spec_from_file_location("onnx_role_under_test", ONNX_ROLE)
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


onnx_role = _load_onnx_role()
to_f32 = onnx_role._to_f32_block
TypeErr = onnx_role.AudioBlockTypeError


# ---------------------------------------------------------------- 测试用假对象
class FakeJArray:
    """模拟 Chaquopy 的 jarray('B') —— **故意不给 tobytes()**。

    Chaquopy 的 jarray 在不同版本里 tobytes() 的有无并不确定，
    所以这里测最差情况：只能 len() + 迭代。
    """

    def __init__(self, raw: bytes):
        self._b = raw

    def __len__(self):
        return len(self._b)

    def __iter__(self):
        return iter(self._b)

    def __getitem__(self, i):
        return self._b[i]

    def __repr__(self):
        return "FakeJArray(len=%d)" % len(self._b)


class FakeJArrayWithTobytes(FakeJArray):
    """模拟实现了 tobytes() 的 jarray 版本。"""

    def tobytes(self):
        return self._b


def make_speech(n=N_SAMPLES, seed=7, rms=0.05):
    """造一段"像语音"的 float32：带基频的正弦 + 谐波 + 轻微噪声。

    重点是值域落在 [-1, 1] 且 rms 接近真实麦克风（0.03~0.1）。
    """
    rng = np.random.default_rng(seed)
    t = np.arange(n) / SR
    f0 = 180.0                                  # 男声基频
    sig = (0.6 * np.sin(2 * np.pi * f0 * t)
           + 0.25 * np.sin(2 * np.pi * 2 * f0 * t)
           + 0.10 * np.sin(2 * np.pi * 3 * f0 * t))
    sig = sig + rng.normal(0, 0.02, n)
    sig = sig / (np.abs(sig).max() + 1e-9) * 0.9
    # 缩放到目标 rms，模拟真实电平
    sig = sig / (np.sqrt(np.mean(sig ** 2)) + 1e-12) * rms
    return sig.astype("<f4")


class TestAllRealWorldTypes(unittest.TestCase):
    """A1 核心：6 种真实可能出现过的传入类型，必须解出同一个结果。"""

    def setUp(self):
        self.sig = make_speech()
        self.raw = self.sig.tobytes()
        self.assertEqual(len(self.raw), N_SAMPLES * 4)

    def _check(self, out, label):
        self.assertEqual(out.dtype, np.float32, "%s: dtype 应为 float32" % label)
        self.assertEqual(out.size, N_SAMPLES,
                         "%s: 样本数应为 %d，实际 %d（4 倍膨胀就是 jarray bug 签名）"
                         % (label, N_SAMPLES, out.size))
        pk = float(np.abs(out).max())
        self.assertLessEqual(pk, 1.0, "%s: pk=%.3f 超出 [-1,1]" % (label, pk))
        # 逐样本必须与原始信号一致（这是"没有错位/没有当字节值"的硬证据）
        self.assertLess(float(np.abs(out - self.sig).max()), 1e-6,
                        "%s: 与原始信号不一致" % label)

    def test_bytes(self):
        self._check(to_f32(self.raw), "bytes")

    def test_bytearray(self):
        self._check(to_f32(bytearray(self.raw)), "bytearray")

    def test_memoryview(self):
        self._check(to_f32(memoryview(self.raw)), "memoryview")

    def test_array_B(self):
        """array('B') —— 与 jarray('B') 行为契约一致（见文件头说明）。"""
        self._check(to_f32(array.array('B', self.raw)), "array('B')")

    def test_jarray_with_tobytes(self):
        self._check(to_f32(FakeJArrayWithTobytes(self.raw)), "jarray+tobytes")

    def test_jarray_no_tobytes(self):
        """最苛刻：只有 len() 和迭代，没有 tobytes()。"""
        self._check(to_f32(FakeJArray(self.raw)), "jarray 无 tobytes")

    def test_ndarray(self):
        self._check(to_f32(self.sig), "ndarray")


class TestBadLengthRejected(unittest.TestCase):
    """长度不是 4 的倍数 → 必须抛明确错误，绝不静默截断。"""

    def test_bytes_len_not_multiple_of_4(self):
        for n in (1, 2, 3, 5, 6, 7, 9, 3839, 3841):
            with self.subTest(n=n):
                with self.assertRaises(TypeErr) as cm:
                    to_f32(b"\x01" * n)
                self.assertIn("4 的倍数", str(cm.exception))

    def test_array_B_len_not_multiple_of_4(self):
        with self.assertRaises(TypeErr):
            to_f32(array.array('B', b"\x00" * 6))

    def test_memoryview_len_not_multiple_of_4(self):
        with self.assertRaises(TypeErr):
            to_f32(memoryview(b"\x00" * 7))

    def test_empty_is_allowed(self):
        """空块是合法输入（引擎收尾时会传），应返回空数组而非报错。"""
        for obj in (b"", bytearray(), memoryview(b""),
                    array.array('B'), FakeJArray(b"")):
            with self.subTest(cls=type(obj).__name__):
                out = to_f32(obj)
                self.assertEqual(out.size, 0)
                self.assertEqual(out.dtype, np.float32)


class TestByteValueSignatureRejected(unittest.TestCase):
    """A1 最后一条：**值域看起来像字节（max>2）的 float 输入必须报警**。

    这是本次 bug 的签名 —— 3840 个 0..255 被当成数值。
    任何 "float 数组里出现 >2 的值" 都说明上游打包语义错了。
    """

    def test_float_array_with_byte_values(self):
        bad = np.frombuffer(b"\x80\x00\x00\x00" * 10, dtype=np.uint8).astype(np.float32)
        self.assertGreater(float(bad.max()), 2.0)
        with self.assertRaises(TypeErr) as cm:
            to_f32(bad)
        self.assertIn("值域异常", str(cm.exception))

    def test_list_of_byte_values(self):
        with self.assertRaises(TypeErr):
            to_f32([0, 128, 255, 64, 32, 16])

    def test_normal_float_still_ok(self):
        """正常音频（pk<=1）不能被这个检查误伤。

        注意这里用 rms=0.3（响但正常）而不是 0.9：
        峰均比约 3~4 的语音在 rms=0.9 时峰值会到 3.0 左右，
        那是"音量本身削顶"的真实信号问题，不是本检查要抓的语义错误。
        本检查的界限是 pk>2 = "字节值被当数值"，不是"音量偏大"。
        """
        out = to_f32(make_speech(rms=0.3))
        self.assertLessEqual(float(np.abs(out).max()), 1.0)

    def test_borderline_one_point_five_ok(self):
        """pk=1.5 属于"可疑但可接受"（某些上游有 +3dB 余量），不应报错。"""
        sig = make_speech(rms=0.05)
        sig = sig / (np.abs(sig).max() + 1e-9) * 1.5
        out = to_f32(sig)
        self.assertAlmostEqual(float(np.abs(out).max()), 1.5, places=4)


class TestEquivalentToOldBuggyPath(unittest.TestCase):
    """把旧 bug 的行为固化下来，作为"如果回退会怎样"的对照证据。

    这个测试不是检查被测代码，而是检查**我们对 bug 机理的理解**：
    如果哪天有人把 _to_f32_block 改回 np.asarray，下面这组数字就会
    重新出现在真机上（3840 个样本、pk≈128~255）。
    """

    def test_old_path_signature(self):
        raw = make_speech().tobytes()
        old = np.asarray(FakeJArray(raw), np.float32).reshape(-1) \
            if False else np.frombuffer(raw, dtype=np.uint8).astype(np.float32)
        self.assertEqual(old.size, N_SAMPLES * 4, "旧路径长度是 4 倍膨胀")
        self.assertGreater(float(old.max()), 2.0, "旧路径出现 0..255 的字节值")
        # 这正是真机日志里的 [range] 上游量程异常 pk=128.000
        self.assertGreater(float(np.abs(old).max()), 100.0)


if __name__ == "__main__":
    print("被测文件: %s" % ONNX_ROLE)
    unittest.main(verbosity=2 if "-v" in sys.argv else 1)
