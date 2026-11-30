// 从 index.html 里抽出真实的手势判断代码，喂合成手部关键点：看捏合/握拳在关键点抖动下是否稳定。
// 用法：node tools/gest_test.mjs [--dbg]    退出码非 0 = 断言失败
import fs from 'fs';

const SRC = 'app/src/main/assets/index.html';
const DBG = process.argv.includes('--dbg');
const src = fs.readFileSync(SRC, 'utf8');

function block(startMarker){
  const i = src.indexOf(startMarker);
  if (i < 0) throw new Error('找不到: ' + startMarker);
  const s = src.indexOf('{', i);
  let d = 0, j = s;
  for (; j < src.length; j++){
    if (src[j] === '{') d++;
    else if (src[j] === '}' && --d === 0) break;
  }
  return src.slice(i, j + 1);
}
function line(re){
  const m = src.match(re);
  if (!m) throw new Error('找不到行: ' + re);
  return m[0];
}

const body = [
  line(/^const PINCH_SETS = .*$/m),
  line(/^const SMOOTH = .*$/m),
  line(/^const GEST = .*$/m),
  line(/^const HOLD_R = .*$/m),
  line(/^const TIPS = .*$/m),
  /POKE_TH = \[[^\]]*\]/.exec(src)[0],
  line(/^const dist2 = .*$/m),
  block('class OneEuro'),
  block('function smoothLm'),
  block('function updatePoke'),
  block('function processHand'),
  'let H = null, F = null;',
  'const P = {gest:1, pinch:1, smooth:1, sel:3, pokeS:1, airD:0, ptr:0};',
  'const PT = {fx:1.78, fy:1};',
  'return {processHand, OneEuro, dist2, PINCH_SETS, GEST, P};',
].join('\n');

const api = new Function(body)();
const {processHand, OneEuro, dist2, PINCH_SETS, GEST, P} = api;

const mkHand = () => ({ok:false, x:0, y:0, tx:0, ty:0, px:0, py:0, ptx:0, pty:0, pinch:false, pinchRaw:false, pk:null,
  fist:false, lastSeen:0, lm:null, a:null, pp:null, n:21, SL:null, pdP:0, pdF:0, q:null,
  F:{x:new OneEuro(), y:new OneEuro(), px:new OneEuro(), py:new OneEuro()}});

// 21 个关键点（归一化坐标，y 向下）。kind: 0=张开 1=捏住 2=握拳 3=半捏（落在滞回带里）
function pose(kind, jx, jy){
  const p = [
    [0.50,0.86,0], [0.44,0.82,-0.01], [0.40,0.78,-0.02], [0.38,0.74,-0.02], [0.36,0.71,-0.02],
    [0.46,0.72,0], [0.46,0.64,0], [0.46,0.58,0], [0.46,0.54,0],
    [0.50,0.72,0], [0.50,0.63,0], [0.50,0.56,0], [0.50,0.52,0],
    [0.54,0.72,0], [0.54,0.64,0], [0.54,0.58,0], [0.54,0.54,0],
    [0.58,0.74,0], [0.58,0.66,0], [0.58,0.61,0], [0.58,0.58,0],
  ];
  if (kind === 1){ p[4] = [0.455, 0.55, 0.02]; }                       // 拇指尖贴住食指尖
  if (kind === 2){                                                    // 四指收进掌心
    [[8,0.50,0.80],[12,0.52,0.80],[16,0.54,0.79],[20,0.56,0.78]].forEach(([i,x,y]) => { p[i] = [x,y,0.02]; });
  }
  if (kind === 3){ p[4] = [0.42, 0.62, 0]; }                          // 半捏
  return p.map(([x,y,z], i) => ({x:x + (i?jx:0), y:y + (i?jy:0), z}));
}

let t = 1000, h = mkHand();
const step = 1000 / 15;                       // 15 Hz 检测
const JIT = 0.004;                            // ±0.4% 画面抖动（真机关键点抖动大致在这个量级）
function run(kind, frames){
  const raw = [], fin = [], dbg = [];
  for (let n = 0; n < frames; n++){
    const jx = (Math.random() * 2 - 1) * JIT, jy = (Math.random() * 2 - 1) * JIT;
    t += step;
    processHand(h, pose(kind, jx, jy), t);
    raw.push(h.pinchRaw ? 'R' : '-');
    fin.push((h.pinch ? 'P' : '-') + (h.fist ? 'F' : '-'));
    dbg.push('r=' + h.q.r.toFixed(3) + ' 弯=' + h.q.c + ' 捏待=' + h.q.pp + ' 拳待=' + h.q.pf);
  }
  return {raw, fin, dbg};
}
const flips = s => s.slice(1).filter((v, i) => v !== s[i]).length;
const need = GEST[P.gest][0];

const open = run(0, 20);
const pinch = run(1, 25);
const back = run(0, 20);
const half = run(3, 20);
const fist = run(2, 20);
const unfist = run(0, 20);

// sel=0（捏合点击）时，捏住要真的产生一次点击
P.sel = 0;
const clickRun = run(1, 10);

// 旧判据 vs 新判据：阈值必须落在同一个量级，老设置才有意义
const oldR = k => { const p = pose(k, 0, 0); return dist2(p[4], p[8]) / dist2(p[0], p[9]); };
const newR = k => { const hh = mkHand(); t += step; processHand(hh, pose(k, 0, 0), t); return hh.q.r; };

const fail = [];
if (!open.raw.every(s => s === '-')) fail.push('张着手被当成捏住: ' + open.raw.join(''));
if (pinch.raw[pinch.raw.length-1] !== 'R') fail.push('捏住没识别出来: ' + pinch.raw.join(''));
if (flips(pinch.raw) > 1) fail.push('捏住过程抖动 ' + flips(pinch.raw) + ' 次: ' + pinch.raw.join(''));
if (pinch.raw.findIndex(s => s === 'R') > need + 3) fail.push('捏合要 ' + (pinch.raw.findIndex(s => s === 'R') + 1) + ' 帧才确认（平滑爬升 + ' + need + ' 帧确认）: ' + pinch.raw.join(''));
if (back.raw.slice(2).some(s => s === 'R')) fail.push('松开后还是捏住: ' + back.raw.join(''));   // 允许 1-2 帧尾巴（滞回 + 平滑）
if (half.raw.slice(-5).some(s => s === 'R')) fail.push('半捏（滞回带内）不该触发: ' + half.raw.join(''));
if (fist.fin[fist.fin.length-1] !== '-F') fail.push('握拳没识别: ' + fist.fin.join(','));
if (flips(fist.fin) > 1) fail.push('握拳抖动 ' + flips(fist.fin) + ' 次: ' + fist.fin.join(','));
if (unfist.fin.slice(-3).some(s => s === '-F')) fail.push('松拳后还是握拳: ' + unfist.fin.join(','));
if (!clickRun.fin.includes('P-')) fail.push('选择方式=捏合时没有产生点击: ' + clickRun.fin.join(','));

if (DBG){
  [['张开', open], ['捏住', pinch], ['松开', back], ['半捏', half], ['握拳', fist]].forEach(([n, r]) => {
    console.log('[' + n + ']'); r.dbg.forEach((d, i) => console.log('  F' + (i+1) + ' ' + d + '  ' + r.raw[i] + r.fin[i]));
  });
}
console.log('张开 20 帧 (raw):', open.raw.join(''));
console.log('捏住 25 帧 (raw):', pinch.raw.join(''));
console.log('松开 20 帧 (raw):', back.raw.join(''));
console.log('半捏 20 帧 (raw):', half.raw.join(''));
console.log('捏住 25 帧 (点击):', pinch.fin.join(','));
console.log('sel=0 捏住 raw  :', clickRun.raw.join(''), ' | fin', clickRun.fin.join(','));
console.log('握拳 20 帧       :', fist.fin.join(','));
console.log('松拳 20 帧       :', unfist.fin.join(','));
console.log('捏合比 旧(2D/掌长):', [0,1,3,2].map(k => oldR(k).toFixed(3)).join(' '), ' 阈值', PINCH_SETS[1].slice(0,2).join('-'));
console.log('捏合比 新(3D/双测):', [0,1,3,2].map(k => newR(k).toFixed(3)).join(' '), ' 确认帧数', need);
if (fail.length){ console.log('FAIL\n - ' + fail.join('\n - ')); process.exit(1); }
console.log('PASS 手势判断在 ±0.4% 抖动下稳定');
