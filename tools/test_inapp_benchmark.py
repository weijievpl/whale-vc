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
            '开始 116 段 development 基准测试',
            'vm.runBenchmarkMinimal()',
            'vm.runBenchmarkSingle()',
            'vm.runBenchmarkThree()',
            'vm.runBenchmarkDevelopment()',
        ):
            self.assertIn(token, text)

    def test_viewmodel_records_durable_states_before_and_after_worker(self):
        text = VM.read_text(encoding="utf-8")
        for token in (
            'benchmarkStatus', 'runBenchmarkMinimal', 'runBenchmarkSingle',
            'runBenchmarkThree', 'runBenchmarkDevelopment', '"START"', '"RUNNING"', '"FINISHED"',
            '"FAILED"', 'benchmark_inapp', 'Dispatchers.IO',
            'core.pyBenchmarkRun(', '"INTERRUPTED"',
            'recoverInterruptedBenchmarkIfAny', 'benchmark_inapp_active.json',
        ):
            self.assertIn(token, text)

    def test_rvc_core_is_the_only_kotlin_to_python_bridge(self):
        text = CORE.read_text(encoding="utf-8")
        self.assertIn('fun pyBenchmarkRun(', text)
        self.assertIn('fun pyBenchmarkDevelopmentRun(', text)
        self.assertIn('getModule("benchmark_runner")', text)
        self.assertTrue(RUNNER.is_file())
        runner = RUNNER.read_text(encoding="utf-8")
        for token in (
            'import onnx_role as R', 'R.create(', 'R.push(', 'R.flush(',
            'contentvec_calls', 'rmvpe_calls', 'generator_calls',
            'input_sha256', 'output_sha256', 'output_all_zero',
            'struct.unpack_from', 'code == 3 and bits == 32',
            'def run_development(', 'benchmark_partition',
        ):
            self.assertIn(token, runner)

    def test_development_batch_contract_filters_manifest_and_checkpoints_every_sample(self):
        runner = RUNNER.read_text(encoding="utf-8")
        self.assertIn('row.get("benchmark_partition") == "development"', runner)
        self.assertIn('expected 116 development samples', runner)
        self.assertIn('progress.json', runner)

    def test_seed_samples_are_not_known_gate_rejected_low_level_clips(self):
        """Stage-B/C smoke samples must prove inference before gate research.

        The old seed set included a Chinese clip whose every 640 ms window is
        below the unchanged production SILENCE_RMS=0.03 gate. That is a valid
        benchmark failure, but it cannot satisfy the prerequisite that the
        launcher demonstrably reaches all three models. Keep the low-level
        clips frozen for later gate metrics; use fixed development clips with
        known pre-gate RMS above the production threshold for the smoke gate.
        """
        runner = RUNNER.read_text(encoding="utf-8")
        self.assertIn('SINGLE_ID = "fleurs_cmn_hans_cn_10112798408996336578"', runner)
        for sample_id in (
            "fleurs_cmn_hans_cn_10112798408996336578",
            "fleurs_en_us_10235738076911595987",
            "fleurs_ja_jp_10112379500600537933",
        ):
            self.assertIn(sample_id, runner)

    def test_call_counter_restores_monkey_patched_methods_after_each_sample(self):
        """Per-sample counters must not chain wrappers across the three-run task."""
        runner = RUNNER.read_text(encoding="utf-8")
        self.assertIn('return counts, restore', runner)
        self.assertIn('counts, restore_calls = _wrap_calls(role)', runner)
        self.assertIn('restore_calls()', runner)


if __name__ == "__main__":
    unittest.main()
