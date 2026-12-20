package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import io.github.q1029436821.dexcar.shizuku.shellQuote

/**
 * DeX 连接后的地图可选自动打开（正常版本默认关闭，由用户在设置页选择高德地图/百度地图）。
 *
 * 只负责在副屏以标准全屏方式拉起地图，不再固定到左侧/右侧区域，也不执行 `am task resize`：
 * - 全屏任务由系统任务栏 inset 自动让出底部空间，地图字号/控件保持原生比例；
 * - 用户可正常使用系统返回、主页、多任务键关闭或切换，不会被定时拉回固定区域；
 * - 拉起成功后只触发一次，用户关闭地图回到桌面后不会再次自动打开（重新连接或切换地图才会重新拉起）。
 */
internal object DexAutoMap {
    const val APP_OFF = "off"
    const val APP_AMAP = "amap"
    const val APP_BAIDU = "baidu"
    const val PACKAGE_AMAP = "com.autonavi.minimap"
    const val PACKAGE_BAIDU = "com.baidu.BaiduMap"
    private const val WINDOWING_FULLSCREEN = "1"

    /** 自动地图选项规范化：支持高德地图（amap）、百度地图（baidu），其余一律视为关闭。 */
    fun normalizeApp(value: String?): String = when (value) {
        APP_AMAP, APP_BAIDU -> value
        else -> APP_OFF
    }

    fun packageFor(app: String?): String? = when (normalizeApp(app)) {
        APP_AMAP -> PACKAGE_AMAP
        APP_BAIDU -> PACKAGE_BAIDU
        else -> null
    }

    fun labelFor(app: String?): String = when (normalizeApp(app)) {
        APP_AMAP -> "高德地图"
        APP_BAIDU -> "百度地图"
        else -> "地图"
    }

    data class LaunchResult(val started: Boolean, val notInstalled: Boolean, val detail: String)

    /** 纯逻辑：生成全屏拉起命令（不指定 freeform，不写死窗口位置/大小）。 */
    internal fun launchCommand(displayId: Int, packageName: String, component: String?): String =
        if (component != null) {
            "am start --display $displayId --user 0 --windowingMode $WINDOWING_FULLSCREEN -n ${shellQuote(component)}"
        } else {
            "am start --display $displayId --user 0 --windowingMode $WINDOWING_FULLSCREEN " +
                "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $packageName"
        }

    /** 在副屏以标准全屏方式拉起所选地图。 */
    suspend fun launch(displayId: Int, packageName: String = PACKAGE_BAIDU): LaunchResult {
        val resolve = runCatching {
            ShizukuTools.exec(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                    "-c android.intent.category.LAUNCHER $packageName",
                4_000,
            ).out
        }.getOrDefault("")
        val comp = resolve.lineSequence().map { it.trim() }
            .lastOrNull { it.contains('/') && !it.contains(' ') && it.startsWith(packageName) }
        if (comp == null) {
            val installed = runCatching {
                ShizukuTools.exec("pm list packages $packageName", 3_000).out
            }.getOrDefault("").lineSequence().any { it.trim() == "package:$packageName" }
            if (!installed) {
                return LaunchResult(false, true, "未安装 $packageName")
            }
        }
        val cmd = launchCommand(displayId, packageName, comp)
        val result = runCatching { ShizukuTools.exec(cmd, 8_000) }.getOrNull()
        val out = result?.out.orEmpty()
        val err = result?.err.orEmpty()
        val failed = result == null || result.code != 0 ||
            out.contains("Error:") || out.contains("Error type") ||
            err.contains("Exception", ignoreCase = true) || err.contains("Error", ignoreCase = true)
        val detail = "launch pkg=$packageName display=$displayId comp=${comp ?: "implicit"} " +
            "exit=${result?.code} out=${out.trim().replace('\n', ' ').take(120)} " +
            "err=${err.trim().replace('\n', ' ').take(100)}"
        return LaunchResult(started = !failed, notInstalled = false, detail = detail)
    }
}