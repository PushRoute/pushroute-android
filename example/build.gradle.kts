import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.google.services) apply false
}

// Without the file of a Firebase project the app still builds and runs; it only gets no push token.
if (file("google-services.json").exists()) apply(plugin = libs.plugins.google.services.get().pluginId)

// From ~/.gradle/gradle.properties or -P on the command line: see the README of this module.
fun setting(name: String, fallback: String): String = providers.gradleProperty("example.$name").orElse(fallback).get()

android {
    namespace = "pushroute.example"
    compileSdk = 36

    defaultConfig {
        // The same one as in google-services.json.
        applicationId = setting("applicationId", "pushroute.example")
        minSdk = 23
        targetSdk = 36
        versionCode = 1
        versionName = "0.5.0"
        buildConfigField("String", "PUSH_APP_ID", "\"${setting("appId", "example")}\"")
        buildConfigField("String", "PUSH_APP_KEY", "\"${setting("appKey", "")}\"")
        buildConfigField("String", "PUSH_BASE_URL", "\"${setting("baseUrl", "https://api.push.example.com")}\"")
    }

    buildTypes {
        release {
            // Shrunk as a real app would be, which also tries the rules the SDK ships.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }

dependencies {
    implementation(project(":fcm"))
}
