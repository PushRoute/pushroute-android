# Pushroute for Android: the guide

Every call, what it does and its limits. To start, the [README](../README.md) is enough. The
[guide of the iOS SDK](https://github.com/PushRoute/pushroute-ios/blob/main/docs/guide.md) has the same sections.

## Five minutes

You need the app's id and public key from the platform, the address of the platform's API for the SDK, and the service
account of your Firebase project loaded in the platform.

**1. Add the library** ([Install](#install) has its repository), and Google's plugin:

```kotlin
// app/build.gradle.kts
plugins { id("com.google.gms.google-services") }
dependencies { implementation("dev.pushroute:pushroute-fcm:0.8.0") }
```

**2. Put `google-services.json`** of your Firebase project, for the app's package name, in the app module.

**3. Initialize in the application**, and name that class in the manifest (`<application android:name=".MyApp">`):

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Push.initialize(this, appId = "my-app", appKey = "pk_...", baseUrl = "https://api.pushroute.dev")
    }
}
```

**4. Ask for the permission** when the person wants notifications:

```kotlin
button.setOnClickListener { Push.Notifications.requestPermission(activity) { granted -> show(granted) } }
```

**5. Run it, press the button, and send a message** from the console of the platform to the device that `Push.deviceId`
names. An emulator with Google Play gets a token too. Nothing came? See
[My notification does not arrive](#my-notification-does-not-arrive).

## Install

From 0.5.0 the library comes from our own repository, which needs no account and no token. It is one line next to the
repositories the app has. The filter says that only our library comes from there, so that Gradle asks it for nothing else:

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.pushroute.dev") { content { includeGroup("dev.pushroute") } }
    }
}

// app/build.gradle.kts
dependencies {
    implementation("dev.pushroute:pushroute-fcm:0.8.0")
}
```

The same in Groovy:

```groovy
// settings.gradle
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = 'https://maven.pushroute.dev'; content { includeGroup 'dev.pushroute' } }
    }
}

// app/build.gradle
dependencies {
    implementation 'dev.pushroute:pushroute-fcm:0.8.0'
}
```

A project with no `dependencyResolutionManagement`, as many of React Native and Flutter, has the same line in
`allprojects { repositories { } }` of `android/build.gradle`. It has to be in the app: a library cannot bring its repository with it.

Every change of this repository comes out as a new version: the newest is the last of the [tags](https://github.com/PushRoute/pushroute-android/tags).

`pushroute-fcm` brings `pushroute-core` with it. The group is `dev.pushroute`, and the package that the code imports is
`pushroute`. An app that has `pushroute:pushroute-fcm` changes that line: see [0.5.0](#050).

What the app needs: Android 6 (minSdk 23) or later, `compileSdk` 34 or later, and Kotlin 1.9 or later, or only Java.
The SDK asks for the oldest versions of its libraries that it can use (coroutines 1.9, androidx.core 1.13,
Firebase Messaging 25), so that it does not force an app, or a React Native or Flutter project, up with it.

#### From its sources

To work on the SDK next to an app, or to use it before it is published, build it from its sources. Its
projects (`core`, `fcm`) are not named as what they publish, so Gradle has to be told which is which: a plain
`includeBuild` would go on looking for the published ones.

```kotlin
// settings.gradle.kts of the app
includeBuild("path/to/pushroute-android") {
    dependencySubstitution {
        substitute(module("dev.pushroute:pushroute-fcm")).using(project(":fcm"))
        substitute(module("dev.pushroute:pushroute-core")).using(project(":core"))
    }
}
```

### Firebase

The platform reaches Android through Firebase Cloud Messaging, so the app needs a Firebase project.

1. In the Firebase console, add an Android app with the app's package name and download its
   `google-services.json` into the app module (`app/google-services.json`).
2. Apply Google's plugin, which reads that file:

   ```kotlin
   // build.gradle.kts of the project
   plugins { id("com.google.gms.google-services") version "4.4.4" apply false }
   // app/build.gradle.kts
   plugins { id("com.google.gms.google-services") }
   ```

3. Give the platform the key of a service account of the **same** Firebase project, as the platform's own
   documentation says. With the key of another project Firebase refuses every message.

`firebase-messaging` comes with the SDK (25.0.2); the app does not have to add it. Without
`google-services.json` the app still runs: the SDK logs an error once, registers without a push token, and
nothing can be sent to the device.

### The manifest

The library's manifest is merged into the app's. It brings:

| Entry | Why |
|---|---|
| `android.permission.INTERNET` | The calls to the platform, and the pictures of notifications. |
| `android.permission.POST_NOTIFICATIONS` | Android 13 and later ask the person; see `requestPermission`. |
| `<service pushroute.PushMessagingService>` | Receives the messages and the new tokens of Firebase. Not exported. |
| `<activity pushroute.NotificationOpenActivity>` | What a tap on a notification opens. It shows nothing, and passes the tap on. Not exported. |
| `<receiver pushroute.NotificationActionReceiver>` | What a button that opens nothing calls, a reply, and a notification that is taken away, so that the summary of its group shows another. Not exported. |
| `<provider pushroute.PushMediaProvider>` | Lends the system the file of a moving picture, at `<application id>.pushroute.media`. Not exported: only whoever is given an address can read it. |
| `<provider pushroute.ScreensProvider>` | Counts the screens of the app from the start of the process, for an app that calls `initialize` late. Not exported, and it holds no data. |
| `<activity pushroute.PermissionActivity>` | Shows the system's question about notifications. Not exported. |
| `<service pushroute.PushSyncJob>` | A job of the system that sends what waits once there is a connection, while the app is away. Only the system starts it, and only while something waits. |

What the app may add, all optional, inside `<application>`:

```xml
<!-- The small icon of the notifications: white on transparent. Without it, a bell. -->
<meta-data android:name="pushroute.notification_icon" android:resource="@drawable/ic_notification" />
<!-- Its colour. -->
<meta-data android:name="pushroute.notification_color" android:resource="@color/brand" />
<!-- The channel, made by the app, of the messages that name none. See below. -->
<meta-data android:name="pushroute.notification_channel" android:value="messages" />
<!-- false: as PushOptions(opensLinks = false), see Links. -->
<meta-data android:name="pushroute.open_urls" android:value="false" />
<!-- For Push.initialize(context): see Setting up. -->
<meta-data android:name="pushroute.app_id" android:value="my-app" />
<meta-data android:name="pushroute.app_key" android:value="pk_..." />
<meta-data android:name="pushroute.base_url" android:value="https://api.pushroute.dev" />
<meta-data android:name="pushroute.token_only_when_allowed" android:value="true" />
<!-- The id of the job of the system, for an app whose own jobs use 1347769160. -->
<meta-data android:name="pushroute.sync_job_id" android:value="42" />
```

The app can also replace two resources of the library by declaring its own with the same name: the string
`pushroute_default_channel_name` (the name of the channel the SDK makes, "Notifications"; translate it
here) and the drawable `pushroute_ic_notification`.

**The channel, and the banner.** The SDK's own channel has the default importance: Android makes a sound and puts the
notification in the bar, but drops no banner over the screen. For a banner, make a channel of high importance in the
app, before the first message, and name it in the manifest; the messages that name no `androidChannel` go to it. The
importance of a channel cannot be raised once it is made, so choose it in the first version that has it.

```kotlin
// In Application.onCreate, before Push.initialize.
Push.Notifications.createChannel(this, PushChannel("messages", "Messages").apply { importance = PushImportance.HIGH })
```

`createChannel` is of 0.7.0. Before it, or if you prefer it, `NotificationManagerCompat` of `androidx.core` makes the same
channel. The rest of what a channel has is in [Channels](#channels).

The app must target Android 13 (API 33) or later for the permission question to be the app's to show.

**An app that already has a `FirebaseMessagingService`.** Android delivers to one service only. Remove the
SDK's and call it from the app's:

```xml
<service android:name="pushroute.PushMessagingService" tools:node="remove" />
```

```kotlin
class MyMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = PushFcm.onNewToken()
    override fun onMessageReceived(message: RemoteMessage) {
        if (PushFcm.onMessageReceived(this, message)) return   // it was a message of the platform
        // ... the app's own messages
    }
}
```

### R8

The library ships its rules (`consumer-rules.pro`); the app adds nothing, with one exception. A drawable that only
a message names, as the `icon` of a button, looks unused to the build, and `isShrinkResources = true` takes it out.
Keep it with a file such as `res/raw/push_keep.xml`:

```xml
<resources xmlns:tools="http://schemas.android.com/tools" tools:keep="@drawable/ic_reply,@drawable/ic_push_*" />
```

The same goes for a sound in `res/raw`.

### The modules

| Module | What | Depends on |
|---|---|---|
| `core` | The logic, as plain Kotlin for the JVM: the calls to the server, the state on the device, the queue of changes, the payload. No Android, no Firebase. | `kotlinx-coroutines-core` |
| `fcm` | The `Push` object, the Firebase service, the notifications, the permission. An Android library, minSdk 23. | `core`, `androidx.core`, `firebase-messaging` |
| `example` | A small app. Not in the default build: see [example/README.md](../example/README.md). | `fcm` |

No JSON or HTTP library comes with the SDK: it reads and writes its own JSON and calls the server with the
`HttpURLConnection` of Android.

To build them:

It needs a JDK 17 or later and the Android SDK with platform 36.

```
export JAVA_HOME=...            # a JDK 17 or later
export ANDROID_HOME=...         # or sdk.dir in local.properties
./gradlew test                  # the unit tests of both modules
./gradlew assembleRelease       # core/build/libs/core-<version>.jar and fcm/build/outputs/aar/fcm-release.aar
```

## The calls

### Setting up

```kotlin
Push.initialize(this, appId = "my-app", appKey = "pk_...", baseUrl = "https://api.pushroute.dev")
val id: String? = Push.deviceId     // for support; null for the first moment
```

Call it in `Application.onCreate`, not in an activity: a message can start the app with no screen. A second call with the same
changes nothing until the app starts again, but for `opensLinks` (see [Links](#links)); if it asks for another
`tokenOnlyWhenAllowed`, the log says so with a warning. An app that calls it later, for example once the person agreed, may do it with a screen showing: the SDK counts the
screens from the start of the process.

A call with another app id, key or address, as from a menu of the developers that changes the environment, asks that server first:

- **It has that app**: the SDK goes on with it. At another address, or with another key, it is the same device with all it had. Another app
  id starts from nothing: a new device, with no tags, no groups and nobody logged in, so call `login` again. The device of the app before is
  erased from its server once the new one has registered the phone. If that server does not answer, the SDK asks it again, each time later, for
  30 days, and nothing else waits for it. If the manifest names an app too, the one given in code goes on winning in the next starts, until
  the manifest changes.
- **It refuses the app id or the key**: the phone goes on being of the app it was of, with its tags, its groups and its person, and the
  log says why, as an error.
- **It does not answer**: the same, with a warning. The next call, or the next start, asks it again.

What the app asks for meanwhile waits for that answer, 10 seconds at most, and goes to the app that the phone ends up being of. `eraseData`
does not wait. A phone that was never of an app goes straight to the one of the last call.

An app with more than one process calls it only in the main one: both would use the same files, and each would undo what the
other keeps. From Android 9 the log warns of it. An app with a part that runs before the phone is unlocked for the first time
(`directBootAware`) may call it then too: the SDK waits for the unlock to begin.

`appKey` is the public key of the app; the server key never goes into an app.

The same three can be in the manifest instead (see [The manifest](#the-manifest)):

```kotlin
Push.initialize(this)   // reads pushroute.app_id, app_key and base_url; false when one is missing
val started: Boolean = Push.isInitialized
Push.deviceId { id -> show(id) }   // on the main thread, once the SDK has read it
```

With those entries in the manifest the SDK also starts by itself when a message of the platform, a new token or a tap
on a notification starts the app before any code of it has called `initialize`. That is what an app made with React
Native or Flutter needs, whose own code runs only once a screen shows. Without them nothing starts by itself.

The SDK registers the device at the first start, again when something about it changes (token, permission, language, time
zone, app version), and otherwise once a day, the first time that a screen of the app shows: a day of normal use is one
registration, however many times the app is opened and however many messages start it. The first start of all may take two. What your backend changes in a
device shows in the app at that daily registration, or with the answer to the next change the app makes.

**When Firebase is asked for the push token.** By default always, whatever the permission, which shows nothing to the
person. To ask for it only while notifications are allowed and the switch of `optOut()` is on:

```kotlin
Push.initialize(this, "my-app", "pk_...", "https://api.pushroute.dev", PushOptions(tokenOnlyWhenAllowed = true))
```

Until then the device is registered as one that cannot be sent to. Firebase also makes a token on its own when the app
starts, unless the manifest has its `firebase_messaging_auto_init_enabled` set to false.

The state, at any moment and as it changes:

```kotlin
val now: PushState = Push.state.value   // isRegistered, isTokenRegistered, pendingChanges, login
scope.launch { Push.state.collect { state -> show(state) } }   // it is a StateFlow
Push.addStateListener { state -> show(state) }   // the same without coroutines, on the main thread
```

What is read back (`Push.state`, `Push.User.tags`, `groups`, `id`) has a change as soon as the call that makes it returns.
Only in the first moment after `initialize`, while the SDK reads its files off the main thread, it is empty, and calls are
kept and applied in order. `pendingChanges` counts tags, groups, login or logout, an erase, and one more while the
registration has news; openings, outcomes and events that wait to be counted are not in it. `login` is `LOGGED_OUT`,
`LOGGING_IN`, `LOGGED_IN`, `LOGGING_OUT` or `REFUSED`.

### Knowing that the platform has everything

```kotlin
if (Push.synced(timeoutMillis = 30_000) && Push.state.value.isTokenRegistered) {
    // The platform has the tags, groups, login, language, time zone, permission and token of this device.
}
```

Without coroutines, as from Java or a bridge, the answer comes on the main thread:

```kotlin
Push.synced(30_000) { synced -> show(synced) }
```

`synced` tries at once if something waits, and answers true once everything asked so far is confirmed. Firebase may have
given no token, so look at `isTokenRegistered` too. False means the time ran out, `initialize` was not called, the server
refuses the app, or a change it refused in this run was neither made again nor undone. What only waits for a connection is
still sent later.

### What the server refuses

```kotlin
Push.addRefusalListener { change ->
    Log.w("app", "${change.kind} ${change.names} ${change.status} ${change.code}")   // JOIN_GROUP [offers] 400 invalid
}
```

The SDK checks most limits before sending, and ignores what is over them with a warning in the log. A change that the
server refuses is dropped, so what is read back is what the server has, with a warning in the log. Changes of tags made in
a row went as one call and are refused as one. What was refused before there was a listener waits for the first one. Two
refusals keep what they were about:

- `LOGIN`, with the code `bad_proof`: see [Login](#login).
- `REGISTRATION`: the app's id, its key or the address is most likely wrong (`unknown_app`, `bad_app_key`). Nothing
  more is sent until the app starts again, and the changes wait.

`status` is 0 when the request could not even be made. Waiting for a connection, for a firewall or for a server in trouble
is not a refusal: see [Waiting and trying again](#waiting-and-trying-again).

### The permission and the person's switch

```kotlin
scope.launch { val allowed: Boolean = Push.Notifications.requestPermission(activity) }   // shows the system's question when it can
Push.Notifications.requestPermission(activity) { granted -> show(granted) }   // the same without coroutines
val allowedNow: Boolean = Push.Notifications.permission

Push.optOut()   // stops every notification; tags, groups and login stay
Push.optIn()
val wanted: Boolean = Push.isOptedIn
```

Notifications arrive when the switch is on and the system allows them.

Android shows its question at most twice. After that, and on Android 12 and earlier, `requestPermission`
answers what the settings say without showing anything. Ask when the person has just done something that
needs a notification, not when the app starts. After a no, the settings are the only way left:

```kotlin
Push.Notifications.requestPermission(activity) { granted -> if (!granted) Push.Notifications.openSettings(activity) }
```

`openSettings` opens the app's notification settings (on Android 7 and earlier, the app's settings, which have the
switch too), and answers false when they could not be opened. Call it when the person asks for it, as from a button.
iOS has the same call.

An app that shows the system's question by itself calls `Push.refresh()` after the answer: the SDK then looks
at the permission and the token again. It also does so each time the app comes to the screen.

### Login

```kotlin
Push.login(userId = "user-1", proof = proofFromYourBackend)
Push.logout()
Push.setLoginProofProvider { userId -> myBackend.pushProof(userId) }   // on a background thread: it may block; null if none
val user: String? = Push.User.id
```

The proof comes from your backend: see [The login proof](#the-login-proof-in-your-backend). Calling `login` for the user
who is already logged in costs nothing, so it can be called at every start.

- A device that logs in gets the tags and groups of the user's other device, under its own.
- When the server refuses the proof, the app is asked once for another. If there is none the device stays logged out, the
  refusal listener is told and `Push.state` says `REFUSED`. Whoever was logged in before is logged out too: their
  notifications are not for who uses the app now. The next start of the app asks once more.
- A device whose record was imported from another service keeps its tags and groups, and is logged in only by a proof.

### Tags

A tag is a typed attribute of the device: a text, a number, a boolean or a list of texts. A date is a number of seconds
since 1970.

```kotlin
Push.User.addTag("plan", "pro")
Push.User.addTag("level", 3)
Push.User.addTag("score", 4.5)
Push.User.addTag("beta", true)
Push.User.addTag("topics", listOf("a", "b"))
Push.User.addTags(mapOf("plan" to "pro", "level" to 3, "beta" to true, "topics" to listOf("a", "b")))
Push.User.removeTags(listOf("plan"))
val tags: Map<String, TagValue> = Push.User.tags   // TagValue.Text, Number, Bool or TextList; .raw is the plain value
```

Limits, as the server's, counted in Unicode code points: 100 tags, keys up to 64 characters, texts up to 256, lists up to
50 texts. A tag outside them is ignored with a warning in the log, and the rest go. The server also refuses a change that
takes all the tags of the device over 16 KB; that one comes to the refusal listener.

### Groups

A group is a membership the device joins or leaves.

```kotlin
Push.User.joinGroup("offers")
Push.User.leaveGroup("offers")
val groups: Set<String> = Push.User.groups
```

A name has up to 64 characters, and is neither `.` nor `..`. A device is in at most 1,000 groups, whose names take
64 KB in all: the server refuses more.

Joining a group the device is already in sends nothing; "is in" is what `Push.User.groups` says. Leaving one that does
not show there **is** sent, because your backend may have added it since the last answer: once a day at most for each, so
an app may say it at every start. Removing a tag does the same.

### Language and time zone

```kotlin
Push.User.setLanguage("es-MX")   // null, or a blank one, goes back to the language of the device
val language: String? = Push.User.language   // the one set, or null
```

The time zone of the phone, as `America/Sao_Paulo`, goes up by itself with the registration, and again when it changes:
it is what a message "at 9:30 where each person is" goes by. There is no call for it. A platform that does not take it
still registers the device, and is asked again a day later. A phone that only knows a difference (`GMT+03:00`) sends none,
and the platform uses the one of the app.

### Taps, buttons and replies

```kotlin
Push.Notifications.addClickListener { event ->
    event.messageId       // the id of the message
    event.buttonId        // null when the notification itself was tapped
    event.button          // the button: id, text, url, reply, destructive, icon
    event.replyText       // what the person wrote, for a button that asks for a text
    event.picture         // the one of a carousel that was tapped, or null
    event.url             // the link of the message, or the one of the button or the picture
    event.data            // Map<String, String>
    event.notification    // everything else
}
```

Called on the main thread. Add it in `Application.onCreate`, next to `initialize`: an answer or a reply can come with the
app closed, and then no activity is there to add it. What comes before there is a listener waits for the first one, for a
week, also if the system ends the app meanwhile. If the app ends at the very moment it is handed over it may come twice:
`messageId` tells. `removeClickListener` takes the listener away.

| Button | When pressed |
|---|---|
| with `url` | The app gets the event and the link opens, as with a tap on the notification. |
| without `url` | The app gets the event in the background. Nothing opens, and the notification goes away. `event.url` is null. |
| `"reply": true`, with an optional `placeholder` | The person writes inside the notification. The app gets the event in the background with `replyText`; nothing opens. The notification stays with the text under it, and more can be written. On Android 6, which has no such field, the button opens the app and `replyText` is null. |
| `"destructive": true` | Android has no red button: it looks like the rest. The app can read it in `event.button`. |
| `"icon": "ic_reply"` | That drawable of the app. Android 7 and later show the text only, and the icon on a watch or a car. A name the app does not have is ignored. See [R8](#r8). |

The listener runs with no screen of the app open for the second and the third. **Do not start an activity there**:
since Android 12 the system does not let a notification do that through a receiver, and the SDK never does. The
system stops the process soon after, so work that takes longer than a moment goes to WorkManager, as `sendLater` does here:

```kotlin
Push.Notifications.addClickListener { event ->
    val text = event.replyText ?: return@addClickListener
    sendLater(event.data["conversation"], text)
}
```

The text of a reply goes to the app and to nobody else: the SDK does not send it nor log it. While no listener has had it,
it waits on the device encrypted with the Android Keystore, and is deleted once it is handed over; on a device whose
keystore fails it waits in memory only. It also stays on the notification until that goes away.

The SDK counts the opening with the server by itself, with the id of the button. Taking a notification away is not
an opening, nor is opening the app from its icon.

### Links

| Link | What opens |
|---|---|
| `shop://orders/5`, any scheme of the app | The activity of **this** app that declares it. Never another app. |
| `https://...` | Whatever the system has for it: this app if it is an App Link of it, else the browser. |
| `http://...` | The browser. The server takes it no more; one from an older server still opens. |
| `video`, when there is no `url` | An app that plays MP4, or else the browser. |
| none, or one that nothing can open | The app, as from its icon. |

For a scheme of the app, declare it in the manifest:

```xml
<activity android:name=".OrderActivity" android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.DEFAULT" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data android:scheme="shop" android:host="orders" />
    </intent-filter>
</activity>
```

For an App Link it is the same with `android:scheme="https"`, the `host` of your site and
`android:autoVerify="true"` in the filter, and the file `/.well-known/assetlinks.json` on the site, as Android's
documentation says. Until Android has verified it, the link opens in the browser.

An app that goes to its screens by itself asks the SDK to open nothing but the app:

```kotlin
Push.initialize(this, "my-app", "pk_...", "https://api.pushroute.dev", PushOptions(opensLinks = false))
Push.Notifications.addClickListener { event -> event.url?.let(router::go) }
```

`opensLinks` is true by default. The entry `pushroute.open_urls` of the manifest still works: a link
opens by itself only if neither says no. What the code gives is kept: it counts at once also when the SDK had started from the
manifest, and for a tap that starts the app before its code runs, until the code gives something else. It covers the video too, whose address is in `event.notification.video`.

A link with the scheme `intent`, `javascript`, `data`, `file`, `content`, `android-app`, `blob` or `about`, or with
spaces or control characters, is dropped when the message is read: nothing opens it and the app does not see it. The
server refuses them too; this is for the day it does not.

A link, like everything in a notification, comes from outside. Take it as a place to go to and not as an order:
do not buy, delete or log in because a link says so.

### Notifications with the app on the screen

```kotlin
Push.Notifications.addForegroundListener { event ->
    if (event.notification.data["conversation"] == openConversation) event.suppress() else event.display()
}
```

A notification shows unless the listener calls `suppress()` (or `preventDefault()`, its first name). With no listener, or
with the app closed, it shows. `display()` draws it after all, also later. Called on a background thread, before the
notification is drawn.

### Channels

From 0.7.0 on. From Android 8 on, each notification belongs to a channel, which decides its sound, its vibration and how
much it interrupts. The person sees the channels of the app in the settings and may change or turn off each one. A message
names one in `androidChannel`.

```kotlin
Push.Notifications.createChannelGroup(context, "shop", "Shop")
Push.Notifications.createChannel(context, PushChannel("offers", "Offers").apply {
    description = "What is on sale"
    group = "shop"
    importance = PushImportance.HIGH
    sound = "chime"                          // res/raw/chime; "none" for no sound
    vibration = listOf(0, 200, 100, 200)     // milliseconds: wait, vibrate, wait...
    light = "#3366CC"
    badge = false                            // no dot on the icon of the app
    visibility = PushVisibility.PRIVATE      // what a locked phone shows
})
```

Make them in `Application.onCreate`, each time: a message may start the app with no screen. Before Android 8 both calls do
nothing and answer false.

**Choose well the first time.** Once a channel is made, Android lets the app change only its name, its description and its
group, and lower its importance if the person never touched it. The rest is the person's. For another sound, make a channel
with another id and take the old one away with `deleteChannel(context, id)`; `deleteChannelGroup` takes a group and its channels.

`bypassDnd = true` is for what has to sound in Do Not Disturb, as an alarm. Android does it only once the person gave the app
access to Do Not Disturb, in a screen of the settings that the app opens (`ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`), and
the app has the permission `ACCESS_NOTIFICATION_POLICY` in its manifest. It is the nearest thing to a critical alert of iOS.

### Clearing the notifications and the badge

```kotlin
Push.Notifications.clearAll(context)   // the notifications of the platform still on the screen, with their group summaries
Push.Notifications.setBadge(0)         // false on Android: the launcher counts the notifications on the screen
```

`clearAll` takes away only what came through the platform: the app's own notifications, and those of other services,
stay. The dot or the number that some launchers show counts the notifications on the screen, so it goes with them. Android
has no number that an app sets: `setBadge` is there so that the same code works on iOS, where it sets the number on the
icon, and here it does nothing and answers false.

### Silent messages

A message sent as silent, or one with no title and no body, shows nothing and is handed to the app:

```kotlin
Push.Notifications.addSilentListener { message -> sync(message.data) }
```

Add it in `Application.onCreate`. It is called on a background thread and the system gives a few seconds;
start longer work with WorkManager.

### Widgets

When what the widget of your app shows changes in your backend, it can have it drawn again, with a message that has `refreshWidgets`. There is
nothing to call and nothing to add: the SDK asks each widget of the app that somebody has on the home screen to update, as the
system does when its time comes, also one made with Glance. The message brings no content: `onUpdate` of your
`AppWidgetProvider`, or `provideGlance`, gets it from where it always does. Such a message does not go to the silent listeners.

The SDK looks at whether there is a widget when the app is opened. One placed since then is told the next time.

### Outcomes

Something the app cares about, to know what came of a message:

```kotlin
Push.trackOutcome("signup")
Push.trackOutcome("purchase", 12.5)
Push.trackOutcome("purchase", 12.5, id = "order-1234")   // told twice, it counts once
```

**Declare the names first**, in the console of the platform: up to 100 for an app. One that is not declared is dropped there,
and nothing is told to the app.

`name` has up to 64 letters, digits, `_` or `-`. `value` is a number up to
10^9 either way, which the server adds up. `id` has up to 64 characters.

The outcome is attributed to the last message opened on this device in the 24 hours before the call; with none, it
counts for the app only. Which message that was is kept on the device, and forgotten by:

- `logout()`, and `login` as somebody else: the next person did not open it. A first `login` keeps it, because who
  opened the message and then signed up is the same person. A `logout` with nobody logged in ends nothing, so it may be
  called at each start.
- `eraseData()`, which forgets everything. After it outcomes are ignored, as openings are, until the app
  asks for something again.

Without connection, openings and outcomes are kept and sent later in the order they happened, each with the message
of its moment. Up to 500 wait; past that the oldest are dropped. One the server refuses is dropped with a line in the
log, and not told to the refusal listener. Do not put anything personal in `name` or `id`.

### Events

Something that happened in the app, with its details, for the journeys of the platform: an event may start one, or be what it
waits for.

```kotlin
Push.track("cart_updated")
Push.track("cart_updated", mapOf("items" to 2, "gift" to true, "plan" to "pro"))
```

**Declare the names first**, in the console of the platform, in Events. One that is not declared is refused, and dropped here with
a line in the log: `status 400, code unknown_event`.

- `name`, and the name of each property: up to 64 letters, digits, `_` or `-`. Up to 20 properties, each a text of up to 256
  characters, a number or a boolean, and 2 KB in all. One that is null is left out. An event outside the limits is ignored, with
  a line in the log.
- Without connection it is kept and sent later, in order with every other change, and says how long ago it happened. Up to 500
  events wait, apart from the openings and outcomes; past that the oldest are dropped. Each has an id made by the SDK, so a
  retry never counts twice.
- A device may say some 500 events in a day (UTC). Past them the platform answers `429 slow_down`: that event is dropped,
  and nothing else waits for it.
- A platform without events, or with them turned off, takes none: they are dropped, and the rest goes on.
- It is for what people do, and not for each screen or each tap. To count something and credit it to the notification that led to
  it, use an [outcome](#outcomes).
- After `eraseData()` events are ignored until the app asks for something again, as outcomes.
- Do not put anything personal in them.

### An app that draws its own notifications

An app that reads a message with `PushNotification.parse(message.data)` and draws it, instead of handing it to
`PushFcm.onMessageReceived`, has to count for the SDK:

```kotlin
Push.Notifications.countArrival(notification)             // only goes up if the message asks for it
Push.Notifications.countOpening(notification.messageId)   // when it is tapped
Push.Notifications.countOpening(notification.messageId, button.id)   // or one of its buttons
```

The server counts each device once for a message, however often it is told.

### Live activities

A match, an order or a trip that stays on the screen, also on the lock screen, and that your backend changes by push:
the counterpart of Live Activities on iOS, started and changed with the same calls of the platform. The platform must
have them for Android; with an older one nothing shows.

```kotlin
Push.Activities.follow("Match")      // at every launch: your backend may start the ones of this type here
Push.Activities.show("match-1")      // a button "Follow this match"
Push.Activities.stop("match-1")      // off the screen, for good
```

The SDK draws each as a notification that stays, with the title, the text, the progress, the picture, the colour and the
buttons that your backend gives, and one more to stop it. A change makes no sound unless your backend says so, and an old one never takes the
place of a newer one. It goes by itself at its end, or after 12 hours, also if the last push is lost. Whoever swipes it
away does not see it again.

From Android 16 the system may raise it: first on the lock screen, with a chip in the status bar. That takes a line in **your**
manifest, which the SDK does not add for you. `Push.Activities.arePromoted` says whether the phone allows it.

```xml
<uses-permission android:name="android.permission.POST_PROMOTED_NOTIFICATIONS" />
```

To draw your own, from the state that your backend sends. Set it in `Application.onCreate`: a push may start the app.

```kotlin
Push.Activities.setDrawer { context, activity, builder ->
    builder.setContentTitle("${activity.contentState["home"]} - ${activity.contentState["away"]}").build()   // null: the one of the SDK
}
```

A notification with views of your own shows, but Android does not raise it. After the phone starts again an activity
comes back with its next change.

### Messages inside the app

Banners, cards and full screens that are written in the console of the platform, for who is using the app, also without
permission for notifications. The SDK draws them with native views from a short description: no web view, and nothing in
it runs. The ones for "the app opens" show by themselves; for the rest say what happens:

```kotlin
Push.InApp.trigger("order_placed")   // the name stays on the phone
```

The app has the last word:

```kotlin
Push.InApp.pause()    // a video, a payment: what comes up meanwhile waits
Push.InApp.resume()
Push.InApp.setDisplayListener { message -> message.form != InAppMessage.Form.FULL }   // false holds it back, and it does not count as shown
Push.InApp.addButtonListener { event ->
    if (event.button.url?.startsWith("myapp://offers") == true) event.preventDefault()   // the SDK does not open the link: the app does
}
Push.InApp.dismiss()
Push.InApp.refresh()  // looks now: for a menu of the developers
```

A message goes on in the new screen when the phone turns. A link opens unless a listener prevents it, whatever `opensLinks` says.

For each thing that happens one message shows, the most important; the others wait for the next time. The SDK looks for them when it
talks to the server anyway, once an hour at most, and only if the app has some. A message that a later platform describes in a way this version
does not know is left out, and the others show.

From 0.8.0 on, a message may be only the card of Google Play to review the app, with nothing to add in the app. The SDK asks Google Play for it
when what you chose in the console happens; `message.asksForReview` says so in the display listener, and its texts are empty. For who reads
`form`, it is a `CARD`. Google decides whether its card shows, and does not say it. Nothing waits for it, nor shows over it. The SDK asks once in 120
days at most. Without Google Play on the phone nothing happens, and it is not counted. A button that asks for a review is a link to the page of the
app in Google Play, with any version: Google does not allow a button to bring up its card.

For this the SDK brings `com.google.android.play:review`, about 180 KB before R8. An app that does not want it takes it out, and then no message
asks for a review:

```kotlin
// app/build.gradle.kts
configurations.all { exclude(group = "com.google.android.play", module = "review") }
```

### Erasing

```kotlin
Push.eraseData()
```

Forgets everything on the device at once, and asks the platform to erase the device; without connection, as soon as there
is one, also after the app was closed. Nothing is left: not the tags, the groups or the login, nor the language of
`setLanguage` (it is the one of the device again), the switch of `optOut()` (it is on again), what waited to be sent, or a
tap no listener has had. An app with a language of its own calls `setLanguage` again; that alone registers nothing.
Notifications already on the screen stay there.

It answers for the app of the last `initialize`. If this phone was a device of another app before, and the server of that one has not
heard that it is not, erasing does not wait for it: the SDK goes on asking it for up to 30 days since the change, whenever the app runs
and `initialize` is called, and keeps until then what it needs for that. **A server that answers in none of those days keeps what it had**:
erase that device from your backend.

Afterwards the SDK sends nothing else until the app asks for something again: a tag, a group, a login, `optIn()` or
`requestPermission()`. That registers a new device, with a new id. Leaving a group, removing a tag, `logout()`,
`optOut()`, outcomes and events do not. Do not make such calls at each start for a person who erased their data.

### The log

```kotlin
Push.setLogLevel(LogLevel.DEBUG)   // NONE, ERROR, WARN (default), INFO, DEBUG, VERBOSE
```

In Logcat, tag `Push`. The same lines can go to the app too, as to a crash reporter or the console of a framework:

```kotlin
Push.setLogListener { level, line -> show("$level $line") }   // on the thread that writes it
```

No line at any level carries the device secret, the push token, a login proof, a user id, a reply or
anything else of a notification but its id; the device id appears at `DEBUG` only.

## The login proof, in your backend

Logging in ties the device to a person of your app, so a message "to user-1" reaches it. If the SDK could claim any
user id, anybody could read another person's notifications by claiming theirs. So the platform asks for a proof that
your backend vouches for this login.

- When you create the app on the platform you get a private login key (P-256, PEM), once. It lives in your **backend**
  and nowhere else: never in the app, never in a repository.
- Give the app an endpoint of your own, for who is signed in, that answers a proof **for the user of that session**.
  Never for a user id that comes in the request: that would be the hole the proof is there to close.
- A proof is a JWT signed with ES256, with the claims `sub` (the user id), `aud` (the app id), `iat` (when it is made) and
  `exp` (at most one hour ahead; ten minutes is plenty). One without `iat` is taken too.
- The app passes it on with `Push.login(userId, proof)`. The SDK only carries it: it cannot make one and does not check it.

Node, with nothing to install:

```js
import { sign } from "node:crypto";

// loginKey: the private login key of the app, the PEM text the platform gave once.
export function pushProof(userId, appId, loginKey) {
  const part = (value) => Buffer.from(JSON.stringify(value)).toString("base64url");
  const now = Math.floor(Date.now() / 1000);
  const claims = { sub: userId, aud: appId, iat: now, exp: now + 600 };
  const text = part({ alg: "ES256", typ: "JWT" }) + "." + part(claims);
  const signature = sign("sha256", Buffer.from(text), { key: loginKey, dsaEncoding: "ieee-p1363" });
  return text + "." + signature.toString("base64url");
}
```

Go, with the standard library:

```go
// loginKey: the private login key of the app, the PEM text the platform gave once.
func pushProof(userID, appID, loginKey string) (string, error) {
	block, _ := pem.Decode([]byte(loginKey))
	if block == nil {
		return "", errors.New("the login key is not PEM")
	}
	parsed, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return "", err
	}
	key, ok := parsed.(*ecdsa.PrivateKey)
	if !ok {
		return "", errors.New("the login key is not a P-256 key")
	}
	now := time.Now().Unix()
	claims, err := json.Marshal(map[string]any{"sub": userID, "aud": appID, "iat": now, "exp": now + 600})
	if err != nil {
		return "", err
	}
	encode := base64.RawURLEncoding.EncodeToString
	text := encode([]byte(`{"alg":"ES256","typ":"JWT"}`)) + "." + encode(claims)
	hash := sha256.Sum256([]byte(text))
	r, s, err := ecdsa.Sign(rand.Reader, key, hash[:])
	if err != nil {
		return "", err
	}
	signature := make([]byte, 64)
	r.FillBytes(signature[:32])
	s.FillBytes(signature[32:])
	return text + "." + encode(signature), nil
}
```

Python, with `pip install "pyjwt[crypto]"`:

```python
import time

import jwt  # pip install "pyjwt[crypto]"


# login_key: the private login key of the app, the PEM text the platform gave once.
def push_proof(user_id: str, app_id: str, login_key: str) -> str:
    now = int(time.time())
    claims = {"sub": user_id, "aud": app_id, "iat": now, "exp": now + 600}
    return jwt.encode(claims, login_key, algorithm="ES256")
```

The three are in [example/backend](../example/backend) and are run by the tests. Two errors are common: signing with the clock of a machine
that is wrong, and a signature in DER, which is what most libraries of cryptography give when they know nothing of JWT
(`ieee-p1363` above is the other form).

A proof is short-lived, and the SDK may need one later than the login: when the login was made offline and the proof
expired before it could be sent, or when the server lost the device. Use `Push.setLoginProofProvider` so the SDK can ask
your backend then. The SDK keeps the last proof with the rest of its state, private to the app and outside its backups,
until it is of no use.

## My notification does not arrive

Go down the list: each line rules out one thing, and the first that fails is the cause.

| # | Look at | If it is not so |
|---|---|---|
| 1 | `Push.state.value.isRegistered` is true | The device never reached the platform. With the log at `debug`: a wrong app id, key or address is an error there and comes as a refusal of the registration. Without connection, or with a firewall in between, it says so and tries later |
| 2 | `Push.Notifications.permission` is true | Ask for the permission. After a no, only the settings of the phone change it |
| 3 | `Push.isOptedIn` is true | The person, or your code, called `optOut()` |
| 4 | `Push.state.value.isTokenRegistered` is true | Firebase gave no token: `google-services.json` and the plugin (without them the log has an error), Google Play on the phone, and a connection. `tokenOnlyWhenAllowed` waits for the permission |
| 5 | `GET /v1/apps/{app}/devices/{id}`, from your backend or in the console, with the id of `Push.deviceId`: `hasToken` and `allowed` are true | The app talks to another app of the platform or to another environment, or the same token was registered later by another installation, which then has it |
| 6 | The audience takes the device: its tags, its groups, and the user it is logged in as | `Push.synced()` says whether the platform has them already. A login waits for a proof: see `Push.state` |
| 7 | `GET /v1/apps/{app}/messages/{id}/deliveries?device={id}` says `accepted` | `rejected` comes with the reason: see below. 404: the message was not for this device, or has not left yet. A message at the local time of each person waits for the time zone of the phone |
| 8 | The phone shows it: Do Not Disturb off, the channel of the message (`pushroute_default` by default) on in the settings of the app, and the battery saver of the maker not stopping the app | An app that was forced to stop in the settings gets nothing until it is opened. Send with `priority: "high"` to wake a phone that sleeps |
| 9 | With the app on the screen: no foreground listener called `suppress()`. In an app with its own `FirebaseMessagingService`: it calls `PushFcm.onMessageReceived` | Your own code hid it: no notification shows then, by design |

Reasons of a rejection that tell what to do:

| Reason | What it is |
|---|---|
| `403 SENDER_ID_MISMATCH` | The service account in the platform is of another Firebase project than `google-services.json` |
| `404 UNREGISTERED`, counted as `gone` | The app was uninstalled, or its data deleted: a new start registers another token |
| `401` or `403` of Google | The service account was deleted, or the Cloud Messaging API is off in the project |
| `the message expired` | `ttlSeconds` was over before it could leave |

It arrives, but:

| What is missing | Where to look |
|---|---|
| The picture | It is an `https` file within the [limits](#pictures-videos-and-sounds) and came in 7 seconds |
| The icon of a button, or the sound | The drawable was taken out by the build: see [R8](#r8). From Android 8 on the sound is the channel's |
| It shows only once the app opens | `Push.initialize` is not in `Application.onCreate`, or the message has normal priority and the phone slept |
| The arrival is not counted | Only the share of devices that the platform picks confirms, and only one registered before the message started counts |
| The tap does nothing | The listener is added in `Application.onCreate`. A button without `url` opens nothing by design |
| A message after its time | One that Android hands over after `ttlSeconds` is not shown. The time is the one of the platform, so the clock of the phone may be wrong |

## Waiting and trying again

Every change is kept on the device until the platform answers, and goes up in the order it was made.

| What happens | What the SDK does |
|---|---|
| No connection, or a server in trouble (5xx) | Keeps everything. Tries again by itself, with growing waits (15 seconds, 1, 5 and then every 15 minutes, each up to half as long again at random, so that the phones a server lost together do not come back together), and each time the app comes to the front, or something changes |
| 429, or a 503 that says for how long | Calls nobody before the time in `Retry-After` is over, and then up to half as long again, at random, so that all the phones do not come back at once. Opening the app does not shorten it, nor does closing it. One minute when it does not say, a day at most |
| 403, a redirection, a page instead of the platform's answer (even with 200), or any other answer that is not the platform's own | A firewall or a proxy: the same as no connection. Nothing is dropped, and a redirection is never followed: it would take the secret of the device to another address |
| 400, 409, 413 or 422 | The platform will never take it: that change is dropped and told, and the rest goes on |
| 401, 404 | Told apart by their code: another proof, the device registered again with everything, or the app refused until it starts again |

Tags go up as `PATCH`. If a network blocks that method, the tags wait and everything else passes.
The system ends an app that is not on the screen. While the app is away and a change waits, the SDK leaves a job to the
system (`PushSyncJob`, the JobScheduler of Android) that sends it once there is a connection, also after the app was
ended, and goes away; there is none while nothing waits. Openings, outcomes and events go with it, or at the next start.

## What a notification looks like

On Android the platform sends data only, and the SDK draws:

| In the message | On the device |
|---|---|
| `title`, `body` | Title and text; the text opens to its full length. |
| `subtitle` | The line next to the app's name (Android has no subtitle). |
| `image` | A large picture when the notification is opened, a thumbnail when closed. A GIF moves on Android 12 and later, and is a still before. |
| `video` | **Android plays no video inside a notification.** The `image` is shown with a play mark, and a tap opens `url`, or else the video in an app that plays it. Without an `image` there is only the text. |
| `largeIcon` | The small picture beside the texts. Cut round, unless it has clear corners, as a crest, or is far from square, as a logo. With an `image` and no `largeIcon`, the thumbnail takes its place. |
| `color` | The accent: the circle behind the small icon, and on some versions the buttons. It wins over the one of the manifest. |
| `buttons` | Up to 3: see [Taps, buttons and replies](#taps-buttons-and-replies). |
| `androidChannel` | That channel, if the app has made it. If not, or with none, the channel of `pushroute.notification_channel` in the manifest, if the app has made it; or else the SDK's own (`pushroute_default`, importance default, no banner), which it makes when first needed. |
| `group` | The notification group. Its summary has the title and the text of the newest notification on the screen, also after one was tapped or swiped away, and a tap on it opens that one and leaves the rest. On Android 6, which would show a group as its summary alone, each message is a notification of its own. Without `group`: see below. |
| `sound` | `default`; `none` for a notification that does not alert; a name is a sound in the app's `res/raw`, used on Android 7 and earlier. From Android 8 on the sound belongs to the channel. |
| `badge` | The notification's number, which launchers that show numbers add up. 0 sets none. |
| `collapseId` | The notification's tag: a later message with the same one replaces the earlier. Without it, the message id. |
| `silent` | No notification: see above. |

**Several with no `group`** go together too, when there are as many as Android would put together by itself: 4 in most versions, and 2 in the
newest. Android's own group opens the app on a tap, with no message opened. The SDK's has a summary like the one of a `group`: it shows the
newest, and a tap on it opens that one, counts that opening alone and leaves the rest. Those of a channel that makes no sound go in another
group, as Android does. One alone has no summary. Notifications that the app or another library shows are never in it.

From 0.7.0 on, a message may also say:

| In the message | On the device |
|---|---|
| `androidVisibility` | What a locked phone shows: `public`, all of it; `private`, that there is one, which is what Android does if nobody says; `secret`, nothing. |
| `androidPublicText`, in `content` | What a locked phone shows instead of the title and the text, with `private`. |
| `androidLines`, in `content` | A list of up to 7 lines, once it is opened. With an `image`, the picture. |
| `androidOngoing` | A swipe does not take it away, nor a tap; a button of it does. From Android 14 on a person may, with the phone unlocked. |
| `androidTimeoutSeconds` | It leaves the screen by itself after that, on Android 8 and later. |
| `androidLocalOnly` | It does not show on the watch. |
| `androidEventAt` | The time it shows, instead of when it arrived. |
| `androidSmallIcon` | A drawable of the app, white on transparent, for the status bar. If the app does not have it, the one of the manifest. |
| `androidTicker`, in `content` | What a screen reader says when it arrives. |
| `androidVibration`, `androidLight` | Only on Android 7.1 and earlier: from Android 8 on, both belong to the channel. |

A message may have a carousel, or be of a chat: see below. The summary of a group hides what its newest notification hides. An app that draws its own finds all of this in
`notification.look`. The drawable of `androidSmallIcon` has to be kept, as the icon of a button: see [R8](#r8).

### A carousel of pictures

From 0.7.0 on, a message with `carousel` shows 2 to 5 pictures, one at a time, once it is opened up. Each has its title below and an
arrow to each side, and there is nothing to do in the app.

- A tap on a picture opens its `url`, or the one of the message if it has none. `event.picture` says which it was.
- An arrow draws the notification again, with no sound and without starting a screen of the app.
- The pictures are cut to 2 to 1 and keep the middle: 800 by 400 pixels is enough. They are fetched before the notification
  shows, in the same 7 seconds as the rest. One that does not come is passed over.
- With fewer than two of them, on Android 6 and with an earlier SDK, the message shows its `image`, which it always has.

### Messages of a chat

From 0.7.0 on, a message with `conversation` shows who writes, with their photo, and on Android 11 and later goes to the place that
the system keeps for conversations. There is nothing to do in the app.

- The messages of a conversation go in one notification, the last 8 of them, unless the message has a `collapseId` of its own.
  `notification.tag` is the same for all of them.
- A button with `"reply": true` answers there, and what was written stays under the messages.
- `image` and `androidLines` do not show. The photo of the person does.
- On Android 11 and later the SDK makes a shortcut of the app for each conversation, which the system asks for. It has the name and the photo, may show
  in the menu of the app's icon, and opens `url`. They all go when the person logs out, when another one
  logs in and with `Push.eraseData()`. They take no place from the shortcuts of the app, and since 0.7.1 they leave a third of all the places free for more of them, 5 of 15:
  from there on the newest conversation takes the place of the oldest one, and a message with no room shows without a shortcut, among the other notifications.
- It makes no bubbles.

### Before the first unlock

From 0.7.0 on. After a restart, and until the person unlocks the phone once, Android starts only the apps that ask for it. For
an alarm that cannot wait, send the message with `androidDirectBoot: true`, and add to the app the library of Firebase for it:

```kotlin
// app/build.gradle.kts, with the BoM of Firebase, which says the version
implementation("com.google.firebase:firebase-messaging-directboot")
```

The SDK does the rest: it shows the notification, with no picture. What opens the app waits for the unlock, and so does what
goes to the platform, such as the arrival. `Application.onCreate` runs then too, so it must not read files or preferences of
the app before the unlock: `UserManager.isUserUnlocked` says it. An app with a messaging service of its own puts
`android:directBootAware="true"` in it.

### Texts that the app has

From 0.7.0 on. A message may name a text of the app, in `strings.xml`, instead of saying it, so that each phone shows it in its
language and the platform needs no translations: `titleKey`, `bodyKey` and `subtitleKey`, with `titleArgs`, `bodyArgs` and
`subtitleArgs` for what goes into it.

```xml
<string name="order_title">Your order %s is on its way</string>
```

`"titleKey": "order_title", "titleArgs": ["7"]` shows "Your order 7 is on its way". The values are texts: use `%s`, or
`%1$s` and `%2$s`, and never `%d`. A character of the key that a name cannot have here counts as `_`. If the app does not have
the text, or it takes other values, the one in `content` shows. A text that nothing else uses has to be kept, as the icon of
a button: see [R8](#r8).

### Once, and not too late

A message that arrives twice is shown once (the SDK remembers the last 100 message ids), and one that
Android hands over after its time to live is not shown. When the message asks for it, the SDK confirms the
arrival to the platform; the platform picks which share of devices is asked. Keys the SDK does not know are
ignored, a key with the wrong kind of value counts as missing, and a malformed payload, or one over 64 KB, is treated
as not being a message of the platform.

### Pictures, videos and sounds

| | |
|---|---|
| Address | `https` only, also after each redirect (up to 5). |
| File | JPEG, PNG or GIF, up to 10 MB, whatever the server says of its length. |
| Size | Up to 40 million pixels; a GIF, 16 million. It is decoded at the size it is shown, never whole. |
| Time | 7 seconds for all the pictures of a message together, from a system that gives the message 20 (10 on Android 6). |

A picture that is late, too large, or no picture at all is left out, and the notification shows without it: a slow
server costs 7 seconds, never the notification. One picture that fails does not take the other with it.

What works well:

- `image`: 1200 by 600 pixels, JPEG, under 300 KB. Android cuts it to about 2 to 1 and keeps the middle.
- `largeIcon`: square, 256 by 256. PNG with clear corners for a crest or a logo, anything else for a face.
- GIF: short, 600 by 300, under 1 MB. People may have animations off, and a watch shows the first frame, so that
  one has to make sense alone.
- `video`: MP4 with H.264, which everything plays.
- A photo taken by a phone may look turned: the orientation written in the file is not applied. Save it upright.

The files of a moving picture and of a carousel stay in the app's cache folder while the notification is on the screen, and go the
next time the app starts or a message arrives. The others are deleted once decoded.

## What the SDK adds to an app

| | Today | Limit, checked on each change |
|---|---|---|
| `core` jar | 283 KB | 288 KB |
| `fcm` aar | 289 KB | 296 KB |

Before R8 shrinks them, and without Firebase, which the app has for its push anyway. `scripts/sizes.sh` checks them after
`./gradlew assembleRelease`; a change over a limit says so in its pull request and moves it here too.

The network: a registration at most once a day when nothing changed, and only with the app on the screen; each change
of the app as one small call, sent when there is a connection. The files are read off the main thread, and nothing
waits for the network at start. The time the start takes and the memory are not measured yet: that needs a device.

## Privacy

The SDK talks only to the address given to `Push.initialize`, and uses no advertising identifier, no location and no
contacts.

### What is sent and when

| What | When | In the form |
|---|---|---|
| A random device id and secret, made by the SDK. Not the advertising id, not any hardware id. | Every call, and never to another address: a redirection is not followed. | Device or other IDs |
| The name and the version of the SDK, as `pushroute-android/0.8.0` | Every call. | App info and performance, Other |
| The Firebase push token | Registration: the first start, a change, and once a day at most. | Device or other IDs |
| That it is Android, the language of the device (or the one the app set), the app's version name, whether notifications are allowed, and whether a screen of the app shows | Registration. | App info and performance, Other |
| The time zone the phone is set to, as `America/Sao_Paulo`. It is a setting and not a place: the location is never read | Registration, and again when it changes. | App info and performance, Other |
| The user id and its proof | `login`, if the app calls it. | Personal info, User IDs |
| Tags and groups | When the app sets them, and only those. | Whatever the app puts in them |
| That a message arrived (its id) | On arrival, only for the messages that ask for it. | App activity, App interactions |
| That a notification was opened: the id of the message, and of the button if it was one | Each tap. | App activity, App interactions |
| The type of the live activities that the app follows, and the id of each one that shows here or was stopped | `Push.Activities`, at an activity's start and when the person stops it; the types once a day at most. | App activity, App interactions |
| That there is a widget of the app on the home screen. Not which one, nor what it shows | When it changes, and once a week. Nothing in an app with no widget placed. | App info and performance, Other |
| An outcome: its name, its value, its id and the id of the last message opened | `trackOutcome`, if the app calls it. | App activity, Other actions; Purchase history if that is what the app tells |
| An event: its name, its properties and a random id | `track`, if the app calls it. | App activity, Other actions; and whatever the app puts in the properties |
| How many seconds ago an opening, an outcome, an event or something with a message inside the app happened, measured by the phone since then, not its date and time | When one waited for a connection. | App activity |
| That a message inside the app was shown or closed, and the id of the button pressed | Once for each. | App activity, App interactions |
| That this device asks for a code for a test device, and nothing more | `testDeviceCode`, if the app calls it, only in a debuggable build. | Not in an app of the store |

For an activity that your backend shares among many people, the phone also tells Firebase, and not the platform, that it listens to it: a topic with the ids of the app and of the activity.

Never sent: **what a person writes in a reply**, the names given to `Push.InApp.trigger`, the links and the `data` of a message, what was done in the app
beyond the above, a notification that was taken away, the location, the contacts, the model of the phone. Do not put
anything personal in the name or the id of an outcome, nor in an event.

The pictures of a notification are fetched from the addresses in the message, which whoever sent it chose. That
server sees the IP address and that something called `pushroute-android`, with the version of the SDK, asked, and no id. The platform also sees the
IP address of each call, as any server does.

### What is kept on the device

In `noBackupFilesDir/pushroute/`, private to the app and outside its backups, so that a restore on another
phone does not bring this phone's identity:

- `state.json`: the device id, tags, groups, user id, the changes not sent yet (which may include a login
  proof until it is sent), the language, the switch, the last push token registered, and the id of the last message
  opened with its moment; whether a registration was ever tried; the time zone last registered, when the groups and tags taken away lately were, and until when the
  server asked to wait. Versions 0.1 and 0.2 read the file of this one, and the other way round.
- `live.json`: the types of live activities the app follows, and up to 50 activities with the last thing the backend said of each. One for a
  person also has their user id, and goes from the screen when they leave.
- `widgets`: whether the platform was told that there is a widget, of which device, and until when that is good.
- `inapp.json`: the messages inside the app that are for this device, and how many times and when each was shown. Their
  pictures are in the cache, for 30 days.
- `secret`: the device secret, 32 random bytes that prove to the platform which installation calls. It is
  encrypted with AES-256-GCM under a key made in the Android Keystore (alias `pushroute.device`), which
  never leaves the keystore. **Fallback:** on a device whose keystore fails, the secret is kept in the same
  file without encryption, and the SDK logs a warning. A secret that can no longer be read (for instance
  after a system restore that brought the file without the key) makes the SDK start again as a new device,
  with the tags and groups it had.
- `seen`: the ids of the last 100 messages.
- `clock`: what time it was at the platform in one of its last answers, and what the clocks of the phone said then.
- `clicks`: up to 10 taps and replies that no listener has had yet, for a week. Encrypted under the same key, and not
  written at all where the keystore fails.
- `farewells`: only while the server of another app that this one was before has still to erase the device: its address, public key,
  id and secret, and since when, encrypted as `secret` is. It is told only once the new app has registered the phone. After 30 days without an answer it goes, the next time that the app runs.
- `chosen-app`: only when `Push.initialize` got another app than the manifest names, and its server did not refuse it: the id, the public key and the address of both.
- `own-links`: an empty file, there while the last `opensLinks` that the app gave is false.

And in `cacheDir/pushroute/`, the moving pictures and the carousels of the notifications on the screen. The system keeps a shortcut for each
conversation, with the name and the photo of who writes, until the person logs out, another one logs in or `Push.eraseData()`.

The platform keeps only a hash of the secret.

`Push.eraseData()` deletes all of it but `seen`, `own-links`, `chosen-app`, `farewells` and the pictures still on the screen, and leaves a new secret that the
platform does not know.

### The form of the store

For the Data safety form of Google Play, the last column of the table above says where each thing goes. All of it is
collected, none is for advertising, and the person can ask to delete it with `Push.eraseData()`.

The table is checked against the code: `PrivacyTest` lists every field and header the SDK sends, and a field added to
the SDK fails it until this section, and these answers, say it too. Read this section again before each release, and
change the app's form when it changes.

It goes encrypted when `baseUrl` is `https`, which it has to be in production. Whether the data is "shared"
depends on who runs the platform: run by the app's own company or on its behalf, Play does not call it sharing.

The time zone is not Location in that form: it is a setting of the phone, as the language is, and says neither where it is
nor in which country. Firebase, which the SDK depends on, collects what its own documentation says: the table does not
cover it, so add what Google's own page for the form says of Cloud Messaging. The SDK asks for no permission beyond the two
in the manifest.

## What differs between iOS and Android

The same calls do the same on both, but for this:

| | iOS | Android |
|---|---|---|
| Names | `onClick`, `onForeground`, `onChangeRefused`, `addObserver` | `addClickListener`, `addForegroundListener`, `addRefusalListener`, `addStateListener` |
| A tap opens the link by itself | Only with `opensLinks: true` | Unless `opensLinks = false` |
| `initialize` again with other options | Taken at once | `opensLinks` at once; `tokenOnlyWhenAllowed` in the next start |
| `eraseData()` | Waits for the server, and throws when it cannot be reached | Returns at once, and the server is told when there is a connection |
| `deviceId` after it | `nil` | The id the next device will have |
| A refused login | Shows as the user, with `.needsProof` | Shows as nobody, with `REFUSED` |
| A reply before there is a handler | Waits as long as the process lives | Waits for a week, encrypted, also if the process ends |
| Silent messages | To `onSilent`, without `collapseId` | To `addSilentListener` |
| Live activities | `Push.LiveActivities`, or `Push.Activities`; a widget of the app draws them | `Push.Activities`, from 0.7.0 on; the SDK draws them, or the app with `setDrawer` |
| Widgets drawn again | The app adds `.pushHandler` to them; before iOS 26 the message wakes the app | The message wakes the app: nothing to add |
| A carousel | An extension of the app shows it, from the SDK | The SDK shows it: nothing to add |
| `setBadge` | Sets the number on the icon | Does nothing and answers false: the launcher counts the notifications on the screen |
| What is read back right after `initialize` | What the last launch left | Nothing for a moment, while the files are read |

And a message says some things that only one of them can do. What does nothing is ignored: the rest of the message shows.

| In the message | iOS | Android |
|---|---|---|
| `largeIcon`, `color`, `androidChannel` | Nothing | The picture beside the texts, the accent and the channel |
| `audio` | A sound to play inside the notification | Nothing |
| `category`, `iosInterruptionLevel`, `iosRelevanceScore` | The buttons of the app's own, how much it interrupts and its place in the summary | Nothing |
| `subtitle` | A line below the title | Beside the name of the app |
| `video` | Plays inside the notification | Shows the `image`; a tap opens the video, if the message has no `url` |
| `"destructive": true` in a button | Red | As the rest |
| `badge` | The number on the icon; 0 takes it away | The number that the notification adds, in launchers that show one; 0 does nothing |
| `sound` | A file of the app | From Android 8 on, the sound is the one of the channel |

## From an earlier version

### 0.8.0

Change the version: every call of 0.7.0 is there, and what it kept on the phone is still good. New: a message may be
[the card of Google Play to review the app](#messages-inside-the-app), which whoever writes the messages turns on in the console. The SDK brings
`com.google.android.play:review` for it.

### 0.7.0

**First, see that the code and the manifest name the same app.** 0.6.0 took the first app id, key and address that it got in each start, and
ignored the others with a warning in the log. An app whose manifest is right and whose JavaScript, Dart or Kotlin names another app, or
another key, worked all the same. Now what the code says wins, once its server says that it has that app: **if it exists, the phones move to it, as
new devices**, and leave the other. If its server refuses it, or does not answer, the phone goes on as it was and the log says so.
That needs the entries of the manifest: 0.6.0 did not keep the key of its app, so **with no entries in the manifest, a build that names another app id
takes the phone there at once, even if that id is wrong**, and the device, its tags and its person are lost, as in 0.6.0. Look in the log of
0.6.0 for "initialize was called again with another app id, key or address", and correct that before you update. More in
[Setting up](#setting-up).

The rest is the same: every call of 0.6.0 is there, and what it kept on the phone is still good. New:

- `Push.Activities`: [live activities](#live-activities).
- More looks of a notification, that the message says: see [What a notification looks like](#what-a-notification-looks-like).
- Messages with `androidDirectBoot` show [before the first unlock](#before-the-first-unlock).
- Texts of the app by their key: see [Texts that the app has](#texts-that-the-app-has).
- `Push.Notifications.createChannel` and the calls next to it: see [Channels](#channels).
- The backend can have [the widgets](#widgets) of the app drawn again.
- [A carousel of pictures](#a-carousel-of-pictures) and [messages of a chat](#messages-of-a-chat).

Every change is in [CHANGELOG.md](../CHANGELOG.md).

### 0.6.0

Change the version: the calls of 0.5.0 are the same, and what it kept on the phone is still good. New: `Push.track`, for the events of the
app. Several notifications with no `group` have a summary of the SDK, whose tap opens the newest: an app that reads its own notifications finds
them in the group `pushroute.loose` or `pushroute.loose.quiet`. Every change is in [CHANGELOG.md](../CHANGELOG.md).

### 0.5.0

The library has another group and another home, `https://maven.pushroute.dev`: `pushroute:pushroute-fcm` is
`dev.pushroute:pushroute-fcm`, and `pushroute:pushroute-core` is `dev.pushroute:pushroute-core`.

1. Change the group and the version wherever the app names them, also in a version catalog, in `exclude`, in the
   `includeGroup` of a repository and in the `substitute` of an `includeBuild`.
2. Put the line of the new repository ([Install](#install)) where the one of GitHub Packages was, and take away its token, if
   nothing else uses them.
3. Leave no `pushroute:` in the build. To Gradle they are two libraries, so it does not replace the old one with the new
   one, and with both the build fails with `Duplicate class pushroute...`. If another library brings the old one,
   update that library, or `./gradlew app:dependencies` tells which one it is.

The code does not change: the package is still `pushroute`, and so are the names of the manifest and of the resources.
What the SDK kept on the phone is still good, and the device stays the same one.

Every call of 0.4.0 is the same; [CHANGELOG.md](../CHANGELOG.md) lists what is new, and
what an app or a wrapper for another framework may use:

- The app may be on Kotlin 1.9, `compileSdk` 34 and older build tools: the SDK no longer forces them up.
- `Push.initialize(context)` from the manifest, and the SDK starting by itself with it.
- Callbacks for what took coroutines: `Push.synced(timeout) { }`, `Push.deviceId { }`; and `Push.isInitialized`,
  `Push.setLogListener`, `Push.Notifications.openSettings`, `PushFcm.onNewToken(token)`.
- `Push.Notifications.clearAll(context)` and `Push.Notifications.setBadge(count)`, as on iOS.
- What waits goes up without the app being opened again. The manifest gets one more service, `PushSyncJob`.
- A silent message that waited for its listener reaches it on a background thread, as the others do.

### 0.4.0

Change the version of the library. The calls of 0.3.0 are the same, what it kept on the phone is still good, and nothing has to be
moved. New:

- [Messages inside the app](#messages-inside-the-app): `Push.InApp`. The ones for "the app opens" show without a line of code,
  so call `pause()` on the screens where nothing should come up. When somebody logs out, or another person logs in, the ones that
  were theirs leave the phone.
- The platform knows whether somebody opened the app or a message started it. A message that arrives no longer counts as using
  the app, so "last seen" in the console may be earlier than before, and is right.

### 0.3

It has another name: `pushplatform:pushplatform-fcm` is `pushroute:pushroute-fcm`, the package `pushplatform` is `pushroute`,
and so are the names of the manifest and of the resources. The calls are the same. What the SDK keeps has another name too:
an app that had 0.2 or 0.1 registers as a new device, and what was waiting is lost. Nobody had published one.

From 0.2, these behave in another way:

- The time zone goes up with the registration.
- What a call changes shows when the call returns, in `Push.state` too. It used to show a moment later.
- Leaving a group, or removing a tag, that does not show in the app is sent, once a day for each.
- A tag over the limits is ignored with a warning, and the rest of the tags go. The server used to refuse them all, and the
  refusal listener was told. An outcome over 10^9 is ignored too, and so is a language over 35 characters, which used to be cut.
- `requestPermission()` after `eraseData()` registers the device again.
- `logout()` with nobody logged in does not end the credit of the last message opened.
- A login refused for lack of a proof is tried again at the next start, when there is a provider.
- A tap or a reply with no listener waits for a week instead of as long as the process, and `eraseData()` forgets it.
- The token is registered also while the switch of `optOut()` is off, but with `tokenOnlyWhenAllowed`.
- A 429 is waited for as long as it asks.
- `synced()` waits 30 seconds by default, and not 10.
- Swiping away a notification of a group brings its summary up to date. For that the system may start the app for a moment.

From 0.1, besides:

- A button with no `url` no longer opens the app: it only answers, and the app is told in the background. For such
  a tap `event.url` is null; it used to be the link of the message, which is still in `event.notification.url`.
- A link with a scheme that could do harm (`intent:`, `javascript:`... see [Links](#links)) is dropped: the app does
  not get it and nothing opens.

## Tests

```
./gradlew test
```

`core`: plain JVM tests with a fake server that answers as the platform's contract says. `fcm`: Robolectric
tests that draw real `Notification` objects, fetch pictures over real sockets, and drive the activities and the
receiver.

Against a server of the platform on one machine:

```
PUSH_SERVER=http://localhost:8081 ./gradlew test
```

The code of this guide is compiled with the tests of `fcm`, and the proofs of the backend are made with `node`, `go` and
`python3`, whichever there is; `PUSH_TEST_PYTHON` names a Python that has PyJWT.

What a server does not have yet is skipped, and says so. Each run makes apps of its own there (`sdk-android-...`) and leaves them, with no devices. `PUSH_ADMIN_KEY` is the
key that makes them in `core`, if it is not the local default. The HTTP client of a desktop JVM refuses
`PATCH`, so these tests lift that for themselves: they show what the SDK and the server say to each other, not
what Android's client does. That is for the ones on a device or an emulator:

```
./gradlew :fcm:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.pushServer=http://10.0.2.2:8081
```

Every Monday, the workflow `devices` runs these on emulators of the versions the SDK is tested on:

| Version | API level | |
|---|---|---|
| Android 6 | 23 | The oldest the SDK supports |
| Android 17 | 37 | The current one |
| The next beta | 38 | Reported, but it does not fail the run |

The SDK supports every version from Android 6; the ones between are not run each week.

Without the argument the tests that need a server are skipped. `LookTest` draws one notification of each kind. To
look at them, install it and run it by hand (Gradle takes the app away at the end, and the pictures with it):

```
./gradlew :fcm:installDebugAndroidTest
adb shell am instrument -w -e shots true -e class pushroute.LookTest pushroute.test/androidx.test.runner.AndroidJUnitRunner
adb exec-out run-as pushroute.test cat files/shots/1-picture.png > 1-picture.png     # and the rest of the folder
```

## License

Apache 2.0. See [LICENSE](../LICENSE). To change something, or to report a problem: [CONTRIBUTING.md](../CONTRIBUTING.md) and
[SECURITY.md](../SECURITY.md).
