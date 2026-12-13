package dev.jdtech.jellyfin.player.local.domain

import kotlinx.coroutines.Job

/** Identifies a playback activity session and rejects callbacks from an earlier reused activity. */
internal class PlayerSessionGuard {
    private var generation = 0

    fun begin(): Int = ++generation

    fun isCurrent(session: Int): Boolean = session == generation

    fun isCurrentTransition(session: Int, mediaId: String, currentMediaId: String?): Boolean =
        isCurrent(session) && mediaId == currentMediaId
}

internal enum class PlaybackEndDecision {
    ADVANCE,
    FINISH,
    RETRY,
    IGNORE,
}

internal fun decidePlaybackEnd(
    isCurrentSession: Boolean,
    isCurrentItem: Boolean,
    hasNextItem: Boolean,
    next: EpisodeAvailability = EpisodeAvailability.NOT_EPISODIC,
): PlaybackEndDecision =
    when {
        !isCurrentSession || !isCurrentItem -> PlaybackEndDecision.IGNORE
        hasNextItem -> PlaybackEndDecision.ADVANCE
        next == EpisodeAvailability.NOT_EPISODIC || next == EpisodeAvailability.BOUNDARY ->
            PlaybackEndDecision.FINISH
        else -> PlaybackEndDecision.RETRY
    }

internal suspend fun awaitNeighborPreloadAndDecide(
    preloadJob: Job?,
    retry: suspend () -> Unit = {},
    decide: () -> PlaybackEndDecision,
): PlaybackEndDecision {
    preloadJob?.join()
    val first = decide()
    if (first != PlaybackEndDecision.RETRY) return first
    // Only one automatic retry at EOF. Recheck the session and actual queue after suspension.
    retry()
    return decide()
}

internal fun isAuthoritativeEndOfItemPause(
    callbackPlayWhenReady: Boolean,
    callbackReasonIsEndOfItem: Boolean,
    currentPlayWhenReady: Boolean,
    currentPlaybackStateIsReady: Boolean,
): Boolean =
    !callbackPlayWhenReady &&
        callbackReasonIsEndOfItem &&
        !currentPlayWhenReady &&
        currentPlaybackStateIsReady

internal fun isAuthoritativePlaybackEnded(
    reportedStateIsEnded: Boolean,
    currentStateIsEnded: Boolean,
): Boolean = reportedStateIsEnded && currentStateIsEnded

internal class PlaybackEndTracker {
    private val handledOccurrences = mutableSetOf<Pair<Int, Int>>()

    fun markHandled(session: Int, occurrence: Int): Boolean =
        handledOccurrences.add(session to occurrence)

    fun forget(session: Int, occurrence: Int) {
        handledOccurrences.remove(session to occurrence)
    }

    fun reset() = handledOccurrences.clear()
}
