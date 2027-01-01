package pushroute

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** An app with these texts, by their names. */
private class Says(app: Context, private val texts: Map<String, String>) : ContextWrapper(app) {
    @Suppress("DEPRECATION")
    private val own = object : Resources(app.assets, app.resources.displayMetrics, app.resources.configuration) {
        override fun getIdentifier(name: String, defType: String?, defPackage: String?): Int =
            if (defType == "string" && defPackage == packageName) texts.keys.indexOf(name) + 1 else 0
        override fun getText(id: Int): CharSequence = texts.values.elementAt(id - 1)
    }
    override fun getResources(): Resources = own
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppTextsTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val texts = Says(app, mapOf("order_title" to "Pedido %s", "order.body" to "%2\$s, %1\$s", "plain" to "100% listo", "number" to "%d", "Your_order" to "Tu pedido"))
    private fun say(key: String, vararg args: String) = AppTexts.say(texts, key, args.toList())
    private fun parse(push: String) = PushNotification.parse(message("""{"id":"m1"$push}""", "title" to "Hi", "body" to "there", "subtitle" to "you")) { key, args -> AppTexts.say(texts, key, args) }!!

    @Test fun `the text of the app, with its values`() {
        assertEquals("Pedido 7", say("order_title", "7"))
        assertEquals("b, a", say("order.body", "a", "b"))
        // With no values it is no format.
        assertEquals("100% listo", say("plain"))
        // A key of iOS may be a sentence.
        assertEquals("Tu pedido", say("Your order"))
    }

    @Test fun `one that the app does not have, or that takes other values, is none`() {
        for (missing in listOf("nothing", "7up", "android:string/ok")) assertNull(say(missing))
        assertNull(say("order.body", "only one"))
        assertNull(say("number", "7"))
    }

    @Test fun `each text by its key, and the one of the message without it`() {
        fun all(push: String) = parse(push).let { listOf(it.title, it.body, it.subtitle) }
        assertEquals(listOf("Pedido 7", "there", "you"), all(""","titleKey":"order_title","titleArgs":["7"]"""))
        assertEquals(listOf("Hi", "b, a", "you"), all(""","bodyKey":"order.body","bodyArgs":["a","b"]"""))
        assertEquals(listOf("Hi", "there", "Tu pedido"), all(""","subtitleKey":"Your order""""))
        // Values of another kind, a key that is none and one that the app lacks: what the message says.
        for (push in listOf("", ""","titleKey":"order_title","titleArgs":[7]""", ""","titleKey":7""", ""","titleKey":"nothing"""", ""","titleArgs":["7"]"""))
            assertEquals(push, listOf("Hi", "there", "you"), all(push))
        // It travels as it was said: the phone may change its language before the tap.
        val one = parse(""","titleKey":"order_title","titleArgs":["7"]""")
        assertEquals("Pedido 7", PushNotification.fromJson(one.toJson())!!.title)
    }

    @Test fun `a message that arrives shows what it says when the app has no such text`() {
        Receiver.handle(app, message("""{"id":"m1","titleKey":"nothing"}""", "title" to "Hi", "body" to "there"), sentAt = 0, life = 0)
        val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertEquals("Hi", manager.activeNotifications.single().notification.extras.getCharSequence("android.title").toString())
    }
}
