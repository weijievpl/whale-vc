#!/usr/bin/env python3
"""`tools/ci-assert-tests.py` 的正反例自测（隔离临时目录，不碰仓库真实产物）。

为什么需要它：护栏脚本本身也要被验证。若它只会「看起来在检查」，那 CI 的绿勾
就是假的。这里把审计提出的每个绕过口都做成一个独立用例，断言退出码与报错文案。

用法：
    python3 tools/test-ci-assert-tests.py
"""
import os
import shutil
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
GUARD = os.path.join(HERE, "ci-assert-tests.py")


def make_suite(name="Suite", ok=0, fail=0, error=0, skip=0, declared=None):
    cases = []
    for i in range(ok):
        cases.append(f'<testcase classname="C" name="ok{i}"/>')
    for i in range(fail):
        cases.append(f'<testcase classname="C" name="f{i}"><failure message="boom"/></testcase>')
    for i in range(error):
        cases.append(f'<testcase classname="C" name="e{i}"><error message="boom"/></testcase>')
    for i in range(skip):
        cases.append(f'<testcase classname="C" name="s{i}"><skipped/></testcase>')
    attrs = declared or {
        "tests": len(cases),
        "failures": fail,
        "errors": error,
        "skipped": skip,
    }
    attr_text = " ".join(f'{k}="{v}"' for k, v in attrs.items())
    return f'<testsuite name="{name}" {attr_text}>' + "".join(cases) + "</testsuite>"


def make_src(tmp, count):
    src_dir = os.path.join(tmp, "src", "com", "rvc", "app")
    os.makedirs(src_dir, exist_ok=True)
    lines = ["package com.rvc.app", "", "class FakeTest {"]
    for i in range(count):
        lines.append("    @Test")
        lines.append(f"    fun `case {i}`() {{ }}")
    lines.append("}")
    with open(os.path.join(src_dir, "FakeTest.kt"), "w", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")


def make_results(tmp, *xml_documents, filename="TEST-FakeTest.xml"):
    results_dir = os.path.join(tmp, "results")
    os.makedirs(results_dir, exist_ok=True)
    for index, doc in enumerate(xml_documents):
        name = filename if index == 0 else f"TEST-Other{index}.xml"
        with open(os.path.join(results_dir, name), "w", encoding="utf-8") as fh:
            fh.write(doc)


def run_guard(tmp, min_tests=3):
    cmd = [
        sys.executable,
        GUARD,
        "--results-glob", os.path.join(tmp, "results", "TEST-*.xml"),
        "--tests-dir", os.path.join(tmp, "src"),
        "--min-tests", str(min_tests),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True)
    return proc.returncode, proc.stdout + proc.stderr


CASES = []


def case(title, expect_code, expect_substring):
    def decorator(fn):
        CASES.append((title, expect_code, expect_substring, fn))
        return fn
    return decorator


@case("正例：3 个用例、零失败零跳过、与源码一致", 0, "[OK]")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, make_suite(ok=3))


@case("反例 A：skipped=1（属性与子节点一致，但全局不许跳过）", 1, "skipped=1")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, make_suite(ok=2, skip=1))


@case("反例 A2：属性 skipped=0 但子节点里藏着 <skipped>", 1, "skipped")
def _(tmp):
    make_src(tmp, 1)
    make_results(tmp, make_suite(ok=0, skip=1, declared={"tests": 1, "failures": 0, "errors": 0, "skipped": 0}))


@case("反例 B：畸形/截断 XML（不闭合）", 1, "XML 解析失败")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, '<testsuite name="S" tests="3" failures="0" errors="0" skipped="0"><testcase name="a"/>')


@case("反例 B2：根元素不是 testsuite/testsuites", 1, "根元素")
def _(tmp):
    make_src(tmp, 1)
    make_results(tmp, '<report><testcase name="a"/></report>')


@case("反例 C：<testsuites> 汇总 failures=0 但子 suite 藏 failure", 1, "不一致")
def _(tmp):
    make_src(tmp, 2)
    doc = (
        '<testsuites tests="2" failures="0" errors="0" skipped="0">'
        + make_suite(ok=1, fail=1)
        + "</testsuites>"
    )
    make_results(tmp, doc)


@case("反例 C2：<testsuites tests> 与子 suite 之和不一致", 1, "不一致")
def _(tmp):
    make_src(tmp, 3)
    doc = '<testsuites tests="9">' + make_suite(ok=3) + "</testsuites>"
    make_results(tmp, doc)


@case("反例 D：testsuite 声明 tests=5 但只有 3 个 testcase", 1, "属性与实际不符")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, make_suite(ok=3, declared={"tests": 5, "failures": 0, "errors": 0, "skipped": 0}))


@case("反例 E：完全没有测试结果文件", 1, "没有找到测试结果")
def _(tmp):
    make_src(tmp, 3)
    os.makedirs(os.path.join(tmp, "results"), exist_ok=True)


@case("反例 F：用例数低于棘轮下限", 1, "低于棘轮下限")
def _(tmp):
    make_src(tmp, 2)
    make_results(tmp, make_suite(ok=2))


@case("反例 G：failures=1", 1, "failures=1")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, make_suite(ok=2, fail=1))


@case("反例 H：errors=1", 1, "errors=1")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, make_suite(ok=2, error=1))


@case("反例 I：XML 用例数与源码 @Test 数不一致（删测试凑绿）", 1, "不一致")
def _(tmp):
    make_src(tmp, 4)
    make_results(tmp, make_suite(ok=3))


@case("反例 J：tests 属性不是整数", 1, "不是非负整数")
def _(tmp):
    make_src(tmp, 3)
    make_results(tmp, '<testsuite name="S" tests="three" failures="0" errors="0" skipped="0"/>')


@case("正例 2：多文件多 suite 汇总正确", 0, "[OK]")
def _(tmp):
    make_src(tmp, 4)
    make_results(
        tmp,
        '<testsuites tests="2" failures="0" errors="0" skipped="0">' + make_suite(name="A", ok=2) + "</testsuites>",
        make_suite(name="B", ok=2),
    )


def main() -> int:
    failures = 0
    print(f"共 {len(CASES)} 个用例\n")
    for index, (title, expect_code, expect_substring, builder) in enumerate(CASES, 1):
        tmp = tempfile.mkdtemp(prefix="ci-guard-")
        try:
            builder(tmp)
            code, output = run_guard(tmp)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)
        ok = code == expect_code and expect_substring in output
        status = "PASS" if ok else "FAIL"
        print(f"[{status}] {index:02d}. {title}")
        if not ok:
            failures += 1
            print(f"        期望 exit={expect_code} 且输出含 {expect_substring!r}；实际 exit={code}")
            for line in output.strip().splitlines():
                print(f"        | {line}")
    print()
    if failures:
        print(f"[FAIL] {failures}/{len(CASES)} 个用例不符合预期")
        return 1
    print(f"[OK] {len(CASES)}/{len(CASES)} 个用例全部符合预期")
    return 0


if __name__ == "__main__":
    sys.exit(main())
