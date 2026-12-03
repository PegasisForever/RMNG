import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.rmng.watch.phone"
    // API 37, minor 1: Compose 1.13 (compose-bom 2026.11.01) requires compileSdk 37.1.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        // The Data Layer pairs the watch and phone apps by package name and signing key.
        applicationId = "dev.rmng.watch"
        minSdk = 31
        targetSdk = 37
        versionCode = 4
        versionName = "0.2.2"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("keystore/debug.jks")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    lint {
        // The phone-only test and screenshot dependencies are declared in this file, not in the
        // version catalog the three modules share.
        disable += "UseTomlInstead"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric reads the merged resources and manifest.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            // Roborazzi writes the screenshot tests' PNGs on every run, so
            // :phone:testDebugUnitTest leaves them in build/outputs/roborazzi.
            test.systemProperty("roborazzi.test.record", "true")
            test.systemProperty("roborazzi.record.filePathStrategy", "relativePathFromRoborazziContextOutputDirectory")
            test.systemProperty("roborazzi.output.dir", layout.buildDirectory.dir("outputs/roborazzi").get().asFile.path)
            test.maxHeapSize = "3g"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The watch finds the phone relay by the android_wear_capabilities array (res/values/wear.xml).
// Nothing in code reads it, so the resource shrinker drops it unless res/raw/keep.xml keeps it.
// This fails a release build whose APK lost it.
val buildTools = android.buildToolsVersion
val verifyRelayCapability = tasks.register("verifyReleaseRelayCapability") {
    val apk = layout.buildDirectory.file("outputs/apk/release/phone-release.apk")
    val aapt2 = androidComponents.sdkComponents.sdkDirectory.map { it.dir("build-tools/$buildTools").file("aapt2") }
    doLast {
        val out = ProcessBuilder(aapt2.get().asFile.path, "dump", "resources", apk.get().asFile.path)
            .redirectErrorStream(true)
            .start()
            .inputStream.bufferedReader().readText()
        val at = out.indexOf("array/android_wear_capabilities")
        check(at >= 0 && out.substring(at, minOf(out.length, at + 300)).contains("\"rmng_relay\"")) {
            "phone-release.apk has no android_wear_capabilities with rmng_relay: the watch cannot find the phone relay"
        }
    }
}
tasks.matching { it.name == "assembleRelease" }.configureEach { finalizedBy(verifyRelayCapability) }

dependencies {
    implementation(project(":shared"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)
    // Installs the libraries' Baseline Profiles on a sideloaded release build.
    implementation(libs.androidx.profileinstaller)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.play.services.wearable)
    // "Open on watch" on the attention notification starts the watch app from the phone.
    implementation(libs.wear.remote.interactions)
    // The home screen widget.
    implementation(libs.glance.appwidget)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // The notification actions' tests answer the receiver's calls with a fake control server.
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.glance.appwidget.testing)

    // Screenshot tests: Compose on Robolectric, captured with Roborazzi. The version catalog in
    // watch/gradle is shared with the other modules, so these coordinates live here.
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.79.0")
}
