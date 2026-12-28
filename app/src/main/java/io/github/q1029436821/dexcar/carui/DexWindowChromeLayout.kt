package io.github.q1029436821.dexcar.carui

/**
 * 自由窗口标题栏的纯几何/命中/边界计算（不碰 GL、不碰 Android View），方便单测覆盖。
 *
 * 坐标全部是副屏像素，左上角原点。窗口分两层：
 * - visual：车机上肉眼看到的整块窗口，顶部 [titleHeight] 像素是 DexCar 自绘标题栏
 * - content：真正交给 Android 任务使用的应用区域，等于 visual 顶部向下让出标题栏
 *
 * 之所以需要自绘：One UI 9 的 DeX 在 VirtualDisplay 上只给 freeform 任务窗口，不绘制
 * 系统标题栏/放大按钮，所以由合成器加一条标题栏、宿主接管拖动/放大/最小化/关闭触摸。
 */
internal object DexWindowChromeLayout {
    enum class Hit {
        NONE,
        DRAG,
        MAXIMIZE,
        RESTORE,
        MINIMIZE,
        CLOSE,
        RESIZE_LEFT,
        RESIZE_RIGHT,
        RESIZE_TOP,
        RESIZE_BOTTOM,
        RESIZE_TOP_LEFT,
        RESIZE_TOP_RIGHT,
        RESIZE_BOTTOM_LEFT,
        RESIZE_BOTTOM_RIGHT;

        val isResize: Boolean get() = this >= RESIZE_LEFT
        val isButton: Boolean get() = this == MAXIMIZE || this == RESTORE || this == MINIMIZE || this == CLOSE
    }

    /** 标题栏高度：720p=40px、1080p≈60px，按屏幕高度等比缩放。 */
    fun titleHeight(screenHeight: Int): Int =
        (screenHeight * 0.0555f + 0.5f).toInt().coerceIn(30, 84)

    fun buttonWidth(titleHeight: Int): Int =
        maxOf(64, (titleHeight * 1.9f + 0.5f).toInt())

    /** 关闭 / 最小化这类方形小按钮的宽度。 */
    fun iconButtonWidth(titleHeight: Int): Int =
        maxOf(36, (titleHeight * 0.9f + 0.5f).toInt())

    fun width(b: DexDisplayState.WindowBounds): Int = b.right - b.left
    fun height(b: DexDisplayState.WindowBounds): Int = b.bottom - b.top

    fun titleBarBounds(visual: DexDisplayState.WindowBounds, titleHeight: Int): DexDisplayState.WindowBounds =
        DexDisplayState.WindowBounds(visual.left, visual.top, visual.right, visual.top + titleHeight)

    /** 右侧「全屏 / 窗口」胶囊按钮（右起第 3 个）。 */
    fun maxButtonBounds(visual: DexDisplayState.WindowBounds, titleHeight: Int): DexDisplayState.WindowBounds {
        val iconW = iconButtonWidth(titleHeight)
        val bw = buttonWidth(titleHeight).coerceAtMost((width(visual) - 12).coerceAtLeast(24))
        val bh = (titleHeight - 8).coerceAtLeast(18)
        val margin = 6
        val gap = 4
        val top = visual.top + ((titleHeight - bh) / 2).coerceAtLeast(0)
        val right = visual.right - margin - 2 * (iconW + gap)
        return DexDisplayState.WindowBounds(right - bw, top, right, top + bh)
    }

    /** 右起第 2 个：最小化到任务栏。 */
    fun minButtonBounds(visual: DexDisplayState.WindowBounds, titleHeight: Int): DexDisplayState.WindowBounds {
        val iconW = iconButtonWidth(titleHeight).coerceAtMost((width(visual) - 12).coerceAtLeast(24))
        val bh = (titleHeight - 8).coerceAtLeast(18)
        val margin = 6
        val gap = 4
        val top = visual.top + ((titleHeight - bh) / 2).coerceAtLeast(0)
        val right = visual.right - margin - iconW - gap
        return DexDisplayState.WindowBounds(right - iconW, top, right, top + bh)
    }

    /** 最右侧：关闭窗口（移除任务）。 */
    fun closeButtonBounds(visual: DexDisplayState.WindowBounds, titleHeight: Int): DexDisplayState.WindowBounds {
        val iconW = iconButtonWidth(titleHeight).coerceAtMost((width(visual) - 12).coerceAtLeast(24))
        val bh = (titleHeight - 8).coerceAtLeast(18)
        val margin = 6
        val top = visual.top + ((titleHeight - bh) / 2).coerceAtLeast(0)
        return DexDisplayState.WindowBounds(visual.right - margin - iconW, top, visual.right - margin, top + bh)
    }

    fun contains(b: DexDisplayState.WindowBounds, x: Int, y: Int): Boolean =
        x >= b.left && x < b.right && y >= b.top && y < b.bottom

    fun hit(
        visual: DexDisplayState.WindowBounds,
        titleHeight: Int,
        x: Int,
        y: Int,
        maximized: Boolean,
    ): Hit {
        if (!contains(titleBarBounds(visual, titleHeight), x, y)) return Hit.NONE
        if (contains(closeButtonBounds(visual, titleHeight), x, y)) return Hit.CLOSE
        if (contains(maxButtonBounds(visual, titleHeight), x, y)) {
            return if (maximized) Hit.RESTORE else Hit.MAXIMIZE
        }
        if (contains(minButtonBounds(visual, titleHeight), x, y)) return Hit.MINIMIZE
        return Hit.DRAG
    }

    /**
     * 窗口边缘/四角缩放手势命中（只认窗口内侧边缘，避免抢任务栏和图标的触摸）。
     * 最大化时不允许边缘缩放，必须先点「窗口」还原。
     */
    fun resizeHit(
        visual: DexDisplayState.WindowBounds,
        titleHeight: Int,
        x: Int,
        y: Int,
        maximized: Boolean,
    ): Hit {
        if (maximized || !contains(visual, x, y)) return Hit.NONE
        val w = width(visual)
        val h = height(visual)
        if (w <= 0 || h <= 0) return Hit.NONE
        val band = minOf(20, maxOf(8, minOf(w, h) / 5))
        val corner = minOf(36, maxOf(band + 6, minOf(w, h) / 4))
        val fromLeft = x - visual.left
        val fromRight = visual.right - 1 - x
        val fromTop = y - visual.top
        val fromBottom = visual.bottom - 1 - y
        val nearL = fromLeft < band
        val nearR = fromRight < band
        val nearT = fromTop < band
        val nearB = fromBottom < band
        val cornerL = fromLeft < corner
        val cornerR = fromRight < corner
        val cornerT = fromTop < corner
        val cornerB = fromBottom < corner
        return when {
            cornerT && cornerL -> Hit.RESIZE_TOP_LEFT
            cornerT && cornerR -> Hit.RESIZE_TOP_RIGHT
            cornerB && cornerL -> Hit.RESIZE_BOTTOM_LEFT
            cornerB && cornerR -> Hit.RESIZE_BOTTOM_RIGHT
            nearL -> Hit.RESIZE_LEFT
            nearR -> Hit.RESIZE_RIGHT
            nearT -> Hit.RESIZE_TOP
            nearB -> Hit.RESIZE_BOTTOM
            else -> Hit.NONE
        }
    }

    private fun widthRange(screenW: Int, minWidth: Int, maxWidth: Int): Pair<Int, Int> {
        val screen = screenW.coerceAtLeast(1)
        val minW = minWidth.coerceIn(1, screen)
        val maxW = maxWidth.coerceIn(minW, screen)
        return minW to maxW
    }

    /**
     * 拖动边缘后的窗口 visual 边界：各方向独立限位，保持标题栏完整、窗口不越界、不小于最小尺寸。
     * 只改变被拖动的那几条边，其余边保持原位（拖左边时右边固定、拖上边时底边固定）。
     * [minWidth]/[maxWidth] 用于按应用限制常规窗口宽度（微信等没有横屏布局的应用）。
     */
    fun resizeVisual(
        start: DexDisplayState.WindowBounds,
        edge: Hit,
        dx: Int,
        dy: Int,
        screenW: Int,
        screenH: Int,
        barPx: Int,
        titleHeight: Int,
        minWidth: Int = 320,
        maxWidth: Int = Int.MAX_VALUE,
    ): DexDisplayState.WindowBounds {
        if (!edge.isResize) return start
        val availableH = (screenH - barPx).coerceAtLeast(titleHeight + 80)
        val (minW, maxW) = widthRange(screenW, minWidth, maxWidth)
        val minH = minOf(titleHeight + 160, availableH).coerceAtLeast(titleHeight + 1)
        val movesLeft = edge == Hit.RESIZE_LEFT || edge == Hit.RESIZE_TOP_LEFT || edge == Hit.RESIZE_BOTTOM_LEFT
        val movesRight = edge == Hit.RESIZE_RIGHT || edge == Hit.RESIZE_TOP_RIGHT || edge == Hit.RESIZE_BOTTOM_RIGHT
        val movesTop = edge == Hit.RESIZE_TOP || edge == Hit.RESIZE_TOP_LEFT || edge == Hit.RESIZE_TOP_RIGHT
        val movesBottom = edge == Hit.RESIZE_BOTTOM || edge == Hit.RESIZE_BOTTOM_LEFT || edge == Hit.RESIZE_BOTTOM_RIGHT
        var left = start.left
        var right = start.right
        var top = start.top
        var bottom = start.bottom
        if (movesLeft) {
            val lo = maxOf(0, start.right - maxW)
            val hi = maxOf(lo, start.right - minW)
            left = (start.left + dx).coerceIn(lo, hi)
        }
        if (movesRight) {
            val lo = minOf(screenW, start.left + minW)
            val hi = maxOf(lo, minOf(screenW, start.left + maxW))
            right = (start.right + dx).coerceIn(lo, hi)
        }
        if (movesTop) {
            top = (start.top + dy).coerceIn(0, start.bottom - minH)
        }
        if (movesBottom) {
            bottom = (start.bottom + dy).coerceIn(start.top + minH, availableH)
        }
        return DexDisplayState.WindowBounds(left, top, right, bottom)
    }

    /** 应用任务使用的真实区域（顶部让出标题栏）。 */
    fun contentFromVisual(
        visual: DexDisplayState.WindowBounds,
        titleHeight: Int,
    ): DexDisplayState.WindowBounds =
        DexDisplayState.WindowBounds(visual.left, visual.top + titleHeight, visual.right, visual.bottom)

    /** 最大化：铺满任务栏之上整块屏幕（标题栏仍在最顶部，可点「窗口」还原）。 */
    fun maxVisual(screenW: Int, screenH: Int, barPx: Int): DexDisplayState.WindowBounds =
        DexDisplayState.WindowBounds(0, 0, screenW, (screenH - barPx).coerceAtLeast(120))

    /**
     * 把窗口限制在「任务栏之上、屏幕之内」的可用区域，保持标题栏完整可点。
     * 宽高至少保留 minWidth（默认 320）× (titleHeight + 160)，避免缩成点不到按钮的小窗。
     */
    fun clampVisual(
        visual: DexDisplayState.WindowBounds,
        screenW: Int,
        screenH: Int,
        barPx: Int,
        titleHeight: Int,
        minWidth: Int = 320,
        maxWidth: Int = Int.MAX_VALUE,
    ): DexDisplayState.WindowBounds {
        val availableH = (screenH - barPx).coerceAtLeast(titleHeight + 80)
        val (minW, maxW) = widthRange(screenW, minWidth, maxWidth)
        val minH = minOf(titleHeight + 160, availableH).coerceAtLeast(titleHeight + 1)
        val w = width(visual).coerceIn(minW, maxW)
        val h = height(visual).coerceIn(minH, availableH)
        val left = visual.left.coerceIn(0, (screenW - w).coerceAtLeast(0))
        val top = visual.top.coerceIn(0, (availableH - h).coerceAtLeast(0))
        return DexDisplayState.WindowBounds(left, top, left + w, top + h)
    }

    /**
     * 新开自由窗口的首次装饰：把标题栏加在任务内容上方，尽量保持应用原本的高度。
     *
     * DeX 重启同一应用时会沿用上一次的 `mLastNonFullscreenBounds`（也就是我们 resize
     * 后的内容 bounds）。所以这里不能再把 visual.top 直接当内容 top 再往下让 40px，
     * 否则每重开一次窗口就掉一截高度；正确做法是 visual.top = content.top - titleH，
     * 顶到屏幕上沿时整体下移并向下补偿，使 content 边界尽快稳定下来（第二次打开就不再缩）。
     */
    fun initialVisual(
        taskBounds: DexDisplayState.WindowBounds,
        screenW: Int,
        screenH: Int,
        barPx: Int,
        titleHeight: Int,
        minWidth: Int = 320,
        maxWidth: Int = Int.MAX_VALUE,
    ): DexDisplayState.WindowBounds {
        val availableH = (screenH - barPx).coerceAtLeast(titleHeight + 80)
        val (minW, maxW) = widthRange(screenW, minWidth, maxWidth)
        val w = width(taskBounds).coerceIn(minW, maxW)
        val maxContentH = (availableH - titleHeight).coerceAtLeast(1)
        val contentH = height(taskBounds).coerceIn(1, maxContentH)
        var top = taskBounds.top - titleHeight
        var bottom = top + titleHeight + contentH
        if (top < 0) {
            val shift = -top
            top = 0
            bottom += shift
        }
        if (bottom > availableH) bottom = availableH
        val visual = DexDisplayState.WindowBounds(taskBounds.left, top, taskBounds.left + w, bottom)
        return clampVisual(visual, screenW, screenH, barPx, titleHeight, minW, maxW)
    }

    fun moveVisual(
        start: DexDisplayState.WindowBounds,
        dx: Int,
        dy: Int,
        screenW: Int,
        screenH: Int,
        barPx: Int,
        titleHeight: Int,
        minWidth: Int = 320,
        maxWidth: Int = Int.MAX_VALUE,
    ): DexDisplayState.WindowBounds = clampVisual(
        DexDisplayState.WindowBounds(start.left + dx, start.top + dy, start.right + dx, start.bottom + dy),
        screenW, screenH, barPx, titleHeight, minWidth, maxWidth,
    )

    fun restoreVisual(
        saved: DexDisplayState.WindowBounds?,
        screenW: Int,
        screenH: Int,
        barPx: Int,
        titleHeight: Int,
        minWidth: Int = 320,
        maxWidth: Int = Int.MAX_VALUE,
    ): DexDisplayState.WindowBounds = clampVisual(
        saved ?: DexDisplayState.WindowBounds(40, 40, screenW - 40, screenH - barPx),
        screenW, screenH, barPx, titleHeight, minWidth, maxWidth,
    )

    /** 位置误差在 4px 内视为系统已应用我们的 resize。 */
    fun sameBounds(a: DexDisplayState.WindowBounds, b: DexDisplayState.WindowBounds, tolerance: Int = 4): Boolean =
        kotlin.math.abs(a.left - b.left) <= tolerance &&
            kotlin.math.abs(a.top - b.top) <= tolerance &&
            kotlin.math.abs(a.right - b.right) <= tolerance &&
            kotlin.math.abs(a.bottom - b.bottom) <= tolerance
}