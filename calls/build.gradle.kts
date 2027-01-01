import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// Built and tested, and not published: the platform does not offer them yet.
description = "Incoming calls of the Pushroute SDK for Android: the phone rings with the call notification of the system."

android {
    namespace = "pushroute.calls"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
    }

    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

    // The tests draw real notifications, with the resources of the library.
    testOptions {
        // As an app that targets the newest Android, which is where the permission has to be asked for.
        targetSdk = 36
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    explicitApi()
    // The public API is kept in api/, and CI fails when a public call is gone or changed: `./gradlew checkKotlinAbi`.
    // A change on purpose is written there with `./gradlew updateKotlinAbi`, and its pull request says why.
    @OptIn(ExperimentalAbiValidation::class)
    abiValidation { enabled.set(true) }
    // Apps on Kotlin 1.9 or later, as most React Native and Flutter apps still are, can read what this
    // writes: the compiler of an app reads one version ahead of its own, and no more.
    coreLibrariesVersion = "2.0.21"
    compilerOptions {
        languageVersion = KotlinVersion.KOTLIN_2_0
        apiVersion = KotlinVersion.KOTLIN_2_0
        jvmTarget = JvmTarget.JVM_17
        // A second copy, as an annotation, of the map of inlined code that each class has already. Only a debugger that
        // goes step by step inside the SDK reads it, and it is 1 to 2 KB of each module.
        freeCompilerArgs.add("-Xno-source-debug-extension")
        optIn.add("pushroute.core.InternalPushApi")
    }
}

dependencies {
    api(project(":fcm"))
    implementation(libs.androidx.core)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
}

// What `fcm` has for the calls, `PushDoor`, is internal: no app sees it. This module does, as the tests of `fcm` do.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach { friendPaths.from(libraries.filter { "/fcm/" in it.invariantSeparatorsPath }) }
