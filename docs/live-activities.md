# Live activities on Android

What `Push.Activities` does and why. How an app uses it is in the [guide](guide.md#live-activities).

**What.** One notification for each activity, changed in place by data messages of Firebase that carry the key `activity`: a text with JSON (id, type, event,
timestamp, state, and in `android` what to draw). Only the platform's own fields are read; one that is not known is ignored.

**Who draws.** The SDK, with `android.app.Notification` and not androidx: the version of androidx with `ProgressStyle` would make every app compile against
Android 16. `setDrawer` gives the app the same builder. A drawer that throws is logged and the SDK's is shown.

**Order.** `core/LiveStore` keeps the last timestamp of each on the disk. One that is not newer does nothing, also after the end or in another run. A lock covers the
judgement and the drawing; a picture is fetched outside it, and what it was for is judged again.

**The end.** At the end it stays until `dismissAt`, four hours at most. If no end arrives it goes at `expiresAt`, twelve hours at most: by `setTimeoutAfter` (Android 8) and by an
alarm that is not exact, which needs no permission. The same alarm redraws it when it is out of date.

**Stopping.** A swipe, the button or `stop`: only `show` brings it back. The server is told, or the topic left. What it could not be told is kept, and goes with the next push, alarm or start of the app.

**The permission.** Android raises an activity only with `POST_PROMOTED_NOTIFICATIONS` in the manifest. The SDK does not declare it, since it would be in every app: the
app that wants it does.

**Limits.** 64 KB of text, 50 activities kept, 5 tries for an id the server does not know, the types told once a day, and again when the server lost the device. Links and pictures follow the rules of the notifications.

**An old server.** It refuses the calls: it is logged, the type is tried again the next day, and nothing shows. **An old app** is sent nothing, since it does not ask.

**Known gaps.** After the phone starts again a notification comes back with its next change. A change of a shared activity between its start and the subscription to its topic is
missed until the next. How soon each phone raises it, and what it does while it sleeps, is of the system and of its maker, and has not been measured.
