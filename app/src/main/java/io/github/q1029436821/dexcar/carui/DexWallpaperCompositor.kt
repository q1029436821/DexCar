package io.github.q1029436821.dexcar.carui

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.view.Surface
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.spike.SpikeShell
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * DeX 虚显的壁纸合成层。
 *
 * 系统 WMS 不会给虚拟屏创建壁纸窗口（`setBitmap` 能成功但永远不画），所以壁纸只能由 DexCar
 * 自己垫在 DeX 画面下面：VirtualDisplay 画到 SurfaceTexture，GL 里先铺壁纸，再把 DeX 帧
 * 叠上去；桌面模式下把 DeX 的纯黑背景 key 成透明，壁纸就会从桌面后面透出来。
 * 打开自由窗口时窗口内保持原样不透明，窗口外仍按桌面模式 key 黑底，这样桌面上的小组件和图标
 * 不会被静态壁纸盖掉；只有没有壁纸或画面过渡时才整帧不透明输出。
 */
class DexWallpaperCompositor private constructor(
    private val output: Surface,
    private val width: Int,
    private val height: Int,
) {
    private val thread = HandlerThread("dex-wallpaper").apply { start() }
    private val handler = Handler(thread.looper)
    /** 顶层窗口结构切换（开第二个应用/切窗）时短暂关闭抠黑，等新窗口帧稳定后再按蒙版合成。 */
    private var lastMaskTransitionSerial = 0L
    private var maskSuppressUntilNs = 0L
    private val maskRestore = Runnable { render() }
    private val maskRects = FloatArray(MAX_MASKS * 4)

    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null

    private var dexProgram = 0
    private var wallpaperProgram = 0
    private var dexTexture = 0
    private var wallpaperTexture = 0
    @Volatile private var wallpaperReady = false
    @Volatile private var outputPaused = false
    private var lockBarTexture = 0
    @Volatile private var lockBarReady = false
    @Volatile private var lockBarHeightPx = 0
    /** 锁屏应用抽屉等整块叠加层：从输出画面顶部向下铺，高度 = 屏幕高 - 任务栏高。 */
    private var overlayTexture = 0
    @Volatile private var overlayReady = false
    @Volatile private var overlayHeightPx = 0
    /** 自由窗口自绘标题栏：贴在窗口顶部的一条窄位图，可只改位置不重传纹理。 */
    private var chromeTexture = 0
    private var chromeReady = false
    private var chromeLeft = 0
    private var chromeTop = 0
    private var chromeWidthPx = 0
    private var chromeHeightPx = 0
    /** 来电浮窗位图：位置由 MapCallPopup 布局决定，随 DeX 帧一起合成。 */
    private var callTexture = 0
    @Volatile private var callReady = false
    private var callLeft = 0
    private var callTop = 0
    private var callWidthPx = 0
    private var callHeightPx = 0

    /** 调试：把 GL 合成器真正送往编码器的画面读回成 PNG，用于核对车机实际所见画面。 */
    @Volatile private var dumpRequestPath: String? = null

    fun dumpCompositeFrame(path: String) {
        dumpRequestPath = path
        handler.post { render() }
    }

    private fun flushDumpIfRequested() {
        val path = dumpRequestPath ?: return
        dumpRequestPath = null
        runCatching {
            val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
            buf.rewind()
            val raw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(buf)
            val matrix = android.graphics.Matrix().apply { postScale(1f, -1f) }
            val flipped = Bitmap.createBitmap(raw, 0, 0, width, height, matrix, false)
            java.io.File(path).outputStream().use { out ->
                flipped.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            raw.recycle()
            if (flipped !== raw) flipped.recycle()
            DexCarRepo.log("DEX-DIAG: composite_frame saved path=$path")
        }.onFailure {
            DexCarRepo.log("DEX-DIAG: composite_frame failed ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 合成器输出画布尺寸（与虚拟屏/编码器一致）。 */
    val viewportWidth: Int get() = width
    val viewportHeight: Int get() = height

    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    private val texMatrix = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(QUAD); position(0) }
    private val uv: FloatBuffer = ByteBuffer.allocateDirect(UV.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(UV); position(0) }
    // SurfaceTexture 的图默认上下颠倒，纹理矩阵会把它翻回来；壁纸 UV 已经手动翻过一次，
    // 所以 DeX 帧要用不带翻转的一套 UV，否则车机上任务栏会跑到顶部、画面倒置。
    private val uvDex: FloatBuffer = ByteBuffer.allocateDirect(UV_DEX.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(UV_DEX); position(0) }

    /** 交给 VirtualDisplay 消费的 Surface。 */
    val surface: Surface get() = inputSurface ?: output

    fun setWallpaper(bitmap: Bitmap?) {
        if (bitmap == null) {
            wallpaperReady = false
            // 静止画面不会再来帧回调，必须主动重绘一次才能立刻撤掉旧壁纸。
            handler.post { render() }
            return
        }
        val prepared = centerCrop(bitmap, width, height)
        handler.post {
            // release() 之后 GL 上下文已销毁：跳过上传并回收位图，避免无上下文 GL 调用。
            if (eglSurface == null) {
                if (!prepared.isRecycled) prepared.recycle()
                return@post
            }
            uploadWallpaper(prepared)
            render()
        }
    }

    /**
     * 锁屏补位任务栏叠加层：传入整条任务栏位图（宽=输出宽，高=任务栏高），null 表示撤掉。
     * 直接画在合成器输出最上层，随视频流编码，不依赖 WindowManager/锁屏策略。
     */
    fun setLockBarBitmap(bitmap: Bitmap?, heightPx: Int) {
        handler.post {
            if (eglSurface == null) {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                return@post
            }
            if (bitmap == null || heightPx <= 0) {
                lockBarReady = false
                lockBarHeightPx = 0
            } else {
                uploadLockBar(bitmap, heightPx)
                lockBarHeightPx = heightPx
                lockBarReady = true
            }
            render()
        }
    }

    private fun uploadLockBar(bitmap: Bitmap, heightPx: Int) {
        if (lockBarTexture == 0) {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            lockBarTexture = textures[0]
        }
        uploadArgbTexture(bitmap, lockBarTexture)
    }

    /**
     * 锁屏应用抽屉叠加层：整张位图顶部对齐贴进输出画面，具体绘制区域由位图自己决定；
     * null 表示收起。与锁屏任务栏一样走合成器，不创建 Window、不抢焦点。
     */
    fun setOverlayBitmap(bitmap: Bitmap?, heightPx: Int) {
        handler.post {
            if (eglSurface == null) {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                return@post
            }
            if (bitmap == null || heightPx <= 0) {
                overlayReady = false
                overlayHeightPx = 0
            } else {
                if (overlayTexture == 0) {
                    val textures = IntArray(1)
                    GLES20.glGenTextures(1, textures, 0)
                    overlayTexture = textures[0]
                }
                uploadArgbTexture(bitmap, overlayTexture)
                overlayHeightPx = heightPx
                overlayReady = true
            }
            render()
        }
    }

    /**
     * 来电浮窗位图：按像素矩形贴在合成输出最上层，null 表示收起。
     * 与锁屏任务栏/自绘标题栏共用一条 GL 合成链，不额外创建 Window。
     */
    fun setCallBitmap(bitmap: Bitmap?, left: Int, top: Int) {
        val w = bitmap?.width ?: 0
        val h = bitmap?.height ?: 0
        handler.post {
            if (eglSurface == null) {
                if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
                return@post
            }
            if (bitmap == null || w <= 0 || h <= 0) {
                callReady = false
                callWidthPx = 0
                callHeightPx = 0
            } else {
                if (callTexture == 0) {
                    val textures = IntArray(1)
                    GLES20.glGenTextures(1, textures, 0)
                    callTexture = textures[0]
                }
                uploadArgbTexture(bitmap, callTexture)
                callLeft = left
                callTop = top
                callWidthPx = w
                callHeightPx = h
                callReady = true
            }
            render()
        }
    }

    /** 自由窗口标题栏整条位图：上传纹理并定位到 (left, top)，null 用 [clearChrome]。 */
    fun setChromeBitmap(bitmap: Bitmap, left: Int, top: Int) {
        val w = bitmap.width
        val h = bitmap.height
        handler.post {
            if (eglSurface == null) {
                if (!bitmap.isRecycled) bitmap.recycle()
                return@post
            }
            if (chromeTexture == 0) {
                val textures = IntArray(1)
                GLES20.glGenTextures(1, textures, 0)
                chromeTexture = textures[0]
            }
            uploadArgbTexture(bitmap, chromeTexture)
            chromeLeft = left
            chromeTop = top
            chromeWidthPx = w
            chromeHeightPx = h
            chromeReady = true
            render()
        }
    }

    /** 拖动时只移动标题栏位置，不重新生成/上传位图。 */
    fun setChromePosition(left: Int, top: Int) {
        handler.post {
            if (chromeLeft == left && chromeTop == top) return@post
            chromeLeft = left
            chromeTop = top
            if (chromeReady) render()
        }
    }

    fun clearChrome() {
        handler.post {
            if (!chromeReady) return@post
            chromeReady = false
            render()
        }
    }

    private fun uploadArgbTexture(bitmap: Bitmap, texture: Int) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        if (!bitmap.isRecycled) bitmap.recycle()
    }

    /** 桌面/应用切换时立即按新的 key 重绘；不能等下一帧 SurfaceTexture 回调，静止画面会一直残留壁纸。 */
    fun requestRender() {
        handler.post { render() }
    }

    /**
     * 车机收回主屏时暂停向编码器输出画面，但继续 updateTexImage 消费虚拟屏送来的 buffer，
     * 避免 SurfaceTexture 队列塞满反过来卡住 DeX；恢复时立即补画一帧。
     */
    fun setOutputPaused(paused: Boolean) {
        if (outputPaused == paused) return
        outputPaused = paused
        if (!paused) handler.post { render() }
    }

    fun release() {
        if (active === this) active = null
        lockBarReady = false
        overlayReady = false
        chromeReady = false
        callReady = false
        val latch = CountDownLatch(1)
        handler.post {
            runCatching { handler.removeCallbacks(maskRestore) }
            runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
            runCatching { surfaceTexture?.release() }
            runCatching { inputSurface?.release() }
            surfaceTexture = null
            inputSurface = null
            runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
            runCatching { if (eglTextureSurface()) EGL14.eglDestroySurface(eglDisplay, eglSurface) }
            runCatching { if (eglContext != null) EGL14.eglDestroyContext(eglDisplay, eglContext) }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglSurface = null
            eglContext = null
            eglDisplay = null
            latch.countDown()
        }
        runCatching { latch.await(2, TimeUnit.SECONDS) }
        thread.quitSafely()
    }

    private fun eglTextureSurface(): Boolean = eglSurface != null && eglSurface != EGL14.EGL_NO_SURFACE

    private fun start(): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        handler.post {
            ok = runCatching { initGl() }.getOrElse {
                DexCarRepo.log("DEX: 壁纸合成初始化失败 ${it.javaClass.simpleName}: ${it.message}")
                false
            }
            latch.countDown()
        }
        latch.await(3, TimeUnit.SECONDS)
        return ok
    }

    private fun initGl(): Boolean {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) return false
        eglDisplay = display
        // 必须选 RGBA8888 的窗口配置。alpha=0 会落到 RGB888（24 位）配置，高通
        // c2.qti.avc.encoder 的输入 Surface 收到这种首帧会直接报 error_neg_-2147483648，
        // 导致整个 DeX 会话 frames=0。EGL_RECORDABLE_ANDROID 让驱动优先给 RGBA 可编码配置；
        // 个别设备不认这个属性时退回只要求 alpha=8 的配置。
        fun chooseConfig(recordable: Boolean): EGLConfig? {
            val attribs = mutableListOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
            )
            if (recordable) {
                attribs += EGL_RECORDABLE_ANDROID
                attribs += 1
            }
            attribs += EGL14.EGL_NONE
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            val ok = EGL14.eglChooseConfig(display, attribs.toIntArray(), 0, configs, 0, 1, configCount, 0)
            return if (ok && configCount[0] > 0) configs[0] else null
        }
        val config = chooseConfig(true) ?: chooseConfig(false) ?: return false
        val context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        if (context == EGL14.EGL_NO_CONTEXT) return false
        eglContext = context
        val surface = EGL14.eglCreateWindowSurface(
            display, config, output,
            intArrayOf(EGL14.EGL_NONE), 0,
        )
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) return false
        eglSurface = surface
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return false

        dexProgram = buildProgram(DEX_VS, DEX_FS)
        wallpaperProgram = buildProgram(WALLPAPER_VS, WALLPAPER_FS)
        if (dexProgram == 0 || wallpaperProgram == 0) return false
        run {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            lockBarTexture = textures[0]
        }

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        dexTexture = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dexTexture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        val st = SurfaceTexture(dexTexture)
        st.setDefaultBufferSize(width, height)
        surfaceTexture = st
        inputSurface = Surface(st)
        st.setOnFrameAvailableListener({
            CarUiCaster.noteContentChanged()
            render()
        }, handler)

        render()
        DexCarRepo.log("DEX: 壁纸合成已启动 ${width}x$height")
        return true
    }

    private fun uploadWallpaper(bitmap: Bitmap) {
        if (wallpaperTexture == 0) {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            wallpaperTexture = textures[0]
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wallpaperTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        if (!bitmap.isRecycled) bitmap.recycle()
        wallpaperReady = true
    }

    private fun render() {
        if (eglSurface == null || surfaceTexture == null) return
        runCatching {
            surfaceTexture?.updateTexImage()
            // 主屏被车机收回时不往编码器输入 Surface 提交新帧，避免黑屏期间仍满载编码。
            if (outputPaused) return
            surfaceTexture?.getTransformMatrix(texMatrix)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            val nowNs = System.nanoTime()
            val transitionSerial = DexDisplayState.maskTransitionSerial
            if (transitionSerial != lastMaskTransitionSerial) {
                lastMaskTransitionSerial = transitionSerial
                maskSuppressUntilNs = nowNs + MASK_TRANSITION_HOLD_MS * 1_000_000L
                handler.removeCallbacks(maskRestore)
                handler.postDelayed(maskRestore, MASK_TRANSITION_HOLD_MS + 20L)
            }
            val desktopVisible = DexDisplayState.desktopVisible
            // 桌面在前，或桌面仍垫在通知栏/原生多任务面板后面：都保持壁纸垫底并抠掉虚拟屏黑底。
            val homeBackdrop = DexDisplayState.homeBackdropVisible
            val hasFreeform = !desktopVisible && DexDisplayState.freeformMaskBounds.isNotEmpty()
            // 自由窗口区域立即生效，不再经历 300ms“清空蒙版”过渡：过渡期间旧逻辑会把 key 算成 0，
            // 桌面背景瞬间从壁纸变成不透明纯黑（切换应用/开面板时整屏闪黑的主因）。
            // 蒙版尚未更新到新窗口的那一两帧，至少保持桌面抠黑+壁纸垫底，不会整屏黑掉。
            val masks = if (hasFreeform) {
                DexDisplayState.freeformMaskBounds.take(MAX_MASKS)
            } else {
                emptyList()
            }
            // 只要桌面或自由窗口在场就开启抠黑（自由窗口内由蒙版强制不透明）；
            // 过渡帧即使蒙版为空也保持 key=1，避免桌面/壁纸被不透明黑背景盖住。
            val key = if (wallpaperReady && (desktopVisible || hasFreeform || homeBackdrop)) 1f else 0f
            if (key > 0f) drawWallpaper()
            drawDex(key, masks)
            if (chromeReady) drawChrome()
            if (overlayReady) drawOverlayTop()
            if (lockBarReady) drawLockBar()
            if (callReady) drawCall()
            flushDumpIfRequested()
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        }.onFailure {
            DexCarRepo.log("DEX: 壁纸合成帧失败 ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun drawWallpaper() {
        GLES20.glUseProgram(wallpaperProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, wallpaperTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(wallpaperProgram, "sTexture"), 0)
        val pos = GLES20.glGetAttribLocation(wallpaperProgram, "aPos")
        val tex = GLES20.glGetAttribLocation(wallpaperProgram, "aTex")
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(pos)
        uv.position(0)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
    }

    /** 锁屏补位任务栏：把整条任务栏位图贴在输出画面最底部（NDC y=-1 起，高度按 px 换算）。 */
    private fun drawLockBar() {
        val h = lockBarHeightPx.coerceIn(1, height)
        val yTop = -1f + 2f * h.toFloat() / height.toFloat()
        val quadData = floatArrayOf(-1f, -1f, 1f, -1f, -1f, yTop, 1f, yTop)
        val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quadData); position(0) }
        GLES20.glUseProgram(wallpaperProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lockBarTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(wallpaperProgram, "sTexture"), 0)
        val pos = GLES20.glGetAttribLocation(wallpaperProgram, "aPos")
        val tex = GLES20.glGetAttribLocation(wallpaperProgram, "aTex")
        quadBuf.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
        GLES20.glEnableVertexAttribArray(pos)
        uv.position(0)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glEnableVertexAttribArray(tex)
        // 位图上传是预乘 alpha，用 ONE / ONE_MINUS_SRC_ALPHA 才能保留高亮/图标原色。
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /** 来电浮窗：贴在输出画面顶部的圆角卡片，压在所有 DeX 帧/任务栏/抽屉/标题栏之上。 */
    private fun drawCall() {
        if (callWidthPx <= 0 || callHeightPx <= 0) return
        val x0 = -1f + 2f * callLeft.toFloat() / width.toFloat()
        val x1 = -1f + 2f * (callLeft + callWidthPx).toFloat() / width.toFloat()
        val yTop = 1f - 2f * callTop.toFloat() / height.toFloat()
        val yBottom = 1f - 2f * (callTop + callHeightPx).toFloat() / height.toFloat()
        val quadData = floatArrayOf(x0, yBottom, x1, yBottom, x0, yTop, x1, yTop)
        val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quadData); position(0) }
        GLES20.glUseProgram(wallpaperProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, callTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(wallpaperProgram, "sTexture"), 0)
        val pos = GLES20.glGetAttribLocation(wallpaperProgram, "aPos")
        val tex = GLES20.glGetAttribLocation(wallpaperProgram, "aTex")
        quadBuf.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
        GLES20.glEnableVertexAttribArray(pos)
        uv.position(0)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /** 自由窗口标题栏：按像素矩形贴在合成输出上，位置可随拖动实时变化。 */
    private fun drawChrome() {
        if (chromeWidthPx <= 0 || chromeHeightPx <= 0) return
        val x0 = -1f + 2f * chromeLeft.toFloat() / width.toFloat()
        val x1 = -1f + 2f * (chromeLeft + chromeWidthPx).toFloat() / width.toFloat()
        val yTop = 1f - 2f * chromeTop.toFloat() / height.toFloat()
        val yBottom = 1f - 2f * (chromeTop + chromeHeightPx).toFloat() / height.toFloat()
        val quadData = floatArrayOf(x0, yBottom, x1, yBottom, x0, yTop, x1, yTop)
        val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quadData); position(0) }
        GLES20.glUseProgram(wallpaperProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, chromeTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(wallpaperProgram, "sTexture"), 0)
        val pos = GLES20.glGetAttribLocation(wallpaperProgram, "aPos")
        val tex = GLES20.glGetAttribLocation(wallpaperProgram, "aTex")
        quadBuf.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
        GLES20.glEnableVertexAttribArray(pos)
        uv.position(0)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /** 整块叠加层（应用抽屉）：顶部对齐贴进输出画面，高度按 px 换算（NDC y=1 向下）。 */
    private fun drawOverlayTop() {
        val h = overlayHeightPx.coerceIn(1, height)
        val yBottom = 1f - 2f * h.toFloat() / height.toFloat()
        val quadData = floatArrayOf(-1f, yBottom, 1f, yBottom, -1f, 1f, 1f, 1f)
        val quadBuf = ByteBuffer.allocateDirect(quadData.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(quadData); position(0) }
        GLES20.glUseProgram(wallpaperProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(wallpaperProgram, "sTexture"), 0)
        val pos = GLES20.glGetAttribLocation(wallpaperProgram, "aPos")
        val tex = GLES20.glGetAttribLocation(wallpaperProgram, "aTex")
        quadBuf.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
        GLES20.glEnableVertexAttribArray(pos)
        uv.position(0)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, uv)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    private fun drawDex(key: Float, windows: List<DexDisplayState.WindowBounds>) {
        GLES20.glUseProgram(dexProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dexTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(dexProgram, "sTexture"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(dexProgram, "uMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(dexProgram, "uKey"), key)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(dexProgram, "uViewport"), width.toFloat(), height.toFloat())
        val count = windows.size.coerceAtMost(MAX_MASKS)
        maskRects.fill(0f)
        for (i in 0 until count) {
            val window = windows[i]
            val base = i * 4
            maskRects[base] = window.left.toFloat()
            maskRects[base + 1] = window.top.toFloat()
            maskRects[base + 2] = window.right.toFloat()
            maskRects[base + 3] = window.bottom.toFloat()
        }
        GLES20.glUniform1i(GLES20.glGetUniformLocation(dexProgram, "uWindowCount"), count)
        val rectsLoc = GLES20.glGetUniformLocation(dexProgram, "uWindowRects[0]").let {
            if (it >= 0) it else GLES20.glGetUniformLocation(dexProgram, "uWindowRects")
        }
        GLES20.glUniform4fv(rectsLoc, MAX_MASKS, maskRects, 0)
        val pos = GLES20.glGetAttribLocation(dexProgram, "aPos")
        val tex = GLES20.glGetAttribLocation(dexProgram, "aTex")
        quad.position(0)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(pos)
        uvDex.position(0)
        GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, uvDex)
        GLES20.glEnableVertexAttribArray(tex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
        GLES20.glDisableVertexAttribArray(tex)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs) ?: return 0
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs) ?: return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, v)
        GLES20.glAttachShader(program, f)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            DexCarRepo.log("DEX: 壁纸 shader 链接失败 ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        return program
    }

    private fun compile(type: Int, source: String): Int? {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            DexCarRepo.log("DEX: 壁纸 shader 编译失败 ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return null
        }
        return shader
    }

    private fun centerCrop(source: Bitmap, w: Int, h: Int): Bitmap {
        if (source.width == w && source.height == h) return source
        val scale = maxOf(w.toFloat() / source.width, h.toFloat() / source.height)
        val sw = (w / scale).toInt().coerceAtMost(source.width)
        val sh = (h / scale).toInt().coerceAtMost(source.height)
        val sx = (source.width - sw) / 2
        val sy = (source.height - sh) / 2
        val target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(target).drawBitmap(source, Rect(sx, sy, sx + sw, sy + sh), Rect(0, 0, w, h), null)
        return target
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        /** 同时保持不透明的自由窗口数量上限（One UI DeX 多窗口实际远低于此值）。 */
        private const val MAX_MASKS = 8
        /** 顶层窗口结构变化后的防闪黑过渡时长：等 SurfaceTexture 收到新窗口布局帧再恢复抠黑。 */
        private const val MASK_TRANSITION_HOLD_MS = 300L
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val UV = floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        private val UV_DEX = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

        private const val DEX_VS = """
attribute vec4 aPos;
attribute vec2 aTex;
uniform mat4 uMatrix;
varying vec2 vTex;
void main() {
    gl_Position = aPos;
    vTex = (uMatrix * vec4(aTex, 0.0, 1.0)).xy;
}
"""
        internal const val DEX_FS = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTex;
uniform samplerExternalOES sTexture;
uniform float uKey;
uniform vec2 uViewport;
uniform vec4 uWindowRects[8];
uniform int uWindowCount;
void main() {
    vec4 c = texture2D(sTexture, vTex);
    float m = max(c.r, max(c.g, c.b));
    // gl_FragCoord 原点在左下；转成副屏左上原点的像素坐标，判断当前像素是否在任一自由窗口内。
    // 自由窗口模式：所有可见窗口内都强制不透明（应用里的黑色不能被抠穿）；只有所有窗口外
    // 才透明露壁纸，这样同时开多个应用时下层窗口不会被单矩形蒙版抠没，重叠区也不会闪黑。
    vec2 p = vec2(gl_FragCoord.x, uViewport.y - gl_FragCoord.y);
    float inside = 0.0;
    for (int i = 0; i < 8; i++) {
        vec4 r = uWindowRects[i];
        float hit = step(r.x, p.x) * step(p.x, r.z) *
            step(r.y, p.y) * step(p.y, r.w);
        float active = step(float(i) + 0.5, float(uWindowCount));
        inside = max(inside, hit * active);
    }
    float keyAlpha = step(0.02, m);
    float desktopAlpha = mix(1.0, keyAlpha, uKey);
    // 锁屏/多窗口下即使打开了自由窗口，桌面仍会画在窗口外；窗口外必须继续按桌面模式抠黑，
    // 保留小组件和图标等非黑像素，不能直接把窗口外全部透明掉只露静态壁纸。
    // 旧写法在存在自由窗口时直接用 inside 覆盖透明度，窗口外的小组件/图标被一起丢掉，
    // 看起来就是打开应用后桌面小组件藏到了壁纸后面，点一下触发重绘才闪出来又消失。
    float a = max(desktopAlpha, inside);
    gl_FragColor = vec4(c.rgb, a);
}
"""
        private const val WALLPAPER_VS = """
attribute vec4 aPos;
attribute vec2 aTex;
varying vec2 vTex;
void main() {
    gl_Position = aPos;
    vTex = aTex;
}
"""
        private const val WALLPAPER_FS = """
precision mediump float;
varying vec2 vTex;
uniform sampler2D sTexture;
void main() {
    gl_FragColor = texture2D(sTexture, vTex);
}
"""

        /** 当前会话正在使用的合成器；锁屏补位任务栏直接往这里贴位图，不建任何窗口。 */
        @Volatile var active: DexWallpaperCompositor? = null
            private set

        fun create(output: Surface, width: Int, height: Int): DexWallpaperCompositor? {
            val compositor = DexWallpaperCompositor(output, width, height)
            if (!compositor.start()) {
                compositor.release()
                return null
            }
            active = compositor
            return compositor
        }

        /**
         * 壁纸来源：
         * 1. 应用内「DeX 桌面壁纸」选的图片（私有目录文件）；
         * 2. 没选过时回退到系统当前壁纸。用户在三星 DeX 桌面长按 → 壁纸 设置完成后，
         *    虚拟屏没有 wallpaper 窗口，只能由这里读出系统壁纸再垫到底下。
         */
        fun loadWallpaper(context: Context): Bitmap? {
            val path = CarUiSettings.dexWallpaperPath
            if (path != null) {
                val file = File(path)
                val exists = file.isFile
                val bytes = if (exists) file.length() else -1L
                val result = runCatching { BitmapFactory.decodeFile(path) }
                val bitmap = result.getOrNull()
                if (bitmap != null) {
                    DexCarRepo.log("DEX: 壁纸来源=自定义 path=$path bytes=$bytes size=${bitmap.width}x${bitmap.height}")
                    return bitmap
                }
                val err = result.exceptionOrNull()
                DexCarRepo.log(
                    "DEX: 壁纸加载失败[自定义] path=$path exists=$exists bytes=$bytes " +
                        "error=${err?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "decodeFile=null"}",
                )
            } else {
                DexCarRepo.log("DEX: 壁纸加载[自定义] 未选择")
            }
            return loadSystemWallpaper(context)
        }

        /**
         * 三星 DeX 桌面壁纸是独立的 WallpaperManager 类型（dumpsys wallpaper 里 mWhich=0x9，
         * 文件 /data/system/users/0/wallpaper_desktop_orig；标准 FLAG_SYSTEM=1、FLAG_LOCK=2，
         * 三星扩展位 8）。Android 14+ 普通 App 没有 READ_WALLPAPER_INTERNAL，直接调用
         * WallpaperManager 会 SecurityException；所以优先通过运行在 shell UID 的 SpikeShell
         * 代开壁纸文件（com.android.shell 持有 READ_WALLPAPER_INTERNAL），再退回 App 自己的
         * WallpaperManager 接口，并逐项记录失败原因。
         */
        private const val DEX_WALLPAPER_WHICH = 9

        // DEX_WALLPAPER_WHICH=9（FLAG_SYSTEM|三星扩展位）不在公开常量表里，这里是有意的；
        // 这些调用都在 runCatching 里做「能读就读，读不到算数」的尽力尝试，缺权限/被系统
        // 拒绝由调用方记录并继续走下一个来源，所以按设计不申请 MANAGE_EXTERNAL_STORAGE。
        @SuppressLint("MissingPermission", "WrongConstant")
        private fun loadSystemWallpaper(context: Context): Bitmap? {
            // 1) Shell UID 读取三星 DeX 桌面壁纸（Android 14+ 的可靠路径）。
            loadViaShell("dex", DEX_WALLPAPER_WHICH)?.let { return it }

            val wmResult = runCatching { WallpaperManager.getInstance(context) }
            val wm = wmResult.getOrNull()
            if (wm == null) {
                val err = wmResult.exceptionOrNull()
                DexCarRepo.log(
                    "DEX: 壁纸加载失败[WallpaperManager] " +
                        "error=${err?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "instance=null"}",
                )
            } else {
                // 2) 旧系统或已授权设备可直接通过 WallpaperManager 读取文件。
                val fileResult = runCatching { wm.getWallpaperFile(DEX_WALLPAPER_WHICH) }
                fileResult.exceptionOrNull()?.let {
                    DexCarRepo.log(
                        "DEX: 壁纸来源=app-file(which=$DEX_WALLPAPER_WHICH) 异常 " +
                            "${it.javaClass.simpleName}: ${it.message}",
                    )
                }
                if (fileResult.isSuccess) {
                    decodeWallpaperFile("app-file(which=$DEX_WALLPAPER_WHICH)", fileResult.getOrNull())
                        ?.let { return it }
                }
                // 3) Drawable 接口（DeX 类型 / 普通系统类型）。
                // getDrawable(int which) 是 API 34 才公开的方法：Android 12/13 上调用会抛
                // NoSuchMethodError（被 runCatching 接住，但每次都打一条误导性的“异常”日志），
                // 低于 34 直接跳过，改走下面的无参 drawable / peekDrawable。
                if (Build.VERSION.SDK_INT >= 34) {
                    val dexDrawable = runCatching { wm.getDrawable(DEX_WALLPAPER_WHICH) }
                    dexDrawable.exceptionOrNull()?.let {
                        DexCarRepo.log(
                            "DEX: 壁纸来源=app-drawable(which=$DEX_WALLPAPER_WHICH) 异常 " +
                                "${it.javaClass.simpleName}: ${it.message}",
                        )
                    }
                    dexDrawable.getOrNull()?.let { drawable ->
                        drawableToBitmap("app-drawable(which=$DEX_WALLPAPER_WHICH)", drawable)?.let { return it }
                    }
                }
                val sysDrawable = runCatching { wm.drawable }
                sysDrawable.exceptionOrNull()?.let {
                    DexCarRepo.log(
                        "DEX: 壁纸来源=app-drawable(system) 异常 " +
                            "${it.javaClass.simpleName}: ${it.message}",
                    )
                }
                sysDrawable.getOrNull()?.let { drawable ->
                    drawableToBitmap("app-drawable(system)", drawable)?.let { return it }
                }
                val peek = runCatching { wm.peekDrawable() }
                peek.exceptionOrNull()?.let {
                    DexCarRepo.log(
                        "DEX: 壁纸来源=app-peekDrawable(system) 异常 " +
                            "${it.javaClass.simpleName}: ${it.message}",
                    )
                }
                peek.getOrNull()?.let { drawable ->
                    drawableToBitmap("app-peekDrawable(system)", drawable)?.let { return it }
                }
            }

            // 4) shell 读取普通系统壁纸文件兜底。
            loadViaShell("system", WallpaperManager.FLAG_SYSTEM)?.let { return it }

            DexCarRepo.log(
                "DEX: 壁纸加载失败[全部来源] DeX/系统壁纸均不可读；" +
                    "请在 DexCar 设置的「DeX 桌面壁纸」里从相册选择壁纸",
            )
            return null
        }

        private fun loadViaShell(label: String, which: Int): Bitmap? {
            val pfd = SpikeShell.openWallpaper(which)
            if (pfd == null) {
                DexCarRepo.log("DEX: 壁纸来源=shell-file($label,which=$which) 不可用 null")
                return null
            }
            return decodeWallpaperFile("shell-file($label,which=$which)", pfd)
        }

        private fun decodeWallpaperFile(label: String, pfd: ParcelFileDescriptor?): Bitmap? {
            if (pfd == null) {
                DexCarRepo.log("DEX: 壁纸来源=$label 文件为空")
                return null
            }
            return pfd.use { descriptor ->
                val result = runCatching { BitmapFactory.decodeFileDescriptor(descriptor.fileDescriptor) }
                val bitmap = result.getOrNull()
                val err = result.exceptionOrNull()
                if (bitmap != null) {
                    DexCarRepo.log("DEX: 壁纸来源=$label size=${bitmap.width}x${bitmap.height}")
                } else {
                    DexCarRepo.log(
                        "DEX: 壁纸来源=$label 解码失败 " +
                            "error=${err?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "decode=null"}",
                    )
                }
                bitmap
            }
        }

        private fun drawableToBitmap(label: String, drawable: android.graphics.drawable.Drawable): Bitmap? {
            if (drawable is BitmapDrawable) {
                val bitmap = drawable.bitmap
                if (bitmap != null) {
                    DexCarRepo.log("DEX: 壁纸来源=$label size=${bitmap.width}x${bitmap.height}")
                } else {
                    DexCarRepo.log("DEX: 壁纸来源=$label BitmapDrawable.bitmap=null")
                }
                return bitmap
            }
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 1920
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 1080
            val result = runCatching {
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                    Canvas(bmp).also { canvas ->
                        drawable.setBounds(0, 0, canvas.width, canvas.height)
                        drawable.draw(canvas)
                    }
                }
            }
            val bitmap = result.getOrNull()
            if (bitmap != null) {
                DexCarRepo.log("DEX: 壁纸来源=$label size=${bitmap.width}x${bitmap.height}")
            } else {
                val err = result.exceptionOrNull()
                DexCarRepo.log(
                    "DEX: 壁纸来源=$label 转 bitmap 失败 " +
                        "error=${err?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "null"}",
                )
            }
            return bitmap
        }

        /** 用于会话期间检测壁纸变化；自定义壁纸看文件时间，否则看系统/DeX 壁纸 id。 */
        @SuppressLint("WrongConstant")
        fun wallpaperSignature(context: Context): String {
            val path = CarUiSettings.dexWallpaperPath
            if (path != null) {
                val file = File(path)
                return "file:${file.lastModified()}:${file.length()}"
            }
            val appDexId = runCatching {
                WallpaperManager.getInstance(context).getWallpaperId(DEX_WALLPAPER_WHICH)
            }.getOrDefault(-1)
            val appSysId = runCatching {
                WallpaperManager.getInstance(context).getWallpaperId(WallpaperManager.FLAG_SYSTEM)
            }.getOrDefault(-1)
            val dexId = if (appDexId >= 0) appDexId else SpikeShell.wallpaperId(DEX_WALLPAPER_WHICH)
            val sysId = if (appSysId >= 0) appSysId else SpikeShell.wallpaperId(WallpaperManager.FLAG_SYSTEM)
            return "system:$dexId:$sysId"
        }
    }
}
