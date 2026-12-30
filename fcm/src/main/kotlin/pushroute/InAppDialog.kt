package pushroute

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.min
import kotlin.math.roundToInt
import pushroute.core.InAppCampaign

/**
 * Draws one message in a window over a screen of the app: it works the same with views and with
 * Compose, and touches nothing of the app. Colours, sizes and texts are all it takes from the server.
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
internal class InAppDialog private constructor(
    val host: Activity,
    private val campaign: InAppCampaign,
    private val picture: Bitmap?,
    private val isNew: Boolean,
    private var ended: ((InAppButton?) -> Unit)?,
) {
    private val message = campaign.message
    private val isBanner = message.form == InAppMessage.Form.BANNER
    private val isFull = message.form == InAppMessage.Form.FULL
    private val dialog = Dialog(host, R.style.Pushroute_InApp)
    private val look = if (host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) campaign.dark else campaign.light
    private val box: ViewGroup = box()
    private val root = FrameLayout(host)

    companion object {
        /** Null when it cannot be shown there, as in a screen that is closing. */
        fun show(host: Activity, campaign: InAppCampaign, picture: Bitmap?, isNew: Boolean, ended: (InAppButton?) -> Unit): InAppDialog? = try {
            InAppDialog(host, campaign, picture, isNew, ended).also { it.open() }
        } catch (error: RuntimeException) {
            PushLog.warn("a message inside the app could not be drawn: ${error.javaClass.simpleName}")
            null
        }
    }

    private fun open() {
        val window = dialog.window ?: throw IllegalStateException("no window")
        if (isBanner) asBanner(window) else asCover(window)
        dialog.setContentView(root)
        // The button of the phone to go back closes it. A banner leaves it to the app.
        dialog.setCancelable(!isBanner)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener { finish(null) }
        // TalkBack says it when it comes, and goes to it when it covers the app.
        ViewCompat.setAccessibilityPaneTitle(box, listOf(message.title, message.body).filter(String::isNotEmpty).joinToString(". "))
        if (isBanner) box.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        dialog.show()
        if (isNew) {
            // Where the person has no animations, these take no time.
            root.alpha = 0f
            box.translationY = away()
            if (!isBanner && !isFull) { box.scaleX = 0.94f; box.scaleY = 0.94f }
            root.animate().alpha(1f).setDuration(220).start()
            box.animate().translationY(0f).scaleX(1f).scaleY(1f).setDuration(220).start()
        }
    }

    private fun away(): Float = when {
        isBanner -> (if (campaign.atBottom) 1 else -1) * dp(80).toFloat()
        isFull -> dp(40).toFloat()
        else -> 0f
    }

    /** Somebody ended it, and who shows it has not been told yet. */
    var isEnding = false
        private set

    /** By a button or another way, once: a second press on the way out does nothing. */
    fun end(button: InAppButton?) {
        if (ended == null) return
        val tell = ended
        ended = null
        isEnding = true
        root.animate().alpha(0f).setDuration(160).start()
        // Not when the animation ends: it may be stopped with the screen.
        root.postDelayed({ close(); tell?.invoke(button) }, if (animates()) 160 else 0)
    }

    private fun animates() = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || android.animation.ValueAnimator.areAnimatorsEnabled()

    private fun finish(button: InAppButton?) {
        val tell = ended ?: return
        ended = null
        tell(button)
    }

    /** The screen goes, and the message with it to the next one: nobody closed it. */
    fun leave() {
        ended = null
        close()
    }

    private fun close() {
        try { dialog.dismiss() } catch (_: RuntimeException) {
            // Its screen is gone.
        }
    }

    // The window

    private fun asBanner(window: Window) {
        window.setLayout(MATCH_PARENT, WRAP_CONTENT)
        window.setGravity((if (campaign.atBottom) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL)
        // The app goes on behind: what is touched outside is its own, and so is the keyboard.
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        under(window)
        root.clipToPadding = false
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = safe(insets)
            view.setPadding(safe.left + dp(12), dp(8) + if (campaign.atBottom) 0 else safe.top, safe.right + dp(12), dp(12) + if (campaign.atBottom) safe.bottom else 0)
            WindowInsetsCompat.CONSUMED
        }
        root.setPadding(dp(12), dp(8), dp(12), dp(12))
        root.addView(box, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
        ViewCompat.setElevation(box, dp(6).toFloat())
    }

    /** The window also takes what is under the bars of the system, the same in every version, and each form leaves the room. */
    private fun under(window: Window) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // Without it the system paints them black while the message shows.
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        window.apply { statusBarColor = Color.TRANSPARENT; navigationBarColor = Color.TRANSPARENT }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        // Their icons, as the app has them, or as they read over a full screen.
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        val below = WindowCompat.getInsetsController(host.window, host.window.decorView)
        val bright = ColorUtils.calculateLuminance(look.background) > 0.5
        bars.isAppearanceLightStatusBars = if (isFull) bright else below.isAppearanceLightStatusBars
        bars.isAppearanceLightNavigationBars = if (isFull) bright else below.isAppearanceLightNavigationBars
    }

    private fun safe(insets: WindowInsetsCompat) = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())

    private fun asCover(window: Window) {
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        under(window)
        if (isFull) {
            root.setBackgroundColor(look.background)
        } else {
            root.setBackgroundColor(Color.argb(128, 0, 0, 0))
            root.setOnClickListener { end(null) }
            // TalkBack has the button to close, and the one of the phone.
            root.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val gap = if (isFull) 0 else dp(24)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = safe(insets)
            view.setPadding(safe.left + gap, safe.top + gap, safe.right + gap, safe.bottom + gap)
            WindowInsetsCompat.CONSUMED
        }
        root.setPadding(gap, gap, gap, gap)
        root.addView(box, FrameLayout.LayoutParams(MATCH_PARENT, if (isFull) MATCH_PARENT else WRAP_CONTENT, Gravity.CENTER))
    }

    // What is in it

    private fun dp(size: Int): Int = (size * host.resources.displayMetrics.density).roundToInt()

    private fun box(): ViewGroup {
        val box = when {
            isBanner -> Bounded(host, dp(520), 0.6f, campaign.atBottom) { end(null) }
            isFull -> Bounded(host, Int.MAX_VALUE, 1f, null) {}
            else -> Bounded(host, dp(400), 1f, null) {}
        }
        if (!isFull) box.background = GradientDrawable().apply { setColor(look.background); cornerRadius = dp(20).toFloat() }
        // What is touched in the box does not reach what is behind.
        box.isClickable = true

        val content = LinearLayout(host).apply { orientation = if (isBanner) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL; gravity = if (isBanner) Gravity.TOP else Gravity.CENTER_VERTICAL }
        image()?.let(content::addView)
        content.addView(
            LinearLayout(host).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(message.title, if (isBanner) 16f else 22f, true))
                if (message.body.isNotEmpty()) addView(text(message.body, if (isBanner) 14f else 16f, false).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(if (isBanner) 2 else 8) })
            },
            if (isBanner) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT),
        )
        val column = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            // The button to close has the corner for itself: beside a banner, above anything else.
            if (isBanner) setPadding(dp(16), dp(14), dp(16), dp(14)) else setPadding(dp(24), dp(48), dp(24), dp(24))
            // What does not fit, as with very large texts or a phone on its side, moves.
            val scroll = ScrollView(host).apply { isFillViewport = isFull; addView(content); if (isBanner) setPadding(0, 0, dp(36), 0) }
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, if (isFull) 0 else WRAP_CONTENT, 1f))
            buttons()?.let(::addView)
        }
        box.addView(column, FrameLayout.LayoutParams(MATCH_PARENT, if (isFull) MATCH_PARENT else WRAP_CONTENT))
        box.addView(Cross(host, look.text).apply { setOnClickListener { end(null) } }, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
        return box
    }

    private fun text(what: String, size: Float, isTitle: Boolean) = TextView(host).apply {
        text = what
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(look.text)
        if (isTitle) {
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            ViewCompat.setAccessibilityHeading(this, true)
        }
        gravity = if (isBanner) Gravity.START else Gravity.CENTER_HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }

    private fun image(): View? {
        val picture = picture ?: return null
        return ImageView(host).apply {
            setImageBitmap(picture)
            contentDescription = campaign.imageAlt
            importantForAccessibility = if (campaign.imageAlt == null) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_YES
            clipToOutline = true
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.TRANSPARENT) }
            if (isBanner) {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56)).apply { marginEnd = dp(12) }
            } else {
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                // A tall one leaves room for the text, and so does any on a phone on its side.
                maxHeight = min(dp(280), (host.resources.displayMetrics.run { heightPixels * if (widthPixels > heightPixels) 0.25f else 0.35f }).toInt())
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(20) }
            }
        }
    }

    /** The first one is what is hoped for; the other is quieter. */
    private fun buttons(): View? {
        if (message.buttons.isEmpty()) return null
        // Beside each other in a banner and on a phone on its side, but not when the texts are large.
        val isLow = isBanner || host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val inRow = isLow && host.resources.configuration.fontScale < 1.3f
        val row = LinearLayout(host).apply {
            orientation = if (inRow) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(if (isBanner) 10 else 20) }
        }
        message.buttons.forEachIndexed { place, button ->
            val back = if (place == 0) look.button else look.background
            val front = if (place == 0) look.buttonText else look.text
            val shape = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(back)
                if (place > 0) setStroke(dp(1), ColorUtils.setAlphaComponent(look.text, 90))
            }
            row.addView(
                Button(host, null, 0).apply {
                    text = button.text
                    isAllCaps = false
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(front)
                    background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(front, 60)), shape, null)
                    minHeight = dp(48)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    isFocusable = true
                    setOnClickListener { end(button) }
                },
                if (inRow) LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (place > 0) marginStart = dp(10) }
                else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { if (place > 0) topMargin = dp(10) },
            )
        }
        return row
    }

    /** The button to close, with a name for who does not see it. */
    private class Cross(context: Context, color: Int) : View(context) {
        private val unit = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; strokeWidth = 2 * unit; strokeCap = Paint.Cap.ROUND }

        init {
            contentDescription = context.getString(R.string.pushroute_inapp_close)
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, 60)), null, null)
        }

        override fun onDraw(canvas: Canvas) {
            val x = width / 2f
            val y = height / 2f
            val arm = 6 * unit
            canvas.drawLine(x - arm, y - arm, x + arm, y + arm, paint)
            canvas.drawLine(x - arm, y + arm, x + arm, y - arm, paint)
        }

        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
    }

    /** No wider nor taller than it should, in the middle; and a banner goes where it came from when it is pushed there. */
    private class Bounded(context: Context, private val maxWidth: Int, private val share: Float, private val atBottom: Boolean?, private val pushed: () -> Unit) : FrameLayout(context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var startY = 0f

        override fun onMeasure(width: Int, height: Int) {
            // Of the screen, and not of what is given: a window that wraps its content is measured again within its last size.
            val share = (resources.displayMetrics.heightPixels * share).toInt()
            val most = if (MeasureSpec.getMode(height) == MeasureSpec.UNSPECIFIED) share else min(MeasureSpec.getSize(height), share)
            val fits = MeasureSpec.getSize(width)
            val wide = MeasureSpec.makeMeasureSpec(min(fits, maxWidth), MeasureSpec.EXACTLY)
            val exact = MeasureSpec.getMode(height) == MeasureSpec.EXACTLY
            super.onMeasure(wide, if (exact) height else MeasureSpec.makeMeasureSpec(most, MeasureSpec.AT_MOST))
        }

        private fun away(event: MotionEvent): Float = (event.rawY - startY) * if (atBottom == true) 1 else -1

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (atBottom == null) return false
            if (event.actionMasked == MotionEvent.ACTION_DOWN) startY = event.rawY
            return event.actionMasked == MotionEvent.ACTION_MOVE && away(event) > slop
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (atBottom == null) return super.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> translationY = away(event).coerceAtLeast(0f) * if (atBottom) 1 else -1
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    if (event.actionMasked == MotionEvent.ACTION_UP && away(event) > 3 * slop) pushed() else animate().translationY(0f).setDuration(150).start()
            }
            return true
        }
    }
}
