import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.kotlin.jvm)
    `maven-publish`
}

description = "The logic of the Pushroute SDK for Android, as plain Kotlin. Apps use pushroute-fcm, which brings it."

java { withSourcesJar(); sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
// Nothing newer than Java 17: Android has not got it.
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
        freeCompilerArgs.add("-Xjdk-release=17")
        // A second copy, as an annotation, of the map of inlined code that each class has already. Only a debugger that
        // goes step by step inside the SDK reads it, and it is 1 to 2 KB of each module.
        freeCompilerArgs.add("-Xno-source-debug-extension")
        // The marker is for apps; the SDK's own modules use what it marks.
        optIn.add("pushroute.core.InternalPushApi")
    }
}

dependencies {
    api(libs.coroutines.core)

    testImplementation(libs.junit5)
    testImplementation(libs.coroutines.test)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    useJUnitPlatform()
    systemProperty("sdkVersion", project.version)
    // The tests against a real server run only when it is named: PUSH_SERVER=http://localhost:8081.
    val server = providers.environmentVariable("PUSH_SERVER").orElse("")
    inputs.property("pushServer", server)
    // What a server answers is never up to date.
    outputs.upToDateWhen { server.get().isEmpty() }
    outputs.doNotCacheIf("it depends on a server") { server.get().isNotEmpty() }
    // For those tests: the HTTP client of a desktop JVM refuses PATCH, and they lift that.
    if (server.get().isNotEmpty()) jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "pushroute-core"
        }
    }
}
