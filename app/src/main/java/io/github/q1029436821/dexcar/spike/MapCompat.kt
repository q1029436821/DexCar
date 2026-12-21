package io.github.q1029436821.dexcar.spike

import android.content.Context
import android.content.SharedPreferences
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools

/**
 * 让竖屏锁定的 App（高德手机版）在副屏上横屏铺满 —— cardeck 的 `AppOrientationCompat` 方案。
 *
 * 两个 AOSP 标准 ChangeId（Android 14+ `ActivityInfo`，由 LetterboxUiController 消费）：
 *  - `OVERRIDE_UNDEFINED_ORIENTATION_TO_NOSENSOR` = 265451093
 *  - `OVERRIDE_ANY_ORIENTATION`               = 265464455
 *
 * 实测（本机 Android 17 / HyperOS 4，shell 身份）：
 *  - 两条 `am compat enable` 后，高德手机版从 590×720 竖条变成 1920×720 全屏横屏；
 *  - `am compat` 是**持久系统覆盖**，会立刻杀掉目标应用（所以必须先 enable、再 force-stop/启动）；
 *  - 不用时必须 `disable`，否则用户手机上的高德也会一直横屏（cardeck 是会话结束统一复原）。
 *
 * 覆盖前先把包名写入 SharedPreferences（commit 同步落盘）：进程被强停/崩溃来不及执行
 * disable 时，下一次启动自愈（[restoreStale]）会按记录把残留覆盖关掉，避免影响手机主屏。
 *
 * 注意：cardeck 文档里提到 user build + 非 debuggable 应用可能被 PlatformCompat 拒绝
 * （`Cannot override a change on a non-debuggable app and user build.`）；本机实测放行。
 * 失败时把原始输出写进报告，不要静默。
 */
object MapCompat {
    private const val TAG = "MAP-COMPAT"
    private const val PREFS = "dexcar-map-compat"
    private const val KEY_ACTIVE = "active_packages"
    private const val CHANGE_UNDEFINED_TO_NOSENSOR = 265451093L
    private const val CHANGE_ANY_ORIENTATION = 265464455L
    private val safePackage = Regex("""[A-Za-z0-9_.]+""")

    @Volatile private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    private fun loadActive(): Set<String> =
        prefs?.getStringSet(KEY_ACTIVE, emptySet())?.filter { safePackage.matches(it) }?.toSet().orEmpty()

    private fun saveActive(packages: Set<String>) {
        val p = prefs ?: return
        if (!p.edit().putStringSet(KEY_ACTIVE, packages).commit()) {
            DexCarRepo.log("$TAG: 写入覆盖记录失败 size=${packages.size}")
        }
    }

    suspend fun enable(pkg: String): String {
        if (!ShizukuTools.isReady) return "Shizuku 未就绪，跳过 am compat"
        if (!safePackage.matches(pkg)) return "非法包名，跳过 am compat: $pkg"
        // 先落盘意图再改系统：即使 enable 后立刻被杀，下次启动也能按记录 disable。
        saveActive(loadActive() + pkg)
        val (text, changed) = runCommands(pkg, play = true)
        if (!changed) saveActive(loadActive() - pkg)
        return text
    }

    suspend fun disable(pkg: String): String {
        if (!ShizukuTools.isReady) return "Shizuku 未就绪，跳过 am compat"
        if (!safePackage.matches(pkg)) {
            saveActive(loadActive() - pkg)
            return "非法包名，跳过 am compat: $pkg"
        }
        val (text, ok) = runCommands(pkg, play = false)
        if (ok) saveActive(loadActive() - pkg)
        return text
    }

    /**
     * 启动自愈：把上次异常退出遗留的覆盖全部 disable。成功移除记录，失败保留待下次重试。
     */
    suspend fun restoreStale(reason: String): String {
        val active = loadActive()
        if (active.isEmpty()) return "$reason 无记录"
        if (!ShizukuTools.isReady) return "$reason 跳过：Shizuku 未就绪 保留=${active.size}"
        var restored = 0
        val kept = LinkedHashSet<String>()
        for (pkg in active) {
            val (_, ok) = runCommands(pkg, play = false)
            if (ok) {
                restored++
                DexCarRepo.log("$TAG: $reason 已还原 $pkg")
            } else {
                kept += pkg
            }
        }
        saveActive(kept)
        val summary = "$reason 已恢复=$restored 保留=${kept.size}"
        DexCarRepo.log("$TAG: $summary")
        return summary
    }

    private suspend fun runCommands(pkg: String, play: Boolean): Pair<String, Boolean> {
        val action = if (play) "enable" else "disable"
        val first = ShizukuTools.exec("am compat $action $CHANGE_UNDEFINED_TO_NOSENSOR $pkg", 6_000)
        val second = ShizukuTools.exec("am compat $action $CHANGE_ANY_ORIENTATION $pkg", 6_000)
        val changed = first.code == 0 || second.code == 0
        val ok = first.code == 0 && second.code == 0
        val text = "am compat $action $pkg → exit=${first.code}/${second.code} " +
            "out=${(first.out + " | " + second.out).take(400)}"
        return text to (if (play) changed else ok)
    }
}