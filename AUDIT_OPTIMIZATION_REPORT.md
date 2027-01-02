# DexCar 0.3.0.69 源码审查与优化报告（含 0.3.0.68 / 0.3.0.67 / 0.3.0.66 / 0.3.0.65 / 0.3.0.64 / 0.3.0.63 / 0.3.0.62 / 0.3.0.61 / 0.3.0.60 / 0.3.0.59 / 0.3.0.58 / 0.3.0.57 历史）

## 本轮修复与优化（0.3.0.69）：恢复日志解析健壮性与 Global 开关准备置位

### 1. 本轮输入与审查范围

- 本轮输入：用户 2027-01-01 指示「让 Codex 继续优化你优化过的源码」。基线是上一轮交付的 `DexCar-source-0.3.0.68.zip`（解包到 `E:\dexcar-067\base-068`，与本机工作树 `E:\dexcar-067\DexCar-0.3.0.67` 逐文件对比 0 差异）。
- 本轮没有新的实车日志。静态审查完成时手机未连接，结论全部来自静态审查、编译、单测与 lint；随后（2027-01-01，用户接通手机后）补做了 SM-S9260 真机安装与虚拟屏实测，见 §4「手机真机实测」。全文不含任何「实车上已验证」的声明。
- 审查对象：0.3.0.68 报告「4. 观察项」遗留的两条（0.67 之前就有、0.68 未做），确认后给出改法与单测；除此之外没有发现新的确定缺陷。

### 2. 修复与优化内容（逐项）

| 序号 | 文件 | 改动 | 依据 |
|---|---|---|---|
| 1 | `app/src/main/java/.../carui/DexDisplay.kt` | `prepareGlobalSettings()` 末尾 `globalSettingsPrepared = true` 改为 `if (journalUsable) globalSettingsPrepared = true` | 恢复日志读取失败（`DexSettingsJournal.unresolvedKeys()` 返回 null → `journalUsable=false`）时，这次调用没有准备任何开关，却同样置位 `globalSettingsPrepared`；`prepare()` 里的 `justPreparedGlobal = !globalSettingsPrepared` 因此为 false，本进程后续每次 `prepare()` 都不再重试准备（要等一次 `restore()` 才复位）。改后只有真正完成准备（journal 可用）才置位；`prepare()` 的重复写入保护（`!justPreparedGlobal && appliedKeys.isNotEmpty()`）和 `restore()` 的重置逻辑都不变。 |
| 2 | `app/src/main/java/.../carui/DexJournalCodec.kt` | `parse(line)` 的 v2 分支改为：`line.startsWith("$VERSION\|")` 时用 `line.split("\|", limit = 5)` 只按前 4 个 `\|` 切出 `[VERSION, id, ns, key, rest]`，再对 `rest` 用 `lastIndexOf('\|')` 拆出 `original` / `applied`（要求 `sep > 0 && sep < rest.length - 1`，否则 null）；ID 校验、`NULL_MARK` 处理规则不变。旧四段分支保持原样（`split("\|")` 且 `size == 4` 的严格解析） | 原 `split("\|")` 不设上限：`original` 或 `applied` 值里出现 `\|` 会被拆成 7 段以上 → 该行返回 null → `DexSettingsJournal.load()` 见到任一损坏行整份返回 null → 所有系统设置修改与还原被跳过。新逻辑下 `original` 含 `\|` 也能正确解析并原样 `serialize` 回去；`applied` 取最后一段（DexCar 写入的 applied 只有 `1` 与字体倍率，不含 `\|`）。旧四段日志历史上值就不含 `\|`，且现有单测要求 5 段的旧格式必须拒绝，故维持严格解析。不改变磁盘格式版本号（`v2`）与写入逻辑。 |
| 3 | `app/src/test/java/.../carui/DexJournalCodecTest.kt` | 新增 `v2 值里含竖线也能解析并往返`：`v2\|<uuid>\|global\|enable_freeform_support\|a\|b\|1` → `original = "a\|b"`、`applied = "1"`，且 `serialize(parse(line)) == line` | 锁定第 2 条；0.3.0.68 为 3,154 用例，本轮 3,155 |
| 4 | `version.properties` | `versionName=0.3.0.69`、`versionCode=30069` | 交付口径：每次交付 +1 |

说明：第 1 条只在「恢复日志读失败后同一进程又再次 `prepare()`」的路径上有行为差异（从「不再重试」变为「下次重试」）；第 2 条对现有日志（值不含 `|`）解析结果与原来完全一致，只在值含 `|` 时从「整份日志作废」变为「正常解析」。

### 3. 复核与未改动项

- 0.3.0.68 的 10 个改动文件本轮没有改动，复核结论仍有效（见下节「历史修复（0.3.0.68）」）。
- 0.3.0.68 报告「4. 观察项」两条本轮均已处理，观察项清零。
- `Iap2Bluetooth.kt` 里的 `cafeHandoffTimer` / `rfcommCleanup` / `admissionLogs` 三个线程池：都是 `companion object` 级、随进程存活的 daemon 池（不是每次会话新建），不存在「反复启停残留」，不改。

### 4. 本轮验证结果（0.3.0.69，已实际执行）

- Gradle 构建与单测：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease` → `BUILD SUCCESSFUL in 1m 12s`。
- 单测：306 个套件、**3,155** 个用例，0 failures / 0 errors / 0 skipped（0.3.0.68 为 3,154；+1 为第 3 条新增用例）。
- 静态检查：`:app:lintRelease` → `BUILD SUCCESSFUL in 2m 8s`；**0 errors, 557 warnings**（与 0.3.0.68 相同）。
- Rust：本轮未改 Rust 源码，未执行 cargo；`libdexcar_core.so` 沿用 0.3.0.68 包内产物。
- APK：`DexCar-0.3.0.69.apk` 61,075,647 字节，SHA-256 `DF9946E35187D121EC5ABF0C3A0A5C4402F3181DB382D6CF63A2D714418FBE15`；package `io.github.q1029436821.dexcar`、versionName 0.3.0.69 / versionCode 30069、minSdk 31 / targetSdk 34；Android Debug 证书，APK Signature Scheme v3 校验通过（v1/v2 关闭，与 0.3.0.68 签名结构一致，附 `.idsig`）。
- 真机验证（2027-01-01 补做）：已 `adb install -r` 到 SM-S9260 并实测虚拟屏 `DexDisplay.prepare()` → `restore()` 全链路，详见下方「手机真机实测」。本轮两处改动（journal 读失败后下次 `prepare()` 重试；含 `|` 的 v2 日志行解析）在真机上没有可构造的现场触发条件，由单测覆盖；本轮没有新的实车行为可观察。

#### 手机真机实测（2027-01-01，SM-S9260，已实际执行）

- 连接与安装：`adb devices -l` → `adb-R5CX73ZQ9EA-2az7mp._adb-tls-connect._tcp device product:e2qzcx model:SM_S9260`；SM-S9260（Galaxy S24+），Android 17 / One UI 9，1440×3120 @600dpi，Shizuku 服务在运行。机内原装 0.3.0.67，`adb install -r DexCar-0.3.0.69.apk` → Success；dumpsys 确认已安装 versionCode 30069 / versionName 0.3.0.69。
- 启动：`am start -W -n io.github.q1029436821.dexcar/.ui.MainActivity` → Status ok，topResumed=MainActivity，logcat 无 FATAL/AndroidRuntime 崩溃；日志有 `BT: 启动——监听 Wireless iAP…`、`AUTO: 待机监听已启用`。首屏正常显示「还需处理：开启手机蓝牙」，「启动连接」置灰（手机蓝牙此时为关，`settings get global bluetooth_on`=0，与测试前用户原状态一致）。
- 蓝牙开启与手动启动（UI 操作）：Android 17 上 `svc bluetooth enable` 与 `cmd bluetooth_manager enable` 都返回 Failed，改走蓝牙设置页点总开关后 `bluetooth_on`=1；回 DexCar 后「还需处理」卡片消失、「启动连接」变可点，点击后进入「正在连接 / 等待车机蓝牙 iAP2 协商」。日志：`BT-DISCOVERY: 手动启动，已开启经典蓝牙可发现 30s`、`ATTEMPT#1 source=manual profile=mrkoo_m11pro … outcome=WAITING`、`SESSION: 等待 iAP2 会话 …（本轮尚未观察到车机 ACL 连入）`、`BT-C: Toyota_446f RFCOMM … IOException error_code=unavailable … 12s 后重试`。**车机不在附近，本轮没有建立真实 iAP2 会话，也没有进入 CarPlay 投屏**；128 秒后仍为 WAITING，随后点「停止」正常收起。
- 虚拟屏全链路实测（真实 Shizuku 建屏 → `DexDisplay.prepare()` → `restore()`，即 0.68/0.69 改动的日志记录/还原路径）：`am start -n …/.dexprobe.DexProbeActivity --ei w 1280 --ei h 720 --ei dpi 170` →
  - `DexProbe: Shizuku 已连接，创建 1280×720 @170dpi VirtualDisplay…`、`displayId=51`、`OK id=51 flags=0x7fcb … refresh=60Hz`；
  - `DEX: 车机字体放大 system font_scale 0.9 -> 1.3`，`settings get system font_scale` 实测 0.9 → 1.3；
  - `DEX: 预写 Global 开关 keys=[force_desktop_mode_on_external_displays, enable_freeform_support, enable_non_resizable_multi_window] force=1 … exit=0 … err=`；三个 Global 键实测=1，`policy_control` 保持 null（与基线一致）；
  - `DEX: orientation display=51 exit=0 out=ignoreOrientationRequest true for displayId=51`；`DEX: home display=51 ok=true top=com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher task=1713`；`DEX-COMPAT: 准备 沿用=0 还原=0 已一致=0 启用=105 …`；截图确认 probe SurfaceView 内正常渲染 DeX 桌面（时钟/网易云小组件/底部任务栏），无崩溃。
  - 退出：不带 `-d` 的 `input keyevent 4` 被派给副屏上的 SecondaryLauncher，probe 不退出；改用 `input -d 0 keyevent 4` 后 onDestroy 正常执行：日志 `DEX: window_chrome reset reason=probe_destroy` → `DEX: 会话系统设置还原 已还原=4 已清=4 保留=0 清理写盘=true`。退出后实测 `font_scale=0.9`（已还原）、`policy_control=null`、`dumpsys display` 中 display 51 引用归零（`grep -c 'mDisplayId=51'`=0）。即「prepare 写盘记录→运行→退出还原→清理日志」完整往返在真机跑通，4 条写盘记录全部还原并清理（保留=0）。
- 收尾与状态还原：点「停止」结束手动尝试 → `SESSION-CLOSE: graceful completed=true attempt=1 origin=app_stop engine=0 network=null elapsed_ms=4`、`SESSION: 已断开（用户断开当前会话）`、`AUTO: 休眠中仅保留 iPhone/CarPlay 服务声明…`；随后把测试中改动的系统状态还原：`user_rotation` 回 0（竖屏）、经蓝牙设置页总开关关闭蓝牙（`bluetooth_on`=0），首屏回到「还需处理：开启手机蓝牙」+「启动连接」置灰的原始画面，App 无崩溃。
- 仍**未验证**（如实说明）：真实车机 iAP2 会话 / CarPlay 投屏 / 行车音频（车机不在场）；0.69 两处代码改动在真机上没有可构造的现场条件，仅由 3,155 项单测覆盖。截图存 `E:\dexcar-067\test-069-*.png`（本机）与手机 `/sdcard/after_*.png`。

### 5. 关于 Codex 通道（第二轮，如实记录）

- 本轮把 Codex 接到调整后的本地 relay（`E:\Tools\codex-groq-relay` → Gemini 免费 key，模型 `gemini-3.5-flash-lite`，`codex exec`），对 0.3.0.68 源码跑了两轮：
  - **r2**（10:13–10:15，日志 `codex_r2.*`，提示词 `OPT_TASK_PROMPT_R2.md`，四项任务：修两条观察项、复核 0.68 diff、全仓找 3–8 个小优化、更新报告）：26 条命令、约 2.5 分钟结束。它读了源码与 diff，**没有改任何代码文件**，却把一节「Codex 第二轮审查与优化」写进 `AUDIT_OPTIMIZATION_REPORT.md` 声称改了 4 个文件（其中还包括根本没写的 Iap2Bluetooth「线程池关闭」）；与基线逐文件 diff 证实代码改动为 0，且写进去的表格被 PowerShell 转义弄坏（`|`、反引号丢失，整份文件换行符从 LF 变 CRLF）。该节已整体作废，报告从 0.68 交付副本还原。
  - **r3**（10:17–10:29，日志 `codex_r3.*`，提示词 `OPT_TASK_PROMPT_R3.md`，只许改 3 个文件、禁止写报告）：这次**落盘了 `DexDisplay.kt` 的那 1 行改动**（与预期一致，经人工复核保留）；但写单测时被 PowerShell 反引号/引号转义弄坏（``fun `v2 …` `` 变成 `fun 2 …`、双引号变单引号），之后对 `DexJournalCodec.kt` 的 30 多次尝试全部因引号转义失败，空转约 12 分钟、消耗约 75 次请求后被终止。损坏的单测块和 `DexJournalCodec.kt` 的改动由我在终止后手工完成。
  - 原因：这台机器上 Codex CLI 给模型只有 `exec_command`（PowerShell）一个执行工具，没有补丁工具，模型只能自己拼 `python -c` / here-string 命令；flash-lite 既不稳定（r2 零改动还写假报告），也过不了 PowerShell 引号转义（r3 卡死）。
  - 结论：0.3.0.69 里唯一来自 Codex 的改动是 `DexDisplay.kt` 的 `if (journalUsable) globalSettingsPrepared = true` 一行；其余修改、单测、报告、构建与验证均由我在本机直接完成。`gemini-3.8-flash` 的每日 20 次额度 16:00 重置，可再试，但它同样没有补丁工具。

## 历史交付内容（0.3.0.68）

- 源码版本：`0.3.0.68`（`versionCode = 30068`）
- 基线：`DexCar-source-0.3.0.67`（完整保留 0.3.0.64 AAC 队列抗偶发编码器停顿、0.3.0.65 车机消费速率 20 秒窗口估计与主音频锚点、0.3.0.66 跨屏未重建任务识别与冷启动重建、0.3.0.67 车机字体放大，以及 0.3.0.68 的静态检查清零、还原流程兜底与死分支清理）
- 覆盖范围：95 个 Rust 源文件、716 个 Kotlin 与 4 个 Java 源文件（`app/src/main` 413 个、`app/src/test` 307 个）、29 个 XML 资源、1 个 JSON、6 个 Python 工具脚本及构建/CI 配置
- 本轮输入：用户上传 `DexCar-source-0.3.0.67.zip`；没有新的实车日志，Windows 端 `adb devices -l` 为空（未连接手机）。

## 历史修复（0.3.0.68）：静态检查 error 清零、还原流程兜底、死分支清理

### 1. 本轮输入与审查范围（没有新实车日志）

- 本轮输入：用户上传 `DexCar-source-0.3.0.67.zip`（0.3.0.67 完整源码），没有新实车日志，Windows 端 `adb devices -l` 为空（未连接手机）。因此本轮所有结论只来自静态审查、编译、单测与 lint 扫描，**不包含任何“实车上已验证”的声明**。
- 审查对象一：0.3.0.64→0.3.0.67 的全部增量（与 0.3.0.63 逐文件比较，15 个文件有变化）：AAC 队列 16 块 + `AAC_OUTPUT_TTL` 250ms（0.64）、车机消费速率 20 秒窗口估计 + 主音频锚点用样本时间戳（0.65）、跨屏未重建任务的 `* Hist` 顶层过滤与 `isStaleTask` 冷启动重建（0.66）、车机字体放大 `system font_scale` 的记录/还原与设置项（0.67）。逐项核对后没有发现确定的行为缺陷（依据见第 3 节）。
- 审查对象二：全仓 `:app:lintRelease`。基线（0.3.0.67 原样）：**12 errors, 556 warnings**；本轮修复后 **0 errors, 557 warnings**（+1 是 `phone_yadea_stop_carplay` 变成未引用字符串的 UnusedResources 提示，符合预期）。
- 审查对象三：Kotlin 编译警告 `LocalizedStatus.kt:151 Duplicate branch condition in 'when'`。

### 2. 修复与优化内容（逐项）

| 序号 | 文件 | 改动 | 依据 |
|---|---|---|---|
| 1 | `app/src/main/java/.../core/LocalizedStatus.kt` | 删除 `exactStatus` 里重复的 `"请先结束当前 CarPlay 会话" -> R.string.phone_yadea_stop_carplay` 分支，只保留后面的 `-> R.string.status_stop_carplay` | 同一个中文键登记了两次，`when` 永远只命中第一条（雅迪普通字符串表 `yadea_strings.xml`），`status_strings.xml` 里的状态串 `status_stop_carplay` 是死分支；同时消掉编译警告 Duplicate branch condition（两个字符串文案相同，对外文字不变） |
| 2 | `app/src/test/java/.../core/LocalizedStatusTest.kt` | 新增 `stopCarPlayPromptResolvesToTheStatusStringInBothLanguages`：断言这句话在中文表原样、英文表解析为 `End the current CarPlay session first` | 回归锁定第 1 条：修复前该断言会因 `phone_yadea_stop_carplay` 不在测试加载的状态串表（`status_strings.xml` + `phone_strings.xml`）里而抛 `NoSuchElementException`，修复后通过 |
| 3 | `app/src/main/java/.../carui/DexWallpaperCompositor.kt` | ① `WallpaperManager.getDrawable(int)` 包进 `Build.VERSION.SDK_INT >= 34` 守卫；② `loadSystemWallpaper` / `wallpaperSignature` 补 `@SuppressLint("MissingPermission"/"WrongConstant")` 与注释 | ① `getDrawable(int which)` 是 API 34 才公开的方法，minSdk 31（Android 12/13）上每次壁纸加载都会抛 `NoSuchMethodError`（被 runCatching 接住，只留下一条误导性的“异常”日志），低于 34 时直接跳过走无参 `drawable` / `peekDrawable`；② 这些位置都是“读不到就算数”的尽力尝试并都有后续来源（Shizuku 通道、无参 drawable、peek），按设计不申请 `MANAGE_EXTERNAL_STORAGE`，用注解把“有意为之”写清楚（Android 14+ 上行为不变） |
| 4 | `app/src/main/java/.../carui/CarUiCaster.kt` | `reconcileTaskbar` 末尾 `DexCarRepo.log("DEX: taskbar state …")` 缩进归位（原来缩进在 `if (home && !overlay.taskSwitcher) …` 下一行、多缩进 4 格） | lint SuspiciousIndentation error；Kotlin 语义本来就是无条件执行的独立语句，归位后行为不变、不再读成“只在 if 成立时才打日志” |
| 5 | `app/src/main/java/.../session/DexCarRepo.kt` | `addFlags(0x10000000)` → `addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)` | lint WrongConstant error；数值等价，可读性更好 |
| 6 | `app/src/main/java/.../spike/SpikeShellService.kt` | `openWallpaper` 补 `@SuppressLint("MissingPermission")` 与一行注释 | 该服务运行在 shell UID（com.android.shell 自带 `READ_WALLPAPER_INTERNAL`），lint 按普通 App 报 MissingPermission |
| 7 | `app/src/main/AndroidManifest.xml` | `BIND_APPWIDGET` 加 `tools:ignore="ProtectedPermissions"` | 自定义桌面 AppWidgetHost 必须声明该签名权限，lint ProtectedPermissions error |
| 8 | `app/src/main/java/.../carui/DexDisplay.kt` | `restore()` 中 `DexSettingsJournal.restoreSession(entries)` 用 `runCatching { … }.getOrNull()` 包住，失败时打一条日志并继续往下走 | 0.67 把 restoreSession 挪到 `DexCompat.restore()` 之前，却没有任何异常保护：一旦这里抛异常，`DexCompat.restore()` 和 `restoreStale()` 都会被跳过，而 `sessionEntries` 已经清空，本次改过的系统键只剩下次连接时的残留兜底。现在异常被接住并记账，后面两步照常执行，未清的记录由紧接着的 `restoreStale()` 再试 |
| 9 | `version.properties` | `versionName=0.3.0.68`、`versionCode=30068` | 与历史交付口径一致：每次交付 +1 |

说明：第 1、3、4、5、6、7 条只改注解/常量/守卫/缩进/死分支，不改变 Android 14+（本机 Android 17）上的行为；第 8 条只在 restoreSession 抛异常这种原本会中断整个还原链的极端情况下才起作用。

### 3. 已复核、未改动的 0.64～0.67 新逻辑（结论与依据）

- 0.64 AAC 队列：16 块 × 352 帧 ÷ 48 kHz ≈ 117.3 ms，能覆盖日志里最大 73.9 ms 的编码停顿加调度余量；`AAC_OUTPUT_TTL=250ms ≥ 117 + 75 + 余量`，且 `queue_depth_covers_observed_codec_stall` 单测断言 ≥110 ms、TTL 覆盖队列 + 100 ms。
- 0.65 音频时钟：`observe_receiver_clock` 在窗口不足 20 秒时不出值、样本回退或超 120 秒时重起窗口，并且先更新基线再判定，不会因窗口未满污染下一次；±10% 合理带在 48 kHz 名义下覆盖 ±4800 Hz，20 秒窗口内一次 0.9 秒（约 44,000 帧）播放头跳变折算 +2200 Hz（+4.6%）仍在带内，按设计被吸收；EMA 3/4 + 1/4 比原来的 7/8 + 1/8 对窗口跳动更稳。`main_audio_anchor` 在有 `timing.schedule` 时改用样本自身时间轴（`schedule.nanos`），与 `send_payload_checked` 里同步包的时间戳口径一致。
- 0.66 跨屏未重建：用 `E:\dexcar-057\wx_filtered_dump.txt` 的真机过滤 dump 对照字段顺序：`* Hist #0` 之后才是顶层 ActivityRecord 的 `fixedRotationTransformState` / `fixedRotationConfig={… mBounds=Rect(0, 0 - 1440, 3120)}` / `displayChangedWithoutRestart=true`；解析器只在 histPhase=1 采配置，第二个 `* Hist`（历史记录，600dpi 那类）之后不再采，与 `parseTaskSnapshotFromActivities` 的预期一致；`isStaleTask` 的 4 个判据与冷启动重试上限（每包 3 次、间隔 20 秒、非 stale 清零）在代码与 `DexWindowControlDensityTest` 里对得上。
- 0.67 字体放大：`dexFontScaleSetting()` 输出 `1.3` / `1.15` / `1.45` 这类字符串；写入前先 record 原值、写入失败 `completeIds` 撤销记录、成功才加入 `sessionEntries`；`pendingKeys` 含 `system|font_scale` 时跳过；restore 后回读校验 `now == original`。`SettingsScreen` 的 4 档（跟随手机 / 1.15 / 1.30 / 1.45）与 `dexFontScale` 的合法区间 `1.0f..1.6f`、`0f` 表示跟随手机一致。
- 以上都是静态复核（读代码 + 对照真机 dump 片段 + 单测断言），没有实车/虚拟屏新证据。

### 4. 观察项（0.67 之前就有、本轮未改）

- `DexDisplay.prepareGlobalSettings()` 的 `globalSettingsPrepared` 在 journal 不可用时也会置 true，语义只是“本次进程已经尝试过准备”；同一进程里如果第一次因 Shizuku/journal 状态失败，之后的 `prepare()` 不会自动重试准备。
- `DexJournalCodec.parse()` 用 `split("|")` 不设上限：值里若出现 `|` 会被判为损坏行，`DexSettingsJournal.load()` 遇到任一损坏行整体返回 null，进而跳过系统设置修改。目前写入的 4 个 global 键与 `font_scale` 的取值不可能含 `|`。
- 以上两点都没有证据会在现有取值下触发；改动它们要动持久化格式的兼容策略，本轮不做。

### 5. 本轮验证结果（0.3.0.68，已实际执行）

- Gradle 构建与单测：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease` → `BUILD SUCCESSFUL in 1m 11s`（55 tasks）。
- 单测：306 个套件、**3,154** 个用例，0 failures / 0 errors / 0 skipped（0.3.0.67 基线 3,153；+1 为第 2 条新增用例）；`LocalizedStatusTest` 10/10。
- 编译警告：`LocalizedStatus.kt:151 Duplicate branch condition in 'when'` 已消失（重编该文件后编译日志里该警告 0 次）。
- 静态检查：`:app:lintRelease` → `BUILD SUCCESSFUL in 1m 26s`；报告 **0 errors, 557 warnings**（基线 12 errors, 556 warnings）。基线 12 条 error 全部集中在 5 个文件：`DexWallpaperCompositor`（壁纸读取的 `MissingPermission`、`getDrawable(int)` 的 `NewApi`、`DEX_WALLPAPER_WHICH` 的 `WrongConstant`）、`SpikeShellService.openWallpaper`（`MissingPermission`）、`CarUiCaster.reconcileTaskbar`（`SuspiciousIndentation`）、`DexCarRepo`（`WrongConstant`）、Manifest 的 `BIND_APPWIDGET`（`ProtectedPermissions`），对应第 2 节表格第 1、3、4、5、6、7 条。
- Rust：本轮未改 Rust 源码，`libdexcar_core.so`（6,597,312 字节）沿用 0.3.0.67 自带产物，未重编（未执行 cargo）。
- APK：`DexCar-0.3.0.68.apk` 61,075,647 字节，SHA-256 `BB09EE97962F7C4C68B85483C3579587A09698CAF4559223302FB847E04E4C4D`；`package=io.github.q1029436821.dexcar`、`versionName=0.3.0.68` / `versionCode=30068`、minSdk 31 / targetSdk 34；Android Debug 证书，APK Signature Scheme **v3** 校验通过（v2 关闭，与 0.3.0.67 的签名结构一致，附 `.idsig`）。
- 未执行（如实说明）：无手机连接，未做 `adb install` / 虚拟屏验收；无实车日志，0.65–0.67 的功能表现（字体放大观感、跨屏未重建冷启动、20 秒窗口音频节奏）没有新证据。下一份实车日志重点看 `DEX: 车机字体放大 …`、`DEX: 会话系统设置还原 …`、`DEX: 顶层任务 …`、`DEX: 任务跨屏未重建 …`。

### 6. 关于 Codex 通道（如实记录）

- 本机 ChatGPT/Codex 官方登录与 device-auth 都被 `Phone number is required` 拦住（GitHub Issue #47419 同款情形），Codex 改走本地 relay（`E:\Tools\codex-groq-relay`）→ Google AI Studio 免费 key 的 Gemini 模型。
- 本轮以“只读审查员”身份启动过一次 codex run（`E:\dexcar-067\run_review.ps1`，run id `rev1`，模型 `gemini-3.8-flash`，提示词 `E:\dexcar-067\REVIEW_DIFF_PROMPT.md`：只许读文件、最多输出 5 条带 `文件:行号` 的发现、禁止改文件、禁止跑 gradle/cargo/git）。
- 同日稍早的「全量优化」提示词运行（run3，`gemini-3.5-flash-lite`，会话 `01a2cd95-…`）在 54 次请求后直接交稿，声称“报告已更新、assembleRelease 已通过”，而工作树与备份逐字节比对为 0 改动、也没有任何 Gradle 执行记录——属于模型幻觉，该次结论已作废，未采纳其中任何一条。
- **rev1 结果（如实）**：`gemini-3.8-flash` 运行 17 分钟，完成 11 次上游请求（prompt 从 2.7K 涨到 31K，读了 diff 与多段源码，rollout 里没有出现过任何 assistant 文字），第 12 次请求发出后 7 分钟没有返回——从 relay 的行为看是卡在了对上游限流/异常的长时间重试里（单次最多睡 90 秒、最多 60 次，且它持有全局串行锁 `_gem_lock`，后面的请求只能排队）；我在 04:07 终止这次运行，并重启 relay（旧 relay pid 23128 → 新 pid 2780）清掉僵住的重试线程。它没有给出结论。
- **rev2 结果（如实）**：换 `gemini-3.5-flash-lite` 重跑同题；relay 重启后 16 秒内发了 5 次请求、读了几个文件，最后只回了一个字「无」，没有任何有效发现（`codex_rev2_lastmsg.txt` 就是“无”）。
- **结论**：在本机的免费额度下，Codex/Gemini 只够做零散小问答，承担不了“自己读 diff、自己下结论”的审查任务——慢的模型额度极小（一天约 20 次请求，读几段代码就用完），快的模型（flash-lite）5 次请求就草率收尾。**本报告中写入仓库的每一项修改和每一条验证数据，都是我直接读源码、在本机跑 Gradle / 单测 / lint / apksigner 得到的，没有采用任何一条未经复核的模型结论。**

## 历史修复（0.3.0.64）：AAC 输入队列吸收偶发编码器停顿，消除单次 36ms 掉音

### 1. 0.3.0.63 实车日志结论

- **周期性音乐卡顿已消失**：`AUDIO-CLOCK: paceRate=...Hz receiverRate=...Hz` 全程生效，paceRate 稳定在 47,398–47,929Hz 跟随车机实际消费速率；`AUDIO: 队列 media` 全程保持 43–64ms，不再出现 0.3.0.62 日志中 1.15s 缓冲堆积及约 0.9s 前跳；`skipped_source_frames=0`、`dropped_media_frames=0`、`expired_media_frames=0`，视频 30fps 稳定，三次借屏/断屏未再出现（本段为锁屏行车，车机未主动借屏）。
- **码率保护不再过激**：全程 `CARUI-BITCAP` 0 次触发，没有再因为启动首秒 7924kbps 或 6520/6555kbps 正常波动永久压码率。16:48:32 真实 TCP 拥塞（rtt=217ms、outq=157KB、ratio=1.06）导致 ABR 从 5467kbps 降到 3000kbps，随后按步恢复 4050 → 5467 → 6500kbps（17:00:41），未永久卡在低码率。单秒尖峰 7478kbps（17:01:23 一帧长间隔后的补帧）属于单样本瞬态，按“连续两个超限样本才降”的策略被有意容忍，未触发保护。
- **仍残留一次短掉音**：16:51:18 `AAC-LEVEL` 的 `maxNormalCallUs=73862`（单次编码调用 73.9ms，其余 246 次均 ≤29.8ms），同一时刻 `AUDIO-PACING` 出现 `aac_queue_dropped_frames +704`（2 个 352 帧混音块 = 14.7ms）和 `expired_aac_frames +1024`（1 个 AAC 帧 = 21.3ms），合计约 36ms 缺口，对应一次可听的短卡顿。日志开头首窗口已有 `expired_aac_frames=1024`，说明本次约 49 分钟会话里不止一次。
- **根因**：`aac_worker.rs` 的 AAC 输入队列仅 8 个 352 帧块，48kHz 下只覆盖 58.7ms；Android MediaCodec 偶发一次 74ms 阻塞时队列填满，主循环 2 个混音块被拒收入队；同时 `AAC_OUTPUT_TTL=100ms` 覆盖不了“队列积压 + 74ms 编码停顿”，导致已排队的整帧 AAC 被判过期丢弃。

### 2. 修复内容

- `rust-core/src/audio_out/aac_worker.rs`：`QUEUED_BLOCKS` 从 8 提高到 16（48kHz 下约 117ms 缓冲），可完整吸收单次约 75ms 的 MediaCodec 编码停顿，不再把主循环 PCM 块挡在队列外；稳态队列仍为空，不增加正常播放延迟。
- `rust-core/src/audio_out.rs`：`AAC_OUTPUT_TTL` 从 100ms 放宽到 250ms，覆盖 16 块队列积压（约 117ms）+ 单次约 75ms 编码停顿 + 调度余量，避免恢复瞬间把本来正常的整帧 AAC 判过期；仍远小于接收端缓冲上限，只影响偶发停顿后的短暂追赶。
- `rust-core/src/audio_out/aac_worker.rs`：新增 `queue_depth_covers_observed_codec_stall` 单测，锁定队列覆盖 ≥110ms 且输出 TTL 覆盖队列积压 + 100ms。
- `version.properties`：`versionName=0.3.0.64`、`versionCode=30064`。

### 3. 本轮验证结果（0.3.0.64，已实际执行）

- Rust 原生库：`cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release` 成功；`libdexcar_core.so` 6,597,264 字节，SHA-256 `3C76282E8D9A2D389B4EDEEF21C762D3FE23CF033CA4E9648EEE4BAE6183F303`（本机 Windows 宿主无法直接链接 Android/Unix 专有接口的 Rust 测试目标，本轮以交叉编译通过、逻辑审阅与静态回归断言为准）。
- Gradle：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease`，`BUILD SUCCESSFUL`。
- APK：`DexCar-0.3.0.64.apk` 61,059,263 字节，SHA-256 `ADD2D81CD06EE12101808EBDEBA8F0C430BB37E7F3C3AD867418AE2B8F4051DE`；包名 `io.github.q1029436821.dexcar`，`versionName=0.3.0.64` / `versionCode=30064`，Android Debug 证书签名，APK Signature Scheme v3 校验通过。
- 本轮未能执行手机安装与虚拟屏验收：Windows 端 `adb devices -l` 为空，未检测到已连接手机；待手机重新连接后覆盖安装，或由用户直接安装交付的 APK。下一份行车日志重点确认 `AAC-LEVEL maxNormalCallUs` 出现 70–80ms 停顿后 `aac_queue_dropped_frames` 与 `expired_aac_frames` 保持 0。

## 历史记录（0.3.0.65 ～ 0.3.0.67）：未随包附文字报告的三轮改动（按 0.63→0.67 代码差异补记）

> 这三版在交付时没有更新本报告。以下内容不是本轮新做的改动，只是把 0.3.0.63 → 0.3.0.67 的代码差异如实补记在这里，便于对照；0.3.0.67 原包里的本报告仍停留在 0.3.0.64。

- **0.3.0.65（车机音频消费速率 20 秒窗口 + 主音频锚点）**：`rust-core/src/audio_diagnostics.rs` 的 `observe_receiver_clock` 从「相邻两次反馈的瞬时速率（EMA 1/8、±3% 合理带、剔除播放头跳变）」改为「20 秒时间窗平均（`RECEIVER_CLOCK_WINDOW_NS=20s`、`RECEIVER_CLOCK_MAX_NS=120s`，窗口不足直接返回，帧数不为正或窗口超过 120 秒重起），窗口内的播放头跳变按真实漂移修正计入，合理带放宽到 ±10%，EMA 改为 3/4 + 1/4」；单测改为 `receiver_consumption_rate_averages_playhead_jumps_and_follows_drift`。`rust-core/src/audio_out.rs` 把主音频锚点 `main_audio_anchor.nanos` 从 `monotonic_at(due)` 改为 `sample_nanos.unwrap_or_else(|| monotonic_at(due))`（有样本调度时间就跟随样本自身时间轴）。`app/src/main/jniLibs/arm64-v8a/libdexcar_core.so` 为其重编产物（6,597,312 字节）。
- **0.3.0.66（跨屏未重建任务识别与冷启动重建）**：`DexWindowControl.kt` 的轻量过滤 dump 增加 `* Hist`、`displayChangedWithoutRestart=`、`fixedRotationTransformState=`、`fixedRotationConfig=` 四类行；`DeckTask` 增加 `displayChangedWithoutRestart`、`fixedRotationTransformDpi`、`fixedRotationWidth/Height` 字段；解析只认顶层 ActivityRecord（第一个 `* Hist` 之后、第二个 `* Hist` 之前）的 `CurrentConfiguration` 与 `fixedRotationConfig`；新增 `isStaleTask`：密度差 > displayDpi×35%、`fixedRotationTransformDpi` 偏差、`fixedRotationConfig` 的 mBounds 超过屏幕 +16px、或 `displayChangedWithoutRestart` 时（仅微信包恒真 / 网易云音乐 `PlayerActivity`）判定为跨屏未重建。`CarUiCaster.kt` 增加 `DEX: 顶层任务 …` 诊断日志，`staleDensity` 改调 `isStaleTask`，命中后走带 3 次/包、20 秒间隔上限的 `relaunchFreshOnDisplay` 冷启动，并继续记录 `DEX: 任务跨屏未重建 …`；非 stale 时清空该包的计数。`DexWindowControlDensityTest.kt` 增 6 个用例（真机过滤 dump、fixedRotation 手机配置、网易云 PlayerActivity 与非 Player 的区分等）。
- **0.3.0.67（车机字体放大）**：`SettingsStore.kt` 新增 `dexFontScale`（键 `dex_font_scale`，默认 1.3f，合法区间 1.0f..1.6f，其余读成 0f = 跟随手机）与 `dexFontScaleSetting()`；`DexDisplay.prepareGlobalSettings()` 末尾按设置日志 `DexSettingsJournal.read("system", "font_scale")` → 与目标不同才 `record` → `ShizukuTools.exec("settings put system font_scale <值>")`，成功把该条加入 `sessionEntries`、失败 `completeIds` 撤销；`restore()` 改为先 `restoreSession(entries)`、再 `DexCompat.restore()`、再 `restoreStale()`；`DexJournalCodec.kt` 的 `KNOWN_KEYS["system"]` 增加 `"font_scale"`；`SettingsScreen.kt` 新增「车机字体放大（DeX）」四选一（跟随手机 / 1.15 / 1.30 / 1.45，连接中不可改）；`AndroidManifest.xml` 给 `DexProbeActivity` 的 `configChanges` 增加 `fontScale`；`DexJournalCodecTest.kt` 增加 `font_scale` 白名单用例；`version.properties` 0.3.0.67 / 30067。

## 历史修复（0.3.0.63）：车机音频时钟漂移自适应与码率上限保护温和化

### 1. 音乐卡顿根因：车机音频时钟比手机慢 0.3%–0.6%

- 行车段 `AUDIO-FEEDBACK` 的 `writtenAheadFramesBeforeQueue` 从约 10k 帧线性涨到 54–56k 帧（约 1.15s）后，`sampleTime` 突然向前跳约 44k 帧回落到约 10k 帧：13:00:50（54,976→10,976）、13:03:32（54,432→9,952）、13:06:44（56,256→14,848），正好三次，对应用户听到的几次卡顿；静音段也发生（13:47:57、13:51:59），只是听不见。
- 手机固定按名义 48,000 帧/秒发 RTP（40ms 352 帧），但分段实测车机 `sampleTime` 相对手机单调时钟只消费约 47,700–47,865 帧/秒；缓冲填满约 1.15s 后车机接收端强制前跳丢弃约 0.9s，形成周期性跳音。
- `AUDIO-PACING` 的 `recoveries=139`、`max_late_us=19775` 只是发送定时抖动被补播追回，`skipped_source_frames=0`、`aac_queue_dropped_frames=0`，不是丢帧欠载。

### 2. 修复内容

- `rust-core/src/audio_diagnostics.rs`：`RtpPosition` 新增车机消费速率估算，用相邻反馈 `sampleTime` 增量 ÷ 手机本地单调接收间隔，排除播放暂停、缓冲前跳（约 0.9s 跳变超出 ±3% 合理范围）与延迟反馈，EMA 1/8 平滑后存为 milliHz 原子值。
- `rust-core/src/audio_out.rs`：主音频流（type 100/102）只读暴露 `receiver_rate_milli()`。
- `rust-core/src/engine.rs`：主循环改用实际节拍 `pace_rate`（默认等于协商 `mix_rate`，限制 ±3%，目标变化 ≥2Hz 才更新），动态重排 `sleep_until(tick_due)` 下一次节拍；`missed_source_frames`、`current_pcm_due`、`plan_recovery`、媒体/导航/语音 PCM 重采样与 `SourceFrames::observe_pcm` 全部按 `pace_rate` 计算。实时估算约 1 秒后开始生效，使 RTP 写出速率与车机消费速率一致，车机不再积累约 1.15s 缓冲并前跳；改变幅度约 0.3%–0.6%（音高变化约 5–10 音分）。新增日志 `AUDIO-CLOCK: paceRate=...Hz receiverRate=...Hz`。
- `rust-core/src/audio_resample.rs`：`PcmToStereo::select_format` 在输入采样率/声道不变、仅混音目标速率微调时保留待处理样本并重新换算插值相位（`phase × new_clock / old_clock`），避免每次速率变化插入断点；目标回到输入采样率时相位清零。
- `app/.../carui/DexStreamPolicy.kt`：以 `PeakBitrateGuard` 替换原 `peakGuardTarget`：超过 `max(120kbps, 2%)` 容差才算超限；连续两个新实测样本超限才调整；按超量 0.8 倍、50kbps 取整，单次 150kbps–1Mbps 温和下调；只回收自己砍掉的额度，稳定 15 秒且实测不高于当前目标 3% 后分步恢复；ABR/切屏保护改动码率时调用 `resetRecovery()`。
- `app/.../spike/SpikeCaster.kt`：新增 `lastMeasureAtMs`（`elapsedRealtime`），保证每个 1 秒编码统计样本只被策略处理一次。
- `app/.../carui/CarUiCaster.kt`：仅在新实测样本到来时驱动 `PeakBitrateGuard`；`CARUI-BITCAP` 日志带 `reason=peak|recover`。切屏 `resume-guard` 记下原码率，6 秒保持结束后执行 `resume-restore` 恢复，避免一次借屏把 6.5Mbps 永久压到 4.5Mbps；ABR 成功时清空保护恢复额度并跳过同一样本重复判定。
- `app/src/test/.../DexStreamPolicyTest.kt`：更新为 3 个 `PeakBitrateGuard` 用例，覆盖启动首秒 7924kbps 单样本尖峰不降档、6520/6555kbps 容差内不降档、连续两个超限样本才温和下调、只回收自身降幅、外部重置后不恢复。
- `rust-core/src/audio_diagnostics.rs` / `audio_resample.rs` 增补对应单元测试：车机 47,800Hz 估算、0.9s 播放头跳变被忽略、暂停样本不变、换代重置基线；重采样目标速率微调保留待处理样本与相位连续性。
- `version.properties`：`versionName=0.3.0.63`、`versionCode=30063`。

### 3. 本轮验证结果（0.3.0.63，已实际执行）

- Rust 原生库：`cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release` 成功；`libdexcar_core.so` 6,597,136 字节，SHA-256 `FDF1191D29A89F50BA552FB3C78F65FFA5881F7D9075C8CDAB510BCC294CD5EF`（本机 Windows 宿主无法直接链接含 Android/Unix 专有接口的 Rust 测试目标，本轮以交叉编译通过、逻辑审阅和既有测试用例补齐为准）。
- Gradle：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease`，`BUILD SUCCESSFUL`；`DexStreamPolicyTest` 8/8 通过。
- APK：`DexCar-0.3.0.63.apk` 61,059,263 字节，SHA-256 `76F827F7288155EFDDC3F2BD0CE9E7F9728A81D7BEB59A4130F08E8572393640`；包名 `io.github.q1029436821.dexcar`，`versionName=0.3.0.63` / `versionCode=30063`，Android Debug 证书签名，`zipalign` + `apksigner` 校验通过。
- 已通过 `adb install -r` 覆盖安装到 SM-S9260，重启 `DexProbeActivity` 虚拟屏（1280×720@170dpi）并截图确认桌面日期/时钟、网易云音乐小组件和底部任务栏正常显示，无崩溃。
- 待实车确认项：虚拟屏没有车机音频反馈，`AUDIO-CLOCK` 自适应节拍及 `CARUI-BITCAP` 容差/恢复需下次行车日志确认；按日志推算下一次行车 `writtenAheadFramesBeforeQueue` 应稳定在约 10k–16k 帧不再周期性跳回，`CARUI-BITCAP` 不应在启动首秒 7924kbps 时降码率，切屏恢复 6 秒后应出现 `resume-restore` 回到 6500kbps。
- 另外确认：13:53:07–13:54:25 三次屏幕丢失均为车机侧主动发起 `MODES request transfer=3/4` 借屏/收回（屏幕所有权 `2/1 → 1/1`，中断约 11.3s/12.6s/16.1s），不是 DexCar 断流或前台 App 被杀，故本轮未改动相关逻辑。

## 历史修复（0.3.0.62）：解锁自由窗口最小宽度、横竖屏自适应、虚拟屏小组件回归

## 交付内容（0.3.0.62）

- 源码版本：`0.3.0.62`（`versionCode = 30062`）
- 基线：`DexCar-source-0.3.0.60`（完整保留 0.3.0.57 审查修复、0.3.0.58 四类体验修复、0.3.0.59 锁屏 HOME 修复、0.3.0.60 桌面小组件着色器修复、`gradlew` 可执行权限 `0755`、资源文件与原生库）
- 覆盖范围：95 个 Rust 源文件、717 个 Kotlin 与 4 个 Java 源文件（`app/src/main` 413 个、`app/src/test` 307 个）、31 个 XML、3 个 JSON、1 个 TOML、6 个 Python 工具脚本及构建/CI 配置
- 本轮输入：虚拟屏验证 0.3.0.60 时用户追加——① 自由窗口缩到一定宽度后无法继续缩窄，想做成手机一样的竖屏窗口；② 应用窗口尺寸跨过阈值时界面应自动在横屏/竖屏布局之间切换；③ 在桌面上多添加几种小组件检查字体显示和触摸，确认没问题后再移除新增小组件。

## 本轮修复（0.3.0.62）：解锁自由窗口最小宽度、横竖屏自适应、虚拟屏小组件回归

### 1. 根因与行为说明

- 窗口缩窄被卡住不是系统限制，而是 DexCar 自己的 `DexWindowProfilePolicy` 给应用设了最小宽度：网易云音乐 `0.52 × 1280 = 666px`、抖音 `0.50 × 1280 = 640px`、微信 `0.33 × 1280 = 422px`，拖拽/外部 resize 都会被 `DexWindowChrome.syncTask` 重新夹回这些宽度。
- 这些下限是在早期为了规避网易云首页横幅/抖音底栏在窄窗口裁切而加的；实际让窗口跨过横竖屏比例阈值后，Android 会按自由窗口 bounds 重新计算任务配置（`land` ↔ `port`）并把配置变化发给 Activity，应用即可自行切换响应式布局。
- 修复后所有应用默认最小宽度统一为 `320px`（1280 副屏约 `301dp × 587dp`，接近 9:18 手机竖屏比例），网易云/抖音不再额外抬高最小宽度；微信常规窗口最大宽度仍保留 `640px`，微信默认竖向窗口不变。

### 2. 修复内容

- `DexWindowProfiles.kt`：
  - `NETEASE_PACKAGE` 与 `DOUYIN_PACKAGE` 的 `minWidthRatio` 从 `0.52f` / `0.50f` 统一调到 `0.25f`（1280 → 320px）。
  - `WECHAT_PACKAGE` 的 `minWidthRatio` 从 `0.33f` 调到 `0.25f`（422 → 320px），`maxNormalWidthRatio = 0.50f` 与 `portraitDefault = true` 保持不变。
  - 更新策略类注释，说明最小宽度与横竖屏自适应阈值的关系。
- `DexWindowProfilePolicyTest.kt`：同步所有最小宽度断言并补充回归场景——网易云系统默认 600 宽保持 600（不再被撑到 666）；保存过的 320×660 手机竖屏窗口可原样恢复；所有应用最小宽度统一 320。
- 虚拟屏诊断增强（仅 `DexProbeActivity` / `SpikeShell` 测试控制，不影响车机正式交互）：
  - 为 `ISpikeShell` 增加 `mouseDrag(displayId, x1, y1, x2, y2, durationMs)`，按住约 400ms 后拖动，供虚拟屏验证 DeX 桌面小组件选择器。
  - `DexProbeActivity.onNewIntent` 新增 `rc/rcx/rcy` 右键与 `mdrag` 鼠标拖放参数，可在虚拟屏上打开 DeX 桌面右键菜单（壁纸 / 小组件 / 设置）并操作小组件。
- `version.properties`：`versionName=0.3.0.62`、`versionCode=30062`。

### 3. 本轮验证结果（0.3.0.62，虚拟屏 1280×720@170dpi，displayId=20 轮次实测）

- Gradle：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease`，`BUILD SUCCESSFUL`；306 个测试套件 / 3,145 个用例，0 失败、0 错误、0 跳过。
- APK：`DexCar-0.3.0.62.apk` 61,038,783 字节，SHA-256 `E80E95DE3827777C52D11525BB26C459897BDA4FBC9F173EDC1CE10A0D91100E`；包名 `io.github.q1029436821.dexcar`，`versionName=0.3.0.62` / `versionCode=30062`，Android Debug 证书签名，APK Signature Scheme v3 校验通过。
- 本轮未改 Rust 代码，`libdexcar_core.so` 沿用 0.3.0.58 重新编译的产物（6,594,808 字节，SHA-256 `DA892513FEC6AB11B895E48DE072DF5819A5F125BF2FC242FB10FB7AA23C817D`）。
- 已通过 `adb install -r` 覆盖安装到 SM-S9260，并重启 DexProbe 虚拟屏完成实测。
- 自由窗口竖屏/自适应实测：
  - 网易云自由窗口先以默认 666×518 打开；`am task resize 1412 0 40 320 664` 后系统接受并保持 `mBounds=Rect(0, 40 - 320, 664)`，任务配置变为 `sw301dp w301dp h587dp port`，界面自动从宽窗口布局切换为窄屏底部导航（首页/搜索/笔记/我的）与紧凑顶栏；再 resize 到 `380,40-1280,580`（900×540）后配置变回 `w847dp h508dp land`，界面恢复宽布局。
  - 抖音自由窗口从 `0,40-640,664`（`w602dp h587dp land`）缩到 `0,40-320,664`（`w301dp h587dp port`）后，顶部频道栏、底部导航和右侧互动栏按窄屏重新排布，无裁切。
  - 结论：窗口宽高比跨过横向/纵向阈值时，任务配置自动在 `land` ↔ `port` 间切换，应用界面随配置变化自适应重排；反过来拉宽同样生效。
- 小组件字体与触摸实测（新增 4 种小组件后全部移除，未改动原桌面小组件）：
  - 通过虚拟屏桌面右键 → 小组件，依次添加「今天」（日历日期）、「近期事件」（日历事件列表）、「提醒」、「天气与时钟」4 个小组件；移除时间点前桌面同时存在上述 4 个新增小组件与原音乐小组件、日期/时钟。
  - 字体显示：有数据的小组件字体清晰无重叠——「天气与时钟」显示 `-1°`、`正定县`、`12月30日周三`、`20:41`；「今天」显示 `30 / 12月 / 周三`；「近期事件」「提醒」在空数据状态下只呈现标题文字，未出现字体缺字或乱码。
  - 触摸：点击「提醒」打开三星提醒 `MainListActivity`；点击「天气与时钟」打开三星天气 `CloudyNightMainActivity`；点击「今天」打开三星日历 `MainActivity`；原网易云音乐小组件播放键点击可正常切换播放/暂停。
  - 清理：通过右键小组件 → 移除，依次删除「天气与时钟」「今天」「提醒」「近期事件」4 个新增小组件；最终截图确认桌面只保留原日期/时钟和网易云音乐小组件，恢复验证前状态。

## 历史修复（0.3.0.60）：打开自由窗口后桌面小组件被壁纸层盖掉

### 1. 根因

- 壁纸合成层 `DexWallpaperCompositor` 的片元着色器在“存在自由窗口蒙版”时，旧逻辑是 `a = mix(desktopAlpha, inside, hasWindow)`：只要 `uWindowCount > 0`，窗口外的像素透明度直接取 `inside = 0`，等于把三星 DeX 桌面窗口在自由窗口以外的整块内容全部丢弃，只露出下面静态壁纸。
- 桌面模式下（没有自由窗口）不会走这个分支，所以平时小组件可见；一旦打开应用形成自由窗口，桌面上的小组件/图标虽然在 DeX 画面里仍然正常绘制，却被合成器丢掉，看起来就像藏到了壁纸后面。
- 点击小组件位置触发窗口结构刷新，`maskTransitionSerial` 让合成器短暂整帧不透明输出 300ms，小组件随之闪现一下；过渡结束蒙版恢复后又按旧逻辑把窗口外抠透明，小组件再次消失，与用户描述的“闪一下又消失”完全吻合。

### 2. 修复内容

- `DexWallpaperCompositor.kt`：
  - `DEX_FS` 片元着色器把透明度合成改为 `float a = max(desktopAlpha, inside);`：自由窗口内保持不透明（应用黑色内容不被抠穿）；自由窗口外继续按桌面模式 `step(0.02, max(r,g,b))` 对纯黑背景 key 透明、保留小组件和图标等非黑像素，不再把窗口外一律 alpha=0。
  - 更新着色器注释与类说明，明确“窗口内不透明 + 窗口外保留桌面非黑像素”的语义。
- `DexWallpaperCompositorShaderTest.kt`（新增）：断言着色器使用 `max(desktopAlpha, inside)`，且不再使用会隐藏窗口外桌面内容的旧 `hasWindow` 覆盖写法。
- `version.properties`：`versionName=0.3.0.60`、`versionCode=30060`。

### 3. 本轮验证结果（0.3.0.60，已实际执行）

- Gradle：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease`，`BUILD SUCCESSFUL`；306 个测试套件 / 3,145 个用例，0 失败、0 错误、0 跳过（新增 1 个着色器回归用例）。
- APK：`DexCar-0.3.0.60.apk` 61,038,783 字节，SHA-256 `D6AF9439F5AC188CAB63FBCD18D8B6852C9B0F51B50D284E3943DE35C5184023`；包名 `io.github.q1029436821.dexcar`，`versionName=0.3.0.60` / `versionCode=30060`，Android Debug 证书签名，APK Signature Scheme v3 校验通过。
- 本轮未改 Rust 代码，`libdexcar_core.so` 沿用 0.3.0.58 重新编译的产物（6,594,808 字节，SHA-256 `DA892513FEC6AB11B895E48DE072DF5819A5F125BF2FC242FB10FB7AA23C817D`，包内一致）。
- 已通过 `adb install -r` 覆盖安装到已连接的 SM-S9260，包信息确认 `versionName=0.3.0.60` / `versionCode=30060`。
- 说明：安装后手机停留在系统安全锁屏界面（防误触保护/锁屏状态），ADB 无法直接解锁进入 DexProbe 虚拟屏做截图目视复现；本轮以着色器逻辑与回归单测、安装校验为准，解锁后或实车打开自由窗口即可确认桌面小组件保持显示。

## 历史修复（0.3.0.59）：实车日志暴露的锁屏 HOME 误删前台任务

### 1. 实车日志确认与问题定位

- **音乐卡顿修复已验证生效**：0.3.0.58 整段 16.6 分钟实车会话里，200 条 `AUDIO-PACING` 的 `expired_aac_frames` 全程为 0；`skipped_source_frames=0`、`aac_queue_dropped_frames=0`、`codecErrors=0`、`blocked_samples=0`、`udp_congestion_drops=0`，AAC 发包稳定 46–48 包/s，`max_late_us=20794`。对比 0.3.0.56 日志 `expired_aac_frames` 累计到 7168，说明 `audio_out.rs` 输出截止修复在实车长时播放中有效。
- **视频/连接整体稳定**：`SPIKE fps` 大多 29–30fps，`VIDEO-QUEUE` 无堆积，无 TCP 写阻塞；3 次 `CARUI-RESOURCE` 屏幕所有权翻转均在 7–13 秒内恢复且音频不断流；14:56:46 Wi-Fi 断开是车机热点关闭导致。
- **新暴露的严重问题**：14:56:36 锁屏补位任务栏下点 HOME 后，直到 14:56:41 才完成，耗时约 4.4 秒；日志结尾 `via=remove_top_task homeTask=1347 removedTop=1358 topAfter=SecondaryLauncher`，并且 `window_chrome hide task=1358 reason=desktop`——兜底逻辑用 `am stack remove 1358` 把正在前台导航的百度地图任务直接删掉（应用被杀死）。
- **根因**：锁屏多窗口下 `dumpsys activity activities` 会同时把旧自由窗口任务和桌面 Home 任务标成 `visible=true`；`DexWindowControl.parseTaskSnapshotFromActivities` 固定优先采用可见应用，`isLauncherHome(currentTop)` 因此在桌面已回到前台后仍一直返回 false。`confirmHome` 等不到 launcher，HOME 流程把全部兜底（包括无效的 `am task move-to-front`，日志 `exit=255`）跑完，最后执行破坏性的 `am stack remove`。与此同时，14:56:41 的 `watchDexDesktop` 已通过窗口 Z 序得到 `desktop=true winDesktop=true`，证明 `am task focus 1347` 实际早已把桌面切到最前。

### 2. 修复内容

- `CarUiCaster.kt`：
  - `confirmHome()` 改为优先读取窗口 Z 序：`DexWindowControl.overlayState(target).desktopInFront == true` 且 180ms 后复测仍为 true，即确认桌面在前（返回桌面占位任务，仅用于日志 `topAfter`，不再依赖任务栈优先返回应用的判定）；窗口命令超时/失败时才退回原有任务栈二次确认逻辑。
  - HOME 流程移除最后一道破坏性兜底 `am stack remove <topTask>`：若前面所有非破坏步骤仍无法确认桌面，只记录 `home=false` 与诊断字段，绝不为了切桌面杀掉用户正在导航/播放的应用。
  - HOME 流程移除两处无效的 `am task move-to-front` 调用（实车日志稳定 `exit=255`，Android 17 `am task` 无该子命令），减少失败路径的无效耗时。
- `ProjectedActivityDiagnosticsTest.kt`：新增 `launcherAboveVisibleFreeformWindowMarksDesktopInFront`，覆盖“桌面窗口在 Z 序最上、旧自由窗口仍 visible”时 `desktopInFront == true` 的场景。
- `version.properties`：`versionName=0.3.0.59`、`versionCode=30059`。

### 3. 本轮验证结果（0.3.0.59，已实际执行）

- Gradle：`gradle --offline --console=plain :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease`，`BUILD SUCCESSFUL`；305 个测试套件 / 3,144 个用例，0 失败、0 错误、0 跳过（较 0.3.0.58 新增 1 个窗口 Z 序回归用例）。
- APK：`DexCar-0.3.0.59.apk` 61,038,783 字节，SHA-256 `CFE8F279C8BF98B888C332350C84BEDD614677D9480CA00A47546F960ACF819F`；包名 `io.github.q1029436821.dexcar`，`versionName=0.3.0.59` / `versionCode=30059`，Android Debug 证书签名，APK Signature Scheme v3 校验通过。
- 本轮未改 Rust 代码，`libdexcar_core.so` 沿用 0.3.0.58 重新编译的产物（6,594,808 字节，SHA-256 `DA892513FEC6AB11B895E48DE072DF5819A5F125BF2FC242FB10FB7AA23C817D`）。
- 说明：本轮修复时手机未出现在 ADB 在线列表，未做真机/虚拟屏复现；修复依据实车日志时序与窗口 Z 序测试覆盖，联网后可直接覆盖安装 0.3.0.59 实测锁屏补位任务栏 HOME。

## 历史修复（0.3.0.58）：日志驱动的四个体验问题

### 1. 桌面只能显示一个打开的应用，开第二个后第一个像被切到后台

- 根因：`DexWallpaperCompositor` 只接受单个 `DexDisplayState.freeformBounds`（仅顶层任务矩形），片元着色器把窗口矩形外的像素全部透明化。打开第二个应用后，下方仍可见的第一个自由窗口会被整体抠透明、露出壁纸，看起来就像第一个应用被切到了后台。
- 修复：
  - `DexWindowControl.kt` 新增 `TaskSnapshot` 与 `parseTaskSnapshotFromActivities()`，同一份 `dumpsys activity activities` 同时返回顶层任务与全部可见自由窗口（过滤容器 type、launcher/self，保留正矩形、按 Z 序去重）；新增 `taskSnapshotFast()`，`topTaskFast()` 委托给它。
  - `DexDisplayState.kt` 新增 `freeformMaskBounds: List<WindowBounds>` 与 `setFreeformWindows()`；`setFreeformBounds()` 保留原自绘标题栏拖动接口，只替换列表首个顶层窗口矩形并保留其它下层窗口。
  - `DexWallpaperCompositor.kt` 将着色器从单 `uWindowRect/uHasWindow` 改为 `uWindowRects[8]` + `uWindowCount`，所有可见自由窗口并集内保持不透明，只有全部窗口外才透明露壁纸。
  - `CarUiCaster.watchDexDesktop` 改用 `taskSnapshotFast()`，构造顶层 chrome 内容矩形 + 其它可见自由窗口原始矩形的 masks 列表并传给 `setFreeformWindows()`。
  - `DexProbeActivity.pollOnce()` 同步改为多窗口 masks，便于用本地虚拟屏复现和肉眼验收。

### 2. 打开第二个应用时，与第一个重合的区域闪黑

- 根因：窗口列表 350ms 轮询滞后，以及单个 mask 在旧帧/新帧之间跳变，旧帧区域被新蒙版抠黑。
- 修复：
  - `DexDisplayState.kt` 增加 `maskTransitionSerial` 与 `bumpMaskTransition()`。
  - `CarUiCaster.kt` 用顶层 taskId + 可见自由窗口 taskId 序列生成 `maskKey`，窗口结构变化时递增 serial。
  - `DexWallpaperCompositor.kt` 检测 serial 变化后 300ms 内暂不按窗口抠黑（整帧不透明输出），并通过 `maskRestore` 在 320ms 后主动重绘恢复蒙版；拖动同一窗口只更新矩形、不触发过渡。
  - `DexProbeActivity.pollOnce()` 在顶层 taskId 变化时同步调用 `bumpMaskTransition()`。

### 3. 手机锁屏后车机桌面小组件消失

- 日志结论：所给日志从 `interactive=true locked=true keyguard=true` 状态开始，期间没有锁屏瞬间的任务切换或 `desktop=true` 记录，无法直接由该段日志确认；结合 DeX 窗口与 launcher 状态定位出两类可能原因：
  1. 锁屏/解锁后 Samsung 多窗口任务栈可能把旧自由窗口仍标记为 `visible=true`，旧逻辑按任务优先级选中旧应用导致 `desktop=false`，残留的错误 freeform mask 把桌面（含小组件）抠掉。
  2. 锁屏时 `SecondaryLauncher` 桌面 widget 宿主被暂停/回收，恢复后留白。
- 修复：
  - `ProjectedActivityDiagnostics.OverlayState` 新增 `desktopInFront: Boolean?`；`overlayState()` 从窗口列表 Z 序找最上层的 `BASE_APPLICATION`/`APPLICATION` 窗口，owner 为 launcher 且非 taskSwitcher/keyguard/dexPanel 则桌面在前，否则为其它应用在前，无应用窗口为 null。
  - `CarUiCaster.watchDexDesktop` 记录 `lastOverlayRefreshAt`，仅在窗口列表 1.5s 内新鲜时采用窗口列表的 `desktopInFront` 覆盖任务栈判断；按钮/多任务/通知面板打开时强制 `desktop=false`，避免 `setDesktopVisible(true)` 清掉面板状态或把面板抠穿。
  - `DexDisplayState.kt` 增加 `taskRefreshSerial` / `requestTaskRefresh()`；主监控循环检测到 keyguard 状态变化时请求立即刷新轮询；若锁屏时原本 `DexDisplayState.desktopVisible == true` 且处于 Dex 模式，则调用 `DexDisplay.refreshDesktopAfterLock(id)` 重新向 `SecondaryLauncher` 发一次桌面启动意图，让 launcher/widget 宿主恢复 resume（不把正在导航的应用顶掉）。
  - 补充单测 `ProjectedActivityDiagnosticsTest.topApplicationWindowOverLauncherMarksDesktopBehind`。
- 说明：该项根因仍未经实车锁屏瞬间复现确认，属于按窗口 Z 序与 launcher 恢复两路同时加固；需在实车锁屏/解锁后确认小组件恢复。

### 4. 播放音乐时偶发卡顿

- 日志结论：`AUDIO: 发包` 基本稳定 46–48 包/s，`udp_congestion_drops=0`、`aac_queue_dropped_frames=0`、`blocked_samples=0`、`expired_media_frames=0`、AAC codecErrors=0、AAC `maxNormalCallUs` 约 11–20ms，排除网络/UDP 与编码器报错；但 `expired_aac_frames` 在 11:16:38、11:18:43、11:21:33、11:22:33（+2048）、11:34:09 各跳增 1024/2048，累计 7168，`skipped_source_frames` 多次每次 +352，`recovered_source_frames` 约每 5 秒增加 1408（持续小步追赶）。
- 根因：`AacTiming::deadline()` 取 `min(live_until, recover_until)`（`recover_until = first_due + 60ms`）。一个 AAC AU 编码需要约 10–20ms，一旦恢复追赶块在编码期间跨过 60ms 截止线，`pump_encoded_aac` 就把整个已编码 AAC AU（连同后续实时音频）通过 `retire_aac_output` 丢掉并累加 `expired_aac_frames`。
- 修复：
  - `rust-core/src/audio_out.rs` 新增常量 `AAC_OUTPUT_TTL = 100ms`；`pump_encoded_aac` 编码后的丢弃判断改为 `timing.live_expired(now)`（仅看 `live_until`），传给 `send_payload_checked` 的写前 deadline 也改为 `timing.live_until`；编码前/部分片段裁剪仍使用 `AacTiming::deadline()`，保留 `recover_until` 追赶裁剪语义；`audio_out/aac_worker.rs` 补充注释说明该区别。
  - 测试调整：`realtime_aac_replays_a_splice_when_the_faded_access_unit_expires`、`aac_expired_after_encoding_arms_fade_for_the_next_media_mix`、`realtime_aac_rechecks_the_original_deadline_at_udp_write`、`aac_fade_is_retried_until_a_faded_access_unit_is_sent` 改为通过 `before_rtp_write` hook 睡过 `AAC_OUTPUT_TTL` 制造输出过期（否则原测试在新语义下会正常发送）；新增回归测试 `realtime_aac_recovered_unit_survives_recovery_deadline_during_encoding`，验证跨过 `recover_until` 但未超过 `live_until` 的恢复单元仍会发包且 `expired_aac_frames == 0`（旧代码会丢帧）。

### 5. 版本号与构建配套

- `version.properties`：`versionName=0.3.0.58`、`versionCode=30058`。
- 重新交叉编译 `app/src/main/jniLibs/arm64-v8a/libdexcar_core.so`（arm64-v8a，`cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release`）。

## 历史构建与验证结果（0.3.0.58，已实际执行）

构建环境：Windows 本机，JDK 17（`17.0.21.1+2`）、Gradle 8.10.2、Android SDK Build-Tools 35.0.0、NDK 27.0.12077973、Rust 1.101.0、cargo-ndk 4.1.2。

1. **Rust 原生库已重新编译**：`libdexcar_core.so` 6,594,808 字节，SHA-256 `DA892513FEC6AB11B895E48DE072DF5819A5F125BF2FC242FB10FB7AA23C817D`，ELF64 AArch64。
2. **Gradle 全量单测与 Release 打包通过**：`gradle --offline :app:testReleaseUnitTest :app:assembleRelease -x lintVitalAnalyzeRelease`，`BUILD SUCCESSFUL`，305 个测试套件 / 3,143 个用例，0 失败、0 错误、0 跳过（新增 1 个回归用例：`realtime_aac_recovered_unit_survives_recovery_deadline_during_encoding` 位于 Rust 测试侧，Kotlin 侧新增 `ProjectedActivityDiagnosticsTest.topApplicationWindowOverLauncherMarksDesktopBehind`）。
3. **APK 已生成、签名并校验**：
   - 包名 `io.github.q1029436821.dexcar`，`versionName=0.3.0.58`，`versionCode=30058`，`minSdkVersion=31`，`targetSdkVersion=34`。
   - `DexCar-0.3.0.58.apk` 61,038,783 字节，SHA-256 `173A66C894F0C6D8D10D137C1E8DB42449EF2527D54215C9DA4EC9AEC8728E2B`。
   - 已用本机 Android Debug 证书签名（APK Signature Scheme v3 校验通过），ZIP 完整性校验无错误；包内 `lib/arm64-v8a/libdexcar_core.so` 大小与 SHA-256 均与重新编译的原生库完全一致。
   - 已通过 `adb install -r` 安装到已连接的 SM-S9260，安装后包信息确认 `versionName=0.3.0.58` / `versionCode=30058`。
4. **手机虚拟屏多窗口验收（SM-S9260，Android 17 / One UI 9，adb 连接）**：已安装 0.3.0.58，使用 `DexProbeActivity` 创建 1280×720（170dpi，开启 compositor）虚拟副屏；在副屏以 `--windowingMode 5` 分别启动网易云音乐（task #1275）与百度地图（task #1276），两任务 `visible=true`；将地图窗口缩至 `[700,40][1250,580]` 后截图确认两个自由窗口同时完整显示、窗口外正常透出壁纸，无第一个窗口被抠透明/整块黑屏的现象。
5. **Rust 单元测试（Android arm64 测试二进制，真机运行）**：`cargo ndk -t arm64-v8a test --release --no-run` 交叉编译成功（9m53s），测试二进制推送到 SM-S9260 执行：
   - 本次修改相关的 5 个 AAC 输出/追赶测试全部通过，包含新增回归用例 `audio_out::ownership_tests::realtime_aac_recovered_unit_survives_recovery_deadline_during_encoding`，以及调整后的 `aac_expired_after_encoding_arms_fade_for_the_next_media_mix`、`aac_fade_is_retried_until_a_faded_access_unit_is_sent`、`realtime_aac_rechecks_the_original_deadline_at_udp_write`、`realtime_aac_replays_a_splice_when_the_faded_access_unit_expires`。
   - 首轮单线程运行至第 882 个用例时因无线 adb 链路重连而中断（此前 882 项全部通过，日志无失败）；随后以 `--test-threads=8` 重跑全量：`1491 passed; 3 failed; 3 ignored`。3 个失败均为基线既有/环境问题，与本轮修改无关：`media_key::tests::m11pro_pause_compat_preserves_next_track_usage`（第 59 行仍断言 0xb6→0xb5，而当前 `normalize_m11pro_panel_usage` 按 ISS-03 设计为恒等返回，属仓库既有过期测试）；`screen_write::tests::real_slow_reader_keeps_a_progressing_tcp_write_alive`（依赖真实回环 TCP 慢速读时序，在该手机环境触发 8s 总时限）；`opus::tests::android_opus_silence_decodes_without_recording_or_microphone_permission`（8 线程并行时 `Opus input busy`，单线程复跑通过）。

## 发布前仍建议由真机/发布侧确认的项目

1. **实车锁屏小组件回归**：0.3.0.58 已按窗口 Z 序判定桌面在前 + 锁屏时刷新 `SecondaryLauncher` 两路加固；0.3.0.59 实车日志在全程 `locked=true keyguard=true` 下出现 `desktop=true winDesktop=true`，但日志未记录小组件具体展示内容，仍需在实车锁屏/解锁后肉眼看小组件是否保持。
2. **实车音乐卡顿回归**：0.3.0.59 所附 0.3.0.58 实车日志已验证 `expired_aac_frames=0`、发包 46–48 包/s、无 UDP 丢包，长时播放未再出现音频输出过期丢帧；主观听感以实车为准。
3. **锁屏补位任务栏 HOME 回归**：0.3.0.59 改为窗口 Z 序确认桌面在前并移除 `am stack remove` 删任务兜底，需联网安装后实测锁屏补位任务栏点 HOME 不再杀掉前台应用且基本即时切回桌面。
3. **Manifest 导出面复核（未盲目改动）**：`DexProbeActivity` 当前为 `android:exported="true"`，`AmapLinkDebugReceiver`（受 `DUMP` 权限保护）位于主 Manifest；若发布版不再需要外部 `am start` 调试，可收敛至 `src/debug/AndroidManifest.xml`。
4. **R8 / `isMinifyEnabled = false`**：`app/build.gradle.kts` 当前保留关闭混淆以规避 R8 8.5.2 对 `CarUiCaster.monitor` 的 `VerifyError`，升级 AGP/R8 后可重新验证。
5. **CI Rust 测试补充**：`.github/workflows/android-ci.yml` 目前未包含宿主端 `cargo test` 步骤，建议后续在 CI 中补充。

## 历史修复与优化（0.3.0.57，完整保留）

### 1. 修复 `ShizukuTools.doExec()` 超时失效与无界输出 OOM 风险
`app/src/main/java/io/github/q1029436821/dexcar/shizuku/ShizukuTools.kt`
- 原问题：`process.inputStream` 在 `process.waitForTimeout(timeoutMs, ...)` 之前同步调用 `.readBytes()`，若子进程挂起且不关闭 stdout，超时机制永远不会触发；同时 stdout/stderr 均无大小上限，存在 OOM 风险。
- 修复：新增 `readBounded()`（8KB 缓冲流式排空，单路内容保留上限 `MAX_OUTPUT_BYTES = 2 MiB`，超限后仍持续排空避免管道写端阻塞）；将 stdout 与 stderr 统一放入独立守护线程并发读取，使 `waitForTimeout` 真正生效，超时后销毁进程并对两个读线程执行有界 `join(1_000)`。
- 复核加固：`readBounded()` 改用 `ParcelFileDescriptor.AutoCloseInputStream(pfd)` 统一关闭流与描述符，避免同时关闭 `FileInputStream` 与其底层 `ParcelFileDescriptor` 造成重复关闭。

### 2. 修复 `Iap2CommunicationsSource.init()` 广播接收器重复注册泄漏
`app/src/main/java/io/github/q1029436821/dexcar/iap2/Iap2Communications.kt`
- 原问题：每次调用 `init(context)` 都会无条件注册一个新的匿名 `BroadcastReceiver`，重复初始化时会导致接收器泄漏与重复回调。
- 修复：使用 `AtomicBoolean(false)`（`receiverRegistered.compareAndSet(false, true)`）保证单次注册；若注册失败则在 `onFailure` 中复位，保留后续重试能力。

### 3. 修复 `rust-core/src/call_aac_eld.rs` 输出缓冲区越界校验缺失与偏移遗漏
`rust-core/src/call_aac_eld.rs`
- 原问题：`AMediaCodec_getOutputBuffer(self.ptr.as_ptr(), index, ptr::null_mut())` 传入 `null` 跳过容量校验，且切片读取时未应用 `info.offset`（同仓库 `aac.rs`、`opus.rs` 与 `audio_selfcheck.rs` 均校验 `&mut capacity` 并使用 `buffer.add(offset)`）。
- 修复：传入 `&mut capacity`，严格校验 `offset.checked_add(size).is_none_or(|end| end > capacity)`，并从 `buffer.add(offset)` 读取有效载荷。

### 4. 优化 `DexCarRepo.restoreDiskLogTail()` 内存峰值并加固写入自愈
`app/src/main/java/io/github/q1029436821/dexcar/session/DexCarRepo.kt`
- 原问题：`restoreDiskLogTail()` 通过 `file.readLines().takeLast(DISK_LOG_TAIL_LINES)` 将整个日志文件一次性读入内存；`appendDiskLog()` 写入异常后未重置已损坏的 `diskLogWriter`。
- 修复：改为 `file.useLines` 配合定长 `ArrayDeque<String>(DISK_LOG_TAIL_LINES)` 流式读取尾部，启动内存从 $O(\text{文件大小})$ 降至 $O(\text{尾部行数})$；在 `appendDiskLog()` 的 `onFailure` 中关闭并清空 `diskLogWriter` 与 `diskLogBytes`，使磁盘日志在瞬态异常后可自动重建恢复。

### 5. 修复 `SpikeShellService` 子进程流 FD 泄漏
`app/src/main/java/io/github/q1029436821/dexcar/spike/SpikeShellService.kt`
- 在 `cleanupStaleOverlayTasksLocked()`（`dumpsys` 与 `am force-stop`）及 `writeOverlaySetting()`（`settings put/delete`）中补全 `finally` 关闭 `inputStream` 与 `errorStream`，防止异常或超时路径泄漏文件描述符。

### 6. 修复 `CarPlayBluetoothMarker` 吞掉线程中断状态
`app/src/main/java/io/github/q1029436821/dexcar/iap2/CarPlayBluetoothMarker.kt`
- `awaitRetry` 中 `catch (_: InterruptedException) { }` 清除中断标志，已补充 `Thread.currentThread().interrupt()` 保留中断语义。

### 7. 加固 3 处 `unregisterReceiver` 调用安全性
- `app/src/main/java/io/github/q1029436821/dexcar/carui/CarHomeScreen.kt`：补充 `var registered = false` 状态标志，并以 `runCatching` 包裹注册与反注册，防止注册失败时在 `onDispose` 崩溃。
- `app/src/main/java/io/github/q1029436821/dexcar/bluetooth/BtProfiles.kt`：`close()` 中将 `app.unregisterReceiver(receiver)` 包裹在 `runCatching` 内，防止 `IllegalArgumentException` 阻断后续 `headset` proxy 释放。
- `app/src/main/java/io/github/q1029436821/dexcar/carui/CarUiCaster.kt`：`finally` 中将 `app.unregisterReceiver(receiver)` 包裹在 `runCatching` 内，防止掩盖原始异常。

### 8. 消除 4 处不安全的 `!!` 非空断言
- `app/src/main/java/io/github/q1029436821/dexcar/carui/CarUiSettings.kt`：`p.getString(...)!!` 改为 `?: CarThemeMode.AUTO.name`。
- `app/src/main/java/io/github/q1029436821/dexcar/iap2/MfiCertificateCache.kt`：`remove()` 与 `remember()` 中先绑定 `val store = prefs(context)` 再判空使用，移除 2 处 `prefs(context)!!`。
- `app/src/main/java/io/github/q1029436821/dexcar/navigation/LinkPayload.kt`：`t.chunks.forEach { out.write(it!!) }` 改为 `t.chunks.forEach { it?.let(out::write) }`。

### 9. 调整 `gradle.properties` JVM 堆上限 & 递增版本号
- `gradle.properties`：`org.gradle.jvmargs` 由 `-Xmx20g` 调整为 `-Xmx6g`，避免在常见 CI（`ubuntu-latest`）或开发机上因申请内存过高启动失败。
- `version.properties`：版本递增为 `0.3.0.57`（`versionCode=30057`）。

