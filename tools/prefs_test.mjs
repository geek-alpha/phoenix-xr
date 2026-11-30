// 验证 loadPrefs 的默认值迁移：老玩家（v315 存的 sel=3）必须被搬到捏合(0)，新玩家主动选的 air touch(3) 不能被改
import fs from 'fs';

const html = fs.readFileSync('app/src/main/assets/index.html', 'utf8');
const a = html.indexOf('const SLOP_V = [8, 14, 22]');
const b = html.indexOf('/* ---------- renderer / scene ---------- */');
if (a < 0 || b < 0) throw new Error('找不到代码区间');
const body = html.slice(a, b);

function run(storePreps){
  const PTS = [1, 2, 3, 4, 5], CAMFOVS = [1, 2, 3, 4], VFOVS = [1, 2, 3, 4], CMS = [0, 1, 2], CQS = [[1, 2, 'a'], [3, 4, 'b'], [5, 6, 'c']];
  const clamp = (v, x, y) => Math.max(x, Math.min(y, v));
  const store = { pxr_prefs: storePreps ? JSON.stringify(storePreps) : null };
  const localStorage = { getItem: k => store[k] ?? null, setItem: (k, v) => { store[k] = v; } };
  const hud = { style: {}, textContent: '' };
  const S = { qi: 1, ipd: 0.064, sep: 0.08, ptI: 3, cfI: 2, vfI: 2, cmI: 0, cqI: 1, stereo: false };
  const N = { mode: 1 };
  let HIT_SLOP = 14;
  const src = 'let HIT_SLOP = 14;\n' + body + '\nreturn {P, S, HIT_SLOP};';
  const f = new Function('localStorage', 'hud', 'S', 'N', 'PTS', 'CAMFOVS', 'VFOVS', 'CMS', 'CQS', src);
  return f(localStorage, hud, S, N, PTS, CAMFOVS, VFOVS, CMS, CQS);
}

const cases = [
  ['全新安装（没有存档）', null, (r) => r.P.sel === 0 && r.P.hud === 0 && r.HIT_SLOP === 14],
  ['老存档 v315 sel=3', { v: 315, sel: 3, hud: undefined, slop: undefined }, (r) => r.P.sel === 0 && r.HIT_SLOP === 14],
  ['新存档 v316 用户自己选了 air touch', { v: 316, sel: 3 }, (r) => r.P.sel === 3],
  ['新存档 v316 捏合 + 命中容错=2(宽22px)', { v: 316, sel: 0, slop: 2 }, (r) => r.P.sel === 0 && r.HIT_SLOP === 22],
  ['老的 ipd 0.063(已不在档位表里)', { v: 316, ipd: 0.063 }, (r) => Math.abs(r.S.ipd - 0.063) < 1e-9],
  ['非法 ipd 0.2 被夹回范围', { v: 316, ipd: 0.2 }, (r) => r.S.ipd <= 0.076],
];
let bad = 0;
for (const [name, prefs, check] of cases) {
  let ok = false, err = '';
  try { ok = check(run(prefs)); } catch (e) { err = String(e).slice(0, 80); }
  if (!ok) bad++;
  console.log((ok ? 'OK  ' : 'BAD ') + name + (err ? '  [' + err + ']' : ''));
}
console.log(bad ? 'FAIL ' + bad + ' 项' : 'PASS 全部通过');
