package dev.rmng.watch.wear.face

import androidx.wear.watchfacepush.WatchFacePushManager.AddWatchFaceException
import androidx.wear.watchfacepush.WatchFacePushManager.IsWatchFaceActiveException
import androidx.wear.watchfacepush.WatchFacePushManager.ListWatchFacesException
import androidx.wear.watchfacepush.WatchFacePushManager.SetWatchFaceAsActiveException
import androidx.wear.watchfacepush.WatchFacePushManager.UpdateWatchFaceException
import dev.rmng.watch.wear.face.FacePushException.Failure
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The watchfacepush 1.0.0 error codes as the failures [FacePush] acts on. */
class FacePushFailureTest {
    private val cause = RuntimeException("service")

    private fun failure(e: Throwable) = facePushFailure(e).failure

    @Test fun aFullWatchIsTheSlotLimit() {
        assertEquals(Failure.SLOT_LIMIT, failure(AddWatchFaceException(AddWatchFaceException.ERROR_SLOT_LIMIT_REACHED, cause)))
    }

    @Test fun aRemovedFaceIsSlotGoneWhereverItShows() {
        assertEquals(Failure.SLOT_GONE, failure(UpdateWatchFaceException(UpdateWatchFaceException.ERROR_INVALID_SLOT_ID, cause)))
        assertEquals(Failure.SLOT_GONE, failure(SetWatchFaceAsActiveException(SetWatchFaceAsActiveException.ERROR_INVALID_SLOT_ID, cause)))
        assertEquals(Failure.SLOT_GONE, failure(IsWatchFaceActiveException(IsWatchFaceActiveException.ERROR_INVALID_PACKAGE_NAME, cause)))
    }

    @Test fun setActiveTellsAMissingPermissionFromAUsedAttempt() {
        assertEquals(Failure.NO_PERMISSION, failure(SetWatchFaceAsActiveException(SetWatchFaceAsActiveException.ERROR_MISSING_PERMISSION)))
        assertEquals(Failure.ATTEMPTS_USED, failure(SetWatchFaceAsActiveException(SetWatchFaceAsActiveException.ERROR_MAXIMUM_ATTEMPTS_REACHED, cause)))
    }

    @Test fun aRefusedFaceNamesWhatWasRefused() {
        val reasons = listOf(
            AddWatchFaceException(AddWatchFaceException.ERROR_INVALID_VALIDATION_TOKEN, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_UNEXPECTED_CONTENT, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_INVALID_PACKAGE_NAME, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_MALFORMED_WATCHFACE_APK, cause),
            UpdateWatchFaceException(UpdateWatchFaceException.ERROR_INVALID_VALIDATION_TOKEN, cause),
        ).map { facePushFailure(it) }
        reasons.forEach { assertEquals(Failure.OTHER, it.failure) }
        assertEquals("The watch refused the face's token", reasons[0].reason)
        assertEquals("each add error has its own reason", 4, reasons.take(4).map { it.reason }.toSet().size)
        assertEquals(reasons[0].reason, reasons[4].reason)
    }

    @Test fun anUnknownErrorIsAServiceThatDidNotAnswer() {
        val unknown = listOf(
            AddWatchFaceException(AddWatchFaceException.ERROR_UNKNOWN, cause),
            UpdateWatchFaceException(UpdateWatchFaceException.ERROR_UNKNOWN, cause),
            SetWatchFaceAsActiveException(SetWatchFaceAsActiveException.ERROR_UNKNOWN, cause),
            IsWatchFaceActiveException(IsWatchFaceActiveException.ERROR_UNKNOWN, cause),
            ListWatchFacesException(ListWatchFacesException.ERROR_UNKNOWN, cause),
        ).map { facePushFailure(it) }
        unknown.forEach {
            assertEquals(Failure.OTHER, it.failure)
            assertEquals("The watch face service did not answer", it.reason)
        }
    }

    @Test fun otherErrorsKeepTheirCauseAndAShortReason() {
        val io = FileNotFoundException("default_watchface.apk")
        assertEquals("Can't read the bundled face", facePushFailure(io).reason)
        assertSame(io, facePushFailure(io).cause)
        val mapped = FacePushException(Failure.SLOT_LIMIT, "No watch face slot left")
        assertSame(mapped, facePushFailure(mapped))
        assertTrue(facePushFailure(IllegalStateException("binder died")).reason.contains("binder died"))
    }

    /** The reasons show under the entry's label, in at most three short lines. */
    @Test fun everyReasonFitsTheWatch() {
        val all = listOf(
            AddWatchFaceException(AddWatchFaceException.ERROR_SLOT_LIMIT_REACHED, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_UNEXPECTED_CONTENT, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_INVALID_PACKAGE_NAME, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_MALFORMED_WATCHFACE_APK, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_INVALID_VALIDATION_TOKEN, cause),
            AddWatchFaceException(AddWatchFaceException.ERROR_UNKNOWN, cause),
            UpdateWatchFaceException(UpdateWatchFaceException.ERROR_INVALID_SLOT_ID, cause),
            SetWatchFaceAsActiveException(SetWatchFaceAsActiveException.ERROR_MISSING_PERMISSION),
            SetWatchFaceAsActiveException(SetWatchFaceAsActiveException.ERROR_MAXIMUM_ATTEMPTS_REACHED, cause),
        )
        all.forEach { assertTrue(facePushFailure(it).reason, facePushFailure(it).reason.length <= 44) }
    }
}
