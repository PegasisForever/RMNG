import com.android.build.api.variant.BuiltArtifactsLoader
import java.io.ByteArrayOutputStream
import java.util.jar.JarFile
import org.gradle.process.ExecOperations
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

composeCompiler {
    // The shared module's models count as stable, so an equal card skips recomposition.
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose-stability.conf"))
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
    // Installs the Baseline Profile (src/main/baseline-prof.txt and the libraries' own) on a
    // sideloaded release build.
    implementation(libs.androidx.profileinstaller)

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
    implementation(libs.wear.watchfacepush)
    implementation(libs.wear)
    implementation(libs.wear.input)
    implementation(libs.wear.ongoing)
    // Open on phone: RemoteActivityHelper, the same version as the phone app's.
    implementation(libs.wear.remote.interactions)
    implementation(libs.play.services.wearable)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    // Evaluates the tile's dynamic expressions on a test clock, as the renderer does.
    testImplementation(libs.wear.protolayout.expression.pipeline)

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

/**
 * Bundles the RMNG watch face for Watch Face Push: the face APK as assets/default_watchface.apk,
 * its validation token as @string/default_wf_token with the manifest meta-data Watch Face Push
 * reads, and the face's package and version code as resources. The token comes from Google's
 * validator-push CLI, run on the face APK for this app's package.
 *
 * When the CLI cannot be resolved or run, or the face fails a check, the task logs why and
 * writes an empty token and no APK or meta-data. The app then hides its install entry.
 */
abstract class BundleWatchFace : DefaultTask() {
    @get:Inject abstract val exec: ExecOperations

    /** The face module's APK folder for this build type. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val faceApk: ConfigurableFileCollection

    /** The validator-push CLI jar, or nothing when it could not be resolved. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val validator: ConfigurableFileCollection

    @get:Input abstract val validatorName: Property<String>

    /** The app that pushes the face. Its token is valid for this package only. */
    @get:Input abstract val appPackage: Property<String>

    @get:Internal abstract val loader: Property<BuiltArtifactsLoader>

    @get:OutputDirectory abstract val assets: DirectoryProperty
    @get:OutputDirectory abstract val res: DirectoryProperty
    @get:OutputFile abstract val manifest: RegularFileProperty

    init {
        // A run that bundled no face runs again on the next build, so a failure that has
        // passed, such as a network error, does not stay cached.
        outputs.upToDateWhen { assets.get().asFile.resolve("default_watchface.apk").isFile }
    }

    @TaskAction
    fun bundle() {
        val assetsDir = assets.get().asFile.apply { deleteRecursively(); mkdirs() }
        val values = res.get().asFile.apply { deleteRecursively() }.resolve("values").apply { mkdirs() }
        val built = loader.get().load(faceApk) ?: throw GradleException("No watch face APK in ${faceApk.files}")
        val element = built.elements.singleOrNull() ?: throw GradleException("Expected one watch face APK, found ${built.elements.size}")
        val apk = File(element.outputFile)
        val token = try {
            validate(apk)
        } catch (e: Exception) {
            logger.warn("RMNG watch face not bundled, so the watch hides \"Install RMNG watch face\": ${e.message}")
            null
        }
        if (token != null) apk.copyTo(assetsDir.resolve("default_watchface.apk"))
        values.resolve("face_push.xml").writeText(
            """
            |<?xml version="1.0" encoding="utf-8"?>
            |<!-- Written by the wear build's BundleWatchFace task. -->
            |<resources>
            |    <string name="default_wf_token" translatable="false">${token.orEmpty()}</string>
            |    <string name="default_wf_package" translatable="false">${if (token != null) built.applicationId else ""}</string>
            |    <integer name="default_wf_version">${if (token != null) element.versionCode ?: 0 else 0}</integer>
            |</resources>
            |""".trimMargin(),
        )
        val metaData = if (token == null) "" else """
            |    <application>
            |        <meta-data
            |            android:name="com.google.android.wearable.marketplace.DEFAULT_WATCHFACE_VALIDATION_TOKEN"
            |            android:value="@string/default_wf_token" />
            |    </application>
            |""".trimMargin()
        manifest.get().asFile.writeText(
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n" +
                "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\">\n$metaData</manifest>\n",
        )
    }

    /** Runs the CLI on [apk] and returns its token. Throws with the reason when there is none. */
    private fun validate(apk: File): String {
        val jar = validator.files.singleOrNull { it.name.endsWith(".jar") }
            ?: throw GradleException("${validatorName.get()} could not be resolved")
        val main = JarFile(jar).use { it.manifest?.mainAttributes?.getValue("Main-Class") }
            ?: throw GradleException("${jar.name} names no Main-Class")
        val out = ByteArrayOutputStream()
        val result = exec.javaexec {
            classpath(jar)
            mainClass.set(main)
            args("--apk_path=${apk.absolutePath}", "--package_name=${appPackage.get()}")
            standardOutput = out
            errorOutput = out
            isIgnoreExitValue = true
        }
        val text = out.toString(Charsets.UTF_8)
        // The CLI exits 0 when a check fails too. Only a token line means the face passed.
        Regex("""generated token: (\S+)""").find(text)?.let { return it.groupValues[1] }
        val failures = text.lines().filter { it.startsWith("Failed check") || it.contains("error", ignoreCase = true) }
        throw GradleException("${jar.name} gave no token (exit ${result.exitValue}): ${failures.ifEmpty { text.lines().take(5) }.joinToString(" | ")}")
    }
}

// The validator CLI is a single runnable jar. A lenient view lets an offline build go on
// without it: the task then bundles no face.
val faceValidator: Configuration = configurations.create("faceValidator") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}
dependencies { faceValidator(libs.watchface.validator.push.cli) }

androidComponents {
    onVariants { variant ->
        val faceApk = configurations.create("${variant.name}FaceApk") {
            isCanBeConsumed = false
            isCanBeResolved = true
            attributes {
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, "${variant.name}FaceApk"))
            }
        }
        dependencies { add(faceApk.name, project(":watchface")) }
        val task = tasks.register<BundleWatchFace>("bundle${variant.name.replaceFirstChar(Char::titlecase)}WatchFace") {
            this.faceApk.from(faceApk)
            validator.from(faceValidator.incoming.artifactView { isLenient = true }.files)
            validatorName.set(libs.watchface.validator.push.cli.map { "${it.module}:${it.version}" })
            appPackage.set(variant.applicationId)
            loader.set(variant.artifacts.getBuiltArtifactsLoader())
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, BundleWatchFace::assets)
        variant.sources.res?.addGeneratedSourceDirectory(task, BundleWatchFace::res)
        variant.sources.manifests.addGeneratedManifestFile(task, BundleWatchFace::manifest)
    }
}
