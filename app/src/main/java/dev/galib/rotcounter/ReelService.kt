package dev.galib.rotcounter

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView

class ReelService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var power: PowerManager
    private lateinit var bubble: LinearLayout
    private lateinit var bubbleCount: TextView
    private lateinit var bubbleTime: TextView
    private lateinit var bubbleAds: TextView
    private lateinit var adsDivider: View
    private lateinit var params: WindowManager.LayoutParams
    private var shown = false
    private var inReels = false
    private lateinit var tabCover: View
    private var coveredTab: Rect? = null
    private var lastExit = 0L
    private var day = Stats.today()
    private var ticks = 0
    private var tracker = ReelTracker()

    private val tick = object : Runnable {
        override fun run() {
            onTick()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        power = getSystemService(PowerManager::class.java)
        tracker = Stats.load(this)
        bubble = makeBubble()
        tabCover = View(this)
        handler.post(tick)
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                if (e.packageName == FB) {
                    // comment lists scroll too; only the reel feed has a reel inside it
                    if (inReels && e.fromIndex >= 0 && reelViewer(FB, e.source) != null) tracker.onReel(e.fromIndex, now())
                    return
                }
                if (e.packageName != IG) return
                val id = e.source?.viewIdResourceName ?: return
                if (BuildConfig.DEBUG) Log.d(TAG, "scroll id=$id from=${e.fromIndex} to=${e.toIndex} n=${e.itemCount}")
                if (REELS_ID_PART in id && e.fromIndex >= 0 && !Stats.blockReels(this, IG)) tracker.onReel(e.fromIndex, now())
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> refreshWindow()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        save()
        if (shown) wm.removeView(bubble)
        if (coveredTab != null) wm.removeView(tabCover)
        super.onDestroy()
    }

    private fun onTick() {
        if (day != Stats.today()) {
            save() // flush the last seconds of the old day before the reset
            day = Stats.today()
            tracker.reset()
        }
        refreshWindow()
        if (inReels && power.isInteractive) {
            val isAd = isAdOnScreen()
            if (tracker.tick(now(), isAd)) {
                if (BuildConfig.DEBUG) Log.d(TAG, "counted ad=$isAd reels=${tracker.count} ads=${tracker.ads}")
                save()
            }
            if (isAd && Stats.skipAds(this)) skipAd()
        } else {
            tracker.pause()
        }
        if (++ticks % 10 == 0) save()
        if (shown) updateBubble()
    }

    /** Shows the bubble only while Instagram or Facebook is the active window, tracks whether the Reels viewer is on screen, and blocks Reels if asked to. */
    private fun refreshWindow() {
        val root = rootInActiveWindow
        val app = root?.packageName?.toString().takeIf { it == IG || it == FB }
        val blocking = app != null && Stats.blockReels(this, app)
        val viewerOpen = app != null && reelViewer(app, root) != null
        if (blocking && viewerOpen) exitReels(app!!, root)
        coverTab(app, if (blocking) tab(app!!, root, REELS_TAB_ID, FB_REELS_TAB) else null)
        val reelsNow = viewerOpen && !blocking
        if (inReels && !reelsNow) tracker.leave()
        inReels = reelsNow
        if (app != null && !shown) {
            updateBubble()
            if (params.x == CENTER) {
                bubble.measure(0, 0)
                params.x = (resources.displayMetrics.widthPixels - bubble.measuredWidth) / 2
            }
            wm.addView(bubble, params)
            shown = true
        } else if (app == null && shown) {
            wm.removeView(bubble)
            shown = false
        }
    }

    // Both apps can keep a closed screen around, hidden, so only visible nodes count.
    private fun visibleNode(root: AccessibilityNodeInfo?, id: String) =
        root?.findAccessibilityNodeInfosByViewId(id)?.firstOrNull { it.isVisibleToUser }

    /** Walks the tree itself: findAccessibilityNodeInfosByText misses custom-drawn labels. */
    private fun visibleNode(root: AccessibilityNodeInfo?, match: (String) -> Boolean): AccessibilityNodeInfo? {
        val stack = ArrayDeque(listOfNotNull(root))
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            val label = n.text?.toString() ?: n.contentDescription?.toString()
            if (label != null && match(label) && n.isVisibleToUser) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let(stack::addLast)
        }
        return null
    }

    private fun reelViewer(app: String, root: AccessibilityNodeInfo?) =
        if (app == IG) visibleNode(root, REELS_ID) else visibleNode(root) { FB_REEL.matches(it) }

    private fun tab(app: String, root: AccessibilityNodeInfo?, igId: String, fbLabel: String) =
        if (app == IG) visibleNode(root, igId) else visibleNode(root) { it.startsWith(fbLabel) }

    /** Goes to the app's home tab, or back when the reel was opened from somewhere without a tab bar (a message, a profile). */
    private fun exitReels(app: String, root: AccessibilityNodeInfo?) {
        if (now() - lastExit < EXIT_GAP_MS) return // a second "back" during the animation would leave the screen behind it too
        lastExit = now()
        if (tab(app, root, HOME_TAB_ID, FB_HOME_TAB)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) != true) {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    /** Moves the Reels list on from an ad to the next reel. */
    private fun skipAd() {
        val root = rootInActiveWindow ?: return
        val list = generateSequence(reelViewer(root.packageName.toString(), root)) { it.parent }.firstOrNull { it.isScrollable }
        val ok = list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        if (ok == true) tracker.skipAd()
        if (BuildConfig.DEBUG) Log.d(TAG, "skipped ad ok=$ok list=${list?.className}")
    }

    /** Hides the app's Reels tab under a plain view that also swallows taps; null uncovers it. */
    private fun coverTab(app: String?, tab: AccessibilityNodeInfo?) {
        val bounds = tab?.let { Rect().apply(it::getBoundsInScreen) }
        if (bounds == coveredTab) return
        if (bounds == null) {
            wm.removeView(tabCover)
        } else {
            val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            // shortcut: assumes the app follows the system theme; read the bar's color from a screenshot if it's set separately
            tabCover.setBackgroundColor(if (!night) BAR_LIGHT else if (app == IG) IG_BAR_DARK else FB_BAR_DARK)
            val p = WindowManager.LayoutParams(
                bounds.width(), bounds.height(), bounds.left, bounds.top,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.OPAQUE,
            ).apply { gravity = Gravity.TOP or Gravity.START }
            if (coveredTab == null) wm.addView(tabCover, p) else wm.updateViewLayout(tabCover, p)
        }
        coveredTab = bounds
    }

    private fun save() = Stats.save(this, day, tracker)

    /** A sponsored reel has a small node whose whole text is "Ad" (or "Sponsored"); captions never match exactly. */
    private fun isAdOnScreen() = visibleNode(rootInActiveWindow) { it in AD_LABELS } != null

    private fun updateBubble() {
        bubbleCount.text = tracker.count.toString()
        bubbleTime.text = Stats.minutes(tracker.reelMs)
        bubbleAds.text = "${tracker.ads} ads"
        val adsVisibility = if (tracker.ads > 0) View.VISIBLE else View.GONE
        bubbleAds.visibility = adsVisibility
        adsDivider.visibility = adsVisibility
    }

    /** Direction A: a rounded smoked-glass pill (no real blur: FLAG_BLUR_BEHIND blurs the whole screen), "42 | 18m | 6 ads". */
    @SuppressLint("ClickableViewAccessibility")
    private fun makeBubble(): LinearLayout {
        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val saved = Stats.loadBubble(this@ReelService)
            x = saved?.first ?: CENTER
            y = saved?.second ?: px(46)
        }
        fun part(wght: Int, alpha: Float = 1f) = TextView(this).apply {
            typeface = Fonts.archivo(context, wght)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(0xFFFFFFFF.toInt())
            this.alpha = alpha
            includeFontPadding = false
        }
        fun divider() = View(this).apply { setBackgroundColor(0x66FFFFFF) }
        bubbleCount = part(800)
        bubbleTime = part(700)
        bubbleAds = part(500, alpha = 0.75f)
        adsDivider = divider()
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(38)
            setPadding(px(18), 0, px(18), 0)
            background = GradientDrawable().apply {
                cornerRadius = px(19).toFloat()
                setColor(0x73101014) // ink at 45%: keeps white text readable on bright reels
                setStroke(px(1), 0x47FFFFFF)
            }
            val gap = { LinearLayout.LayoutParams(px(1), px(16)).apply { marginStart = px(12); marginEnd = px(12) } }
            addView(bubbleCount)
            addView(divider(), gap())
            addView(bubbleTime)
            addView(adsDivider, gap())
            addView(bubbleAds)
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX; downY = ev.rawY; startX = params.x; startY = params.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        params.x = startX + (ev.rawX - downX).toInt()
                        params.y = startY + (ev.rawY - downY).toInt()
                        wm.updateViewLayout(v, params)
                    }
                    MotionEvent.ACTION_UP -> Stats.saveBubble(this@ReelService, params.x, params.y)
                }
                true
            }
        }
    }

    private fun now() = System.currentTimeMillis()

    companion object {
        private const val TAG = "OneMore"
        const val IG = "com.instagram.android"

        // shortcut: Instagram's view IDs aren't a public API and can change in any Instagram update; re-check with `adb shell uiautomator dump` if counting stops.
        const val REELS_ID = "$IG:id/clips_viewer_view_pager"
        const val REELS_ID_PART = "clips_viewer"
        const val REELS_TAB_ID = "$IG:id/clips_tab"
        const val HOME_TAB_ID = "$IG:id/feed_tab"
        private const val IG_BAR_DARK = 0xFF0D1014.toInt()
        private const val BAR_LIGHT = 0xFFFFFFFF.toInt()
        private const val EXIT_GAP_MS = 1_000L

        // shortcut: Facebook strips its view IDs, so these are its English screen-reader labels; add translations to support other app languages.
        const val FB = "com.facebook.katana"
        private val FB_REEL = Regex("Reels?( tab)? details")
        private const val FB_REELS_TAB = "Reels, tab "
        private const val FB_HOME_TAB = "Home, tab "
        private const val FB_BAR_DARK = 0xFF252728.toInt()
        val AD_LABELS = setOf("Ad", "Sponsored")
        private const val CENTER = Int.MIN_VALUE // placeholder x until the pill is measured
    }
}
