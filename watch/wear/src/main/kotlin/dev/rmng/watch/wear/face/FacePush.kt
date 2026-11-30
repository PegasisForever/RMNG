package dev.rmng.watch.wear.face

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A watch face this app added through Watch Face Push. */
data class FaceSlot(val slotId: String, val packageName: String, val versionCode: Long)

/** The faces this app added, and how many more it may add. */
data class FaceSlots(val faces: List<FaceSlot>, val remaining: Int)

/** The face built into this APK: `assets/default_watchface.apk` and its validation token. */
data class FaceBundle(val packageName: String, val versionCode: Long, val token: String)

/** The Watch Face Push calls [FacePush] makes. [PlatformFacePushApi] is the watch's. */
interface FacePushApi {
    suspend fun list(): FaceSlots
    suspend fun add(bundle: FaceBundle): FaceSlot
    suspend fun update(slotId: String, bundle: FaceBundle): FaceSlot
    suspend fun isActive(packageName: String): Boolean
    suspend fun setActive(slotId: String)
}

/** What [FacePush] keeps across app starts. */
interface FaceMemory {
    /** The app has set its face active once. The watch allows that once only. */
    suspend fun activationUsed(): Boolean
    suspend fun setActivationUsed()

    /** The set-active permission prompt has shown. The watch shows it once only. */
    suspend fun permissionAsked(): Boolean
    suspend fun setPermissionAsked()
}

/** A failed Watch Face Push call: what went wrong, and a [reason] short enough for the watch. */
class FacePushException(val failure: Failure, val reason: String, cause: Throwable? = null) : Exception(reason, cause) {
    enum class Failure {
        /** The app has no free slot. */
        SLOT_LIMIT,

        /** The slot or package no longer holds this app's face: the user removed it. */
        SLOT_GONE,

        /** SET_PUSHED_WATCH_FACE_AS_ACTIVE is not granted. */
        NO_PERMISSION,

        /** The one set-active call is used up. */
        ATTEMPTS_USED,

        /** Anything else: a refused face, a service that does not answer, a file error. */
        OTHER,
    }
}

/** What the watch face entry in Settings shows. */
sealed interface FaceState {
    /** The build bundles no face, or the watch has no Watch Face Push (before Wear OS 6). */
    data object Hidden : FaceState

    /** Reading the watch's faces. */
    data object Checking : FaceState

    /** Not installed, and a slot is free. */
    data object Ready : FaceState

    data class Working(val step: Step) : FaceState {
        enum class Step { ADDING, UPDATING, ACTIVATING }
    }

    /**
     * Installed. [active]: it is the watch face now. [canActivate]: the app has not used its
     * one set-active call, so it can still make the face active.
     */
    data class Installed(val active: Boolean, val canActivate: Boolean) : FaceState

    /**
     * Installed, and setting it active waits for SET_PUSHED_WATCH_FACE_AS_ACTIVE. [canAsk]:
     * the system prompt has not shown yet. After one prompt only the app's settings page can
     * grant it.
     */
    data class NeedsPermission(val canAsk: Boolean) : FaceState

    /** Not installed, and every slot of this app is taken. */
    data object NoSlot : FaceState

    data class Failed(val reason: String) : FaceState
}

/**
 * Installs the bundled RMNG watch face with Watch Face Push, sets it active once, and pushes a
 * newer bundled face over an older installed one. One call runs at a time. The face counts as
 * this app's when its package is [FaceBundle.packageName], and as older when its version code
 * is lower than the bundle's.
 *
 * [hasPermission] reads SET_PUSHED_WATCH_FACE_AS_ACTIVE. [bundle] or [api] is null when the
 * build has no face or the watch has no Watch Face Push. The state is then [FaceState.Hidden].
 */
class FacePush(
    private val bundle: FaceBundle?,
    private val api: FacePushApi?,
    private val memory: FaceMemory,
    private val hasPermission: () -> Boolean,
) {
    /** What the entry does after a call: nothing more, or show the permission prompt. */
    enum class Next { DONE, ASK_PERMISSION }

    val available: Boolean = bundle != null && api != null

    private val _state = MutableStateFlow(if (available) FaceState.Checking else FaceState.Hidden)
    val state: StateFlow<FaceState> = _state.asStateFlow()

    private val mutex = Mutex()

    /** A set-active waits for the permission: the next [refresh] finishes it once granted. */
    private var waitingForPermission = false

    /**
     * Reads the watch's faces into the state. It pushes the bundled face over an older
     * installed copy, and finishes a set-active that waited for the permission once the
     * permission is granted. It never shows the prompt. Skipped while another call runs.
     */
    suspend fun refresh() {
        if (!available || mutex.isLocked) return
        exclusive {
            val slots = api!!.list()
            val own = slots.faces.ownFace()
            if (own == null) {
                waitingForPermission = false
                _state.value = if (slots.remaining > 0) FaceState.Ready else FaceState.NoSlot
                return@exclusive Next.DONE
            }
            // Google's guide: ask before an update, not right after it. A face that was active
            // stays active through a successful update.
            val active = api.isActive(bundle!!.packageName)
            val slot = if (own.versionCode < bundle.versionCode) push(own) else own
            when {
                active -> installed(active = true)
                waitingForPermission && hasPermission() -> activate(slot)
                waitingForPermission -> needsPermission()
                else -> installed(active = false)
            }
            Next.DONE
        }
    }

    /**
     * The entry's main action: adds the face, or pushes the bundled face over an older copy,
     * then sets it active. Returns [Next.ASK_PERMISSION] when the prompt should show now.
     */
    suspend fun install(): Next {
        if (!available) return Next.DONE
        return exclusive {
            _state.value = FaceState.Working(FaceState.Working.Step.ADDING)
            val slots = api!!.list()
            val own = slots.faces.ownFace()
            when {
                own == null && slots.remaining <= 0 -> {
                    _state.value = FaceState.NoSlot
                    Next.DONE
                }
                own == null -> activate(api.add(bundle!!))
                api.isActive(bundle!!.packageName) -> {
                    if (own.versionCode < bundle.versionCode) push(own)
                    installed(active = true)
                    Next.DONE
                }
                else -> activate(if (own.versionCode < bundle.versionCode) push(own) else own)
            }
        }
    }

    /** Sets the installed face active. Returns [Next.ASK_PERMISSION] when the prompt should show now. */
    suspend fun activate(): Next {
        if (!available) return Next.DONE
        return exclusive {
            val own = api!!.list().faces.ownFace()
            if (own == null) {
                _state.value = FaceState.Ready
                Next.DONE
            } else {
                activate(own)
            }
        }
    }

    /**
     * The prompt's answer. Granted, the face is set active. The activity resumes as the prompt
     * closes, so a [refresh] may have set it already: only the call that finds the set-active
     * still waiting makes it.
     */
    suspend fun onPermissionResult(granted: Boolean) {
        if (!available) return
        exclusive {
            memory.setPermissionAsked()
            when {
                !granted -> {
                    waitingForPermission = true
                    _state.value = FaceState.NeedsPermission(canAsk = false)
                    Next.DONE
                }
                !waitingForPermission -> Next.DONE
                else -> {
                    val own = api!!.list().faces.ownFace()
                    if (own == null) {
                        waitingForPermission = false
                        _state.value = FaceState.Ready
                        Next.DONE
                    } else {
                        activate(own)
                    }
                }
            }
        }
    }

    /**
     * For an app update: pushes the bundled face over an older installed copy, which keeps the
     * face's settings. Returns whether it pushed. Errors leave the state as it was.
     */
    suspend fun updateInstalled(): Boolean {
        if (!available) return false
        return mutex.withLock {
            try {
                val own = api!!.list().faces.ownFace() ?: return@withLock false
                if (own.versionCode >= bundle!!.versionCode) return@withLock false
                api.update(own.slotId, bundle)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun List<FaceSlot>.ownFace(): FaceSlot? = firstOrNull { it.packageName == bundle!!.packageName }

    /** Pushes the bundle into [own]'s slot, or adds it when the user removed that face meanwhile. */
    private suspend fun push(own: FaceSlot): FaceSlot {
        _state.value = FaceState.Working(FaceState.Working.Step.UPDATING)
        return try {
            api!!.update(own.slotId, bundle!!)
        } catch (e: FacePushException) {
            if (e.failure != FacePushException.Failure.SLOT_GONE) throw e
            _state.value = FaceState.Working(FaceState.Working.Step.ADDING)
            api!!.add(bundle!!)
        }
    }

    /** Sets [slot] active if the app still may, or says what stands in the way. */
    private suspend fun activate(slot: FaceSlot): Next {
        if (memory.activationUsed()) {
            waitingForPermission = false
            installed(active = false)
            return Next.DONE
        }
        if (!hasPermission()) {
            waitingForPermission = true
            return if (needsPermission().canAsk) Next.ASK_PERMISSION else Next.DONE
        }
        _state.value = FaceState.Working(FaceState.Working.Step.ACTIVATING)
        api!!.setActive(slot.slotId)
        waitingForPermission = false
        memory.setActivationUsed()
        installed(active = true)
        return Next.DONE
    }

    private suspend fun installed(active: Boolean) {
        if (active) waitingForPermission = false
        _state.value = FaceState.Installed(active, canActivate = !active && !memory.activationUsed())
    }

    private suspend fun needsPermission(): FaceState.NeedsPermission =
        FaceState.NeedsPermission(canAsk = !memory.permissionAsked()).also { _state.value = it }

    /**
     * Runs [block] alone and turns its failure into a state. A cancelled call leaves
     * [FaceState.Checking], so the next [refresh] reads the watch again.
     */
    private suspend fun exclusive(block: suspend () -> Next): Next = mutex.withLock {
        try {
            block()
        } catch (e: CancellationException) {
            if (_state.value is FaceState.Working) _state.value = FaceState.Checking
            throw e
        } catch (e: FacePushException) {
            failed(e)
        } catch (e: Exception) {
            _state.value = FaceState.Failed(e.message ?: e.javaClass.simpleName)
            Next.DONE
        }
    }

    private suspend fun failed(e: FacePushException): Next {
        when (e.failure) {
            FacePushException.Failure.SLOT_LIMIT -> _state.value = FaceState.NoSlot
            FacePushException.Failure.NO_PERMISSION -> {
                waitingForPermission = true
                return if (needsPermission().canAsk) Next.ASK_PERMISSION else Next.DONE
            }
            FacePushException.Failure.ATTEMPTS_USED -> {
                waitingForPermission = false
                memory.setActivationUsed()
                installed(active = false)
            }
            FacePushException.Failure.SLOT_GONE, FacePushException.Failure.OTHER -> _state.value = FaceState.Failed(e.reason)
        }
        return Next.DONE
    }
}
