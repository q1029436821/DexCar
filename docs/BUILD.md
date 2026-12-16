# 构建说明

## 依赖

- JDK 17
- Android SDK 35（compileSdk 35，minSdk 31，targetSdk 34）
- Android NDK r27（cmake-ndk 交叉编译 `audiopus_sys` 会用到）
- Rust stable + `rustup target add aarch64-linux-android` + `cargo-ndk`

## 1. 编译 Rust 核心

```bash
cargo install cargo-ndk --locked
cd rust-core
cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release
```

产物：`app/src/main/jniLibs/arm64-v8a/libdexcar_core.so`（JNI 类为 `io.github.q1029436821.dexcar.core.RustCoreBridge`）。

## 2. 编译 APK

```bash
./gradlew :app:assembleRelease -x lintVitalAnalyzeRelease
```

可选：在仓库根目录放 `keystore.properties`（`storeFile` / `storePassword` / `keyAlias` / `keyPassword`）用于签名，格式见 `keystore.properties.example`。

## 3. 测试

```bash
./gradlew :app:testDebugUnitTest
```

JVM 单测覆盖触摸状态机、鼠标 hover/按键注入序列、DeX 设置 Journal、协议编解码等。

## 4. 本地调试

`./gradlew :app:assembleDebug` 后通过 `adb install -r app/build/outputs/apk/debug/app-debug.apk` 安装。首次启动需授予 Shizuku 权限并允许应用在前台运行。
