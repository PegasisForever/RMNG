package dev.rmng.watch.wear.face

import dev.rmng.watch.wear.face.FacePushException.Failure
import dev.rmng.watch.wear.face.FaceState.Working.Step
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val PKG = "dev.rmng.watch.watchfacepush.fleet"

/** A watch with Watch Face Push: its slots, its active face, and a log of the calls it got. */
private class FakeWatch(
    var faces: MutableList<FaceSlot> = mutableListOf(),
    var remaining: Int = 1,
    var activePackage: String? = null,
) : FacePushApi {
    val calls = mutableListOf<String>()
    var addFails: FacePushException? = null
    var updateFails: FacePushException? = null
    var setActiveFails: FacePushException? = null
    var listFails: Exception? = null
    /** When set, add waits for it: a call that is still running. */
    var addGate: CompletableDeferred<Unit>? = null
    private var next = 1

    override suspend fun list(): FaceSlots {
        calls += "list"
        listFails?.let { throw it }
        return FaceSlots(faces.toList(), remaining)
    }

    override suspend fun add(bundle: FaceBundle): FaceSlot {
        calls += "add"
        addGate?.await()
        addFails?.let { throw it }
        val slot = FaceSlot("slot-${next++}", bundle.packageName, bundle.versionCode)
        faces += slot
        remaining--
        return slot
    }

    override suspend fun update(slotId: String, bundle: FaceBundle): FaceSlot {
        calls += "update:$slotId"
        updateFails?.let { throw it }
        val i = faces.indexOfFirst { it.slotId == slotId }
        val slot = FaceSlot(slotId, bundle.packageName, bundle.versionCode)
        faces[i] = slot
        return slot
    }

    override suspend fun isActive(packageName: String): Boolean {
        calls += "isActive"
        return activePackage == packageName
    }

    override suspend fun setActive(slotId: String) {
        calls += "setActive:$slotId"
        setActiveFails?.let { throw it }
        activePackage = faces.first { it.slotId == slotId }.packageName
    }
}

private class FakeMemory(var activationUsed: Boolean = false, var permissionAsked: Boolean = false) : FaceMemory {
    override suspend fun activationUsed() = activationUsed
    override suspend fun setActivationUsed() { activationUsed = true }
    override suspend fun permissionAsked() = permissionAsked
    override suspend fun setPermissionAsked() { permissionAsked = true }
}

@OptIn(ExperimentalCoroutinesApi::class)
class FacePushTest {
    private val bundle = FaceBundle(PKG, versionCode = 2, token = "token:MS4wLjA=")
    private val watch = FakeWatch()
    private val memory = FakeMemory()
    private var granted = true
    private val push = FacePush(bundle, watch, memory) { granted }

    private fun installedFace(version: Long = 2) = FaceSlot("slot-9", PKG, version).also { watch.faces += it; watch.remaining = 0 }

    @Test fun withoutABundleOrTheServiceTheEntryIsHiddenAndDoesNothing() = runTest {
        for (p in listOf(FacePush(null, watch, memory) { true }, FacePush(bundle, null, memory) { true })) {
            assertEquals(FaceState.Hidden, p.state.value)
            assertFalse(p.available)
            p.refresh()
            assertEquals(FacePush.Next.DONE, p.install())
            assertFalse(p.updateInstalled())
            assertEquals(FaceState.Hidden, p.state.value)
        }
        assertEquals(emptyList<String>(), watch.calls)
    }

    @Test fun refreshShowsReadyWhenASlotIsFreeAndNoSlotWhenNone() = runTest {
        assertEquals(FaceState.Checking, push.state.value)
        push.refresh()
        assertEquals(FaceState.Ready, push.state.value)

        watch.remaining = 0
        watch.faces += FaceSlot("other", "dev.rmng.watch.watchfacepush.old", 1)
        push.refresh()
        assertEquals("another package of this app is not the RMNG face", FaceState.NoSlot, push.state.value)
    }

    @Test fun installAddsTheFaceAndSetsItActiveOnce() = runTest(UnconfinedTestDispatcher()) {
        val seen = mutableListOf<FaceState>()
        val collect = launch { push.state.toList(seen) }
        assertEquals(FacePush.Next.DONE, push.install())
        collect.cancel()

        assertEquals(listOf("list", "add", "setActive:slot-1"), watch.calls)
        assertEquals(
            listOf(FaceState.Checking, FaceState.Working(Step.ADDING), FaceState.Working(Step.ACTIVATING), FaceState.Installed(active = true, canActivate = false)),
            seen,
        )
        assertTrue(memory.activationUsed)
    }

    @Test fun withoutThePermissionInstallAsksOnceThenSendsToSettings() = runTest {
        granted = false
        assertEquals(FacePush.Next.ASK_PERMISSION, push.install())
        assertEquals(FaceState.NeedsPermission(canAsk = true), push.state.value)
        assertEquals(listOf("list", "add"), watch.calls)

        push.onPermissionResult(false)
        assertTrue(memory.permissionAsked)
        assertEquals(FaceState.NeedsPermission(canAsk = false), push.state.value)

        // A second try finds the face installed and only the settings page left.
        assertEquals(FacePush.Next.DONE, push.install())
        assertEquals(FaceState.NeedsPermission(canAsk = false), push.state.value)
        assertFalse(watch.calls.any { it.startsWith("setActive") })
    }

    @Test fun aGrantedPromptSetsTheFaceActive() = runTest {
        granted = false
        push.install()
        granted = true
        push.onPermissionResult(true)
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
        assertEquals("setActive:slot-1", watch.calls.last())
    }

    /** The activity resumes as the prompt closes: its refresh and the prompt's answer both arrive. */
    @Test fun aRefreshAndThePromptAnswerSetTheFaceOnlyOnce() = runTest {
        granted = false
        push.install()
        granted = true
        push.refresh()
        push.onPermissionResult(true)
        assertEquals(1, watch.calls.count { it.startsWith("setActive") })
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
    }

    @Test fun aPromptAnswerWithNothingWaitingChangesNothing() = runTest {
        installedFace()
        push.refresh()
        push.onPermissionResult(true)
        assertEquals(FaceState.Installed(active = false, canActivate = true), push.state.value)
        assertFalse(watch.calls.any { it.startsWith("setActive") })
    }

    @Test fun refreshFinishesTheSetActiveOnceSettingsGrantedThePermission() = runTest {
        granted = false
        push.install()
        push.onPermissionResult(false)
        push.refresh()
        assertEquals("still waiting", FaceState.NeedsPermission(canAsk = false), push.state.value)

        granted = true
        push.refresh()
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
        assertEquals(PKG, watch.activePackage)
    }

    @Test fun refreshDoesNotSetAFaceActiveTheOperatorDidNotAskFor() = runTest {
        installedFace()
        push.refresh()
        assertEquals(FaceState.Installed(active = false, canActivate = true), push.state.value)
        assertFalse(watch.calls.any { it.startsWith("setActive") })

        assertEquals(FacePush.Next.DONE, push.activate())
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
    }

    @Test fun anUsedActivationShowsTheLongPressPathWithoutCallingAgain() = runTest {
        memory.activationUsed = true
        installedFace()
        assertEquals(FacePush.Next.DONE, push.install())
        assertEquals(FaceState.Installed(active = false, canActivate = false), push.state.value)
        assertFalse(watch.calls.any { it.startsWith("setActive") })
    }

    @Test fun theWatchsOwnLimitOnSetActiveIsRemembered() = runTest {
        watch.setActiveFails = FacePushException(Failure.ATTEMPTS_USED, "Already set once")
        push.install()
        assertEquals(FaceState.Installed(active = false, canActivate = false), push.state.value)
        assertTrue(memory.activationUsed)
    }

    @Test fun aMissingPermissionFromTheServiceAsksLikeAMissingGrant() = runTest {
        watch.setActiveFails = FacePushException(Failure.NO_PERMISSION, "Permission needed")
        assertEquals(FacePush.Next.ASK_PERMISSION, push.install())
        assertEquals(FaceState.NeedsPermission(canAsk = true), push.state.value)
    }

    @Test fun aFullWatchShowsNoSlotWithoutAnAddCall() = runTest {
        watch.remaining = 0
        assertEquals(FacePush.Next.DONE, push.install())
        assertEquals(FaceState.NoSlot, push.state.value)
        assertEquals(listOf("list"), watch.calls)
    }

    @Test fun theSlotLimitFromAddAlsoShowsNoSlot() = runTest {
        watch.addFails = FacePushException(Failure.SLOT_LIMIT, "No watch face slot left")
        push.install()
        assertEquals(FaceState.NoSlot, push.state.value)
    }

    @Test fun aRefusedFaceShowsTheReasonAndCanBeRetried() = runTest {
        watch.addFails = FacePushException(Failure.OTHER, "The watch refused the face's token")
        push.install()
        assertEquals(FaceState.Failed("The watch refused the face's token"), push.state.value)

        watch.addFails = null
        push.install()
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
    }

    @Test fun anyOtherErrorShowsItsMessage() = runTest {
        watch.listFails = IllegalStateException("binder died")
        push.refresh()
        assertEquals(FaceState.Failed("binder died"), push.state.value)
    }

    @Test fun anOlderInstalledFaceIsPushedOverInItsSlot() = runTest {
        installedFace(version = 1)
        push.refresh()
        assertEquals(listOf("list", "isActive", "update:slot-9"), watch.calls)
        assertEquals(2L, watch.faces.single().versionCode)
        assertEquals(FaceState.Installed(active = false, canActivate = true), push.state.value)
    }

    /** Google's guide: whether the face is active is asked before an update, not after it. */
    @Test fun anActiveFaceStaysActiveThroughAnUpdate() = runTest {
        installedFace(version = 1)
        watch.activePackage = PKG
        push.install()
        assertEquals(listOf("list", "isActive", "update:slot-9"), watch.calls)
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
        assertFalse(memory.activationUsed)
    }

    @Test fun aSlotRemovedBeforeTheUpdateIsAddedAgain() = runTest {
        installedFace(version = 1)
        watch.remaining = 1
        watch.updateFails = FacePushException(Failure.SLOT_GONE, "The face was removed from the watch")
        push.install()
        assertEquals(listOf("list", "isActive", "update:slot-9", "add", "setActive:slot-1"), watch.calls)
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
    }

    @Test fun theUpdateAfterAnAppUpdatePushesOnlyANewerFace() = runTest {
        assertFalse("nothing installed", push.updateInstalled())
        installedFace(version = 2)
        assertFalse("same version", push.updateInstalled())
        watch.faces[0] = watch.faces[0].copy(versionCode = 1)
        assertTrue(push.updateInstalled())
        assertEquals("update:slot-9", watch.calls.last())
        watch.faces[0] = watch.faces[0].copy(versionCode = 1)
        watch.updateFails = FacePushException(Failure.OTHER, "The watch face service did not answer")
        assertFalse("an error is not a push", push.updateInstalled())
        assertEquals("the entry's state is left alone", FaceState.Checking, push.state.value)
    }

    @Test fun refreshSkipsWhileAnInstallRuns() = runTest(UnconfinedTestDispatcher()) {
        watch.addGate = CompletableDeferred()
        val install = launch { push.install() }
        assertEquals(FaceState.Working(Step.ADDING), push.state.value)
        push.refresh()
        assertEquals(listOf("list", "add"), watch.calls)
        watch.addGate!!.complete(Unit)
        install.join()
        assertEquals(FaceState.Installed(active = true, canActivate = false), push.state.value)
    }

    @Test fun aCancelledInstallFallsBackToChecking() = runTest(UnconfinedTestDispatcher()) {
        watch.addGate = CompletableDeferred()
        val install = launch { push.install() }
        install.cancel()
        install.join()
        assertEquals(FaceState.Checking, push.state.value)
        watch.addGate = null
        push.refresh()
        assertEquals(FaceState.Ready, push.state.value)
    }
}
