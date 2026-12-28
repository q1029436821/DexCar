package io.github.q1029436821.dexcar.carui

import android.content.Context
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ExecResult
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

    /**
     * Android 16 大屏兼容变更（真机 dumpsys platform_compat 实测）：
     * - OVERRIDE_ANY_ORIENTATION：允许大屏/多窗口忽略应用声明的固定方向；
     * - OVERRIDE_ANY_ORIENTATION_TO_USER：按用户侧方向覆盖让应用在横屏窗口重新布局。
     * 两者同时启用后，微信/抖音在 1280x664 全宽任务里渲染完整横屏界面（微信为标题+聊天列表+
     * 底部四栏，抖音为顶部频道+左侧菜单+右侧操作栏），不再缩成手机竖屏或放大画面。
     */
    const val OVERRIDE_ANY_ORIENTATION_ID = 265464455
    const val OVERRIDE_ANY_ORIENTATION_TO_USER_ID = 310816437
    /** 旧版本使用过的方向兼容 ID；新会话不再启用，但日志里出现时必须能照常 reset。 */
    const val LEGACY_UNDEFINED_TO_NOSENSOR_ID = 265451093

    val COMPAT_CHANGE_IDS = listOf(
        FORCE_RESIZE_APP_ID,
        OVERRIDE_ANY_ORIENTATION_ID,
        OVERRIDE_ANY_ORIENTATION_TO_USER_ID,
    )
    private val JOURNAL_CHANGE_IDS = COMPAT_CHANGE_IDS + LEGACY_UNDEFINED_TO_NOSENSOR_ID
    private val ORIENTATION_CHANGE_IDS = setOf(OVERRIDE_ANY_ORIENTATION_ID, OVERRIDE_ANY_ORIENTATION_TO_USER_ID)
    private const val TAG = "DEX-COMPAT"
    private const val FILE = "dex-compat.journal"
    /** v1 旧记录为 3 段（仅 FORCE_RESIZE_APP）；v2 记录带 changeId（兼容读取 v1）。 */
    private const val VERSION_V1 = "v1"
    private const val VERSION = "v2"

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
        // 微信故意不在名单里：给它加 FORCE_RESIZE/OVERRIDE_ANY_ORIENTATION_TO_USER 后，
        // 冷启动会按覆盖后的窗口配置把整个界面放大成「关怀模式」一样的巨型错位布局；
        // 自由窗口本身就能正常显示它的手机竖屏布局，由 DexWindowProfilePolicy 限制宽度即可。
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
        "cn.kuwo.player",
        // 长视频 / 短视频补充（横屏播放与横屏页面布局）
        "com.tencent.qqlive",
        "com.qiyi.video",
        "com.youku.phone",
        "com.hunantv.imgo.activity",
        "com.ss.android.article.video",
        "com.tencent.map",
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

    internal data class Entry(
        val packageName: String,
        val original: OverrideState,
        val changeId: Int = FORCE_RESIZE_APP_ID,
    )

    internal data class CompatTarget(val changeId: Int, val packageName: String)

    internal class CompatBatchResult(
        val ok: Set<CompatTarget>,
        val errors: Map<CompatTarget, String>,
    )

    internal data class CompatPreparePlan(
        val adopted: List<Entry>,
        val cleanup: List<Entry>,
        val dropped: List<Entry>,
        val enable: List<Pair<CompatTarget, OverrideState>>,
        val external: List<CompatTarget>,
        val unreadable: List<CompatTarget>,
        /** 上次清理被打断但系统状态已是记录原值的条目：只清日志，不再重复跑 am compat。 */
        val alreadyRestored: List<Entry> = emptyList(),
    )

    private val PACKAGE_OVERRIDES_REGEX = Regex("""packageOverrides=\{([^}]*)\}""")

    /** 一次解析某个 changeId 的全部包级覆盖，避免 planPrepare 中对 160+ 个目标重复扫描 dumpsys。 */
    private fun parseChangeOverrides(dump: String, changeId: Int): Map<String, OverrideState>? {
        val line = dump.lineSequence().firstOrNull { it.contains("ChangeId($changeId;") }
            ?: return null
        val mapText = PACKAGE_OVERRIDES_REGEX.find(line)?.groupValues?.get(1)
            ?: return emptyMap()
        val result = HashMap<String, OverrideState>()
        for (rawEntry in mapText.split(',')) {
            val entry = rawEntry.trim()
            if (entry.isEmpty()) continue
            val sep = entry.indexOf('=')
            if (sep <= 0) continue
            val pkg = entry.substring(0, sep)
            val state = when (entry.substring(sep + 1)) {
                "true" -> OverrideState.ENABLED
                "false" -> OverrideState.DISABLED
                "", "null" -> OverrideState.DEFAULT
                else -> continue
            }
            result[pkg] = state
        }
        return result
    }

    /**
     * 启动前核对恢复日志与当前系统状态，生成最小操作计划：
     * - 已在日志里且系统回读仍为 ENABLED 的目标直接沿用（不重启进程、不重复写盘）；
     * - 已卸载的清理记录直接丢弃；不再需要/状态不符的旧记录先还原；
     * - 其余目标按当前真实状态记录 original 后启用。
     */
    internal fun planPrepare(
        existing: List<Entry>,
        initialDump: String,
        installedSet: Set<String>,
        packages: List<String> = FORCE_RESIZE_PACKAGES,
        changeIds: List<Int> = COMPAT_CHANGE_IDS,
    ): CompatPreparePlan {
        val installedOrdered = packages.distinct().filter { it in installedSet }
        val configured = installedOrdered.toSet()
        val changeSet = changeIds.toSet()
        val overridesByChange = changeIds.associateWith { parseChangeOverrides(initialDump, it) }
        val states = HashMap<CompatTarget, OverrideState>()
        val unreadable = LinkedHashSet<CompatTarget>()
        for (pkg in installedOrdered) {
            for (changeId in changeIds) {
                val target = CompatTarget(changeId, pkg)
                val map = overridesByChange[changeId]
                val state = if (map == null) null else map[pkg] ?: OverrideState.DEFAULT
                if (state == null) unreadable += target else states[target] = state
            }
        }
        val adopted = ArrayList<Entry>()
        val cleanup = ArrayList<Entry>()
        val dropped = ArrayList<Entry>()
        val alreadyRestored = ArrayList<Entry>()
        for (entry in existing) {
            val target = CompatTarget(entry.changeId, entry.packageName)
            when {
                entry.packageName !in installedSet -> dropped += entry
                target in unreadable -> Unit
                entry.packageName !in configured || entry.changeId !in changeSet -> cleanup += entry
                states[target] == OverrideState.ENABLED -> adopted += entry
                states[target] == entry.original -> alreadyRestored += entry
                else -> cleanup += entry
            }
        }
        val adoptedTargets = adopted.map { CompatTarget(it.changeId, it.packageName) }.toSet()
        val existingByTarget = existing.associateBy { CompatTarget(it.changeId, it.packageName) }
        val enable = ArrayList<Pair<CompatTarget, OverrideState>>()
        val external = ArrayList<CompatTarget>()
        for (pkg in installedOrdered) {
            for (changeId in changeIds) {
                val target = CompatTarget(changeId, pkg)
                val state = states[target] ?: continue
                if (target in adoptedTargets) continue
                val prior = existingByTarget[target]
                if (prior != null) {
                    // 旧记录待清理后重新启用，沿用旧记录里的 original，避免丢失更早的原状态。
                    enable += target to prior.original
                } else if (state == OverrideState.ENABLED) {
                    external += target
                } else {
                    enable += target to state
                }
            }
        }
        return CompatPreparePlan(adopted, cleanup, dropped, enable, external, unreadable.toList(), alreadyRestored)
    }

    @Volatile private var appCtx: Context? = null
    /** 本次会话已确认启用横屏方向覆盖的包（全宽/全屏时这些包会按横屏重新布局）。 */
    @Volatile private var orientationOverridden: Set<String> = emptySet()

    /** 本次会话是否已为该包启用横屏方向覆盖。 */
    fun hasOrientationOverride(packageName: String): Boolean = packageName in orientationOverridden

    private fun changeName(changeId: Int): String = when (changeId) {
        FORCE_RESIZE_APP_ID -> "FORCE_RESIZE_APP"
        OVERRIDE_ANY_ORIENTATION_ID -> "OVERRIDE_ANY_ORIENTATION"
        OVERRIDE_ANY_ORIENTATION_TO_USER_ID -> "OVERRIDE_ANY_ORIENTATION_TO_USER"
        LEGACY_UNDEFINED_TO_NOSENSOR_ID -> "LEGACY_OVERRIDE_UNDEFINED_TO_NOSENSOR"
        else -> changeId.toString()
    }
    /** 串行化 prepare/restore，避免退出清理与启动覆盖并发交叉执行。 */
    private val opLock = Mutex()

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    private fun file(): File? = appCtx?.let { File(it.filesDir, FILE) }

    private fun stateText(state: OverrideState): String = when (state) {
        OverrideState.DEFAULT -> "default"
        OverrideState.ENABLED -> "enabled"
        OverrideState.DISABLED -> "disabled"
    }

    internal fun serializeEntry(entry: Entry): String = listOf(
        VERSION,
        entry.packageName,
        stateText(entry.original),
        entry.changeId.toString(),
    ).joinToString("|")

    /**
     * 解析恢复日志行：v1（3 段，仅 FORCE_RESIZE_APP）与 v2（4 段，含 changeId）都兼容；
     * 无法识别或不属于已知兼容集合的行忽略。旧版的 LEGACY_UNDEFINED_TO_NOSENSOR_ID
     * 记录仍要保留，才能在下一次清理时真正 reset 系统里的残留覆盖。
     */
    internal fun parseJournalLines(lines: List<String>): List<Entry> {
        val entries = mutableListOf<Entry>()
        for (raw in lines) {
            if (raw.isBlank()) continue
            val p = raw.split("|")
            if (p.size != 3 && p.size != 4) continue
            val pkg = p[1]
            if (pkg.isBlank()) continue
            val original = when (p[2]) {
                "default" -> OverrideState.DEFAULT
                "enabled" -> OverrideState.ENABLED
                "disabled" -> OverrideState.DISABLED
                else -> null
            } ?: continue
            val changeId = when {
                p[0] == VERSION_V1 && p.size == 3 -> FORCE_RESIZE_APP_ID
                p[0] == VERSION && p.size == 4 -> p[3].toIntOrNull() ?: continue
                else -> continue
            }
            if (changeId !in JOURNAL_CHANGE_IDS) continue
            entries += Entry(pkg, original, changeId)
        }
        return entries.distinctBy { it.changeId to it.packageName }
    }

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
        val map = PACKAGE_OVERRIDES_REGEX.find(line)?.groupValues?.get(1)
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
        val entries = parseJournalLines(lines)
        val rawCount = lines.count { it.isNotBlank() }
        if (entries.size < rawCount) {
            DexCarRepo.log("$TAG: 忽略 ${rawCount - entries.size} 行无法识别/重复的记录")
        }
        return entries
    }

    @Synchronized
    private fun save(entries: List<Entry>): Boolean {
        val f = file() ?: return false
        return runCatching {
            if (entries.isEmpty()) return f.delete() || !f.exists()
            val tmp = File(f.parentFile, "$FILE.tmp")
            val text = entries.joinToString("\n") { serializeEntry(it) } + "\n"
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

    /** 一次性追加多条记录，整批只做一次 fsync（108 次逐条 sync 在真机上要 3 秒以上）。 */
    @Synchronized
    private fun appendAll(entries: List<Entry>): Boolean {
        if (entries.isEmpty()) return true
        val f = file() ?: return false
        return runCatching {
            FileOutputStream(f, true).use { out ->
                out.write(entries.joinToString("") { serializeEntry(it) + "\n" }.toByteArray())
                out.flush()
                out.fd.sync()
            }
            true
        }.getOrElse {
            DexCarRepo.log("$TAG: 批量追加记录失败 ${it.message}")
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

    /** 批量 `am compat` 的并发度：每块这么多 `am` 并发跑完再 wait 下一块。 */
    private const val COMPAT_BATCH_PARALLELISM = 16

    /**
     * 生成批量 `am compat` 脚本：按 [parallelism] 分块并发执行（每块 wait 再下一块），
     * 每个任务把退出码/错误写到 /data/local/tmp 下的临时文件，全部完成后再按顺序输出
     * @@T:/@@RC:/@@E: 标记 —— 解析结果与逐条串行执行完全一致，但把 108 次 `am` 拉起的
     * 串行启动耗时（真机实测约 7s）压到 1s 左右。所有路径都用 `$$` 隔离，结束后清理临时目录。
     */
    internal fun buildCompatBatchScript(
        action: String,
        targets: List<CompatTarget>,
        parallelism: Int = COMPAT_BATCH_PARALLELISM,
    ): String {
        if (targets.isEmpty()) return ""
        val width = parallelism.coerceAtLeast(1)
        return buildString {
            append("D=/data/local/tmp/dexcar-compat-\$\$\n")
            append("mkdir -p \"\$D\" || exit 1\n")
            var i = 0
            while (i < targets.size) {
                val end = minOf(i + width, targets.size)
                for (j in i until end) {
                    val t = targets[j]
                    append("( am compat ").append(action).append(' ').append(t.changeId).append(' ')
                        .append(t.packageName)
                        .append(" >/dev/null 2>\"\$D/").append(j).append(".err\"; echo \$? > \"\$D/")
                        .append(j).append(".rc\" ) &\n")
                }
                append("wait\n")
                i = end
            }
            for ((j, t) in targets.withIndex()) {
                append("echo @@T:").append(t.changeId).append(':').append(t.packageName).append('\n')
                append("echo @@RC:\$(cat \"\$D/").append(j).append(".rc\" 2>/dev/null || echo 99)\n")
                append("echo @@E:").append(j).append(":\$(head -c 160 \"\$D/").append(j)
                    .append(".err\" 2>/dev/null | tr '\\n' ' ')\n")
            }
            append("rm -rf \"\$D\"\n")
        }
    }

    /** 解析批量脚本输出的 @@T:/@@RC:/@@E: 标记；exit=0 的目标记为成功，其余带各自错误信息。 */
    internal fun parseCompatBatchResult(valid: List<CompatTarget>, out: String): CompatBatchResult {
        val ok = HashSet<CompatTarget>(valid.size)
        val errByIndex = HashMap<Int, String>()
        var current: CompatTarget? = null
        var rc: Int? = null
        fun settle() {
            val target = current
            if (target != null && rc == 0) ok += target
            current = null
            rc = null
        }
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("@@T:")) {
                settle()
                val body = line.removePrefix("@@T:")
                val sep = body.indexOf(':')
                if (sep > 0) {
                    val id = body.substring(0, sep).toIntOrNull()
                    val pkg = body.substring(sep + 1)
                    current = if (id != null && pkg.isNotBlank()) CompatTarget(id, pkg) else null
                }
            } else if (line.startsWith("@@RC:")) {
                rc = line.removePrefix("@@RC:").toIntOrNull()
                settle()
            } else if (line.startsWith("@@E:")) {
                val body = line.removePrefix("@@E:")
                val sep = body.indexOf(':')
                if (sep > 0) {
                    val idx = body.substring(0, sep).toIntOrNull()
                    val msg = body.substring(sep + 1).trim()
                    if (idx != null && msg.isNotEmpty()) errByIndex[idx] = msg
                }
            }
        }
        settle()
        val errors = HashMap<CompatTarget, String>()
        for ((j, t) in valid.withIndex()) {
            if (t !in ok) errByIndex[j]?.let { errors[t] = it }
        }
        return CompatBatchResult(ok, errors)
    }

    /**
     * 一次 shell 批量执行多个 `am compat <action> <changeId> <pkg>`（块内并发，见
     * [buildCompatBatchScript]）；返回 null 表示执行超时或异常（命令可能已部分生效，
     * 调用方不得据此删除恢复日志）；返回解析结果时仅确认成功的集合可视为完成。
     */
    private suspend fun runCompatBatchOrNull(action: String, targets: List<CompatTarget>): CompatBatchResult? {
        val valid = targets.filter { safePackage.matches(it.packageName) && it.changeId in JOURNAL_CHANGE_IDS }
        if (valid.isEmpty()) return CompatBatchResult(emptySet(), emptyMap())
        val script = buildCompatBatchScript(action, valid)
        val timeout = (12_000L + valid.size * 1_000L).coerceAtMost(90_000L)
        val r = execOrNull(script, timeout) ?: return null
        val parsed = parseCompatBatchResult(valid, r.out)
        for (t in valid) {
            if (t !in parsed.ok) {
                val detail = parsed.errors[t]?.take(120) ?: r.err.take(120)
                DexCarRepo.log(
                    "$TAG: am compat $action ${t.changeId} ${t.packageName} 失败或未确认 exit=${r.code} " +
                        "err=$detail",
                )
            }
        }
        return parsed
    }

    private suspend fun runCompatBatch(action: String, targets: List<CompatTarget>): Set<CompatTarget> =
        runCompatBatchOrNull(action, targets)?.ok ?: emptySet()

    /** 统一回读校验已执行还原命令的条目，返回 (已确认还原数, 仍需保留条目)。 */
    private suspend fun verifyRestoredEntries(
        candidates: List<Entry>,
        failLogPrefix: String,
    ): Pair<Int, List<Entry>> {
        if (candidates.isEmpty()) return 0 to emptyList()
        val afterDump = readDump()
        if (afterDump == null) {
            DexCarRepo.log("$TAG: $failLogPrefix，保留=${candidates.size}")
            return 0 to candidates
        }
        var restored = 0
        val kept = ArrayList<Entry>()
        for (entry in candidates) {
            val after = parseOverrideState(afterDump, entry.packageName, entry.changeId)
            val ok = after == entry.original
            val name = changeName(entry.changeId)
            if (ok) {
                restored++
                val action = if (entry.original == OverrideState.DISABLED) "disable" else "reset"
                DexCarRepo.log(
                    "$TAG: ${entry.packageName} $name 已还原（$action，original=${entry.original.name}）",
                )
            } else {
                DexCarRepo.log(
                    "$TAG: ${entry.packageName} $name 还原校验不符 after=$after " +
                        "original=${entry.original.name}，保留记录",
                )
                kept += entry
            }
        }
        return restored to kept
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
        orientationOverridden = emptySet()
        val out = StringBuilder()
        val existing = load()
        if (existing == null) {
            DexCarRepo.log("$TAG: 恢复日志读取失败，跳过兼容性覆盖")
            out.append("$TAG: 恢复日志读取失败，跳过兼容性覆盖\n")
            return out.toString()
        }

        // dumpsys platform_compat 与 pm list packages 互不依赖，并发跑省一次 shell 往返。
        val (initialDump, installedSet) = coroutineScope {
            val dumpJob = async { readDump() }
            val installedJob = async { installedPackages() }
            dumpJob.await() to installedJob.await()
        }
        if (initialDump == null) {
            DexCarRepo.log("$TAG: 读取 platform_compat 失败，跳过兼容性覆盖")
            out.append("$TAG: platform_compat 读取失败，跳过\n")
            return out.toString()
        }
        if (installedSet == null) {
            DexCarRepo.log("$TAG: 读取已安装应用列表失败，跳过兼容性覆盖")
            out.append("$TAG: 已安装应用列表读取失败，跳过\n")
            return out.toString()
        }

        val plan = planPrepare(existing, initialDump, installedSet)
        for (target in plan.unreadable) {
            val name = changeName(target.changeId)
            DexCarRepo.log("$TAG: ${target.packageName} $name 覆盖状态无法识别，跳过")
            out.append("$TAG: ${target.packageName} $name 覆盖状态无法识别，跳过\n")
        }

        // 1) 还原不再需要或状态不符的旧记录（卸载的包只清日志，不跑 am）。
        val commandsOk = HashSet<CompatTarget>()
        val resetTargets = plan.cleanup.filter { it.original != OverrideState.DISABLED }
            .map { CompatTarget(it.changeId, it.packageName) }
        val disableTargets = plan.cleanup.filter { it.original == OverrideState.DISABLED }
            .map { CompatTarget(it.changeId, it.packageName) }
        if (resetTargets.isNotEmpty()) commandsOk += runCompatBatch("reset", resetTargets)
        if (disableTargets.isNotEmpty()) commandsOk += runCompatBatch("disable", disableTargets)
        val kept = ArrayList<Entry>()
        val candidates = ArrayList<Entry>(plan.cleanup.size)
        for (entry in plan.cleanup) {
            val target = CompatTarget(entry.changeId, entry.packageName)
            if (target in commandsOk) candidates += entry else kept += entry
        }
        val (restoredCount, unverifiedKept) = verifyRestoredEntries(candidates, "启动前还原 platform_compat 失败")
        kept += unverifiedKept
        for (entry in plan.dropped) {
            DexCarRepo.log("$TAG: ${entry.packageName} 已卸载，清理覆盖记录")
        }

        val handledTargets = (plan.adopted + plan.cleanup + plan.dropped + plan.alreadyRestored)
            .map { CompatTarget(it.changeId, it.packageName) }.toSet()
        val preserved = existing.filter { CompatTarget(it.changeId, it.packageName) !in handledTargets }
        val remaining = (plan.adopted + preserved + kept).distinctBy { it.changeId to it.packageName }
        if (plan.alreadyRestored.isNotEmpty()) {
            DexCarRepo.log("$TAG: ${plan.alreadyRestored.size} 项旧记录已是原状态，直接清理日志（跳过重复 reset）")
        }
        if (plan.dropped.isNotEmpty() || plan.alreadyRestored.isNotEmpty() ||
            restoredCount > 0 || kept.size != plan.cleanup.size) {
            if (!save(remaining)) {
                DexCarRepo.log("$TAG: 恢复日志写盘失败，跳过本次启用")
                out.append("$TAG: 恢复日志写盘失败，跳过本次启用\n")
                return out.toString()
            }
        }

        // 2) 只对尚未生效的目标落盘并启用；沿用项已回读确认 ENABLED，无需重复启用/回读。
        val remainingTargets = remaining.map { CompatTarget(it.changeId, it.packageName) }.toSet()
        val planned = plan.enable.filter { it.first !in remainingTargets }
        if (planned.size < plan.enable.size) {
            DexCarRepo.log("$TAG: ${plan.enable.size - planned.size} 项目标旧记录未还原，跳过本次启用")
        }
        val newEntries = planned.map { (target, original) ->
            Entry(target.packageName, original, target.changeId)
        }
        if (newEntries.isNotEmpty() && !appendAll(newEntries)) {
            DexCarRepo.log("$TAG: 批量写恢复日志失败，跳过本次启用")
            out.append("$TAG: 批量写恢复日志失败，跳过本次启用\n")
            return out.toString()
        }
        val enabled = ArrayList<Pair<CompatTarget, OverrideState>>(planned.size)
        // 按 changeId 分批执行，单个批次超时不会连坐其它 change。
        for (changeId in COMPAT_CHANGE_IDS) {
            val batch = planned.filter { it.first.changeId == changeId }
            if (batch.isEmpty()) continue
            val batchResult = runCompatBatchOrNull("enable", batch.map { it.first })
            val okSet = batchResult?.ok ?: emptySet()
            val failed = batch.filter { it.first !in okSet }.map { it.first }
            for ((target, state) in batch) {
                if (target in okSet) {
                    enabled += target to state
                } else {
                    out.append("$TAG: ${target.packageName} ${changeName(target.changeId)} enable failed\n")
                }
            }
            // 只有批次确实完成并解析出结果（非超时/异常）时才撤回明确失败项的记录；
            // 超时情况下 am compat 可能已在系统侧生效，保留记录确保退出时仍可还原。
            if (batchResult != null && failed.isNotEmpty()) {
                val failedSet = failed.toSet()
                load()?.let { current ->
                    save(current.filterNot { entry ->
                        CompatTarget(entry.changeId, entry.packageName) in failedSet
                    })
                }
            } else if (batchResult == null && failed.isNotEmpty()) {
                DexCarRepo.log("$TAG: enable 批次 changeId=$changeId 超时/无输出，保留 ${failed.size} 条恢复记录")
            }
        }
        if (planned.isNotEmpty() && enabled.isEmpty()) {
            DexCarRepo.log("$TAG: 本次没有成功启用任何兼容覆盖")
        }

        for (entry in plan.adopted) {
            val name = changeName(entry.changeId)
            DexCarRepo.log("$TAG: ${entry.packageName} $name=1 original=${entry.original.name}（沿用已生效）")
            out.append("$TAG: ${entry.packageName} $name=1 original=${entry.original.name} adopted\n")
            if (entry.changeId in ORIENTATION_CHANGE_IDS) orientationOverridden = orientationOverridden + entry.packageName
        }
        for (target in plan.external) {
            val name = changeName(target.changeId)
            DexCarRepo.log("$TAG: ${target.packageName} $name 已由外部启用，保持不动")
            out.append("$TAG: ${target.packageName} $name already enabled by external\n")
        }

        if (enabled.isNotEmpty()) {
            val afterDump = readDump()
            if (afterDump == null) {
                DexCarRepo.log("$TAG: 批量回读 platform_compat 失败，保留恢复记录")
                for ((target, _) in enabled) {
                    out.append("$TAG: ${target.packageName} ${changeName(target.changeId)} enable readback failed\n")
                }
            } else {
                val orientationConfirmed = HashSet<String>()
                for ((target, original) in enabled) {
                    val after = parseOverrideState(afterDump, target.packageName, target.changeId)
                    val name = changeName(target.changeId)
                    if (after == OverrideState.ENABLED) {
                        DexCarRepo.log("$TAG: ${target.packageName} $name=1 original=${original.name}")
                        out.append("$TAG: ${target.packageName} $name=1 original=${original.name}\n")
                        if (target.changeId in ORIENTATION_CHANGE_IDS) orientationConfirmed += target.packageName
                    } else {
                        // 命令成功但回读不匹配：保留恢复记录，交给后续还原兜底。
                        DexCarRepo.log(
                            "$TAG: ${target.packageName} $name 启用后回读校验失败 after=$after，保留恢复记录",
                        )
                        out.append("$TAG: ${target.packageName} $name enable failed after=$after\n")
                    }
                }
                if (orientationConfirmed.isNotEmpty()) {
                    orientationOverridden = orientationOverridden + orientationConfirmed
                }
            }
        }
        val summary = "准备 沿用=${plan.adopted.size} 还原=$restoredCount 已一致=${plan.alreadyRestored.size} " +
            "启用=${enabled.size} 外部=${plan.external.size} 跳过=${plan.unreadable.size} 保留=${remaining.size}"
        DexCarRepo.log("$TAG: $summary")
        out.append("$TAG: $summary\n")
        return out.toString()
    }

    /** 会话正常结束时还原本次/残留的覆盖；启动自愈等场景可传入自定义原因。 */
    suspend fun restore(reason: String = "会话还原"): String = opLock.withLock { restoreJournal(reason) }

    private suspend fun restoreJournal(reason: String): String {
        orientationOverridden = emptySet()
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
        val resetTargets = ArrayList<CompatTarget>(entries.size)
        val disableTargets = ArrayList<CompatTarget>(entries.size)
        for (entry in entries) {
            if (installedSet != null && entry.packageName !in installedSet) {
                DexCarRepo.log("$TAG: ${entry.packageName} 已卸载，清理覆盖记录")
                restored++
                continue
            }
            val target = CompatTarget(entry.changeId, entry.packageName)
            if (entry.original == OverrideState.DISABLED) disableTargets += target else resetTargets += target
        }
        val restoredOk = runCompatBatch("reset", resetTargets) + runCompatBatch("disable", disableTargets)
        for (entry in entries) {
            if (installedSet != null && entry.packageName !in installedSet) continue
            val target = CompatTarget(entry.changeId, entry.packageName)
            if (target in restoredOk) {
                candidates += entry
            } else {
                // 命令失败保留记录，后续会话/启动前清理再试。
                kept += entry
            }
        }
        val (verifiedRestored, unverifiedKept) = verifyRestoredEntries(candidates, "$reason 批量回读 platform_compat 失败")
        restored += verifiedRestored
        kept += unverifiedKept
        val finalKept = kept.distinctBy { it.changeId to it.packageName }
        val cleared = save(finalKept)
        val summary = "$reason 已恢复=$restored 保留=${finalKept.size} 写盘=$cleared"
        DexCarRepo.log("$TAG: $summary")
        return summary
    }
}
