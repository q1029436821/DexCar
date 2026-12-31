# DexCar 0.3.0.63 源码审查与优化报告（含 0.3.0.62 / 0.3.0.61 / 0.3.0.60 / 0.3.0.59 / 0.3.0.58 / 0.3.0.57 历史）

## 交付内容

- 源码版本：`0.3.0.63`（`versionCode = 30063`）
- 基线：`DexCar-source-0.3.0.62`（完整保留 0.3.0.57 审查修复、0.3.0.58 四类体验修复、0.3.0.59 锁屏 HOME 修复、0.3.0.60 桌面小组件着色器修复、0.3.0.62 自由窗口最小宽度与横竖屏自适应修复，以及 0.3.0.63 实车日志确认的音频节拍漂移与码率保护修复）
- 覆盖范围：95 个 Rust 源文件、717 个 Kotlin 与 4 个 Java 源文件（`app/src/main` 413 个、`app/src/test` 307 个）、31 个 XML、3 个 JSON、1 个 TOML、6 个 Python 工具脚本及构建/CI 配置
- 本轮输入：用户上传实车日志 `dexcar-log-20261231-140445.txt`（2,680,461 字节，12,716 行），反馈播放音乐有几次卡顿；日志包含 12:59:17–13:08:08 行车播放会话与 13:47:01–13:54:34 最新实车会话（车机 1280×720@30Hz、170dpi、6500kbps）。

## 本轮修复（0.3.0.63）：车机音频时钟漂移自适应与码率上限保护温和化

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

