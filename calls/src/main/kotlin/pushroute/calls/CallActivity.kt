package pushroute.calls

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Over a locked phone, also before the attributes of the manifest did it. */
private fun Activity.showOverTheLock() {
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
}

/** The button of the notification that answers. It shows nothing: the app opens its own screen from here. */
public class CallAnswerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverTheLock()
        if (savedInstanceState == null) CallDrawer.callOf(intent)?.let { CallDesk.answer(this, it) }
        finish()
    }
}

/** A call that rings: who it is, and two buttons. An app with a screen of its own gives it to [PushCalls.start]. */
public class CallActivity : Activity() {
    internal var call: PushCall? = null
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverTheLock()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        show(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        show(intent)
    }

    override fun onDestroy() {
        if (CallDesk.shown === this) CallDesk.shown = null
        super.onDestroy()
    }

    private fun show(intent: Intent?) {
        val call = CallDrawer.callOf(intent)
        this.call = call
        CallDesk.shown = this
        // Asked after it is noted: one that ends in between closes it.
        if (call == null || !CallDesk.isRinging(call.id)) return finish()
        setContentView(draw(call))
    }

    private fun draw(call: PushCall): View {
        val space = (24 * resources.displayMetrics.density).toInt()
        val words = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(line(getString(if (call.isVideo) R.string.pushroute_calls_incoming_video else R.string.pushroute_calls_incoming), 16f))
            addView(line(call.callerName, 32f))
            call.callerHandle?.let { addView(line(it, 16f)) }
        }
        val buttons = LinearLayout(this).apply {
            addView(button(R.string.pushroute_calls_decline, 0xFFC62828.toInt()) { PushCalls.decline(call) }, half(space))
            addView(button(R.string.pushroute_calls_answer, 0xFF2E7D32.toInt()) { PushCalls.answer(this@CallActivity, call) }, half(space))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(space, space, space, space)
            // The bars of the system do not cover the buttons.
            fitsSystemWindows = true
            addView(words, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun half(space: Int) = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { setMargins(space / 2, 0, space / 2, space) }

    private fun line(text: String, size: Float) = TextView(this).apply {
        this.text = text
        textSize = size
        gravity = Gravity.CENTER
        maxLines = 3
        setTextColor(Color.WHITE)
    }

    private fun button(text: Int, color: Int, then: () -> Unit) = Button(this).apply {
        setText(text)
        setTextColor(Color.WHITE)
        backgroundTintList = ColorStateList.valueOf(color)
        setOnClickListener { then() }
    }
}
