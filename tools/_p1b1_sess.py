"""
P1-B1 真机循环测试用的极简 ORT 封装（与 onnx_role._Ort/_Sess 语义一致）。

刻意**不依赖 numpy**：真机 termux 侧没有 numpy，而这里只需要
「一块连续 float32 内存 + 形状」，array('f') 足够，且更贴近 ctypes 用法。

资源所有权与释放顺序与修复后的 onnx_role 完全相同，并打点统计
四类 Create/Release 的配对数。

顺序依据：ORT 头文件 v1.22 —— CreateAllocator 返回的 allocator
"wraps the internal allocator from the OrtSession and becomes invalid
when the session does"，所以必须先 ReleaseAllocator 再 ReleaseSession。
"""
import ctypes, os
from array import array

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
    CreateAllocator=131, ReleaseAllocator=132,
)

ORT_FLOAT = 1


class _ApiStruct(ctypes.Structure):
    _fields_ = [('fn_%d' % i, ctypes.c_void_p) for i in range(320)]


class _ApiBase(ctypes.Structure):
    _fields_ = [('GetApi', ctypes.c_void_p), ('GetVersionString', ctypes.c_void_p)]


class OrtLite:
    def __init__(self, so_path, api_version=22):
        self.lib = ctypes.CDLL(so_path)
        self.lib.OrtGetApiBase.restype = ctypes.POINTER(_ApiBase)
        base = self.lib.OrtGetApiBase()
        gv = ctypes.cast(base.contents.GetVersionString, ctypes.CFUNCTYPE(ctypes.c_char_p))
        self.ver = gv().decode()
        get_api = ctypes.cast(base.contents.GetApi,
                              ctypes.CFUNCTYPE(ctypes.POINTER(_ApiStruct), ctypes.c_uint32))
        api = get_api(api_version)
        if not api:
            raise RuntimeError('GetApi(%d) NULL' % api_version)
        self.api = api.contents
        self.n_create_env = self.n_create_sess = 0
        self.n_create_mem = self.n_create_alloc = 0
        self.n_rel_env = self.n_rel_sess = 0
        self.n_rel_mem = self.n_rel_alloc = 0
        self.env = ctypes.c_void_p()
        self._check(self._cb('CreateEnv', ctypes.c_void_p, ctypes.c_int, ctypes.c_char_p,
                             ctypes.POINTER(ctypes.c_void_p))(
            2, b'p1b1', ctypes.byref(self.env)), 'CreateEnv')
        self.n_create_env += 1

    def _cb(self, name, restype, *argtypes):
        return ctypes.cast(getattr(self.api, 'fn_%d' % _A[name]),
                           ctypes.CFUNCTYPE(restype, *argtypes))

    def _check(self, status, ctx):
        if status:
            code = self._cb('GetErrorCode', ctypes.c_int, ctypes.c_void_p)(status)
            msg = self._cb('GetErrorMessage', ctypes.c_char_p, ctypes.c_void_p)(status)
            raise RuntimeError('[ORT %d] %s: %s' % (code, ctx, msg.decode() if msg else ''))

    def session(self, path, threads=1):
        opts = ctypes.c_void_p()
        self._check(self._cb('CreateSessionOptions', ctypes.c_void_p,
                            ctypes.POINTER(ctypes.c_void_p))(ctypes.byref(opts)), 'Opts')
        try:
            self._cb('SetSessionGraphOptimizationLevel', ctypes.c_void_p,
                     ctypes.c_void_p, ctypes.c_int)(opts, 99)
            self._cb('SetIntraOpNumThreads', ctypes.c_void_p,
                     ctypes.c_void_p, ctypes.c_int)(opts, threads)
            sess = ctypes.c_void_p()
            self._check(self._cb('CreateSession', ctypes.c_void_p, ctypes.c_void_p,
                                 ctypes.c_char_p, ctypes.c_void_p,
                                 ctypes.POINTER(ctypes.c_void_p))(
                self.env, os.fsencode(path), opts, ctypes.byref(sess)), 'CreateSession')
            self.n_create_sess += 1
        finally:
            self._cb('ReleaseSessionOptions', None, ctypes.c_void_p)(opts)
        return SessLite(self, sess)

    def close(self):
        if self.env:
            self._cb('ReleaseEnv', None, ctypes.c_void_p)(self.env)
            self.n_rel_env += 1
            self.env = None


class SessLite:
    def __init__(self, o, sess):
        self.o = o
        self.s = sess
        self._mem = None
        self._alloc = None
        self._closed = False
        mem = ctypes.c_void_p()
        o._check(o._cb('CreateCpuMemoryInfo', ctypes.c_void_p, ctypes.c_int, ctypes.c_int,
                       ctypes.POINTER(ctypes.c_void_p))(0, 0, ctypes.byref(mem)), 'MemInfo')
        self._mem = mem
        o.n_create_mem += 1
        alloc = ctypes.c_void_p()
        o._check(o._cb('CreateAllocator', ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                       ctypes.POINTER(ctypes.c_void_p))(
            sess, mem, ctypes.byref(alloc)), 'Allocator')
        self._alloc = alloc
        o.n_create_alloc += 1

    def _names(self, is_input):
        o = self.o
        n = ctypes.c_size_t()
        o._check(o._cb('SessionGetInputCount' if is_input else 'SessionGetOutputCount',
                       ctypes.c_void_p, ctypes.c_void_p,
                       ctypes.POINTER(ctypes.c_size_t))(self.s, ctypes.byref(n)), 'Cnt')
        g = o._cb('SessionGetInputName' if is_input else 'SessionGetOutputName',
                  ctypes.c_void_p, ctypes.c_void_p, ctypes.c_size_t, ctypes.c_void_p,
                  ctypes.POINTER(ctypes.c_char_p))
        out = []
        for j in range(n.value):
            nm = ctypes.c_char_p()
            o._check(g(self.s, j, self._alloc, ctypes.byref(nm)), 'Name')
            out.append(nm.value)
        return out

    def run_zero(self):
        """喂全零 float32 到第一个输入，跑一次，返回输出个数。

        只验证「Run 能走通 + Value 成对释放」，不关心数值 ——
        本测试的目的是资源生命周期，不是推理正确性。
        """
        o = self.o
        in_names = self._names(True)
        out_names = self._names(False)
        if not in_names:
            raise RuntimeError('模型没有输入')
        in_vals = (ctypes.c_void_p * len(in_names))()
        out_vals = None
        n_out = len(out_names)
        try:
            # 1x16000 float32 零缓冲（大多数音频类模型的常见形状）
            buf = array('f', bytes(4 * 16000))
            shape = (ctypes.c_int64 * 2)(1, 16000)
            v = ctypes.c_void_p()
            o._check(o._cb('CreateTensorWithDataAsOrtValue', ctypes.c_void_p,
                           ctypes.c_void_p, ctypes.c_void_p, ctypes.c_size_t,
                           ctypes.POINTER(ctypes.c_int64), ctypes.c_size_t, ctypes.c_int,
                           ctypes.POINTER(ctypes.c_void_p))(
                self._mem, ctypes.c_void_p(ctypes.addressof((ctypes.c_char * buf.buffer_info()[1] * 4)
                                                           .from_buffer(buf))),
                len(buf) * 4, shape, 2, ORT_FLOAT, ctypes.byref(v)), 'Tensor')
            in_vals[0] = v
            out_vals = (ctypes.c_void_p * n_out)()
            o._check(o._cb('Run', ctypes.c_void_p, ctypes.c_void_p, ctypes.c_void_p,
                           ctypes.POINTER(ctypes.c_char_p), ctypes.POINTER(ctypes.c_void_p),
                           ctypes.c_size_t, ctypes.POINTER(ctypes.c_char_p), ctypes.c_size_t,
                           ctypes.POINTER(ctypes.c_void_p))(
                self.s, None, (ctypes.c_char_p * len(in_names))(*in_names), in_vals,
                len(in_names), (ctypes.c_char_p * n_out)(*out_names), n_out, out_vals), 'Run')
            return n_out
        finally:
            if out_vals is not None:
                for j in range(n_out):
                    if out_vals[j]:
                        o._cb('ReleaseValue', None, ctypes.c_void_p)(out_vals[j])
                        out_vals[j] = None
            for j in range(len(in_names)):
                if in_vals[j]:
                    o._cb('ReleaseValue', None, ctypes.c_void_p)(in_vals[j])
                    in_vals[j] = None

    def close(self):
        if self._closed:
            return
        self._closed = True
        o = self.o
        # Allocator 必须最先释放（依附 session，session 销毁即失效）
        if self._alloc:
            a = self._alloc
            self._alloc = None
            o._cb('ReleaseAllocator', None, ctypes.c_void_p)(a)
            o.n_rel_alloc += 1
        if self._mem:
            o._cb('ReleaseMemoryInfo', None, ctypes.c_void_p)(self._mem)
            o.n_rel_mem += 1
            self._mem = None
        if self.s:
            o._cb('ReleaseSession', None, ctypes.c_void_p)(self.s)
            o.n_rel_sess += 1
            self.s = None
