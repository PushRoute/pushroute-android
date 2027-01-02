# Changelog

Every change of the public API of `pushroute-fcm` and `pushroute-core`. A call that exists keeps working: what is
replaced is deprecated first, never removed in the same version. The [guide](docs/guide.md) has the how; this file has the what, for
apps and for the wrappers of other frameworks (React Native, Flutter) that follow the SDK.

## 0.8.0 (not published yet)

### Added

- **Reviews**: a message inside the app may be the card of Google Play to review the app, with nothing to add in the app. Google decides whether
  it shows. The SDK asks once in 120 days at most. `InAppMessage.asksForReview` says that it is one of these: its texts are empty and its `form` is
  `CARD`, so a `when` over it goes on compiling. A wrapper passes it on.
  **It was not tried with the real card of Google Play yet**, only in tests that stand in for it.
- `pushroute-fcm` brings a new library, `com.google.android.play:review` 2.0.2, about 180 KB before R8. An app may take it out of its build:
  then no message asks for a review. The `fcm` aar is 289 KB, and its limit goes from 288 KB to 296 KB.

## 0.7.1 (2027-01-02)

### Fixed

- `Push.state` and its listeners always end with the last state. When the server answered very fast, they could stay with a change
  as pending, or with a login as `LOGGING_IN`, until something else changed. The server had it all.
- The shortcuts of the conversations leave a third of the places that Android gives to an app free, 5 of 15. They could take them all, and
  then `addDynamicShortcuts` of the app threw.

## 0.7.0 (2027-01-02)

### Changed

- **`Push.initialize` called again with another app id, key or address goes on with it**, once its server says that it has that app. It was
  ignored, with a warning, until the app started again, so **an app whose code and manifest disagree changes of app with this version**: see
  that both say the same before updating. If that server refuses the app id or the key, or does not answer, the phone goes on being of the app it was
  of, with its tags, groups and person, and the log says why; the same holds for a new build that names another app, but not for
  one that updates from 0.6.0 with no entries in the manifest: 0.6.0 did not keep the key of its app, so the phone goes straight to the app of the new
  build, as it did in 0.6.0, and another app id leaves the device, its tags and its person behind even if it is wrong. What is asked for
  meanwhile waits for the answer, 10 seconds at most. Another app id is a new device with nothing of the last one, which is erased from the
  app it was of once the new one has registered the phone. It is said again for up to 30 days to a server that does not answer, and neither the
  rest nor `Push.eraseData()` waits for it. The app given in code then wins over the one of the manifest also when a message or a tap
  starts the app, until the manifest changes. A wrapper whose options name another app than the manifest now gets the one of the options.
- What happened with a message inside the app says how many seconds ago it was when it waited for a connection, as an opening and an
  outcome do.
- A tap on a notification with `androidOngoing` does not take it away. One of its buttons does.
- The summary of a group has the visibility, the small icon and the rule about the watch of its newest notification.

### Added

- **Live activities**: a notification that the backend starts, updates and ends, also with the app closed, as a match or an order on its
  way. Since Android 16 the system may raise it as a Live Update. They need a platform that has them for Android; with an older one nothing shows.
  A wrapper passes on `follow`, `unfollow`, `show`, `stop` and `arePromoted`.

  | Call | What |
  |---|---|
  | `Push.Activities.follow(type: String)`, `unfollow(type: String)` | The backend may start live activities of a type here, also with the app closed. Needs a platform that has them for Android; with an older one nothing shows. |
  | `Push.Activities.show(id: String)`, `stop(id: String)` | Shows one that the person asked for, or takes it away for good. |
  | `Push.Activities.setDrawer(drawer: LiveActivityDrawer?)` | `LiveActivityDrawer.draw(context, activity: LiveActivity, builder: Notification.Builder): Notification?`, for an app that draws its own. |
  | `Push.Activities.arePromoted: Boolean` | Whether Android raises them as Live Updates on this phone. |
  | `LiveActivity`, `LiveActivityProgress`, `LiveActivityButton` | What the backend says of an activity. |
  | `LiveActivityReceiver` | A receiver in the manifest of the library. Not for the app to call. |
- **Widgets that the backend has drawn again**: a message with `refreshWidgets` asks the widgets of the app to update, those of Glance too.
  There is no call for it. The SDK tells the platform whether there is a widget on the home screen. Such a message does not go to the silent
  listeners. A wrapper has nothing to pass on.
- **A carousel of pictures**: a message with `carousel` shows 2 to 5 pictures, each with its title and its link, that a person goes through
  without opening the app. `ClickEvent.picture` says which one was tapped and `PushNotification.carousel` has them all, as `PushPicture`.
  A wrapper passes on `picture`.
- **Messages of a chat**: with `conversation`, the notification shows who writes, their photo and the messages before, among the
  conversations of Android 11 and later. `PushNotification.conversation` has it, as `PushConversation` with a `PushPerson`. `PushNotification.tag` is one for
  each conversation. A wrapper has nothing to pass on.
- A message may say what a locked phone shows (`androidVisibility`, `androidPublicText`), a list of lines (`androidLines`), that
  the notification stays (`androidOngoing`) or leaves by itself (`androidTimeoutSeconds`), that it is not for the watch
  (`androidLocalOnly`), the time it shows (`androidEventAt`), its small icon (`androidSmallIcon`), what a screen reader says
  (`androidTicker`) and, for Android 7.1 and earlier, the vibration and the light. The SDK does all of it: an app or a wrapper has
  nothing to pass on.
- A message may name a text of the app instead of saying it: `titleKey`, `bodyKey` and `subtitleKey`, with `titleArgs`, `bodyArgs` and
  `subtitleArgs`. The SDK looks in the string resources, in the language of the phone, and shows the text of the message if there
  is none. `title`, `body` and `subtitle` of a `PushNotification` in the listeners are the ones that it shows. A wrapper has nothing to do.
- A message with `androidDirectBoot` shows before the first unlock after a restart, in an app that adds
  `com.google.firebase:firebase-messaging-directboot`. Without that library nothing changes. A wrapper has nothing to pass on.
- `PushNotification.look`, a `PushLook` with all of that, for an app that draws its own.
- `PushVisibility`: `PUBLIC`, `PRIVATE` and `SECRET`.
- Notification channels. `Push.Notifications.createChannel(context, PushChannel)` answers whether it is there; `deleteChannel(context, id)`,
  `createChannelGroup(context, id, name, description?)` and `deleteChannelGroup(context, id)`. A `PushChannel(id, name)` has
  `description`, `importance` (`PushImportance`: `NONE`, `MIN`, `LOW`, `DEFAULT`, `HIGH`), `group`, `sound`, `vibrates`, `vibration`,
  `light`, `badge`, `visibility` and `bypassDnd`. A wrapper has to pass on these four calls: iOS has no channels.

### Fixed

- A message with a short `ttlSeconds` shows on a phone whose clock is ahead, and one after its time does not show on a phone whose
  clock is behind. The SDK compares with the time that the answers of the platform say.

## 0.6.0 (2027-01-01)

### Added

- **Events**: `Push.track(name, properties)` says that something happened in the app, for the journeys of the platform, with up to
  20 properties. It is kept with no connection and counted on the day it happened, and a retry counts once. An event that the
  platform refuses, or one too many for the day, is dropped with a line in the log, and nothing else waits for it.

### Fixed

- **A tap on several notifications that Android shows as one opens the newest message, and counts.** Without `group`, Android put them in a
  group of its own, whose tap only opened the app. Now they have a summary of the SDK, as those with a `group` have: the tap opens the newest and leaves the
  rest. One alone looks as before, and nothing changes for messages with a `group`. An app that reads its own notifications finds the group
  `pushroute.loose`, or `pushroute.loose.quiet`, in those that had none.

## 0.5.0 (2026-12-30)

### Another group, in our own repository

`pushroute:pushroute-fcm` and `pushroute:pushroute-core` are `dev.pushroute:pushroute-fcm` and
`dev.pushroute:pushroute-core`. They come from `https://maven.pushroute.dev`, with no token, and no longer from GitHub
Packages, where 0.3.0 and 0.4.0 stay. An app adds one line for the repository. The Kotlin package is still `pushroute`:
no code changes. An app must not have both groups: the build fails with duplicate classes. A wrapper has to change the
group in the same version in which it asks for 0.5.0, and tell its apps to add the line: a library cannot bring its repository.
How: "From an earlier version" in the guide.

### What comes with each version

Each module has its list of parts, `<artifact>-0.5.0-cyclonedx.json` (CycloneDX 1.6), signed like the other files, and every file a
provenance attestation of the workflow that built it: `gh attestation verify <file> --repo PushRoute/pushroute-android`.

### Fixed

- On Android 6 every message of a group can be seen. The phone showed a group as its summary alone, with only the
  newest message; there each message is now a notification of its own, without a group.
- A message inside the app for a person who logs in as the app starts stays on the screen. The notice that somebody
  else uses the app could arrive after their message was shown, and took it away.
- A state listener always ends with the newest state. When the app changed something while the SDK was busy, the
  two could be told in the wrong order, and the listener kept the older one until the next change.
- `eraseData` right after a registration whose answer was lost reaches the platform. The SDK took the device for one that the
  platform had never seen, and told it nothing.
- `eraseData` while the platform was forgetting the device leaves a new identity, as always.
- `eraseData` also deletes the pictures of the messages inside the app, which stayed in the cache for 30 days.
- An app with a part that runs before the phone is unlocked for the first time stays the same device. The SDK could not read
  its files yet, and began again as another one; now it waits for the unlock.
- A keystore that fails for a moment does not make the SDK start again as a new device: it tries twice more.
- `requestPermission` called while the app was away, when Android shows nothing, no longer keeps the next question from showing.
- A message inside the app whose button was pressed as the phone turned does not come back in the new screen, and a picture that
  comes late does not go into another message.
- How many times a message inside the app was shown is not lost when two parts of the SDK write it at the same moment.
- A button whose id is `-` no longer takes the place of the tap on its notification.

### Added

- An opening or an outcome that waited for a connection says how many seconds ago it happened (the header `X-Ago`), so
  the platform counts it on the day it happened. It is measured by the clock that keeps counting while the phone sleeps
  (from Android 7; before it, and after a restart of the phone, by the phone's time). A platform without the header
  counts it when it arrives.
- `pushroute.notification_channel` in the manifest: the channel, made by the app, of the messages that name none. The README
  says how to get a banner, which the SDK's own channel does not show.

All of them static on Java (`@JvmStatic`), with callbacks that are Java interfaces (`fun interface`), called once,
on the main thread unless it says otherwise.

| Call | What |
|---|---|
| `Push.initialize(context: Context): Boolean` | Reads `pushroute.app_id`, `pushroute.app_key`, `pushroute.base_url` and, optional, `pushroute.token_only_when_allowed` from the `<meta-data>` of the app's manifest. False, with an error in the log, when one is missing; nothing starts then. An id written as a number is read as its text. |
| `Push.isInitialized: Boolean` | Java: `Push.isInitialized()`. True once `initialize` ran, by the app or by the SDK from the manifest. |
| `Push.synced(timeoutMillis: Long = 30_000, callback: SyncedCallback)` | The suspending `synced` for Java and bridges. `SyncedCallback.onSynced(synced: Boolean)`. Java: `Push.synced(cb)` and `Push.synced(30_000L, cb)`. |
| `Push.deviceId(callback: DeviceIdCallback)` | `DeviceIdCallback.onDeviceId(deviceId: String)`, once the SDK has read it; asked before `initialize`, it waits for it. The property `Push.deviceId` stays. |
| `Push.setLogListener(listener: LogListener?)` | `LogListener.onLog(level: LogLevel, message: String)`, for each line written to Logcat at the level of `setLogLevel`. Called on the thread that writes it, not the main one. Null takes it away. |
| `Push.testDeviceCode(): TestDeviceCode` (suspending, Kotlin only) | A code that a member of the team types in the console to add this device to the test devices of the app. Only in a debuggable build: anywhere else it throws `TestDeviceCodeException` and sends nothing. A platform without this call refuses it, with `Reason.REFUSED`. |
| `Push.Notifications.clearAll(context: Context)` | Takes off the screen the notifications that came through the platform, with the summaries of their groups. The app's own stay. |
| `Push.Notifications.setBadge(count: Int): Boolean` | As on iOS, where it sets the number on the icon. Android has no such number: it does nothing and answers false. |
| `Push.Notifications.openSettings(context: Context): Boolean` | Opens the system's settings of the app's notifications (Android 8 and later), or of the app. False when the phone has no such screen. |
| `PushFcm.onNewToken(token: String)` | The same as `onNewToken()`, so that `FirebaseMessagingService.onNewToken(token)` can pass it on as it comes. |
| `PushSyncJob` | A `JobService` in the manifest of the library. Not for the app to call. |

New entries of the manifest, all optional: `pushroute.app_id`, `pushroute.app_key`, `pushroute.base_url`,
`pushroute.token_only_when_allowed` (boolean) and `pushroute.sync_job_id` (integer, default `1347769160`).

### Changed

- `initialize` in a second process of the app says in the log that it should be called only in the main one.
- Every call says the version of the library, in `User-Agent: pushroute-android/0.5.0`. Nothing of the phone nor of the app goes with it.
- Receipts wait like the rest: the arrival of a message, when the platform asks for it, is kept and sent after a wait
  or without connection, like openings and tags, and is said once per message.
- A second `initialize` with another `tokenOnlyWhenAllowed` (not only another app) says in the log that it is ignored in this
  run, as in the framework SDKs, which keep the new options for the next start.
- `opensLinks` given in code counts also when the SDK had started from the manifest, and is kept for the next start, so that a
  tap that starts the app does the same. `pushroute.open_urls` set to false in the manifest wins over it, as before.
- A 2xx whose body is not JSON (a proxy's page, a sign-in page) is taken as no connection: the change stays and goes up
  later, as the README says, instead of being taken as done.
- Another `appId` starts from nothing, as a new device, as on iOS; the same app at another `baseUrl` (a build moved to
  another environment, with the same version) registers there at once and sends again the tags, groups and login the old
  address had confirmed. Before, the notes of the old one were kept and the SDK could wait up to a day to register.
  The notes keep the app id and the address from now on; notes of earlier versions are taken as this app's.
- `initialize` called with a screen already showing knows that the app is on the screen: foreground listeners are asked,
  the registration says the app is open, and the messages inside the app may show. Before, the SDK believed the app was in
  the background until it left the screen and came back. A provider of the SDK, `pushroute.ScreensProvider`, counts the
  screens from the start of the process; it holds no data and is not exported.
- **The SDK starts by itself** when the manifest has the three entries above and a message of the platform, a new
  token, or a tap on a notification or one of its buttons starts the app before its code called `initialize`. Without
  the entries nothing changes. A wrapper should put the configuration in the manifest: an `initialize` called later
  from JavaScript or Dart with other options is ignored, as every second call is, but for `opensLinks`.
- **What waits goes up without the app being opened again.** While the app is away and changes wait, the SDK schedules
  a job of the system with a network constraint, which sends them and goes away. None while nothing waits or the app
  is on the screen. The manifest gets the service `pushroute.PushSyncJob` (not exported, `BIND_JOB_SERVICE`).
- **Waits after no answer are spread:** each of 15 s, 1, 5 and 15 min is up to half as long again, at random.
- **A silent message that waited for its first listener** is handed to it on a background thread, as every other
  silent message is. It used to run on the thread that added the listener, often the main one.

### Compatibility

What an app needs went down; nothing went up.

| | Before | Now |
|---|---|---|
| Kotlin of the app | 2.2 or later (metadata 2.3) | 1.9 or later (language and API 2.0, standard library 2.0.21) |
| `compileSdk` of the app, and AGP | 36, AGP 8.9.1 (from androidx.core 1.18) | 34 (androidx.core 1.13.1) |
| kotlinx-coroutines | 1.11.0 | 1.9.0 |

These are floors: Gradle gives the app the newest that it or any of its libraries asks for.

## 0.4.0

Messages inside the app: `Push.InApp`, `InAppMessage`, `InAppButton`, `InAppButtonEvent`, `InAppDisplayListener`,
`InAppButtonListener`. See "From an earlier version" in the guide.

## 0.3.0

The package, the Gradle group and the resources are `pushroute` (they were `pushplatform`). See the README.
