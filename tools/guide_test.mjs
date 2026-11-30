// 抽出 index.html 里的 openGuide 真身跑一遍，检查它生成的 HTML 标签有没有配错
import fs from 'fs';

const html = fs.readFileSync('app/src/main/assets/index.html', 'utf8');
const start = html.indexOf('function openGuide(){');
if (start < 0) throw new Error('找不到 openGuide');
const endMark = 'window.pxrGuide = openGuide;';
const end = html.indexOf(endMark, start);
const fn = html.slice(start, end);

let captured = null;
const mkEl = () => ({
  style: {}, id: '', textContent: '', _h: '',
  set innerHTML(v){ this._h = v; }, get innerHTML(){ return this._h; },
  appendChild(c){ if (c && c._h) this._h += c._h; }, onclick: null, cssText: '',
});
globalThis.document = {
  getElementById: () => null,
  createElement: () => mkEl(),
  body: { appendChild: (el) => { if (el._h) captured = el._h; } },
};
globalThis.boxFit = () => {};

const src = 'const VERSION="v3.79-test";\n' + fn + '\nopenGuide();';
const run = new Function(src);
run();

if (!captured) throw new Error('openGuide 没有生成内容');

const pairs = [['<ul', '</ul>'], ['<ol', '</ol>'], ['<li', '</li>'], ['<div', '</div>'], ['<h2', '</h2>'], ['<b', '</b>'], ['<code', '</code>'], ['<p', '</p>']];
let bad = 0;
for (const [o, c] of pairs) {
  const n = (captured.match(new RegExp(o + '[ >]', 'g')) || []).length;
  const m = captured.split(c).length - 1;
  const ok = n === m;
  if (!ok) bad++;
  console.log((ok ? 'OK  ' : 'BAD ') + o + ' 开:' + n + ' 闭:' + m);
}
const insists = ['一、三分钟上手', '二、怎么点击', '三、点不准怎么办', '四、手机盒子不配', '五、手经常丢', '六、屏幕上一堆数字', '七、设置项速查', '八、出问题了'];
for (const s of insists) if (!captured.includes(s)) { console.log('缺章节: ' + s); bad++; }
console.log('正文长度', captured.length, '字符');
console.log(bad ? 'FAIL' : 'PASS');
