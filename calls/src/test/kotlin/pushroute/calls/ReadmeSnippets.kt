@file:Suppress("unused", "UNUSED_PARAMETER")

package pushroute.calls

import android.app.Activity
import android.app.Application
import android.content.Intent

// The code of the README, which `ReadmeTest` of `fcm` looks for here: what is not here is not compiled.

private class RoomActivity : Activity()
private object Backend { fun callEnded(id: String, reason: String) {} }

private class Shop : Application() {
    override fun onCreate() {
        super.onCreate()
        // In Application.onCreate, after Push.initialize
        PushCalls.start(this, object : PushCallsListener {
            override fun onAnswered(activity: Activity, call: PushCall) {
                activity.startActivity(Intent(activity, RoomActivity::class.java).putExtra("room", call.data["room"]))
            }
            override fun onEnded(call: PushCall, reason: PushCallEnd) { Backend.callEnded(call.id, reason.name) }
        })
    }
}
