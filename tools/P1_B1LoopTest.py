"""
P1-B1 真机资源循环测试（独立脚本，不修改项目、不启动 App UI、不占前台）。

反复 create → run → close 真实 ORT Session，统计四类原生资源的
创建/释放配对，并观察进程 RSS / FD / dmabuf。

用法（设备侧 python3，无需 numpy）：
    python3 P1_B1LoopTest.py <N> <model.onnx> <libonnxruntime.so>
"""
import os, sys, gc, time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from _p1b1_sess import OrtLite


def rss_kb():
    try:
        for ln in open('/proc/self/status'):
            if ln.startswith('VmRSS:'):
                return int(ln.split()[1])
    except Exception:
        pass
    return -1


def fd_count():
    try:
        return len(os.listdir('/proc/self/fd'))
    except Exception:
        return -1


def fd_link(sub):
    n = 0
    try:
        for fd in os.listdir('/proc/self/fd'):
            try:
                t = os.readlink('/proc/self/fd/' + fd)
            except Exception:
                continue
            if sub in t:
                n += 1
    except Exception:
        pass
    return n


def main():
    if len(sys.argv) < 4:
        print("usage: P1_B1LoopTest.py <N> <model.onnx> <libonnxruntime.so>")
        return 2
    N = int(sys.argv[1])
    model, so = sys.argv[2], sys.argv[3]

    o = OrtLite(so)
    print("ORT", o.ver)
    base = (rss_kb(), fd_count(), fd_link('dmabuf'))
    print("=== 基线 ===")
    print("  RSS=%dkB FD=%d dmabuf=%d" % base)
    sys.stdout.flush()

    marks = {1, 10, 50, 100, N}
    failed = 0
    for i in range(1, N + 1):
        try:
            s = o.session(model, 1)
            s.run_zero()
            s.close()
        except Exception as e:
            failed += 1
            print("  第 %d 轮失败: %s: %s" % (i, type(e).__name__, e))
        if i in marks:
            print("  第 %3d 轮: RSS=%dkB FD=%d dmabuf=%d" %
                  (i, rss_kb(), fd_count(), fd_link('dmabuf')))
            sys.stdout.flush()

    o.close()
    gc.collect()
    time.sleep(0.3)
    end = (rss_kb(), fd_count(), fd_link('dmabuf'))
    print("=== 全部 close 后 ===")
    print("  RSS=%dkB FD=%d dmabuf=%d" % end)
    print()
    print("Create  Env=%d Session=%d MemInfo=%d Allocator=%d"
          % (o.n_create_env, o.n_create_sess, o.n_create_mem, o.n_create_alloc))
    print("Release Env=%d Session=%d MemInfo=%d Allocator=%d"
          % (o.n_rel_env, o.n_rel_sess, o.n_rel_mem, o.n_rel_alloc))
    paired = (o.n_create_env == o.n_rel_env
              and o.n_create_sess == o.n_rel_sess
              and o.n_create_mem == o.n_rel_mem
              and o.n_create_alloc == o.n_rel_alloc)
    dma_grow = end[2] > base[2]
    print()
    print("四类资源全部配对:", paired)
    print("dmabuf 增长:", ("是 %d→%d" % (base[2], end[2])) if dma_grow else "否")
    print("推理失败轮次:", failed)
    ok = paired and not dma_grow and failed == 0
    print("RESULT=%s" % ("PASS" if ok else "FAIL"))
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
