import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

description = "The Pushroute SDK for Android: push notifications through Firebase Cloud Messaging, and messages inside the app."

android {
    // The package of the code. The group of the library is another: dev.pushroute.
    namespace = "pushroute"
    compileSdk = 36

    defaultConfig {
        minSdk = 23
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    publishing { singleVariant("release") { withSourcesJar() } }

    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }

    // The tests draw real notifications, with the resources of the library.
    testOptions {
        // As an app that targets the newest Android, which is where the permission has to be asked for.
        targetSdk = 36
        unitTests {
            isIncludeAndroidResources = true
            all {
                // The tests against a real server run only when it is named: PUSH_SERVER=http://localhost:8081.
                val server = providers.environmentVariable("PUSH_SERVER").orElse("")
                it.inputs.property("pushServer", server)
                // What a server answers is never up to date.
                it.outputs.upToDateWhen { server.get().isEmpty() }
                it.outputs.doNotCacheIf("it depends on a server") { server.get().isNotEmpty() }
                // For those tests: the HTTP client of a desktop JVM refuses PATCH, and they lift that.
                if (server.get().isNotEmpty()) it.jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
                // A failure on CI says which wait ran out, not only the line of the helper.
                it.testLogging { exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
            }
        }
    }

    // What the tests on the JVM and the ones on a device share: the calls of an app's backend.
    for (name in listOf("test", "androidTest")) sourceSets.getByName(name).java.srcDir("src/live/kotlin")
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
    api(project(":core"))
    api(libs.coroutines.core)
    implementation(libs.androidx.core)
    // An app that uses this module has Firebase Messaging anyway; `api` lets it use the same version.
    api(libs.firebase.messaging)
    // The card of Google Play to review the app. A message asks for it, and not the app, so the developer has nothing to add.
    implementation(libs.play.review)

    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.coroutines.test)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "pushroute-fcm"
            afterEvaluate { from(components["release"]) }
        }
    }
}
