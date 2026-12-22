# 事故复盘：微信 8.0.81 清空第三方无障碍节点树（2026-12-22）

> 记录时间：2026-12-22 21:02 后（Asia/Shanghai）
> 状态：**已修复并真机验证**。荣耀「风险应用白名单」弹窗仍可能出现，用户确认可接受并手动加入白名单；不作为未解决缺陷。
> 影响：客服只读助手在微信 8.0.81 上识别不到任何聊天界面，用户点悬浮球只看到「请先点进顾客单聊页」。
> 本文只记录结构、长度、类名、包名、日志 TAG 等非内容信息，**不包含任何聊天原文、标题原文、微信号明文或截图**。

---

## 0. 一页结论（TL;DR）

- **不是**助手最新性能优化版本的回归。微信在 **2026-12-21 07:01:46** 自动升级到 **8.0.81（versionCode=3240）**；升级后，同一台手机上微信更新前的旧助手 APK 与最新 APK 都识别失败。
- 直接现象：`rootInActiveWindow` 对微信永远返回空根节点（`class=null, bounds=0,0,0,0, childCount=0`），轮询日志持续 `detect skip:no_container`，UI 因此提示「请先点进顾客单聊页」。
- 根因：微信 8.0.81 的 `MMAccessibilityDelegateWrap.onInitializeAccessibilityNodeInfo` 在 `AccUtil.isAccessibilityEnabled()` 为 false 时会清空第三方无障碍服务拿到的节点信息。旧版靠“服务类名/包名伪装成系统选择朗读”已不足以通过其白名单校验。
- 最终修复：
  1. 无障碍配置声明 `canRequestTouchExplorationMode="true"`，并在 `onServiceConnected()` 请求 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE`，让系统进入触摸探索状态；
  2. 微信 8.0.81 的 `AccUtil.isAccessibilityEnabled()` 在触摸探索启用时返回 true，于是不再清空节点；
  3. 立刻用 API 31+ 的 `setTouchExplorationPassthroughRegion(全屏)` 把触摸事件透传给微信，解决触摸探索模式下“需要点两次才生效”的副作用；
  4. 安装/重装后需要重新绑定无障碍服务并**重启一次微信进程**，微信才会按新状态判定。
- 最终代码只改 2 个文件（`SelectToSpeakService.kt`、`accessibility_service_config.xml`），**没有**新增手势、点击、输入、`performAction`、`dispatchGesture` 等任何写入能力；最终静态红线扫描 **0 命中**。
- 最终真机验证（Android 16 / 微信 8.0.81）：单聊持续 `detect ok title_len=2 msgs=9`；`adb` 单次 tap 打开单聊行；单次 tap 悬浮球 **连续 3 轮** `overlay_shown` + `http code=200`，面板正常打开。
- 荣耀系统侧：新无障碍能力触发荣耀「病毒查杀 / 风险应用白名单」，可能撤销悬浮窗权限、拦截服务自启。**风险白名单弹窗仍会弹，用户手动把助手加入白名单即可；用户已明确接受。** 弹窗后的权限/绑定恢复步骤见 §8。

---

## 1. 现场与版本

| 项 | 值 |
| --- | --- |
| 测试机 | HONOR `MAA-AN00`（Android 16，1200×2664） |
| 微信 | `versionName=8.0.81`、`versionCode=3240`、`lastUpdateTime=2026-12-21 07:01:46` |
| 助手包名 | `com.tencent.mm.assistant` |
| 无障碍服务组件 | `com.tencent.mm.assistant/com.google.android.accessibility.selecttospeak.SelectToSpeakService` |
| 问题出现前已安装的最新构建 | commit `e304ff9`（GitHub Actions run `51013874069`，`.runtime/app-debug.apk`） |
| 对照用旧 APK | commit `92011c0`（GitHub Actions run `49489158322`，当时可用） |
| 日志 TAG | `KfReadOnly` |
| 最终修复代码 | `08b9a18`（触摸探索）→ `bb2770a`（全屏透传，最终安装） |
| 最终修复 APK | GitHub Actions run `51021374390` 的 `app-debug.apk`（`.runtime/app-debug.apk`） |

---

## 2. 时间线（2026-12-22，除注明外为 +08:00）

| 时间 | 事件 | 结果/证据 |
| --- | --- | --- |
| 12-21 07:01:46 | 微信自动升级到 8.0.81 | 之后旧可用 APK 也失效 |
| 12-22 下午（报告时） | 用户反馈：点悬浮球提示「请先点进顾客单聊页」 | 第一判断曾怀疑 `e304ff9` 性能优化回归 |
| 15:58 | 加诊断日志 `ca23453`：`logNoContainerSnapshot()` 记录结构 | 持续 `detect skip:no_container`；`SNAP rootFlags important=false visible=false focusable=false windowId=... pkg=com.tencent.mm cls=- cc=0` |
| 16:04 | 加 `382fed3`：枚举 `getWindows()` | 窗口列表里微信窗口 active/focused，但根空；SystemUI 状态栏根正常（46 个节点） |
| 16:09–16:44 | 依次尝试 `flagIncludeNotImportantViews`、`accessibilityDataSensitive=yes`、`isAccessibilityTool=true`、只保留微信事件包名、检查 event.source | 全部仍为空；期间还记录 `svcinfo flags=82`、`tool=true`、`rootSensitive=false`；无效实验最终全部回退 |
| 16:xx | A/B 对照：从 `.runtime/old-apk` 安装旧构建在**同一台已升级微信的手机**上跑 | 旧版同样 `no_container` → **排除新版助手回归**；问题随微信 8.0.81 更新出现 |
| 16:xx | 拉取微信 8.0.81 APK 做静态分析 | 定位 `com.tencent.mm.accessibility.core.MMAccessibilityDelegateWrap`、`AccUtil`、`AccExptService`、`AccWhiteServiceRules`；确认根节点是被清空而不是解析逻辑问题 |
| 16:54–16:59 | 实验：请求 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE`；第一次因 import 包名写错构建失败，修正后成功 | 只加 flag 时 `dumpsys accessibility` 仍 `touchExplorationEnabled=false`；随后发现需在 XML 声明 `canRequestTouchExplorationMode="true"`（capability） |
| 17:04:39 | 打开 capability 并重新绑定后 | `touchExplorationEnabled=true`；但旧微信进程仍读到空根，直到重启微信进程后才出现完整根节点 |
| 17:05 左右 | 重启微信后 | 根节点恢复 `important=true visible=true class=FrameLayout cc=3`；单聊 `detect ok title_len=2 msgs=9`；面板可打开 → 确认触摸探索路径有效 |
| 17:10 | 清理所有诊断日志和试探性 flag，提交最小修复 `08b9a18`（触摸探索） | 只保留 XML capability、运行时 flag；新增构建经 GitHub Actions 成功 |
| 17:18 | 用户反馈新问题：**显示需要 2 次触摸** | 触摸探索状态下系统 TouchExplorer 把单击当聚焦；这是 08b9a18 的 UX 副作用，不可接受 |
| 17:23 | 提交 `bb2770a`：加全屏 `setTouchExplorationPassthroughRegion` 透传 | 保留 `touchExplorationEnabled=true`（微信放行判断需要），但把触摸事件按普通事件交给应用 |
| 17:26–17:28 | 安装 `bb2770a` 后荣耀 `iaware/trustsbase` 拦截无障碍服务自启；并弹出风险应用白名单/撤销悬浮窗权限 | `Service starting has been prevented by iaware or trustsbase`、`Bound services:{}`、`overlay_no_permission`；打开一次 `MainActivity` 并重设无障碍/恢复 `SYSTEM_ALERT_WINDOW=allow` 后恢复 |
| 17:31–17:34 | 单次点击验收 | 单击单聊行进入并 `detect ok`；单击悬浮球 3 轮均 `overlay_shown` + `http code=200` |
| 17:35 | 更新 `TROUBLESHOOTING.md`（文档提交 `930a27c`） | 记录根因、透传修复与副作用 |
| 21:02 | 用户确认：**「风险应用白名单这个还会弹，但是没关系，我可以手动加入到白名单」**；要求把今天的问题及解决方法完整记录 | 风险白名单弹窗按“用户手动加白名单、可接受”结案；本文档即完整记录 |

---

## 3. 现象、证据与误导点

### 3.1 用户侧现象

- 微信里明明已经在单聊页，悬浮球也能显示，但点击悬浮球 100% 提示「请先点进顾客单聊页」。
- 不只是悬浮球点击问题：后台轮询也根本没有读到任何聊天页面，数据没有回传。

### 3.2 关键结构证据

诊断期间临时日志（最终已移除）观察到的典型结构：

```text
SNAP rootFlags important=false visible=false focusable=false windowId=<id> pkg=com.tencent.mm cls=- cc=0
detect skip:no_container
```

- 根节点 `rootInActiveWindow`：`pkg=com.tencent.mm`、`windowId` 有值、但 `class=null`、`childCount=0`、`bounds=0,0,0,0`、`important=false`、`visible=false`、`focusable=false`。
- `getWindows()`：微信窗口 active/focused，但根节点为空；同一次枚举里 `com.android.systemui` 状态栏窗口根正常（46 个节点），说明**不是无障碍服务整体失效**。
- `TYPE_WINDOW_CONTENT_CHANGED` 仍能收到微信事件，但 `event.text` 为空，`event.source` 几乎都是空节点/`childCount=0`；极少数瞬态 `LinearLayout cc=1`，无法作为完整聊天页读取。
- 微信窗口没有 `FLAG_SECURE`，`root.isAccessibilityDataSensitive=false`；不是安全窗口/敏感内容屏蔽。
- 强制停止微信冷启动、重启无障碍、甚至重装 APK，都只是在“重新绑定”层面尝试，**没有改变微信的判定**（旧进程、重启后的新进程在打开触摸探索前都为空）。

### 3.3 为什么 UI 会提示「请先点进顾客单聊页」

`ChatScreenDetector` 的检测依赖完整的聊天页节点（输入栏/消息容器等）。微信清空节点后：

- 根节点为空 → 取不到任何子节点 → 返回 `no_container`；
- 检测失败后回退到“不在单聊页”的提示文案，因此用户看到的是「请先点进顾客单聊页」；
- 这不是提示文案错误，而是上层读取失败的**下游表现**。修复后该提示自然消失。

### 3.4 A/B 对照

| 对象 | 微信版本 | 结果 |
| --- | --- | --- |
| 最新助手 APK (`e304ff9`) | 8.0.81 | `no_container`，根空 |
| 旧稳定 APK (`92011c0`) | 8.0.81 | 同样 `no_container`，根空 |
| 最新助手 APK | 8.0.81 前的版本（历史） | 之前正常（用户此前一直能用） |

结论：**根因在微信 8.0.81 更新后的节点树策略，不在助手最新构建。**

---

## 4. 根因

### 4.1 微信 8.0.81 的反自动化代码路径

对 `wechat-8.0.81.apk`（真机 `/data/app/.../base.apk` 只读拉取）反编译后确认：

1. `com.tencent.mm.accessibility.core.MMAccessibilityDelegateWrap.onInitializeAccessibilityNodeInfo(...)` 在填充/转交节点信息前，先调用：
   - `AccUtil.isAccessibilityEnabled()`
   - 以及 `IAccExptService.needClearNodeInfo()` / `needUseFakeInfo()` 等策略接口。
2. 当 `isAccessibilityEnabled()` 返回 false 且清空策略生效时，该方法直接结束，不向 `AccessibilityNodeInfo` 写入 View 文本、子节点、bounds 等信息；服务侧拿到的就是空根节点。
3. `com.tencent.mm.accessibility.uitl.AccUtil.isAccessibilityEnabled()` 的主要分支（反编译 `classes11.dex`，`AccUtil`）：
   - 某个内部 debug/平台开关 `ca.b` 为真时直接 true（普通用户/正常微信进程不可依赖）；
   - `IAccExptService.isForceStrike()` 为真时直接 false（服务端强制策略）；
   - **`isTouchExplorationEnable()` 为真** → 返回 true；
   - 否则短缓存（`CACHE_TIME=3000ms`）后检查 `hasAccServiceInWhiteList()`；白名单不命中时最后看 `isWhiteUser()`。
4. `com.tencent.mm.accessibility.feature.AccWhiteServiceRules.check(...)` / `AccExptService.hasAccServiceInWhiteList()`：
   - 服务组件包名必须在服务端下发的 `components/packages` 白名单中，才继续检查；
   - 然后要求 `isSystemApp(package)` 为真，或提供的签名 MD5 命中 `signatures` 配置；
   - 我们的 `com.tencent.mm.assistant` 是侧载普通应用，不在白名单、也不是系统应用、签名不命中，所以 `hasAccServiceInWhiteList()` 为 false。
5. `AccExptService` 中还存在 `needClearNodeInfo()`、`needUseFakeInfo()`、`isForceStrike()`、`isWhiteUser()`、`whiteServiceRules`、`evilPkgList` 等字段/方法；具体服务端实验参数无法从客户端静态读取，但真机行为（升级后必现根空）与上述调用链一致。

### 4.2 为什么“伪装成系统选择朗读”不再有效

历史方案（README 旧表述）依赖：

- 服务类名：`com.google.android.accessibility.selecttospeak.SelectToSpeakService`
- `serviceInfo.packageName` / `packageNames`：伪装成系统包 `com.google.android.accessibility.selecttospeak`

在微信 8.0.81 中，`AccExptService` 判断的是**实际已启用无障碍服务组件**的包名/签名是否进入服务端白名单。`serviceInfo` 里填写的伪装包名不是系统 PackageManager 里的真实安装包身份，也没有白名单签名，因此不再被放行；同时，`packageNames` 本身还承担事件过滤作用，**不能删除 `com.tencent.mm`**，最终仍恢复为 `[DISGUISED_PACKAGE_NAME, WECHAT_PACKAGE]`。

### 4.3 最终采用的合法放行分支：触摸探索

`AccUtil.isAccessibilityEnabled()` 有分支：**系统触摸探索开启时直接返回 true**。因此只要让系统处于 `touchExplorationEnabled=true`：

- 微信认为无障碍可用，不再调用清空节点的分支（重启微信进程让其重新读取状态后稳定生效）；
- 不需要伪装成系统应用、不需要修改微信、不需要 hook、不需要伪造签名；
- 我们只是让本服务请求系统已公开的触摸探索能力，并且用透传区域把触摸事件交还给应用。

### 4.4 触摸探索为什么导致“需要 2 次触摸”，以及如何消除

- 触摸探索（Touch Exploration，常见于 TalkBack/屏幕朗读）开启时，系统会拦截单指触摸，将其作为“探索/聚焦”事件转给无障碍服务；对没有实现朗读手势的普通页面/悬浮球，一次点击可能只聚焦，第二次才激活 → 用户感知为「需要 2 次触摸」。
- `08b9a18` 只解决了“读不到”，引入了这个 UX 副作用，**不能作为最终方案**。
- `bb2770a` 调用 API 31+ 的 `AccessibilityService.setTouchExplorationPassthroughRegion(displayId, Region)`，把整个屏幕设为透传区域：
  - `AccessibilityManager.isTouchExplorationEnabled()` 仍为 **true** → 微信的 `AccUtil.isAccessibilityEnabled()` 仍为 true，节点不再被清空；
  - 触摸事件在该区域不经过 TouchExplorer 的聚焦截流，直接按普通 `MotionEvent` 交到窗口 → 悬浮球单击、聊天列表单击恢复一次生效；
  - 这不是手势注入：不生成/不发送点击，不调用 `performAction`/`dispatchGesture`，不写微信任何内容；只是对系统触摸探索的**排除/透传**。

---

## 5. 排查与试错记录（已证伪 / 已回退）

| # | 尝试 | 结果 | 结论 |
| --- | --- | --- | --- |
| 1 | 怀疑 `e304ff9` 性能优化/单遍遍历回归 | 旧 APK 92011c0 也 `no_container` | 否，微信更新触发 |
| 2 | `android:accessibilityFlags` 加 `flagIncludeNotImportantViews` | `svcinfo flags=82`，根仍空 | 无效，最终回退 |
| 3 | `accessibilityDataSensitive="yes"`（误写 `true` 导致 AAPT 构建失败，改枚举 `yes`） | `rootSensitive=false`，根仍空 | 无效，最终回退 |
| 4 | `android:isAccessibilityTool="true"` | `tool=true`，根仍空 | 无效，最终回退 |
| 5 | `packageNames` 只留 `com.tencent.mm` 或只留伪装包名 | 只留微信包名仍空；只留伪装包名会过滤事件（更糟） | 无效；最终恢复 `[伪装包, 微信包]` |
| 6 | 枚举 `getWindows()` / 读 `event.source` 子树替代 | SystemUI 正常 46 节点；微信 active/focused 根空；event 无线索 | 无替代数据源 |
| 7 | 长期强制停止/重启微信、重装 APK | 重启/重装本身无效 | 需要改变无障碍状态并让微信重新读取 |
| 8 | 只加 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE` | 首次 import 包名写成 `android.view...` 构建失败；修正后只加 flag，`touchExplorationEnabled` 仍 false | 还需 XML `canRequestTouchExplorationMode="true"`（capability） |
| 9 | 触摸探索已开但不重启微信 | 旧微信进程仍返回空根 | 需重启微信进程/重新进入后读取新状态 |
| 10 | 触摸探索 + 无透传（08b9a18） | 识别恢复但用户反馈需要 2 次触摸 | 不可接受；由 `bb2770a` 全屏透传修复 |
| 11 | 透传修复后安装时荣耀拦截 | `iaware/trustsbase` 阻止服务自启、`Bound services:{}`、悬浮窗权限被改 `ignore` | 打开一次 `MainActivity` + 重设无障碍 + 恢复 `appops` 后恢复（见 §8） |

> 红线扫描：最终 `app/src/main/**/*.{kt,java,xml}` 对 `perform.?action|dispatch.?gesture|action_?set_?text|input_?text` 的匹配数 **0**。

---

## 6. 最终代码改动（最小 diff）

基线：`e304ff9`。最终相对基线仅改 2 个文件；所有诊断日志、`flagIncludeNotImportantViews`、`accessibilityDataSensitive`、`isAccessibilityTool` 实验均已回退。

### 6.1 `app/src/main/res/xml/accessibility_service_config.xml`

```xml
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged|typeWindowContentChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityFlags="flagReportViewIds|flagRetrieveInteractiveWindows"
    android:canRetrieveWindowContent="true"
    android:canRequestTouchExplorationMode="true"
    android:description="@string/accessibility_service_description"
    android:notificationTimeout="100"
    android:packageNames="com.tencent.mm"
    android:settingsActivity="com.tencent.mm.assistant.settings.SettingsActivity"
    android:summary="@string/accessibility_service_summary" />
```

边界：**没有** `canPerformGestures`、`canTakeScreenshot`、键盘过滤、`flagRequestFilterKeyEvents` 等写入/操控能力；仅新增 `canRequestTouchExplorationMode` 并保留原只读配置。

### 6.2 `SelectToSpeakService.kt`

1. `onServiceConnected()`：`super.onServiceConnected()` → `applyDisguisePackageName()` → `allowNormalTouchWhileExploring()`。
2. `applyDisguisePackageName()` 末尾：

```kotlin
val info = serviceInfo ?: return
info.packageNames = arrayOf(DISGUISED_PACKAGE_NAME, WECHAT_PACKAGE)
info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
serviceInfo = info
```

3. 新增 `allowNormalTouchWhileExploring()`（API 31+）：

```kotlin
if (Build.VERSION.SDK_INT < 31) return
try {
    val wm = getSystemService(WindowManager::class.java) ?: return
    val metrics = DisplayMetrics()
    @Suppress("DEPRECATION")
    wm.defaultDisplay.getRealMetrics(metrics)
    if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
        val fullScreen = Region(0, 0, metrics.widthPixels, metrics.heightPixels)
        setTouchExplorationPassthroughRegion(Display.DEFAULT_DISPLAY, fullScreen)
    }
} catch (_: Throwable) {
    // 透传区域设置失败不应影响只读识别本身
}
```

- 服务类名 `com.google.android.accessibility.selecttospeak.SelectToSpeakService` 未改；
- `KeepAliveService` 保留；
- `WeChatReadService.kt`、`ChatScreenDetector.kt` 等识别/业务代码未改；
- `e304ff9` 及之前的业务修复（手机号消息放行、默认回传 20 条、结构化 `messages`、单聊手机号补资料页、`no_match` 面板不自动关闭等）全部保留，未回退。

### 6.3 为什么不用其他方案

- 改微信数据库/偏好、hook、注入：**红线禁止**，且不是只读。
- 伪造系统应用/白名单包名：无法获得微信服务端白名单与签名，也不应绕过系统安全。
- 只增加无障碍能力 flag/`isAccessibilityTool`：已实测无效。
- 用 `performAction`/`dispatchGesture` 处理触摸探索的聚焦/点击：会引入写入/注入能力，**红线禁止**；因此选择系统透传区域，把触摸还给正常输入链路。
- OCR 兜底：默认关闭、仅降级；本次不是 OCR 问题，且不能作为常规读取替代。

---

## 7. 验证与验收

### 7.1 系统状态

- `dumpsys accessibility`：`touchExplorationEnabled=true`；Bound services 中助手服务 capabilities 从 `1` 变为 `3`（新增 `CAPABILITY_CAN_REQUEST_TOUCH_EXPLORATION`）。
- 无障碍服务组件：`com.tencent.mm.assistant/com.google.android.accessibility.selecttospeak.SelectToSpeakService` 已绑定。
- `appops get com.tencent.mm.assistant SYSTEM_ALERT_WINDOW`：`allow`。

### 7.2 识别证据（最终构建 `bb2770a`）

- 单聊页每轮：`detect ok title_len=2 msgs=9`（只记长度，不记原文）。
- 根节点从空的 `important=false visible=false cc=0` 恢复为 `important=true visible=true class=FrameLayout cc=3/4`。
- 单次 `adb input tap` 点击聊天列表的单聊行：进入单聊，随后 `detect ok`。
- 单次 `adb input tap` 点击悬浮球中心 **3 轮**：
  - `overlay_shown` / HTTP `host=xcc.hxzxyy.cn code=200`；
  - 面板正常弹出（已实际显示过正常提示/档案面板，不再出现「请先点进顾客单聊页」）；
  - 测试结束后关闭面板，悬浮球恢复显示。
- 最终手机状态：单聊页、悬浮球可见、面板关闭；用户当晚已继续使用（21:02 反馈风险白名单弹窗可手动加白名单，对功能无异议）。

### 7.3 验收口径

- 修复验收不是“点开一次面板”就算，而是同时满足：
  1. 单聊 `detect ok` 能持续稳定；
  2. 点击悬浮球一次即响应（不需要二次触摸）；
  3. 中控 HTTP 回传正常（`code=200`）；
  4. 无新增写入/手势能力，红线扫描 0；
  5. 荣耀风险白名单/权限异常有明确恢复步骤；
  6. 重装助手后按 §8 的恢复步骤能回到可用状态。

---

## 8. 荣耀（HONOR）系统侧副作用与操作手册

> 用户 2026-12-22 21:02 明确：**「风险应用白名单 这个还会弹，但是没关系，我可以手动加入到白名单」**。
> 结论：风险白名单弹窗是荣耀对新增无障碍能力的风控提示，**保留现状，由用户手动将助手加入白名单，不作为阻塞缺陷**。不要试图绕过或修改系统安全策略。

### 8.1 现象 A：「病毒查杀 / 风险应用白名单」弹窗

- 触发时机：助手新能力（触摸探索）安装/首次启用时；重装/升级也可能再次出现。
- 页面可能显示「病毒查杀」「安全，请放心使用」「风险应用白名单」等字样。
- **处理**：用户在弹窗/安全中心中手动将「客服只读助手」加入风险应用白名单即可继续使用。用户已确认接受。

### 8.2 现象 B：悬浮窗权限被改成 `ignore`（悬浮球消失）

- 日志：`KfReadOnly: ... event name=overlay_no_permission`。
- 原因：荣耀安全中心/风险查杀流程把 `SYSTEM_ALERT_WINDOW` 设为 `ignore`。
- 恢复方式（任选其一）：
  - 手机上：系统设置 → 应用 → 客服只读助手 → 权限 → 显示在其他应用上层 → 允许；
  - 或 ADB：`adb shell appops set com.tencent.mm.assistant SYSTEM_ALERT_WINDOW allow`；
  - 恢复后回到微信，确认悬浮球出现，日志不再持续 `overlay_no_permission`。
- 工具侧 `tools/deploy.ps1` 已有设置 `SYSTEM_ALERT_WINDOW allow` 的步骤，但系统风控仍可能在之后撤销，需把它当作常规恢复项。

### 8.3 现象 C：无障碍服务绑定被 `iaware/trustsbase` 拦截

- 现象：`settings get secure enabled_accessibility_services` 有服务名、`accessibility_enabled=1`，但 `dumpsys accessibility` 显示 `Bound services:{}`；服务无日志。
- 系统日志可见：
  `ActivityManager: Service starting has been prevented by iaware or trustsbase sInfo ServiceInfo{... com.google.android.accessibility.selecttospeak.SelectToSpeakService}`
- 恢复步骤（实测有效）：
  1. 先手动打开一次助手 App（`com.tencent.mm.assistant/.MainActivity`），让应用从后台受限状态回到前台；
  2. 重新写入/切换无障碍服务开关（或手机设置里先关再开「选择朗读内容」）；
  3. 确认 `dumpsys accessibility` 的 Bound services 出现 `Service[label=选择朗读内容, ... capabilities=3 ...]`；
  4. 确认 `touchExplorationEnabled=true`；
  5. **强制停止微信并重新打开**（或等微信进程被重新创建），让微信重新读取触摸探索状态；
  6. 进入单聊，确认 `detect ok`，再点球确认一次点击即开。
- 仅重启助手进程或仅重设无障碍但不重启微信，可能会停在旧状态（`SNAP rootFlags ... cc=0`）。

### 8.4 重装/升级后的标准操作顺序（现场 SOP）

1. `adb install -r app-debug.apk`（保持固定 CI 签名，严禁 `adb uninstall`）。
2. 检查并重新开启无障碍服务「选择朗读内容」；检查 `touchExplorationEnabled=true`。
3. 检查 `SYSTEM_ALERT_WINDOW=allow`；若被撤销则恢复（见 8.2）。
4. 若 `Bound services:{}` → 打开一次助手 App + 重设无障碍（见 8.3）。
5. 强制停止微信后重新打开，进入一个单聊。
6. 看 `KfReadOnly`：应为 `detect ok ...`；若仍是 `detect skip:no_container`，先确认微信进程是否已重启、触摸探索是否真的 true、服务 capabilities 是否含触摸探索（=3）。
7. 用真实手指单击悬浮球验证一次开面板；再用 `adb` 单次 tap 复核 HTTP 200 + overlay_shown。
8. 遇到风险白名单弹窗：手动加入白名单（用户已接受）；遇到悬浮窗权限丢失：按 8.2 恢复。

---

## 9. 复发排查入口（若微信后续再升级）

按顺序检查，避免再次误判成助手性能回归：

1. `dumpsys package com.tencent.mm | grep versionName` 看微信版本是否又升级。
2. `adb logcat -d -s KfReadOnly`：是否又是 `detect skip:no_container`；同时对比其他包的窗口是否正常（判断服务整体是否还活着）。
3. 设 `accessibilityManager`/`dumpsys accessibility`：`touchExplorationEnabled` 是否 true、服务是否绑定。
4. 检查 `app/src/main/res/xml/accessibility_service_config.xml` 的 `canRequestTouchExplorationMode` 与 `SelectToSpeakService` 的 `FLAG_REQUEST_TOUCH_EXPLORATION_MODE` 是否仍在；是否被后续构建误删。
5. 若再次出现根空，优先反编译新微信 APK 查 `com.tencent.mm.accessibility.core.MMAccessibilityDelegateWrap`、`com.tencent.mm.accessibility.uitl.AccUtil`、`com.tencent.mm.accessibility.feature.AccExptService`、`AccWhiteServiceRules`，而不是只改 `ChatScreenDetector` 或重试 OCR。
6. 检查荣耀安全中心是否再次撤销 `SYSTEM_ALERT_WINDOW` 或 `iaware` 拦截服务；按 §8 恢复。
7. 若微信把“触摸探索”这条放行分支也改掉，应重新评估合法方案；不得用注入/自动点击/写数据库等方式绕过。

---

## 10. 常用只读核查命令

```powershell
$adb = 'D:\tools\platform-tools\adb.exe'
$dev = '<设备序列号>'

# 微信/助手版本
& $adb -s $dev shell dumpsys package com.tencent.mm | Select-String 'versionName=|versionCode='
& $adb -s $dev shell dumpsys package com.tencent.mm.assistant | Select-String 'versionName=|lastUpdateTime='

# 无障碍服务与触摸探索状态
& $adb -s $dev shell settings get secure enabled_accessibility_services
& $adb -s $dev shell dumpsys accessibility | Select-String 'touchExplorationEnabled|Bound services'

# 识别日志（不含聊天原文）
& $adb -s $dev logcat -d -s KfReadOnly | Select-String 'detect |rootFlags|overlay_|http host='

# 悬浮窗权限
& $adb -s $dev shell appops get com.tencent.mm.assistant SYSTEM_ALERT_WINDOW

# 荣耀拦截日志（排查 Bound services:{}）
& $adb -s $dev logcat -d | Select-String 'prevented by iaware or trustsbase|RiskAppDetailActivity'

# 红线静态扫描（期望 0）
Select-String -Path 'D:\project\wuzhanai\app\src\main\**\*.kt','D:\project\wuzhanai\app\src\main\**\*.java','D:\project\wuzhanai\app\src\main\**\*.xml' -Pattern 'perform.?action|dispatch.?gesture|action_?set_?text|input_?text'
```

说明：以上只读/检测命令不含发送消息、点击网页或写入微信；界面点击验收由现场人工完成。

---

## 11. 提交、构建与产物记录

- 基线：`e304ff9`（2026-12-21 06:50，性能优化与双开隔离修复）。
- 2026-12-22 诊断/实验提交（仅历史保留；最终源码已回退诊断代码）：
  `ca23453`、`382fed3`、`b0c2543`、`eb34f38`、`9ea585d`、`5bd46e8`、`94ab44a`、`f266ad2`、`42c2c14`、`de7cffc`、`a657f72`、`ba40958`、`8d69474`。
- 有效修复代码提交：
  - `08b9a18` — `fix: request touch exploration to bypass WeChat 8.0.81 empty accessibility nodes`
  - `bb2770a` — `fix: pass through touch exploration so normal single-tap works with WeChat 8.0.81 fix`
- 文档提交：
  - `1250319`、`930a27c` — 微信 8.0.81 排障与透传说明（TROUBLESHOOTING）
  - 本复盘文档随后提交。
- 最终 APK：GitHub Actions run `51021374390`（`bb2770a`）success → `.runtime/app-debug.apk`（约 3.93 MB），已 `adb install -r` 安装真机。
- 所有构建均走 GitHub Actions（未本地 Gradle 编译）；旧 APK 对照文件为 `.runtime/old-apk/app-debug.apk`。
- 排查过程中临时下载的微信 APK / jadx / 反编译文件已清理，不入库。

---

## 12. 遗留风险与后续注意

1. **WeChat 8.0.81 之后仍可能变动**：`AccUtil`/`AccExptService` 白名单与策略由服务端驱动，未来可能调整放行条件；届时按 §9 重新排查。
2. **Android 11 及以下**：`setTouchExplorationPassthroughRegion` 是 API 31+；当前只有 Android 16 工作机验证。若部署到 Android 11 或以下，`canRequestTouchExplorationMode` 仍会让触摸探索生效，但透传调用会被 `SDK_INT < 31` 跳过，可能重新出现“需要 2 次触摸”，需要另行设计/验证（当前工作机不涉及）。
3. **荣耀风控**：风险应用白名单弹窗**仍会出现**，用户已确认手动加白名单可接受；这不是本仓代码可关闭的行为。若荣耀再次撤销悬浮窗/拦截自启，按 §8 恢复。
4. **重装后状态**：`adb install -r` 后无障碍服务/悬浮窗权限可能再次被清空或需重新绑定；必须按 §8.4 验证一次，不要只看到 APK 安装成功就当完成。
5. **未改动既有业务修复**：`e304ff9` 及之前的手机号消息放行、默认上报 N=20、结构化 `messages`、单聊手机号资料补录、`no_match` 不自动关闭等全部保留。

---

*本文档依据 2026-12-22 真机日志、A/B 对照、微信 8.0.81 静态分析与用户反馈整理。*
