# -*- coding: utf-8 -*-
"""导出 NativeVRActivity 里所有含泰语的 Java 字符串字面量（去重），供逐个翻译。"""
import io, re, sys, collections

F = r"D:\AI\phoenix-xr\app\src\main\java\com\phoenixxr\app\NativeVRActivity.java"
PAT = re.compile(u"[\u0E00-\u0E7F]")
LIT = re.compile(r'"(?:[^"\\\n]|\\.)*"')

src = io.open(F, encoding="utf-8").read()
lines = src.split("\n")
seen = collections.OrderedDict()
for i, l in enumerate(lines):
    if not PAT.search(l):
        continue
    for m in LIT.finditer(l):
        lit = m.group(0)
        if PAT.search(lit):
            seen.setdefault(lit, []).append(i + 1)
print("unique literals = %d" % len(seen))
for lit, lns in seen.items():
    print("%s\t%s\t%d" % (",".join(map(str, lns[:6])), lit[1:-1].replace("\t", " "), len(lns)))
