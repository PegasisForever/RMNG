// AGP 9 has Kotlin built in and pulls an older Kotlin Gradle plugin at runtime. The classpath
// entry below raises it to the catalog's Kotlin version, which the compose and serialization
// compiler plugins must match.
buildscript {
    dependencies {
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
