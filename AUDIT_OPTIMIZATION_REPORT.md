# DexCar 0.3.0.55 源码审查与优化报告

## 交付内容

- 源码版本：0.3.0.55
- versionCode：30055
- 基线：用户上传的 DexCar-source-0.3.0.54.zip
- 本包包含完整源码、原有资源与原生库，并附带本报告。

## 已实施的修改

### 1. 修复 Gradle Wrapper 无法执行的问题

原始压缩包内 `gradlew` 的 Unix 权限为 `0644`，不是可执行文件；仓库的 GitHub Actions 工作流直接执行 `./gradlew`，在 Linux runner 上会因 `Permission denied` 而无法进入测试和构建步骤。

已将 `gradlew` 权限修正为 `0755`，使其可被 CI 和 Linux/macOS 本地环境直接执行。

### 2. 降低 HEVC 转码编码线程空轮询

`CarWithHevcTranscoder` 的编码线程原先以 `dequeueOutputBuffer(..., 0)` 非阻塞轮询，并在无输出时额外 `Thread.sleep(1)`。这会形成持续唤醒的轮询路径。

现改为 `dequeueOutputBuffer(..., 1_000)`，即最多等待 1 ms 获取编码输出，并移除额外的 1 ms sleep。这样在没有编码输出时由 MediaCodec 的有界等待承担节流；有输出时仍立即处理，不额外叠加 sleep。该修改目标是降低空闲轮询和无效唤醒，不宣称已在真实手机上测得功耗降幅。

### 3. 版本号递增

将 `version.properties` 更新为 `0.3.0.55 / 30055`，避免修改后的源码继续沿用原版本标识。

## 已完成的静态验证

- ZIP 完整性检查通过。
- 全部 XML 文件解析通过。
- 全部 JSON 文件解析通过。
- `rust-core/Cargo.toml` TOML 解析通过。
- 全部 Python 工具脚本语法解析通过。
- 仓库现有 Python 测试：2 项通过。
- `gradlew` 权限已验证为 `0755`。

## 未能完成的验证（重要）

当前执行环境没有安装 Rust/Cargo，也没有可用的 Android SDK；Gradle Wrapper 所需的 Gradle 8.10.2 发行包未缓存，且当前环境无法解析外网域名。因此无法在本环境完成：

- Rust `cargo test` / Android arm64 原生库重新编译；
- Gradle Kotlin 编译、Android 单元测试及 APK 构建；
- 真机连接车机、触摸、音视频延迟、温度和功耗验证。

上传源码中原有的 `app/src/main/jniLibs/arm64-v8a/libdexcar_core.so` 已保留，但它不是本次修改后重新编译的产物。

## 审查结论与边界

本次完成了可由当前环境证实的构建入口修复和一个转码空轮询优化，并进行了可运行的静态检查。由于缺少 Rust/Android 构建工具链及网络依赖，不能把这次工作描述为“全部 820 个 Kotlin/Rust 源文件均已完成动态验证”，也不能保证不存在其他潜在逻辑缺陷。该压缩包是经过有限验证的优化源码交付，不是已通过完整 CI 或实车验收的正式 APK。
