# -*- coding: utf-8 -*-
"""导出 Java 侧泰语行，按文件分块，供逐句翻译。"""
import io, re, glob, os, sys

APP = r"D:\AI\phoenix-xr\app\src\main\java\com\phoenixxr\app"
PAT = re.compile(u"[\u0E00-\u0E7F]")

def main(which):
    out = []
    for f in sorted(glob.glob(os.path.join(APP, "*.java"))):
        base = os.path.basename(f)
        if base == "Tr.java":
            continue
        if which == "small" and base == "NativeVRActivity.java":
            continue
        if which == "nva" and base != "NativeVRActivity.java":
            continue
        lines = io.open(f, encoding="utf-8").read().split("\n")
        hits = [(i + 1, l) for i, l in enumerate(lines) if PAT.search(l)]
        if not hits:
            continue
        out.append("=== %s : %d lines" % (base, len(hits)))
        for ln, l in hits:
            out.append("%s\t%d\t%s" % (base, ln, l.strip()))
    txt = "\n".join(out)
    print(txt)

if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "small")
