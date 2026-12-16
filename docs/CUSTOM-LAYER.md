# 定制层清单（基线：官方 v0.1.0.659）

本树 = 官方 `v0.1.0.659` 源码 + 下面 5 处代码改动，其余文件与上游逐字节一致。
上游一变就**整包替换**，然后照本文件把这 5 处补回来，不做逐文件长期打补丁。

## 一、代码改动（5 处）

| 文件 | 改什么 | 为什么 |
| --- | --- | --- |
| `version.properties` | `versionName` / `versionCode` | 本包为 `0.1.0.660 / 10756`，要压过已装的 614（10710） |
| `app/build.gradle.kts` | `defaultConfig` 里加 `buildConfigField("boolean", "CUSTOM_BUILD", "true")` | 定制构建不自动查官方更新 |
| `.../update/UpdateChecker.kt` | `shouldAutoCheck()` 首行 `if (BuildConfig.CUSTOM_BUILD) return false` | 同上，About 页仍可手动查 |
| `.../headunit/HeadUnitProfile.kt` | 内置 `M11PRO` 档案（`mrkoo_m11pro`），并加进 `builtin` 列表 | 车机没有上游档案；`断HFP/A2DP=false`，避免 HFP 反复断开 |
| `.../session/DexCarRepo.kt` | ①`waitForSystemCarLife` 改 suspend，新增 `requestSystemCarLifeEntry` 拉起三星车联无线页；②系统车联预热画布跟随缓存的车机尺寸 | ①不拉入口 CarLife+ 引擎不启动，7240 一直 refused；②落 1920×1080 会让 CarLife+ 按 1080p 编码，车机 1280×720 开面后黑屏一秒退回「正在连接」 |

## 二、不入库材料

| 文件 | 来源 |
| --- | --- |
| `keystore.properties` | 指向 `C:/Users/10294/.android/debug.keystore`，alias `androiddebugkey`，密码 `android`（路径用正斜杠，反斜杠会被 properties 当转义） |
| `app/src/main/jniLibs/arm64-v8a/libdexcar_core.so`<br>`app/src/main/jniLibs/arm64-v8a/libandroidx.graphics.path.so` | 从对应官方 release APK 的 `lib/arm64-v8a/` 原样解出，本机没有可用的 Rust 交叉工具链 |

## 三、全量更新五步

1. 下载 `https://github.com/q1029436821/DexCar/archive/refs/tags/v<版本>.zip`，解压成新树；
2. 从同版本 release APK 里解出 `lib/arm64-v8a/*.so` 放进 `app/src/main/jniLibs/arm64-v8a/`；
3. 写 `keystore.properties`；
4. 按上表补 5 处代码改动（`versionCode` 取官方值 +1）；
5. 构建：`gradle :app:assembleRelease "-Pdexcar.officialBuild=true"`。

## 四、什么时候该全量更新

- 上游有通话、iAP2、AirPlay 相关修复（本项目的主战场）；
- 本树改动超过 5 处，或出现「改了这里坏了那里」；
- 上游版本跨过 3 个以上小版本。

## 五、反面教材

603–612 那套是在 594 上手改十余轮，导致源码树无法回滚、通话链路缺失、HFP 策略反复。
结论：定制只允许「薄薄一层」，任何需要改协议实现的诉求，先看上游是否已经做了。
