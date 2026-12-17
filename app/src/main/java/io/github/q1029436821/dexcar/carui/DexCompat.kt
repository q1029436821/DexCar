package io.github.q1029436821.dexcar.carui

import android.content.Context
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * DeX 副屏上的应用兼容性覆盖。
 *
 * 部分应用（典型如百度地图）在 manifest 中声明 resizeableActivity=false，并在进入
 * 导航页时主动 setRequestedOrientation(PORTRAIT)。此时即使副屏已设置
 * ignore-orientation-request=true，系统仍会按手机竖屏尺寸把它放进居中的窄条窗口
 * （size compat mode）。Android 的 FORCE_RESIZE_APP 兼容性覆盖能让它在全屏任务里
 * 使用整块副屏尺寸；该覆盖会重启目标进程，因此必须在副屏桌面启动、目标应用打开前写入。
 *
 * 覆盖属于系统状态，用独立日志记录“只恢复自己改过的包”，退出/崩溃后都会还原。
 */
internal object DexCompat {
    const val FORCE_RESIZE_APP_ID = 174042936
    private const val TAG = "DEX-COMPAT"
    private const val FILE = "dex-compat.journal"
    private const val VERSION = "v1"

    /**
     * 已知会在长屏上强制竖屏、或按手机竖屏任务尺寸（如 1332x2188）打开的应用；
     * 按包名逐个启用，避免影响其它应用。仅对已安装的包生效。
     */
    val FORCE_RESIZE_PACKAGES = listOf(
        "com.baidu.BaiduMap",
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.autonavi.minimap",
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.xingin.xhs",
        "com.taobao.taobao",
        "com.eg.android.AlipayGphone",
        "com.ximalaya.ting.android",
    )

    internal enum class OverrideState { DEFAULT, ENABLED, DISABLED }

    private data class Entry(val packageName: String, val original: OverrideState)

    @Volatile private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    private fun file(): File? = appCtx?.let { File(it.filesDir, FILE) }

    private fun serialize(entry: Entry): String = listOf(
        VERSION,
        entry.packageName,
        when (entry.original) {
            OverrideState.DEFAULT -> "default"
            OverrideState.ENABLED -> "enabled"
            OverrideState.DISABLED -> "disabled"
        },
    ).joinToString("|")

    /**
     * 从 `dumpsys platform_compat` 解析 FORCE_RESIZE_APP 对该包的覆盖状态。
     * null 表示输出格式不符（调用方必须放弃修改）；DEFAULT 表示没有包级覆盖。
     */
    internal fun parseOverrideState(
        dump: String,
        packageName: String,
        changeId: Int = FORCE_RESIZE_APP_ID,
    ): OverrideState? {
        val line = dump.lineSequence().firstOrNull { it.contains("ChangeId($changeId;") }
            ?: return null
        val map = Regex("""packageOverrides=\{([^}]*)\}""").find(line)?.groupValues?.get(1)
            ?: return OverrideState.DEFAULT
        val raw = map.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .firstOrNull { it.startsWith("$packageName=") }
            ?.substringAfter('=', "")
            ?: return OverrideState.DEFAULT
        return when (raw) {
            "true" -> OverrideState.ENABLED
            "false" -> OverrideState.DISABLED
            "", "null" -> OverrideState.DEFAULT
            else -> null
        }
    }

    @Synchronized
    private fun load(): List<Entry>? {
        val f = file() ?: return null
        if (!f.exists()) return emptyList()
        val lines = runCatching { f.readLines() }.getOrElse {
            DexCarRepo.log("$TAG: 日志读取失败 ${it.message}")
            return null
        }
        val entries = mutableListOf<Entry>()
        for (raw in lines) {
            if (raw.isBlank()) continue
            val p = raw.split("|")
            if (p.size != 3 || p[0] != VERSION || p[1].isBlank()) {
                DexCarRepo.log("$TAG: 忽略无法识别的记录行")
                continue
            }
            val original = when (p[2]) {
                "default" -> OverrideState.DEFAULT
                "enabled" -> OverrideState.ENABLED
                "disabled" -> OverrideState.DISABLED
                else -> null
            }
            if (original == null) {
                DexCarRepo.log("$TAG: 忽略无法识别的覆盖状态")
                continue
            }
            entries += Entry(p[1], original)
        }
        return entries.distinctBy { it.packageName }
    }

    @Synchronized
    private fun save(entries: List<Entry>): Boolean {
        val f = file() ?: return false
        return runCatching {
            if (entries.isEmpty()) return f.delete() || !f.exists()
            val tmp = File(f.parentFile, "$FILE.tmp")
            val text = entries.joinToString("\n") { serialize(it) } + "\n"
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray())
                out.flush()
                out.fd.sync()
            }
            runCatching {
                Files.move(
                    tmp.toPath(), f.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            }.getOrElse {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.getOrElse {
            DexCarRepo.log("$TAG: 日志写入失败 ${it.message}")
            false
        }
    }

    @Synchronized
    private fun append(entry: Entry): Boolean {
        val f = file() ?: return false
        return runCatching {
            FileOutputStream(f, true).use { out ->
                out.write((serialize(entry) + "\n").toByteArray())
                out.flush()
                out.fd.sync()
            }
            true
        }.getOrElse {
            DexCarRepo.log("$TAG: 追加记录失败 ${it.message}")
            false
        }
    }

    private suspend fun readDump(): String? {
        val r = runCatching { ShizukuTools.exec("dumpsys platform_compat", 6_000) }.getOrNull()
            ?: return null
        if (r.code != 0) return null
        return r.out
    }

    private suspend fun installed(packageName: String): Boolean {
        val r = runCatching { ShizukuTools.exec("pm path $packageName", 3_000) }.getOrNull()
            ?: return false
        return r.code == 0 && r.out.contains("package:")
    }

    private suspend fun runCompat(action: String, packageName: String): Boolean {
        val r = runCatching {
            ShizukuTools.exec("am compat $action $FORCE_RESIZE_APP_ID $packageName", 5_000)
        }.getOrNull() ?: return false
        if (r.code != 0) {
            DexCarRepo.log(
                "$TAG: am compat $action $packageName 失败 exit=${r.code} " +
                    "err=${r.err.take(120)}",
            )
            return false
        }
        return true
    }

    /**
     * 在副屏桌面启动前写入 FORCE_RESIZE_APP。返回可直接追加到 DEX prepare 日志的多行文本。
     */
    suspend fun prepare(): String {
        val out = StringBuilder()
        val stale = restoreJournal("启动前清理残留")
        if (stale.isNotBlank()) out.append("$TAG: $stale\n")

        val initialDump = readDump()
        if (initialDump == null) {
            DexCarRepo.log("$TAG: 读取 platform_compat 失败，跳过兼容性覆盖")
            out.append("$TAG: platform_compat 读取失败，跳过\n")
            return out.toString()
        }
        var dump: String = initialDump
        for (pkg in FORCE_RESIZE_PACKAGES) {
            if (!installed(pkg)) {
                DexCarRepo.log("$TAG: $pkg 未安装，跳过")
                continue
            }
            val state = parseOverrideState(dump, pkg)
            if (state == null) {
                DexCarRepo.log("$TAG: $pkg 覆盖状态无法识别，跳过")
                continue
            }
            if (state == OverrideState.ENABLED) {
                DexCarRepo.log("$TAG: $pkg FORCE_RESIZE_APP 已由外部启用，保持不动")
                out.append("$TAG: $pkg already enabled by external\n")
                continue
            }
            val original = state
            // 先落盘再改系统状态；写入失败就绝不改。
            if (!append(Entry(pkg, original))) {
                DexCarRepo.log("$TAG: $pkg 写恢复日志失败，跳过")
                continue
            }
            val ok = runCompat("enable", pkg)
            var afterDump = if (ok) readDump() else null
            val applied = afterDump != null && parseOverrideState(afterDump, pkg) == OverrideState.ENABLED
            if (!applied) {
                if (!ok) {
                    // am compat enable 明确失败：撤回预写记录，避免留下无效日志。
                    DexCarRepo.log("$TAG: $pkg 启用 FORCE_RESIZE_APP 失败，移除恢复记录")
                    save(load()?.filterNot { it.packageName == pkg } ?: emptyList())
                } else {
                    // 命令成功但回读失败：保留记录，交给后续还原兜底。
                    DexCarRepo.log("$TAG: $pkg 启用 FORCE_RESIZE_APP 后回读校验失败，保留恢复记录")
                }
                out.append("$TAG: $pkg enable failed\n")
                continue
            }
            dump = afterDump!!
            DexCarRepo.log("$TAG: $pkg FORCE_RESIZE_APP=1 original=${original.name}")
            out.append("$TAG: $pkg FORCE_RESIZE_APP=1 original=${original.name}\n")
        }
        return out.toString()
    }

    /** 会话正常结束时还原本次/残留的覆盖。 */
    suspend fun restore(): String = restoreJournal("会话还原")

    private suspend fun restoreJournal(reason: String): String {
        val entries = load()
        if (entries == null) {
            DexCarRepo.log("$TAG: $reason 读取恢复日志失败")
            return "$reason 读取失败"
        }
        if (entries.isEmpty()) return "$reason 无记录"
        val kept = mutableListOf<Entry>()
        var restored = 0
        for (entry in entries) {
            if (restoreOne(entry)) restored++ else kept += entry
        }
        val cleared = save(kept)
        val summary = "$reason 已恢复=$restored 保留=${kept.size} 写盘=$cleared"
        DexCarRepo.log("$TAG: $summary")
        return summary
    }

    private suspend fun restoreOne(entry: Entry): Boolean {
        val pkg = entry.packageName
        if (!installed(pkg)) {
            DexCarRepo.log("$TAG: $pkg 已卸载，清理覆盖记录")
            return true
        }
        val action = if (entry.original == OverrideState.DISABLED) "disable" else "reset"
        if (!runCompat(action, pkg)) return false
        val after = readDump()?.let { parseOverrideState(it, pkg) }
        val ok = when (entry.original) {
            OverrideState.DEFAULT -> after == OverrideState.DEFAULT
            OverrideState.DISABLED -> after == OverrideState.DISABLED
            OverrideState.ENABLED -> after == OverrideState.ENABLED
        }
        if (ok) {
            DexCarRepo.log("$TAG: $pkg 已还原（$action，original=${entry.original.name}）")
        } else {
            DexCarRepo.log("$TAG: $pkg 还原校验不符 action=$action after=$after，保留记录")
        }
        return ok
    }
}
