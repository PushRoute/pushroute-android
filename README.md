# Pushroute for Android

[![Release](https://img.shields.io/github/v/release/PushRoute/pushroute-android?label=release)](https://github.com/PushRoute/pushroute-android/releases)
[![API](https://img.shields.io/badge/API-23%2B-brightgreen)](#requirements)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9%2B-purple)](#requirements)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

The native Android SDK for [Pushroute](https://pushroute.dev): push notifications over Firebase Cloud Messaging and in-app messages, with
audience targeting and outcome tracking.

[Documentation](https://pushroute.dev/docs/start/android/) · [Guide](docs/guide.md) · [Changelog](CHANGELOG.md) · [iOS SDK](https://github.com/PushRoute/pushroute-ios)

> **Beta.** Tested with unit tests, against the platform's server and on an emulator. Not verified yet on physical phones with messages
> delivered by Firebase.

## Features

- **Rich notifications**: images, sounds, action buttons and inline replies.
- **Audience**: typed tags, groups, and user login verified by your backend.
- **In-app messages**, driven from the same platform.
- **Measurement**: deliveries, opens and custom outcomes.
- **Offline first**: changes apply locally at once, persist, and sync in order.
- **Small surface**: no JSON or HTTP library added. Every call returns at once and is thread-safe. Usable from Java.

## Requirements

| | Minimum |
|---|---|
| Android | 6.0 (API 23) |
| `compileSdk` | 34 |
| Kotlin | 1.9, or Java only |
| Firebase | A project with Cloud Messaging |

## Installation

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://maven.pushroute.dev") { content { includeGroup("dev.pushroute") } }
    }
}
```

```kotlin
// app/build.gradle.kts
plugins { id("com.google.gms.google-services") }
dependencies { implementation("dev.pushroute:pushroute-fcm:0.5.0") }
```

The repository needs no account and no token, and every file is [signed](SECURITY.md). For Groovy, see [the guide](docs/guide.md#install).

## Quick start

You need an app in the [Pushroute console](https://pushroute.dev), with its app id, its public key and the service account of your Firebase
project uploaded.

**1. Add `google-services.json`** from the same Firebase project to the app module.

**2. Initialize in your `Application`**, and name that class in the manifest (`android:name=".MyApp"`):

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Push.initialize(this, appId = "my-app", appKey = "pk_...", baseUrl = "https://api.push.example.com")
    }
}
```

**3. Ask for permission** when it makes sense in your app:

```kotlin
button.setOnClickListener { Push.Notifications.requestPermission(activity) { granted -> show(granted) } }
```

**4. Run the app and send a message** from the console to the device in `Push.deviceId`.

## Usage

```kotlin
// Who is using the app. The proof is a short-lived token signed by your backend.
Push.login(userId = "user-1", proof = proofFromYourBackend)

// Who to reach.
Push.User.addTags(mapOf("plan" to "pro", "level" to 3))
Push.User.joinGroup("offers")

// What came of it.
Push.trackOutcome("purchase", 19.90, id = "order-1234")

// What was tapped.
Push.Notifications.addClickListener { event -> event.url?.let(router::go) }
```

## Documentation

| Topic | |
|---|---|
| Permission, login, tags, groups, links | [The calls](docs/guide.md#the-calls) |
| Signing login proofs in Node.js, Go and Python | [The login proof](docs/guide.md#the-login-proof-in-your-backend) |
| Icon, color, channels | [The manifest](docs/guide.md#the-manifest) |
| Shrinking | [R8](docs/guide.md#r8) |
| What is sent, what is stored, Google Play Data safety | [Privacy](docs/guide.md#privacy) |
| Library size and network use | [Footprint](docs/guide.md#what-the-sdk-adds-to-an-app) |
| Nothing arrives | [Troubleshooting](docs/guide.md#my-notification-does-not-arrive) |
| Upgrading | [From an earlier version](docs/guide.md#from-an-earlier-version) |

## Modules

| Artifact | Contents |
|---|---|
| `dev.pushroute:pushroute-fcm` | The `Push` API, the Firebase service, notifications and permission |
| `dev.pushroute:pushroute-core` | State, sync and protocol, in plain Kotlin. Comes with `pushroute-fcm` |

A complete app is in [example](example).

## Versioning

[Semantic Versioning](https://semver.org). Public API is compared on every change, and a call is deprecated before it is removed. Each
version is a [release](https://github.com/PushRoute/pushroute-android/releases) with its notes.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) covers setup and checks. Report vulnerabilities in private: [SECURITY.md](SECURITY.md).

## License

[Apache License 2.0](LICENSE).
