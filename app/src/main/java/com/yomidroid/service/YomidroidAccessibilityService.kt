package com.yomidroid.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.yomidroid.MainActivity
import com.yomidroid.anki.AnkiDroidExporter
import com.yomidroid.config.BindableAction
import com.yomidroid.config.InputConfig
import com.yomidroid.config.InputConfigManager
import com.yomidroid.config.OcrConfig
import com.yomidroid.config.OcrConfigManager
import com.yomidroid.ocr.CropCalculator
import com.yomidroid.ocr.OcrEngine
import com.yomidroid.ocr.OcrEngineFactory
import com.yomidroid.anki.ExportResult
import com.yomidroid.config.ColorConfig
import com.yomidroid.config.ColorConfigManager
import com.yomidroid.dictionary.DictionaryEngine
import com.yomidroid.ocr.OcrResult
import java.util.concurrent.atomic.AtomicReference
import com.yomidroid.dictionary.LookupResultRepository
import com.yomidroid.ocr.OcrResultRepository
import com.yomidroid.ocr.UnifiedOcrContext

class YomidroidAccessibilityService : AccessibilityService() {

    // Word snapping cache entry - stores lookup results for instant word highlighting
    private data class CachedLookup(
        val matchLength: Int,
        val entries: List<com.yomidroid.dictionary.DictionaryEntry>
    )

    companion object {
        private const val TAG = "Yomidroid"

        // Timing constants
        private const val DOUBLE_TAP_TIMEOUT_MS = 300L
        private const val FAB_HIDE_DELAY_MS = 100L

        // Cache limits
        private const val MAX_LOOKUP_CACHE_SIZE = 100

        // D-pad movement constants
        private const val DPAD_FRAME_MS = 16L  // ~60fps
        private const val CHAR_NAV_REPEAT_MS = 80L  // repeat rate for held D-pad char navigation
        private const val CHAR_NAV_INITIAL_DELAY_MS = 250L  // delay before repeat starts

        // Joystick/hat-switch constants
        private const val HAT_THRESHOLD = 0.5f
        private const val STICK_DEAD_ZONE = 0.18f
        private const val STICK_FRAME_MS = 16L  // ~60fps

        @Volatile
        var instance: YomidroidAccessibilityService? = null
            private set

        val isRunning: Boolean
            get() = instance != null
    }

    // Coroutine scope for background operations (file I/O, database writes)
    // Uses SupervisorJob so one failed child doesn't cancel siblings
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val windowManager by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
    private val handler = Handler(Looper.getMainLooper())

    private var fabView: CursorFabView? = null
    private var overlayView: OverlayTextView? = null
    private var overlayContainer: android.widget.FrameLayout? = null
    private var overlayPopupWebView: OverlayPopupWebView? = null
    private var fabParams: WindowManager.LayoutParams? = null
    private var fabTouchListener: FabTouchListener? = null

    // When true, FAB was hidden by TOGGLE_CURSOR and should stay hidden
    // until toggled back on or overlay is dismissed
    private var fabHiddenByToggle = false

    private var screenWidth = 0
    private var screenHeight = 0
    private var statusBarHeight = 0

    // For double-tap detection. The single-tap scan is deferred by the
    // double-tap window so a follow-up tap can preempt it (toggling the cursor
    // side) instead of firing a lookup first.
    private var lastTapTime = 0L
    private var pendingTapRunnable: Runnable? = null

    // Store current OCR results for cursor-based lookup
    private var currentOcrResults: List<OcrResult> = emptyList()

    // Unified context for cross-line text search and highlighting
    private var unifiedContext: UnifiedOcrContext? = null

    // Keep clean screenshot for Anki export
    private var currentScreenshot: Bitmap? = null

    // Cached so an in-app "Edit OCR" tap (decoupled mode, where the overlay
    // popup is never shown and can't fire the bridge) can still trigger a
    // tight screenshot crop for the edit surface.
    private var lastShownTextBounds: Rect? = null
    private var lastShownEntries: List<com.yomidroid.dictionary.DictionaryEntry> = emptyList()
    private var lastShownOcrText: String = ""
    private var lastShownOriginalMatched: String = ""
    // Original screenshot dimensions (before scaling) for coordinate mapping
    private var originalScreenshotWidth = 0
    private var originalScreenshotHeight = 0
    // Crop offset (in original-bitmap pixels) applied before OCR. OCR char
    // bounds are in cropped-bitmap space; add these before scaling to screen.
    private var currentCropOffsetX = 0
    private var currentCropOffsetY = 0

    // OCR engine system
    private var ocrEngine: OcrEngine? = null
    private var ocrConfigManager: OcrConfigManager? = null

    private val dictionaryEngineRef = AtomicReference<DictionaryEngine?>(null)
    private var ankiExporter: AnkiDroidExporter? = null
    private var colorConfigManager: ColorConfigManager? = null
    private var colorConfig: ColorConfig = ColorConfig()
    private var isDecoupledMode: Boolean = false

    // Dictionary config for CSS etc.
    private var dictConfigManager: com.yomidroid.config.DictionaryConfigManager? = null

    // Input config for hardware button bindings
    private var inputConfigManager: InputConfigManager? = null
    private var inputConfig: InputConfig = InputConfig()

    // Service-level lookup cache (shared between touch and hardware input) — LRU eviction
    private val lookupCache = object : LinkedHashMap<String, CachedLookup>(
        MAX_LOOKUP_CACHE_SIZE + 1, 0.75f, true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedLookup>?): Boolean {
            return size > MAX_LOOKUP_CACHE_SIZE
        }
    }
    private var lastLookedUpText: String? = null
    private var lastLookedUpIndex: Int = -1

    // D-pad discrete character navigation grid
    private var charGrid: List<List<Pair<Float, Float>>> = emptyList()

    // D-pad continuous movement/scroll state
    private val activeDirections = mutableSetOf<BindableAction>()
    private var dpadMoveRunnable: Runnable? = null
    private var dpadHoldStartTime = 0L

    // Hat switch (D-pad on gamepad) state — edge-triggered
    private var lastHatX = 0f
    private var lastHatY = 0f

    // Analog stick continuous movement state
    private var stickX = 0f
    private var stickY = 0f
    private var stickMoveRunnable: Runnable? = null

    // Layer key state tracking
    private var isLayerKeyHeld = false

    // Popup lock mode: when true, D-pad scrolls popup content instead of moving cursor
    private var popupLocked = false

    // Track which actions have shown a first-fire toast (only show once per service lifecycle)
    private val toastedActions = mutableSetOf<BindableAction>()

    // Foreground app tracking for history context
    private var currentForegroundPackage: String? = null
    private var currentForegroundAppLabel: String? = null
    private var currentWindowTitle: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.d(TAG, "Accessibility service connected")
        instance = this

        // Programmatically ensure key event filtering is enabled.
        // Some devices/ROMs don't honor the XML canRequestFilterKeyEvents attribute.
        serviceInfo = serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        }
        Log.d(TAG, "ServiceInfo flags: 0x${Integer.toHexString(serviceInfo.flags)}, " +
                "canRequestFilterKeyEvents=${(serviceInfo.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0}")

        // Get screen metrics
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels

        // Get status bar height for coordinate alignment
        statusBarHeight = getStatusBarHeight()
        Log.d(TAG, "Status bar height: $statusBarHeight")

        // Initialize dictionary engine
        dictionaryEngineRef.set(DictionaryEngine(this))

        // Initialize Anki exporter
        ankiExporter = AnkiDroidExporter(this)

        // Initialize color config and load saved colors
        colorConfigManager = ColorConfigManager(this)
        loadColors()

        // Initialize OCR engine based on config
        ocrConfigManager = OcrConfigManager(this)
        initializeOcrEngine()

        // Initialize dictionary config for CSS
        dictConfigManager = com.yomidroid.config.DictionaryConfigManager(this)

        // Initialize input config for hardware bindings
        inputConfigManager = InputConfigManager(this)
        inputConfig = inputConfigManager?.getConfig() ?: InputConfig()
        Log.d(TAG, "Input config: enabled=${inputConfig.enabled}, " +
                "layerKey=${inputConfig.layerKeyCode}, " +
                "API=${Build.VERSION.SDK_INT}, " +
                "joystickMode=${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) "onMotionEvent" else "focusable-overlay"}")

        // Create FAB
        createFab()
    }

    /**
     * Initialize OCR engine based on current config.
     * Called on service start and when settings change.
     */
    private fun initializeOcrEngine() {
        val config = ocrConfigManager?.getConfig() ?: OcrConfig()

        // Close existing engine
        ocrEngine?.close()

        // Create engine based on config
        ocrEngine = OcrEngineFactory.createEngine(this, config)

        Log.d(TAG, "OCR engine initialized: ${config.selectedEngine}")
    }

    /**
     * Reload OCR settings (call when settings change).
     */
    fun reloadOcrSettings() {
        initializeOcrEngine()
    }

    /**
     * Reload dictionary databases from config (call when dictionary settings change).
     */
    fun reloadDictionaries() {
        val configManager = com.yomidroid.config.DictionaryConfigManager(this)
        com.yomidroid.data.DictionaryDb.getInstance(this).reloadFromConfig(configManager)
        Log.d(TAG, "Dictionaries reloaded from config")
    }

    /**
     * Reload colors from saved config (call when settings change).
     */
    fun loadColors() {
        colorConfig = colorConfigManager?.getConfig() ?: ColorConfig()
        isDecoupledMode = colorConfigManager?.isDecoupledMode() ?: false
        // Update FAB colors if it exists
        fabView?.updateColors(
            fabColor = colorConfig.fabColor,
            cursorDotColor = colorConfig.cursorDotColor,
            accentColor = colorConfig.accentColor
        )
        // Update overlay highlight color if it exists
        overlayView?.updateHighlightColor(colorConfig.highlightColor)
        // Update FAB visibility based on setting
        updateFabVisibility()
    }

    /**
     * Update FAB visibility based on the fabEnabled setting.
     * Called by TileService when the Quick Settings tile is toggled.
     */
    fun updateFabVisibility() {
        val config = colorConfigManager?.getConfig() ?: return
        val visible = config.fabEnabled && !fabHiddenByToggle
        fabView?.visibility = if (visible) View.VISIBLE else View.GONE
        Log.d(TAG, "FAB visibility updated: enabled=${config.fabEnabled}, hiddenByToggle=$fabHiddenByToggle")
    }

    private fun getStatusBarHeight(): Int {
        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resourceId > 0) {
            resources.getDimensionPixelSize(resourceId)
        } else {
            // Fallback to a reasonable default (24dp)
            (24 * resources.displayMetrics.density).toInt()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Native game windows (one SurfaceView, no node tree) have no root to read a package from;
        // their window-state events still carry it.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { if (event.windowId >= 0) packageByWindowId[event.windowId] = it }
        }

        // Refresh foreground-app attribution by enumerating windows across all displays
        // (covers dual-screen devices like the AYN Thor where the game lives on a
        // different display than Yomidroid's overlay/UI).
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> refreshForegroundApp()
        }
    }

    /**
     * The app in front on [displayId] (the focused application window, else the topmost), not us.
     * Used to hand input focus back to a game after the analyzer pops up on the second screen.
     */
    fun appPackageOnDisplay(displayId: Int): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val list = try { windowsOnAllDisplays.get(displayId) } catch (e: Exception) { null } ?: return null
        return list.asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedWith(compareByDescending<AccessibilityWindowInfo> { it.isFocused }.thenByDescending { it.layer })
            .mapNotNull { it.root?.packageName?.toString() ?: packageByWindowId[it.id] }
            .firstOrNull { it != packageName }
    }

    private val packageByWindowId = java.util.concurrent.ConcurrentHashMap<Int, String>()

    /**
     * Pick the topmost (highest layer) TYPE_APPLICATION window across every connected
     * display whose package isn't ours, and remember its package/label/title for
     * later history tagging.
     */
    private fun refreshForegroundApp() {
        val windowList: List<AccessibilityWindowInfo> = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sparse = windowsOnAllDisplays
                val merged = ArrayList<AccessibilityWindowInfo>()
                for (i in 0 until sparse.size()) {
                    sparse.valueAt(i)?.let { merged.addAll(it) }
                }
                merged
            } else {
                @Suppress("DEPRECATION")
                windows ?: emptyList()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enumerate accessibility windows: ${e.message}")
            return
        }

        if (windowList.isEmpty()) return

        val ownPkg = packageName
        val best = windowList
            .asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .mapNotNull { window ->
                val pkg = window.root?.packageName?.toString() ?: return@mapNotNull null
                if (pkg == ownPkg) null else window to pkg
            }
            .firstOrNull()
            ?: return

        val (window, pkg) = best
        if (pkg == currentForegroundPackage && window.title?.toString() == currentWindowTitle) return

        currentForegroundPackage = pkg
        currentWindowTitle = window.title?.toString()
        currentForegroundAppLabel = try {
            val appInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            null
        }

        Log.d(TAG, "Foreground app (topmost window): $currentForegroundAppLabel ($pkg), title: $currentWindowTitle")
    }

    override fun onInterrupt() {
        Log.d(TAG, "Accessibility service interrupted")
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Log.d(TAG, "Configuration changed: orientation=${newConfig.orientation}")

        // Update screen dimensions
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels

        // Update FAB position to stay on screen
        updateFabPositionForNewDimensions()

        // Dismiss overlay if visible (coordinates won't match anymore)
        if (overlayView != null) {
            removeOverlay()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "Accessibility service destroyed")
        instance = null

        // Cancel all pending coroutines
        serviceScope.cancel()

        // Stop D-pad and stick movement
        stopDpadMovement()
        stopStickMovement()

        removeFab()
        removeOverlay()

        // Close OCR engine
        ocrEngine?.close()
    }

    private fun createFab() {
        Log.d(TAG, "createFab called, screenWidth=$screenWidth, screenHeight=$screenHeight")

        fabView = CursorFabView(this)

        // Let the view measure itself
        fabView?.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val fabWidth = fabView?.measuredWidth ?: 200
        val fabHeight = fabView?.measuredHeight ?: 200

        fabParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,  // Same coord system as overlay
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenWidth - fabWidth - 16
            y = screenHeight / 2 - fabHeight / 2
        }

        try {
            // Apply configured colors
            fabView?.updateColors(
                fabColor = colorConfig.fabColor,
                cursorDotColor = colorConfig.cursorDotColor,
                accentColor = colorConfig.accentColor
            )

            fabTouchListener = FabTouchListener()
            fabView?.setOnTouchListener(fabTouchListener)
            windowManager.addView(fabView, fabParams)
            Log.d(TAG, "FAB added successfully, size: ${fabWidth}x${fabHeight}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add FAB: ${e.message}", e)
        }
    }

    private fun removeFab() {
        // Cancel any ongoing fling animation to prevent callbacks after removal
        fabTouchListener?.cancelFling()

        fabView?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove FAB: ${e.message}")
            }
        }
        fabView = null
    }

    private fun updateFabPositionForNewDimensions() {
        val params = fabParams ?: return
        val fab = fabView ?: return
        val fabWidth = fab.width.takeIf { it > 0 } ?: fab.measuredWidth
        val fabHeight = fab.height.takeIf { it > 0 } ?: fab.measuredHeight

        // Clamp FAB position to stay fully on screen
        params.x = params.x.coerceIn(0, screenWidth - fabWidth)
        params.y = params.y.coerceIn(0, screenHeight - fabHeight)

        try {
            windowManager.updateViewLayout(fab, params)
            Log.d(TAG, "Updated FAB position for new dimensions: ${screenWidth}x${screenHeight}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update FAB position: ${e.message}")
        }
    }

    private fun captureScreen() {
        Log.d(TAG, "captureScreen called")
        popupLocked = false

        // Check API level
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            Toast.makeText(this, "Screenshot requires Android 11+", Toast.LENGTH_SHORT).show()
            return
        }

        // Hide FAB before capture
        fabView?.visibility = View.INVISIBLE

        // Small delay to ensure FAB is hidden before screenshot capture
        handler.postDelayed({
            takeScreenshotAndProcess()
        }, FAB_HIDE_DELAY_MS)
    }

    private fun takeScreenshotAndProcess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        Log.d(TAG, "Screenshot success")
                        updateFabVisibility()

                        try {
                            val hardwareBuffer = result.hardwareBuffer
                            val colorSpace = result.colorSpace

                            val bitmap = Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                            if (bitmap != null) {
                                // Convert to software bitmap for ML Kit
                                val softwareBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                                bitmap.recycle()  // Recycle the hardware-backed bitmap
                                Log.d(TAG, "Screenshot: ${softwareBitmap.width}x${softwareBitmap.height}, " +
                                    "Screen: ${screenWidth}x${screenHeight}, " +
                                    "Scale: ${screenWidth.toFloat()/softwareBitmap.width}x${screenHeight.toFloat()/softwareBitmap.height}")
                                processOcr(softwareBitmap)
                            } else {
                                Log.e(TAG, "Failed to create bitmap from hardware buffer")
                            }

                            hardwareBuffer.close()
                        } catch (e: Exception) {
                            Log.e(TAG, "Error processing screenshot: ${e.message}", e)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.e(TAG, "Screenshot failed with error code: $errorCode")
                        updateFabVisibility()

                        val errorMsg = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "Internal error"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "No accessibility access"
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Too fast, wait a moment"
                            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "Invalid display"
                            ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "Invalid window"
                            else -> "Unknown error ($errorCode)"
                        }

                        handler.post {
                            Toast.makeText(
                                this@YomidroidAccessibilityService,
                                "Screenshot failed: $errorMsg",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            )
        }
    }

    private fun processOcr(bitmap: Bitmap) {
        val engine = ocrEngine ?: return

        val cfg = ocrConfigManager?.getConfig() ?: OcrConfig()
        val originalWidth = bitmap.width
        val originalHeight = bitmap.height

        // Save an UNCROPPED sample so the user can adjust the custom crop region
        // against a real screenshot from inside the in-app settings.
        saveCropPickerSample(bitmap)

        val crop = CropCalculator.computeCrop(originalWidth, originalHeight, cfg)
        val isFull = crop.isFullBitmap(originalWidth, originalHeight)
        val bitmapForOcr: Bitmap
        val cropOffsetX: Int
        val cropOffsetY: Int
        if (isFull) {
            bitmapForOcr = bitmap
            cropOffsetX = 0
            cropOffsetY = 0
        } else {
            bitmapForOcr = Bitmap.createBitmap(bitmap, crop.left, crop.top, crop.width, crop.height)
            cropOffsetX = crop.left
            cropOffsetY = crop.top
            bitmap.recycle()
            Log.d(TAG, "OCR crop applied: preset=${cfg.cropPreset} rect=$crop")
        }

        serviceScope.launch {
            val result = engine.processImage(bitmapForOcr)

            withContext(Dispatchers.Main) {
                result.fold(
                    onSuccess = { ocrResults ->
                        Log.d(TAG, "OCR success, found ${ocrResults.size} results")
                        val merged = mergeAdjacentLines(ocrResults)
                        if (merged.isNotEmpty()) {
                            showTextOverlay(merged, bitmapForOcr, originalWidth, originalHeight, cropOffsetX, cropOffsetY)
                        } else {
                            Log.d(TAG, "No OCR results found")
                            Toast.makeText(
                                this@YomidroidAccessibilityService,
                                "No text found",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    onFailure = { e ->
                        Log.e(TAG, "OCR failed: ${e.message}", e)
                        Toast.makeText(
                            this@YomidroidAccessibilityService,
                            "OCR failed: ${e.message}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                )
            }
        }
    }

    /**
     * Cleans up raw OCR output by joining fragments that the engine split across
     * the *same* visual line (or column for vertical text). Keeps each visual
     * line as its own OcrResult — this is essential for the cursor-hover lookup
     * UX, which needs per-line bounds and per-character bbox precision. Cross-
     * line / paragraph-level grouping was tried here and broke that UX (whole
     * textbox highlighted, character bounds smeared across multiple lines);
     * UnifiedOcrContext already concatenates lines into a single string for
     * cross-line word matching, so a paragraph-level merge is unnecessary.
     */
    private fun mergeAdjacentLines(results: List<OcrResult>): List<OcrResult> {
        if (results.size <= 1) return results

        val (vertical, horizontal) = results.partition { isVerticalResult(it) }
        val blocks = mutableListOf<OcrResult>()
        blocks += groupIntoBlocks(horizontal, vertical = false)
        blocks += groupIntoBlocks(vertical, vertical = true)
        Log.d(TAG, "mergeAdjacentLines: ${results.size} OCR lines -> ${blocks.size} blocks")
        return blocks
    }

    private fun isVerticalResult(result: OcrResult): Boolean {
        val w = result.lineBounds.width().coerceAtLeast(1).toFloat()
        return result.lineBounds.height().toFloat() / w > 1.5f
    }

    private fun groupIntoBlocks(
        results: List<OcrResult>,
        vertical: Boolean
    ): List<OcrResult> {
        if (results.isEmpty()) return emptyList()
        if (results.size == 1) return results

        val medianH = median(results.map { it.lineBounds.height() })
        val medianW = median(results.map { it.lineBounds.width() })

        // Transitive grouping: a result joins a block if it's adjacent to ANY
        // existing member. This survives line-height variation that would break
        // a sequential pairwise merge.
        val visited = BooleanArray(results.size)
        val blocks = mutableListOf<List<OcrResult>>()

        for (i in results.indices) {
            if (visited[i]) continue
            val block = mutableListOf(results[i])
            visited[i] = true

            var grew = true
            while (grew) {
                grew = false
                for (j in results.indices) {
                    if (visited[j]) continue
                    if (block.any { adjacentForBlock(it, results[j], vertical, medianH, medianW) }) {
                        block += results[j]
                        visited[j] = true
                        grew = true
                    }
                }
            }
            blocks += block
        }

        return blocks.map { mergeBlock(it, vertical) }
    }

    /**
     * Two OcrResults belong to the same line/column iff they overlap on the
     * cross-axis and are close on the reading axis. Cross-line merging is
     * deliberately not done here — it destroys per-line cursor precision.
     */
    private fun adjacentForBlock(
        a: OcrResult,
        b: OcrResult,
        vertical: Boolean,
        @Suppress("UNUSED_PARAMETER") medianH: Float,
        @Suppress("UNUSED_PARAMETER") medianW: Float
    ): Boolean {
        val ar = a.lineBounds
        val br = b.lineBounds
        val xGap = axisGap(ar.left, ar.right, br.left, br.right)
        val yGap = axisGap(ar.top, ar.bottom, br.top, br.bottom)
        val xOverlap = (minOf(ar.right, br.right) - maxOf(ar.left, br.left)).coerceAtLeast(0)
        val yOverlap = (minOf(ar.bottom, br.bottom) - maxOf(ar.top, br.top)).coerceAtLeast(0)
        val minW = minOf(ar.width(), br.width()).coerceAtLeast(1)
        val minH = minOf(ar.height(), br.height()).coerceAtLeast(1)

        return if (vertical) {
            // Same column only: X overlaps significantly and Y-gap < ~1 line.
            xOverlap.toFloat() / minW >= 0.3f && yGap <= minH.toFloat()
        } else {
            // Same horizontal line only: Y overlaps significantly and X-gap < ~1 line.
            yOverlap.toFloat() / minH >= 0.3f && xGap <= minH.toFloat()
        }
    }

    /** Distance between two intervals on the same axis; 0 if they overlap. */
    private fun axisGap(aLow: Int, aHigh: Int, bLow: Int, bHigh: Int): Float = when {
        aHigh < bLow -> (bLow - aHigh).toFloat()
        bHigh < aLow -> (aLow - bHigh).toFloat()
        else -> 0f
    }

    /**
     * Concatenate a block's items into a single OcrResult in reading order.
     * Horizontal: bucket items into lines, sort lines top→bottom, sort within
     * each line left→right.
     * Vertical: bucket items into columns, sort columns right→left, sort within
     * each column top→bottom.
     */
    private fun mergeBlock(items: List<OcrResult>, vertical: Boolean): OcrResult {
        if (items.size == 1) return items[0]

        val ordered = if (vertical) {
            val tolerance = items.minOf { it.lineBounds.width() } * 0.5f
            bucketByAxis(items, tolerance) { it.lineBounds.centerX().toFloat() }
                .sortedByDescending { col -> col.maxOf { it.lineBounds.centerX() } }
                .flatMap { col -> col.sortedBy { it.lineBounds.top } }
        } else {
            val tolerance = items.minOf { it.lineBounds.height() } * 0.5f
            bucketByAxis(items, tolerance) { it.lineBounds.centerY().toFloat() }
                .sortedBy { line -> line.minOf { it.lineBounds.top } }
                .flatMap { line -> line.sortedBy { it.lineBounds.left } }
        }

        val text = buildString { for (r in ordered) append(r.text) }
        val charBounds = ordered.flatMap { it.charBounds }
        val bounds = Rect(
            ordered.minOf { it.lineBounds.left },
            ordered.minOf { it.lineBounds.top },
            ordered.maxOf { it.lineBounds.right },
            ordered.maxOf { it.lineBounds.bottom }
        )
        return OcrResult(text, bounds, charBounds)
    }

    /**
     * 1-D bucketing: sort items by [coord], then start a new bucket whenever
     * the next item's coord is more than [tolerance] away from the running mean
     * of the current bucket. Used to group fragments into the same line/column
     * before sorting them in reading order.
     */
    private fun bucketByAxis(
        items: List<OcrResult>,
        tolerance: Float,
        coord: (OcrResult) -> Float
    ): List<List<OcrResult>> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedBy { coord(it) }
        val buckets = mutableListOf<MutableList<OcrResult>>(mutableListOf(sorted[0]))
        var mean = coord(sorted[0])
        for (i in 1 until sorted.size) {
            val c = coord(sorted[i])
            if (c - mean <= tolerance) {
                buckets.last() += sorted[i]
                mean = buckets.last().map { coord(it) }.average().toFloat()
            } else {
                buckets += mutableListOf(sorted[i])
                mean = c
            }
        }
        return buckets
    }

    private fun median(values: List<Int>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid].toFloat()
        else (sorted[mid - 1] + sorted[mid]) / 2f
    }

    /**
     * Save a downscaled copy of the uncropped capture to cacheDir so the OCR
     * settings screen can let the user adjust the custom crop region against a
     * real screenshot. Runs async; never blocks OCR.
     */
    private fun saveCropPickerSample(bitmap: Bitmap) {
        val copy = runCatching { bitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return
        serviceScope.launch {
            try {
                val maxDim = 1280f
                val scale = maxDim / maxOf(copy.width, copy.height)
                val sample = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        copy,
                        (copy.width * scale).toInt(),
                        (copy.height * scale).toInt(),
                        true
                    ).also { copy.recycle() }
                } else copy

                val outFile = java.io.File(cacheDir, "crop_picker_sample.jpg")
                java.io.FileOutputStream(outFile).use { out ->
                    sample.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                sample.recycle()
                Log.d(TAG, "Crop picker sample saved: ${outFile.absolutePath}")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to save crop picker sample: ${e.message}")
            }
        }
    }

    private fun storeScreenshot(fullBitmap: Bitmap) {
        // Recycle previous screenshot to prevent memory leak
        currentScreenshot?.recycle()

        val maxDim = 1080f
        val scale = maxDim / maxOf(fullBitmap.width, fullBitmap.height)
        currentScreenshot = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                fullBitmap,
                (fullBitmap.width * scale).toInt(),
                (fullBitmap.height * scale).toInt(),
                true
            )
        } else {
            fullBitmap
        }
    }

    private fun showTextOverlay(
        results: List<OcrResult>,
        screenshot: Bitmap,
        originalFullWidth: Int = screenshot.width,
        originalFullHeight: Int = screenshot.height,
        cropOffsetX: Int = 0,
        cropOffsetY: Int = 0
    ) {
        removeOverlay()

        // Clear lookup cache for new overlay
        clearLookupCache()

        // Update screen dimensions (in case orientation changed)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val oldWidth = screenWidth
        val oldHeight = screenHeight
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels

        // If dimensions changed, update FAB position to stay on screen
        if (oldWidth != screenWidth || oldHeight != screenHeight) {
            updateFabPositionForNewDimensions()
        }

        // Store results for cursor-based lookup
        currentOcrResults = results

        // Create unified context for cross-line search and highlighting
        unifiedContext = UnifiedOcrContext(results)

        // Share OCR results with repository for Grammar Analyzer
        OcrResultRepository.updateOcrResults(results)

        // Track ORIGINAL (pre-crop) screenshot dimensions for the screen<->bitmap
        // scale factor. OCR result coordinates are in cropped-bitmap space, so the
        // overlay shifts them by the crop offset before applying the scale.
        originalScreenshotWidth = originalFullWidth
        originalScreenshotHeight = originalFullHeight
        currentCropOffsetX = cropOffsetX
        currentCropOffsetY = cropOffsetY

        // Store clean screenshot for Anki export (scaled down to save memory).
        // This is the cropped bitmap when a crop is active, so Anki cards no
        // longer include letterbox bars or sidebars.
        storeScreenshot(screenshot)

        // Calculate scale factors for coordinate transformation against the
        // ORIGINAL full bitmap, so a (croppedX + cropOffsetX) * scaleX maps to
        // the correct screen position.
        val scaleX = screenWidth.toFloat() / originalScreenshotWidth
        val scaleY = screenHeight.toFloat() / originalScreenshotHeight
        Log.d(TAG, "Scale factors: scaleX=$scaleX, scaleY=$scaleY " +
                   "(screen: ${screenWidth}x${screenHeight}, " +
                   "original bitmap: ${originalScreenshotWidth}x${originalScreenshotHeight}, " +
                   "cropOffset: ($cropOffsetX,$cropOffsetY))")

        overlayView = OverlayTextView(
            context = this,
            ocrResults = results,
            unifiedContext = unifiedContext,
            scaleX = scaleX,
            scaleY = scaleY,
            cropOffsetX = cropOffsetX,
            cropOffsetY = cropOffsetY,
            highlightColor = colorConfig.highlightColor,
            requireExplicitDismiss = inputConfig.requireExplicitDismiss,
            onTextTapped = { ocrResult, charIndex ->
                onTextTapped(ocrResult, charIndex)
            },
            onDismissRequested = {
                removeOverlay()
            },
            onAnkiExport = { entry, sentence ->
                exportToAnki(entry, sentence)
            },
            onSaveToHistory = { entry, sentence ->
                saveToHistory(entry, sentence)
            },
            onDismissRichPopup = {
                overlayPopupWebView?.hide()
            }
        )

        // Pre-API 34: overlay must be focusable to receive joystick MotionEvents
        // via onGenericMotionEvent(). On API 34+ the service's onMotionEvent() handles this.
        val overlayFlags = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && inputConfig.enabled) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            overlayFlags,
            PixelFormat.TRANSLUCENT
        )

        // Wrap overlay in FrameLayout for WebView popup support
        val container = android.widget.FrameLayout(this)
        container.addView(overlayView, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT
        ))
        overlayContainer = container
        windowManager.addView(container, params)

        // On pre-API 34, request focus so the overlay receives joystick MotionEvents
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE && inputConfig.enabled) {
            overlayView?.isFocusable = true
            overlayView?.isFocusableInTouchMode = true
            overlayView?.requestFocus()
        }

        // Bring FAB to front so it's above the overlay
        fabView?.let {
            try {
                windowManager.removeView(it)
                windowManager.addView(it, fabParams)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to bring FAB to front: ${e.message}")
            }
        }

        // Register joystick/gamepad MotionEvent interception while overlay is visible
        updateMotionEventSources()

        // Build character grid for discrete D-pad navigation
        handler.post {
            charGrid = overlayView?.getCharacterGrid() ?: emptyList()
        }
    }

    private fun removeOverlay() {
        // Destroy WebView popup first
        overlayPopupWebView?.destroy()
        overlayPopupWebView = null

        overlayView?.let {
            // Save to history if popup was open for 500ms+
            it.onDismiss()
        }

        // Remove the container (which holds both overlayView and any WebView popup)
        overlayContainer?.let { container ->
            try {
                windowManager.removeView(container)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove overlay container: ${e.message}")
            }
        }
        overlayContainer = null
        overlayView = null
        currentOcrResults = emptyList()
        unifiedContext = null
        currentScreenshot?.recycle()
        currentScreenshot = null
        originalScreenshotWidth = 0
        originalScreenshotHeight = 0
        charGrid = emptyList()
        lastShownTextBounds = null
        lastShownEntries = emptyList()
        lastShownOcrText = ""
        lastShownOriginalMatched = ""

        // Reset cursor toggle, popup lock, and joystick/hat state
        popupLocked = false
        fabHiddenByToggle = false
        lastHatX = 0f
        lastHatY = 0f
        stopStickMovement()

        // Unregister joystick/gamepad MotionEvent interception
        updateMotionEventSources()

        // Clear lookup cache when overlay is dismissed
        clearLookupCache()
    }

    private fun exportToAnki(
        entry: com.yomidroid.dictionary.DictionaryEntry,
        sentence: String,
        popupIndex: Int = -1
    ) {
        val exporter = ankiExporter ?: return
        val overlay = overlayView ?: return

        // Set loading state immediately
        overlay.setAnkiButtonLoading()
        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "loading")

        serviceScope.launch {
            val result = exporter.exportCard(entry, sentence, currentScreenshot)

            withContext(Dispatchers.Main) {
                when (result) {
                    is ExportResult.Success -> {
                        overlay.setAnkiButtonSuccess()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "success")
                        Toast.makeText(this@YomidroidAccessibilityService, "Added to Anki!", Toast.LENGTH_SHORT).show()
                    }
                    is ExportResult.AlreadyExists -> {
                        overlay.setAnkiButtonAlreadyExported()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "exists")
                        Toast.makeText(this@YomidroidAccessibilityService, "Already in Anki", Toast.LENGTH_SHORT).show()
                    }
                    is ExportResult.AnkiNotInstalled -> {
                        overlay.resetAnkiButtonState()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "error")
                        Toast.makeText(this@YomidroidAccessibilityService, "AnkiDroid not installed", Toast.LENGTH_LONG).show()
                        // Open Play Store
                        try {
                            val intent = exporter.getPlayStoreIntent()
                            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to open Play Store: ${e.message}")
                        }
                    }
                    is ExportResult.NotConfigured -> {
                        overlay.resetAnkiButtonState()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "error")
                        Toast.makeText(this@YomidroidAccessibilityService, "Configure Anki in Yomidroid settings", Toast.LENGTH_LONG).show()
                    }
                    is ExportResult.PermissionDenied -> {
                        overlay.resetAnkiButtonState()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "error")
                        Toast.makeText(this@YomidroidAccessibilityService, "AnkiDroid permission denied", Toast.LENGTH_LONG).show()
                    }
                    is ExportResult.ApiNotEnabled -> {
                        overlay.resetAnkiButtonState()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "error")
                        Toast.makeText(this@YomidroidAccessibilityService, "Enable Yomidroid in AnkiDroid Settings → Advanced → AnkiDroid API", Toast.LENGTH_LONG).show()
                    }
                    is ExportResult.Error -> {
                        overlay.resetAnkiButtonState()
                        if (popupIndex >= 0) overlayPopupWebView?.setAnkiResult(popupIndex, "error")
                        Toast.makeText(this@YomidroidAccessibilityService, "Export failed: ${result.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun saveToHistory(entry: com.yomidroid.dictionary.DictionaryEntry, sentence: String) {
        // Capture screenshot reference before it might be nulled
        val screenshot = currentScreenshot
        // Capture source app info at call time (may change by the time coroutine runs)
        val srcPackage = currentForegroundPackage
        val srcAppLabel = currentForegroundAppLabel
        val srcWindowTitle = currentWindowTitle

        // Use proper coroutine scope instead of Thread+runBlocking
        serviceScope.launch {
            try {
                val dao = com.yomidroid.data.AppDatabase.getInstance(this@YomidroidAccessibilityService).historyDao()

                // 60-second deduplication: skip if same word was saved recently
                val now = System.currentTimeMillis()
                val recent = dao.findRecentByWord(entry.expression, now - 60_000)
                if (recent != null) {
                    Log.d(TAG, "Skipping duplicate history save for: ${entry.expression} (saved ${(now - recent.timestamp) / 1000}s ago)")
                    return@launch
                }

                // Save screenshot to persistent storage
                var screenshotPath: String? = null
                if (screenshot != null) {
                    val timestamp = now
                    val screenshotDir = java.io.File(filesDir, "history_screenshots")
                    if (!screenshotDir.exists()) {
                        screenshotDir.mkdirs()
                    }
                    val screenshotFile = java.io.File(screenshotDir, "history_${timestamp}.jpg")
                    try {
                        java.io.FileOutputStream(screenshotFile).use { out ->
                            screenshot.compress(Bitmap.CompressFormat.JPEG, 80, out)
                        }
                        screenshotPath = screenshotFile.absolutePath
                        Log.d(TAG, "Saved screenshot: $screenshotPath")
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to save screenshot: ${e.message}")
                    }
                }

                val historyRecord = com.yomidroid.data.LookupHistoryEntity(
                    word = entry.expression,
                    reading = entry.reading,
                    definition = entry.glossary.take(3).joinToString("; "),
                    screenshotPath = screenshotPath,
                    sentence = sentence.ifEmpty { null },
                    sourcePackage = srcPackage,
                    sourceAppLabel = srcAppLabel,
                    sourceWindowTitle = srcWindowTitle
                )
                dao.insert(historyRecord)
                Log.d(TAG, "Saved to history: ${entry.expression} from ${srcAppLabel ?: "unknown"}")

                val historyCfg = com.yomidroid.config.HistoryConfigManager(
                    this@YomidroidAccessibilityService
                ).getConfig()
                com.yomidroid.data.HistoryPruner.pruneIfNeeded(
                    this@YomidroidAccessibilityService, historyCfg
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save to history: ${e.message}")
            }
        }
    }

    private fun onTextTapped(ocrResult: OcrResult, charIndex: Int) {
        val context = unifiedContext ?: return

        // Get the unified index for this tap position
        val unifiedIndex = context.getUnifiedIndex(ocrResult, charIndex)
        if (unifiedIndex < 0) return

        serviceScope.launch {
            // Search from this position in the unified text (all screen text)
            val searchText = context.unifiedText.substring(unifiedIndex)
            val entries = dictionaryEngineRef.get()?.findTerms(searchText) ?: emptyList()

            // Store the tapped line for translation pre-fill
            OcrResultRepository.updateSelectedSentence(ocrResult.text)

            withContext(Dispatchers.Main) {
                if (entries.isNotEmpty()) {
                    val firstEntry = entries.first()

                    // Set up highlighting regardless of popup type
                    overlayView?.setHighlightFromUnified(context, unifiedIndex, firstEntry.matchedText.length)

                    // Always use WebView popup for consistent styling
                    val container = overlayContainer

                    if (container != null) {
                        overlayView?.richPopupActive = true

                        if (overlayPopupWebView == null) {
                            overlayPopupWebView = OverlayPopupWebView(this@YomidroidAccessibilityService).also {
                                it.dictionaryCssMap = dictConfigManager?.getAllDictionaryCss() ?: emptyMap()
                            }
                        }

                        // Build screen-space textBounds for smart popup positioning
                        val sx = screenWidth.toFloat() / (originalScreenshotWidth.takeIf { it > 0 } ?: screenWidth)
                        val sy = screenHeight.toFloat() / (originalScreenshotHeight.takeIf { it > 0 } ?: screenHeight)
                        val matchLen = firstEntry.matchedText.length

                        val textBounds = buildTextBounds(context, unifiedIndex, matchLen, sx, sy)

                        val originalMatched = firstEntry.matchedText
                        lastShownTextBounds = Rect(textBounds)
                        lastShownEntries = entries
                        lastShownOcrText = ocrResult.text
                        lastShownOriginalMatched = originalMatched
                        if (isDecoupledMode) {
                            LookupResultRepository.updateEntries(
                                entries = entries,
                                sentence = ocrResult.text,
                                context = this@YomidroidAccessibilityService,
                                screenshot = currentScreenshot,
                                matchedText = originalMatched
                            )
                        } else {
                            overlayPopupWebView?.show(
                                container = container,
                                entries = entries,
                                textBounds = textBounds,
                                maxWidth = (screenWidth * 0.9f).toInt(),
                                maxHeight = (screenHeight * 0.65f).toInt(),
                                customCss = null,
                                onAnkiExport = { entry, index ->
                                    val sentence = ocrResult.text
                                    exportToAnki(entry, sentence, popupIndex = index)
                                },
                                onCorrection = { corrected ->
                                    handleCorrection(corrected, ocrResult, unifiedIndex, textBounds, originalMatched)
                                },
                                originalMatchedText = originalMatched,
                                onRequestRanking = { ch ->
                                    computeCorrectionRanking(ch, originalMatched)
                                },
                                onEditOcrInApp = {
                                    handleEditOcrInApp(entries, ocrResult.text, originalMatched, textBounds)
                                },
                                onLookupTerm = { target ->
                                    handleCorrection(target, ocrResult, unifiedIndex, textBounds, originalMatched)
                                }
                            )
                        }

                        // Save to history (WebView popup path bypasses OverlayTextView's
                        // showDefinitions which normally tracks entries for history saving)
                        saveToHistory(firstEntry, ocrResult.text)
                    } else {
                        // Fallback: no container available
                        overlayView?.richPopupActive = false
                        overlayPopupWebView?.hide()
                        overlayView?.showDefinitionsWithUnifiedMatch(
                            entries = entries,
                            unifiedStartIndex = unifiedIndex,
                            matchLength = firstEntry.matchedText.length,
                            context = context
                        )
                    }
                } else {
                    overlayView?.richPopupActive = false
                    overlayPopupWebView?.hide()
                    overlayView?.showNoResults()
                }
            }
        }
    }

    // ==================== Service-Level Methods (shared by touch + hardware input) ====================

    fun clearLookupCache() {
        lookupCache.clear()
        lastLookedUpText = null
        lastLookedUpIndex = -1
    }

    fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(intent)
    }

    /**
     * Reload input config (call when settings change).
     */
    fun reloadInputConfig() {
        inputConfig = inputConfigManager?.getConfig() ?: InputConfig()
        updateMotionEventSources()
        Log.d(TAG, "Input config reloaded: enabled=${inputConfig.enabled}")
    }

    /**
     * Perform dictionary lookup at the current cursor position.
     * Called by both touch drag and hardware D-pad movement.
     */
    fun lookupAtCursor() {
        val fab = fabView ?: return
        val overlay = overlayView ?: return
        val context = unifiedContext ?: return

        val cursorX = fab.getCursorScreenX()
        val cursorY = fab.getCursorScreenY()

        val textInfo = overlay.findTextAtCursor(cursorX, cursorY)

        if (textInfo == null) {
            if (lastLookedUpText != null) {
                lastLookedUpText = null
                lastLookedUpIndex = -1
                overlay.clearHighlight()
            }
            return
        }

        val (ocrResult, charIndex, _) = textInfo

        val unifiedIndex = context.getUnifiedIndex(ocrResult, charIndex)
        if (unifiedIndex < 0) return

        Log.d(TAG, "lookupAtCursor: cursor=($cursorX,$cursorY), " +
            "ocrResult='${ocrResult.text}', charIndex=$charIndex, " +
            "char='${ocrResult.text.getOrNull(charIndex)}', " +
            "unifiedIndex=$unifiedIndex, " +
            "searchText='${context.unifiedText.substring(unifiedIndex).take(10)}'")

        if (context.unifiedText == lastLookedUpText && unifiedIndex == lastLookedUpIndex) {
            return
        }

        lastLookedUpText = context.unifiedText
        lastLookedUpIndex = unifiedIndex

        val cacheKey = "unified:$unifiedIndex"

        val cached = lookupCache[cacheKey]
        if (cached != null) {
            overlay.setHighlightFromUnified(context, unifiedIndex, cached.matchLength)
            if (cached.entries.isNotEmpty()) {
                showEntriesAtCursor(cached.entries, cursorX, cursorY, overlay, ocrResult)
            } else {
                overlay.richPopupActive = false
                overlayPopupWebView?.hide()
                overlay.hideDefinition()
            }
            return
        }

        overlay.setHighlight(ocrResult, charIndex, 1)

        serviceScope.launch {
            val searchText = context.unifiedText.substring(unifiedIndex)
            val entries = dictionaryEngineRef.get()?.findTerms(searchText) ?: emptyList()
            val matchLength = entries.firstOrNull()?.matchedText?.length ?: 1

            synchronized(lookupCache) {
                lookupCache[cacheKey] = CachedLookup(matchLength, entries)
            }

            withContext(Dispatchers.Main) {
                if (context.unifiedText == lastLookedUpText && unifiedIndex == lastLookedUpIndex) {
                    overlay.setHighlightFromUnified(context, unifiedIndex, matchLength)
                    if (entries.isNotEmpty()) {
                        showEntriesAtCursor(entries, cursorX, cursorY, overlay, ocrResult)
                    } else {
                        overlay.richPopupActive = false
                        overlayPopupWebView?.hide()
                        overlay.hideDefinition()
                    }
                }
            }
        }
    }

    /**
     * Show entries at cursor position, always using WebView popup for consistent styling.
     */
    private fun showEntriesAtCursor(
        entries: List<com.yomidroid.dictionary.DictionaryEntry>,
        cursorX: Float,
        cursorY: Float,
        overlay: OverlayTextView,
        ocrResult: OcrResult
    ) {
        val container = overlayContainer
        val ctx = unifiedContext

        if (container != null) {
            overlay.richPopupActive = true

            if (overlayPopupWebView == null) {
                overlayPopupWebView = OverlayPopupWebView(this).also {
                    it.dictionaryCssMap = dictConfigManager?.getAllDictionaryCss() ?: emptyMap()
                }
            }

            // Build textBounds from current highlight or cursor position
            val sx = screenWidth.toFloat() / (originalScreenshotWidth.takeIf { it > 0 } ?: screenWidth)
            val sy = screenHeight.toFloat() / (originalScreenshotHeight.takeIf { it > 0 } ?: screenHeight)
            val matchLen = entries.firstOrNull()?.matchedText?.length ?: 1

            val textBounds = if (ctx != null && lastLookedUpIndex >= 0) {
                buildTextBounds(ctx, lastLookedUpIndex, matchLen, sx, sy)
            } else {
                // Fallback: small rect around cursor
                val density = resources.displayMetrics.density
                Rect(
                    (cursorX - 20 * density).toInt(),
                    (cursorY - 10 * density).toInt(),
                    (cursorX + 20 * density).toInt(),
                    (cursorY + 10 * density).toInt()
                )
            }

            val originalMatched = entries.firstOrNull()?.matchedText.orEmpty()
            lastShownTextBounds = Rect(textBounds)
            lastShownEntries = entries
            lastShownOcrText = ocrResult.text
            lastShownOriginalMatched = originalMatched
            if (isDecoupledMode) {
                LookupResultRepository.updateEntries(
                    entries = entries,
                    sentence = ocrResult.text,
                    context = this@YomidroidAccessibilityService,
                    screenshot = currentScreenshot,
                    matchedText = originalMatched.ifEmpty { null }
                )
            } else {
                overlayPopupWebView?.show(
                    container = container,
                    entries = entries,
                    textBounds = textBounds,
                    maxWidth = (screenWidth * 0.9f).toInt(),
                    maxHeight = (screenHeight * 0.65f).toInt(),
                    customCss = null,
                    onAnkiExport = { entry, index ->
                        exportToAnki(entry, ocrResult.text, popupIndex = index)
                    },
                    onCorrection = { corrected ->
                        handleCorrection(corrected, ocrResult, lastLookedUpIndex, textBounds, originalMatched)
                    },
                    originalMatchedText = originalMatched,
                    onRequestRanking = { ch ->
                        computeCorrectionRanking(ch, originalMatched)
                    },
                    onEditOcrInApp = {
                        handleEditOcrInApp(entries, ocrResult.text, originalMatched, textBounds)
                    },
                    onLookupTerm = { target ->
                        handleCorrection(target, ocrResult, lastLookedUpIndex, textBounds, originalMatched)
                    }
                )
            }

            // Save to history (WebView popup path bypasses OverlayTextView's history tracking)
            entries.firstOrNull()?.let { firstEntry ->
                saveToHistory(firstEntry, ocrResult.text)
            }
        } else {
            // Fallback: no container available
            overlay.richPopupActive = false
            overlayPopupWebView?.hide()
            overlay.showDefinitionsAtCursor(entries, cursorX, cursorY)
        }
    }

    /**
     * Re-run the dictionary lookup with [correctedText] after the user swapped
     * a kanji via the popup's correction sheet, and refresh both the highlight
     * and the popup in place.
     *
     * Keeps the original [textBounds] for popup placement so the popup stays
     * anchored to the same screen region the user is reading, and threads
     * [originalMatchedText] so the popup can still surface the "← original"
     * reset affordance after chained corrections.
     */
    private fun handleCorrection(
        correctedText: String,
        ocrResult: OcrResult,
        unifiedIndex: Int,
        textBounds: Rect,
        originalMatchedText: String
    ) {
        serviceScope.launch {
            val entries = dictionaryEngineRef.get()?.findTerms(correctedText) ?: emptyList()
            if (entries.isEmpty()) return@launch
            val firstEntry = entries.first()
            val matchLen = firstEntry.matchedText.length
            withContext(Dispatchers.Main) {
                val ctx = unifiedContext ?: return@withContext
                val container = overlayContainer ?: return@withContext
                if (unifiedIndex >= 0) {
                    overlayView?.setHighlightFromUnified(ctx, unifiedIndex, matchLen)
                }
                lastShownEntries = entries
                lastShownOcrText = ocrResult.text
                if (isDecoupledMode) {
                    LookupResultRepository.updateEntriesFromCorrection(entries, firstEntry.matchedText)
                } else {
                    overlayPopupWebView?.show(
                        container = container,
                        entries = entries,
                        textBounds = textBounds,
                        maxWidth = (screenWidth * 0.9f).toInt(),
                        maxHeight = (screenHeight * 0.65f).toInt(),
                        customCss = null,
                        onAnkiExport = { entry, index ->
                            exportToAnki(entry, ocrResult.text, popupIndex = index)
                        },
                        onCorrection = { again ->
                            handleCorrection(again, ocrResult, unifiedIndex, textBounds, originalMatchedText)
                        },
                        originalMatchedText = originalMatchedText,
                        onRequestRanking = { ch ->
                            computeCorrectionRanking(ch, firstEntry.matchedText)
                        },
                        onEditOcrInApp = {
                            handleEditOcrInApp(entries, ocrResult.text, originalMatchedText, textBounds)
                        },
                        onLookupTerm = { target ->
                            handleCorrection(target, ocrResult, unifiedIndex, textBounds, originalMatchedText)
                        }
                    )
                }
            }
        }
    }

    /**
     * Promote the current overlay lookup to the in-app Now → Lookup tab so the
     * user can edit the OCR text with a normal Compose IME (not constrained by
     * the accessibility-overlay window's focus rules). The full source
     * screenshot is what the edit panel displays — and what Anki export
     * attaches — so [textBounds] is no longer used here.
     */
    private fun handleEditOcrInApp(
        entries: List<com.yomidroid.dictionary.DictionaryEntry>,
        ocrText: String,
        originalMatchedText: String,
        @Suppress("UNUSED_PARAMETER") textBounds: Rect
    ) {
        LookupResultRepository.updateEntries(
            entries = entries,
            sentence = ocrText,
            context = this,
            screenshot = currentScreenshot,
            matchedText = entries.firstOrNull()?.matchedText,
            originalMatchedText = originalMatchedText
        )
        LookupResultRepository.startEditMode()
        overlayPopupWebView?.hide()

        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to launch MainActivity for OCR edit: ${e.message}")
        }
    }

    /**
     * Entry point used by the in-app Lookup tab in decoupled mode, where the
     * overlay popup never appears and so the JS bridge can't be the trigger.
     */
    fun startOcrEditFromInApp() {
        LookupResultRepository.startEditMode()
    }

    /**
     * For each visually-similar neighbor of [originalChar], substitute it into
     * [matchedText] at the first occurrence of [originalChar], run a full
     * dictionary lookup, and report back the hit counts so the popup can sort
     * its suggestion chips by usefulness.
     */
    private fun computeCorrectionRanking(originalChar: Char, matchedText: String) {
        val pos = matchedText.indexOf(originalChar)
        if (pos < 0) return
        val neighbors = com.yomidroid.dictionary.KanjiSimilarity.neighbors(originalChar)
        if (neighbors.isEmpty()) return
        val engine = dictionaryEngineRef.get() ?: return
        serviceScope.launch {
            val ranked = neighbors.map { c ->
                val corrected = matchedText.substring(0, pos) + c + matchedText.substring(pos + 1)
                val entries = engine.findTerms(corrected)
                c to entries.size
            }.sortedByDescending { it.second }
            withContext(Dispatchers.Main) {
                overlayPopupWebView?.setCorrectionRanking(originalChar, ranked)
            }
        }
    }

    /**
     * Build a screen-space Rect covering the matched text characters.
     */
    private fun buildTextBounds(
        context: UnifiedOcrContext,
        unifiedIndex: Int,
        matchLen: Int,
        scaleX: Float,
        scaleY: Float
    ): Rect {
        var left = Int.MAX_VALUE
        var top = Int.MAX_VALUE
        var right = Int.MIN_VALUE
        var bottom = Int.MIN_VALUE

        for (offset in 0 until matchLen) {
            val mapping = context.getLocalPosition(unifiedIndex + offset) ?: continue
            val charRect = mapping.ocrResult.charBounds.getOrNull(mapping.charIndex) ?: continue
            left = minOf(left, ((charRect.left + currentCropOffsetX) * scaleX).toInt())
            top = minOf(top, ((charRect.top + currentCropOffsetY) * scaleY).toInt())
            right = maxOf(right, ((charRect.right + currentCropOffsetX) * scaleX).toInt())
            bottom = maxOf(bottom, ((charRect.bottom + currentCropOffsetY) * scaleY).toInt())
        }

        // Fallback if no char bounds found
        if (left == Int.MAX_VALUE) {
            val density = resources.displayMetrics.density
            return Rect(
                (screenWidth / 2 - 40 * density).toInt(),
                (screenHeight / 3 - 20 * density).toInt(),
                (screenWidth / 2 + 40 * density).toInt(),
                (screenHeight / 3 + 20 * density).toInt()
            )
        }

        return Rect(left, top, right, bottom)
    }

    /**
     * Move the FAB by a delta in pixels. Clamps to screen bounds.
     * Triggers lookupAtCursor() if overlay is visible.
     */
    fun moveFabBy(dx: Int, dy: Int) {
        val params = fabParams ?: return
        val fab = fabView ?: return
        val fabW = fab.width.takeIf { it > 0 } ?: fab.measuredWidth
        val fabH = fab.height.takeIf { it > 0 } ?: fab.measuredHeight

        params.x = (params.x + dx).coerceIn(0, screenWidth - fabW)
        params.y = (params.y + dy).coerceIn(0, screenHeight - fabH)

        try {
            windowManager.updateViewLayout(fab, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to move FAB: ${e.message}")
            return
        }

        if (overlayView != null) {
            lookupAtCursor()
        }
    }

    /**
     * Move the FAB to an absolute screen position (cursor dot lands at targetX, targetY).
     * Smoothly animates from current position.
     */
    fun moveFabTo(targetX: Float, targetY: Float) {
        val params = fabParams ?: return
        val fab = fabView ?: return
        val fabW = fab.width.takeIf { it > 0 } ?: fab.measuredWidth
        val fabH = fab.height.takeIf { it > 0 } ?: fab.measuredHeight

        // Calculate where the FAB top-left needs to be so the cursor dot lands at target
        // Cursor X is at FAB center horizontally
        val newX = (targetX - fabW / 2f).toInt().coerceIn(0, screenWidth - fabW)
        // Cursor Y is offset from FAB depending on cursor side
        val cursorOffset = if (fab.cursorOnBottom) {
            fabH.toFloat()  // cursor is below FAB
        } else {
            0f  // cursor is above FAB, FAB top-left is below cursor
        }
        val newY = (targetY - cursorOffset).toInt().coerceIn(0, screenHeight - fabH)

        params.x = newX
        params.y = newY

        try {
            windowManager.updateViewLayout(fab, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to move FAB: ${e.message}")
            return
        }

        if (overlayView != null) {
            lookupAtCursor()
        }
    }

    /**
     * Scroll the popup by the configured scroll speed.
     */
    fun scrollPopup(direction: BindableAction) {
        val overlay = overlayView ?: return
        val delta = when (direction) {
            BindableAction.SCROLL_UP -> -inputConfig.scrollSpeed
            BindableAction.SCROLL_DOWN -> inputConfig.scrollSpeed
            else -> return
        }
        overlay.scrollBy(delta)
    }

    // ==================== Hardware Key Event Handling ====================

    override fun onKeyEvent(event: KeyEvent): Boolean {
        Log.d(TAG, "onKeyEvent: keyCode=${event.keyCode}, action=${event.action}, source=0x${Integer.toHexString(event.source)}")

        if (!inputConfig.enabled) return false

        val keyCode = event.keyCode

        // Never consume system keys
        if (keyCode in InputConfig.NEVER_CONSUME) return false

        // Track layer key state
        val layerKey = inputConfig.layerKeyCode
        if (layerKey != 0 && keyCode == layerKey) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    isLayerKeyHeld = true
                    return true  // Consume the layer key itself
                }
                KeyEvent.ACTION_UP -> {
                    isLayerKeyHeld = false
                    // Stop all movement when layer key is released
                    stopDpadMovement()
                    stopStickMovement()
                    return true
                }
            }
        }

        // If layer key is configured, only require it when no overlay is visible.
        // Once the overlay is showing, bound keys work directly without the layer key.
        if (layerKey != 0 && !isLayerKeyHeld && overlayView == null) return false

        // Find which action this key is bound to (context-aware)
        val action = resolveAction(keyCode) ?: return false

        // Show a one-time toast confirming the binding works
        if (event.action == KeyEvent.ACTION_DOWN && toastedActions.add(action)) {
            handler.post {
                Toast.makeText(this, "${action.name} triggered", Toast.LENGTH_SHORT).show()
            }
        }

        // --- Popup-locked intercept ---
        // When popup is locked: D-pad up/down scrolls popup, L1/R1 cycles entries, B dismisses
        if (popupLocked && overlayPopupWebView?.isVisible == true) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    when (action) {
                        BindableAction.MOVE_UP, BindableAction.MOVE_DOWN -> {
                            startDpadPopupScroll(action)
                            return true
                        }
                        BindableAction.MOVE_LEFT, BindableAction.MOVE_RIGHT -> {
                            // D-pad left/right: cycle entries when locked
                            val delta = if (action == BindableAction.MOVE_RIGHT) 1 else -1
                            overlayPopupWebView?.navigateEntry(delta)
                            return true
                        }
                        BindableAction.SCROLL_UP -> {
                            overlayPopupWebView?.navigateEntry(-1)
                            return true
                        }
                        BindableAction.SCROLL_DOWN -> {
                            overlayPopupWebView?.navigateEntry(1)
                            return true
                        }
                        BindableAction.DISMISS -> {
                            // B always dismisses popup and unlocks
                            popupLocked = false
                            overlayPopupWebView?.hide()
                            overlayView?.richPopupActive = false
                            return true
                        }
                        else -> return true  // consume all other bound keys while locked
                    }
                }
                KeyEvent.ACTION_UP -> {
                    // Stop popup scroll on D-pad release
                    if (action in setOf(BindableAction.MOVE_UP, BindableAction.MOVE_DOWN)) {
                        stopDpadDirection(action)
                    }
                    return true
                }
            }
            return true
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // D-pad directions: discrete character navigation
                if (action in setOf(
                    BindableAction.MOVE_UP, BindableAction.MOVE_DOWN,
                    BindableAction.MOVE_LEFT, BindableAction.MOVE_RIGHT
                )) {
                    if (overlayView != null) {
                        startDpadCharNav(action)
                    }
                    return true
                }

                // Single-fire actions on DOWN
                when (action) {
                    BindableAction.SCAN -> {
                        if (overlayView == null) captureScreen()
                        return true
                    }
                    BindableAction.DISMISS -> {
                        val overlay = overlayView
                        if (overlay != null) {
                            if (overlayPopupWebView?.isVisible == true) {
                                overlayPopupWebView?.hide()
                                overlay.richPopupActive = false
                            } else if (overlay.isPopupVisible()) {
                                overlay.dismissPopup()
                            } else {
                                removeOverlay()
                            }
                        }
                        return true
                    }
                    BindableAction.TOGGLE_CURSOR -> {
                        fabHiddenByToggle = !fabHiddenByToggle
                        updateFabVisibility()
                        return true
                    }
                    BindableAction.OPEN_APP -> {
                        // When popup is visible, dismiss it instead of opening the app
                        val popupVis = overlayView?.isPopupVisible() == true || overlayPopupWebView?.isVisible == true
                        if (popupVis) {
                            overlayPopupWebView?.hide()
                            overlayView?.richPopupActive = false
                            overlayView?.dismissPopup()
                        } else {
                            openMainApp()
                        }
                        return true
                    }
                    BindableAction.SCROLL_UP, BindableAction.SCROLL_DOWN -> {
                        val popupVis = overlayView?.isPopupVisible() == true || overlayPopupWebView?.isVisible == true
                        if (popupVis) {
                            // Jump between entries in the popup
                            val delta = if (action == BindableAction.SCROLL_UP) -1 else 1
                            overlayPopupWebView?.navigateEntry(delta)
                        }
                        return true
                    }
                    BindableAction.LOCK_POPUP -> {
                        if (overlayPopupWebView?.isVisible == true) {
                            popupLocked = true
                            stopDpadMovement()
                        }
                        return true
                    }
                    else -> {}
                }
            }

            KeyEvent.ACTION_UP -> {
                // Stop D-pad movement on key release
                if (action in setOf(
                    BindableAction.MOVE_UP, BindableAction.MOVE_DOWN,
                    BindableAction.MOVE_LEFT, BindableAction.MOVE_RIGHT
                )) {
                    stopDpadDirection(action)
                    return true
                }
                // Consume UP for all bound keys to prevent pass-through
                return true
            }
        }

        return false
    }

    /**
     * Resolve which BindableAction a keyCode maps to, considering context.
     * Some keys are shared between actions (e.g., D-pad is MOVE when no popup,
     * could be BLOCK when overlay is visible; R1 is SCAN vs SCROLL_DOWN).
     *
     * Priority:
     * 1. If overlay has popup visible, check scroll/dismiss bindings first
     * 2. If overlay is visible (no popup), check block navigation and move bindings
     * 3. Otherwise check all bindings
     */
    private fun resolveAction(keyCode: Int): BindableAction? {
        val bindings = inputConfig.bindings
        val overlayVisible = overlayView != null
        val popupVisible = overlayView?.isPopupVisible() == true || overlayPopupWebView?.isVisible == true

        // Build priority-ordered action list based on context
        val contextActions = mutableListOf<BindableAction>()

        if (popupVisible) {
            // Popup is showing: lock, scroll and dismiss take priority
            contextActions.addAll(listOf(
                BindableAction.LOCK_POPUP,
                BindableAction.SCROLL_UP, BindableAction.SCROLL_DOWN,
                BindableAction.DISMISS
            ))
        }

        if (overlayVisible) {
            // Overlay showing: move, dismiss, toggle
            contextActions.addAll(listOf(
                BindableAction.MOVE_UP, BindableAction.MOVE_DOWN,
                BindableAction.MOVE_LEFT, BindableAction.MOVE_RIGHT,
                BindableAction.DISMISS, BindableAction.TOGGLE_CURSOR
            ))
        }

        // Always available
        contextActions.addAll(listOf(
            BindableAction.SCAN, BindableAction.TOGGLE_CURSOR,
            BindableAction.OPEN_APP
        ))

        // Find first matching action in priority order
        for (action in contextActions) {
            if (bindings[action] == keyCode) return action
        }

        return null
    }

    /**
     * Navigate to the closest character in a direction using the character grid.
     * Snaps to the nearest char from current cursor position, then steps one in [direction].
     */
    private fun navigateChar(direction: BindableAction) {
        val grid = charGrid
        if (grid.isEmpty()) return
        val fab = fabView ?: return

        val cx = fab.getCursorScreenX()
        val cy = fab.getCursorScreenY()

        // Find closest character to current cursor position
        var bestRow = 0
        var bestCol = 0
        var bestDist = Float.MAX_VALUE
        for (r in grid.indices) {
            for (c in grid[r].indices) {
                val (x, y) = grid[r][c]
                val dist = (x - cx) * (x - cx) + (y - cy) * (y - cy)
                if (dist < bestDist) {
                    bestDist = dist
                    bestRow = r
                    bestCol = c
                }
            }
        }

        var row = bestRow
        var col = bestCol

        when (direction) {
            BindableAction.MOVE_RIGHT -> {
                col++
                if (col >= grid[row].size) {
                    if (row + 1 < grid.size) { row++; col = 0 }
                    else col = grid[row].size - 1
                }
            }
            BindableAction.MOVE_LEFT -> {
                col--
                if (col < 0) {
                    if (row > 0) { row--; col = grid[row].size - 1 }
                    else col = 0
                }
            }
            BindableAction.MOVE_DOWN -> {
                if (row + 1 < grid.size) {
                    val curX = grid[row][col].first
                    row++
                    col = grid[row].indices.minByOrNull { abs(grid[row][it].first - curX) } ?: 0
                }
            }
            BindableAction.MOVE_UP -> {
                if (row > 0) {
                    val curX = grid[row][col].first
                    row--
                    col = grid[row].indices.minByOrNull { abs(grid[row][it].first - curX) } ?: 0
                }
            }
            else -> return
        }

        val (x, y) = grid[row][col]
        moveFabTo(x, y)
    }

    /**
     * Start repeating D-pad character navigation (held key).
     */
    private fun startDpadCharNav(direction: BindableAction) {
        // Immediate first step
        navigateChar(direction)

        activeDirections.add(direction)
        if (dpadMoveRunnable == null) {
            dpadMoveRunnable = object : Runnable {
                override fun run() {
                    if (activeDirections.isEmpty()) {
                        dpadMoveRunnable = null
                        return
                    }
                    for (dir in activeDirections) {
                        navigateChar(dir)
                    }
                    handler.postDelayed(this, CHAR_NAV_REPEAT_MS)
                }
            }
            handler.postDelayed(dpadMoveRunnable!!, CHAR_NAV_INITIAL_DELAY_MS)
        }
    }

    /**
     * Start continuous D-pad popup scroll in a direction (used in popup-locked mode).
     */
    private fun startDpadPopupScroll(direction: BindableAction) {
        activeDirections.add(direction)

        if (dpadMoveRunnable == null) {
            dpadMoveRunnable = object : Runnable {
                override fun run() {
                    if (activeDirections.isEmpty()) {
                        dpadMoveRunnable = null
                        return
                    }

                    val speed = inputConfig.scrollSpeed
                    var dy = 0f
                    if (BindableAction.MOVE_UP in activeDirections) dy -= speed
                    if (BindableAction.MOVE_DOWN in activeDirections) dy += speed

                    if (dy != 0f) {
                        overlayPopupWebView?.scrollContent(dy.toInt())
                    }

                    handler.postDelayed(this, DPAD_FRAME_MS)
                }
            }
            handler.post(dpadMoveRunnable!!)
        }
    }

    private fun stopDpadDirection(direction: BindableAction) {
        activeDirections.remove(direction)
        if (activeDirections.isEmpty()) {
            stopDpadMovement()
        }
    }

    private fun stopDpadMovement() {
        activeDirections.clear()
        dpadMoveRunnable?.let { handler.removeCallbacks(it) }
        dpadMoveRunnable = null
    }

    // ==================== Joystick / Hat-Switch MotionEvent Handling ====================

    /**
     * Handle joystick/gamepad MotionEvents forwarded from the overlay view.
     * Processes hat switch (AXIS_HAT_X/Y) for block navigation and
     * analog stick (AXIS_X/Y) for continuous cursor movement.
     */
    private fun handleJoystickMotion(event: MotionEvent): Boolean {
        if (overlayView == null) return false

        val source = event.source
        if ((source and android.view.InputDevice.SOURCE_JOYSTICK) == 0 &&
            (source and android.view.InputDevice.SOURCE_GAMEPAD) == 0) {
            return false
        }

        var handled = false

        // Hat switch → edge-triggered block navigation
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        handled = handleHatSwitch(hatX, hatY) || handled

        // Analog stick → continuous cursor movement
        val axisX = event.getAxisValue(MotionEvent.AXIS_X)
        val axisY = event.getAxisValue(MotionEvent.AXIS_Y)
        handled = handleAnalogStick(axisX, axisY) || handled

        return handled
    }

    /**
     * Edge-triggered hat switch: navigates between characters on transition
     * from neutral to pressed. When popup is locked, scrolls popup content instead.
     */
    private fun handleHatSwitch(hatX: Float, hatY: Float): Boolean {
        var handled = false

        if (popupLocked && overlayPopupWebView?.isVisible == true) {
            // When locked: hat up/down scrolls popup, left/right cycles entries
            if (abs(lastHatY) < HAT_THRESHOLD && hatY >= HAT_THRESHOLD) {
                overlayPopupWebView?.scrollContent(inputConfig.scrollSpeed.toInt())
                handled = true
            } else if (abs(lastHatY) < HAT_THRESHOLD && hatY <= -HAT_THRESHOLD) {
                overlayPopupWebView?.scrollContent(-inputConfig.scrollSpeed.toInt())
                handled = true
            }
            if (abs(lastHatX) < HAT_THRESHOLD && hatX >= HAT_THRESHOLD) {
                overlayPopupWebView?.navigateEntry(1)
                handled = true
            } else if (abs(lastHatX) < HAT_THRESHOLD && hatX <= -HAT_THRESHOLD) {
                overlayPopupWebView?.navigateEntry(-1)
                handled = true
            }
        } else {
            // Normal mode: hat navigates between characters
            if (abs(lastHatX) < HAT_THRESHOLD && hatX >= HAT_THRESHOLD) {
                navigateChar(BindableAction.MOVE_RIGHT)
                handled = true
            } else if (abs(lastHatX) < HAT_THRESHOLD && hatX <= -HAT_THRESHOLD) {
                navigateChar(BindableAction.MOVE_LEFT)
                handled = true
            }
            if (abs(lastHatY) < HAT_THRESHOLD && hatY >= HAT_THRESHOLD) {
                navigateChar(BindableAction.MOVE_DOWN)
                handled = true
            } else if (abs(lastHatY) < HAT_THRESHOLD && hatY <= -HAT_THRESHOLD) {
                navigateChar(BindableAction.MOVE_UP)
                handled = true
            }
        }

        lastHatX = hatX
        lastHatY = hatY
        return handled
    }

    /**
     * Analog stick: continuous cursor movement proportional to stick deflection.
     * Dead zone filtering prevents drift. Starts/stops a 16ms runnable.
     */
    private fun handleAnalogStick(axisX: Float, axisY: Float): Boolean {
        val x = if (abs(axisX) > STICK_DEAD_ZONE) axisX else 0f
        val y = if (abs(axisY) > STICK_DEAD_ZONE) axisY else 0f

        stickX = x
        stickY = y

        if (x != 0f || y != 0f) {
            startStickMovement()
            return true
        } else {
            stopStickMovement()
            return false
        }
    }

    private fun startStickMovement() {
        if (stickMoveRunnable != null) return  // Already running

        stickMoveRunnable = object : Runnable {
            override fun run() {
                if (stickX == 0f && stickY == 0f) {
                    stickMoveRunnable = null
                    return
                }

                if (popupLocked && overlayPopupWebView?.isVisible == true) {
                    // When locked: joystick scrolls popup content
                    val scrollDelta = (stickY * inputConfig.scrollSpeed * 2f).toInt()
                    if (scrollDelta != 0) {
                        overlayPopupWebView?.scrollContent(scrollDelta)
                    }
                } else {
                    // Normal: joystick moves cursor
                    val speed = inputConfig.cursorSpeed * 3f
                    val dx = (stickX * speed).toInt()
                    val dy = (stickY * speed).toInt()

                    if (dx != 0 || dy != 0) {
                        moveFabBy(dx, dy)
                    }
                }

                handler.postDelayed(this, STICK_FRAME_MS)
            }
        }
        handler.post(stickMoveRunnable!!)
    }

    private fun stopStickMovement() {
        stickMoveRunnable?.let { handler.removeCallbacks(it) }
        stickMoveRunnable = null
        stickX = 0f
        stickY = 0f
    }

    /**
     * Public wrapper for handleJoystickMotion(), called by OverlayTextView.onGenericMotionEvent()
     * on pre-API 34 devices where the service's onMotionEvent() is unavailable.
     */
    fun handleJoystickMotionFromView(event: MotionEvent): Boolean {
        return handleJoystickMotion(event)
    }

    // ==================== Joystick MotionEvent Interception (API 34+) ====================

    /**
     * Dynamically register/unregister joystick+gamepad MotionEvent sources.
     * Requires API 34+ (onMotionEvent callback). On API 33 and below this is a no-op;
     * TYPE_ACCESSIBILITY_OVERLAY windows cannot win window focus, so MotionEvents
     * cannot be intercepted.
     */
    private fun updateMotionEventSources() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Log.d(TAG, "updateMotionEventSources: API ${Build.VERSION.SDK_INT} < 34, " +
                    "using focusable overlay fallback for joystick input")
            return
        }
        val wantSources = overlayView != null && inputConfig.enabled
        serviceInfo = serviceInfo.apply {
            motionEventSources = if (wantSources) {
                InputDevice.SOURCE_JOYSTICK or InputDevice.SOURCE_GAMEPAD
            } else {
                0
            }
        }
        Log.d(TAG, "updateMotionEventSources: API 34+, motionEventSources=${if (wantSources) "JOYSTICK|GAMEPAD" else "none"}")
    }

    override fun onMotionEvent(event: MotionEvent) {
        handleJoystickMotion(event)
    }

    // ==================== FabTouchListener ====================

    private inner class FabTouchListener : View.OnTouchListener {
        private var initialX = 0
        private var initialY = 0
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var isClick = true

        // Long press handling
        private var isLongPressTriggered = false
        private val longPressRunnable = Runnable {
            isLongPressTriggered = true
            openMainApp()
        }

        // Physics-based movement
        private var velocityTracker: VelocityTracker? = null
        private var physicsAnimator: FabPhysicsAnimator? = null

        fun cancelFling() {
            physicsAnimator?.cancelAll()
        }

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val params = fabParams ?: return false

            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // Cancel any ongoing physics animations
                    physicsAnimator?.cancelAll()

                    // Start tracking velocity
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain()
                    velocityTracker?.addMovement(event)

                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isClick = true
                    isLongPressTriggered = false

                    // Schedule long press (500ms)
                    handler.postDelayed(longPressRunnable, 500L)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)

                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()

                    if (abs(dx) > 10 || abs(dy) > 10) {
                        isClick = false
                        // Cancel long press when dragging
                        handler.removeCallbacks(longPressRunnable)

                        // Calculate new position with rubber-banding at edges
                        var newX = initialX + dx
                        var newY = initialY + dy

                        val fabW = fabView?.width ?: 100
                        val fabH = fabView?.height ?: 100
                        val margin = 20

                        val minX = -fabW + margin
                        val maxX = screenWidth - margin
                        val minY = -fabH + margin
                        val maxY = screenHeight - margin

                        // Rubber-band factor (0.3 = 30% of over-drag distance)
                        val rubberBandFactor = 0.3f

                        if (newX < minX) {
                            newX = minX + ((newX - minX) * rubberBandFactor).toInt()
                        } else if (newX > maxX) {
                            newX = maxX + ((newX - maxX) * rubberBandFactor).toInt()
                        }

                        if (newY < minY) {
                            newY = minY + ((newY - minY) * rubberBandFactor).toInt()
                        } else if (newY > maxY) {
                            newY = maxY + ((newY - maxY) * rubberBandFactor).toInt()
                        }

                        params.x = newX
                        params.y = newY
                        windowManager.updateViewLayout(view, params)

                        // Perform cursor-based lookup if overlay is visible
                        if (overlayView != null) {
                            lookupAtCursor()
                        }
                    }
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    // Cancel long press if not yet triggered
                    handler.removeCallbacks(longPressRunnable)

                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)  // pixels per second

                    // Skip tap handling if long press was triggered
                    if (isLongPressTriggered) {
                        velocityTracker?.recycle()
                        velocityTracker = null
                        return true
                    }

                    if (isClick) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < DOUBLE_TAP_TIMEOUT_MS) {
                            // Double tap - cancel the deferred single-tap scan and
                            // toggle the cursor side instead (don't dismiss / scan!).
                            pendingTapRunnable?.let { handler.removeCallbacks(it) }
                            pendingTapRunnable = null
                            fabView?.toggleCursorSide()
                            Log.d(TAG, "Double tap - toggled cursor side")
                            lastTapTime = 0L // reset so the next tap starts a fresh cycle
                        } else {
                            // Defer the single-tap re-scan by the double-tap window so
                            // a follow-up tap can turn it into a cursor-side toggle.
                            // captureScreen() hides the FAB and showTextOverlay()
                            // replaces any existing overlay, so re-scanning is safe.
                            lastTapTime = now
                            pendingTapRunnable?.let { handler.removeCallbacks(it) }
                            val tapRunnable = Runnable {
                                pendingTapRunnable = null
                                captureScreen()
                            }
                            pendingTapRunnable = tapRunnable
                            handler.postDelayed(tapRunnable, DOUBLE_TAP_TIMEOUT_MS)
                        }
                    } else {
                        // Drag ended - apply physics-based fling
                        val vx = velocityTracker?.xVelocity ?: 0f
                        val vy = velocityTracker?.yVelocity ?: 0f

                        // Initialize or update physics animator
                        if (physicsAnimator == null) {
                            physicsAnimator = FabPhysicsAnimator(
                                view = view,
                                params = params,
                                windowManager = windowManager,
                                onPositionUpdate = {
                                    if (overlayView != null) {
                                        lookupAtCursor()
                                    }
                                }
                            )
                        }

                        // Update dimensions
                        physicsAnimator?.apply {
                            screenWidth = this@YomidroidAccessibilityService.screenWidth
                            screenHeight = this@YomidroidAccessibilityService.screenHeight
                            fabWidth = fabView?.width ?: 100
                            fabHeight = fabView?.height ?: 100
                        }

                        // Apply fling or spring back from rubber-band
                        if (abs(vx) > FabPhysicsAnimator.MIN_FLING_VELOCITY ||
                            abs(vy) > FabPhysicsAnimator.MIN_FLING_VELOCITY) {
                            physicsAnimator?.fling(vx, vy)
                        } else {
                            // No fling velocity, but spring back if rubber-banded
                            physicsAnimator?.fling(0f, 0f)
                        }

                        // Perform final lookup
                        if (overlayView != null) {
                            lookupAtCursor()
                        }
                    }

                    velocityTracker?.recycle()
                    velocityTracker = null
                    return true
                }
            }
            return false
        }
    }
}
