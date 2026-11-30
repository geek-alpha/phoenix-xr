# -*- coding: utf-8 -*-
import io
HTML = r"D:\AI\phoenix-xr\app\src\main\assets\index.html"
FIX = [
    (u"'ความสว่างจอ: '", u"'屏幕亮度：'"),
    (u"'Hz จริง)\\nmode: '", u"'Hz 实测)\\nmode: '"),
]
with io.open(HTML, encoding="utf-8") as f:
    s = f.read()
for a, b in FIX:
    n = s.count(a)
    s = s.replace(a, b)
    print("hit=%d  %r" % (n, a))
with io.open(HTML, "w", encoding="utf-8", newline="\n") as f:
    f.write(s)
