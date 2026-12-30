# Contributing

Thank you. A bug report with steps is worth as much as code. For anything larger than a fix, open an issue first, so that nobody works on
something that will not be merged. Vulnerabilities: [SECURITY.md](SECURITY.md).

## Setting up

A JDK 17 or later (CI uses 21) and the Android SDK with platform 36, which Android Studio installs. Gradle comes with the repository, and
no Firebase project is needed.

```
git clone https://github.com/PushRoute/pushroute-android.git
cd pushroute-android
export JAVA_HOME=...            # the JDK
export ANDROID_HOME=...         # the Android SDK; on a Mac, ~/Library/Android/sdk
./gradlew test
```

The first run downloads Gradle and the libraries, and takes minutes.

## Checks

CI runs this (`.github/workflows/test.yml`), and it has to pass:

```
./gradlew test assembleRelease
./gradlew checkKotlinAbi lint
```

`checkKotlinAbi` compares the public API with the one kept in `core/api` and `fcm/api`, and fails when a call is gone, changed or added
without being written there. A new call is written with `./gradlew updateKotlinAbi`, in the same pull request. A change that removes or
changes one has to say so in its description, and is for a major version.

The example is not in the default build: `./gradlew -Pexample :example:assembleDebug` when you change it. The tests on an emulator and against
a real server are in the [guide](docs/guide.md#tests).

## A change

1. A branch from `main`: `feat/...`, `fix/...`, `docs/...` or `ci/...`.
2. Commits say what changes: `fix: a silent message reaches its first listener on a background thread`. Types: `feat`, `fix`, `docs`,
   `test`, `ci`. English, no attribution lines.
3. A pull request with its template filled in. Its title becomes the commit on `main`.
4. A maintainer reviews. It is merged, squashed, with every check green.

What you contribute is under the [Apache License 2.0](LICENSE) of the project (its section 5). There is nothing to sign.

## Definition of done

- Every check passes, and what changed has a test.
- An app that already uses the SDK compiles and works without a change.
- A new public call has its KDoc, its line in `CHANGELOG.md` under "Unreleased", its place in the guide, and its form for Java. If the
  iOS SDK should have it too, it has an issue there.
- What was not done or not tested is in the pull request, with its issue.

## Releases

A maintainer makes each version once its tests pass. Nobody else makes a tag.
