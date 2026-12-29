# DexCar 0.3.0.56 源码全量审查与优化报告

## 交付内容

- 源码版本：`0.3.0.56`（`versionCode = 30056`）
- 基线：`DexCar-source-0.3.0.55-optimized.zip`（保留原有 `gradlew` 可执行权限 `0755`、`CarWithHevcTranscoder` 有界等待 `dequeueOutputBuffer(info, 1_000)` 优化及全部资源/原生库）
- 覆盖范围：95 个 Rust 源文件（85,189 行）、717 个 Kotlin 与 4 个 Java 源文件（147,669 行）、31 个 XML、3 个 JSON、1 个 TOML、6 个 Python 工具脚本及 CI/构建配置

## 已实施的 BUG 修复与优化

### 1. 移除 17 个源文件与配置中的 UTF-8 BOM（修复严格 TOML 解析失败）

`rust-core/Cargo.toml` 头部含有 UTF-8 BOM（`EF BB BF`），在标准严格 TOML 解析器（Python `tomllib.load`）下直接报错 `Invalid statement (at line 1, column 1)`；同时另有 16 个 Kotlin/Rust/XML 文件携带 BOM（含 `rust-core/src/pairing.rs`、`MainActivity.kt`、`colors.xml`、`ic_launcher.xml` 等）。已统一移除这 17 个文件的 UTF-8 BOM，严格 TOML/XML 解析全部通过。

### 2. 修复 `DexCarRepo` 磁盘日志运行期无限增长与锁竞争

`app/src/main/java/io/github/q1029436821/dexcar/session/DexCarRepo.kt` 中：
- `diskLog()` 原仅在 `diskLogWriter == null`（进程启动首次打开）时执行一次大小轮转；长驻进程持续运行期间日志文件不会再次轮转，会无限增长。
- `appendDiskLog()` 先调用 `diskLog()` 获取写入器并释放 `diskLogLock`，再重新加锁写入，存在锁重入间隙与关闭后写入竞态。

现新增 `diskLogBytes` 计数（受 `diskLogLock` 保护），将轮转判断与写入统一收敛到单次 `synchronized(diskLogLock)` 内；达到 `DISK_LOG_MAX_BYTES` 时安全关闭旧写入器并触发轮转重建。

### 3. 修复 `SpikeShellService` 子进程超时泄漏与管道死锁风险

`app/src/main/java/io/github/q1029436821/dexcar/spike/SpikeShellService.kt` 中：
- `ensureOverlayPermission()` 原先在读取 `inputStream` / `errorStream` 之前调用 `process.waitFor(4, TimeUnit.SECONDS)`，若命令输出填满管道缓冲将导致阻塞直至超时。已改为先读取输出流再 `waitFor`，超时后调用 `destroy()`。
- `cleanupStaleOverlayTasksLocked()` 中 `dumpsys` 子进程未关闭 `errorStream` 且超时后未销毁；`am force-stop` 子进程超时后亦未销毁。已补全 `errorStream.close()` 与超时 `destroy()`。

### 4. 加固 `rust-core/src/yadea_yuv.rs` 32 位目标下的整数溢出防护

`pack_nv21()` 其他位置均使用 `checked_add`/`checked_mul`，但 `left + column`、`top / 2 + row` 及 `source_column + column` 仍为直接加法。已全部改为 `checked_add(...) ?`，与现有安全风格保持一致。

### 5. 消除 `CarUiCaster` 冗余 `!!` 非空断言

`app/src/main/java/io/github/q1029436821/dexcar/carui/CarUiCaster.kt` 第 1399-1404 行将 `previous` 判空结果与 3 处 `previous!!` 断言合并为 `val matched = fitAttempts[currentTask.taskId]?.takeIf { it.first == signature }`，消除不安全的强制解包。

### 6. 修复 `MusicBridge` 服务为空时的异常控制流

`app/src/main/java/io/github/q1029436821/dexcar/carui/MusicBridge.kt` 第 1231-1234 行原先在 `service == null` 时通过 `ctx!!` 主动抛出 `NullPointerException` 再被 `runCatching` 捕获回退到 `pkg`。已改为前置 `if (ctx == null) pkg else runCatching { ... }.getOrDefault(pkg)`。

### 7. 清理 `YadeaVideo` 冗余异常捕获/重抛

`app/src/main/java/io/github/q1029436821/dexcar/yadea/YadeaVideo.kt` 第 464-473 行存在空转的 `catch (error: Throwable) { throw error }` 与 `try { ... } catch (error: Exception) { throw error }`，已精简移除，保持异常语义不变。

### 8. 修复 `Iap2Bluetooth` 注册失败时的无效反注册

`app/src/main/java/io/github/q1029436821/dexcar/iap2/Iap2Bluetooth.kt` 第 1290-1316 行原先在 `finally` 中无条件调用 `unregisterReceiver(receiver)`，已补充 `var registered = false` 状态标志，仅在注册成功后反注册（与同文件第 1048-1064 行保持一致）。

### 9. 版本号递增

`version.properties` 更新为 `0.3.0.56 / 30056`。

## 需在具备工具链/真机环境进一步验证的风险项（未盲目修改）

1. **`rust-core/src/call_aac_eld.rs`**：`AMediaCodec_getOutputBuffer(self.ptr.as_ptr(), index, ptr::null_mut())` 传入 `null` 跳过容量校验且未应用 `info.offset`（同仓库 `aac.rs` 与 `opus.rs` 均校验 `&mut capacity` 并使用 `buffer.add(info.offset as usize)`）。因涉及 Android NDK 行为差异且当前无 Rust/NDK 编译环境，未直接改动，建议在 CI/真机验证后统一。
2. **`app/src/main/java/io/github/q1029436821/dexcar/shizuku/ShizukuTools.kt`**：`doExec()` 中 `FileInputStream(pfd.fileDescriptor).readBytes()` 在 `process.waitForTimeout(timeoutMs, ...)` 之前同步阻塞，若子进程挂起且不关闭 stdout，超时机制不会生效，且输出大小无上限。建议重构为带字节上限的异步读取线程。
3. **`gradle.properties`**：`org.gradle.jvmargs=-Xmx20g` 高于 GitHub Actions `ubuntu-latest` 常见可用内存，建议视构建机配置调优。
4. **`.github/workflows/android-ci.yml`**：仅执行 `cargo ndk ... build --release`，未运行 `cargo test`；建议补充宿主端 Rust 单元测试步骤。
5. **`app/src/main/AndroidManifest.xml`**：`DexProbeActivity` 声明为 `android:exported="true"`，`AmapLinkDebugReceiver`（受 `DUMP` 权限保护）位于主 Manifest 而非 `src/debug/AndroidManifest.xml`；发布前可按需收敛。
6. **`app/build.gradle.kts`**：`isMinifyEnabled = false`（注释说明为规避 R8 8.5.2 对 `CarUiCaster.monitor` 状态机产生的 `VerifyError`）。

## 已完成的静态验证

- 全部 31 个 XML 文件解析通过，无重复 string 键，中英文（1,100 EN / 1,097 ZH，仅 3 个不可译应用标识键 `app_author`/`app_name`/`app_repo`）格式占位符一致（0 mismatch）。
- 全部 3 个 JSON 文件解析通过，`profiles/headunits.json` 内 10 个 profile ID 唯一。
- `rust-core/Cargo.toml` 严格 TOML 解析通过（已修复原 BOM 报错）。
- 全部 6 个 Python 工具脚本语法编译通过；现有 Python 单元测试 `2/2` 通过。
- `gradlew` 权限保持 `0755`。
- 17 个源码/配置文件的 BOM 已清除；.gitignore 已清理；\tools/build-local.ps1 为兼容 Windows PowerShell 5.1 保留 BOM。

## 后续复核与补充修复

- 修复 SpikeShellService.ensureOverlayPermission() 的超时失效风险：使用后台线程并发排空 stdout/stderr，再 waitFor(4, TimeUnit.SECONDS)；超时后销毁进程并有限等待读线程退出。
- DexCarRepo 磁盘日志计数改为按 UTF-8 实际字节数累计。
- 本地 Android 工具链验证通过：:app:testReleaseUnitTest :app:assembleRelease 构建成功，305 个测试套件、3142 项单元测试全部通过、0 失败。
- 补齐 Rust/Android NDK 工具链后重新编译 `rust-core`（arm64-v8a）：`libdexcar_core.so` 新 SHA-256 为 `A95CE6FC9BF012163EE9ECD6CF32A95FB27F0B67AECDD30A9AB3975E99A5E460`（6,594,824 字节），已确认 ELF64 AArch64、64 个 JNI 导出符号与旧库一致，`yadea_yuv.rs` 的 `checked_add(...)?` 溢出防护已编入。
- 重新打包并签名 `DexCar-0.3.0.56.apk`，通过无线 ADB 覆盖安装到手机（versionCode 30056 / versionName 0.3.0.56），从手机回读 APK 与 `libdexcar_core.so` 校验哈希一致。
- 本机复编记录：`audiopus_sys` 0.2.2 内置 Opus 的 `CMakeLists.txt` 最低版本为 3.1，在 NDK r27 的 CMake 工具链下触发 `CMP0057` 策略错误；已在本地 Cargo 缓存将该第三方文件最低版本调整为 3.6（未改动项目源码）。

## 环境验证边界（重要）

本轮已安装工具链并完成 Rust 原生库重编、APK 重打包与手机安装验证（JDK 17、Android SDK 35、NDK r27、Rust stable、cargo-ndk 4.1.2）。仍**未执行**：
- `rust-core` 宿主端 `cargo test` 全量单元测试；
- 真机车机连接、音视频延迟、温度及功耗测试。

后续改动 `rust-core` 时按 `docs/BUILD.md` 执行 `cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release`，并重新打包 APK 与真机安装验证。
