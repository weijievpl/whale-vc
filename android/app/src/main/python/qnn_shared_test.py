# -*- coding: utf-8 -*-
"""验证设备上已有的 QNN 共享件（hubert_mix_def_t4800 / rmvpe_fp32_64）能否在 HTP 上跑。

这两件是预编译的 QNN context binary，配 libgsv_qnn.so 使用（gsv 里已确认会
自动 setPowerConfig(BURST)）。如果它们能在 HTP 上跑，就可以把 hubert+rmvpe
从 CPU 挪走，只留 gen 在 CPU，从而把每块 650ms 压到 ~520ms（预算 640ms）。

注意：不依赖角色包（z_producer/dec_short 缺失），只测共享件。
"""
import os
import time

import numpy as np


def main_text(native_lib_dir, files_dir, soc="sm8750"):
    out = []
    try:
        import rvc_api
        t0 = time.time()
        gsv = rvc_api.init(native_lib_dir, files_dir, os.getuid(), False,
                           role_dir=None, dsp_soc=soc)
        out.append('gsv init %.2fs' % (time.time() - t0))

        # hubert 共享件
        hub = os.path.join(files_dir, 'models', 'hubert_mix_def_t4800.bin')
        out.append('hubert bin: %s (%d MB)' % (os.path.isfile(hub),
                                               os.path.getsize(hub) // 2**20 if os.path.isfile(hub) else 0))
        if os.path.isfile(hub):
            t0 = time.time()
            try:
                gsv.init(hub, 'hubert_mix_def_t4800')
                out.append('hubert init %.2fs  n_in=%d n_out=%d'
                           % (time.time() - t0, gsv.n_in, gsv.n_out))
                # 填一个合理输入：source 4800 样本
                feeds = {}
                for i in range(gsv.n_in):
                    n = gsv.in_name(i)
                    feeds[n] = np.zeros(4800, np.float32)
                t0 = time.time()
                o = gsv.run(feeds)
                out.append('hubert run#1 %.0fms out=%s'
                           % ((time.time() - t0) * 1000,
                              {k: v.shape for k, v in o.items()}))
                ts = []
                for _ in range(3):
                    t0 = time.time()
                    gsv.run(feeds)
                    ts.append((time.time() - t0) * 1000)
                out.append('hubert steady=%s avg=%.0fms'
                           % ([round(v) for v in ts], float(np.mean(ts))))
            except Exception as e:
                out.append('hubert FAIL %s' % str(e)[:250])

        # rmvpe 共享件
        rmv = os.path.join(files_dir, 'models', 'rmvpe_fp32_64.bin.bin')
        if os.path.isfile(rmv):
            t0 = time.time()
            try:
                gsv.init(rmv, 'rmvpe_fp32_64')
                out.append('rmvpe init %.2fs n_in=%d n_out=%d'
                           % (time.time() - t0, gsv.n_in, gsv.n_out))
                feeds = {}
                for i in range(gsv.n_in):
                    feeds[gsv.in_name(i)] = np.zeros(64 * 128, np.float32)
                t0 = time.time()
                o = gsv.run(feeds)
                out.append('rmvpe run#1 %.0fms out=%s'
                           % ((time.time() - t0) * 1000,
                              {k: v.shape for k, v in o.items()}))
                ts = []
                for _ in range(3):
                    t0 = time.time()
                    gsv.run(feeds)
                    ts.append((time.time() - t0) * 1000)
                out.append('rmvpe steady=%s avg=%.0fms'
                           % ([round(v) for v in ts], float(np.mean(ts))))
            except Exception as e:
                out.append('rmvpe FAIL %s' % str(e)[:250])

        # 是否真在 HTP
        try:
            libs = sorted({l.split()[-1] for l in open('/proc/self/maps')
                           if any(k in l for k in ('Qnn', 'cdsprpc', 'adsprpc'))})
            out.append('已加载: ' + (' | '.join(libs) or '无'))
        except Exception:
            pass
    except Exception as e:
        import traceback
        out.append('ERR %r\n%s' % (e, traceback.format_exc()))
    return '\n'.join(out)
