package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.settings.SettingsStore
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * DeX 实验源：把 DexCar 的编码 Surface 作为一块 public 副屏，
 * 让 Samsung DeX 把桌面渲染到这块屏上，再由现有 CarPlay 视频链路编码出去。
 *
 * 这里只做 shell 侧的“让系统认这块副屏是外接显示器”的准备；
 * 真正的建屏在 SpikeShellService（去掉 OWN_CONTENT_ONLY），触摸在 CarUiCaster 里注入。
 */
internal object DexDisplay {
    // 旧版本用 immersive.full=apps 把应用顶到任务栏下面；DeX 的 DexTaskbarWindow 本身
    // 提供 navigationBars inset（56dp），应用按系统 inset 布局就不会被任务栏压住。
    // 所以现在不再写 policy_control，只负责把旧版本残留的那条删掉。
    private const val LEGACY_POLICY_MARK = "immersive.full=apps"

    private val GLOBAL_KEYS = listOf(
        "force_desktop_mode_on_external_displays",
        "enable_freeform_support",
        "enable_non_resizable_multi_window",
    )

    /** 本次会话真正写进日志、并且实际改过的记录（退出时按 ID 还原）。 */
    @Volatile private var sessionEntries: List<DexJournalCodec.Entry> = emptyList()
    /** 本次会话实际修改过的 Global 键。 */
    @Volatile private var appliedKeys: List<String> = emptyList()
    @Volatile private var pendingKeys: Set<String> = emptySet()
    @Volatile private var journalUsable: Boolean = true
    @Volatile private var activeDisplayId: Int = 0
    @Volatile private var compatPrepared: Boolean = false
    /** 是否已在建屏前写入桌面模式 Global 开关。 */
    @Volatile private var globalSettingsPrepared: Boolean = false

    /**
     * 在建屏前先写入 DeX 桌面模式 Global 开关。
     * One UI 8 只有在 VirtualDisplay 创建时 force_desktop_mode_on_external_displays 已为 1，
     * 才会把该虚拟屏当作外接显示器并自动拉起 DeX 桌面；若建屏后再写，屏幕不会进入桌面模式。
     * 仍走 DexSettingsJournal 记录原值，会话结束由 restore() 还原。
     */
    suspend fun prepareGlobalSettings(): String = DexStaleRecovery.exclusive {
        withContext(Dispatchers.IO) {
        if (!ShizukuTools.isReady) return@withContext "Shizuku 未就绪，无法准备 DeX Global 开关"
        val out = StringBuilder()
        journalUsable = true
        pendingKeys = emptySet()
        if (sessionEntries.isEmpty()) {
            // 0) 旧记录处理结果：有未解决记录的键一律不碰，否则新记录会把“已改过的值”当原值。
            // 有些入口（如诊断页）不会像正式会话那样先调用 restoreStale，这里补一次，
            // 避免旧记录永久挡住后续会话的系统设置准备。
            runCatching { DexSettingsJournal.restoreStale() }
                .onFailure { DexCarRepo.log("DEX: 旧恢复记录预清理异常 ${it.message}") }
            val pending = DexSettingsJournal.unresolvedKeys()
            if (pending == null) {
                journalUsable = false
                pendingKeys = emptySet()
                DexCarRepo.log("DEX: 恢复日志读取失败，本次不修改 Global 开关，继续启动 DeX 桌面")
            } else {
                pendingKeys = pending
                val blocked = GLOBAL_KEYS.filter { "global|$it" in pending }
                val targets = GLOBAL_KEYS.filterNot { it in blocked }
                if (blocked.isNotEmpty()) {
                    DexCarRepo.log("DEX: 这些开关还有未解决恢复记录，本次不改：$blocked")
                }
                if (targets.isEmpty()) {
                    // 设置开关只是提高兼容性的增强项，不能让一条历史残留把整个 DeX 桌面
                    // 卡在准备阶段（此前这里提前 return，导致副屏已创建却没有桌面）。
                    DexCarRepo.log("DEX: Global 开关都有未解决恢复记录，跳过写入并继续启动 DeX 桌面")
                } else {
                    // 1) 原值全部读到；2) 全部写进恢复日志；3) 两步都成功才允许改系统设置。
                    val originals = HashMap<String, String?>()
                    var failure: String? = null
                    val read = DexSettingsJournal.readAll("global", targets)
                    for (key in targets) {
                        when (val r = read[key] ?: DexSettingsJournal.ReadResult.Fail("缺少输出")) {
                            is DexSettingsJournal.ReadResult.Ok -> originals[key] = r.value
                            is DexSettingsJournal.ReadResult.Fail -> {
                                failure = "读取 $key 失败（${r.reason}）"
                                break
                            }
                        }
                    }
                    if (failure == null) {
                        val fresh = mutableListOf<DexJournalCodec.Entry>()
                        for (key in targets) {
                            val id = DexSettingsJournal.record("global", key, originals[key], "1")
                            if (id == null) {
                                // 预写失败：把刚写的几条按 ID 撤掉，本次一条设置都不改。
                                DexSettingsJournal.completeIds(fresh.map { it.id })
                                failure = "DeX 恢复日志写入失败"
                                break
                            }
                            fresh += DexJournalCodec.Entry(id, "global", key, originals[key], "1")
                        }
                        if (failure == null) {
                            sessionEntries = fresh
                            appliedKeys = targets
                        }
                    }
                    if (failure != null) {
                        DexCarRepo.log("DEX: $failure，跳过 Global 写入并继续启动 DeX 桌面")
                    }
                }
            }

            // 旧版这里会把 system font_scale 全局抬高，连带把手机主屏字体也放大。
            // 0.3.0.74 起车机字号只在虚拟屏上通过 wm density 调整（见 prepare()），
            // 不再写 system font_scale；历史残留交给 DexSettingsJournal.restoreStale() 还原。
        }
        if (appliedKeys.isNotEmpty()) {
            out.append(run(appliedKeys.joinToString("; ") { "settings put global $it 1" }))
        }
        if (journalUsable) globalSettingsPrepared = true
        val check = runCatching {
            ShizukuTools.exec("settings get global force_desktop_mode_on_external_displays", 3_000)
        }.getOrNull()
        DexCarRepo.log(
            "DEX: 预写 Global 开关 keys=$appliedKeys force=${check?.out?.trim()} " +
                "out=${out.toString().replace('\n', ' ').take(320)}",
        )
        out.toString()
        }
    }

    /**
     * 车机屏目标 density：只按 SettingsStore.dexFontScale 计算虚拟屏建屏 density，绝不改手机主屏。
     * 720p 上限 208dpi（再高三星 DeX 桌面会丢任务栏）。
     */
    fun targetDensity(baseDpi: Int = 170, shortSide: Int = 720): Int {
        val desiredScale = SettingsStore.dexFontScale.takeIf { it > 0f } ?: return baseDpi
        val maxDpi = if (shortSide <= 720) 208 else kotlin.math.round(baseDpi * 1.2235).toInt()
        return kotlin.math.round(baseDpi * desiredScale).toInt().coerceIn(baseDpi, maxDpi)
    }

    suspend fun prepare(
        displayId: Int,
        baseDpi: Int = 170,
        shortSide: Int = 720,
        densityPrepared: Boolean = false,
    ): String = withContext(Dispatchers.IO) {
        if (!ShizukuTools.isReady) return@withContext "Shizuku 未就绪，无法准备 DeX 副屏"
        activeDisplayId = displayId
        coroutineScope {
            val out = StringBuilder()
            val justPreparedGlobal = !globalSettingsPrepared
            if (justPreparedGlobal) out.append(prepareGlobalSettings())

            // 百度地图等应用在进入竖屏导航页时会以 size compat 居中缩成一条；
            // ignore-orientation-request 对声明 resizeableActivity=false 的进程无效，
            // 需要写入 FORCE_RESIZE_APP 覆盖（会重启目标进程）。
            // 108 条 am compat 需要数秒；桌面先拉起、兼容覆盖并发跑，避免副屏一直黑屏/停在
            // 空桌面等 compat。新副屏上此时只有 launcher，而 launcher 不在覆盖名单里，
            // 不会发生“覆盖启用重启前台应用”的竞态；返回前仍会等 compat 完成，调用方
            // 因此不会在覆盖还没生效时自动启动百度地图。
            val compatJob = if (!compatPrepared) {
                async {
                    try {
                        DexCompat.prepare()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        "DEX-COMPAT: 准备异常 ${t.javaClass.simpleName}: ${t.message}\n"
                    }
                }
            } else null

            // 先压制应用自己的方向请求，否则抖音/地图/银行等会按手机竖屏布局，
            // 在 1280x720 车机屏上只占中间一条。这个开关是 per-display 的，
            // 必须在拿到 displayId 后、应用启动前设置。set + get 合并成一次 shell。
            val orientationCommand = "wm set-ignore-orientation-request -d $displayId true || echo SET_FAILED; " +
                "wm get-ignore-orientation-request -d $displayId"
            val orientation = runCatching { ShizukuTools.exec(orientationCommand, 6_000) }.getOrNull()
            out.append("$orientationCommand => exit=${orientation?.code} out=${orientation?.out?.take(100)}\n")
            DexCarRepo.log(
                "DEX: orientation display=$displayId exit=${orientation?.code} " +
                    "out=${orientation?.out?.take(100)} err=${orientation?.err?.take(100)}",
            )

            // 车机字体放大只作用于虚拟屏，不改手机主屏 font_scale。
            // 0.3.0.75 起改为建屏时直接把 targetDensity 传给 createDisplay：运行中执行
            // `wm density -d <id>` 会触发三星 SecondaryLauncher 配置变更，实测会周期性
            // 留下整屏黑（home 窗口 surface 空白），必须强杀重启 launcher 才恢复。建屏即
            // 目标 density，launcher 首次启动就在该密度下布局，不再有配置变更黑屏。
            val desiredScale = SettingsStore.dexFontScale.takeIf { it > 0f }
            val targetDpi = targetDensity(baseDpi, shortSide)
            if (densityPrepared) {
                DexCarRepo.log(
                    "DEX: 车机字号 density display=$displayId baseDpi=$baseDpi scale=$desiredScale " +
                        "targetDpi=$targetDpi 建屏已设置，跳过 wm density",
                )
            } else if (!journalUsable) {
                DexCarRepo.log("DEX: 恢复日志不可用，跳过屏幕密度准备")
            } else if (targetDpi != baseDpi) {
                val densityCmd = "wm density $targetDpi -d $displayId; " +
                    "am force-stop com.sec.android.app.launcher; sleep 1; " +
                    "am start --display $displayId -a android.intent.action.MAIN -c android.intent.category.HOME"
                val densityResult = runCatching { ShizukuTools.exec(densityCmd, 6_000) }.getOrNull()
                out.append("$densityCmd => exit=${densityResult?.code} out=${densityResult?.out?.take(80)}\n")
                DexCarRepo.log(
                    "DEX: 车机字号 density display=$displayId baseDpi=$baseDpi scale=$desiredScale " +
                        "targetDpi=$targetDpi exit=${densityResult?.code} err=${densityResult?.err?.take(80)}",
                )
            } else {
                DexCarRepo.log("DEX: 车机字号 density display=$displayId baseDpi=$baseDpi scale=$desiredScale 保持默认")
            }

            // 这三项是三星 DeX 在副屏上进入桌面模式的开关；不同 One UI 版本可能只认其中一项。
            // 若上面刚执行过 prepareGlobalSettings() 则无需重复写入。
            if (!justPreparedGlobal && appliedKeys.isNotEmpty()) {
                out.append(run(appliedKeys.joinToString("; ") { "settings put global $it 1" }))
            }
            // 任务栏常驻：不再用 immersive 覆盖系统 bar，让应用按 DexTaskbarWindow 提供的
            // inset 自己让出底部高度（全屏应用也不会被挡住）。只摘掉旧版本写进去的那一项，
            // 不整键删除——policy_control 里可能还有用户自己的其它策略。
            if (!journalUsable) {
                DexCarRepo.log("DEX: 恢复日志不可用，跳过 policy_control 清理")
            } else if ("global|policy_control" in pendingKeys) {
                // 上次清理没恢复干净时，再建一条同键记录会把“已经被改过的值”当原值。
                DexCarRepo.log("DEX: policy_control 存在未解决记录，跳过旧策略清理")
            } else when (val policyRead = DexSettingsJournal.read("global", "policy_control")) {
                is DexSettingsJournal.ReadResult.Fail ->
                    DexCarRepo.log("DEX: policy_control 读取失败（${policyRead.reason}），保持不动")
                is DexSettingsJournal.ReadResult.Ok -> {
                    val current = policyRead.value
                    if (current != null && current.contains(LEGACY_POLICY_MARK)) {
                        val cleaned = current.split(":").map { it.trim() }
                            .filter { it.isNotEmpty() && !it.contains(LEGACY_POLICY_MARK) }
                            .joinToString(":")
                            .takeIf { it.isNotEmpty() }
                        val id = DexSettingsJournal.record("global", "policy_control", current, cleaned)
                        if (id != null) {
                            sessionEntries = sessionEntries +
                                DexJournalCodec.Entry(id, "global", "policy_control", current, cleaned)
                            out.append(
                                if (cleaned == null) {
                                    run("settings delete global policy_control")
                                } else {
                                    run("settings put global policy_control " + quote(cleaned))
                                },
                            )
                        } else {
                            DexCarRepo.log("DEX: policy_control 日志写入失败，保留原值")
                        }
                    }
                }
            }
            // One UI 8/9 会把外接屏强行改成 3120x1440 之类的桌面分辨率，720P 车机
            // 上桌面会只占左上角。先标记 windowing mode 5（三星 DeX 桌面/自由窗口），
            // 再立刻把显示尺寸恢复成物理分辨率（两条 wm 合并成一次 shell），启动桌面后再补一次。
            // mode 5 下桌面仍由 SecondaryLauncher 全屏铺底，应用默认以带三星 DeX 标题栏的
            // 自由窗口打开（可拖动、可点最大化/还原）；不再用 mode 1 把所有应用锁成全屏。
            out.append(
                run(
                    "wm set-display-windowing-mode -d $displayId 5; wm size reset -d $displayId",
                ),
            )
            delay(300)
            // 只用三星原生 DeX 桌面。
            out.append(launchSamsungDesktop(displayId))
            delay(900)
            // 部分 One UI 8 固件在桌面启动后再次把副屏改成 3120x1440，再 reset 一次。
            out.append(run("wm size reset -d $displayId"))
            delay(350)
            // 有些固件必须等 DeX 服务启动后才接受 SECONDARY_HOME，再补一次作为兜底。
            // 一次 topTask 同时用于桌面判定与日志，不再重复 dump。
            val top = DexWindowControl.topTask(displayId)
            val homeOnDisplay = isHomeTask(top)
            DexDisplayState.setDesktopVisible(homeOnDisplay)
            DexCarRepo.log(
                "DEX: home display=$displayId ok=$homeOnDisplay " +
                    "top=${top.packageName}/${top.activity?.take(80)} task=${top.taskId}",
            )
            if (!homeOnDisplay) {
                out.append(launchSamsungDesktop(displayId))
                delay(500)
                val retryTop = DexWindowControl.topTask(displayId)
                // 第二次拉起后必须重新判定，否则桌面上来了、状态还停在第一次的失败上。
                val retryHome = isHomeTask(retryTop)
                if (retryHome) DexDisplayState.setDesktopVisible(true)
                DexCarRepo.log(
                    "DEX: home retry display=$displayId ok=$retryHome " +
                        "top=${retryTop.packageName}/${retryTop.activity?.take(80)}",
                )
            }

            val compatOut = compatJob?.await()
            if (compatOut != null) {
                val compatFailed = compatOut.contains("platform_compat 读取失败") ||
                    compatOut.contains("已安装应用列表读取失败") ||
                    compatOut.contains("恢复日志读取失败") ||
                    compatOut.contains("恢复日志写盘失败") ||
                    compatOut.contains("写恢复日志失败") ||
                    compatOut.contains("准备异常")
                if (!compatFailed) compatPrepared = true
                out.append(compatOut)
            }
            out.toString()
        }
    }

    private suspend fun launchSamsungDesktop(displayId: Int): String =
        run(
            "am start -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME " +
                "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher " +
                "--display $displayId --user 0"
        )

        /**
     * 手机锁屏后车机仍停留在桌面时，重新向 SecondaryLauncher 发一次桌面启动意图。
     * 只用于“桌面原本就在最前”的场景：不把正在导航的应用顶掉，只让系统重新 resume
     * 桌面 Activity 及其 widget 宿主，避免锁屏把小组件视图回收后留下空桌面。
     */
    suspend fun refreshDesktopAfterLock(displayId: Int) {
        if (displayId <= 0 || !ShizukuTools.isReady) return
        val result = runCatching { launchSamsungDesktop(displayId) }.getOrNull()
        DexCarRepo.log("DEX: 锁屏后刷新桌面 display=$displayId result=$result")
    }

    /** 设置页切换桌面后立即应用；没有活动车机屏时只保存偏好。 */
    suspend fun applyDesktopMode() = withContext(Dispatchers.IO) {
        val displayId = activeDisplayId
        if (displayId <= 0 || !ShizukuTools.isReady) {
            DexCarRepo.log("DEX: desktop switch saved; no active display")
            return@withContext
        }
        val result = runCatching { launchSamsungDesktop(displayId) }.getOrNull()
        delay(900)
        val top = DexWindowControl.topTask(displayId)
        val ok = isHomeTask(top)
        DexDisplayState.setDesktopVisible(ok)
        DexCarRepo.log(
            "DEX: desktop relaunch display=$displayId " +
                "ok=$ok top=${top.packageName}/${top.activity?.take(80)} result=$result",
        )
    }

    /**
     * 顶部任务是否就是三星原生 DeX 桌面。
     * RecentsActivity 与桌面同包名，不能当成桌面已就绪。
     */
    internal fun isHomeTask(top: DexWindowControl.TopTask): Boolean {
        val pkg = top.packageName ?: return false
        val activity = top.activity.orEmpty()
        if (activity.contains("RecentsActivity", ignoreCase = true)) return false
        return pkg == "com.sec.android.app.launcher" ||
            activity.contains("SecondaryLauncher") ||
            activity.contains("dexservice")
    }

    suspend fun restore() = withContext(NonCancellable + Dispatchers.IO) {
        activeDisplayId = 0
        compatPrepared = false
        globalSettingsPrepared = false
        journalUsable = true
        pendingKeys = emptySet()
        // 先还原会话系统设置（含 font_scale），断开后手机字号/桌面开关能立刻恢复；
        // DexCompat.restore 要逐包重置上百个 am compat，耗时可到数十秒，不应排在前面。
        val entries = sessionEntries
        sessionEntries = emptyList()
        appliedKeys = emptyList()
        if (entries.isEmpty()) {
            // 没写过记录 = 这次没改过系统设置，绝不能拿 null 去 delete 用户的配置。
            DexCarRepo.log("DEX: 本次会话没有设置记录，跳过系统设置还原")
        } else {
            // 还原已挪到 DexCompat.restore 之前（手机字号/桌面开关要立刻恢复），所以这里必须自己
            // 兜住异常：一旦抛出去，后面的 DexCompat.restore 与 restoreStale 都会被跳过，而
            // sessionEntries 已经清空，本次会话改过的键只剩持久化日志的残留兜底了。
            val r = runCatching { DexSettingsJournal.restoreSession(entries) }.getOrNull()
            if (r != null) {
                DexCarRepo.log(
                    "DEX: 会话系统设置还原 已还原=${r.restored} 已清=${r.dropped} 保留=${r.retained} 清理写盘=${r.cleared}",
                )
            } else {
                DexCarRepo.log("DEX: 会话系统设置还原异常，改由下方残留日志兜底；DexCompat.restore 继续执行")
            }
        }
        try {
            DexCompat.restore()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DexCarRepo.log("DEX: 兼容性覆盖还原异常 ${t.javaClass.simpleName}: ${t.message}")
        }
        // policy_control 等其余项统一由持久化日志兜底（比较当前值 + 回读校验）。
        runCatching { DexSettingsJournal.restoreStale() }
            .onFailure { DexCarRepo.log("DEX: 残留设置还原异常 ${it.message}") }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun run(command: String): String {
        val result = runCatching { ShizukuTools.exec(command, 10_000) }
        return result.fold(
            onSuccess = { r ->
                "$command => exit=${r.code} out=${r.out.take(160)} err=${r.err.take(120)}\n"
            },
            onFailure = { e ->
                "$command => ERR ${e.message}\n"
            },
        )
    }
}
