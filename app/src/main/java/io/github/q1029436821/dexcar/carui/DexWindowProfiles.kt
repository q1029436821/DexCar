package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.roundToInt

/** 单个应用对自由窗口的尺寸约束；未列出的应用沿用全局 320px 最小宽度。 */
internal data class DexWindowProfile(
    /** 非最大化时允许的最小窗口宽度（占副屏宽度比例，并至少为全局 320px）。 */
    val minWidthRatio: Float,
    /** 非最大化时允许的最大窗口宽度（占副屏宽度比例）；微信/抖音这类没有横屏布局的应用用它保持竖向窗口。 */
    val maxNormalWidthRatio: Float = 1f,
    /** 首次打开或者没有保存尺寸时，是否直接给一个竖向窗口。 */
    val portraitDefault: Boolean = false,
    /** 竖向窗口默认宽度（占副屏宽度比例）。 */
    val portraitWidthRatio: Float = 0f,
)

/**
 * 应用窗口尺寸策略（纯计算，不依赖 Android API）。
 *
 * 解决的问题：
 * 1. 微信没有 DeX 横屏分栏布局，宽窗口只是把手机界面拉长；默认给竖向窗口并限制常规窗口最大宽度，
 *    让它保持手机版布局正常显示，需要大画面时仍可点「全屏」。
 * 2. 所有应用都允许缩到全局最小宽度（1280 宽副屏约 320px，接近手机竖屏比例），
 *    缩窄/拉宽跨过横竖屏比例阈值后由 Android 窗口配置变化触发应用自适应重排；
 *    不再给网易云/抖音额外抬高最小宽度，避免窗口卡在横向半宽、缩不成手机竖屏。
 * 3. 每个应用的非最大化窗口位置/尺寸由 [DexWindowProfiles] 记住，重开或关掉再开时恢复。
 */
internal object DexWindowProfilePolicy {
    const val WECHAT_PACKAGE = "com.tencent.mm"
    const val NETEASE_PACKAGE = "com.netease.cloudmusic"
    const val DOUYIN_PACKAGE = "com.ss.android.ugc.aweme"

    private const val GLOBAL_MIN_WIDTH = 320

    private val profiles: Map<String, DexWindowProfile> = mapOf(
        WECHAT_PACKAGE to DexWindowProfile(
            minWidthRatio = 0.25f,          // 1280 → 320px，可缩成手机竖屏窗口
            maxNormalWidthRatio = 0.50f,    // 1280 → 640px，保持竖向窗口
            portraitDefault = true,
            portraitWidthRatio = 0.375f,    // 1280 → 480px
        ),
        NETEASE_PACKAGE to DexWindowProfile(
            minWidthRatio = 0.25f,          // 1280 → 320px，可缩成手机竖屏窗口
        ),
        DOUYIN_PACKAGE to DexWindowProfile(
            minWidthRatio = 0.25f,          // 1280 → 320px，可缩成手机竖屏窗口
        ),
    )

    fun profileFor(packageName: String): DexWindowProfile? = profiles[packageName]

    fun minWidthPx(packageName: String, screenW: Int): Int {
        val screen = screenW.coerceAtLeast(1)
        val base = minOf(GLOBAL_MIN_WIDTH, screen)
        val p = profileFor(packageName) ?: return base
        return maxOf(base, (screen * p.minWidthRatio).roundToInt()).coerceAtMost(screen)
    }

    fun maxNormalWidthPx(packageName: String, screenW: Int): Int {
        val screen = screenW.coerceAtLeast(1)
        val minW = minWidthPx(packageName, screen)
        val p = profileFor(packageName) ?: return screen
        return (screen * p.maxNormalWidthRatio).roundToInt().coerceIn(minW, screen)
    }

    /**
     * 新任务首次装饰时的 visual 边界（含标题栏）。
     * 优先级：应用保存的常规窗口尺寸 > 竖向默认窗口（微信）> 沿用系统给的初始任务边界并套用最小/最大宽度。
     */
    fun targetVisual(
        packageName: String,
        taskBounds: DexDisplayState.WindowBounds,
        screenW: Int,
        screenH: Int,
        barPx: Int,
        titleHeight: Int,
        savedVisual: DexDisplayState.WindowBounds?,
    ): DexDisplayState.WindowBounds {
        val minW = minWidthPx(packageName, screenW)
        val maxW = maxNormalWidthPx(packageName, screenW)
        val availableH = (screenH - barPx).coerceAtLeast(titleHeight + 80)
        if (savedVisual != null && savedVisual.right > savedVisual.left && savedVisual.bottom > savedVisual.top) {
            // 旧版全宽窗口（网易云/抖音等）保存下来的 visual 顶部带 120px 偏移，导致车机
            // 最上方一直露三星桌面时钟/天气。全宽窗口统一迁移成顶到 0、铺到任务栏上沿。
            if (savedVisual.top > 0 && savedVisual.right - savedVisual.left >= (screenW * 0.75f).toInt()) {
                return DexWindowChromeLayout.clampVisual(
                    DexDisplayState.WindowBounds(0, 0, screenW, availableH),
                    screenW, screenH, barPx, titleHeight, minW, maxW,
                )
            }
            return DexWindowChromeLayout.clampVisual(
                savedVisual, screenW, screenH, barPx, titleHeight, minW, maxW,
            )
        }
        val profile = profileFor(packageName)
        if (profile?.portraitDefault == true) {
            val width = (screenW * profile.portraitWidthRatio).roundToInt().coerceIn(minW, maxW)
            val left = ((screenW - width) / 2).coerceAtLeast(0)
            return DexDisplayState.WindowBounds(left, 0, left + width, availableH)
        }
        // 三星桌面新开/恢复的全宽自由窗默认落在 y=160 以下（上面还画着桌面时钟/天气）。
        // 车机上直接给全宽应用一整块 0..任务栏上沿的窗口，由自绘标题栏盖住顶部。
        if (taskBounds.right - taskBounds.left >= (screenW * 0.75f).toInt()) {
            return DexDisplayState.WindowBounds(0, 0, screenW, availableH)
        }
        return DexWindowChromeLayout.initialVisual(
            taskBounds, screenW, screenH, barPx, titleHeight, minW, maxW,
        )
    }

    /** 存储格式：`screenW,screenH,left,top,right,bottom`（visual 边界，含标题栏）。 */
    fun encodeSaved(visual: DexDisplayState.WindowBounds, screenW: Int, screenH: Int): String =
        listOf(screenW, screenH, visual.left, visual.top, visual.right, visual.bottom).joinToString(",")

    /** 副屏分辨率变化时按比例换算出 visual；合法性/最小宽度在 [targetVisual] 里统一校正。 */
    fun decodeSaved(raw: String?, screenW: Int, screenH: Int): DexDisplayState.WindowBounds? {
        if (raw.isNullOrBlank()) return null
        val v = raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (v.size != 6) return null
        val oldW = v[0]
        val oldH = v[1]
        if (oldW <= 0 || oldH <= 0) return null
        val bounds = DexDisplayState.WindowBounds(v[2], v[3], v[4], v[5])
        if (bounds.right <= bounds.left || bounds.bottom <= bounds.top) return null
        if (oldW == screenW && oldH == screenH) return bounds
        val sx = screenW.toFloat() / oldW
        val sy = screenH.toFloat() / oldH
        return DexDisplayState.WindowBounds(
            (bounds.left * sx).roundToInt(),
            (bounds.top * sy).roundToInt(),
            (bounds.right * sx).roundToInt(),
            (bounds.bottom * sy).roundToInt(),
        )
    }

    /** 保存前按当前策略校正宽度并限制在屏幕内，防止旧数据/异常边界把下次打开带坏。 */
    fun sanitizeForSave(
        packageName: String,
        visual: DexDisplayState.WindowBounds,
        screenW: Int,
        screenH: Int,
    ): DexDisplayState.WindowBounds {
        val minW = minWidthPx(packageName, screenW)
        val maxW = maxNormalWidthPx(packageName, screenW)
        val w = (visual.right - visual.left).coerceIn(minW, maxW)
        val h = (visual.bottom - visual.top).coerceIn(1, screenH)
        val left = visual.left.coerceIn(0, (screenW - w).coerceAtLeast(0))
        val top = visual.top.coerceIn(0, (screenH - h).coerceAtLeast(0))
        return DexDisplayState.WindowBounds(left, top, left + w, top + h)
    }
}

/** 记住每个应用最后一次常规（非最大化）窗口尺寸，重开应用时恢复。 */
internal object DexWindowProfiles {
    private const val PREFS = "dex_window_profiles"
    private const val KEY_PREFIX = "visual_"

    @Volatile
    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun savedVisual(packageName: String, screenW: Int, screenH: Int): DexDisplayState.WindowBounds? {
        if (packageName.isBlank()) return null
        val raw = prefs?.getString(KEY_PREFIX + packageName, null) ?: return null
        return DexWindowProfilePolicy.decodeSaved(raw, screenW, screenH)
    }

    fun saveVisual(packageName: String, visual: DexDisplayState.WindowBounds, screenW: Int, screenH: Int) {
        val p = prefs ?: return
        if (packageName.isBlank() || screenW <= 0 || screenH <= 0) return
        if (visual.right <= visual.left || visual.bottom <= visual.top) return
        val safe = DexWindowProfilePolicy.sanitizeForSave(packageName, visual, screenW, screenH)
        p.edit()
            .putString(KEY_PREFIX + packageName, DexWindowProfilePolicy.encodeSaved(safe, screenW, screenH))
            .apply()
    }
}