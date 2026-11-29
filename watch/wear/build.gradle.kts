import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    // JVM screenshot tests of the round screens (Robolectric native graphics).
    id("io.github.takahirom.roborazzi") version "1.79.0"
}

android {
    namespace = "dev.rmng.watch.wear"
    // API 37, minor 1: Compose 1.13 (compose-bom 2026.11.01) requires compileSdk 37.1.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        // The Data Layer pairs the watch and phone apps by package name and signing key.
        applicationId = "dev.rmng.watch"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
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
            isMinifyEnabled = false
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
        // The wear-only test and screenshot dependencies are declared in this file, not in the
        // version catalog the three modules share.
        disable += "UseTomlInstead"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // Robolectric screenshot tests read the app's resources: the debug build's Roboto Flex
        // (src/debug), which Robolectric's system fonts lack, and Google Sans Code.
        unitTests.isIncludeAndroidResources = true
        unitTests.all { test ->
            test.maxHeapSize = "3g"
            test.systemProperty("robolectric.graphicsMode", "NATIVE")
            test.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":shared"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.play.services)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    // Wear Compose Material 3 only. Do not add the phone's androidx.compose.material3 here.
    implementation(libs.wear.compose.material3)
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.navigation)
    // Shape morphing for the loading indicator (already a runtime dependency of Wear Material 3).
    implementation("androidx.graphics:graphics-shapes:1.1.0")
    debugImplementation(libs.wear.compose.ui.tooling)

    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    implementation(libs.wear.protolayout.material3)
    implementation(libs.wear.protolayout.expression)
    implementation(libs.wear.complications.data.source.ktx)
    implementation(libs.wear)
    implementation(libs.wear.input)
    implementation(libs.wear.ongoing)
    implementation(libs.play.services.wearable)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)

    // Screenshot tests: Robolectric renders the composables, Roborazzi writes the PNGs.
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.79.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.79.0")
    // The tile screenshot tests render through the real renderer. Its resources reach the
    // unit test R class only from a main or debug configuration.
    debugImplementation("androidx.wear.tiles:tiles-renderer:1.6.2")
}
