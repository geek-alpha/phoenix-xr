# -*- coding: utf-8 -*-
"""把非 Tr.java 里的泰语字符串字面量，按 Tr.java 的 PAIRS 映射表换成中文。
只动字符串字面量内部，绝不动代码结构。替换后仍含泰语的串会被列出，留待人工补。"""
import io, re, glob, os, sys

APP = r"D:\AI\phoenix-xr\app\src\main\java\com\phoenixxr\app"
TR = os.path.join(APP, "Tr.java")
TH = u"[\u0E00-\u0E7F]"
PAT = re.compile(TH)
# Java 字符串字面量（含转义）
LIT = re.compile(r'"(?:[^"\\\n]|\\.)*"')

def load_pairs():
    src = io.open(TR, encoding="utf-8").read()
    pairs = []
    for m in re.finditer(r'^\s*\{"((?:[^"\\]|\\.)*)",\s*"((?:[^"\\]|\\.)*)"\},?\s*$', src, re.M):
        k, v = m.group(1), m.group(2)
        if PAT.search(k):
            pairs.append((k, v))
    pairs.sort(key=lambda p: -len(p[0]))
    return pairs

def convert(s, pairs):
    for k, v in pairs:
        if k in s:
            s = s.replace(k, v)
    return s

def main():
    pairs = load_pairs()
    print("pairs=%d" % len(pairs))
    leftover = {}
    for f in sorted(glob.glob(os.path.join(APP, "*.java"))):
        base = os.path.basename(f)
        if base == "Tr.java":
            continue
        src = io.open(f, encoding="utf-8").read()
        lines = src.split("\n")
        out = []
        for i, line in enumerate(lines):
            if not PAT.search(line):
                out.append(line)
                continue
            def repl(m):
                lit = m.group(0)
                if not PAT.search(lit):
                    return lit
                return '"' + convert(lit[1:-1], pairs) + '"'
            new = LIT.sub(repl, line)
            out.append(new)
            if PAT.search(new):
                leftover.setdefault(base, []).append((i + 1, new.strip()))
        io.open(f, "w", encoding="utf-8", newline="\n").write("\n".join(out))
    total = sum(len(v) for v in leftover.values())
    print("leftover lines = %d in %d files" % (total, len(leftover)))
    for base, items in sorted(leftover.items()):
        print("--- %s : %d" % (base, len(items)))
        for ln, txt in items[:400]:
            print("   L%d %s" % (ln, txt[:170]))

if __name__ == "__main__":
    main()
