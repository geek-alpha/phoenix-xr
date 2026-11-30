# -*- coding: utf-8 -*-
"""NativeVRActivity 中文化：先用 Tr.java 的映射做整串精确匹配（干净），剩下的列出待人工翻译。"""
import io, re, os, sys, collections

APP = r"D:\AI\phoenix-xr\app\src\main\java\com\phoenixxr\app"
F = os.path.join(APP, "NativeVRActivity.java")
TR = os.path.join(APP, "Tr.java")
PAT = re.compile(u"[\u0E00-\u0E7F]")
LIT = re.compile(r'"(?:[^"\\\n]|\\.)*"')

def pairs():
    src = io.open(TR, encoding="utf-8").read()
    d = {}
    for m in re.finditer(r'^\s*\{"((?:[^"\\]|\\.)*)",\s*"((?:[^"\\]|\\.)*)"\},?\s*$', src, re.M):
        k, v = m.group(1), m.group(2)
        if PAT.search(k) and k not in d:
            d[k] = v
    return d

def main():
    P = pairs()
    src = io.open(F, encoding="utf-8").read()
    seen = collections.OrderedDict()
    for i, l in enumerate(src.split("\n")):
        if not PAT.search(l):
            continue
        for m in LIT.finditer(l):
            lit = m.group(0)[1:-1]
            if PAT.search(lit):
                seen.setdefault(lit, []).append(i + 1)
    auto = {k: P[k] for k in seen if k in P}
    rest = [k for k in seen if k not in P]
    print("unique=%d  auto=%d  rest=%d" % (len(seen), len(auto), len(rest)))
    io.open(r"D:\AI\phoenix-xr\tools\_rest.txt", "w", encoding="utf-8", newline="\n").write(
        "\n".join("%s\t%s" % (",".join(map(str, seen[k][:4])), k.replace("\n", "\\n")) for k in rest))
    print("rest -> tools/_rest.txt")

if __name__ == "__main__":
    main()
