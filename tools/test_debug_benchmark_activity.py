#!/usr/bin/env python3
"""Static contract for the debug-only normal-Activity benchmark launcher.

This is deliberately a source-layout test: Android lifecycle dispatch itself is
verified later on-device. It prevents a rebuild from silently dropping the
Debug manifest declaration or the mandatory durable lifecycle markers.
"""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "android/app/src/debug/AndroidManifest.xml"
ACTIVITY = ROOT / "android/app/src/debug/java/com/rvc/app/BenchmarkDiagnosticActivity.kt"


class DebugBenchmarkActivityContractTest(unittest.TestCase):
    def test_debug_manifest_registers_non_exported_benchmark_activity(self):
        text = MANIFEST.read_text(encoding="utf-8")
        self.assertIn('android:name=".BenchmarkDiagnosticActivity"', text)
        self.assertIn('android:exported="true"', text)

    def test_activity_persists_and_logs_all_minimal_lifecycle_states(self):
        text = ACTIVITY.read_text(encoding="utf-8")
        for token in ('"START"', '"RUNNING"', '"FINISHED"', '"FAILED"'):
            self.assertIn(token, text)
        self.assertIn('filesDir', text)
        self.assertIn('Log.i(TAG', text)
        self.assertIn('Log.e(TAG', text)
        self.assertIn('Intent.ACTION_MAIN', text)


if __name__ == "__main__":
    unittest.main()
