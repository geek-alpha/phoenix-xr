# -*- coding: utf-8 -*-
"""Builds app/src/main/assets/t9cn.txt: one line per nine-key digit string, the words it can mean.

Sources (downloaded once, kept out of the APK):
  _pinyin.txt   mozillazg/pinyin-data  U+4E00: yi1, ...  -> char to readings
  _jieba.txt    fxsjy/jieba dict.txt   word freq tag     -> which words matter, in frequency order

Format:  "644\t你 泥 呢\n"  (digits TAB candidates separated by spaces)
The keyboard maps a digit string to this list and shows the candidates as keys.
"""
import os
import re
import unicodedata
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PINYIN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "_pinyin.txt")
JIEBA = os.path.join(os.path.dirname(os.path.abspath(__file__)), "_jieba.txt")
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "t9cn.txt")

T9 = {}
for digits, letters in (("2", "abc"), ("3", "def"), ("4", "ghi"), ("5", "jkl"),
                        ("6", "mno"), ("7", "pqrs"), ("8", "tuv"), ("9", "wxyz")):
    for ch in letters:
        T9[ch] = digits

UMAP = {"ü": "v", "ǖ": "v", "ǘ": "v", "ǚ": "v", "ǜ": "v"}
HAN = re.compile(r"^[\u4e00-\u9fff]+$")


def clean(py):
    py = py.strip().lower()
    for a, b in UMAP.items():
        py = py.replace(a, b)
    py = unicodedata.normalize("NFD", py)
    py = "".join(c for c in py if not unicodedata.combining(c))
    py = re.sub(r"[^a-z]", "", py)
    return py


def load_pinyin():
    readings = defaultdict(list)
    with open(PINYIN, encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            m = re.match(r"U\+([0-9A-Fa-f]+):\s*([^#]+)", line)
            if not m:
                continue
            code = int(m.group(1), 16)
            if not (0x4E00 <= code <= 0x9FFF):
                continue
            ch = chr(code)
            for py in m.group(2).split(","):
                c = clean(py)
                if c and c not in readings[ch]:
                    readings[ch].append(c)
    return readings


def load_words():
    words = []
    with open(JIEBA, encoding="utf-8") as f:
        for line in f:
            parts = line.split()
            if len(parts) < 2:
                continue
            w, fr = parts[0], parts[1]
            if not HAN.match(w) or len(w) > 4:
                continue
            try:
                freq = int(fr)
            except ValueError:
                continue
            words.append((w, freq))
    words.sort(key=lambda x: -x[1])
    return words


def spellings(word, readings, limit=4):
    """the digit string this word is typed as. Only the most common reading of each char is used:
    pinyin-data also lists rare readings (占 is tagged "tie" as well), and mixing those in floods the
    candidate row with characters nobody meant."""
    s = ""
    for ch in word:
        rs = readings.get(ch)
        if not rs:
            return []
        s += rs[0]
    if not all(c in T9 for c in s):
        return []
    return ["".join(T9[c] for c in s)]


def main():
    readings = load_pinyin()
    words = load_words()
    print("chars with readings:", len(readings), "words:", len(words))

    buckets = defaultdict(list)
    seen_pairs = set()

    def add(word, freq):
        for d in spellings(word, readings):
            key = (d, word)
            if key in seen_pairs:
                continue
            seen_pairs.add(key)
            buckets[d].append((freq, word))

    singles = [(w, f) for w, f in words if len(w) == 1]
    multi = [(w, f) for w, f in words if len(w) > 1 and f >= 20]
    for w, f in singles:                      # every common single char first
        add(w, f)
    added = len(singles)
    for w, f in multi:                        # then every word people actually use
        add(w, f)
        added += 1
    print("entries:", added)

    lines = 0
    with open(OUT, "w", encoding="utf-8", newline="\n") as f:
        for d in sorted(buckets):
            cands = buckets[d]
            cands.sort(key=lambda x: -x[0])
            picked, seen = [], set()
            for _, w in cands:
                if w in seen:
                    continue
                seen.add(w)
                picked.append(w)
                if len(picked) >= 12:
                    break
            f.write(d + "\t" + " ".join(picked) + "\n")
            lines += 1
    print("lines:", lines, "size:", os.path.getsize(OUT))


if __name__ == "__main__":
    main()
