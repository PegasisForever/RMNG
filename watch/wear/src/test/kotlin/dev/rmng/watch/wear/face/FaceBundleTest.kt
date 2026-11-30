package dev.rmng.watch.wear.face

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.rmng.watch.wear.R
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * The face the debug build bundles (BundleWatchFace in wear/build.gradle.kts): the watchface
 * module's APK, its token, and the manifest meta-data Watch Face Push reads.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36])
class FaceBundleTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val token = context.getString(R.string.default_wf_token)
    private val tokenKey = "com.google.android.wearable.marketplace.DEFAULT_WATCHFACE_VALIDATION_TOKEN"

    private fun faceBuild(key: String): String =
        Regex("""$key\s*=\s*"?([^"\s]+)"?""").find(FaceFiles.buildScript.readText())!!.groupValues[1]

    private fun assetEntries(): List<String> = ZipInputStream(context.assets.open(FACE_ASSET)).use { zip ->
        generateSequence { zip.nextEntry }.map { it.name }.toList()
    }

    /** The token meta-data. A @string value reaches the Bundle as its resource id. */
    private fun metaData(): String? {
        val data = context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
        if (data == null || !data.containsKey(tokenKey)) return null
        return data.getString(tokenKey) ?: context.getString(data.getInt(tokenKey))
    }

    @Test fun theBundleIsTheFaceModulesApkWithAToken() {
        assumeTrue("the build's validator ran", token.isNotBlank())
        val bundle = readFaceBundle(context)
        assertNotNull(bundle)
        bundle!!
        assertEquals(faceBuild("applicationId"), bundle.packageName)
        assertTrue(bundle.packageName.startsWith("${context.packageName}.watchfacepush."))
        assertEquals(faceBuild("versionCode").toLong(), bundle.versionCode)
        // validator-push tokens are two base64 parts, the second the validator's version.
        assertTrue(bundle.token, Regex("""[A-Za-z0-9+/]+=*:[A-Za-z0-9+/]+=*""").matches(bundle.token))

        val entries = assetEntries()
        assertTrue("AndroidManifest.xml" in entries)
        assertTrue("resources.arsc" in entries)
        assertFalse("Watch Face Push refuses code: $entries", entries.any { it.endsWith(".dex") })
    }

    @Test fun theManifestNamesTheTokenExactlyWhenTheFaceIsBundled() {
        if (token.isBlank()) {
            assertNull(readFaceBundle(context))
            assertNull(metaData())
            return
        }
        assertEquals(token, metaData())
    }
}
