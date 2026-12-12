#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
UI 自动化小工具：dump 当前界面 → 按文本找控件 → tap 它的中心点。

用法：
    python ui_tap.py --dump                 # 只打印所有 text
    python ui_tap.py --text "打开"          # 点第一个 text 完全等于它的控件
    python ui_tap.py --contains "mp4"       # 点第一个 text 包含它的控件

为什么不用 adb shell input text / 固定坐标：
    不同分辨率、不同弹窗位置坐标会变，按控件 bounds 点才稳。
"""
import argparse
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ADB = r"D:\AndroidSDK\platform-tools\adb.exe"


def sh(*args) -> str:
    return subprocess.run([ADB, "shell", *args], capture_output=True, text=True,
                          encoding="utf-8", errors="replace").stdout


def dump():
    sh("uiautomator", "dump", "/sdcard/ui_dump.xml")
    xml = sh("cat", "/sdcard/ui_dump.xml")
    sh("rm", "/sdcard/ui_dump.xml")
    return xml


def nodes(xml):
    root = ET.fromstring(xml)
    for n in root.iter("node"):
        text = n.get("text") or ""
        desc = n.get("content-desc") or ""
        bounds = n.get("bounds") or ""
        if text or desc:
            yield text, desc, bounds


def parse_center(bounds: str):
    m = re.match(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", bounds)
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return (x1 + x2) // 2, (y1 + y2) // 2


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dump", action="store_true")
    ap.add_argument("--index", type=int, help="按 dump 列表里的序号点击（免去传中文，避开控制台编码问题）")
    ap.add_argument("--text")
    ap.add_argument("--contains")
    args = ap.parse_args()

    xml = dump()
    items = list(nodes(xml))

    if args.dump or (args.index is None and not args.text and not args.contains):
        for i, (t, d, b) in enumerate(items):
            print(f"[{i}] {b}\t{t!r}\t{d!r}")
        return

    if args.index is not None:
        t, d, b = items[args.index]
        c = parse_center(b)
        print(f"tap [{args.index}] {t!r} at {c}")
        sh("input", "tap", str(c[0]), str(c[1]))
        return

    for t, d, b in items:
        hit = (args.text and t == args.text) or (args.contains and args.contains in t)
        if hit:
            c = parse_center(b)
            if not c:
                continue
            print(f"tap {t!r} at {c}")
            sh("input", "tap", str(c[0]), str(c[1]))
            return
    print("NOT FOUND")
    sys.exit(1)


if __name__ == "__main__":
    main()
