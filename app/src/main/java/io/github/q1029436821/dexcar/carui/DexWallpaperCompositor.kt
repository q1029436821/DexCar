package io.github.q1029436821.dexcar.carui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import io.github.q1029436821.dexcar.session.DexCarRepo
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
 * 应用在前台时 key=0，画面保持原样（不会把应用里的黑色内容也抠掉）。
 */
class DexWallpaperCompositor private constructor(
    private val output: Surface,
    private val width: Int,
    private val height: Int,
) {
    private val thread = HandlerThread("dex-wallpaper").apply { start() }
    private val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay? = null
    private var eglContext: EGLContext? = null
    private var eglSurface: EGLSurface? = null

    private var dexProgram = 0
    private var wallpaperProgram = 0
    private var dexTexture = 0
    private var wallpaperTexture = 0
    private var wallpaperReady = false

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
            return
        }
        val prepared = centerCrop(bitmap, width, height)
        handler.post {
            uploadWallpaper(prepared)
            render()
        }
    }

    fun release() {
        val latch = CountDownLatch(1)
        handler.post {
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
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 0,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val configCount = IntArray(1)
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, configCount, 0) || configCount[0] <= 0) {
            return false
        }
        val config = configs[0] ?: return false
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
        st.setOnFrameAvailableListener({ render() }, handler)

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
            surfaceTexture?.getTransformMatrix(texMatrix)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

            val key = if (wallpaperReady && DexOverlayState.desktopVisible) 1f else 0f
            if (key > 0f) drawWallpaper()
            drawDex(key)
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

    private fun drawDex(key: Float) {
        GLES20.glUseProgram(dexProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, dexTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(dexProgram, "sTexture"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(dexProgram, "uMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(dexProgram, "uKey"), key)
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
        private const val DEX_FS = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTex;
uniform samplerExternalOES sTexture;
uniform float uKey;
void main() {
    vec4 c = texture2D(sTexture, vTex);
    float m = max(c.r, max(c.g, c.b));
    float a = mix(1.0, step(0.02, m), uKey);
    gl_FragColor = vec4(c.rgb, c.a * a);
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

        fun create(output: Surface, width: Int, height: Int): DexWallpaperCompositor? {
            val compositor = DexWallpaperCompositor(output, width, height)
            if (!compositor.start()) {
                compositor.release()
                return null
            }
            return compositor
        }

        /** 相册里选好的图片会拷到应用私有目录，这里只负责解码。 */
        fun loadWallpaper(context: android.content.Context): Bitmap? {
            val path = CarUiSettings.dexWallpaperPath ?: return null
            return runCatching { BitmapFactory.decodeFile(path) }.getOrNull()
        }
    }
}
