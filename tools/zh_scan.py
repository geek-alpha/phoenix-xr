# -*- coding: utf-8 -*-
"""统计 Java 侧泰语残留：哪些文件的泰语行没有经过 Tr.t/Tr.x 包裹。"""
import io, re, glob, os

PAT = re.compile(u"[\u0E00-\u0E7F]")
APP = r"D:\AI\phoenix-xr\app\src\main\java\com\phoenixxr\app"

rows = []
for f in sorted(glob.glob(os.path.join(APP, "*.java"))):
    src = io.open(f, encoding="utf-8").read().split("\n")
    thai = bare = 0
    for i, l in enumerate(src):
        if PAT.search(l):
            thai += 1
            if "Tr.t(" not in l and "Tr.x(" not in l:
                bare += 1
    if thai:
        rows.append((os.path.basename(f), thai, bare))

tot = sum(r[1] for r in rows)
bare = sum(r[2] for r in rows)
print("%-26s %6s %6s" % ("file", "thaiL", "bareL"))
for n, a, b in rows:
    print("%-26s %6d %6d" % (n, a, b))
print("%-26s %6d %6d" % ("TOTAL", tot, bare))
