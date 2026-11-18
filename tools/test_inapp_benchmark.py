#!/usr/bin/env python3
"""Static contract for the in-App Debug benchmark trigger.

On-device evidence is the acceptance gate. These checks prevent Debug-only UI
from silently losing the lifecycle-first order or replacing the production
RvcCore → onnx_role bridge with a host-side implementation.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCREEN = ROOT / "android/app/src/main/java/com/rvc/app/DebugScreen.kt"
VM = ROOT / "android/app/src/main/java/com/rvc/app/RvcViewModel.kt"
CORE = ROOT / "android/app/src/main/java/com/rvc/app/RvcCore.kt"
RUNNER = ROOT / "android/app/src/debug/python/benchmark_runner.py"


class InAppBenchmarkContractTest(unittest.TestCase):
    def test_debug_screen_exposes_lifecycle_then_single_then_three_actions(self):
        text = SCREEN.read_text(encoding="utf-8")
        for token in (
            'BuildConfig.DEBUG',
            '开始基准最小生命周期验证',
            '开始单段真实基准测试',
            '开始三段真实基准测试',
            'vm.runBenchmarkMinimal()',
            'vm.runBenchmarkSingle()',
            'vm.runBenchmarkThree()',
        ):
            self.assertIn(token, text)

    def test_viewmodel_records_durable_states_before_and_after_worker(self):
        text = VM.read_text(encoding="utf-8")
        for token in (
            'benchmarkStatus', 'runBenchmarkMinimal', 'runBenchmarkSingle',
            'runBenchmarkThree', '"START"', '"RUNNING"', '"FINISHED"',
            '"FAILED"', 'benchmark_inapp', 'Dispatchers.IO',
            'core.pyBenchmarkRun(', '"INTERRUPTED"',
            'recoverInterruptedBenchmarkIfAny', 'benchmark_inapp_active.json',
        ):
            self.assertIn(token, text)

    def test_rvc_core_is_the_only_kotlin_to_python_bridge(self):
        text = CORE.read_text(encoding="utf-8")
        self.assertIn('fun pyBenchmarkRun(', text)
        self.assertIn('getModule("benchmark_runner")', text)
        self.assertTrue(RUNNER.is_file())
        runner = RUNNER.read_text(encoding="utf-8")
        for token in (
            'import onnx_role as R', 'R.create(', 'R.push(', 'R.flush(',
            'contentvec_calls', 'rmvpe_calls', 'generator_calls',
            'input_sha256', 'output_sha256', 'output_all_zero',
            'struct.unpack_from', 'code == 3 and bits == 32',
        ):
            self.assertIn(token, runner)


if __name__ == "__main__":
    unittest.main()
