package io.github.mangi.eta.agent.runtime

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.overlay.AgentOverlayClearance
import io.github.mangi.eta.agent.overlay.AgentOverlayState
import io.github.mangi.eta.agent.overlay.ui.AgentOverlayGlow
import io.github.mangi.eta.agent.overlay.ui.AgentResultCard
import io.github.mangi.eta.agent.overlay.ui.ScreenCornerRadii
import io.github.mangi.eta.agent.overlay.ui.VirtualDisplayMiniWindow
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.eta.agent.virtualdisplay.VirtualDisplaySnapshot
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.AppearanceSettings
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.app.AgentAppTheme
import kotlin.concurrent.thread
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import kotlin.math.roundToInt

/**
 * 托管 Agent Runtime 运行期的系统浮窗：边缘氛围光、虚拟屏小窗与底部结果卡片。
 *
 * 顶部状态胶囊已移除：运行状态改由系统实时通知（HyperOS 超级岛 / Android 16 Live Update）承载，
 * 物理主屏上只保留一块 HyperOS 风格的小窗来呈现虚拟屏画面，可拖动、可缩放、可暂停与关闭。
 */
internal class AgentRuntimeOverlayHost(
    private val serviceContext: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val savedStateRegistryOwner: SavedStateRegistryOwner,
    private val mainHandler: Handler,
    private val currentDisplayedRun: () -> RuntimeRunRegistry.Run?,
    private val isKeepScreenOn: () -> Boolean,
    private val onPause: (String?) -> Unit,
    private val onResume: () -> Unit,
    private val onStop: (String?) -> Unit,
    private val onSupplement: (String?, String) -> Unit,
    private val onDismissResult: (RuntimeRunRegistry.Run?) -> Unit,
    private val onOpenEtaFromResult: (RuntimeRunRegistry.Run?) -> Unit,
) {

    private var windowManager: WindowManager? = null
    private var glowView: ComposeView? = null
    private var glowParams: WindowManager.LayoutParams? = null
    private var miniWindowView: ComposeView? = null
    private var miniWindowParams: WindowManager.LayoutParams? = null
    private var resultCardView: ComposeView? = null
    private var resultCardParams: WindowManager.LayoutParams? = null
    private var resultCardBack: Pair<OnBackInvokedDispatcher, OnBackInvokedCallback>? = null

    /** 窗口只投影当前手机控制者；各运行的状态保留在自己的记录中。 */
    private val state = mutableStateOf(AgentOverlayState.Initial)
    private val virtualDisplayState = mutableStateOf(VirtualDisplaySnapshot.Inactive)
    /** Agent 手势穿过小窗时为 true：窗口不可触摸，小窗淡出给手势让路。 */
    private val miniWindowYielded = mutableStateOf(false)
    private val restoreMiniWindow = Runnable { setMiniWindowYielded(false) }

    /** 小窗在屏幕上的左上角与宽度（像素）；高度始终按虚拟屏比例推导。 */
    private var miniWindowX = 0
    private var miniWindowY = 0
    private var miniWindowWidthPx = 0

    private val clearanceHost = object : AgentOverlayClearance.Host {
        override fun capsuleTouchBounds(): Rect? {
            val view = miniWindowView?.takeIf { it.isAttachedToWindow } ?: return null
            val location = IntArray(2).also(view::getLocationOnScreen)
            val slop = dpToPx(CAPSULE_CLEARANCE_SLOP_DP)
            return Rect(
                location[0] - slop,
                location[1] - slop,
                location[0] + view.width + slop,
                location[1] + view.height + slop,
            )
        }

        override fun yieldCapsule() = setMiniWindowYielded(true)

        override fun scheduleCapsuleRestore(delayMs: Long) {
            mainHandler.removeCallbacks(restoreMiniWindow)
            mainHandler.postDelayed(restoreMiniWindow, delayMs)
        }

        override fun cancelRestore() = mainHandler.removeCallbacks(restoreMiniWindow)
    }

    var overlayState: AgentOverlayState
        get() = state.value
        set(value) {
            state.value = value
        }

    val virtualDisplayActive: Boolean
        get() = virtualDisplayState.value.active

    val isCapsuleVisible: Boolean
        get() = miniWindowView != null

    val isResultCardVisible: Boolean
        get() = resultCardView != null

    fun attach() {
        AgentOverlayClearance.attach(clearanceHost)
    }

    fun detachAndDestroy() {
        AgentOverlayClearance.detach(clearanceHost)
        removeAllWindows()
    }

    fun updateVirtualDisplay(snapshot: VirtualDisplaySnapshot): Boolean {
        val wasActive = virtualDisplayState.value.active
        virtualDisplayState.value = snapshot
        if (snapshot.active) {
            // 小窗画面比旧的微缩镜大得多，保持高帧率取样；退出后回到低频省电档。
            VirtualDisplayController.setStageExpanded(true)
            showMiniWindow()
            refreshMiniWindowLayout()
        } else if (wasActive) {
            VirtualDisplayController.setStageExpanded(false)
            removeMiniWindow()
        }
        return wasActive != snapshot.active
    }

    fun resetExpansion() = Unit

    fun setKeepScreenOn(enabled: Boolean) {
        miniWindowView?.keepScreenOn = enabled
    }

    fun showAmbient() {
        if (miniWindowView != null || glowView != null) {
            if (virtualDisplayState.value.active) showMiniWindow()
            return
        }
        // TYPE_ACCESSIBILITY_OVERLAY 免 SYSTEM_ALERT_WINDOW 权限；仅回退态（无障碍未启用）才需检查
        if (AgentAccessibilityService.current() == null && !Settings.canDrawOverlays(serviceContext)) return
        val wm = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = wm

        // ── 氛围光窗口：全屏触摸穿透，彩虹光圈（后台虚拟屏运行时隐藏流光，仅承载全屏破壁动画） ─
        if (glowView == null) {
            val glow = createOverlayComposeView {
                AgentOverlayGlow(
                    state = state.value,
                    corners = screenCornerRadii(),
                    virtualDisplay = virtualDisplayState.value,
                )
            }
            val glowLp = glowLayoutParams()
            runCatching { wm.addView(glow, glowLp) }.onFailure { throwable ->
                AndroidAgentLogger.warnThrottled("runtime_glow_add_view_failed") {
                    "Agent runtime glow addView failed: type=${throwable.safeLogType()}"
                }
            }
            glowView = glow
            glowParams = glowLp
        }
        if (virtualDisplayState.value.active) showMiniWindow()
    }

    /**
     * 小窗本身就是顶部之外的独立视觉位，不再有胶囊与状态文字条：
     * 只要虚拟屏在跑就挂出来，退出虚拟屏就收起。
     */
    fun showMiniWindow() {
        if (miniWindowView != null) return
        val wm = windowManager ?: run {
            if (AgentAccessibilityService.current() == null && !Settings.canDrawOverlays(serviceContext)) return
            overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        } ?: return
        windowManager = wm
        val view = createOverlayComposeView {
            VirtualDisplayMiniWindow(
                state = state.value,
                snapshot = virtualDisplayState.value,
                dimmed = miniWindowYielded.value,
                onDrag = ::dragMiniWindow,
                onDragEnd = { clampMiniWindowIntoBounds() },
                onResize = ::resizeMiniWindow,
                onPauseToggle = ::togglePauseFromMiniWindow,
                onFullscreen = ::requestFullscreenVirtualDisplay,
                onClose = { onStop(currentDisplayedRun()?.runId) },
                onTapCanvas = { nx, ny, longPress ->
                    VirtualDisplayController.dispatchUserTapOnCanvas(nx, ny, longPress)
                },
                onSwipeCanvas = { sx, sy, ex, ey, durationMs ->
                    VirtualDisplayController.dispatchUserSwipeOnCanvas(sx, sy, ex, ey, durationMs)
                },
            )
        }
        val lp = miniWindowLayoutParams()
        view.keepScreenOn = isKeepScreenOn()
        runCatching { wm.addView(view, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_mini_window_add_view_failed") {
                "Agent runtime mini window addView failed: type=${throwable.safeLogType()}"
            }
            return
        }
        miniWindowView = view
        miniWindowParams = lp
    }

    private fun removeMiniWindow() {
        mainHandler.removeCallbacks(restoreMiniWindow)
        miniWindowYielded.value = false
        miniWindowView?.keepScreenOn = false
        miniWindowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        miniWindowView = null
        miniWindowParams = null
    }

    private fun togglePauseFromMiniWindow() {
        val paused = state.value.phase == io.github.mangi.eta.agent.overlay.AgentOverlayPhase.PAUSED
        val runId = currentDisplayedRun()?.runId
        if (paused) {
            VirtualDisplayController.setUserControlling(false)
            onResume()
        } else {
            VirtualDisplayController.setUserControlling(false)
            onPause(runId)
        }
    }

    fun showResultCard(): Boolean {
        if (windowManager == null && (AgentAccessibilityService.current() != null || Settings.canDrawOverlays(serviceContext))) {
            windowManager = overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        }
        val wm = windowManager ?: return false
        if (resultCardView != null) return true
        val card = createOverlayComposeView {
            val resultRun = currentDisplayedRun()
            AgentResultCard(
                state = state.value,
                onClose = { onDismissResult(resultRun) },
                onOpenEta = { onOpenEtaFromResult(resultRun) },
                hasVirtualDisplayApp = virtualDisplayState.value.active &&
                    virtualDisplayState.value.packageName.isNotBlank(),
                onOpenVirtualApp = {
                    thread(name = "eta-vd-result-handoff", isDaemon = true) {
                        VirtualDisplayController.handoffToMainDisplay(serviceContext)
                        mainHandler.post { onDismissResult(resultRun) }
                    }
                },
            )
        }
        val lp = resultCardLayoutParams()
        runCatching { wm.addView(card, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_result_card_add_view_failed") {
                "Agent runtime result card addView failed: type=${throwable.safeLogType()}"
            }
            return true
        }
        resultCardView = card
        resultCardParams = lp
        registerResultCardBack(card)
        card.requestFocus()
        return true
    }

    fun setCapsuleInputMode(focusable: Boolean) = Unit

    fun removeAmbientWindows() {
        mainHandler.removeCallbacks(restoreMiniWindow)
        removeMiniWindow()
        glowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        glowView = null
        glowParams = null
    }

    fun removeAllWindows() {
        mainHandler.removeCallbacks(restoreMiniWindow)
        removeMiniWindow()
        unregisterResultCardBack()
        resultCardView?.let { view -> runCatching { windowManager?.removeView(view) } }
        glowView?.let { view -> runCatching { windowManager?.removeView(view) } }
        resultCardView = null
        glowView = null
        resultCardParams = null
        glowParams = null
        windowManager = null
    }

    /**
     * 让路时同步切换触摸穿透：标志位立刻生效保证手势不被截走，视觉过渡交给小窗内的渐隐。
     */
    private fun setMiniWindowYielded(yielded: Boolean) {
        if (!yielded) mainHandler.removeCallbacks(restoreMiniWindow)
        miniWindowYielded.value = yielded
        val wm = windowManager ?: return
        val view = miniWindowView ?: return
        val lp = miniWindowParams ?: return
        val nextFlags = if (yielded) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (lp.flags == nextFlags) return
        lp.flags = nextFlags
        runCatching { wm.updateViewLayout(view, lp) }.onFailure { throwable ->
            AndroidAgentLogger.warnThrottled("runtime_mini_window_clearance_failed") {
                "Agent runtime mini window clearance update failed: type=${throwable.safeLogType()}"
            }
        }
    }

    private fun dragMiniWindow(dxPx: Float, dyPx: Float) {
        val wm = windowManager ?: return
        val view = miniWindowView ?: return
        val lp = miniWindowParams ?: return
        val bounds = screenSizePx()
        miniWindowX = (miniWindowX + dxPx.roundToInt()).coerceIn(-lp.width / 3, bounds.first - lp.width / 3)
        miniWindowY = (miniWindowY + dyPx.roundToInt()).coerceIn(0, bounds.second - lp.height / 3)
        lp.x = miniWindowX
        lp.y = miniWindowY
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private fun clampMiniWindowIntoBounds() {
        val wm = windowManager ?: return
        val view = miniWindowView ?: return
        val lp = miniWindowParams ?: return
        val bounds = screenSizePx()
        miniWindowX = miniWindowX.coerceIn(0, (bounds.first - lp.width).coerceAtLeast(0))
        miniWindowY = miniWindowY.coerceIn(0, (bounds.second - lp.height).coerceAtLeast(0))
        lp.x = miniWindowX
        lp.y = miniWindowY
        runCatching { wm.updateViewLayout(view, lp) }
    }

    /** 拖右下角只改宽度：高度按虚拟屏比例重算，画面永不出现留黑边。 */
    private fun resizeMiniWindow(dxPx: Float, dyPx: Float) {
        val wm = windowManager ?: return
        val view = miniWindowView ?: return
        val lp = miniWindowParams ?: return
        val screenWidth = screenSizePx().first
        val delta = if (kotlin.math.abs(dxPx) >= kotlin.math.abs(dyPx)) dxPx else dyPx
        val minWidth = (screenWidth * MINI_WINDOW_MIN_WIDTH_RATIO).roundToInt()
        val maxWidth = (screenWidth * MINI_WINDOW_MAX_WIDTH_RATIO).roundToInt()
        val nextWidth = (lp.width + delta.roundToInt()).coerceIn(minWidth, maxWidth)
        if (nextWidth == lp.width) return
        val nextHeight = miniWindowHeightPx(nextWidth)
        miniWindowWidthPx = nextWidth
        lp.width = nextWidth
        lp.height = nextHeight
        val bounds = screenSizePx()
        miniWindowX = miniWindowX.coerceIn(0, (bounds.first - nextWidth).coerceAtLeast(0))
        miniWindowY = miniWindowY.coerceIn(0, (bounds.second - nextHeight).coerceAtLeast(0))
        lp.x = miniWindowX
        lp.y = miniWindowY
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private fun requestFullscreenVirtualDisplay() {
        VirtualDisplayController.setStageExpanded(false)
        thread(name = "eta-vd-fullscreen-handoff", isDaemon = true) {
            VirtualDisplayController.handoffToMainDisplay(serviceContext)
        }
    }

    private fun refreshMiniWindowLayout() {
        val wm = windowManager ?: return
        val view = miniWindowView ?: return
        val lp = miniWindowParams ?: return
        val targetWidth = if (miniWindowWidthPx > 0) miniWindowWidthPx else defaultMiniWindowWidthPx()
        val targetHeight = miniWindowHeightPx(targetWidth)
        if (lp.width == targetWidth && lp.height == targetHeight) return
        lp.width = targetWidth
        lp.height = targetHeight
        runCatching { wm.updateViewLayout(view, lp) }
    }

    private fun miniWindowHeightPx(widthPx: Int): Int {
        val aspect = virtualDisplayState.value.aspectRatio.coerceIn(0.3f, 0.8f)
        return ((widthPx / aspect).roundToInt() + dpToPx(MINI_WINDOW_HEADER_DP)).coerceAtLeast(dpToPx(180))
    }

    private fun defaultMiniWindowWidthPx(): Int =
        (screenSizePx().first * MINI_WINDOW_DEFAULT_WIDTH_RATIO).roundToInt()

    private fun screenSizePx(): Pair<Int, Int> {
        val metrics = (overlayContext().getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
            ?.currentWindowMetrics
        val bounds = metrics?.bounds
        val width = bounds?.width()?.takeIf { it > 0 }
            ?: serviceContext.resources.displayMetrics.widthPixels
        val height = bounds?.height()?.takeIf { it > 0 }
            ?: serviceContext.resources.displayMetrics.heightPixels
        return width to height
    }

    /**
     * 结果卡片是任务结束后的停留界面，系统返回应先关闭它，而不是退回底下的应用。
     * 窗口需可获焦才能收到返回；卡片外仍是 FLAG_NOT_TOUCH_MODAL，触摸照常穿透到下层。
     */
    private fun registerResultCardBack(view: View) {
        unregisterResultCardBack()
        val dispatcher = view.findOnBackInvokedDispatcher() ?: run {
            AndroidAgentLogger.warn("Agent runtime result card back dispatcher unavailable")
            return
        }
        val resultRun = currentDisplayedRun()
        val callback = OnBackInvokedCallback { onDismissResult(resultRun) }
        dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_OVERLAY, callback)
        resultCardBack = dispatcher to callback
    }

    private fun unregisterResultCardBack() {
        val (dispatcher, callback) = resultCardBack ?: return
        resultCardBack = null
        runCatching { dispatcher.unregisterOnBackInvokedCallback(callback) }
    }

    private fun createOverlayComposeView(content: @Composable () -> Unit): ComposeView =
        ComposeView(overlayContext()).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow()
                    .collectAsStateWithLifecycle(initialValue = AppearanceSettings())
                AgentAppTheme(
                    appearance = appearance,
                    applyDensityScale = false,
                ) {
                    // 部分 ROM 会给 TYPE_ACCESSIBILITY_OVERLAY 分配软件 Canvas；Miuix 的
                    // RuntimeShader 只检查系统版本，因此系统浮层统一使用无 RuntimeShader 的圆角回退。
                    CompositionLocalProvider(
                        LocalSquircleEnabled provides false,
                    ) {
                        content()
                    }
                }
            }
        }

    /**
     * HyperOS 小窗式布局参数：固定像素尺寸、可按像素平移，不参与系统栏避让。
     * 左上角默认落在屏幕右侧偏上，避开多数应用的底部操作区与状态栏。
     */
    private fun miniWindowLayoutParams(): WindowManager.LayoutParams {
        val screen = screenSizePx()
        val width = miniWindowWidthPx.takeIf { it > 0 } ?: defaultMiniWindowWidthPx()
        miniWindowWidthPx = width
        val height = miniWindowHeightPx(width)
        if (miniWindowX == 0 && miniWindowY == 0) {
            miniWindowX = (screen.first - width - dpToPx(12)).coerceAtLeast(0)
            miniWindowY = (screen.second * MINI_WINDOW_TOP_RATIO).roundToInt()
        }
        return WindowManager.LayoutParams(
            width,
            height,
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = miniWindowX
            y = miniWindowY
            windowAnimations = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            // 小窗自带圆角与阴影，系统不再额外裁切
            setFitInsetsTypes(0)
        }
    }

    private fun resultCardLayoutParams(): WindowManager.LayoutParams =
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            resultCardWindowHeightPx(),
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 半屏底部居中，窗口外触摸穿透
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = 0
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

    private fun overlayType(): Int =
        // 无障碍服务可用时用 TYPE_ACCESSIBILITY_OVERLAY（免 SYSTEM_ALERT_WINDOW 权限，且截图
        // filterValidWindows 可过滤）；需用无障碍服务 context 创建，否则 BadTokenException
        if (AgentAccessibilityService.current() != null) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }

    private fun overlayContext(): Context =
        AgentAccessibilityService.current() ?: serviceContext

    @Suppress("DEPRECATION")
    private fun glowLayoutParams(): WindowManager.LayoutParams {
        // 真实屏幕高度（含状态栏 + 导航栏），MATCH_PARENT 在部分设备不含系统栏
        val realHeight = runCatching {
            val point = Point()
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealSize(point)
            point.y
        }.getOrDefault(WindowManager.LayoutParams.MATCH_PARENT)
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            realHeight,
            overlayType(),
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 全屏覆盖（含状态栏/导航栏），触摸穿透不拦截页面操作；
            // TYPE_ACCESSIBILITY_OVERLAY 让 takeScreenshotOfWindow 过滤掉，对 Agent 透明
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // 非应用窗口默认按系统栏与挖孔收缩窗口框，光带画出的圆角就会整体下移，和物理屏幕角错位。
            // 显式不避让任何 inset，窗口原点才与屏幕原点重合，Display 上报的圆角半径才对得上。
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    /**
     * 屏幕四角的物理圆角半径。光效窗口覆盖整屏，直接取 Display 上报的值；
     * 部分 ROM 不上报时用 0，兜底按常见大圆角机型估一个保守值，宁可略小也不让光带越出屏幕。
     */
    private fun screenCornerRadii(): ScreenCornerRadii {
        val display = (overlayContext().getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val fallback = dpToPx(FALLBACK_SCREEN_CORNER_DP).toFloat()
        fun radius(position: Int): Float =
            display?.getRoundedCorner(position)?.radius?.takeIf { it > 0 }?.toFloat() ?: fallback
        return ScreenCornerRadii(
            topLeft = radius(RoundedCorner.POSITION_TOP_LEFT),
            topRight = radius(RoundedCorner.POSITION_TOP_RIGHT),
            bottomRight = radius(RoundedCorner.POSITION_BOTTOM_RIGHT),
            bottomLeft = radius(RoundedCorner.POSITION_BOTTOM_LEFT),
        )
    }

    private fun resultCardWindowHeightPx(): Int =
        (serviceContext.resources.displayMetrics.heightPixels * RESULT_CARD_HEIGHT_RATIO).toInt()

    private fun dpToPx(dp: Int): Int =
        (dp * serviceContext.resources.displayMetrics.density).toInt()

    private companion object {
        const val RESULT_CARD_HEIGHT_RATIO = 0.5f
        /** 小窗标题栏高度（与 Compose 内的 44.dp 保持一致，供窗口尺寸计算）。 */
        const val MINI_WINDOW_HEADER_DP = 49
        const val MINI_WINDOW_DEFAULT_WIDTH_RATIO = 0.62f
        const val MINI_WINDOW_MIN_WIDTH_RATIO = 0.34f
        const val MINI_WINDOW_MAX_WIDTH_RATIO = 0.92f
        const val MINI_WINDOW_TOP_RATIO = 0.16f
        /** 注入点击只是一个点，目标控件常贴着小窗边缘，判定范围向外多留一点。 */
        const val CAPSULE_CLEARANCE_SLOP_DP = 8
        const val FALLBACK_SCREEN_CORNER_DP = 28
    }
}
