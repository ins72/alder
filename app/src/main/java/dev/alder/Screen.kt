package dev.alder

import android.app.Activity
import android.content.Intent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * A title's art, sharp, fading out into the glass on its left (under the text) and towards the bottom, from
 * [bottomFrom] to [bottomTo] of its height. A mask on the picture itself, not a colour painted over it, so there's no
 * box where the fade meets the blurred scene behind.
 */
class FadedArt(context: Context, private val bottomFrom: Float = 0.45f, private val bottomTo: Float = 1f) : ImageView(context) {
    private val mask = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
    private var left: Shader? = null
    private var bottom: Shader? = null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // Under the text (the left 60%) only a hint of the picture stays, so bright art can't fight the words.
        left = LinearGradient(0f, 0f, w * 0.85f, 0f, intArrayOf(0x18000000, 0x38000000, 0xB3000000.toInt(), Color.BLACK), floatArrayOf(0f, 0.45f, 0.8f, 1f), Shader.TileMode.CLAMP)
        bottom = LinearGradient(0f, h * bottomFrom, 0f, h * bottomTo, intArrayOf(Color.BLACK, 0x59000000, 0), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val layer = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        super.onDraw(canvas)
        for (s in listOf(left, bottom)) {
            mask.shader = s
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), mask)
        }
        canvas.restoreToCount(layer)
    }
}

/** Keeps text readable straight on art: a soft dark shadow instead of a panel over the picture. */
fun TextView.onArt() = apply { setShadowLayer(resources.displayMetrics.density * 8, 0f, resources.displayMetrics.density, 0xCC000000.toInt()) }

internal fun filmGlow(pixels: IntArray): Int {
    require(pixels.isNotEmpty())
    val red = pixels.sumOf { it ushr 16 and 255 } / pixels.size
    val green = pixels.sumOf { it ushr 8 and 255 } / pixels.size
    val blue = pixels.sumOf { it and 255 } / pixels.size
    val lightness = (maxOf(red, green, blue) + minOf(red, green, blue)) / 2f
    val scale = if (lightness > 178.5f) 178.5f / lightness else 1f
    return (0x8C shl 24) or ((red * scale).toInt() shl 16) or ((green * scale).toInt() shl 8) or (blue * scale).toInt()
}

// Hardware (GPU) bitmaps came in Android 8. Before it Bitmap.Config.HARDWARE does not exist, and touching it crashed
// Alder on Android 6 and 7, so older TVs keep pictures in ordinary memory.
internal val GPU_BITMAP: Bitmap.Config = if (android.os.Build.VERSION.SDK_INT >= 26) Bitmap.Config.HARDWARE else Bitmap.Config.ARGB_8888
internal fun Bitmap.onGpu() = android.os.Build.VERSION.SDK_INT >= 26 && config == Bitmap.Config.HARDWARE
/** This picture moved to GPU memory (Android 8+), the original recycled; older Android keeps it as it is. */
internal fun Bitmap.toGpu(): Bitmap =
    if (android.os.Build.VERSION.SDK_INT >= 26) copy(Bitmap.Config.HARDWARE, false)?.also { recycle() } ?: this else this

/**
 * A [w] x [h] copy of [src]'s pixels, or null. Decoded art is often a hardware bitmap, which can't be read: scaling
 * keeps it hardware, so the small copy is moved to software before reading. Every pixel sample goes through here.
 */
internal fun samplePixels(src: Bitmap, w: Int, h: Int): IntArray? = runCatching {
    val small = Bitmap.createScaledBitmap(src, w, h, true)
    val soft = if (small.onGpu()) small.copy(Bitmap.Config.ARGB_8888, false) else small
    IntArray(w * h).also { soft.getPixels(it, 0, w, 0, 0, w, h) }
        .also { if (small !== src) small.recycle(); if (soft !== small) soft.recycle() }
}.getOrNull()

internal fun brightLeft(pixels: IntArray, width: Int): Boolean {
    require(width > 0 && pixels.isNotEmpty() && pixels.size % width == 0)
    val left = maxOf(1, width / 2)
    val luminance = pixels.indices.filter { it % width < left }.sumOf {
        val color = pixels[it]
        (color ushr 16 and 255) * 0.2126 + (color ushr 8 and 255) * 0.7152 + (color and 255) * 0.0722
    }
    return luminance / (left * (pixels.size / width) * 255) > 0.5
}

/**
 * Back/forward swipe history shared by every screen. A screen finished by Back is remembered here so a forward swipe
 * (right margin, leftwards) can reopen it; a fresh screen — one not reopened that way — starts a new branch and drops
 * whatever was ahead. Held in memory only, so it resets when the process is killed.
 */
internal object Nav {
    const val EXTRA_FORWARD = "dev.alder.forward"
    val forward = java.util.ArrayDeque<Intent>()
}

/** What every screen shares: the signed-in account, background work, and the few view helpers the plain UI uses. */
abstract class Screen : Activity() {
    protected val main = Handler(Looper.getMainLooper())
    /** The Stremio account of the profile in use. */
    protected val authKey: String? get() = Profiles.active(this)?.authKey

    /** The Settings › Text and poster size this screen was built with; a different one rebuilds it (see onResume). */
    private var builtScale = 1f

    /**
     * Settings › Language › App language, for TVs without Android 13's per-app language page (it applies it itself),
     * and Settings › Text and poster size: the screen's density grows, so text, posters, glass and spacing all grow
     * together and keep the House Lights proportions (rows show fewer posters, each one bigger).
     */
    override fun attachBaseContext(newBase: Context) {
        val config = android.content.res.Configuration(newBase.resources.configuration)
        var changed = false
        if (android.os.Build.VERSION.SDK_INT < 33) {
            val lang = Settings.appLanguage(newBase)
            @Suppress("DEPRECATION") val locale = if (lang.isEmpty()) config.locale else java.util.Locale.forLanguageTag(lang)
            java.util.Locale.setDefault(locale) // language names and dates follow it too
            if (lang.isNotEmpty()) { config.setLocale(locale); changed = true }
        }
        builtScale = Settings.uiScale(newBase)
        val zoom = if (Handheld.isHandheld(newBase) && android.content.res.Resources.getSystem().configuration.smallestScreenWidthDp < 600) handheldZoom else 1f
        Handheld.zoom = zoom
        Handheld.layoutFor(newBase)
        // A phone or tablet fits the TV's 960 x 540 dp layouts to its own screen first (see Handheld).
        val baseDpi = if (Handheld.isHandheld(newBase)) Handheld.fittedDpi(newBase) else config.densityDpi
        if (baseDpi != config.densityDpi || builtScale != 1f || zoom != 1f) { config.densityDpi = (baseDpi * builtScale * zoom).toInt(); changed = true }
        // A phone keeps at least this text scale, so Alder reads the way it was tuned (the system font can stay at its
        // default; a larger system font is still honoured). TVs are untouched, where the type is sized for the screen.
        if (Handheld.isHandheld(newBase)) {
            val bakedFontScale = 1.3f
            if (config.fontScale < bakedFontScale) { config.fontScale = bakedFontScale; changed = true }
        }
        super.attachBaseContext(if (changed) newBase.createConfigurationContext(config) else newBase)
    }

    /** How much bigger than the fitted size a phone draws this screen (the player: its controls were too small). */
    protected open val handheldZoom: Float get() = 1f

    /** Whether a phone shows a back arrow over this screen. Home is the root, where Back leaves Alder. */
    protected open val showsBackArrow: Boolean get() = true

    /** The phone's back arrow when this screen has one; the player shows and hides it with its controls. */
    protected var backArrowView: View? = null

    /**
     * Whether a horizontal swipe in the left/right screen margin navigates Back or Forward on this screen. Off for the
     * player, where a sideways drag seeks or changes the volume, and for anything that owns its own horizontal drags.
     */
    protected open val swipeNav: Boolean get() = true

    // The margin the current gesture began in: 0 none, 1 left (Back), 2 right (Forward).
    private var swipeEdge = 0
    private var swipeX = 0f
    private var swipeY = 0f
    private var swipeActive = false
    private val handheldDevice by lazy { Handheld.isHandheld(this) }

    /** True when the arrow starts out of sight (the player). */
    protected open val arrowStartsHidden: Boolean get() = false

    /** What the arrow does. Back, unless a screen knows better. */
    protected open fun arrowBack() = pressBack()

    /** Whether a phone keeps this screen clear of the status bar, navigation bar and camera cutout. */
    protected open val padsSystemBars: Boolean get() = true

    /** The tab this screen lights in the bottom bar (home, search, library, settings), or null for no bar. Upright phones only. */
    protected open val navTab: String? get() = null

    private var navBar: BottomNav? = null

    /** Moves the bottom bar's light, when the screen's page changes without a new screen (Home's tabs). */
    protected fun selectNavTab(id: String?) { navBar?.select(id) }

    /** Opens this screen's profile menu (the avatar moved out of the top bar into the bottom bar). */
    protected open fun openProfile() {
        startActivity(Intent(this, ProfilesActivity::class.java).putExtra("pick", true))
    }

    private fun navigateTo(id: String) {
        val here = navTab ?: ""
        when (id) {
            "home", "library" -> startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("page", if (id == "library") "My Alder" else "Home"))
            "search" -> if (here != "search") { startActivity(Intent(this, SearchActivity::class.java)); if (this !is MainActivity) finish() }
            "settings" -> if (here != "settings") { startActivity(Intent(this, SettingsActivity::class.java)); if (this !is MainActivity) finish() }
            "profile" -> openProfile()
        }
    }

    /** On a phone every screen sits in [Handheld.wrap]: clear of the system bars, with a back arrow. TVs are untouched. */
    override fun setContentView(view: View) {
        if (Handheld.isTv(this)) super.setContentView(view)
        else {
            val bar = if (navTab != null && Handheld.isPhone(this)) BottomNav(this, ::navigateTo).also { it.select(navTab); navBar = it } else null
            super.setContentView(Handheld.wrap(this, view, showsBackArrow, padsSystemBars, arrowStartsHidden, bar, { backArrowView = it }) { arrowBack() })
        }
    }

    /**
     * Back, as the key press every screen below already handles (the player and its panels, the guide, the picker's
     * PIN steps). Android 16 stops sending that key to apps that target it and calls a back callback instead, and a
     * phone's back arrow has no key to send, so both come here.
     */
    internal fun pressBack() {
        val now = android.os.SystemClock.uptimeMillis()
        dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_BACK, 0))
        dispatchKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK, 0))
    }

    /**
     * A horizontal swipe that begins in the left or right screen margin navigates Back or Forward, like a browser. The
     * margins are thin and the top and bottom strips are left out (the back arrow, the tab bar, the system bars), so a
     * drag on a poster row or the scrollable description — which starts well inside the screen and mostly runs
     * vertically — is left to the content. It needs a clear sideways pull, so a wander while scrolling never navigates.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (!swipeNav || !handheldDevice) return super.dispatchTouchEvent(ev)
        val density = resources.displayMetrics.density
        val w = resources.displayMetrics.widthPixels.toFloat()
        val h = resources.displayMetrics.heightPixels.toFloat()
        val edge = 24f * density
        val topGuard = 80f * density
        val bottomGuard = 24f * density
        val slop = 16f * density
        val commit = 72f * density
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeX = ev.x
                swipeY = ev.y
                swipeActive = false
                swipeEdge = when {
                    ev.y < topGuard || ev.y > h - bottomGuard -> 0
                    ev.x <= edge -> 1
                    ev.x >= w - edge -> 2
                    else -> 0
                }
                // Let the arrow, the tab bar and the content see the down; watch for a sideways pull from the margin.
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (swipeEdge != 0) {
                    val dx = ev.x - swipeX
                    val dy = ev.y - swipeY
                    if (!swipeActive && kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) swipeActive = true
                    if (swipeActive) return true // take the gesture over so the content doesn't scroll under it
                }
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_UP -> {
                if (swipeActive && swipeEdge != 0) {
                    val dx = ev.x - swipeX
                    val forward = swipeEdge == 2
                    swipeActive = false
                    swipeEdge = 0
                    if (kotlin.math.abs(dx) >= commit && (if (forward) dx < 0 else dx > 0)) {
                        if (forward) navigateForward() else arrowBack()
                    }
                    return true
                }
                return super.dispatchTouchEvent(ev)
            }
            MotionEvent.ACTION_CANCEL -> {
                swipeActive = false
                swipeEdge = 0
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Reopens the screen last left by Back, if any. */
    private fun navigateForward() {
        val entry = Nav.forward.pollLast() ?: return
        startActivity(Intent(entry).putExtra(Nav.EXTRA_FORWARD, true))
    }

    /**
     * Whether this screen stays upright on a phone, as Netflix, Prime Video and Disney+ keep their browsing screens: the
     * TV layouts squeezed into a landscape phone make text and buttons tiny, while the upright form has its own
     * layouts and the bottom bar. Tablets and unfolded foldables (600 dp or wider) still turn. The player turns
     * sideways by itself, and the see-through source list must not ask for an orientation (Android 8.0 refuses it).
     */
    protected open val staysUprightOnPhone: Boolean get() = true

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        // Forward history: a screen reopened by a forward swipe keeps what's still ahead; any other fresh screen
        // (including the first, and a tab switch) is a new branch, so the forward list starts over.
        if (intent?.getBooleanExtra(Nav.EXTRA_FORWARD, false) == true) intent?.removeExtra(Nav.EXTRA_FORWARD)
        else Nav.forward.clear()
        if (staysUprightOnPhone && Handheld.isHandheld(this) &&
            android.content.res.Resources.getSystem().configuration.smallestScreenWidthDp < 600) {
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                android.window.OnBackInvokedCallback { pressBack() })
        }
        if (Http.saved != null) return
        // Pictures load many at a time from a few hosts: keep enough connections open to reuse (Android keeps 5).
        System.setProperty("http.maxConnections", "16")
        // Disk cache for pictures (and anything else whose server allows caching), and last time's answers.
        android.net.http.HttpResponseCache.install(java.io.File(cacheDir, "http"), 250L * 1024 * 1024)
        Http.saved = java.io.File(cacheDir, "answers")
        Http.userAgent = "Alder/${Updates.mine(this)} (Android ${android.os.Build.VERSION.RELEASE}; ${android.os.Build.MODEL})"
    }

    override fun onDestroy() {
        // Remember this screen for a forward swipe: it is being dismissed by Back (finishing), not by the app closing.
        // The player opts out (swipeNav false) — a forward swipe must not restart the film.
        if (isFinishing && swipeNav && handheldDevice) Nav.forward.addLast(Intent(intent))
        phoneEntry?.close()
        phoneEntry = null
        frostHosts.clear()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    /**
     * Downloads [release] and hands it to Android's installer. Moviefy closes to be replaced and doesn't open again by
     * itself, so the viewer is told first. Without permission to install apps, Android's page for it opens, and the
     * install goes on when the viewer comes back with it allowed; a TV without that page gets the steps instead.
     */
    protected fun installUpdate(release: Updates.Release) {
        if (!Updates.canInstall(this)) {
            pendingInstall = release
            if (!Updates.askToInstall(this)) {
                pendingInstall = null
                choose(getString(R.string.updates_allow_title), listOf(getString(R.string.action_ok)),
                    getString(R.string.updates_allow_steps)) {}
            }
            return
        }
        android.widget.Toast.makeText(this, getString(R.string.updates_downloading, release.version),
            android.widget.Toast.LENGTH_LONG).show()
        background({ Updates.install(applicationContext, release) }) { r ->
            if (r.isFailure) choose(getString(R.string.updates_download_failed), listOf(getString(R.string.action_ok)),
                getString(R.string.updates_download_failed_desc)) {}
        }
    }

    // An update waiting on the device's permission to install apps: it goes on when the viewer comes back with it allowed.
    private var pendingInstall: Updates.Release? = null

    override fun onResume() {
        super.onResume()
        // The side margin, grid columns, control heights and text boost are shared by every screen. The player is always
        // landscape, so opening it left its numbers behind: Home, held upright, then built My List with a TV's six
        // columns. Each screen puts its own back when it comes to the front.
        Handheld.zoom = if (Handheld.isHandheld(this) && android.content.res.Resources.getSystem().configuration.smallestScreenWidthDp < 600) handheldZoom else 1f
        Handheld.layoutFor(this)
        if (Settings.uiScale(this) != builtScale) return recreate() // the size changed while this screen was behind
        val release = pendingInstall ?: return
        pendingInstall = null
        if (Updates.canInstall(this)) installUpdate(release)
    }

    /** Runs [work] off the main thread and hands its result back on it, unless the screen is gone. */
    protected fun <T> background(work: () -> T, executor: Executor = pool, done: (Result<T>) -> Unit) {
        executor.execute {
            val result = runCatching(work)
            main.post { if (!isDestroyed) done(result) }
        }
    }

    // Read once for the whole app, not per screen: Inter alone is 870 KB, read twice, on the main thread.
    private val fonts get() = loadedFonts ?: Fonts(applicationContext.assets).also { loadedFonts = it }

    /** Shared House Lights typography. */
    internal fun text(value: String, sp: Float, bold: Boolean = false, color: Int = TEXT, serif: Boolean = false) =
        TextView(this).apply {
            text = value
            textSize = sp * Handheld.textBoost
            setTextColor(color)
            typeface = if (serif) fonts.serif else if (bold) fonts.semiBold else fonts.medium
            LEADING[sp]?.let { lead ->
                val want = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, lead * Handheld.textBoost, resources.displayMetrics)
                setLineSpacing(want - paint.getFontMetricsInt(null), 1f)
            }
        }

    internal fun text(words: Int, sp: Float, bold: Boolean = false, color: Int = TEXT, serif: Boolean = false) =
        text(getString(words), sp, bold, color, serif)

    protected fun caps(value: String, color: Int = TEXT_2) = text(value.uppercase(), CAPS, bold = true, color = color).apply {
        letterSpacing = 0.12f
    }

    protected fun caps(words: Int, color: Int = TEXT_2) = caps(getString(words), color)

    /** [count] in the plural form the viewer's language needs ("1 season", "5 seasons"). */
    protected fun plural(words: Int, count: Int, vararg more: Any): String =
        resources.getQuantityString(words, count, count, *more)

    protected fun column(gravity: Int, vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false // focused pills and pictures grow past their own bounds
        this.gravity = gravity
        // Wrap-content by default: a vertical LinearLayout would otherwise stretch every child to full width.
        views.forEach { addView(it, it.layoutParams ?: wrap()) }
    }

    protected fun <V : View> V.marginTop(top: Int) = apply { layoutParams = wrap().apply { topMargin = dp(top) } }

    protected fun wrap() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    internal fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private var windowShade: View? = null
    private var windowArt: ImageView? = null
    private var shadeSource: Bitmap? = null

    /** The left shade is for text over bare art; a screen that puts its text on glass can lift it off the art. */
    protected fun leftShade(on: Boolean) {
        windowShade?.enter()?.alpha(if (on) 1f else 0f)?.start()
    }

    private fun updateWindowShade() {
        val art = (windowArt?.drawable as? BitmapDrawable)?.bitmap ?: return
        if (art === shadeSource) return
        shadeSource = art
        // Sampled off the main thread: reading a hardware bitmap back from the GPU stalls it for several ms.
        background({ samplePixels(art, 16, 24)?.let { brightLeft(it, 16) } }) { r ->
            val bright = r.getOrNull() ?: return@background
            if (art !== shadeSource) return@background
            // A bright film keeps the shade dark across the whole text column, not just at the screen's edge.
            windowShade?.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                if (bright) intArrayOf(0xF70E0C0A.toInt(), 0xE00E0C0A.toInt(), 0x800E0C0A.toInt(), 0x000E0C0A)
                else intArrayOf(0xEB0E0C0A.toInt(), 0x000E0C0A, 0x000E0C0A))
        }
    }

    /** Sharp film art fills the screen; shade stays behind text and the bottom row. */
    protected fun setWindowed(content: View, backdrop: View = View(this).apply { background = mood() }) {
        windowArt = backdrop as? ImageView
        shadeSource = null
        window.setBackgroundDrawable(null) // the scene paints the whole screen
        setContentView(FrameLayout(this).apply {
            addView(backdrop, FrameLayout.LayoutParams(-1, -1))
            windowShade = View(context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xEB0E0C0A.toInt(), 0x000E0C0A, 0x000E0C0A))
            }.also { addView(it, FrameLayout.LayoutParams(-1, -1)) }
            addView(View(context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xF70E0C0A.toInt(), 0x000E0C0A, 0x000E0C0A))
            }, FrameLayout.LayoutParams(-1, -1))
            addView(View(context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x8C0E0C0A.toInt(), 0x000E0C0A, 0x000E0C0A, 0x000E0C0A, 0x000E0C0A, 0x000E0C0A, 0x000E0C0A))
            }, FrameLayout.LayoutParams(-1, -1))
            for (edge in listOf(GradientDrawable.Orientation.LEFT_RIGHT, GradientDrawable.Orientation.RIGHT_LEFT,
                GradientDrawable.Orientation.TOP_BOTTOM, GradientDrawable.Orientation.BOTTOM_TOP)) {
                addView(View(context).apply {
                    background = GradientDrawable(edge,
                        intArrayOf(0x73000000, 0x00000000, 0x00000000, 0x00000000, 0x00000000))
                }, FrameLayout.LayoutParams(-1, -1))
            }
            addView(content, FrameLayout.LayoutParams(-1, -1))
        })
        updateWindowShade()
    }

    /** A quiet tinted row on the pane (episodes, sources): no edge, no glass of its own. */
    protected fun tile(radiusDp: Int = TILE_RADIUS) = GradientDrawable().apply {
        setColor(0x14FFFFFF)
        cornerRadius = dp(radiusDp).toFloat()
    }

    /** Solid fallback until a title's art is available. */
    private fun mood() = rounded(BASE, 0)

    /** Black on white with the standard 4-module quiet zone, whole pixels per module so it stays sharp. */
    protected fun qrBitmap(text: String, maxPx: Int): Bitmap {
        val m = Qr.encode(text)
        val n = m.size + 8
        val px = maxOf(1, maxPx / n)
        val bmp = Bitmap.createBitmap(n * px, n * px, Bitmap.Config.RGB_565)
        bmp.eraseColor(TEXT)
        val canvas = Canvas(bmp)
        val paint = Paint().apply { color = BASE }
        for (r in m.indices) for (c in m.indices) if (m[r][c]) {
            canvas.drawRect(((c + 4) * px).toFloat(), ((r + 4) * px).toFloat(), ((c + 5) * px).toFloat(), ((r + 5) * px).toFloat(), paint)
        }
        return bmp
    }

    internal fun rounded(color: Int, radiusDp: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radiusDp).toFloat() }

    /** House Lights' single glass recipe; focus brightens the face (no rim: dots are the only indicator). */
    internal fun glass(radiusDp: Int, focused: Boolean = false): Drawable {
        val face = GradientDrawable().apply {
            setColor(if (focused) GLASS_FOCUSED else GLASS)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), GLASS_EDGE)
        }
        return LayerDrawable(arrayOf(face, Highlight(dp(radiusDp).toFloat())))
    }

    /** A stable reading surface over moving video, which cannot use the artwork frost. */
    protected fun videoGlass(radiusDp: Int): Drawable =
        LayerDrawable(arrayOf(rounded(VIDEO_GLASS_BASE, radiusDp), glass(radiusDp)))

    /** The glass's top highlight, like CSS `inset 0 1px 0`: a 1 dp sliver that follows the corners and thins out down
     *  their curve, rather than a flat bar that stops short of them and reads as a stray line. */
    private inner class Highlight(private val radius: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS_HIGHLIGHT }
        override fun draw(canvas: Canvas) = canvas.drawPath(highlight(RectF(bounds), radius), paint)
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Drawable API") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private fun highlight(box: RectF, radius: Float): Path {
        val r = minOf(radius, box.height() / 2, box.width() / 2) // as GradientDrawable clamps a pill's radius
        val shape = Path().apply { addRoundRect(box, r, r, Path.Direction.CW) }
        val lower = Path().apply { addRoundRect(RectF(box).apply { offset(0f, dp(1).toFloat()) }, r, r, Path.Direction.CW) }
        return shape.apply { op(lower, Path.Op.DIFFERENCE) }
    }

    protected fun pill(words: Int, icon: Int = 0): TextView = pill(getString(words), icon)

    /**
     * Compact 38 dp glass circle button for secondary title actions (+, ✓, ↺, ⓘ, trailer).
     * Focus brightens the glass face and icon without outlines or rings; [onFocus] lets the caller show a label below.
     */
    internal fun iconButton(
        symbol: String,
        description: String,
        iconRes: Int = 0,
        onFocus: (Boolean) -> Unit = {},
        action: () -> Unit,
    ): TextView = object : TextView(this) {
        private val d = resources.displayMetrics.density
        private val iconDrawable = if (iconRes != 0) getDrawable(iconRes)?.mutate() else null
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TEXT
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TEXT
            style = Paint.Style.FILL
        }
        private val glyphPath = Path()
        private val glyphBounds = Rect()

        override fun onDraw(canvas: Canvas) {
            if (iconDrawable != null) {
                val size = (18f * d).toInt()
                val left = (width - size) / 2
                val top = (height - size) / 2
                iconDrawable.setBounds(left, top, left + size, top + size)
                iconDrawable.setTint(currentTextColor)
                iconDrawable.draw(canvas)
                return
            }
            val s = text?.toString().orEmpty()
            if (s.isEmpty()) return
            val cx = width / 2f
            val cy = height / 2f
            strokePaint.color = currentTextColor
            fillPaint.color = currentTextColor
            when (s) {
                "+" -> {
                    val r = 5.5f * d
                    strokePaint.strokeWidth = 1.8f * d
                    canvas.drawLine(cx - r, cy, cx + r, cy, strokePaint)
                    canvas.drawLine(cx, cy - r, cx, cy + r, strokePaint)
                }
                "✓" -> {
                    strokePaint.strokeWidth = 1.8f * d
                    glyphPath.reset()
                    glyphPath.moveTo(cx - 5f * d, cy + 0.3f * d)
                    glyphPath.lineTo(cx - 1.5f * d, cy + 3.8f * d)
                    glyphPath.lineTo(cx + 5.2f * d, cy - 3.4f * d)
                    canvas.drawPath(glyphPath, strokePaint)
                }
                "↺" -> {
                    val r = 5.8f * d
                    strokePaint.strokeWidth = 1.6f * d
                    canvas.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -135f, 285f, false, strokePaint)
                    val ax = cx - 4.1f * d
                    val ay = cy - 4.1f * d
                    glyphPath.reset()
                    glyphPath.moveTo(ax, ay - 2.8f * d)
                    glyphPath.lineTo(ax, ay + 0.4f * d)
                    glyphPath.lineTo(ax + 3.2f * d, ay + 0.4f * d)
                    canvas.drawPath(glyphPath, strokePaint)
                }
                "ⓘ" -> {
                    val r = 6.8f * d
                    strokePaint.strokeWidth = 1.5f * d
                    canvas.drawCircle(cx, cy, r, strokePaint)
                    strokePaint.strokeWidth = 1.6f * d
                    canvas.drawLine(cx, cy - 0.5f * d, cx, cy + 3.6f * d, strokePaint)
                    canvas.drawCircle(cx, cy - 3.2f * d, 0.95f * d, fillPaint)
                }
                else -> {
                    paint.color = currentTextColor
                    paint.getTextBounds(s, 0, s.length, glyphBounds)
                    canvas.drawText(s, cx - glyphBounds.exactCenterX(), cy - glyphBounds.exactCenterY(), paint)
                }
            }
        }
    }.apply {
        text = symbol
        textSize = 18f
        setTextColor(TEXT_2)
        gravity = Gravity.CENTER
        includeFontPadding = false
        contentDescription = description
        isFocusable = true
        pressable()
        background = glass(ICON_BUTTON_H / 2)
        setOnFocusChangeListener { v, has ->
            v.background = glass(ICON_BUTTON_H / 2, has)
            setTextColor(if (has) TEXT else TEXT_2)
            v.grow(has, CHIP_GROW).start()
            onFocus(has)
        }
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(dp(ICON_BUTTON_H), dp(ICON_BUTTON_H))
    }

    /** The warm-white primary action; focus lifts and grows it with a centered tungsten glow. */
    protected fun pill(label: String, icon: Int = 0): TextView = text(label, SMALL, bold = true).apply {
        isFocusable = true
        pressable()
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(BUTTON_H)
        setPadding(dp(if (icon != 0) 14 else 16), 0, dp(16), 0)
        compoundDrawablePadding = dp(6)
        if (icon != 0) setCompoundDrawablesRelative(getDrawable(icon)?.mutate()?.apply { setBounds(0, 0, dp(16), dp(16)) }, null, null, null)
        fun style(focused: Boolean) {
            val r = dp(BUTTON_H / 2).toFloat()
            background = object : Drawable() {
                private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TEXT }
                private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = dp(1).toFloat()
                    color = TUNGSTEN
                }
                override fun draw(canvas: Canvas) {
                    val box = RectF(bounds)
                    canvas.drawRoundRect(box, r, r, face)
                    if (focused) canvas.drawRoundRect(box, r, r, rim)
                }
                override fun setAlpha(alpha: Int) {
                    face.alpha = alpha
                    rim.alpha = alpha
                }
                override fun setColorFilter(colorFilter: ColorFilter?) {
                    face.colorFilter = colorFilter
                    rim.colorFilter = colorFilter
                }
                @Deprecated("Drawable API") override fun getOpacity() = PixelFormat.TRANSLUCENT
            }
            setTextColor(BASE)
            compoundDrawablesRelative[0]?.setTint(BASE)
            elevation = 0f
        }
        style(false)
        setOnFocusChangeListener { v, has ->
            style(has)
            v.grow(has, CHIP_GROW).start()
        }
    }

    /**
     * Focus growth for every control: scales by [by] and first lets its layout parents draw it past their bounds, so a
     * plain container can't cut the grown edge, rim and glow flat. It stops at the first scrolling view and leaves that
     * one alone: a scroller's clip is what hides rows and cards that have scrolled out, and unclipping it let Home's
     * rows slide over the title. Rows give their cards room to grow with their own padding.
     */
    protected fun View.grow(on: Boolean, by: Float = CARD_GROW): android.view.ViewPropertyAnimator {
        if (on) generateSequence(parent as? android.view.ViewGroup) { it.parent as? android.view.ViewGroup }
            .takeWhile { it !is android.widget.ScrollView && it !is android.widget.HorizontalScrollView && it !is android.widget.AbsListView }
            .forEach { it.clipChildren = false; it.clipToPadding = false }
        return animate().scaleX(if (on) by else 1f).scaleY(if (on) by else 1f).setDuration(FOCUS_MS)
            .setInterpolator(EASE_OUT)
    }

    /** Something arrives (a panel, an overlay, a line of text): [ENTER_MS], easing out. Chain the target values. */
    internal fun View.enter(ms: Long = ENTER_MS): android.view.ViewPropertyAnimator =
        animate().setDuration(ms).setInterpolator(EASE_OUT)

    /** Something leaves: [QUICK_MS], easing in, so it gets out of the way faster than it came. */
    protected fun View.exit(ms: Long = QUICK_MS): android.view.ViewPropertyAnimator =
        animate().setDuration(ms).setInterpolator(EASE_IN)

    /** A wrong PIN: a short side-to-side shake. */
    protected fun View.shake() {
        val d = dp(16).toFloat()
        animate().translationX(d).setDuration(FOCUS_MS / 3).setInterpolator(EASE_OUT).withEndAction {
            animate().translationX(-d).setDuration(FOCUS_MS / 2).withEndAction {
                animate().translationX(0f).setDuration(FOCUS_MS / 3).start()
            }.start()
        }.start()
    }

    protected fun chip(words: Int, selected: Boolean = false) = chip(getString(words), selected)

    /** A persistent choice: its dot remains after remote focus moves. */
    protected fun chip(label: String, selected: Boolean = false) = text(label, SMALL).apply {
        select(label, selected)
        isFocusable = true
        pressable()
        gravity = Gravity.CENTER
        minHeight = dp(CHIP_H)
        setPadding(dp(16), 0, dp(16), 0)
        background = glass(CHIP_H / 2)
        setOnFocusChangeListener { v, has -> v.background = glass(CHIP_H / 2, has); v.grow(has, CHIP_GROW).start() }
    }

    /** A chip that opens a list ([choose]): full-strength words, a chevron centred after them, solid glass. */
    protected fun dropdown(label: String) = chip(label).apply {
        setTextColor(TEXT)
        setCompoundDrawablesRelative(null, null, getDrawable(R.drawable.ic_chevron_down)?.mutate()?.apply {
            setTint(TEXT_2); setBounds(0, 0, dp(14), dp(14))
        }, null)
        compoundDrawablePadding = dp(4)
        setPadding(dp(16), 0, dp(12), 0)
    }

    /** Solid smoked glass over posters; focus lights the face without an outline. */
    protected fun listChipBackground(focused: Boolean) = GradientDrawable().apply {
        cornerRadius = dp(CHIP_H / 2).toFloat()
        setColor(if (focused) CHIP_FOCUSED else CHIP_REST)
    }

    /** A [chip]'s open state: the tungsten dot and full-strength words. */
    protected fun TextView.select(label: String, selected: Boolean) {
        isSelected = selected
        setTextColor(if (selected) TEXT else TEXT_2)
        text = if (!selected) label else android.text.SpannableString("•  $label").apply {
            setSpan(android.text.style.ForegroundColorSpan(TUNGSTEN), 0, 1, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    protected fun caption(value: String, keepPrevious: Boolean = true, shade: Float = 0f) = text(value, SMALL).apply {
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = glassOver(this, 16, shade = shade, keepPrevious = keepPrevious)
    }

    /** "[OK] Play / pause": the key in a small box, then what it does. */
    protected fun keyHint(key: String, does: String) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(text(key, 9f, bold = true, color = BASE).apply {
            background = rounded(TEXT_2, 3)
            includeFontPadding = false
            setPadding(dp(4), dp(1), dp(4), dp(1))
        })
        addView(text(does, SMALL, color = TEXT_2).onArt(), LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
    }

    /** A quiet outlined tag beside a row's name ("Built-in", "ElfHosted", "THIS PROFILE"). */
    protected fun tag(label: String, color: Int = TEXT_3) = text(label, SMALL, color = color).apply {
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(dp(5), dp(2), dp(5), dp(2))
        background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setStroke(dp(1), GLASS_EDGE) }
    }

    /** A hairline under a list row. */
    protected fun divider() = View(this).apply { setBackgroundColor(GLASS_EDGE) }

    /** Alder's mark beside the serif "Alder": top left of the picker and sign-in, and Settings › About. */
    protected fun brand(size: Float = WORDMARK) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        val mark = (size * 1.3f).toInt() // the mark's art fills about two thirds of its square
        val name = Branding.name(context)
        addView(ImageView(context).apply { setImageResource(R.drawable.ic_alder_mark) }, LinearLayout.LayoutParams(dp(mark), dp(mark)))
        addView(text(name, size, serif = true).onArt(), wrap().apply { marginStart = dp(4) })
    }

    /** The source's tag beside a rating ("IMDb", "Letterboxd"), as tall as the letters. */
    protected fun ratingTag(source: String = "IMDb", sp: Float = SMALL) = text(source, sp, bold = true, color = TUNGSTEN).apply {
        background = GradientDrawable().apply {
            cornerRadius = dp(3).toFloat()
            setColor(GLASS)
            setStroke(dp(1), TUNGSTEN_RIM)
        }
        includeFontPadding = false
        setLineSpacing(0f, 1f)
        setPadding(dp(4), dp(1), dp(4), dp(1))
    }

    /** [ratings] as tag and number pairs, "IMDb 7.9  Letterboxd 3.9", into [row] after what it already holds. */
    protected fun addRatings(row: LinearLayout, ratings: List<Pair<String, String>>, tagSp: Float = SMALL, firstGap: Int = 10) =
        ratings.forEachIndexed { i, (source, value) ->
            row.addView(ratingTag(source, tagSp), wrap().apply { marginStart = dp(if (i == 0) firstGap else 10) })
            row.addView(text(value, SMALL, color = TEXT_2).onArt(), wrap().apply { marginStart = dp(6) })
        }

    /** One line of typing (an addon address, an API key) on glass; OK on the keyboard or the button hands it over, trimmed. */
    protected fun askText(title: Int, action: Int, hint: String? = null, initial: String = "", done: (String) -> Unit) {
        val dialog = android.app.Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE) }
        val field = android.widget.EditText(this).apply {
            this.hint = hint
            setHintTextColor(TEXT_3)
            setTextColor(TEXT)
            textSize = BODY
            setSingleLine()
            setText(initial)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI // no full-screen keyboard when held sideways
            background = glass(8)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        fun finish() { val typed = field.text.toString().trim(); dialog.dismiss(); done(typed) }
        dialog.setContentView(column(Gravity.START).apply {
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = glassOver(this, 14)
            addView(text(title, BODY, bold = true))
            addView(field, LinearLayout.LayoutParams(-1, dp(38)).apply { topMargin = dp(14) })
            addView(LinearLayout(context).apply {
                gravity = Gravity.END
                addView(chip(R.string.action_cancel).apply { setOnClickListener { dialog.dismiss() } })
                addView(pill(action).apply { setOnClickListener { finish() } },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        })
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0)); setLayout(minOf(dp(400), resources.displayMetrics.widthPixels - dp(2 * 16)), -2); setDimAmount(0.6f)
            if (Handheld.isHandheld(this@Screen)) setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
        }
        field.setOnEditorActionListener { _, _, _ -> finish(); true }
        field.requestFocus()
    }

    private var phoneEntry: PhoneEntry? = null

    /**
     * Text too long for a remote (an API key), sent from a phone: a QR opens a one-box page served by the TV itself on
     * the home network (PhoneEntry). "Type it instead" falls back to [askText], as does a TV with no network address.
     */
    protected fun askOnPhone(title: Int, initial: String = "", done: (String) -> Unit) {
        // On a phone this device is the phone: type the key here (paste works), no QR round trip.
        if (Handheld.isHandheld(this)) return askText(title, R.string.action_ok, initial = initial, done = done)
        val dialog = android.app.Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE) }
        val entry = runCatching {
            PhoneEntry({ saved ->
                phoneEntryPage(getString(title), getString(R.string.phone_page_label), getString(R.string.phone_page_send),
                    if (saved) getString(R.string.phone_page_saved) else null)
            }) { typed -> main.post { if (dialog.isShowing) dialog.dismiss(); done(typed) } }
        }.getOrNull()
        val url = entry?.url ?: run { entry?.close(); return askText(title, R.string.action_ok, initial = initial, done = done) }
        phoneEntry?.close()
        phoneEntry = entry
        val back = currentFocus // the row that opened it, so the remote stays there when the phone sends the text
        dialog.setOnDismissListener {
            if (phoneEntry === entry) phoneEntry = null
            entry.close()
            back?.requestFocus()
        }
        val typeInstead = pill(R.string.phone_entry_type).apply {
            setOnClickListener { dialog.dismiss(); askText(title, R.string.action_ok, initial = initial, done = done) }
        }
        dialog.setContentView(column(Gravity.CENTER,
            text(title, BODY, bold = true),
            text(R.string.phone_entry_scan, SMALL, color = TEXT_2).apply { gravity = Gravity.CENTER }.marginTop(8),
            ImageView(this).apply {
                setImageBitmap(qrBitmap(url, dp(180)))
                background = rounded(TEXT, 12)
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }.marginTop(16),
            text(url, SMALL, color = TEXT_3).marginTop(10),
            LinearLayout(this).apply {
                gravity = Gravity.CENTER
                addView(chip(R.string.action_cancel).apply { setOnClickListener { dialog.dismiss() } })
                addView(typeInstead, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
            }.marginTop(16),
        ).apply {
            setPadding(dp(24), dp(22), dp(24), dp(20))
            background = glassOver(this, 14)
        })
        dialog.show()
        dialog.window?.apply { setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0)); setLayout(minOf(dp(420), resources.displayMetrics.widthPixels - dp(2 * 16)), -2); setDimAmount(0.6f) }
        typeInstead.requestFocus()
    }

    /**
     * Sends the saved crash (Crashes.send) and says whether it went. Home asks after a crash; Settings › About offers it
     * until it is sent. Off the main thread: the worker files a GitHub issue, which takes a second or two.
     */
    protected fun sendReport(done: () -> Unit = {}) = background({ Crashes.send(applicationContext) }) { result ->
        if (isFinishing) return@background
        choose(getString(if (result.isSuccess) R.string.report_sent_title else R.string.report_failed_title),
            listOf(getString(R.string.action_ok)),
            getString(if (result.isSuccess) R.string.report_sent_desc else R.string.report_failed_desc)) {}
        done()
    }

    /** Null animates loading; for countdowns set progress to fraction × max as time changes. */
    protected fun ring(fraction: Float? = null): ProgressBar = object : ProgressBar(this, null,
        // A countdown needs a style that keeps its progress; the default one is indeterminate-only and reads 0.
        if (fraction == null) android.R.attr.progressBarStyle else android.R.attr.progressBarStyleHorizontal) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            if (fraction == null) return super.onDraw(canvas)
            val inset = stroke.strokeWidth / 2
            val bounds = RectF(inset, inset, width - inset, height - inset)
            stroke.color = PROGRESS_TRACK
            canvas.drawArc(bounds, 0f, 360f, false, stroke)
            stroke.color = TUNGSTEN
            canvas.drawArc(bounds, -90f, progress.toFloat() / max * 360f, false, stroke)
        }
    }.apply {
        require(fraction == null || (fraction.isFinite() && fraction in 0f..1f))
        isIndeterminate = fraction == null
        indeterminateTintList = android.content.res.ColorStateList.valueOf(TUNGSTEN)
        max = 1000
        if (fraction != null) progress = (fraction * max).toInt()
    }

    /** On-screen progress overlay: dark veil with a tungsten ring and status message in the center. */
    protected fun loadingOverlay(statusText: String = getString(R.string.finding_sources)): Pair<FrameLayout, TextView> {
        val label = text(statusText, BODY, color = TEXT_2).onArt()
        val veil = FrameLayout(this).apply {
            visibility = View.GONE
            isFocusable = true
            isClickable = true
            addView(View(context).apply { setBackgroundColor(0x800E0C0A.toInt()) }, FrameLayout.LayoutParams(-1, -1))
            val center = column(Gravity.CENTER_HORIZONTAL).apply {
                addView(ring(), LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(label, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(12) })
            }
            addView(center, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        return veil to label
    }

    /**
     * Touch feedback for a phone: the view shrinks a little (and dims, unless [dim] is false) while a finger is on it,
     * then returns to the size and alpha it had. The listener answers false, so taps and long presses still work.
     */
    internal fun View.pressable(dim: Boolean = true) {
        if (!Handheld.isHandheld(context)) return
        var restAlpha = 1f
        var restScale = 1f
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    restAlpha = v.alpha; restScale = v.scaleX
                    v.animate().scaleX(restScale * 0.96f).scaleY(restScale * 0.96f).alpha(if (dim) restAlpha * 0.75f else restAlpha)
                        .setDuration(FOCUS_MS / 2).start()
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                    v.animate().scaleX(restScale).scaleY(restScale).alpha(restAlpha).setDuration(FOCUS_MS).start()
            }
            false
        }
    }

    /** One list-row focus treatment across settings, episodes, sources and menus. */
    protected fun View.rowFocus(radiusDp: Int = 8, rest: () -> android.graphics.drawable.Drawable? = { null }, also: (Boolean) -> Unit = {}) {
        pressable()
        isFocusable = true
        background = rest()
        setOnFocusChangeListener { v, has ->
            v.background = if (has) GradientDrawable().apply {
                setColor(ROW_FOCUSED)
                cornerRadius = dp(radiusDp).toFloat()
            } else rest()
            also(has)
        }
    }

    /** Focus lifts and subtly scales the card above its neighbours with no outline or heavy shadow. */
    internal fun View.lift(on: Boolean, scale: Float = CARD_GROW, shadow: Boolean = true) {
        foreground = null
        if (android.os.Build.VERSION.SDK_INT >= 28 && !shadow) outlineSpotShadowColor = Color.TRANSPARENT
        grow(on, scale)
            .translationZ(if (on) (if (shadow) dp(CARD_LIFT).toFloat() else 1f) else 0f).start()
    }

    /** The screen's art, behind its glass: what [glassOver] frosts. Screens with art behind them name it. */
    protected open val backdrop: ImageView? get() = null

    private class FrostHost(val view: View, var attached: Boolean = view.isAttachedToWindow)
    private var frostSource: Bitmap? = null
    private var frostFor: Bitmap? = null
    private var frostBitmap: Bitmap? = null
    private val frostHosts = mutableListOf<FrostHost>()

    /**
     * Frosted glass, as the episode list draws it: the art behind, blurred, seen through a rounded pane under the
     * glass tint. A background for [host] (pills, the top bar, panels); without a [backdrop] it's the plain tint.
     */
    /** [shade]: how much of the screen's own shade lies over the art there (0..1), so glass over a shaded part of the art
     *  is as dark as the art around it instead of a milky patch of the unshaded picture. */
    protected fun glassOver(host: View, radiusDp: Int, shade: Float = 0f, keepPrevious: Boolean = true): Drawable {
        // No art to frost (Settings): the glass sits on the base colour, so a dialog doesn't show the rows under it.
        val behind = backdrop ?: return LayerDrawable(arrayOf(rounded(BASE, radiusDp), glass(radiusDp)))
        frostHosts.removeAll { it.attached && !it.view.isAttachedToWindow }
        if (frostHosts.none { it.view === host }) {
            val entry = FrostHost(host)
            frostHosts += entry
            host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    entry.attached = true
                    if (frostHosts.none { it === entry }) frostHosts += entry
                }

                override fun onViewDetachedFromWindow(v: View) {
                    frostHosts.remove(entry)
                }
            })
        }
        return Frost(host, behind, dp(radiusDp).toFloat(), shade, keepPrevious)
    }

    /** The art behind changed: glass redraws with the new picture once it's blurred. */
    protected fun refrost() {
        frostHosts.removeAll { it.attached && !it.view.isAttachedToWindow }
        frostHosts.toList().forEach { if (it.view.isAttachedToWindow) it.view.invalidate() }
        updateWindowShade()
    }

    /** The art blurred once per picture ([Images.frost]); the last one stays up while the next is made. */
    private fun frosted(d: Drawable?, keepPrevious: Boolean): Bitmap? {
        val src = (d as? BitmapDrawable)?.bitmap ?: return frostBitmap.takeIf { keepPrevious }
        if (src !== frostSource) {
            frostSource = src
            background({ Images.frost(src, FROST_W) }) { r ->
                if (frostSource === src) {
                    frostBitmap = r.getOrNull()
                    frostFor = src
                    refrost()
                }
            }
        }
        return frostBitmap.takeIf { keepPrevious || frostFor === src }
    }

    private inner class Frost(private val host: View, private val behind: ImageView, private val radius: Float,
                              private val shade: Float, private val keepPrevious: Boolean) : Drawable() {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val tint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS_EDGE; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
        private val shine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS_HIGHLIGHT }
        private val path = Path()
        private val at = IntArray(2)
        private val art = IntArray(2)

        override fun draw(canvas: Canvas) {
            path.reset()
            path.addRoundRect(RectF(bounds), radius, radius, Path.Direction.CW)
            val d = behind.drawable
            frosted(d, keepPrevious)?.let { f ->
                canvas.save()
                canvas.clipPath(path)
                // The blurred art lines up with the sharp art behind: where the host sits on screen, through the same crop.
                // On screen, not in the window: a menu's glass lives in a dialog's window over the screen's art.
                host.getLocationOnScreen(at)
                behind.getLocationOnScreen(art)
                canvas.translate((art[0] - at[0]).toFloat(), (art[1] - at[1]).toFloat())
                canvas.concat(behind.imageMatrix)
                // As bright as the sharp art around it: a dimmed backdrop (Settings') dims its frosted copy too.
                if (behind.alpha < 1f) canvas.drawColor(BASE)
                paint.alpha = (behind.alpha * 255).toInt()
                canvas.drawBitmap(f, null, Rect(0, 0, d?.intrinsicWidth ?: f.width, d?.intrinsicHeight ?: f.height), paint)
                if (shade > 0f) canvas.drawColor(Color.argb((shade * 255).toInt(), 14, 12, 10))
                canvas.restore()
            }
            canvas.drawPath(path, tint)
            canvas.drawPath(path, edge)
            canvas.drawPath(highlight(RectF(bounds), radius), shine)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Drawable API") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** A thin rounded watched-so-far bar over a dark track. */
    internal fun progressBar(progress: Float, color: Int = TUNGSTEN) = LinearLayout(this).apply {
        val p = progress.coerceIn(0f, 1f)
        background = rounded(PROGRESS_TRACK, 2)
        outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        clipToOutline = true
        addView(View(context).apply { background = rounded(color, 2) }, LinearLayout.LayoutParams(0, -1, p))
        addView(View(context), LinearLayout.LayoutParams(0, -1, 1f - p))
    }

    protected fun timeLeft(duration: Long, position: Long): String? {
        if (position <= 0 || duration <= position) return null
        val minutes = (duration - position) / 60_000
        return when {
            minutes == 0L -> getString(R.string.time_left_under_minute)
            minutes >= 60 -> getString(R.string.time_left_hours, minutes / 60, minutes % 60)
            else -> getString(R.string.time_left_minutes, minutes)
        }
    }

    protected fun isInside(v: View, parent: View): Boolean = generateSequence(v) { it.parent as? View }.any { it === parent }

    /**
     * A round 44 dp close button for a sheet or panel on a phone (touch only: a remote already has Back, so it takes
     * no focus). [onClose] is what Back would do there.
     */
    protected fun closeButton(onClose: () -> Unit): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.ic_close)
        setColorFilter(TEXT_2)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(12), dp(12), dp(12), dp(12))
        isFocusable = false
        contentDescription = getString(R.string.action_cancel)
        setOnClickListener { onClose() }
    }

    /** [card] with a [closeButton] over its top corner on a phone; a TV gets [card] unchanged. */
    protected fun withClose(card: View, onClose: () -> Unit): View {
        if (!Handheld.isHandheld(this)) return card
        card.setPaddingRelative(card.paddingStart, card.paddingTop, card.paddingEnd + dp(30), card.paddingBottom)
        return FrameLayout(this).apply {
            addView(card, FrameLayout.LayoutParams(-1, -2))
            addView(closeButton(onClose), FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.END))
        }
    }

    /** A small text link that opens [url] in a browser or mail app (a paywall's terms, privacy or support). */
    protected fun linkText(label: String, url: String): TextView = text(label, SMALL, color = TUNGSTEN).onArt().apply {
        isFocusable = true
        setOnClickListener { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } }
    }

    /** A tappable legal label that opens [onTap] (e.g. the scrollable terms/privacy modal) instead of a browser. */
    protected fun clickableText(label: String, onTap: () -> Unit): TextView = text(label, SMALL, color = TUNGSTEN).onArt().apply {
        isFocusable = true
        paint.isUnderlineText = true
        setOnClickListener { onTap() }
    }

    /** A small underlined link (e.g. "Terms" / "Privacy") that runs [onTap]; kept separate so each opens its own thing. */
    protected fun legalLink(label: String, color: Int = TUNGSTEN, onTap: () -> Unit): TextView =
        text(label, SMALL, color = color).apply {
            isFocusable = true
            paint.isUnderlineText = true
            setOnClickListener { onTap() }
        }

    /**
     * The paywall: an account without an active subscription sees the plans and a "Pay on web" link instead of the
     * film. Closing it leaves the player (there is nothing to play); paying opens the address in a browser, where the
     * payment is linked to this same account.
     */
    protected fun upgradeDialog(status: Stremio.BillingStatus) {
        // Count this toward the upgrade funnel (how many saw the paywall, and what share later converted).
        authKey?.let { key -> background({ Stremio.reportActivity(key, 0, "", "", "", false, false, null, null, event = "upgrade_shown") }) {} }
        val dialog = android.app.Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE) }
        val head = LinearLayout(this).apply { gravity = Gravity.TOP }
        head.addView(column(Gravity.START,
            text(R.string.upgrade_title, BODY, bold = true),
            text(R.string.upgrade_message, SMALL, color = TEXT_2).marginTop(6)), LinearLayout.LayoutParams(0, -2, 1f))
        if (Handheld.isHandheld(this)) head.addView(closeButton { dialog.dismiss(); finish() }, LinearLayout.LayoutParams(dp(44), dp(44)))

        val actions = LinearLayout(this).apply { gravity = Gravity.END }
        if (status.webUrl != null)
            actions.addView(pill(R.string.upgrade_pay_web).apply {
                setOnClickListener {
                    val key = authKey ?: return@setOnClickListener
                    isEnabled = false
                    // Ask the server for a checkout session (linked to this account) and open it; the auth key never
                    // enters the browser URL. With payments not set up yet, say so instead of opening a dead page.
                    background({ runCatching { Stremio.billingCheckout(key, status.plans.firstOrNull()?.id) }.getOrNull() }) { r ->
                        if (isFinishing || isDestroyed) return@background
                        isEnabled = true
                        val url = r.getOrNull()
                        if (url != null) runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                        else choose(getString(R.string.upgrade_unavailable), listOf(getString(R.string.action_ok))) {}
                    }
                }
            })
        else
            actions.addView(pill(R.string.action_ok).apply { setOnClickListener { dialog.dismiss(); finish() } })

        val content = column(Gravity.START).apply {
            setPadding(dp(24), dp(22), dp(24), dp(20))
            background = glassOver(this, 16, shade = FROST_DENSE)
            addView(head, LinearLayout.LayoutParams(-1, -2))
            // Operator's tagline, right under the paywall heading (only when they set one).
            Branding.tagline(this@Screen).takeIf { it.isNotBlank() }?.let {
                addView(text(it, SMALL, color = TEXT_2).marginTop(6), LinearLayout.LayoutParams(-1, -2))
            }
            status.plans.forEach { plan ->
                val row = LinearLayout(this@Screen).apply { gravity = Gravity.CENTER_VERTICAL }
                row.addView(text(plan.name, BODY, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
                if (plan.priceLabel.isNotBlank()) row.addView(text(plan.priceLabel, SMALL, color = TEXT_2), wrap())
                addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            }
            addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
            // Operator's terms and privacy: tap to read the full text in a scrollable modal (server-set), not a browser.
            val linkViews = mutableListOf<View>()
            if (Branding.termsText(this@Screen) != null || Branding.privacyText(this@Screen) != null) {
                linkViews += clickableText(getString(R.string.upgrade_terms)) {
                    legalModal(getString(R.string.legal_title), R.string.legal_terms_heading,
                        Branding.termsText(this@Screen), Branding.termsUrl(this@Screen))
                }
                linkViews += clickableText(getString(R.string.upgrade_privacy)) {
                    legalModal(getString(R.string.legal_title), R.string.legal_privacy_heading,
                        Branding.privacyText(this@Screen), Branding.privacyUrl(this@Screen))
                }
            } else {
                Branding.termsUrl(this@Screen)?.let { linkViews += linkText(getString(R.string.upgrade_terms), it) }
                Branding.privacyUrl(this@Screen)?.let { linkViews += linkText(getString(R.string.upgrade_privacy), it) }
            }
            if (linkViews.isNotEmpty()) {
                val links = LinearLayout(this@Screen).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    linkViews.forEachIndexed { i, v ->
                        if (i > 0) addView(text("  ·  ", SMALL, color = TEXT_3))
                        addView(v)
                    }
                }
                addView(links, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
            }
            // Operator's support email for blocked viewers: tap to write to it.
            Branding.supportEmail(this@Screen).takeIf { it.isNotBlank() }?.let { email ->
                addView(linkText(email, "mailto:$email"), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
            }
        }
        dialog.setContentView(content)
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener { finish() } // Back on a remote closes the player too
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            setLayout(minOf(dp(420), resources.displayMetrics.widthPixels - dp(2 * 16)), -2)
            setDimAmount(0.7f)
        }
        dialog.show()
        (actions.getChildAt(0) as? View)?.requestFocus()
    }

    /**
     * A scrollable dialog with ONE of the operator's documents (Terms of Service or Privacy Policy), server-set
     * on every device: TV, phone, tablet. Shows the full text when the operator set it, otherwise a short
     * link to the operator's URL. Dismissing keeps the caller's state.
     */
    protected fun legalModal(title: String, headingRes: Int, document: String?, url: String?) {
        val body = mutableListOf<View>()
        if (!document.isNullOrBlank()) {
            body += text(headingRes, SMALL, bold = true, color = TEXT_2)
            body += text(document, SMALL, color = TEXT_2)
        } else {
            val link = url?.takeIf { it.isNotBlank() }
            if (link != null) body += linkText(getString(headingRes), link)
            else body += text(getString(R.string.legal_unavailable), SMALL, color = TEXT_2)
        }
        val dialog = android.app.Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE) }
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        val content = column(Gravity.START).apply {
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = glassOver(this, 14)
            addView(text(title, BODY, bold = true))
            // Scrolling host so long legal text is reachable on every screen size and device.
            val scroll = android.widget.ScrollView(this@Screen).apply {
                layoutParams = LinearLayout.LayoutParams(-1, dp(420))
                addView(column(Gravity.START).apply {
                    body.forEach { addView(it) }
                    addView(pill(R.string.action_close).apply { setOnClickListener { dialog.dismiss() } }.marginTop(18))
                })
            }
            addView(scroll)
        }
        dialog.setContentView(content)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            setLayout(minOf(dp(480), resources.displayMetrics.widthPixels - dp(2 * 16)), -2)
            setDimAmount(0.75f)
        }
        dialog.show()
    }

    /**
     * A short list to pick from (a menu, a genre, a yes or no), on glass with tungsten focus, in
     * place of Android's grey dialog. [checked] gets a tick (the choice in use); the remote starts on [focus].
     */
    protected fun choose(title: String, items: List<String>, message: String? = null, checked: Int = -1,
                         focus: Int = maxOf(checked, 0), widthDp: Int = if (items.size > 8) 300 else 340,
                         pick: (Int) -> Unit) {
        val dialog = android.app.Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE) }
        dialog.setCancelable(true)
        dialog.setCanceledOnTouchOutside(true)
        renderChoose(dialog, title, items, message, checked, focus, widthDp, pick = pick)
        dialog.show()
    }

    /**
     * Builds a choose-style list into an existing [dialog] — used by [choose] and by a screen that keeps one dialog open
     * and swaps its content, so a modal can stay up through interactions instead of closing and reopening. When
     * [dismissOnPick] is false the dialog stays open after a row is tapped (the caller re-renders); [onClose] overrides
     * the top close button's action (defaults to dismissing the dialog).
     */
    protected fun renderChoose(dialog: android.app.Dialog, title: String, items: List<String>, message: String? = null,
                               checked: Int = -1, focus: Int = maxOf(checked, 0),
                               widthDp: Int = if (items.size > 8) 300 else 340, dismissOnPick: Boolean = true,
                               onClose: (() -> Unit)? = null, pick: (Int) -> Unit) {
        val list = column(Gravity.START).apply { setPadding(dp(12), dp(14), dp(12), dp(14)) }
        val words = column(Gravity.START, text(title, BODY, bold = true)).apply { setPadding(dp(16), 0, dp(16), dp(10)) }
        message?.let { words.addView(text(it, SMALL, color = TEXT_2).marginTop(6)) }
        // A phone has no Back key: a list of choices gets a close button (an OK-only message already has its button).
        val head = LinearLayout(this).apply { gravity = Gravity.TOP }
        head.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
        if (Handheld.isHandheld(this) && items.size > 1) head.addView(closeButton { onClose?.invoke() ?: dialog.dismiss() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        list.addView(head, LinearLayout.LayoutParams(-1, -2))
        val rows = items.mapIndexed { i, label ->
            text(label, BODY).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(10), dp(16), dp(10))
                if (i == checked) {
                    setTextColor(TUNGSTEN)
                    setCompoundDrawablesRelative(null, null, getDrawable(R.drawable.ic_check)?.mutate()?.apply {
                        setTint(TUNGSTEN); setBounds(0, 0, dp(16), dp(16))
                    }, null)
                }
                rowFocus()
                setOnClickListener { if (dismissOnPick) dialog.dismiss(); pick(i) }
                list.addView(this, LinearLayout.LayoutParams(-1, -2))
            }
        }
        // A long list (services, genres) stops short of the screen's edges and scrolls; the fading edge is also the
        // space ScrollView keeps past the focused row, so the next row always shows.
        val maxHeight = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        dialog.setContentView(object : android.widget.ScrollView(this) {
            override fun onMeasure(w: Int, h: Int) =
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST))
        }.apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(44))
            background = glassOver(this, 16, shade = FROST_READING)
            addView(list)
        })
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0))
            setLayout(minOf(dp(widthDp), resources.displayMetrics.widthPixels - dp(2 * 16)), -2) // a long list of names needs less width
            setDimAmount(0.6f)
        }
        // Focus once the row is attached: the dialog may be shown just after this (a fresh choose) or already be up
        // (a persistent dialog swapping content), so deferring covers both.
        rows.getOrNull(focus)?.let { row -> row.post { if (dialog.isShowing) row.requestFocus() } }
    }

    /** Highlights come from CHANGELOG.md; the full release notes remain one remote action away. */
    protected fun whatsNew(version: String = Updates.mine(this), quiet: Boolean = false) {
        val changelog = runCatching { assets.open("CHANGELOG.md").bufferedReader().use { it.readText() } }.getOrDefault("")
        val debug = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val preview = if (debug) changesFor(changelog, "Unreleased") else emptyList()
        val changes = preview.ifEmpty { changesFor(changelog, version) }.ifEmpty { changesFor(changelog, "Unreleased") }
        if (changes.isEmpty()) {
            if (!quiet) choose(getString(R.string.whats_new), listOf(getString(R.string.action_ok)),
                getString(R.string.whats_new_no_notes, version)) {}
            return
        }

        val dialog = android.app.Dialog(this).apply { requestWindowFeature(android.view.Window.FEATURE_NO_TITLE) }
        val highlights = showcaseHighlights(changes)
        val highlightsName = getString(R.string.whats_new_highlights_short)
        val metrics = resources.displayMetrics

        fun panel(radius: Int, first: Int, last: Int, edge: Int) =
            GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(first, last)).apply {
                cornerRadius = dp(radius).toFloat()
                setStroke(dp(1), edge)
            }

        val root = column(Gravity.START).apply {
            setPadding(dp(44), dp(24), dp(44), dp(27))
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(brand(WORDMARK))
            addView(View(context).apply { setBackgroundColor(0x50DFB886) }, LinearLayout.LayoutParams(dp(1), dp(25)).apply {
                marginStart = dp(12)
                marginEnd = dp(14)
            })
            addView(text(R.string.whats_new, BODY, bold = true))
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            val label = if (preview.isNotEmpty()) getString(R.string.whats_new_preview)
                else getString(R.string.whats_new_version, version)
            addView(text(label, SMALL, color = TUNGSTEN))
        }
        root.addView(header, LinearLayout.LayoutParams(-1, dp(34)))
        root.addView(View(this).apply { setBackgroundColor(0x40DFB886) }, LinearLayout.LayoutParams(-1, dp(1)).apply {
            topMargin = dp(4)
            bottomMargin = dp(14)
        })

        val page = LinearLayout(this)
        root.addView(page, LinearLayout.LayoutParams(-1, 0, 1f))
        val left = column(Gravity.START)
        val detailScroll = android.widget.ScrollView(this).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            addView(left, FrameLayout.LayoutParams(-1, -2))
        }
        page.addView(detailScroll, LinearLayout.LayoutParams(0, -1, 1.94f))

        val titleView = text("", 34f, serif = true).apply { includeFontPadding = false }
        val caption = text("", BODY, color = TEXT_2)
        val summary = text("", 16f, color = TEXT_2).apply {
            setPadding(dp(12), 0, 0, 0)
            background = LayerDrawable(arrayOf(rounded(0xA9EAC68C.toInt(), 0))).apply {
                setLayerGravity(0, Gravity.START or Gravity.FILL_VERTICAL)
                setLayerWidth(0, dp(1))
            }
        }
        val pathView = text("", SMALL, color = TEXT_2).apply {
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = panel(7, 0xFF2C221B.toInt(), 0xFF271E18.toInt(), 0x48DFB886)
        }

        var hero = true
        val picture = object : ImageView(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) {
                val width = MeasureSpec.getSize(widthSpec)
                val art = drawable
                val height = if (art == null || art.intrinsicWidth <= 0) 0
                    else (width.toFloat() * art.intrinsicHeight / art.intrinsicWidth).toInt()
                setMeasuredDimension(width, minOf(height, (metrics.heightPixels * if (hero) 0.59f else 0.30f).toInt()))
            }
        }.apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = rounded(0xFF120E0B.toInt(), 7)
            clipToOutline = true
        }
        val frame = FrameLayout(this).apply {
            background = panel(10, 0xFF31271F.toInt(), 0xFF241C16.toInt(), 0x7AD9B889)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(picture, FrameLayout.LayoutParams(-1, -2))
        }
        val handoff = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            background = panel(10, 0xFF342820.toInt(), 0xFF2C221C.toInt(), 0x60DFB886)
        }
        fun detail(view: View, top: Int, width: Int = -1) =
            left.addView(view, LinearLayout.LayoutParams(width, -2).apply { topMargin = dp(top) })
        detail(titleView, 0)
        detail(summary, 12)
        detail(frame, 12)
        detail(handoff, 16)
        detail(caption, 10)
        detail(pathView, 16, -2)

        val right = column(Gravity.START).apply {
            clipChildren = true
            background = panel(10, 0xFF30251F.toInt(), 0xFF241C18.toInt(), 0x42DFB886)
            setPadding(dp(11), dp(10), dp(11), dp(8))
        }
        page.addView(right, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(30) })
        val listScroll = android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(12))
        }
        val list = column(Gravity.START).apply {
            clipChildren = true
            setPadding(0, 0, 0, dp(6))
        }
        listScroll.addView(list, FrameLayout.LayoutParams(-1, -2))
        right.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        right.addView(View(this).apply { setBackgroundColor(0x40DFB886) }, LinearLayout.LayoutParams(-1, dp(1)))
        val gotIt = pill(R.string.action_got_it).apply { setOnClickListener { dialog.dismiss() } }
        val hints = LinearLayout(this).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            addView(keyHint("↑ ↓", getString(R.string.key_browse)))
            addView(keyHint(getString(R.string.key_back), getString(R.string.key_exit)), LinearLayout.LayoutParams(-2, -2).apply {
                marginStart = dp(8)
            })
        }
        right.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(gotIt)
            addView(hints, LinearLayout.LayoutParams(0, -2, 1f))
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        // Long translated hints may need the width beneath the button at Large text size.
        right.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l == oldR - oldL) return@addOnLayoutChangeListener
            hints.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            gotIt.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val stacked = hints.measuredWidth + gotIt.measuredWidth > r - l - right.paddingStart - right.paddingEnd
            val footer = hints.parent as LinearLayout
            footer.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            hints.layoutParams = if (stacked) LinearLayout.LayoutParams(-1, -2) else LinearLayout.LayoutParams(0, -2, 1f)
        }

        val thumbnails = HashMap<String, Bitmap?>()
        val heroCache = android.util.LruCache<String, Bitmap>(2)
        fun decode(path: String, sample: Int): Bitmap? = runCatching {
            assets.open(path).use {
                android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply {
                    inSampleSize = sample
                })
            }
        }.getOrNull()

        fun renderHandoff(example: PlayerExample?) {
            handoff.visibility = if (example == null) View.GONE else View.VISIBLE
            handoff.removeAllViews()
            if (example == null) return
            fun card() = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(68)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = panel(8, 0xFF211914.toInt(), 0xFF1C1511.toInt(), 0x42DFB886)
            }
            handoff.addView(card().apply { addView(brand(24f)) }, LinearLayout.LayoutParams(0, -2, 1f))
            handoff.addView(text(if (handoff.layoutDirection == View.LAYOUT_DIRECTION_RTL) "←" else "→", 27f, color = TUNGSTEN).apply {
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(42), -2))
            handoff.addView(card().apply {
                addView(ImageView(context).apply {
                    setImageBitmap(thumbnails.getOrPut(example.icon) { decode(example.icon, 2) })
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(38), dp(38)).apply { marginEnd = dp(10) })
                addView(column(Gravity.START,
                    text(example.name, 16f, bold = true),
                    text(R.string.whats_new_example_player, 11f, color = TEXT_2),
                ), LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(0, -2, 1.15f))
        }

        val neutral = 0xFF34271F.toInt()
        fun show(change: Change) {
            val title = change.title
            titleView.text = title.ifEmpty { change.text }
            titleView.textSize = if (change.image != null) 34f else 40f
            val artPath = change.image ?: change.detailImage
            val bitmap = artPath?.let { path ->
                heroCache.get(path) ?: decode(path, if (change.image != null && metrics.widthPixels <= 1280) 2 else 1)
                    ?.also { heroCache.put(path, it) }
            }
            hero = change.image != null && bitmap != null
            val accent = if (hero) {
                change.image?.let { path -> thumbnails.getOrPut(path) { decode(path, 8) } }
                    ?.let { samplePixels(it, 12, 8) }?.let(::filmGlow)
            } else null
            val ambient = accent?.let { color ->
                Color.rgb((Color.red(color) + 112) / 4, (Color.green(color) + 82) / 4, (Color.blue(color) + 66) / 4)
            } ?: neutral
            root.background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(ambient, 0xFF140F0D.toInt()))
            left.setPadding(0, dp(if (hero) 8 else if (bitmap != null || change.player != null) 32 else 56), 0, dp(4))
            picture.setImageBitmap(bitmap)
            picture.requestLayout()
            frame.visibility = if (bitmap == null) View.GONE else View.VISIBLE
            renderHandoff(change.player)
            val copy = if (title.isEmpty()) "" else changeLine(change.summary)
            summary.text = copy
            caption.text = copy
            summary.visibility = if (hero || copy.isEmpty()) View.GONE else View.VISIBLE
            caption.visibility = if (hero && copy.isNotEmpty()) View.VISIBLE else View.GONE
            val path = change.settingsPath
            pathView.visibility = if (path == null) View.GONE else View.VISIBLE
            if (path != null) {
                val steps = path.split(" → ")
                pathView.text = changeLine(steps.dropLast(1).joinToString("  ›  ", postfix = "  ›  ") + "**" + steps.last() + "**")
            }
            detailScroll.scrollTo(0, 0)
        }

        var first: View? = null
        var shown: View? = null
        fun section(name: String) {
            if (list.childCount > 0) list.addView(View(this).apply { setBackgroundColor(0x40DFB886) },
                LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(8); marginStart = dp(6); marginEnd = dp(6) })
            list.addView(text(name.uppercase(), 10f, bold = true, color = TEXT_2).apply {
                letterSpacing = 0.09f
                setPadding(dp(7), dp(8), dp(7), dp(4))
            })
        }

        fun row(change: Change, highlighted: Boolean) {
            val icon = change.player?.icon
            val thumbnailPath = icon ?: change.image
            val thumbnail = thumbnailPath?.takeIf { highlighted }?.let { path ->
                thumbnails.getOrPut(path) { decode(path, if (icon != null) 2 else 8) }
            }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                minimumHeight = dp(if (highlighted) 35 else 27)
                setPadding(dp(7), dp(4), dp(7), dp(4))
            }
            if (thumbnail != null) {
                row.addView(ImageView(this).apply {
                    setImageBitmap(thumbnail)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = rounded(0xFF241B16.toInt(), 3)
                    clipToOutline = true
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(dp(41), dp(23)).apply { marginEnd = dp(8) })
            }
            val name = text(change.title.ifEmpty { change.text }, 13f, color = TEXT_2)
            row.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            val selected = panel(6, 0xFF48372A.toInt(), 0xFF423228.toInt(), 0xCFF3D9B1.toInt())
            fun activate() {
                if (shown != row) {
                    shown?.background = null
                    shown = row
                    row.background = selected
                    show(change)
                }
            }
            row.setOnFocusChangeListener { _, focused ->
                name.setTextColor(if (focused) TEXT else TEXT_2)
                if (focused) activate()
            }
            row.setOnClickListener { activate() }
            list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
            if (first == null) first = row
        }

        section(highlightsName)
        highlights.forEach { change -> row(change, true) }
        var group: String? = null
        changes.filter { it !in highlights }.forEach { change ->
            val name = change.group ?: getString(R.string.whats_new_group)
            if (name != group) { group = name; section(name) }
            row(change, false)
        }

        dialog.setContentView(root)
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(-1, -1)
        }
        first?.requestFocus()
    }

    /** One glass error card with a plain message and a next action. */
    protected fun failed(message: String, retry: () -> Unit) = column(Gravity.START,
        text(message, BODY, color = TEXT),
        pill(R.string.action_try_again).apply { setOnClickListener { retry() } }.marginTop(16),
    ).apply {
        setPadding(dp(18), dp(18), dp(18), dp(18))
        background = glassOver(this, 14, shade = FROST_READING)
    }

    // House Lights' shared values. Screens keep their layout and content; the helpers above own component styling.
    // Inter is a variable font. Android 6 and 7 have no Typeface.Builder to pick its weight (calling it crashed Alder at
    // launch there), so they get Inter's default weight and a synthetic bold for semi-bold.
    private class Fonts(assets: android.content.res.AssetManager) {
        val medium: Typeface = if (android.os.Build.VERSION.SDK_INT >= 26)
            Typeface.Builder(assets, "fonts/inter.ttf").setFontVariationSettings("'wght' 500").setWeight(500).build()
        else Typeface.createFromAsset(assets, "fonts/inter.ttf")
        val semiBold: Typeface = if (android.os.Build.VERSION.SDK_INT >= 26)
            Typeface.Builder(assets, "fonts/inter.ttf").setFontVariationSettings("'wght' 600").setWeight(600).build()
        else Typeface.create(medium, Typeface.BOLD)
        val serif: Typeface = Typeface.createFromAsset(assets, "fonts/instrument_serif.ttf")
    }

    companion object {
        private var loadedFonts: Fonts? = null // main thread only
        /** The side margin; narrower in portrait ([Handheld.layoutFor]). */
        var PAD = 48
        const val TILE_RADIUS = 8
        const val GLASS_INSET = 28 // dp a glass panel sits in from the screen's edges
        const val FROST_W = 360 // px the art is shrunk to before the blur: wider is less blur (240 read as fog, 480 as smeared)
        const val FROST_READING = 0.35f
        const val FROST_DENSE = 0.55f
        var HERO_W = 520 // dp: a title's block on Home and its page, half the screen so the story reads in full lines
        var BUTTON_H = 34 // dp; the five heights below are raised for touch by [Handheld.layoutFor]
        var ICON_BUTTON_H = 38
        const val SHORT_LIST = 5 // "What's new" entries shown before See all changes
        const val WHATS_NEW_W = 480 // dp
        var CHIP_H = 24 // the mocks' 46–48 px chips
        const val CARD_GROW = 1.06f
        const val GRID_GROW = 1.05f
        const val CHIP_GROW = 1.04f // a wide chip grown as much as a card filled the gap to its neighbour
        const val CARD_LIFT = 8

        // Motion (design/DESIGN_SYSTEM.md "Motion"). Screens use these, never a number: things arrive easing out, leave
        // faster easing in, and focus settles with a small overshoot. Only alpha and transforms move: this TV's GPU
        // has ~4 ms a frame to spare (issue 17). Android's animation scale (and Remove animations) shortens all of them.
        const val FOCUS_MS = 150L // focus moves, small state changes
        const val QUICK_MS = 180L // something leaves
        const val ENTER_MS = 240L // a panel, overlay or line arrives
        const val PAGE_MS = 300L // a page's content changes; screens open and close
        const val IDLE_MS = 400L // the UI dims or comes back
        const val ART_MS = 600L // a backdrop crossfades
        const val LIGHTS_MS = 800L // first art after launch: the lights rise
        const val PUSH_IN_MS = 20_000L // the backdrop's slow push-in
        const val PUSH_IN = 1.03f
        const val ARRIVE = 1.04f // a title page's art starts this close and settles back to 1
        val EASE_OUT: android.animation.TimeInterpolator = android.view.animation.DecelerateInterpolator(1.5f)
        val EASE_IN: android.animation.TimeInterpolator = android.view.animation.AccelerateInterpolator(1.5f)
        val SETTLE: android.animation.TimeInterpolator = android.view.animation.OvershootInterpolator(1.2f)
        // Spacing, everywhere rows of pictures appear: between cards, from a row's heading to its cards (plus room for
        // the focused card to grow), and above a heading, so each heading belongs to the row under it.
        const val CARD_GAP = 14
        const val CARD_GAP_RAIL = 16
        const val CARD_RADIUS = 6
        const val POSTER_W = 88
        const val POSTER_H = 132
        const val HEADING_GAP = 24
        const val SECTION_GAP = 32
        var ROW_H = 42 // one-line list row (Settings)
        var ROW_H2 = 48 // two-line list row (name over what it does)
        const val PANEL_W = 0.573f // share of the screen a list panel takes, beside its side note
        const val DOT = "  ·  "

        const val WORDMARK = 22f // sp, "Alder" beside its mark
        const val SERIF_HERO = 38f
        const val SERIF_TITLE = 28.5f
        const val SERIF_NAME = 19f
        const val BODY = 14.5f
        const val SMALL = 12.5f
        const val CAPS = SMALL
        const val CODE = 36f
        val LEADING = mapOf(SERIF_HERO to 40f, SERIF_TITLE to 30f, SERIF_NAME to 21f, BODY to 20f, SMALL to 17f, CODE to 40f)

        const val BASE = 0xFF0E0C0A.toInt()
        const val CARD_PLACEHOLDER = 0xFF28221E.toInt()
        const val CARD_DIM = 0.45f
        const val GRID_DIM = 0.25f
        const val CARD_CONTINUE_DIM = 0.45f
        const val TEXT = 0xFFF3EEE6.toInt()
        const val TEXT_2 = 0xB8F3EEE6.toInt()
        const val TEXT_3 = 0x73F3EEE6
        const val TUNGSTEN = 0xFFF3D9B1.toInt()
        const val TUNGSTEN_RIM = 0x99F3D9B1.toInt()
        const val TUNGSTEN_GLOW = 0x59F3D9B1
        const val GLASS = 0x4D28221C
        const val GLASS_FOCUSED = 0x3DF3EEE6 // a lit face: with no rim, the fill alone carries focus
        const val GLASS_EDGE = 0x24FFF0DC
        const val GLASS_HIGHLIGHT = 0x4DFFF5E6
        const val VIDEO_GLASS_BASE = 0xD90E0C0A.toInt()
        const val VIDEO_CONTROL_BASE = 0xA60E0C0A.toInt()
        const val ROW_FOCUSED = 0x29F3EEE6
        const val CHIP_REST = 0xE6191512.toInt() // list chips over posters: near-solid smoked glass
        const val CHIP_FOCUSED = 0xFF4C4136.toInt()
        const val PROGRESS_TRACK = 0x9938322C.toInt() // visible over both light and dark poster art without a scrim
        internal val pool = Executors.newFixedThreadPool(6)
    }
}

/** One changelog entry and the "### " heading it sits under (New, Easier to use, Fixes), null above the first. */
internal class Change(
    val group: String?,
    val text: String,
    val spotlight: Boolean = false,
    val image: String? = null,
    val detailImage: String? = null,
    val player: PlayerExample? = null,
) {
    /** The bold lead-in title from **Title.**, without markdown marks or trailing period. */
    val title: String get() = Regex("""\*\*(.+?)\*\*""").find(text)?.groupValues?.get(1)?.trimEnd('.').orEmpty()

    /** The description after the bold lead-in title, keeping markdown marks for changeLine(). */
    val description: String get() = text.replaceFirst(Regex("""^\s*-\s*"""), "")
        .replaceFirst(Regex("""^\s*\*\*(.+?)\*\*\.?\s*"""), "").trim()

    private val path get() = changeSettingsPath.find(description)
    val settingsPath: String? get() = path?.groupValues?.get(1)
    val summary: String get() = path?.let { description.substring(0, it.range.first).trimEnd() } ?: description
}

internal data class PlayerExample(val name: String, val icon: String)

private val changeSettingsPath = Regex("""(?:^|(?<=\.)\s+)\*\*((?:Settings|Audio & subtitles) → [^*]+)\*\*\.?$""")

/** Spotlight markers set the short first view. Older changelogs fall back to their first seven entries. */
internal fun showcaseHighlights(changes: List<Change>): List<Change> =
    changes.filter { it.spotlight }.ifEmpty { changes.take(7) }

/** The entries under "## [version]" in CHANGELOG.md, without their "- "; empty when that version has no section. */
internal fun changesFor(changelog: String, version: String): List<Change> {
    val lines = changelog.lines()
    val start = lines.indexOfFirst { it.trim() == "## $version" }.takeIf { it >= 0 } ?: return emptyList()
    var group: String? = null
    var spotlight = false
    var image: String? = null
    var detailImage: String? = null
    var player: PlayerExample? = null
    val marker = Regex("""^<!--\s*Spotlight\s*(?::\s*(\S+))?\s*-->$""")
    val detailMarker = Regex("""^<!--\s*Detail:\s*(\S+)\s*-->$""")
    val playerMarker = Regex("""^<!--\s*Player:\s*(.+?)\s+(\S+)\s*-->$""")
    return lines.drop(start + 1).takeWhile { !it.startsWith("## ") }.mapNotNull { line ->
        val spot = marker.find(line.trim())
        val detail = detailMarker.find(line.trim())
        val example = playerMarker.find(line.trim())
        when {
            line.startsWith("### ") -> {
                group = line.removePrefix("### ").trim()
                spotlight = false; image = null; detailImage = null; player = null
                null
            }
            spot != null -> { spotlight = true; image = spot.groupValues[1].ifEmpty { null }; null }
            detail != null -> { detailImage = detail.groupValues[1]; null }
            example != null -> { player = PlayerExample(example.groupValues[1], example.groupValues[2]); null }
            line.startsWith("- ") -> Change(group, line.removePrefix("- ").trim(), spotlight, image, detailImage, player)
                .also { spotlight = false; image = null; detailImage = null; player = null }
            else -> null
        }
    }
}

/** A changelog entry as it reads on screen: **bold** in bold, `code` and the other marks left out. */
internal fun changeLine(change: String): CharSequence {
    val out = android.text.SpannableStringBuilder()
    Regex("""\*\*(.+?)\*\*|`(.+?)`""").let { marks ->
        var at = 0
        marks.findAll(change).forEach { m ->
            out.append(change, at, m.range.first)
            val bold = m.groupValues[1]
            if (bold.isNotEmpty()) {
                val start = out.length
                out.append(bold)
                out.setSpan(android.text.style.StyleSpan(Typeface.BOLD), start, out.length, 0)
            } else out.append(m.groupValues[2])
            at = m.range.last + 1
        }
        out.append(change, at, change.length)
    }
    return out
}
