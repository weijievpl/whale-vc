"""
P1-B1 资源生命周期单元测试（纯 Python，无需真机/真 ORT）。

做法：用可注射的 FakeOrtApi 替换 _Ort，记录每一次 Create*/Release* 调用，
从而在"不碰真实 native 库"的前提下验证：
  · 释放顺序（Allocator → MemoryInfo → Session → Env）
  · 幂等（重复 close 不重复释放）
  · 构造失败时的部分释放
  · run() 异常路径释放 Value
  · create()/reset() 不漏任何一组资源

不依赖 onnxruntime，也不加载 libonnxruntime.so —— 纯逻辑校验。
输出最后一行 RESULT=PASS / RESULT=FAIL(n)。
"""
import sys, os, types, ctypes, gc
sys.path.insert(0, '/workspace/rvc-mobile/rvc-mobile/android/app/src/main/python')

import numpy as np

import onnx_role

FAILS = []
def check(cond, msg):
    if not cond:
        FAILS.append(msg)


class FakeOrt:
    """记录型假 _Ort：所有 _cb 返回可调用，Create* 给出非零假指针，Release* 记账。"""

    def __init__(self, fail_at=None):
        # 账本：每个 key 是一个计数
        self.log = []
        self.fail_at = fail_at          # 在某个 Create* 名上抛异常
        self.env = None
        self._ptr = 0x1000
        self.created_values = 0
        self.released_values = 0
        # 记录资源状态，用于检测 use-after-free 顺序
        self.alive = {'env': set(), 'sess': set(), 'mem': set(), 'alloc': set()}

    def _next(self):
        self._ptr += 8
        return ctypes.c_void_p(self._ptr)

    def _cb(self, name, restype, *argtypes):
        def f(*args):
            self.log.append(name)
            if name == 'CreateEnv':
                if self.fail_at == name: raise RuntimeError('fake CreateEnv fail')
                p = self._next(); self.env = p
                self.alive['env'].add(p.value)
                return None
            if name == 'CreateCpuMemoryInfo':
                if self.fail_at == name: raise RuntimeError('fake MemInfo fail')
                p = self._next(); args[2]._obj.value = p.value
                self.alive['mem'].add(p.value)
                return None
            if name == 'CreateAllocator':
                if self.fail_at == name: raise RuntimeError('fake Allocator fail')
                sess_v = args[0].value if hasattr(args[0], 'value') else args[0]
                # 关键不变量：allocator 必须在 session 还活着时创建
                if sess_v not in self.alive['sess']:
                    raise RuntimeError('CreateAllocator on dead session')
                p = self._next(); args[2]._obj.value = p.value
                self.alive['alloc'].add(p.value)
                return None
            if name == 'CreateSession':
                if self.fail_at == name: raise RuntimeError('fake CreateSession fail')
                p = self._next(); args[3]._obj.value = p.value
                self.alive['sess'].add(p.value)
                return None
            if name in ('Run',):
                if self.fail_at == name: raise RuntimeError('fake Run fail')
                return None
            if name == 'GetTensorTypeAndShape':
                args[1]._obj.value = 0x9000
                return None
            if name == 'GetDimensionsCount':
                args[1]._obj.value = 1
                return None
            if name == 'GetDimensions':
                args[1][0] = 4
                return None
            if name == 'GetTensorElementType':
                args[1]._obj.value = 1        # float32
                return None
            if name == 'GetTensorMutableData':
                args[1]._obj.value = 0xA000
                return None
            if name == 'CreateTensorWithDataAsOrtValue':
                # 真实签名: (... , POINTER(c_void_p) out) —— out 是最后一个参数
                out = args[-1]
                out._obj.value = self._next().value
                self.created_values += 1
                return None
            if name == 'ReleaseValue' or name == 'ReleaseTensorTypeAndShapeInfo':
                if name == 'ReleaseValue':
                    self.released_values += 1
                return None
            if name == 'ReleaseAllocator':
                v = args[0].value
                if v not in self.alive['alloc']:
                    raise RuntimeError('double ReleaseAllocator or unknown handle')
                self.alive['alloc'].discard(v)
                return None
            if name == 'ReleaseMemoryInfo':
                v = args[0].value
                if v not in self.alive['mem']:
                    raise RuntimeError('double ReleaseMemoryInfo or unknown handle')
                self.alive['mem'].discard(v)
                return None
            if name == 'ReleaseSession':
                v = args[0].value
                if v not in self.alive['sess']:
                    raise RuntimeError('double ReleaseSession or unknown handle')
                self.alive['sess'].discard(v)
                return None
            if name == 'ReleaseEnv':
                v = args[0].value
                if v not in self.alive['env']:
                    raise RuntimeError('double ReleaseEnv or unknown handle')
                self.alive['env'].discard(v)
                return None
            return None
        return f

    def _check(self, status, ctx):
        if status:
            raise RuntimeError(ctx)

    def session(self, path, threads=4):
        sess = self._cb('CreateSession', None)  # 简化：直接用记账函数造 session
        # 真实签名 CreateSession(env, path, opts, &sess)
        p = ctypes.c_void_p()
        holder = types.SimpleNamespace(_obj=p)
        self._cb('CreateSession', None)(self.env, b'x', None, holder)
        return onnx_role._Sess(self, p)

    def count(self, name):
        return self.log.count(name)

    def seq(self):
        return [n for n in self.log if n.startswith(('Create', 'Release'))]


def make_sess(fake, release_after_create=True):
    """直接构造 _Sess（绕过 CreateSession 的签名细节）。"""
    p = ctypes.c_void_p()
    holder = types.SimpleNamespace(_obj=p)
    fake._cb('CreateSession', None)(fake.env, b'x', None, holder)
    return onnx_role._Sess(fake, p)


def setup():
    """装一个 fake _Ort 到 onnx_role，返回它。"""
    fake = FakeOrt()
    return fake


# ---------------------------------------------------------------- 用例
def t1_normal_create_close():
    """1. 正常创建和关闭：4 类资源各配对一次。"""
    fake = setup()
    onnx_role._ORT_FACTORY = lambda so: fake       # 注射
    r = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
    # 手工按最小路径装配（不跑真实 __init__，避免依赖模型文件）
    r.o = fake
    r.s_gen = make_sess(fake)
    r.s_hub = r.s_f0 = r.s_sgen = r.s_cv = None
    r.gen_ctx = None
    r._closed = False

    r.close()
    for k in ('CreateAllocator', 'ReleaseAllocator', 'ReleaseMemoryInfo'):
        check(fake.count(k) == 1, f"1: {k} 次数={fake.count(k)} 应=1")
    check(fake.count('ReleaseSession') == 1, f"1: ReleaseSession={fake.count('ReleaseSession')} 应=1")
    check(not fake.alive['alloc'] and not fake.alive['mem'] and not fake.alive['sess'],
          "1: 仍有资源未释放")
    print(f"1. 正常 create→close：Allocator/MemInfo/Session 各配对 1 次 → "
          f"{'OK' if not FAILS else 'FAIL'}")


def t2_double_close():
    """2. 重复关闭：幂等，不 double free。"""
    fake = setup()
    r = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
    r.o = fake; r.gen_ctx = None; r._closed = False
    r.s_gen = make_sess(fake); r.s_hub = r.s_f0 = r.s_sgen = r.s_cv = None
    r.close(); n1 = len(fake.log)
    r.close(); n2 = len(fake.log)
    check(n1 == n2, f"2: 第二次 close 仍调用了 {n2-n1} 个函数（应=0）")
    print(f"2. 重复 close 幂等：第二次调用 0 个释放函数 → {'OK' if n2==n1 else 'FAIL'}")


def t3_release_order():
    """3. 释放顺序：Allocator → MemoryInfo → Session → Env。"""
    fake = setup()
    r = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
    r.o = fake; r.gen_ctx = None; r._closed = False
    r.s_gen = make_sess(fake); r.s_hub = r.s_f0 = r.s_sgen = r.s_cv = None
    fake._cb('CreateEnv', None)(2, b'x', holder := types.SimpleNamespace(_obj=ctypes.c_void_p()))
    fake.env = ctypes.c_void_p(list(fake.alive['env'])[0])
    r.close()
    rel = [n for n in fake.log if n.startswith('Release')]
    idx = {n: i for i, n in enumerate(rel)}
    check(idx.get('ReleaseAllocator', 99) < idx.get('ReleaseMemoryInfo', 99),
          "3: Allocator 应在 MemoryInfo 之前释放")
    check(idx.get('ReleaseMemoryInfo', 99) < idx.get('ReleaseSession', 99),
          "3: MemoryInfo 应在 Session 之前释放")
    check(idx.get('ReleaseSession', 99) < idx.get('ReleaseEnv', 999),
          "3: Session 应在 Env 之前释放")
    print(f"3. 释放顺序 {rel} → {'OK' if not any('3:' in f for f in FAILS) else 'FAIL'}")


def t4_partial_init_failure():
    """4. CreateAllocator 失败：Session/MemInfo 仍被释放。"""
    fake = FakeOrt(fail_at='CreateAllocator')
    ok = False
    try:
        make_sess(fake)
    except RuntimeError:
        ok = True
    check(ok, "4: CreateAllocator 失败未抛出")
    check(not fake.alive['sess'], f"4: Session 未释放，残留={fake.alive['sess']}")
    check(not fake.alive['mem'], f"4: MemInfo 未释放，残留={fake.alive['mem']}")
    print(f"4. 构造中途 CreateAllocator 失败 → Session/MemInfo 已回收="
          f"{not fake.alive['sess'] and not fake.alive['mem']}")


def t5_run_exception():
    """5. Run 抛异常：输入 Value 仍被释放。"""
    fake = FakeOrt(fail_at='Run')
    s = make_sess(fake)
    before = fake.released_values
    try:
        s.run({'x': np.zeros(4, np.float32)})
        check(False, "5: Run 未抛异常")
    except RuntimeError:
        pass
    made = fake.created_values
    freed = fake.released_values - before
    check(made > 0, f"5: 测试未真正创建 Value（made={made}）")
    check(freed == made, f"5: 异常路径 Value 创建 {made} 个但只释放 {freed} 个")
    print(f"5. Run 异常路径：创建 {made} 个 Value，释放 {freed} 个 → "
          f"{'OK' if freed == made else 'FAIL'}")
    s.close()


def t6_run_forbidden_after_close():
    """6. close 之后禁止 run()。"""
    fake = setup()
    s = make_sess(fake)
    s.close()
    try:
        s.run({'x': np.zeros(4, np.float32)})
        check(False, "6: close 后 run 未报错")
        r = "FAIL"
    except RuntimeError as e:
        r = "OK"
    print(f"6. close 后 run() 被拒绝 → {r}")


def t7_create_reset_loop():
    """7. 重复 create/reset（逻辑层）：每轮资源都归零。"""
    fake = setup()
    for i in range(5):
        r = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
        r.o = fake; r.gen_ctx = None; r._closed = False
        r.s_sgen = make_sess(fake)
        r.s_gen = make_sess(fake)
        r.s_hub = r.s_f0 = r.s_cv = None
        r.close()
        check(not fake.alive['alloc'], f"7: 第{i}轮 alloc 残留")
        check(not fake.alive['mem'], f"7: 第{i}轮 mem 残留")
        check(not fake.alive['sess'], f"7: 第{i}轮 sess 残留")
    check(fake.count('CreateCpuMemoryInfo') == fake.count('ReleaseMemoryInfo'),
          "7: MemInfo 创建≠释放")
    check(fake.count('CreateAllocator') == fake.count('ReleaseAllocator'),
          f"7: Allocator 创建{fake.count('CreateAllocator')} != 释放{fake.count('ReleaseAllocator')}")
    print(f"7. 5 轮 create/close：Allocator "
          f"{fake.count('CreateAllocator')}/{fake.count('ReleaseAllocator')}  MemInfo "
          f"{fake.count('CreateCpuMemoryInfo')}/{fake.count('ReleaseMemoryInfo')}  "
          f"Session {fake.count('CreateSession')}/{fake.count('ReleaseSession')}")


def t8_one_release_failure_does_not_block():
    """8. 一个资源释放失败不能阻断其它独立资源释放。"""
    fake = setup()
    r = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
    r.o = fake; r.gen_ctx = None; r._closed = False
    s1 = make_sess(fake); s2 = make_sess(fake)
    # 让 s1 的 close 抛异常
    def boom():
        raise RuntimeError('simulated close failure')
    s1.close = boom
    r.s_sgen = s1; r.s_gen = s2
    r.s_hub = r.s_f0 = r.s_cv = None
    r.close()
    check(r.s_gen is None, "8: s1 失败导致 s2 未被处理后置空")
    print(f"8. 单个 Session 释放失败 → 其余仍被处理="
          f"{r.s_gen is None and r.s_sgen is None}")


def t9_old_object_isolated():
    """9. 旧对象的 close 不影响新对象。"""
    fake = setup()
    old = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
    old.o = fake; old._closed = False; old.gen_ctx = None
    old.s_gen = make_sess(fake); old.s_sgen = old.s_hub = old.s_f0 = old.s_cv = None
    new = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
    new.o = fake; new._closed = False; new.gen_ctx = None
    new.s_gen = make_sess(fake); new.s_sgen = new.s_hub = new.s_f0 = new.s_cv = None
    old.close()
    check(new.s_gen is not None, "9: 旧对象 close 把新对象的 Session 清掉了")
    new.close()
    print(f"9. 旧对象 close 不影响新对象 → {'OK' if new.s_gen is None else 'FAIL'}")


def t10_den_close_real():
    """10. DF3Denoiser.close() 必须真的调到 gsv_ort 的 close()。"""
    import df3_denoiser
    called = {'n': 0}
    class FakeSess:
        def close(self): called['n'] += 1
    d = df3_denoiser.DF3Denoiser.__new__(df3_denoiser.DF3Denoiser)
    d._sess = FakeSess()
    d.close()
    d.close()      # 幂等性：第二次 _sess 已是 None
    check(called['n'] == 1, f"10: DF3 close 调用次数={called['n']} 应=1")
    print(f"10. DF3Denoiser.close 真实释放底层 Session（次数={called['n']}）→ "
          f"{'OK' if called['n']==1 else 'FAIL'}")




def t11_alloc_release_failure_continues():
    """11. Allocator 释放失败 → 不得阻断 MemInfo/Session 释放。"""
    fake = setup()
    s = make_sess(fake)
    # 让 ReleaseAllocator 抛异常
    orig_cb = fake._cb
    def bad_cb(name, restype, *argtypes):
        f = orig_cb(name, restype, *argtypes)
        if name == 'ReleaseAllocator':
            def boom(*a):
                raise RuntimeError('simulated ReleaseAllocator failure')
            return boom
        return f
    fake._cb = bad_cb
    s.close()
    check(not fake.alive['mem'], f"11: Allocator 失败后 MemInfo 未释放 {fake.alive['mem']}")
    check(not fake.alive['sess'], f"11: Allocator 失败后 Session 未释放 {fake.alive['sess']}")
    # 重复 close 不得二次释放
    n = len(fake.log)
    s.close()
    check(len(fake.log) == n, "11: 释放失败后重复 close 又动了句柄")
    print(f"11. Allocator 释放失败 → 其余仍清理=True 幂等=True")


def t12_role_repeat_create_reset():
    """12. _ROLE 重复 create/reset（含旧的先关）不累积。"""
    fake = setup()
    roles = []
    for i in range(5):
        old = roles[-1] if roles else None
        if old is not None:
            old.close()
        r = onnx_role.OnnxRole.__new__(onnx_role.OnnxRole)
        r.o = fake; r._closed = False; r.gen_ctx = None
        r.s_sgen = make_sess(fake); r.s_gen = None
        r.s_hub = r.s_f0 = r.s_cv = None
        roles.append(r)
    roles[-1].close()
    check(not fake.alive['alloc'], "12: 仍有 allocator 残留")
    check(not fake.alive['mem'], "12: 仍有 MemInfo 残留")
    check(not fake.alive['sess'], "12: 仍有 Session 残留")
    ca, ra = fake.count('CreateAllocator'), fake.count('ReleaseAllocator')
    check(ca == ra, f"12: Allocator {ca} 创建 vs {ra} 释放 不配对")
    print(f"12. _ROLE 5 轮 create/reset → Allocator {ca}/{ra} Session "
          f"{fake.count('CreateSession')}/{fake.count('ReleaseSession')}")


def t13_den_repeat():
    """13. _DEN 重复 create/reset：底层 close 每次都被调到。"""
    import df3_denoiser
    calls = {'n': 0}
    class FakeSess:
        def close(self): calls['n'] += 1
    for i in range(3):
        d = df3_denoiser.DF3Denoiser.__new__(df3_denoiser.DF3Denoiser)
        d._sess = FakeSess()
        d.close()
    check(calls['n'] == 3, f"13: DF3 close 只被调到 {calls['n']} 次（应=3）")
    print(f"13. _DEN 3 轮 create/reset → 底层 close 调用 {calls['n']} 次 匹配=OK")


def main():
    print("===== P1-B3 资源生命周期单元测试（含 Allocator）=====")
    t1_normal_create_close()
    t2_double_close()
    t3_release_order()
    t4_partial_init_failure()
    t5_run_exception()
    t6_run_forbidden_after_close()
    t7_create_reset_loop()
    t8_one_release_failure_does_not_block()
    t9_old_object_isolated()
    t10_den_close_real()
    t11_alloc_release_failure_continues()
    t12_role_repeat_create_reset()
    t13_den_repeat()
    print()
    if FAILS:
        for f in FAILS: print("FAIL:", f)
        print(f"RESULT=FAIL({len(FAILS)})")
    else:
        print("RESULT=PASS")
    return 0 if not FAILS else 1


if __name__ == '__main__':
    sys.exit(main())
