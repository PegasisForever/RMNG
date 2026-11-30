// The RMNG watch face: a Watch Face Format package with resources only (no code, no Kotlin).
import com.android.build.api.artifact.SingleArtifact

plugins {
    alias(libs.plugins.android.application)
}

android {
    enableKotlin = false
    namespace = "dev.rmng.watch.watchfacepush.fleet"
    compileSdk = 37

    defaultConfig {
        // Watch Face Push accepts only `<app package>.watchfacepush.<name>`, so the sideloaded
        // face and a pushed one are the same package. The wear app's SAFE_WATCH_FACES names it.
        applicationId = "dev.rmng.watch.watchfacepush.fleet"
        // Watch Face Format 4 needs Wear OS 6 (API 36).
        minSdk = 36
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        // Google's Watch Face Push guide asks for a face key apart from the app's key. Every
        // build of the face, sideloaded or pushed, carries this one, so either install can
        // replace the other.
        create("face") {
            storeFile = rootProject.file("keystore/watchface.jks")
            storePassword = "android"
            keyAlias = "watchface"
            keyPassword = "android"
        }
    }

    buildTypes {
        // R8 drops the R classes, so the APK holds no dex file. Watch Face Push rejects a face
        // with one.
        debug {
            isMinifyEnabled = true
            // There is no code to debug, and AGP warns about a debuggable minified build.
            isDebuggable = false
            signingConfig = signingConfigs.getByName("face")
        }
        release {
            isMinifyEnabled = true
            // Resource shrinking would drop the face XML: no code references it.
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("face")
        }
    }

    lint {
        // The face XML names its strings and the preview by name, which lint does not read.
        // So every resource looks unused, and shrinking resources would drop them all.
        disable += listOf("UnusedResources", "NotShrinkingResources")
    }
}

// The wear app bundles this face. Each build type offers its APK folder (the APK and AGP's
// output-metadata.json) as `<build type>FaceApk`, which the wear build of the same build type
// resolves.
androidComponents {
    onVariants { variant ->
        configurations.create("${variant.name}FaceApk") {
            isCanBeConsumed = true
            isCanBeResolved = false
            attributes {
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, "${variant.name}FaceApk"))
            }
            outgoing.artifact(variant.artifacts.get(SingleArtifact.APK))
        }
    }
}
