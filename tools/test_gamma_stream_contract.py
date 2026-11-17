#!/usr/bin/env python3
"""Regression for the gamma streaming contract.

StreamGamma.process intentionally returns only samples which are final after its
2048-sample look-ahead. A caller must concatenate exactly what it returns; it
must never pad a short return with zeros to the input chunk length, because that
inserts periodic gaps and loses the delayed real samples.
"""
from __future__ import annotations

import pathlib
import sys

import numpy as np

ROOT = pathlib.Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "android/app/src/main/python"))
import p9_gamma  # noqa: E402


def main() -> None:
    rng = np.random.default_rng(239)
    # Non-periodic content and uneven production-like packet sizes catch both
    # look-ahead and packet-boundary mistakes.
    x = (0.18 * rng.standard_normal(263_200)).astype(np.float32)
    reference = p9_gamma.piecewise_gamma_oneshot(x)

    stream = p9_gamma.StreamGamma()
    chunks = []
    pos = 0
    sizes = (21_600, 7_200, 15_360, 3_840, 28_800, 960)
    k = 0
    while pos < len(x):
        n = sizes[k % len(sizes)]
        chunks.append(stream.process(x[pos:pos + n]))
        pos += n
        k += 1
    chunks.append(stream.flush(len(x)))
    got = np.concatenate(chunks)

    assert len(got) == len(reference), (len(got), len(reference))
    err = np.abs(got - reference)
    assert float(err.max()) == 0.0, float(err.max())

    # Proves why padding process() outputs to the input packet length is illegal.
    stream_bad = p9_gamma.StreamGamma()
    bad = []
    pos = 0
    k = 0
    while pos < len(x):
        n = sizes[k % len(sizes)]
        src = x[pos:pos + n]
        y = stream_bad.process(src)
        bad.append(np.pad(y, (0, max(0, len(src) - len(y)))))
        pos += n
        k += 1
    bad.append(stream_bad.flush(len(x)))
    padded = np.concatenate(bad)[:len(reference)]
    assert float(np.abs(padded - reference).max()) > 0.1
    print("PASS gamma stream contract: exact concat matches oneshot; zero padding is destructive")


if __name__ == "__main__":
    main()
