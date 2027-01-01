# Contributing

Thank you for being here. You do not need to write code to help: a bug report with its steps is worth as much.

- [Ways to help](#ways-to-help)
- [Setting up](#setting-up)
- [Making a change](#making-a-change)
- [The rules of `main`](#the-rules-of-main)
- [The checks](#the-checks)
- [Review and merge](#review-and-merge)
- [Compatibility](#compatibility)
- [Definition of done](#definition-of-done)
- [How a version is released](#how-a-version-is-released)
- [Licence](#licence)

Everybody here follows the [code of conduct](CODE_OF_CONDUCT.md).

## Ways to help

Everything is done in the open, in [issues](https://github.com/PushRoute/pushroute-android/issues).

| You want to | How |
|---|---|
| Report a bug | [Bug report](https://github.com/PushRoute/pushroute-android/issues/new?template=bug_report.yml). Look first if it is there already |
| Ask for something | [Feature request](https://github.com/PushRoute/pushroute-android/issues/new?template=feature_request.yml): the problem, before the solution |
| Fix the documentation | [Documentation](https://github.com/PushRoute/pushroute-android/issues/new?template=documentation.yml), or a pull request straight away |
| Ask how to do something | [Question](https://github.com/PushRoute/pushroute-android/issues/new?template=question.yml). More places in [SUPPORT.md](SUPPORT.md) |
| Write code | An issue with the label [`help wanted`](https://github.com/PushRoute/pushroute-android/labels/help%20wanted) or [`good first issue`](https://github.com/PushRoute/pushroute-android/labels/good%20first%20issue). Say in it that you take it |
| Report a vulnerability | **Never in an issue.** In private: [SECURITY.md](SECURITY.md) |

**For anything larger than a fix, open an issue first** and wait for a maintainer to agree on the design, so that nobody works on something
that will not be merged. A typo or a small fix needs no issue.

A maintainer reads each new issue, which has the label `triage` until then. `needs-info` means that something is missing to go on.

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

## Making a change

1. Fork the repository, and make a branch from `main`: `feat/...`, `fix/...`, `docs/...` or `ci/...`.
2. Make the change with its test. One change in each pull request.
3. Run [the checks](#the-checks) that can run on your machine.
4. Open the pull request against `main`, with its template filled in. A draft is welcome if you want an early opinion.

The title of the pull request becomes the commit on `main`, so it says what changes and has a type:

```
fix: a silent message reaches its first listener on a background thread
feat(in-app): a message can be shown again
```

Types: `feat`, `fix`, `docs`, `test`, `ci`, `build`, `refactor`, `perf`, `chore`. Write in English.

## The rules of `main`

GitHub enforces them:

- **Nobody pushes to `main`.** Every change comes in a pull request.
- **It needs the approval of one maintainer.** A new commit takes the approval away, and it is asked for again.
- **Every required check is green**, and every conversation is resolved.
- **It is merged squashed**, as one commit, and the history of `main` is a line.
- **`main` is never rewritten or deleted**, and the tag of a version never moves.

The administrators of the project may push to `main` without a pull request: it is how the team works on it every day. The tests
run again before anything they push is published.

## The checks

These are required on each pull request:

| Check | Workflow | It says that |
|---|---|---|
| Build and test | `test.yml` | The modules build, their tests pass, the public API is the one kept in `core/api`, `fcm/api` and `calls/api`, Android lint is clean, the SDK stays under its size limits, and the bundle of a release, which is `core` and `fcm`, is complete |
| CodeQL (Kotlin, Python, Actions) | `codeql.yml` | No new vulnerability in the code, the scripts or the workflows |
| Dependencies | `pull-request.yml` | No new dependency with a known vulnerability or with a licence that an app cannot take |
| Workflows | `actions.yml` | Every action is fixed to a full commit, and the Gradle wrapper is one that Gradle published |
| Title | `pull-request.yml` | The title says the type of the change |

If you contribute from a fork, a maintainer starts them after a look at the change.

To run the main ones on your machine:

```
./gradlew test assembleRelease
./gradlew checkKotlinAbi lint
```

The example is not in the default build: `./gradlew -Pexample :example:assembleDebug` when you change it. The tests on an emulator and
against a real server are in the [guide](docs/guide.md#tests).

Others run by themselves, and stop no pull request: `Build and test`, CodeQL and the tests on emulators (`devices.yml`: Android 6, Android 17 and the next beta) every Monday on `main`, and once a month Dependabot proposes the new
versions of the actions.

## Review and merge

A maintainer looks at the design first, then at compatibility and tests, and at the style last. A comment is about the code and never about
who wrote it. If one starts with "nit", it is up to you.

Answer each comment with a change or with a reason. When it is approved and green, a maintainer merges it, and your name stays in the commit.
A pull request with no answer for a long time may be closed: open it again whenever you come back.

## Compatibility

Apps that are in the stores already use this SDK, and nobody updates them all.

**A public call is never removed or changed in a minor version.** `checkKotlinAbi` compares the public API with the one kept in `core/api`,
`fcm/api` and `calls/api`, and fails when a call is gone, changed, or added without being written there. A new call is written with
`./gradlew updateKotlinAbi`, in the same pull request. If one has to break, say so in the description: it is for a major version, and a
maintainer decides.

What an earlier version stored on the device is still read by the new one.

## Definition of done

- Every check passes, and what changed has a test.
- An app that already uses the SDK compiles and works without a change.
- A new public call has its comment, its line in `CHANGELOG.md` under "Unreleased", its place in the [guide](docs/guide.md), and
  its form for Java. If the [iOS SDK](https://github.com/PushRoute/pushroute-ios) should have it too, it has an issue there.
- What was not done or not tested is in the pull request, with its issue.

## How a version is released

Nobody makes a version by hand. A push to `main` starts `release.yml`:

1. `Build and test` runs again on that same commit.
2. The version is the one written in the repository or, when it is out already, the next patch.
3. The files are built and signed, and each one gets a build provenance attestation.
4. They are published to `https://maven.pushroute.dev`. A version that is out is never written again.
5. A commit with the number of the version is tagged, and the page of the version is made from its section of the changelog.

A change that no app receives, as one of the documentation, is merged with `[skip ci]` in its commit and publishes nothing.

Versions follow [Semantic Versioning](https://semver.org). A maintainer raises the major or the minor in the repository; the patch goes up
by itself. You never have to change the version in a pull request.

## Licence

What you contribute is under the [Apache License 2.0](LICENSE) of the project (its section 5). There is nothing to sign.
