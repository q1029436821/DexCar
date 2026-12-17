package io.github.q1029436821.dexcar.carui

import android.content.Context
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ExecResult
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        // 地图 / 出行
        "com.baidu.BaiduMap",
        "com.autonavi.minimap",
        "com.baidu.carlife.samsung",
        "com.tencent.qt.qtl",
        "com.tmri.app.main",
        "com.umetrip.android.msky.app",
        // 社交 / 视频 / 音乐 / 阅读
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "com.ss.android.ugc.aweme",
        "com.ss.android.ugc.aweme.lite",
        "com.ss.android.yumme.video",
        "tv.danmaku.bili",
        "com.xingin.xhs",
        "com.sina.weibo",
        "com.zhihu.android",
        "com.douban.frodo",
        "com.coolapk.market",
        "com.deepseek.chat",
        "com.netease.cloudmusic",
        "com.tencent.qqmusic",
        "com.kugou.android",
        "com.luna.music",
        "com.xs.fm",
        "com.ximalaya.ting.android",
        "bubei.tingshu",
        // 购物 / 生活服务 / 网盘 / 工具
        "com.taobao.taobao",
        "com.taobao.idlefish",
        "com.tmall.wireless",
        "com.jingdong.app.mall",
        "com.xunmeng.pinduoduo",
        "com.sankuai.meituan",
        "com.dianping.v1",
        "com.smile.gifmaker",
        "com.kuaishou.nebula",
        "com.ss.android.auto",
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.android.bankabc",
        "com.bankcomm.Bankcomm",
        "com.chinamworld.main",
        "com.sinovatech.unicom.ui",
        "com.greenpoint.android.mc10086.activity",
        "com.xunlei.downloadprovider",
        "com.quark.clouddrive",
        "com.baidu.netdisk.samsung",
        "cn.wps.moffice_eng",
        "com.alibaba.android.rimet",
    )

    internal enum class OverrideState { DEFAULT, ENABLED, DISABLED }

    private data class Entry(val packageName: String, val original: OverrideState)

    @Volatile private var appCtx: Context? = null
    /** 串行化 prepare/restore，避免退出清理与启动覆盖并发交叉执行。 */
    private val opLock = Mutex()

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

    private suspend fun execOrNull(command: String, timeoutMs: Long): ExecResult? = try {
        ShizukuTools.exec(command, timeoutMs)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun readDump(): String? {
        val r = execOrNull("dumpsys platform_compat", 6_000) ?: return null
        if (r.code != 0) return null
        return r.out
    }

    internal fun parseInstalledPackages(out: String): Set<String> =
        out.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** 一次 `pm list packages` 取代每个包串行 `pm path`，避免 DeX 启动/退出被拖慢。 */
    private suspend fun installedPackages(): Set<String>? {
        val r = execOrNull("pm list packages", 5_000) ?: return null
        if (r.code != 0) return null
        return parseInstalledPackages(r.out)
    }

    private val safePackage = Regex("""[A-Za-z0-9_.]+""")

    /**
     * 一次 shell 批量执行多个 `am compat`，避免二十多个应用逐个拉起 `am` 把启动/退出拖慢十几秒。
     * 返回确认成功的包集合；命令超时/无法解析的包一律视为失败，由调用方保留恢复记录兜底。
     */
    private suspend fun runCompatBatch(action: String, packages: List<String>): Set<String> {
        val valid = packages.filter { safePackage.matches(it) }
        if (valid.isEmpty()) return emptySet()
        val script = buildString {
            for (pkg in valid) {
                append("echo @@PKG:").append(pkg).append('\n')
                append("am compat ").append(action).append(' ').append(FORCE_RESIZE_APP_ID)
                    .append(' ').append(pkg).append(" 2>&1\n")
                append("echo @@RC:$?\n")
            }
        }
        val timeout = (6_000L + valid.size * 800L).coerceAtMost(30_000L)
        val r = execOrNull(script, timeout) ?: return emptySet()
        val ok = HashSet<String>(valid.size)
        var current: String? = null
        var rc: Int? = null
        fun settle() {
            val pkg = current
            if (pkg != null && rc == 0) ok += pkg
            current = null
            rc = null
        }
        for (raw in r.out.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("@@PKG:")) {
                settle()
                current = line.removePrefix("@@PKG:")
            } else if (line.startsWith("@@RC:")) {
                rc = line.removePrefix("@@RC:").toIntOrNull()
                settle()
            }
        }
        settle()
        for (pkg in valid) {
            if (pkg !in ok) {
                DexCarRepo.log(
                    "$TAG: am compat $action $pkg 失败或未确认 exit=${r.code} " +
                        "err=${r.err.take(120)}",
                )
            }
        }
        return ok
    }

    /**
     * 在副屏桌面启动前写入 FORCE_RESIZE_APP。返回可直接追加到 DEX prepare 日志的多行文本。
     *
     * 流程：一次 dumpsys 读全部原状态 → 一次 pm list 判断安装 → 逐包预写日志并 enable
     * → 一次 dumpsys 统一回读校验。把原先 10 次 pm path + 20 次 dumpsys 降到 2 次左右，
     * 同时避免在取消时继续逐包操作。
     */
    suspend fun prepare(): String = opLock.withLock { prepareLocked() }

    private suspend fun prepareLocked(): String {
        val out = StringBuilder()
        val stale = restoreJournal("启动前清理残留")
        if (stale.isNotBlank()) out.append("$TAG: $stale\n")

        val initialDump = readDump()
        if (initialDump == null) {
            DexCarRepo.log("$TAG: 读取 platform_compat 失败，跳过兼容性覆盖")
            out.append("$TAG: platform_compat 读取失败，跳过\n")
            return out.toString()
        }
        val installedSet = installedPackages()
        if (installedSet == null) {
            DexCarRepo.log("$TAG: 读取已安装应用列表失败，跳过兼容性覆盖")
            out.append("$TAG: 已安装应用列表读取失败，跳过\n")
            return out.toString()
        }

        val planned = ArrayList<Pair<String, OverrideState>>(FORCE_RESIZE_PACKAGES.size)
        for (pkg in FORCE_RESIZE_PACKAGES) {
            if (pkg !in installedSet) continue
            val state = parseOverrideState(initialDump, pkg)
            if (state == null) {
                DexCarRepo.log("$TAG: $pkg 覆盖状态无法识别，跳过")
                continue
            }
            if (state == OverrideState.ENABLED) {
                DexCarRepo.log("$TAG: $pkg FORCE_RESIZE_APP 已由外部启用，保持不动")
                out.append("$TAG: $pkg already enabled by external\n")
                continue
            }
            // 先落盘再改系统状态；写入失败就绝不改。
            if (!append(Entry(pkg, state))) {
                DexCarRepo.log("$TAG: $pkg 写恢复日志失败，跳过")
                continue
            }
            planned += pkg to state
        }
        val enabled = ArrayList<Pair<String, OverrideState>>(planned.size)
        if (planned.isNotEmpty()) {
            val okSet = runCompatBatch("enable", planned.map { it.first })
            val failed = planned.filter { it.first !in okSet }.map { it.first }.toSet()
            for ((pkg, state) in planned) {
                if (pkg in okSet) {
                    enabled += pkg to state
                } else {
                    out.append("$TAG: $pkg enable failed\n")
                }
            }
            if (failed.isNotEmpty()) {
                // 失败包撤回预写记录，避免留下无效日志；读日志失败时绝不覆盖。
                load()?.let { current ->
                    save(current.filterNot { entry -> entry.packageName in failed })
                }
            }
        }
        if (planned.isNotEmpty() && enabled.isEmpty()) {
            DexCarRepo.log("$TAG: 本次没有成功启用任何 FORCE_RESIZE_APP")
        }

        if (enabled.isNotEmpty()) {
            val afterDump = readDump()
            if (afterDump == null) {
                DexCarRepo.log("$TAG: 批量回读 platform_compat 失败，保留恢复记录")
                for ((pkg, _) in enabled) out.append("$TAG: $pkg enable readback failed\n")
            } else {
                for ((pkg, original) in enabled) {
                    val after = parseOverrideState(afterDump, pkg)
                    if (after == OverrideState.ENABLED) {
                        DexCarRepo.log("$TAG: $pkg FORCE_RESIZE_APP=1 original=${original.name}")
                        out.append("$TAG: $pkg FORCE_RESIZE_APP=1 original=${original.name}\n")
                    } else {
                        // 命令成功但回读不匹配：保留恢复记录，交给后续还原兜底。
                        DexCarRepo.log("$TAG: $pkg 启用 FORCE_RESIZE_APP 后回读校验失败 after=$after，保留恢复记录")
                        out.append("$TAG: $pkg enable failed after=$after\n")
                    }
                }
            }
        }
        return out.toString()
    }

    /** 会话正常结束时还原本次/残留的覆盖。 */
    suspend fun restore(): String = opLock.withLock { restoreJournal("会话还原") }

    private suspend fun restoreJournal(reason: String): String {
        val entries = load()
        if (entries == null) {
            DexCarRepo.log("$TAG: $reason 读取恢复日志失败")
            return "$reason 读取失败"
        }
        if (entries.isEmpty()) return "$reason 无记录"
        val installedSet = installedPackages()
        val candidates = ArrayList<Entry>(entries.size)
        val kept = mutableListOf<Entry>()
        var restored = 0
        val resetPkgs = ArrayList<String>(entries.size)
        val disablePkgs = ArrayList<String>(entries.size)
        for (entry in entries) {
            if (installedSet != null && entry.packageName !in installedSet) {
                DexCarRepo.log("$TAG: ${entry.packageName} 已卸载，清理覆盖记录")
                restored++
                continue
            }
            if (entry.original == OverrideState.DISABLED) disablePkgs += entry.packageName
            else resetPkgs += entry.packageName
        }
        val restoredOk = runCompatBatch("reset", resetPkgs) + runCompatBatch("disable", disablePkgs)
        for (entry in entries) {
            if (installedSet != null && entry.packageName !in installedSet) continue
            if (entry.packageName in restoredOk) {
                candidates += entry
            } else {
                // 命令失败保留记录，后续会话/启动前清理再试。
                kept += entry
            }
        }
        if (candidates.isNotEmpty()) {
            val afterDump = readDump()
            if (afterDump == null) {
                DexCarRepo.log("$TAG: $reason 批量回读 platform_compat 失败，保留=${candidates.size}")
                kept += candidates
            } else {
                for (entry in candidates) {
                    val after = parseOverrideState(afterDump, entry.packageName)
                    val ok = when (entry.original) {
                        OverrideState.DEFAULT -> after == OverrideState.DEFAULT
                        OverrideState.DISABLED -> after == OverrideState.DISABLED
                        OverrideState.ENABLED -> after == OverrideState.ENABLED
                    }
                    if (ok) {
                        restored++
                        val action = if (entry.original == OverrideState.DISABLED) "disable" else "reset"
                        DexCarRepo.log("$TAG: ${entry.packageName} 已还原（$action，original=${entry.original.name}）")
                    } else {
                        DexCarRepo.log(
                            "$TAG: ${entry.packageName} 还原校验不符 after=$after original=${entry.original.name}，保留记录",
                        )
                        kept += entry
                    }
                }
            }
        }
        val finalKept = kept.distinctBy { it.packageName }
        val cleared = save(finalKept)
        val summary = "$reason 已恢复=$restored 保留=${finalKept.size} 写盘=$cleared"
        DexCarRepo.log("$TAG: $summary")
        return summary
    }
}
