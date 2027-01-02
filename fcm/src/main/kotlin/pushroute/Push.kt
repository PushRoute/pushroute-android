package pushroute

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import com.google.firebase.messaging.FirebaseMessaging
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import pushroute.core.HttpTransport
import pushroute.core.InAppStore
import pushroute.core.Inbox
import pushroute.core.KnownApp
import pushroute.core.Platform
import pushroute.core.PushEngine
import pushroute.core.ServerClock
import pushroute.core.UrlConnectionTransport

/**
 * The SDK. Every call is safe from any thread, returns at once, and may come
 * before [initialize]: what it changes is kept and applied in order.
 */
public object Push {
    private val lock = Any()
    // It holds the application's context, never a screen's, so nothing leaks.
    @SuppressLint("StaticFieldLeak")
    @Volatile internal var runtime: Runtime? = null
    /** What was asked for before [initialize]. */
    private val early = ArrayList<(PushEngine) -> Unit>()
    @Volatile private var proofs: LoginProofProvider? = null
    private val main = Handler(Looper.getMainLooper())
    private val states = MutableStateFlow(PushState.UNKNOWN)
    private val stateListeners = CopyOnWriteArrayList<StateListener>()
    private val refusalListeners = CopyOnWriteArrayList<RefusalListener>()
    /** Refusals that happened before the app had a listener for them. */
    private val earlyRefusals = ArrayList<RefusedChange>()
    @Volatile private var logListener: LogListener? = null
    /** For the callbacks of the calls made without coroutines, which may come before [initialize]. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        PushLog.sink = { level, message ->
            when (level) {
                LogLevel.ERROR -> Log.e(TAG, message)
                LogLevel.WARN -> Log.w(TAG, message)
                LogLevel.INFO -> Log.i(TAG, message)
                else -> Log.d(TAG, message)
            }
            try {
                logListener?.onLog(level, message)
            } catch (error: RuntimeException) {
                // Not to the log: that would call the listener again.
                Log.e(TAG, "the log listener of the app threw ${error.javaClass.simpleName}")
            }
        }
    }

    /**
     * Call it in `Application.onCreate`, so that it has run when a message starts
     * the app with no screen. It does no work on the calling thread. A second call with the same
     * changes nothing, but for [PushOptions.opensLinks].
     *
     * With another [appId], [appKey] or [baseUrl], as from a menu that changes the environment, the SDK asks that server first, and
     * goes on with those once it says that it has that app. What is asked for meanwhile waits for the answer, ten seconds at most.
     * If it refuses them, or does not answer, the phone goes on being of the app it was of, with all it had, and the log says so:
     * the next call, or the next start, asks again. Another [appId] starts from nothing: a new device with no tags, no groups and
     * nobody logged in. The device of the app before is erased from its server once this one has registered the phone.
     *
     * @param appKey the public key of the app, never its server key.
     * @param baseUrl where the platform is, as in "https://api.pushroute.dev".
     */
    @JvmStatic
    public fun initialize(context: Context, appId: String, appKey: String, baseUrl: String): Unit = initialize(context, appId, appKey, baseUrl, PushOptions())

    /** The same, with what the app chose: see [PushOptions]. */
    @JvmStatic
    public fun initialize(context: Context, appId: String, appKey: String, baseUrl: String, options: PushOptions) {
        start(context, Config(appId, appKey, baseUrl), UrlConnectionTransport(), null, options)
    }

    /**
     * The same, with what the manifest of the app says, inside `<application>`:
     *
     * ```xml
     * <meta-data android:name="pushroute.app_id" android:value="my-app" />
     * <meta-data android:name="pushroute.app_key" android:value="pk_..." />
     * <meta-data android:name="pushroute.base_url" android:value="https://api.pushroute.dev" />
     * <!-- Optional, as PushOptions(tokenOnlyWhenAllowed = true). -->
     * <meta-data android:name="pushroute.token_only_when_allowed" android:value="true" />
     * ```
     *
     * With those entries the SDK also starts by itself when a message, a new token or a tap on a
     * notification starts the app before any code of it called [initialize]: what a framework such as
     * React Native or Flutter does, whose code runs only once a screen shows. It says nothing about
     * [PushOptions.opensLinks]: what the app gave the last time, also in an earlier start, goes on. So does
     * another app that it gave to the [initialize] with an app id, until the manifest itself changes.
     *
     * @return false when an entry is missing or empty: nothing is started, and the log says which.
     */
    @JvmStatic
    public fun initialize(context: Context): Boolean {
        val (config, options) = ManifestConfig.read(context) ?: return false
        start(context, config, UrlConnectionTransport(), null, options, opensLinks = null)
        return true
    }

    /** True once [initialize] has been called in this process, by the app or by the SDK from the manifest. */
    @JvmStatic
    public val isInitialized: Boolean get() = runtime != null

    /** From a part of the SDK the system started: a message, a token, a tap. Quiet when the manifest has no entries. */
    internal fun startFromManifest(context: Context) {
        if (runtime != null) return
        val (config, options) = ManifestConfig.read(context, quiet = true) ?: return
        start(context, config, UrlConnectionTransport(), null, options, opensLinks = null)
    }

    /** [opensLinks] is null when only the manifest spoke, which does not have it. */
    internal fun start(
        context: Context, config: Config, transport: HttpTransport, platform: Platform?, options: PushOptions = PushOptions(),
        opensLinks: Boolean? = options.opensLinks,
    ) {
        // Written once the lock is free: the listener of the log is code of the app, which may wait for a thread that calls the SDK.
        var line: (() -> Unit)? = null
        synchronized(lock) {
            val before = runtime
            val app = context.applicationContext
            val asked = Setup(config.trimmed(), transport, platform ?: before?.setup?.platform ?: FirebasePlatform(app), options, isChosen = opensLinks != null)
            if (before == null) {
                secondProcess(app)?.let { line = { PushLog.warn("initialize was called in $it, a second process of the app: call it only in the main one, as both would use the same files") } }
                run(Runtime(app, asked), opensLinks)
                return@synchronized
            }
            // The SDK may have started from the manifest, before the code of the app could say it.
            if (opensLinks != null && opensLinks != before.opensLinks) before.chooseLinks(opensLinks)
            if (before.config == asked.config && before.setup.options.tokenOnlyWhenAllowed != options.tokenOnlyWhenAllowed) {
                line = { PushLog.warn("initialize was called again with other options: ignored in this run") }
            }
            // What the code of the app gave wins over the manifest, whichever comes last.
            if (opensLinks == null || before.goesOn(asked)) return@synchronized
            if (change(before, Runtime(app, asked, before))) line = ::saysItGoesOn
        }
        line?.invoke()
    }

    /** Inside the lock. */
    private fun run(new: Runtime, opensLinks: Boolean?) {
        opensLinks?.let(new::chooseLinks)
        runtime = new
        new.tell { it.proofProvider = proofs }
        early.forEach { new.tell(command = it) }
        early.clear()
    }

    /** From one app to another, unless a later call was first. */
    internal fun goOnWith(before: Runtime, new: Runtime) {
        if (synchronized(lock) { change(before, new) }) saysItGoesOn()
    }

    private fun saysItGoesOn() = PushLog.info("initialize was called with another app id, key or address: going on with those")

    /** Inside the lock. */
    private fun change(before: Runtime, new: Runtime): Boolean {
        if (runtime !== before || new.isTaken && !before.wants(new.setup)) return false
        // What was asked of it and not done yet is asked of the next.
        early += before.close()
        if (new.isTaken) states.value = PushState.UNKNOWN
        run(new, before.opensLinks)
        return true
    }

    /** The name of this process when it is not the main one. Null also when it cannot be known, as before Android 9. */
    private fun secondProcess(app: Context): String? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) null else Application.getProcessName().takeIf { it != (app.applicationInfo.processName ?: app.packageName) }

    /** For tests: as a process that has just started. */
    internal fun shutdown() {
        synchronized(lock) {
            runtime?.close()
            runtime = null
            early.clear()
            proofs = null
            logListener = null
            states.value = PushState.UNKNOWN
        }
        stateListeners.clear()
        refusalListeners.clear()
        synchronized(earlyRefusals) { earlyRefusals.clear() }
        Notifications.reset()
        InAppScreen.reset()
        LiveDesk.reset()
    }

    internal fun tell(atOnce: Boolean = false, command: (PushEngine) -> Unit) {
        val isKept = synchronized(lock) {
            val current = runtime
            if (current != null) current.tell(atOnce, command) else if (early.size < MAX_EARLY) early += command else return@synchronized false
            true
        }
        if (!isKept) PushLog.warn("too many calls before initialize: one was dropped")
    }

    /**
     * Looks at the push token and the permission again, and tells the server what
     * changed. The SDK does it by itself when the app comes to the front and after
     * its own permission question: call it after the app's own question, which does neither.
     */
    @JvmStatic
    public fun refresh(): Unit = tell { it.refresh() }

    /**
     * The state of this installation, now and as it changes. Once the SDK has read its files, a call such as
     * [User.addTag] shows here, and in [User.tags], when it returns, before the server has it. Only
     * [PushState.isRegistered] and [PushState.isTokenRegistered] are what the server has confirmed.
     */
    @JvmStatic
    public val state: StateFlow<PushState> get() = states.asStateFlow()

    /** The same without coroutines: called with the state as it is, and then with each change of it. */
    @JvmStatic
    public fun addStateListener(listener: StateListener) {
        main.post {
            stateListeners += listener
            guarded { listener.onState(states.value) }
        }
    }

    /** Takes away a listener given to [addStateListener]. */
    @JvmStatic
    public fun removeStateListener(listener: StateListener) {
        stateListeners -= listener
        // It may still be waiting to be added.
        main.post { stateListeners -= listener }
    }

    /**
     * Waits until the server has answered everything asked for before this call, and
     * tries at once if something waits. True when it has it all: the token, the
     * permission, the switch, the language, tags, groups and the user.
     *
     * False when the time runs out, when [initialize] was not called, when the server
     * refuses the app, and while a change it refused in this run has been neither
     * made again nor undone. What could not be sent goes on being tried all the same.
     */
    public suspend fun synced(timeoutMillis: Long = 30_000): Boolean {
        if (runtime == null) return false
        return withTimeoutOrNull(timeoutMillis) {
            // Behind the calls made before this one, which are applied in order.
            val mark = CompletableDeferred<Pair<PushEngine, Long>>()
            tell { mark.complete(it to it.mark()) }
            val (engine, at) = mark.await()
            // The state says the same from here on.
            engine.confirmed(at).also { runtime?.let(::changed) }
        } ?: false
    }

    /**
     * The same as the suspending [synced], for Java and for the bridges of other frameworks.
     * [callback] is called once, on the main thread.
     */
    @JvmStatic
    @JvmOverloads
    public fun synced(timeoutMillis: Long = 30_000, callback: SyncedCallback) {
        background.launch {
            val done = synced(timeoutMillis)
            main.post { guarded { callback.onSynced(done) } }
        }
    }

    /**
     * Called for each change the server will not take. What was refused before there
     * was a listener waits for the first one.
     */
    @JvmStatic
    public fun addRefusalListener(listener: RefusalListener) {
        refusalListeners += listener
        val waiting = synchronized(earlyRefusals) { ArrayList(earlyRefusals).also { earlyRefusals.clear() } }
        if (waiting.isNotEmpty()) main.post { waiting.forEach { guarded { listener.onRefused(it) } } }
    }

    /** Takes away a listener given to [addRefusalListener]. */
    @JvmStatic
    public fun removeRefusalListener(listener: RefusalListener) {
        refusalListeners -= listener
    }

    /** Reads the state here, and not before: of two that tell at once, the last has the newest. */
    internal fun changed(from: Runtime) {
        // Two threads may tell at once: what is passed on goes in the order the state changed, or a
        // listener could end with the older of two.
        synchronized(lock) {
            if (from !== runtime) return
            val now = from.engine?.statusNow ?: return
            if (now == states.value) return
            states.value = now
            from.leaveToSystem(now)
            main.post { stateListeners.forEach { guarded { it.onState(now) } } }
        }
    }

    internal fun refused(change: RefusedChange) {
        if (refusalListeners.isEmpty()) synchronized(earlyRefusals) { keep(earlyRefusals, change) }
        main.post { refusalListeners.forEach { guarded { it.onRefused(change) } } }
    }

    private fun <T> keep(list: MutableList<T>, item: T) {
        if (list.size >= MAX_WAITING) list.removeAt(0)
        list += item
    }

    /**
     * Says who uses the app. [proof] is a short-lived token that only the app's
     * backend can make, with the app's login key; the SDK carries it and cannot
     * make one. Calling it again for the same user costs nothing.
     */
    @JvmStatic
    public fun login(userId: String, proof: String): Unit = tell {
        val last = it.userId
        it.login(userId, proof)
        // Who wrote to somebody else is not for this one.
        if (last != null && last != it.userId) Conversations.forget()
        LiveDesk.personMayHaveChanged()
    }

    /** Nobody uses the app now: messages to the user given to [login] no longer reach this device. With nobody logged in it does nothing. */
    @JvmStatic
    public fun logout(): Unit = tell {
        it.logout()
        Conversations.forget()
        LiveDesk.personMayHaveChanged()
    }

    /**
     * Asked for a new proof when the server refuses the one given to [login],
     * which happens when the device was offline for longer than the proof lasts.
     */
    @JvmStatic
    public fun setLoginProofProvider(provider: LoginProofProvider?) {
        proofs = provider
        tell { it.proofProvider = provider }
    }

    /**
     * Something the app cares about happened, as a purchase or a sign-up. The server
     * attributes it to the last message opened on this device in the last 24 hours, if
     * there is one; the [logout] of somebody and [eraseData] forget which it was. Without connection
     * it is kept and sent later.
     *
     * @param name up to 64 letters, digits, "_" or "-", as declared in the console of the platform.
     * @param value a number up to 1e9 either way, such as an amount. The server adds them up.
     * @param id up to 64 characters, such as the number of an order: the same one again
     *   counts once. Without it each call counts.
     */
    @JvmStatic
    @JvmOverloads
    public fun trackOutcome(name: String, value: Number? = null, id: String? = null) {
        val number = value?.toDouble()
        tell { it.outcome(name, number, id) }
    }

    /**
     * Something happened in the app, as `cart_updated`, for the journeys of the platform: an event may start one, or be
     * what it waits for. Without connection it is kept and sent later, with how long ago it happened. One outside the
     * limits is ignored, with a line in the log.
     *
     * @param name up to 64 letters, digits, "_" or "-", as declared in the console of the platform.
     * @param properties up to 20, with names as the one of the event. Each is a text of up to 256 characters, a number or a
     *   boolean, and 2 KB in all; one that is null is left out.
     */
    @JvmStatic
    @JvmOverloads
    public fun track(name: String, properties: Map<String, Any?> = emptyMap()) {
        // The app may go on writing in its own.
        val copy = LinkedHashMap(properties)
        tell { it.event(name, copy) }
    }

    /** The person wants notifications again. This is the app's own switch, apart from the permission of the system. */
    @JvmStatic
    public fun optIn(): Unit = tell { it.optIn() }

    /** Nothing more is sent to this device, and everything else about it is kept. */
    @JvmStatic
    public fun optOut(): Unit = tell { it.optOut() }

    /** The person's switch, as [optIn] and [optOut] left it. True until the SDK has read it. */
    @JvmStatic
    public val isOptedIn: Boolean get() = runtime?.engine?.optedIn ?: true

    /**
     * Erases what the SDK keeps on the device and what the server keeps about it;
     * without connection, the server is told as soon as there is one. After it
     * the SDK tells the server nothing until [optIn], [login], a tag, a group or
     * [Notifications.requestPermission]. The language of [User.setLanguage] and the
     * switch of [optOut] are forgotten too, and so is a tap no listener has had yet.
     */
    @JvmStatic
    public fun eraseData() {
        Notifications.forget()
        LiveDesk.forget()
        // Not even for the answer of a server: the process may end before.
        tell(atOnce = true) {
            it.erase()
            Conversations.forget()
            runtime?.app?.let(WidgetDesk::forget)
        }
    }

    /** The id the SDK made for this installation. Null until [initialize] has read it. */
    @JvmStatic
    public val deviceId: String? get() = runtime?.engine?.deviceId

    /**
     * Calls [callback] on the main thread with [deviceId] once the SDK has read it, after the calls made
     * before this one: at once when it has. Before [initialize], it waits for it.
     */
    @JvmStatic
    public fun deviceId(callback: DeviceIdCallback) {
        tell { engine ->
            val id = engine.deviceId
            main.post { guarded { callback.onDeviceId(id) } }
        }
    }

    /**
     * A code that adds this device to the test devices of the app, once a member of the team types it in the console.
     * Only in a debuggable build: anywhere else it throws [TestDeviceCodeException] with
     * [TestDeviceCodeException.Reason.NOT_A_DEVELOPMENT_BUILD] and sends nothing. Before [initialize], or before the
     * server knows the device, [TestDeviceCodeException.Reason.NOT_REGISTERED].
     */
    public suspend fun testDeviceCode(): TestDeviceCode {
        val current = runtime ?: throw TestDeviceCodeException(TestDeviceCodeException.Reason.NOT_REGISTERED)
        if (current.app.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) {
            PushLog.warn("a code for a test device is only for a debuggable build: nothing was sent")
            throw TestDeviceCodeException(TestDeviceCodeException.Reason.NOT_A_DEVELOPMENT_BUILD)
        }
        val engine = CompletableDeferred<PushEngine>()
        tell { engine.complete(it) }
        return engine.await().testDeviceCode()
    }

    /** How much the SDK writes to Logcat, with the tag `Push`, and to the [LogListener]. [LogLevel.WARN] by default. */
    @JvmStatic
    public fun setLogLevel(level: LogLevel) {
        PushLog.level = level
    }

    /**
     * Gets each line the SDK writes to Logcat, at the level of [setLogLevel], also: for a crash reporter
     * or the console of a framework. Called on the thread that writes it; return soon. Null takes it away.
     * No line carries a secret, a token, a proof, a user id or a reply.
     */
    @JvmStatic
    public fun setLogListener(listener: LogListener?) {
        logListener = listener
    }

    /** What the server knows about this installation, with the changes on their way already applied. */
    public object User {
        /** The user given to [login], or null. */
        @JvmStatic
        public val id: String? get() = runtime?.engine?.userId

        /** Sets a tag. A key up to 64 characters, a text up to 256: one outside the limits is left out, with a warning in the log. */
        @JvmStatic
        public fun addTag(key: String, value: String): Unit = set(mapOf(key to value))

        /** A date goes as a number: seconds since 1970. */
        @JvmStatic
        public fun addTag(key: String, value: Number): Unit = set(mapOf(key to value))

        /** Sets a tag that is true or false. */
        @JvmStatic
        public fun addTag(key: String, value: Boolean): Unit = set(mapOf(key to value))

        /** Sets a tag that is a list of up to 50 texts. */
        @JvmStatic
        public fun addTag(key: String, value: List<String>): Unit = set(mapOf(key to value))

        /** Each value a String, a number, a Boolean, a list of String or a [TagValue]. Any other is left out, with a warning. */
        @JvmStatic
        public fun addTags(tags: Map<String, Any>): Unit = set(tags)

        /** Removes a tag; see [removeTags]. */
        @JvmStatic
        public fun removeTag(key: String): Unit = removeTags(listOf(key))

        /** Removes these tags. One that does not show in [tags] is sent all the same, once a day at most, as the backend of the app may have set it. */
        @JvmStatic
        public fun removeTags(keys: Collection<String>) {
            val copy = keys.toList()
            tell { it.removeTags(copy) }
        }

        /** The tags of this device, with the changes on their way already applied. Empty until the SDK has read its files. */
        @JvmStatic
        public val tags: Map<String, TagValue> get() = runtime?.engine?.tags.orEmpty()

        /** Joins a group: a name up to 64 characters, neither "." nor "..". Joining one the device is in sends nothing. */
        @JvmStatic
        public fun joinGroup(group: String): Unit = tell { it.joinGroup(group) }

        /** Leaves a group. One that does not show in [groups] is sent all the same, once a day at most. */
        @JvmStatic
        public fun leaveGroup(group: String): Unit = tell { it.leaveGroup(group) }

        /** The groups of this device, with the changes on their way already applied. */
        @JvmStatic
        public val groups: Set<String> get() = runtime?.engine?.groups.orEmpty()

        /** As in "es-MX": the language messages are sent in. Null goes back to the language of the device. */
        @JvmStatic
        public fun setLanguage(language: String?): Unit = tell { it.setLanguage(language) }

        /** The one given to [setLanguage], or null while it is the language of the device. */
        @JvmStatic
        public val language: String? get() = runtime?.engine?.language

        private fun set(tags: Map<String, Any>) {
            val typed = LinkedHashMap<String, TagValue>()
            for ((key, value) in tags) {
                val tag = TagValue.of(value)
                if (tag == null) PushLog.warn("a tag was left out: it holds a text, a finite number, a boolean or a list of texts") else typed[key] = tag
            }
            if (typed.isNotEmpty()) tell { it.setTags(typed) }
        }
    }

    /** The notifications: the permission, and what the app hears about them. */
    public object Notifications {
        private val clicks = CopyOnWriteArrayList<ClickListener>()
        private val foreground = CopyOnWriteArrayList<ForegroundListener>()
        private val silent = CopyOnWriteArrayList<SilentListener>()
        /** What happened before the app had a listener for it. */
        private val earlyClicks = ArrayList<HeldClick>()
        private val earlySilent = ArrayList<PushNotification>()
        /** Held while the file of [earlyClicks] is read or written. */
        private val disk = Any()
        private var restored = false
        @Volatile private var forgotten = false
        // Changed only by tests.
        @Volatile internal var sealer: Sealer = KeystoreSealer

        /** True when the system lets the app show notifications. */
        @JvmStatic
        public val permission: Boolean get() = runtime?.let { Permissions.granted(it.app) } ?: false

        /**
         * Opens the settings of the system where the person allows the notifications of this app: the
         * only way after they said no twice, when [requestPermission] shows nothing. False when the
         * phone has no such screen.
         */
        @JvmStatic
        public fun openSettings(context: Context): Boolean = Permissions.openSettings(context)

        /**
         * Takes off the screen the notifications that came through Pushroute and are still there, with the summaries of
         * their groups. The app's own notifications, and those of other services, stay. The launcher's dot or number
         * counts what is on the screen, so it goes with them.
         */
        @JvmStatic
        public fun clearAll(context: Context) {
            val removed = NotificationDrawer.clearAll(context)
            PushLog.debug("$removed notifications taken off the screen")
        }

        /**
         * The number on the app's icon, as on iOS. Android has none that an app sets: the launcher counts the
         * notifications on the screen. So it does nothing and answers false; [clearAll] empties that count.
         */
        @JvmStatic
        public fun setBadge(count: Int): Boolean {
            PushLog.debug("Android has no number on the icon to set to $count: the launcher counts the notifications")
            return false
        }

        /**
         * Makes a notification channel, for the messages that name it in `androidChannel`. Call it in
         * `Application.onCreate`: a message may start the app with no screen. Making it again is safe, and changes only the
         * name, the description and the group, or an importance that goes down if the person never touched the channel. For
         * the rest, a channel with another id. False before Android 8, which has none, or if it could not be made: the log
         * says why.
         */
        @JvmStatic
        public fun createChannel(context: Context, channel: PushChannel): Boolean = Channels.create(context, channel)

        /**
         * Takes a channel away from the settings. Its notifications leave the screen, and a later message for it goes to the
         * default one. Made again with the same id, it is as the person left it.
         */
        @JvmStatic
        public fun deleteChannel(context: Context, id: String): Unit = Channels.delete(context, id)

        /** A title over several channels in the settings. Make it before its channels. [description] is of Android 9 and later. */
        @JvmStatic
        @JvmOverloads
        public fun createChannelGroup(context: Context, id: String, name: String, description: String? = null): Boolean =
            Channels.createGroup(context, id, name, description)

        /** Takes away a group, with all its channels. */
        @JvmStatic
        public fun deleteChannelGroup(context: Context, id: String): Unit = Channels.deleteGroup(context, id)

        /**
         * Shows the system's question when it can still be shown (Android 13 and
         * later, never answered or answered no once). True when notifications are
         * allowed afterwards. Ask when the person has just done something that
         * needs a notification, not at the start of the app. After [eraseData] it is
         * also asking for something again: the device registers as a new one.
         */
        public suspend fun requestPermission(activity: Activity): Boolean {
            tell { it.startAgain() }
            val answer = CompletableDeferred<Boolean>()
            Permissions.request(activity) { answer.complete(it) }
            return answer.await()
        }

        /** The same, for Java. [callback] is called on the main thread. */
        @JvmStatic
        public fun requestPermission(activity: Activity, callback: PermissionCallback) {
            tell { it.startAgain() }
            Permissions.request(activity) { callback.onResult(it) }
        }

        /**
         * Called on the main thread for each tap on a notification or one of its
         * buttons. What came before there was a listener waits for the first one, for a
         * week and also if the system ends the app meanwhile.
         */
        @JvmStatic
        public fun addClickListener(listener: ClickListener) {
            clicks += listener
            val waiting = synchronized(earlyClicks) { ArrayList(earlyClicks).also { earlyClicks.clear() } }
            if (waiting.isEmpty()) return
            main.post { waiting.forEach { guarded { listener.onClick(it.event) } } }
            val current = runtime ?: return
            current.scope.away { saveEarly(current.app) }
        }

        /** Takes away a listener given to [addClickListener]. */
        @JvmStatic
        public fun removeClickListener(listener: ClickListener) {
            clicks -= listener
        }

        /** Called when a message arrives with the app on the screen, before it is drawn. */
        @JvmStatic
        public fun addForegroundListener(listener: ForegroundListener) {
            foreground += listener
        }

        /** Takes away a listener given to [addForegroundListener]. */
        @JvmStatic
        public fun removeForegroundListener(listener: ForegroundListener) {
            foreground -= listener
        }

        /** Called for each message that has nothing to show. One that arrived earlier waits for the first listener. */
        @JvmStatic
        public fun addSilentListener(listener: SilentListener) {
            silent += listener
            val waiting = synchronized(earlySilent) { ArrayList(earlySilent).also { earlySilent.clear() } }
            // On a background thread, as the rest: the listener may do work that the main thread must not.
            if (waiting.isNotEmpty()) background.away { waiting.forEach { guarded { listener.onSilent(it) } } }
        }

        /** Takes away a listener given to [addSilentListener]. */
        @JvmStatic
        public fun removeSilentListener(listener: SilentListener) {
            silent -= listener
        }

        /**
         * For an app that draws a message itself instead of handing it to
         * [PushFcm.onMessageReceived], which counts by itself. It tells the server the
         * message arrived, if the message asks for it. The server counts a device once.
         */
        @JvmStatic
        public fun countArrival(notification: PushNotification) {
            runtime?.countArrival(notification)
        }

        /** The same for the tap on a notification the app drew, or on one of its buttons. Kept until the server hears it. */
        @JvmStatic
        @JvmOverloads
        public fun countOpening(messageId: String, buttonId: String? = null): Unit = tell { it.opened(messageId, buttonId) }

        internal val hasForegroundListeners: Boolean get() = foreground.isNotEmpty()

        internal fun clicked(event: ClickEvent) {
            if (clicks.isEmpty()) synchronized(earlyClicks) { keep(earlyClicks, HeldClick(event, System.currentTimeMillis())) }
            clicks.forEach { guarded { it.onClick(event) } }
        }

        /**
         * Makes the file have the taps that wait for a listener, and no other. The first time in
         * a process it also takes the ones the last one left. Reads the disk.
         */
        internal fun saveEarly(context: Context) {
            synchronized(disk) {
                val file = HeldClicks(File(Runtime.folder(context), "clicks"), sealer)
                if (forgotten) {
                    forgotten = false
                    restored = true
                    MediaLoader.forgetInApp(context)
                }
                if (!restored) {
                    restored = true
                    val old = file.read()
                    // A listener added right now finds them in the list, or is found here.
                    val late = synchronized(earlyClicks) {
                        clicks.isNotEmpty().also { if (!it) earlyClicks.addAll(0, old) }
                    }
                    if (late) main.post { old.forEach { click -> clicks.forEach { guarded { it.onClick(click.event) } } } }
                }
                file.write(synchronized(earlyClicks) { earlyClicks.takeLast(MAX_WAITING) })
            }
        }

        /** Somebody erased their data. */
        internal fun forget() {
            forgotten = true
            synchronized(earlyClicks) { earlyClicks.clear() }
            synchronized(earlySilent) { earlySilent.clear() }
            // Before it has read its files there is nothing to delete yet, and it looks at this once it has.
            val current = runtime?.takeIf { it.engine != null } ?: return
            current.scope.away { saveEarly(current.app) }
        }

        internal fun arrivedInForeground(event: ForegroundEvent) {
            foreground.forEach { guarded { it.onForeground(event) } }
        }

        internal fun arrivedSilent(notification: PushNotification) {
            if (silent.isEmpty()) synchronized(earlySilent) { keep(earlySilent, notification) }
            silent.forEach { guarded { it.onSilent(notification) } }
        }

        internal fun reset() {
            clicks.clear()
            foreground.clear()
            silent.clear()
            synchronized(earlyClicks) { earlyClicks.clear() }
            synchronized(earlySilent) { earlySilent.clear() }
            synchronized(disk) { restored = false }
            forgotten = false
        }
    }

    /**
     * Messages shown inside the app, also to who did not allow notifications. They are written in
     * the console of the platform, which decides who gets each one; the SDK draws them.
     *
     * With nothing called here, the ones for "the app opened" show by themselves.
     */
    public object InApp {
        /**
         * Says that something happened, for the messages that wait for it. The name stays on the
         * phone: nothing is sent.
         *
         * @param event 1 to 64 letters, digits, "_" or "-", as written in the console.
         */
        @JvmStatic
        public fun trigger(event: String): Unit = InAppScreen.run { it.trigger(event) }

        /**
         * Holds the messages back, as during a video or a payment. The ones that come up
         * meanwhile wait for [resume]; the one on the screen stays.
         */
        @JvmStatic
        public fun pause(): Unit = InAppScreen.run { it.pause() }

        /** Ends a [pause]: what came up meanwhile may show now. */
        @JvmStatic
        public fun resume(): Unit = InAppScreen.run { it.resume() }

        /** Asked before each message. Null takes the listener away. */
        @JvmStatic
        public fun setDisplayListener(listener: InAppDisplayListener?) {
            InAppScreen.display = listener
        }

        /** A button was pressed: call [InAppButtonEvent.preventDefault] to do what it says yourself. */
        @JvmStatic
        public fun addButtonListener(listener: InAppButtonListener) {
            InAppScreen.buttons += listener
        }

        /** Takes away a listener given to [addButtonListener]. */
        @JvmStatic
        public fun removeButtonListener(listener: InAppButtonListener) {
            InAppScreen.buttons -= listener
        }

        /** Takes away the message on the screen, if there is one. It counts as closed. */
        @JvmStatic
        public fun dismiss(): Unit = InAppScreen.run { InAppScreen.dismiss() }

        /**
         * Asks the server now for the messages of this device, instead of once in an hour at
         * most. For a menu of the developers: the SDK does it by itself.
         */
        @JvmStatic
        public fun refresh(): Unit = tell { it.refreshInApp() }
    }

    /**
     * Live activities: a match, an order or a trip that stays on the screen, also on the lock screen, and that the
     * backend of the app changes by push. The SDK shows each as a notification that stays, changes with no sound and
     * goes by itself. From Android 16 the system may raise it as a Live Update, if the manifest of the app has the
     * permission `android.permission.POST_PROMOTED_NOTIFICATIONS`.
     */
    public object Activities {
        /**
         * From now on the backend may start activities of this type on this phone, also with the app closed. Call it at
         * every launch, after [initialize], for each type.
         *
         * @param type the `type` the backend gives them: up to 64 letters, digits, "_" or ".".
         */
        @JvmStatic
        public fun follow(type: String): Unit = LiveDesk.follow(type, true)

        /** The backend starts no more of this type here. The ones on the screen stay. */
        @JvmStatic
        public fun unfollow(type: String): Unit = LiveDesk.follow(type, false)

        /**
         * Shows an activity that the person asked for, as with a button "Follow this match", and follows it. When the
         * server does not know the [id] yet, it is asked for again for some minutes.
         */
        @JvmStatic
        public fun show(id: String): Unit = LiveDesk.show(id)

        /** Takes an activity off the screen, as the person does with a swipe. Only [show] brings it back. */
        @JvmStatic
        public fun stop(id: String): Unit = LiveDesk.stop(id)

        /** Draws the activities in the place of the SDK. Set it in `Application.onCreate`. Null: the SDK draws them. */
        @JvmStatic
        public fun setDrawer(drawer: LiveActivityDrawer?) {
            LiveDesk.drawer = drawer
        }

        /** Whether the system raises them on this phone, with their chip in the status bar: from Android 16, with the permission, unless the person turned it off. */
        @JvmStatic
        public val arePromoted: Boolean get() = runtime?.let { LiveDrawer.arePromoted(it.app) } ?: false
    }

    private const val TAG = "Push"
    private const val MAX_EARLY = 500
    private const val MAX_WAITING = 10
}

internal data class Config(val appId: String, val appKey: String, val baseUrl: String) {
    /** As it is used: a slash at the end is not another address. */
    fun trimmed(): Config = copy(baseUrl = baseUrl.trimEnd('/'))
}

/** What [Push.initialize] was called with. [isChosen]: by the code of the app, and not by the manifest. */
internal class Setup(val config: Config, val transport: HttpTransport, val platform: Platform, val options: PushOptions, val isChosen: Boolean)

/** What exists from [Push.initialize] on. */
internal class Runtime(
    val app: Context, val setup: Setup,
    /** When the app calls [Push.initialize] with something else: both use the same files. */
    private var before: Runtime? = null,
    /** The server of [setup] said that it has that app. */
    val isTaken: Boolean = false,
) {
    /** The one that the phone is of, which may not be the one of [setup]. */
    @Volatile var config: Config = setup.config
        private set
    /** Another app that the code asked for, while its server is asked and after it refused. */
    private var wanted: Setup? = null
    private val transport = setup.transport
    /** Lives as long as the process, like the SDK; [close] ends it. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val ready = CompletableDeferred<PushEngine>()
    @Volatile var engine: PushEngine? = null
        private set
    private val clock = clock(app)
    val inbox = inbox(app, clock)
    /** Calls made while the files are read. Null from then on: each is applied when it is made. */
    private var waiting: ArrayList<(PushEngine) -> Unit>? = ArrayList()
    private val gate = Any()

    /** What the code of the app said in this process of [PushOptions.opensLinks]; null until it does. */
    @Volatile var opensLinks: Boolean? = null
        private set
    private val linksFile = Any()

    /** The files of the app can be read: not before the person unlocks the phone for the first time after it starts. */
    private val unlocked = CompletableDeferred<Unit>()
    private val unlocks = Hears { unlocked.complete(Unit) }

    /** What the system says to every app. */
    private class Hears(private val then: () -> Unit) : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = then()
    }

    /** An app with a part that runs before that starts the SDK then too: reading nothing would make it another device. */
    private suspend fun waitForFiles() {
        if (canReadFiles(app)) { unlocked.complete(Unit); return }
        app.registerReceiver(unlocks, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        // It may have been while that was asked for.
        if (canReadFiles(app)) unlocked.complete(Unit)
        unlocked.await()
        app.unregisterReceiver(unlocks)
    }

    /** Also for the next start: a tap may start the app from the manifest, before its code says it again. */
    fun chooseLinks(open: Boolean) {
        opensLinks = open
        // Before it has read its files it cannot write them either, and it looks at this once it has.
        if (engine != null) scope.away(work = ::keepLinks)
    }

    /** Whichever runs last keeps what was said last. */
    private fun keepLinks() {
        val open = opensLinks ?: return
        synchronized(linksFile) { keepOpensLinks(app, open) }
    }

    /** Screens of the app that are showing, also those that started before [Push.initialize]: see [Screens]. */
    var started: Int
        get() = Screens.started
        set(value) { Screens.started = value }
    val isForeground: Boolean get() = started > 0

    /** Back on the screen: the permission may have changed in the settings, and a day may have passed. */
    fun cameToScreen() {
        tell { it.refresh() }
        LiveDesk.started()
    }

    fun leftScreen() {
        InAppScreen.away()
        // The system may end the app from now on.
        leaveToSystem(Push.state.value)
    }

    /** A screen came to the front since this started: the one that was in front before is not handed over again. */
    @Volatile private var resumedSinceStart = false

    fun resumed(activity: Activity) {
        resumedSinceStart = true
        InAppScreen.resumed(activity)
    }

    /** The system tells it only while the app runs; the rest of the time the next start sees it. */
    private val zones = Hears { tell { it.refresh() } }

    init {
        // Normally already watched since the process started, by ScreensProvider; if an app removed it, from here on.
        (app as? Application)?.let(Screens::watch)
        Screens.runtime = this
        // Reading the files and the keystore takes a moment: never on the thread that started the app.
        scope.launch(Dispatchers.IO) {
            before?.let {
                it.scope.coroutineContext.job.join()
                it.engine?.close()
            }
            waitForFiles()
            val made = start()
            before = null
            var told = made.installation
            var person = made.userId
            made.status.collect {
                Push.changed(this@Runtime)
                LiveDesk.personMayHaveChanged()
                // The server may end a login too.
                made.userId.let { now ->
                    if (person != null && person != now) Conversations.forget(app)
                    person = now
                }
                // The server lost this device, and hears again what it does not hear with the registration.
                if (told != made.installation) {
                    told = made.installation
                    LiveDesk.tokenChanged()
                }
            }
        }
    }

    /** Reads the disk. */
    private fun start(): PushEngine {
        val folder = folder(app)
        val state = File(folder, "state.json")
        // A message may start the app with only the manifest. Not read before, as the files may have been locked.
        val asked = if (setup.isChosen) setup else Setup(ManifestConfig.lastOf(app) ?: setup.config, transport, setup.platform, setup.options, isChosen = false)
        // The one that the phone is of, if it ever was of one, stays until the server of another takes it.
        config = (if (isTaken) null else known(state)) ?: asked.config
        val isSettled = config == asked.config
        // Before the notes of the app before are gone.
        if (isSettled && setup.isChosen) ManifestConfig.choose(app, config)
        val inApp = InAppStore(File(folder, "inapp.json"))
        val made = PushEngine(
            scope, { request -> transport.send(request).also { clock.answered(it.date) } }, config.baseUrl, config.appId, config.appKey,
            stateFile = state, secrets = KeystoreSecretStore(File(folder, "secret")),
            platform = setup.platform, appVersion = appVersion(app), tokenOnceAllowed = setup.options.tokenOnlyWhenAllowed,
            inApp = inApp, visible = { isForeground }, farewells = KeystoreSecretStore(File(folder, "farewells")),
        )
        made.uptime = { uptime(app) }
        made.onRefused = {
            // The server of this app never took the phone: the next start is not to begin with it.
            if (it.kind == ChangeKind.REGISTRATION && !made.isKnown && setup.isChosen) ManifestConfig.forget(app)
            Push.refused(it)
        }
        engine = made
        if (made.isAnotherApp) {
            LiveDesk.forgetNow(app)
            Conversations.forget(app)
        }
        // In the order they were asked for, and before any made from here on.
        synchronized(gate) { if (isSettled) release() else tryOut(asked) }
        ready.complete(made)
        InAppScreen.use(this, inApp)
        // A screen that was already in front: the messages inside the app may show on it.
        // Only if it came to the front before this started: one that came after was handed over already, and doing it
        // again, maybe after the message was taken away, could show it again.
        Screens.inFront?.let { screen ->
            Handler(Looper.getMainLooper()).post {
                if (!resumedSinceStart && Push.runtime === this && Screens.inFront === screen) InAppScreen.resumed(screen)
            }
        }
        made.refresh()
        LiveDesk.started()
        scope.away {
            keepLinks()
            Push.Notifications.saveEarly(app)
            MediaLoader.sweep(app)
            // Only the system can send this one.
            app.registerReceiver(zones, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED))
        }
        return made
    }

    /** The app whose server has this phone. Null: none has, or its key is not known. Reads the disk. */
    private fun known(state: File): Config? {
        val app = KnownApp.of(state) ?: return null
        fun Config.isThat() = appId == app.appId && baseUrl == app.baseUrl
        // 0.6.0 did not keep the key. It went on with the first that it was given, which is the one of the manifest if that names the app.
        val key = app.appKey ?: listOfNotNull(before?.config, ManifestConfig.inManifest(this.app)).firstOrNull { it.isThat() }?.appKey
        return key?.let { Config(app.appId, it, app.baseUrl) }
    }

    /** False: the phone is of no app yet, or its files are not read, so another runtime starts with [asked]. */
    fun goesOn(asked: Setup): Boolean = synchronized(gate) {
        when {
            asked.config == config -> {
                // Back to the one it is of, whatever the other one answers.
                if (wanted != null) release()
                wanted = null
                // Nothing says yet that this is the app of the phone.
                setup.isChosen || engine != null
            }
            asked.config == wanted?.config -> true
            engine?.isKnown != true -> false
            else -> { tryOut(asked); true }
        }
    }

    fun wants(asked: Setup): Boolean = synchronized(gate) { wanted === asked }

    /** Inside the gate. What is asked for from here on waits to know of which app it is. */
    private fun tryOut(asked: Setup) {
        wanted = asked
        waiting = waiting ?: ArrayList()
        scope.launch {
            val (id, key, place) = asked.config
            // A call that blocks is not stopped: it is left behind.
            val answer = scope.async(Dispatchers.IO) { listOf(KnownApp.refusal(asked.transport, place, id, key)) }
            val refusal = withTimeoutOrNull(TRY_WAIT) { answer.await() }?.single()
            if (refusal == "") {
                Push.goOnWith(this@Runtime, Runtime(app, asked, this@Runtime, isTaken = true))
                return@launch
            }
            synchronized(gate) {
                if (wanted !== asked) return@launch
                // Messages and taps start with the one that is good.
                if (refusal == null) wanted = null else if (asked.isChosen) ManifestConfig.choose(app, config)
                release()
            }
            Push.changed(this@Runtime)
            // Not before: the listener of the log is code of the app, which may wait for a thread that calls the SDK.
            if (refusal == null) {
                PushLog.warn("initialize: the server of the app $id did not answer. This phone goes on being of the app ${config.appId}, until initialize is called again")
            } else {
                PushLog.error("initialize: $refusal ($id, $place). This phone goes on being of the app ${config.appId}: correct what initialize is given")
            }
        }
    }

    /** Inside the gate. */
    private fun release() {
        val made = engine ?: return
        waiting?.forEach { it(made) }
        waiting = null
    }

    /** [atOnce]: also now, if there is something to wait for, and then again for the app that it ends up being. */
    fun tell(atOnce: Boolean = false, command: (PushEngine) -> Unit) {
        synchronized(gate) {
            val early = waiting
            if (early != null) early += command
            if (early == null || atOnce) engine?.let(command)
        }
        Push.changed(this)
    }

    /** Whether a job of the system is there for what waits; null until the first look, as one may be left from the last run. */
    @Volatile private var syncJob: Boolean? = null
    private val jobs = Any()

    /**
     * What waits while the app is not on the screen is left to [PushSyncJob], which the system runs once
     * there is a connection, also after it ended the app. On the screen the SDK tries by itself.
     */
    fun leaveToSystem(state: PushState) {
        val wanted = when {
            state.pendingChanges == 0 -> false
            !isForeground -> true
            else -> return
        }
        if (syncJob == wanted) return
        syncJob = wanted
        // A call to the system, never on the main thread; whichever runs last does what is wanted last.
        scope.away { synchronized(jobs) { if (syncJob == true) PushSyncJob.schedule(app) else PushSyncJob.cancel(app) } }
    }

    /** Null when the message does not ask for it. */
    fun countArrival(notification: PushNotification): Job? =
        if (notification.receipt) {
            scope.launch {
                val engine = ready.await()
                engine.received(notification.messageId)
                // Sent now if it can be: the system may end the process soon. If not, it waits with the rest.
                engine.answers(5_000)
            }
        } else {
            null
        }

    /** What was asked for and never applied. */
    fun close(): List<(PushEngine) -> Unit> {
        if (Screens.runtime === this) Screens.runtime = null
        scope.cancel()
        for (one in listOf(zones, unlocks)) try { app.unregisterReceiver(one) } catch (_: IllegalArgumentException) {}
        return synchronized(gate) { waiting.orEmpty().also { waiting = null } }
    }

    companion object {
        /** How long what the app asks for waits for the server of another app. */
        private const val TRY_WAIT = 10_000L

        /** Outside the backups: a restore on another phone must not bring this one's identity. */
        fun folder(context: Context) = File(context.noBackupFilesDir, "pushroute")

        fun canReadFiles(context: Context): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.N ||
            (context.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked != false

        /** An empty file, there only while the app opens the links itself. */
        private fun ownLinks(context: Context) = File(folder(context), "own-links")

        /** The [PushOptions.opensLinks] that the code of the app gave last, in this start or an earlier one. */
        fun keptOpensLinks(context: Context): Boolean = !ownLinks(context).exists()

        private fun keepOpensLinks(context: Context, open: Boolean) {
            val file = ownLinks(context)
            try {
                if (open) {
                    file.delete()
                } else {
                    file.parentFile?.mkdirs()
                    file.createNewFile()
                }
            } catch (_: IOException) {
                PushLog.warn("opensLinks could not be kept for the next start: is the storage full?")
            }
        }

        private fun uptime(context: Context) = SystemClock.elapsedRealtime() to bootId(context)

        private fun clock(context: Context) = ServerClock(File(folder(context), "clock"), uptime = { uptime(context) })

        fun inbox(context: Context, clock: ServerClock = clock(context)) = Inbox(File(folder(context), "seen"), clock::now)

        /** Another at each start of the phone, from Android 7. Before it none: the phone's time is used. */
        private fun bootId(context: Context): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT).toString()
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }

        private fun appVersion(context: Context): String = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
        } catch (_: Exception) {
            ""
        }
    }
}

/** The token of Firebase, the permission of the system and the language of the device. */
internal class FirebasePlatform(private val app: Context) : Platform {
    @Volatile private var warned = false

    override suspend fun token(): String? = try {
        // Without connection Firebase tries for long. What comes later reaches the service, which registers again.
        val answer = CompletableDeferred<String?>()
        FirebaseMessaging.getInstance().token.addOnCompleteListener { answer.complete(if (it.isSuccessful) it.result else null) }
        withTimeoutOrNull(TOKEN_WAIT) { answer.await() }
    } catch (_: IllegalStateException) {
        if (!warned) PushLog.error("Firebase is not set up in this app (google-services.json): there is no push token, so nothing can be sent to it")
        warned = true
        null
    }

    override fun notificationsAllowed(): Boolean = Permissions.granted(app)

    override fun language(): String = Locale.getDefault().toLanguageTag()

    override fun timezone(): String? = TimeZone.getDefault().id

    private companion object { const val TOKEN_WAIT = 10_000L }
}
