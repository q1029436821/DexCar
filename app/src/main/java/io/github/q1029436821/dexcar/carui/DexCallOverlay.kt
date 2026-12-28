package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import io.github.q1029436821.dexcar.session.DexCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * DeX 副屏来电浮窗。
 *
 * 电话（系统拨号通知/蜂窝状态）和微信语音/视频来电统一走 [CarCallPopup]；
 * 画成一张位图叠在 [DexWallpaperCompositor] 最上层，随车机视频流一起输出，
 * 不依赖 DeX 通知栏是否展开，也不创建额外 Window 抢焦点。
 */
internal object DexCallOverlay {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var job: Job? = null
    private var appContext: Context? = null
    private var compositor: DexWallpaperCompositor? = null
    private var width = 0
    private var height = 0

    /** 当前主数据流最新一帧；预览只用于探针验证，不参与正常显示。 */
    private var latest: CarCallPopup? = null
    private var preview: CarCallPopup? = null
    private var active = false

    private var shown: MapCallPopup? = null
    private var pressed: MapCallPopup? = null
    private var pressedAction: CarCallAction? = null

    @Synchronized
    fun start(context: Context, comp: DexWallpaperCompositor, screenWidth: Int, screenHeight: Int) {
        stopLocked()
        val app = context.applicationContext
        appContext = app
        compositor = comp
        width = screenWidth
        height = screenHeight
        active = true
        latest = runCatching { CarCallPopup.current(app) }.getOrNull()
        renderLocked(app, latest)
        job = scope.launch {
            CarCallPopup.updates(app).collect { next ->
                onPopup(app, next)
            }
        }
        DexCarRepo.log("CARUI-CALL: overlay start ${screenWidth}x$screenHeight initial=${latest?.state?.name ?: "none"}")
    }

    @Synchronized
    fun stop() {
        stopLocked()
    }

    private fun stopLocked() {
        active = false
        job?.cancel()
        job = null
        latest = null
        preview = null
        shown = null
        pressed = null
        pressedAction = null
        compositor?.let { comp ->
            runCatching { comp.setCallBitmap(null, 0, 0) }
        }
        compositor = null
        appContext = null
        width = 0
        height = 0
    }

    /** 探针/调试用：直接展示一条假来电，传 null 恢复真实通话状态。 */
    @Synchronized
    fun showPreview(context: Context, popup: CarCallPopup?) {
        val app = context.applicationContext
        preview = popup
        if (!active) return
        renderLocked(app, popup ?: latest)
    }

    @Synchronized
    private fun onPopup(context: Context, popup: CarCallPopup?) {
        latest = popup
        if (preview != null) return
        renderLocked(context, popup)
    }

    private fun renderLocked(context: Context, popup: CarCallPopup?) {
        val comp = compositor ?: return
        if (popup == null) {
            shown = null
            pressed = null
            pressedAction = null
            comp.setCallBitmap(null, 0, 0)
            DexCarRepo.log("CARUI-CALL: overlay hide")
            return
        }
        val safe = CarDisplayLayout.contentBounds(width, height)
        val layout = MapCallPopup.layout(popup, safe)
        val bounds = layout.bounds
        val bitmap = runCatching {
            Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888).also { bmp ->
                layout.draw(context, Canvas(bmp), null)
            }
        }.onFailure {
            DexCarRepo.log("CARUI-CALL: overlay bitmap failed ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull() ?: return
        shown = layout
        pressed = null
        pressedAction = null
        comp.setCallBitmap(bitmap, bounds.x, bounds.y)
        DexCarRepo.log(
            "CARUI-CALL: overlay show state=${popup.state.name} wechat=${popup.wechat} " +
                "caller=${popup.callerLabel != null} actions=${popup.actions} bounds=$bounds",
        )
    }

    /**
     * 外来触摸先判断来电浮窗；DOWN 落在卡片内就整段消费，UP 时仍命中同一按钮才执行接听/挂断。
     * 返回 true 表示事件已被浮窗吃掉，不能再下发到 DeX 应用或自绘标题栏。
     */
    @Synchronized
    fun onTouch(frame: CarTouchFrame, current: () -> Boolean = { true }): Boolean {
        if (!active) return false
        val popup = shown
        val masked = frame.masked
        val x = frame.x
        val y = frame.y
        if (masked == MotionEvent.ACTION_DOWN) {
            val hit = popup?.takeIf { it.contains(x, y) } ?: return false
            pressed = hit
            pressedAction = hit.actionAt(x, y)
            return true
        }
        val pressedPopup = pressed ?: return false
        when (masked) {
            MotionEvent.ACTION_MOVE -> if (pressedPopup.actionAt(x, y) != pressedAction) pressedAction = null
            MotionEvent.ACTION_POINTER_DOWN -> pressedAction = null
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val action = pressedAction
                pressed = null
                pressedAction = null
                if (masked == MotionEvent.ACTION_UP && action != null && popup == pressedPopup &&
                    pressedPopup.actionAt(x, y) == action && current()) {
                    val context = appContext
                    val ok = context != null && runCatching {
                        pressedPopup.call.dispatch(context, action) {
                            active && shown == pressedPopup && current()
                        }
                        true
                    }.getOrDefault(false)
                    DexCarRepo.log("CARUI-CALL: overlay tap action=$action call=${pressedPopup.call.state} ok=$ok")
                }
            }
        }
        return true
    }
}