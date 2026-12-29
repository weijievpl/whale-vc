#!/usr/bin/env python3
# Copyright (C) 2026 WhaleVC contributors
# SPDX-License-Identifier: GPL-3.0-only
"""把核过的条目打成应用里带的离线精标索引。同样的输入，每次打出来逐字节相同。

  python3 tools/search-index/build_index.py --sequence 1 --date 2026-12-29
  python3 tools/search-index/build_index.py --check      # 只核对，不写文件

entries.tsv：公开仓库的文件列表里真有的文件，和 VoiceModels 上真有的条目，角色名逐条对过 CharacterNames。
voices.tsv ：角色是男声还是女声、什么声线，人工标的，拿不准的空着。
归在「原创声线」里的不是哪部作品里的谁：只收仓库写明不是真人声音的，男女、声线和语言照仓库自己的说明标。
真人的、认不准是谁的，一条都不收。包里没有音频、没有作者信息，也没有下载地址。

第一行是抬头，然后是 D 行（作品 w、角色 c、仓库 r），再是 R 行，都按键从小到大排。格式由应用里的 SearchIndex.kt 读，枚举的先后两边一样，只能往后加。
"""
import argparse
import gzip
import hashlib
import pathlib
import re
import sys

HERE = pathlib.Path(__file__).resolve().parent
ASSET = HERE.parent.parent / "android/app/src/main/assets/search/v1/index.bin"
SOURCES = ["ms", "hf", "vm"]
GENDERS = ["", "女声", "男声", "中性"]
VOICES = ["", "萝莉", "少女", "御姐", "少御", "少年", "青年", "大叔", "播音"]
STYLES = "温柔 元气 高冷 甜美 搞怪 低沉 磁性 清亮 可爱 烟嗓 空灵 慵懒 古风 戏腔 高音 说唱 清唱 傲娇 病娇 夹子音 气泡音 耳语 反派 辣妹".split()
LANGUAGES = "中文 日语 英语 韩语 粤语".split()
SCENES = "通用对话 唱歌 虚拟歌姬".split()
DIVA_WORK = "虚拟歌手"
MOST_ROWS, MOST_WORDS, MOST_LINE, MOST_TEXT, MOST_FILE = 8_192, 65_535, 2_048, 4 * 1024 * 1024, 299_999


def table(name, width):
    rows = [line.split("\t") for line in (HERE / name).read_text("utf-8").split("\n") if line and not line.startswith("#")]
    for row in rows:
        if len(row) != width or any(re.search(r"[\x00-\x1f\x7f]", cell) for cell in row):
            sys.exit(f"{name} 里有一行不对：{row}")
    return rows


def bits(said, words):
    return sum(1 << words.index(one) for one in said.split())


def order(text):
    """和 Kotlin 的 String 比较一样，按 UTF-16 排。"""
    return text.encode("utf-16-be")


def build(sequence, date):
    entries = table("entries.tsv", 7)
    voices = {(work, who): (gender, voice, styles) for work, who, gender, voice, styles in table("voices.tsv", 5)}
    works = sorted({row[4] for row in entries}, key=order)
    people = sorted({(row[4], row[3]) for row in entries}, key=lambda one: (order(one[0]), order(one[1])))
    repos = sorted({row[1] for row in entries if row[0] != "vm"}, key=order)
    work_id = {name: i + 1 for i, name in enumerate(works)}
    who_id = {name: i + 1 for i, name in enumerate(people)}
    repo_id = {name: i + 1 for i, name in enumerate(repos)}
    lines = [f"D\tw\t{i}\t{name}\t" for name, i in work_id.items()]
    lines += [f"D\tc\t{i}\t{who}\t{work_id[work]}" for (work, who), i in who_id.items()]
    lines += [f"D\tr\t{i}\t{name}\t" for name, i in repo_id.items()]
    keyed = {}
    for source, repo, member, who, work, language, scene in entries:
        gender, voice, styles = voices[(work, who)]
        place = repo if source == "vm" else str(repo_id[repo])
        key = (SOURCES.index(source), order(repo) if source == "vm" else repo_id[repo].to_bytes(4, "big"), order(member))
        if key in keyed:
            sys.exit(f"同一条写了两遍：{source} {repo} {member}")
        scenes = bits(scene, SCENES) | (bits("虚拟歌姬", SCENES) if work == DIVA_WORK else 0)
        keyed[key] = "\t".join(map(str, [
            "R", SOURCES.index(source) + 1, place, member, who_id[(work, who)], GENDERS.index(gender), VOICES.index(voice),
            bits(styles, STYLES), bits(language, LANGUAGES), scenes, 0, 0,
        ]))
    lines += [keyed[key] for key in sorted(keyed)]
    words = len(works) + len(people) + len(repos)
    text = f"whale-search\t1\t{sequence}\t{date}\t{words}\t{len(keyed)}\n" + "".join(line + "\n" for line in lines)
    raw = text.encode("utf-8")
    packed = gzip.compress(raw, 9, mtime=0)
    # 压缩程序在这一格写自己是哪种系统，固定住才能每台电脑打出来一样。
    packed = packed[:9] + b"\xff" + packed[10:]
    if len(keyed) > MOST_ROWS or words > MOST_WORDS or len(raw) > MOST_TEXT or len(packed) > MOST_FILE or max(len(line.encode("utf-8")) for line in lines) > MOST_LINE:
        sys.exit(f"超过上限：{len(keyed)} 条，{words} 个词，原文 {len(raw)} B，压缩后 {len(packed)} B")
    counts = "，".join(f"{source} {sum(1 for row in entries if row[0] == source)}" for source in SOURCES)
    print(f"{len(keyed)} 条（{counts}），词 {words}，原文 {len(raw)} B，压缩后 {len(packed)} B")
    print(f"内容 sha256 {hashlib.sha256(raw).hexdigest()}")
    return raw, packed


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--sequence", type=int, default=1)
    parser.add_argument("--date", default="2026-12-29")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    raw, packed = build(args.sequence, args.date)
    if args.check:
        # 不同版本的压缩库压出来的字节可能不一样，比原文。
        same = ASSET.is_file() and gzip.decompress(ASSET.read_bytes()) == raw
        print("和应用里带的一致" if same else "和应用里带的不一致，重新打一次")
        return 0 if same else 1
    ASSET.parent.mkdir(parents=True, exist_ok=True)
    ASSET.write_bytes(packed)
    print(f"写好了 {ASSET}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
