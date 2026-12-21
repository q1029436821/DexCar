package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools

/**
 * DeX 车机模式的“熄屏保活”。
 *
 * 实测（S24+ / One UI 8.5）：按电源键真正锁屏后，物理屏进入 DOZE，VirtualDisplay
 * 的合成会被系统按 1fps 限流，编码器随之停摆；PARTIAL_WAKE_LOCK、ALWAYS_UNLOCKED、
 * OWN_DISPLAY_GROUP 都救不回来。车机场景不能走真锁屏。
 *
 * 这里改为“屏幕保持 ON、亮度 0、超时拉满”：手机看起来是黑的，但系统仍处于
 * interactive，VirtualDisplay 继续 60fps 合成。退出 DeX / 停止投屏时恢复用户原设置。
 *
 * 若用户按电源键真正进入安全锁屏，CarUiCaster 的 ProjectionLockKeepAlive 仍会在每次
 * 熄屏时用 shell WAKEUP 把框架拉回 interactive（不绕过密码），ALWAYS_UNLOCKED 虚拟屏
 * 继续渲染，亮度仍为 0；解锁后恢复原设置即可。
 */
internal object DexScreen {
    private const val TAG = "DEX-SCREEN"

    private val KEYS = listOf("screen_brightness", "screen_brightness_mode", "screen_off_timeout")
    private val APPLIED = mapOf(
        "screen_brightness" to "0",
        "screen_brightness_mode" to "0",
        "screen_off_timeout" to "2147483647",
    )

    @Volatile private var sessionEntries: List<DexJournalCodec.Entry> = emptyList()

    suspend fun enter() {
        if (sessionEntries.isNotEmpty()) return
        if (!ShizukuTools.isReady) {
            DexCarRepo.log("$TAG: Shizuku 未就绪，跳过熄屏保活")
            return
        }
        // 有未解决的旧记录时，绝不新建记录：否则会把“已经改成 0 的亮度”当成原值。
        val pending = DexSettingsJournal.unresolvedKeys()
        if (pending == null) {
            DexCarRepo.log("$TAG: 恢复日志读取失败，本次不熄屏")
            return
        }
        val blocked = KEYS.filter { "system|$it" in pending }
        if (blocked.isNotEmpty()) {
            DexCarRepo.log("$TAG: 这些键还有未解决恢复记录，本次不熄屏 $blocked")
            return
        }

        val originals = HashMap<String, String>()
        val read = DexSettingsJournal.readAll("system", KEYS)
        for (key in KEYS) {
            when (val r = read[key] ?: DexSettingsJournal.ReadResult.Fail("缺少输出")) {
                is DexSettingsJournal.ReadResult.Ok -> {
                    val v = r.value
                    if (v == null) {
                        DexCarRepo.log("$TAG: $key 原值不存在，本次不熄屏")
                        return
                    }
                    originals[key] = v
                }
                is DexSettingsJournal.ReadResult.Fail -> {
                    DexCarRepo.log("$TAG: $key 原值读取失败（${r.reason}），本次不熄屏")
                    return
                }
            }
        }

        val fresh = mutableListOf<DexJournalCodec.Entry>()
        for (key in KEYS) {
            val applied = APPLIED.getValue(key)
            val id = DexSettingsJournal.record("system", key, originals[key], applied)
            if (id == null) {
                DexSettingsJournal.completeIds(fresh.map { it.id })
                DexCarRepo.log("$TAG: 原值无法落盘，放弃修改系统设置")
                return
            }
            fresh += DexJournalCodec.Entry(id, "system", key, originals[key], applied)
        }
        sessionEntries = fresh

        // 先关自动亮度，再把亮度压到 0；屏幕仍是 ON，SurfaceFlinger 不会停合成。
        // 三条 settings put 合成一次 shell，少两次进程拉起。
        exec(
            KEYS.joinToString("; ") { "settings put system $it ${APPLIED.getValue(it)}" },
        )
        DexCarRepo.log("$TAG: 熄屏保活开启 $originals ids=${fresh.map { it.id }}")
    }

    suspend fun exit() {
        val entries = sessionEntries
        sessionEntries = emptyList()
        if (entries.isEmpty()) {
            // 内存里没有记录（例如进程重启过），交给日志兜底：只还原仍是我们写入的值。
            runCatching { DexSettingsJournal.restoreStale() }
            return
        }
        val r = DexSettingsJournal.restoreSession(entries)
        DexCarRepo.log(
            "$TAG: 熄屏保活关闭 已还原=${r.restored} 已清=${r.dropped} 保留=${r.retained} 清理写盘=${r.cleared}",
        )
    }

    private suspend fun exec(command: String) {
        val r = runCatching { ShizukuTools.exec(command, 4_000) }.getOrNull()
        if (r == null || r.code != 0) {
            DexCarRepo.log("$TAG: $command 失败 exit=${r?.code} err=${r?.err?.take(60)}")
        }
    }
}
