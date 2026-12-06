#!/usr/bin/env python3
"""CI 护栏：断言 JVM 单测「真跑了、没失败、没被偷偷删」。

背景：云端审计没有 Android SDK，跑不了 Gradle；技术大脑又不宜为每一单花额度
复跑。于是「测试全绿」长期只有主体单方面声明 —— 这个脚本把它变成**机器可核**
的事实，在 GitHub 官方 runner 上每次 PR 自动跑。

三道检查（任一不过 → 退出码 1）：

1. JUnit XML 里 `failures + errors == 0`；
2. XML 里的用例总数 **等于** 测试源码里 `@Test` 注解的数量
   （防止用例在运行时被静默跳过 / 被过滤掉却仍显示"通过"）；
3. 用例总数 **>= MIN_TESTS**（棘轮下限，防止有人删测试凑绿）。

用法（仓库根目录）：
    python3 tools/ci-assert-tests.py

加测试后请**上调** MIN_TESTS；不要为了过 CI 而调低它。
"""
import glob
import os
import re
import sys

# 棘轮下限：2026-12-06 main @ 8966196 的基线是 117。只许上调。
MIN_TESTS = 117

RESULTS_GLOB = "android/app/build/test-results/testProdDebugUnitTest/TEST-*.xml"
TESTS_DIR = "android/app/src/test"


def attr(text: str, name: str) -> int:
    m = re.search(r'\b' + name + r'="(\d+)"', text)
    return int(m.group(1)) if m else 0


def count_annotations() -> int:
    total = 0
    for path in glob.glob(os.path.join(TESTS_DIR, "**", "*.kt"), recursive=True):
        with open(path, encoding="utf-8", errors="replace") as fh:
            total += len(re.findall(r"^\s*@Test\b", fh.read(), re.M))
    return total


def main() -> int:
    files = sorted(glob.glob(RESULTS_GLOB))
    if not files:
        print(f"[FAIL] 没有找到测试结果：{RESULTS_GLOB}")
        print("       单测可能根本没跑（任务被跳过/缓存命中失败）。")
        return 1

    tests = failures = errors = skipped = 0
    for path in files:
        with open(path, encoding="utf-8", errors="replace") as fh:
            head = fh.read(4000)
        tests += attr(head, "tests")
        failures += attr(head, "failures")
        errors += attr(head, "errors")
        skipped += attr(head, "skipped")

    annotated = count_annotations()
    print(f"JUnit XML : tests={tests} failures={failures} errors={errors} skipped={skipped}")
    print(f"源码 @Test: {annotated}")
    print(f"下限      : {MIN_TESTS}")

    problems = []
    if failures or errors:
        problems.append(f"存在失败/错误：failures={failures} errors={errors}")
    if tests != annotated:
        problems.append(f"用例数与源码 @Test 注解不一致：XML={tests} 源码={annotated}")
    if tests < MIN_TESTS:
        problems.append(f"用例数低于棘轮下限：{tests} < {MIN_TESTS}")

    if problems:
        print()
        for p in problems:
            print(f"[FAIL] {p}")
        return 1

    print("\n[OK] 单测真实执行、零失败、数量未缩水。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
