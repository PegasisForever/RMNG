package dev.rmng.watch.wear.face

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.wear.watchfacepush.WatchFacePushManager
import androidx.wear.watchfacepush.WatchFacePushManager.AddWatchFaceException
import androidx.wear.watchfacepush.WatchFacePushManager.IsWatchFaceActiveException
import androidx.wear.watchfacepush.WatchFacePushManager.ListWatchFacesException
import androidx.wear.watchfacepush.WatchFacePushManager.SetWatchFaceAsActiveException
import androidx.wear.watchfacepush.WatchFacePushManager.UpdateWatchFaceException
import androidx.wear.watchfacepush.WatchFacePushManagerFactory
import dev.rmng.watch.shared.rmngDataStore
import dev.rmng.watch.wear.R
import dev.rmng.watch.wear.face.FacePushException.Failure
import dev.rmng.watch.wear.graph
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The runtime permission that lets the app set its pushed face as the watch face. */
const val SET_ACTIVE_PERMISSION = "com.google.wear.permission.SET_PUSHED_WATCH_FACE_AS_ACTIVE"

/** Where the wear build puts the face APK (BundleWatchFace in wear/build.gradle.kts). */
const val FACE_ASSET = "default_watchface.apk"

/** The [FacePush] of the app, wired to the watch's Watch Face Push service. */
fun facePush(context: Context): FacePush {
    val app = context.applicationContext
    val bundle = readFaceBundle(app)
    val api = if (bundle != null) PlatformFacePushApi.create(app) else null
    return FacePush(bundle, api, StoreFaceMemory(app)) {
        app.checkSelfPermission(SET_ACTIVE_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * The face this build bundles, or null when the build left it out: the wear build writes an
 * empty token and no asset when its validator could not run.
 */
fun readFaceBundle(context: Context): FaceBundle? {
    val token = context.getString(R.string.default_wf_token)
    val pkg = context.getString(R.string.default_wf_package)
    if (token.isBlank() || pkg.isBlank()) return null
    val hasApk = try {
        context.assets.open(FACE_ASSET).close()
        true
    } catch (_: IOException) {
        false
    }
    return if (hasApk) FaceBundle(pkg, context.resources.getInteger(R.integer.default_wf_version).toLong(), token) else null
}

/** [FacePushApi] over androidx.wear.watchfacepush. */
class PlatformFacePushApi private constructor(
    private val context: Context,
    private val manager: WatchFacePushManager,
) : FacePushApi {
    override suspend fun list(): FaceSlots = call {
        val response = manager.listWatchFaces()
        FaceSlots(response.installedWatchFaceDetails.map { it.slot() }, response.remainingSlotCount)
    }

    override suspend fun add(bundle: FaceBundle): FaceSlot = call {
        withApk { manager.addWatchFace(it, bundle.token).slot() }
    }

    override suspend fun update(slotId: String, bundle: FaceBundle): FaceSlot = call {
        withApk { manager.updateWatchFace(slotId, it, bundle.token).slot() }
    }

    override suspend fun isActive(packageName: String): Boolean = call { manager.isWatchFaceActive(packageName) }

    override suspend fun setActive(slotId: String) = call { manager.setWatchFaceAsActive(slotId) }

    private fun WatchFacePushManager.WatchFaceDetails.slot() = FaceSlot(slotId, packageName, versionCode)

    /** Copies the asset to a file, because the service reads the APK through a file descriptor. */
    private suspend fun <T> withApk(block: suspend (ParcelFileDescriptor) -> T): T {
        val file = withContext(Dispatchers.IO) {
            File(context.cacheDir, FACE_ASSET).also { out ->
                context.assets.open(FACE_ASSET).use { input -> out.outputStream().use { input.copyTo(it) } }
            }
        }
        try {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { block(it) }
        } finally {
            file.delete()
        }
    }

    private suspend fun <T> call(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw facePushFailure(e)
    }

    companion object {
        /**
         * The watch's manager, or null below Wear OS 6, or when the watch lacks the wear-sdk
         * library the manager loads (the manifest does not require it).
         */
        fun create(context: Context): PlatformFacePushApi? {
            if (!WatchFacePushManagerFactory.isSupported()) return null
            return try {
                PlatformFacePushApi(context, WatchFacePushManagerFactory.createWatchFacePushManager(context))
            } catch (e: LinkageError) {
                Log.w(TAG, "Watch Face Push is not available", e)
                null
            } catch (e: RuntimeException) {
                Log.w(TAG, "Watch Face Push is not available", e)
                null
            }
        }
    }
}

/** The library's error codes as [FacePushException]s, with reasons that fit the watch. */
fun facePushFailure(e: Throwable): FacePushException = when (e) {
    is FacePushException -> e
    is AddWatchFaceException -> when (e.errorCode) {
        AddWatchFaceException.ERROR_SLOT_LIMIT_REACHED -> FacePushException(Failure.SLOT_LIMIT, "No watch face slot left", e)
        AddWatchFaceException.ERROR_UNEXPECTED_CONTENT -> FacePushException(Failure.OTHER, REJECTED_CONTENT, e)
        AddWatchFaceException.ERROR_INVALID_PACKAGE_NAME -> FacePushException(Failure.OTHER, REJECTED_PACKAGE, e)
        AddWatchFaceException.ERROR_MALFORMED_WATCHFACE_APK -> FacePushException(Failure.OTHER, REJECTED_APK, e)
        AddWatchFaceException.ERROR_INVALID_VALIDATION_TOKEN -> FacePushException(Failure.OTHER, REJECTED_TOKEN, e)
        else -> FacePushException(Failure.OTHER, NO_SERVICE, e)
    }
    is UpdateWatchFaceException -> when (e.errorCode) {
        UpdateWatchFaceException.ERROR_INVALID_SLOT_ID -> FacePushException(Failure.SLOT_GONE, FACE_GONE, e)
        UpdateWatchFaceException.ERROR_UNEXPECTED_CONTENT -> FacePushException(Failure.OTHER, REJECTED_CONTENT, e)
        UpdateWatchFaceException.ERROR_INVALID_PACKAGE_NAME -> FacePushException(Failure.OTHER, REJECTED_PACKAGE, e)
        UpdateWatchFaceException.ERROR_MALFORMED_WATCHFACE_APK -> FacePushException(Failure.OTHER, REJECTED_APK, e)
        UpdateWatchFaceException.ERROR_INVALID_VALIDATION_TOKEN -> FacePushException(Failure.OTHER, REJECTED_TOKEN, e)
        else -> FacePushException(Failure.OTHER, NO_SERVICE, e)
    }
    is SetWatchFaceAsActiveException -> when (e.errorCode) {
        SetWatchFaceAsActiveException.ERROR_MISSING_PERMISSION -> FacePushException(Failure.NO_PERMISSION, "Permission needed", e)
        SetWatchFaceAsActiveException.ERROR_MAXIMUM_ATTEMPTS_REACHED -> FacePushException(Failure.ATTEMPTS_USED, "Already set once", e)
        SetWatchFaceAsActiveException.ERROR_INVALID_SLOT_ID -> FacePushException(Failure.SLOT_GONE, FACE_GONE, e)
        else -> FacePushException(Failure.OTHER, NO_SERVICE, e)
    }
    is IsWatchFaceActiveException -> when (e.errorCode) {
        IsWatchFaceActiveException.ERROR_INVALID_PACKAGE_NAME -> FacePushException(Failure.SLOT_GONE, FACE_GONE, e)
        else -> FacePushException(Failure.OTHER, NO_SERVICE, e)
    }
    is ListWatchFacesException -> FacePushException(Failure.OTHER, NO_SERVICE, e)
    is IOException -> FacePushException(Failure.OTHER, "Can't read the bundled face", e)
    else -> FacePushException(Failure.OTHER, e.message ?: e.javaClass.simpleName, e)
}

private const val NO_SERVICE = "The watch face service did not answer"
private const val FACE_GONE = "The face was removed from the watch"
private const val REJECTED_CONTENT = "The watch refused the face's files"
private const val REJECTED_PACKAGE = "The watch refused the face's package name"
private const val REJECTED_APK = "The bundled face is not a valid APK"
private const val REJECTED_TOKEN = "The watch refused the face's token"

/** [FaceMemory] in the app's DataStore, under "wear.face." keys. */
class StoreFaceMemory(context: Context) : FaceMemory {
    private val store = context.applicationContext.rmngDataStore

    override suspend fun activationUsed(): Boolean = store.data.first()[ACTIVATION_USED] ?: false

    override suspend fun setActivationUsed() {
        store.edit { it[ACTIVATION_USED] = true }
    }

    override suspend fun permissionAsked(): Boolean = store.data.first()[PERMISSION_ASKED] ?: false

    override suspend fun setPermissionAsked() {
        store.edit { it[PERMISSION_ASKED] = true }
    }

    private companion object {
        val ACTIVATION_USED = booleanPreferencesKey("wear.face.activationUsed")
        val PERMISSION_ASKED = booleanPreferencesKey("wear.face.permissionAsked")
    }
}

/**
 * An app update leaves a pushed face as it was. On MY_PACKAGE_REPLACED this pushes the newly
 * bundled face over an older installed copy. Android sends that broadcast only to an app that
 * has run once since it was installed.
 */
class FaceUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val graph = context.graph
        if (!graph.face.available) return
        val pending = goAsync()
        graph.scope.launch {
            try {
                // A receiver has about 10 seconds.
                val pushed = withTimeoutOrNull(UPDATE_TIMEOUT_MS) { graph.face.updateInstalled() }
                Log.i(TAG, "Bundled watch face pushed after the update: $pushed")
            } finally {
                pending.finish()
            }
        }
    }
}

private const val UPDATE_TIMEOUT_MS = 9_000L
private const val TAG = "FacePush"
