# DexCar

把三星手机的 **Samsung DeX 虚拟显示** 通过无线 CarPlay / AirPlay 链路投射到车机中控屏，并把车机上的触摸、鼠标、按键注入回 DeX 桌面。基于 [HyperCar](https://github.com/fw867/hypercar) 深度定制，以 **GPL-3.0** 开源。

> 本仓库是 HyperCar 的 GPL-3.0 衍生分支：品牌、包名、原生库名与界面已全部重做，上游版权与协议见 [LICENSE](LICENSE) 和 [NOTICE](NOTICE)。

## 功能

- **DeX 投屏**：在手机上创建三星 DeX 虚拟显示，实时编码为 H.264/H.265 并通过无线 CarPlay 协议链路送到车机。分辨率、帧率与逻辑密度跟随车机 `/info` 声明自适应（无声明时可选手动 720P/1080P/1440P），不绑定特定车型或固定 1280×720 画布。
- **车机端悬浮控制条**：DeX 画面上的常驻悬浮面板，提供时钟、音乐控制（封面/上下曲/播放暂停）、导航/音乐/电话/应用快捷入口、返回/桌面/多任务/关闭按键，以及自由窗口应用抽屉。
- **触摸与鼠标注入**：通过 Shizuku 用户服务（shell 身份）向 DeX 虚拟屏注入触摸、鼠标悬停与左/右键事件，带纯逻辑状态机（`DexTouchStateMachine`、`MouseHoverSequence`、`MouseButtonSequence`）和完整 JVM 单测。
- **配置保护 Journal**：修改系统亮度/超时等设置前先落盘原值，异常退出后可恢复。
- **手机端界面**：深色极简车机风（黑底 + 琥珀强调色），连接状态大卡、车机档案、画面参数、诊断日志与更新检查。

## 环境要求

- 手机：Android 12+（arm64-v8a），建议三星 One UI 支持 DeX 的机型
- 车机：支持无线 Apple CarPlay 的接收端
- Shizuku（用于建副屏、注入输入与修改系统设置）
- 构建：JDK 17、Android SDK 35、NDK r27、Rust stable + `aarch64-linux-android` target + `cargo-ndk`

## 构建

```bash
# 1. 编译 Rust 核心层（输出到 app/src/main/jniLibs/arm64-v8a/libdexcar_core.so）
cd rust-core
cargo ndk -t arm64-v8a -o ../app/src/main/jniLibs build --release

# 2. 编译 APK
cd ..
./gradlew :app:assembleRelease -x lintVitalAnalyzeRelease

# 3. 运行 JVM 单元测试
./gradlew :app:testDebugUnitTest
```

Release 签名读取仓库根目录的 `keystore.properties`（不入库）；未配置时输出未签名/调试构建。CI 配置见 `.github/workflows/android-ci.yml`。

## 仓库结构

| 路径 | 说明 |
| --- | --- |
| `app/src/main/java/.../ui` | 手机端 Compose 界面（首页 / 设置 / 诊断 / 关于） |
| `app/src/main/java/.../carui` | DeX 虚拟显示、AirPlay/无线 CarPlay 会话接入、车机悬浮控制条、触摸状态机 |
| `app/src/main/java/.../spike` | Shizuku shell 服务（建副屏、注入事件、设置读写） |
| `app/src/main/java/.../iap2`、`net`、`session` | 无线 CarPlay / iAP2 协议链路与会话编排 |
| `app/src/main/java/.../settings`、`headunit` | 设置存储、车机档案（兼容性特例，分辨率/帧率默认自适应） |
| `rust-core/` | Rust 原生核心（音频/视频/协议栈），JNI 导出类 `RustCoreBridge` |
| `docs/` | 架构、协议与构建文档（部分沿用上游，术语已统一为 DexCar） |

## 开源协议

本项目以 **GNU General Public License v3.0** 发布，详见 [LICENSE](LICENSE)。上游来源与修改声明见 [NOTICE](NOTICE)。
