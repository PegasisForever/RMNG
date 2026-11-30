package dev.rmng.watch.wear.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.navigation.NavHostController
import dev.rmng.watch.shared.WatchSummary
import dev.rmng.watch.wear.DeepLink
import dev.rmng.watch.wear.core.LinkNotice
import dev.rmng.watch.wear.core.LinkPlan
import dev.rmng.watch.wear.ui.motion.ExpandOrigin
import dev.rmng.watch.wear.ui.motion.Motion
import dev.rmng.watch.wear.ui.motion.heldInAmbient
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The deep link MainActivity received last, until [WearNav] has followed it. Each link is a new
 * [Request], so the same link twice opens twice.
 */
@Stable
class LinkInbox {
    /**
     * [cold]: the link started the activity, so the fleet behind it is only now loading, and the
     * clone fades in rather than growing out of a card that is still rising.
     */
    class Request(val target: DeepLink.Target, val cold: Boolean)

    var pending: Request? by mutableStateOf(null)
        private set

    /** A null [target], a plain launch, leaves the app where it is. */
    fun offer(target: DeepLink.Target?, cold: Boolean) {
        if (target != null) pending = Request(target, cold)
    }

    fun done(request: Request) {
        if (pending === request) pending = null
    }

    /** The operator moved on before the link could be followed. */
    fun drop() {
        pending = null
    }
}

/** What [followLink] reads and changes in [WearNav]. */
internal class LinkHost(
    val nav: NavHostController,
    val origin: ExpandOrigin,
    val summary: StateFlow<WatchSummary?>,
    /** The clone open over the fleet. */
    val open: () -> String?,
    val setOpen: (String?) -> Unit,
    val notify: (LinkNotice?) -> Unit,
    /** The route of the fleet, where every link lands first. */
    val fleetRoute: String,
    val sessionsRoute: (id: String) -> String,
)

/**
 * Follows each link [links] receives, one at a time: a newer one cancels an older one that still
 * waits for the fleet. A link that waits drops when the app stops.
 */
@Composable
internal fun FollowLinks(links: LinkInbox, host: LinkHost) {
    val latest by rememberUpdatedState(host)
    val request = links.pending
    LaunchedEffect(request) {
        val r = request ?: return@LaunchedEffect
        try {
            // Not only a restart of this effect ends a dropped link: no frame runs while the app
            // is stopped, so the effect would restart only after the summary came.
            followLink(r, latest, wanted = { links.pending === r })
        } finally {
            links.done(r)
        }
    }
    LifecycleStartEffect(links) {
        onStopOrDispose { links.drop() }
    }
}

/**
 * Pops back to the fleet, waits for the first summary when there is none yet, then opens what
 * [LinkPlan] says: the clone over the fleet, and Sessions over it for its waiting session.
 *
 * The clone grows out of its fleet card, the way a tap opens it, when the fleet was already on
 * screen with its cards in place. After a cold start or a pop the cards are still rising, so it
 * fades in instead ([ExpandOrigin.launchFromCard] finds no card, or is not asked). A link that
 * also opens the waiting session fades it in too: Sessions goes over the clone in the same
 * frame, so the growth would play under it.
 */
internal suspend fun followLink(request: LinkInbox.Request, host: LinkHost, wanted: () -> Boolean) {
    val nav = host.nav
    val atFleet = nav.currentDestination?.route == host.fleetRoute
    if (!atFleet) nav.popBackStack(host.fleetRoute, inclusive = false)
    val loaded = host.summary.value
    val summary = loaded ?: awaitFleet(host.summary, host.notify, wanted)
    if (!wanted()) {
        host.notify(null)
        return
    }
    when (val plan = LinkPlan.of(request.target, summary)) {
        is LinkPlan.Open -> {
            host.notify(null)
            if (host.open() != plan.id) {
                val inPlace = atFleet && loaded != null && !request.cold && !plan.openWaiting
                if (inPlace) host.origin.launchFromCard(plan.id)
                host.setOpen(plan.id)
            }
            if (plan.openWaiting) nav.navigate(host.sessionsRoute(plan.id))
        }
        is LinkPlan.Stay -> {
            host.setOpen(null)
            host.notify(plan.notice)
        }
    }
}

/**
 * The first summary, or null when none comes within [LINK_WAIT_MS] or the link is no longer
 * [wanted]. Most waits are one read of the stored summary, so [LinkNotice.Waiting] shows only
 * after [WAIT_NOTICE_MS]. A link dropped while it waits takes that notice with it.
 */
private suspend fun awaitFleet(summary: StateFlow<WatchSummary?>, notify: (LinkNotice?) -> Unit, wanted: () -> Boolean): WatchSummary? = coroutineScope {
    val notice = launch {
        delay(WAIT_NOTICE_MS)
        notify(LinkNotice.Waiting)
    }
    val dropped = snapshotFlow { wanted() }.filter { !it }.map { null }
    try {
        withTimeoutOrNull(LINK_WAIT_MS) { merge(summary.filterNotNull(), dropped).first() }
    } catch (e: CancellationException) {
        notify(null)
        throw e
    } finally {
        notice.cancel()
    }
}

/**
 * What the fleet says about a link, in the clone screen's notice chip: grey while it waits,
 * amber when it could not open what the link named. On a screen [screenHeight] tall it sits low
 * over the rows, or above Retry when the fleet shows that edge button ([retry]). In ambient it is
 * an outline, and it comes and goes on the tick only.
 */
@Composable
internal fun LinkNoticeChip(notice: LinkNotice?, screenHeight: Dp, retry: Boolean, modifier: Modifier = Modifier) {
    val shown = heldInAmbient(notice)
    val tone = if (shown is LinkNotice.Waiting) NoticeTone.INFO else NoticeTone.WARN
    NoticeChip(shown?.text, modifier.padding(bottom = if (retry) ABOVE_RETRY else screenHeight * LOW), tone)
}

/** How long a link waits for the first summary. */
internal const val LINK_WAIT_MS = 10_000L

/** A wait shorter than this shows nothing. */
internal const val WAIT_NOTICE_MS = Motion.MEDIUM_MS.toLong()

/** How long a notice about a link stays. */
internal const val LINK_NOTICE_MS = 4_000L

/**
 * A one line chip this far up, as a share of the screen's height, stays inside the round
 * screen's chord and under the header's counts line on both screens.
 */
private const val LOW = 0.15f

/** Clear of the fleet's Retry edge button. */
private val ABOVE_RETRY = 50.dp
