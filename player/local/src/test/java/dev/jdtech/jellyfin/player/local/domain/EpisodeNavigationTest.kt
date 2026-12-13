package dev.jdtech.jellyfin.player.local.domain

import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeNavigationTest {
    @Test
    fun mpvOwnsTheQueueAfterMedia3SingleItemReplacement() {
        val supplied = Collections.singletonList("E2")
        val mpv = mutableListOf("old")
        mpv.replaceQueueWith(supplied)
        mpv.addAll(1, listOf("E3"))
        mpv.addAll(0, listOf("E1"))
        assertEquals(listOf("E1", "E2", "E3"), mpv)
        assertEquals(listOf("E2"), supplied)
        assertTrue(canSeekToNextMediaItem(mpv.size, 1, false))
        mpv.replaceQueueWith(emptyList())
        assertTrue(mpv.isEmpty())
    }

    @Test
    fun failedBackendInsertionDoesNotPoisonTheMirrorOrBlockRetry() {
        val mirror = mutableListOf("E2")
        assertThrows(UnsupportedOperationException::class.java) {
            mirror.insertNeighborsAroundCurrent(0, null, "E3", { it }) {
                throw UnsupportedOperationException()
            }
        }
        assertEquals(listOf("E2"), mirror)
        val backend = mutableListOf("E2")
        repeat(2) {
            mirror.insertNeighborsAroundCurrent(0, null, "E3", { it }) {
                backend.add(it.index, it.item)
            }
        }
        assertEquals(listOf("E2", "E3"), backend)
        assertEquals(backend, mirror)
    }

    @Test
    fun onlyMoviesAndConfirmedBoundariesFinishWithAnEmptyQueue() {
        for (state in EpisodeAvailability.entries) {
            val expected =
                when (state) {
                    EpisodeAvailability.BOUNDARY,
                    EpisodeAvailability.NOT_EPISODIC -> PlaybackEndDecision.FINISH
                    else -> PlaybackEndDecision.RETRY
                }
            assertEquals(expected, decidePlaybackEnd(true, true, false, state))
            assertEquals(PlaybackEndDecision.IGNORE, decidePlaybackEnd(true, false, false, state))
        }
    }

    @Test
    fun eofWaitsForPreloadThenRetriesOnceAndAdvances() = runBlocking {
        var attempts = 0
        val pending = CompletableDeferred<Unit>()
        val result = async {
            awaitNeighborPreloadAndDecide(pending, retry = { attempts++ }) {
                decidePlaybackEnd(true, true, attempts == 1, EpisodeAvailability.RETRY)
            }
        }
        yield()
        assertFalse(result.isCompleted)
        assertEquals(0, attempts)
        pending.complete(Unit)
        assertEquals(PlaybackEndDecision.ADVANCE, result.await())
        assertEquals(1, attempts)
    }

    @Test
    fun aPersistentFailureLeavesAnExplicitRetryInsteadOfNavigatingBack() = runBlocking {
        var attempts = 0
        val result =
            awaitNeighborPreloadAndDecide(null, retry = { attempts++ }) {
                decidePlaybackEnd(true, true, false, EpisodeAvailability.RETRY)
            }
        assertEquals(1, attempts)
        assertEquals(PlaybackEndDecision.RETRY, result)
    }

    @Test
    fun switchingEpisodesDuringTheEofRetryNeverAdvancesTheReplacement() = runBlocking {
        val session = PlayerSessionGuard()
        val id = session.begin()
        val result =
            awaitNeighborPreloadAndDecide(null, retry = { session.begin() }) {
                decidePlaybackEnd(session.isCurrent(id), true, false, EpisodeAvailability.RETRY)
            }
        assertEquals(PlaybackEndDecision.IGNORE, result)
    }
}
