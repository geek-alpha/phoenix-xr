# Phoenix XR 中文化说明

改的是原始克隆仓库 `D:\AI\phoenix-xr`，未提交 git。改前状态可用 `git checkout -- .` 全部还原。

## 一、改了什么

| 位置 | 改动 | 说明 |
|---|---|---|
| `app/src/main/assets/index.html` | 220 行泰语 → 中文 | WebView 主界面（HTML 标签、toast 提示、数组常量）全部中文化 |
| `app/src/main/java/.../Tr.java` | 288 条对照表第二列 英→中 | 原生界面靠这张表翻译，改完原生菜单即中文 |
| 其余 20 个 `.java` | 136 处整句译文 + 223 处走 Tr 表 | toast、菜单标题/副标题、游戏 HUD、调试信息 |

源码注释本来就是英文，没动。

## 二、为什么有些泰语还留着

剩下的泰语全部是**功能性数据**，不是界面文字，改了会坏功能：

1. `Tr.java` 的 288 条 **泰语原文**——那是查表的 key，删了翻译就失效。
2. `NvVoice.java` 12 行——语音识别的泰语字符归一化表和唤醒词拆分（`"hey pocket"` 的泰语拼写变体）。
3. `NvKeyboard.java` 1 行——泰语输入法的键盘布局（4×4 字母表）。
4. `NativeVRActivity.java` 39 行——`has(n, "เปิดเกมผลไม้", ...)` 这类**语音命令匹配关键词**。识别器吐的是泰语词，改成中文反而匹配不上。

如果你不用泰语语音、想让这些也变中文：改 `NativeVRActivity.java` 里 `has(...)` 的参数即可，但中文语音指令得另做识别语言适配。

## 三、怎么看

```bat
cd /d D:\AI\phoenix-xr
gradle assembleDebug
```
产物 `app\build\outputs\apk\debug\app-debug.apk`（已验过 BUILD SUCCESSFUL，中文在 classes3.dex 里编码正确）。

⚠ 这个 APK 装上去手部追踪是不工作的：MediaPipe 模型、wasm、three.js 都不在仓库里，CI 里靠 `npm pack` + `curl` 现场拉。要完整跑，先手工补齐 `app/src/main/assets/mp/` 下的
`hand_landmarker.task`、`vision_bundle.mjs`、`wasm/`，以及 `lib/three.min.js`。

## 四、改中文的脚本

`tools/` 下留着生成脚本，以后想调整措辞可直接改脚本里的映射再跑（幂等，不会重复替换）：

- `zh_tr.py`——Tr.java 的 288 条对照表（按行号）
- `zh_html.py`——index.html 的替换表 `REPL{行号: [(泰语, 中文)]}`
- `zh_java2.py`——其余 java 的替换表 `R{(文件, 行号): [(泰语, 中文)]}`
- `zh_nva2.py`——NativeVRActivity 专用（Tr 表整串匹配 + 按行人工）
- `zh_scan.py`——扫全仓泰语残留，看还剩多少
- `zh_dump.py` / `zh_lit.py`——导出待翻译的泰语行 / 字符串字面量

跑法：`"D:\AI\dabai\venv\Scripts\python.exe" tools\zh_scan.py`

## 五、另外两处本地构建修复

仓库本身在本机编不过，做了两处最小改动：

- `settings.gradle`：`RepositoriesMode.FAIL_ON_PROJECT_REPOS` → `PREFER_PROJECT`（本机 `~/.gradle/init.gradle` 会注入阿里云仓库，与原锁定模式冲突）
- `app/build.gradle`：补 `dev.rikka.shizuku:api:13.1.5` + `provider:13.1.5`（原仓库靠 CI 用 sed 注入，源码里没有）

---

## 手势识别与性能改动

### 1. 模型文件打包进 APK（原来根本没有）
`app/src/main/assets/mp/` 现在有：`hand_landmarker.task`(7,819,105 B)、`vision_bundle.mjs`、`wasm/`（SIMD 与非 SIMD 各一份）。
原来的仓库里没有这个目录——它只在 CI 里下载。所以本机构建出来的 APK 没有模型，运行时只能回落到 jsdelivr / Google CDN：没网就没有手部追踪，冷启动还要先下 7.8MB。

### 2. 单手模型干日常活
`numHands:2` 的模型每一帧都要跑一次找手掌的慢步骤（原作者在 Worker 路径的注释里也写了这点）。现在主线程路径同样处理：单手模型常驻，每第 8 帧用双手模型探一次「有没有第二只手」，真看到两只手才切过去，1.2 秒内没第二只手就切回来。

### 3. 手势稳定性：新增设置「手势稳定」
- **关键点先平滑**：每帧 21 个关键点先过一遍 One-Euro，手势判据跑在平滑后的副本上（原来是单帧原始坐标，抖动直接进判据）。
- **连续帧确认**：捏合 / 握拳要连续 N 帧结论一致才翻转（快=1 / 标准=2 / 稳=3），原生的滞回区间保留。
- **捏合距离改 3D + 双测掌宽**：捏合比 = 拇指尖到食指尖的三维距离 / 掌宽；掌宽取「腕→中指尖根」与「食指根→小指根折算」的均值，手掌转动时读数不再漂。深度分量的权重是 0.6（代码里就那一个数字），只帮忙、不单独决定。

### 4. HUD 现在直接把判据摆出来
戴着手能看到类似 `捏合比 0.19(0.22-0.34) 弯指 3 确认 1/2 标准`：
- 捏合比接近阈值却没反应 → 调「捏合灵敏度」；
- 捏合比在阈值外跳来跳去、老是误触 → 调「手势稳定」；
- 弯指数到不了 4 → 握拳判不了，属于手离摄像头太远或太侧。

### 怎么验的（可复现）
```
node tools/gest_test.mjs        # 抽出真实的 smoothLm/processHand/OneEuro，喂合成关键点
gradle assembleDebug            # BUILD SUCCESSFUL
```
`gest_test.mjs` 的结论：张开 20 帧 0 误触；捏住 22 帧零抖动（第 4 帧确认）；松开只留 1 帧尾巴；半捏（落在滞回带里）0 触发；握拳 1 次翻转。捏合比新旧口径对比：张开 1.41→1.34、捏住 0.08→0.11、半捏 0.64→0.60 —— 同一量级，老的阈值设置仍然有效。

### 还没验的（缺真机）
`adb devices` 是空的，帧率和延迟上不了机。HUD 里的 `det Xms / Hz 实测` 是真机上唯一可信的数字，装上去先看这两项。

---

## 使用体验改动（v3.79）

### 1. 开机那堆滚动的数字：默认关掉了
`#hud` 原来在 `resize()` 里写死 `S.stereo ? 'none' : 'block'`，非分屏就常显，没有任何开关——这就是开机看到的一大堆数字。
现在新增 `P.hud`：`0=关（默认）/ 1=精简 / 2=完整`。完整版就是原来那堆全量调试信息，精简版只报 `FPS + 手有没有被看到 + 加载/报错`。
位置：设置 → 系统 → 屏幕调试信息。分屏 VR 下一律不显示。

### 2. 点击准确性
| 改动 | 原来 | 现在 |
|---|---|---|
| 默认选择方式 `P.sel` | 3 = 空中触摸（要把手指往前戳，手一动就打偏） | **0 = 捏合**（拇指食指碰一下，最好学） |
| 按钮命中容错 `HIT_SLOP` | 写死 8px | 可调 8 / **14** / 22px（设置 → 手与控制 → 按钮命中容错） |

老设置会一次性迁移：存档里 `v < 316` 的 `sel=3` 自动搬到 0（因为那是旧的出厂默认，不是用户自己选的）；`v=316` 之后用户自己选的 air touch 不再被改。`tools/prefs_test.mjs` 覆盖了这两种情况。

### 3. VR 盒子适配
- `IPDS` 瞳距从 3 档（58/63/68）扩到 **12 档 54~76mm 步进 2mm**，`SEPS` 左右画面间距从 6 档扩到 **13 档 0~24% 步进 2%**。
- 新增 **一键盒子适配**（设置 → VR Box）：瞳距 64mm、间距 10%、镜片补偿 中、视角 中、防晕 中、防抖 中。
- `loadPrefs` 里瞳距校验从 `IPDS.includes()` 改成范围 clamp——否则老值 0.063 不在新档位表里会被静默丢弃。

### 4. 使用指南
`openGuide()` 在 `index.html` 里生成一个可滚动的中文覆盖层（纯 DOM，不依赖 WebView/原生），八个章节：上手 / 点击 / 点不准怎么办 / 盒子晃眼 / 手丢失 / 调试数字是什么 / 设置速查 / 出问题。
入口两个：启动页「📖 使用指南（先看这个）」按钮，以及 设置 → 系统 → 使用指南。

### 验证
```
node --check（抽出的 module 脚本）      OK
node tools/guide_test.mjs              PASS  8 章节齐全，ul/ol/li/div/h2/b/code/p 全配对
node tools/prefs_test.mjs              PASS  6 条迁移/默认值用例
gradle assembleDebug                   BUILD SUCCESSFUL，APK 29.3MB
APK 内 assets/index.html               12 处新关键词全部命中
```
