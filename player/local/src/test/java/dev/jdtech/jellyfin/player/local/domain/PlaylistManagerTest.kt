package dev.jdtech.jellyfin.player.local.domain

import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidImages
import dev.jdtech.jellyfin.models.FindroidSeason
import dev.jdtech.jellyfin.models.FindroidSource
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.lang.reflect.Proxy
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PlaylistManagerTest {
    private val showId = UUID(10, 1)
    private val seasonId = UUID(20, 1)

    private fun episode(n: Int) =
        FindroidEpisode(
            id = UUID(30, n.toLong()),
            name = "E$n",
            originalTitle = null,
            overview = "",
            indexNumber = n,
            indexNumberEnd = null,
            parentIndexNumber = 1,
            sources = emptyList(),
            played = false,
            favorite = false,
            canPlay = true,
            canDownload = false,
            runtimeTicks = 100_000_000L,
            playbackPositionTicks = 20_000_000L,
            premiereDate = null,
            seriesId = showId,
            seriesName = "Test",
            seasonId = seasonId,
            seasonName = "S1",
            communityRating = null,
            people = emptyList(),
            images = FindroidImages(),
            chapters = emptyList(),
            trickplayInfo = null,
        )

    private val current = episode(2)
    private val next = episode(3)
    private var order = listOf(episode(1), current, next)
    private var browserOrder: List<FindroidEpisode>? = null
    private var sources: (UUID) -> List<FindroidSource> = { id -> listOf(source(id)) }

    private fun source(id: UUID) =
        FindroidSource(
            id.toString(),
            "Video",
            FindroidSourceType.REMOTE,
            "https://example.invalid/$id",
            1L,
            emptyList(),
        )

    // The fake implements only the synchronous responses used by these suspend repository calls.
    private val repository =
        Proxy.newProxyInstance(
            JellyfinRepository::class.java.classLoader,
            arrayOf(JellyfinRepository::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getEpisode" -> current
                "getEpisodes" ->
                    if (args[2] == listOf(ItemFields.OVERVIEW)) browserOrder ?: order else order
                "getNextUp" -> listOf(current)
                "getSeason" ->
                    FindroidSeason(
                        id = seasonId,
                        name = "S1",
                        seriesId = showId,
                        seriesName = "Test",
                        originalTitle = null,
                        overview = "",
                        sources = emptyList(),
                        indexNumber = 1,
                        episodes = order,
                        played = false,
                        favorite = false,
                        canPlay = true,
                        canDownload = false,
                        unplayedItemCount = null,
                        images = FindroidImages(),
                    )
                "getMediaSources" -> sources(args[0] as UUID)
                else -> error("Unexpected call: " + method.name)
            }
        } as JellyfinRepository
    private val manager = PlaylistManager(repository)

    private suspend fun start(kind: BaseItemKind = BaseItemKind.EPISODE) {
        val id =
            when (kind) {
                BaseItemKind.SEASON -> seasonId
                BaseItemKind.SERIES -> showId
                else -> current.id
            }
        val prepared = checkNotNull(manager.prepareInitialPlaylist(id, kind))
        manager.commitInitialPlaylist(prepared)
        assertEquals(current.id, prepared.playerItem.itemId)
        assertEquals(2_000L, prepared.playerItem.playbackPosition)
    }

    @Test
    fun directContinueShowAndSeasonUseTheSamePlayableOrder() = runBlocking {
        order =
            listOf(
                episode(1).copy(missing = true),
                current,
                episode(7).copy(canPlay = false),
                next,
                next,
            )
        for (kind in listOf(BaseItemKind.EPISODE, BaseItemKind.SERIES, BaseItemKind.SEASON)) {
            start(kind)
            assertNull(manager.getNeighbor(current.id, EpisodeDirection.PREVIOUS))
            assertEquals(next.id, manager.getNeighbor(current.id, EpisodeDirection.NEXT)?.itemId)
            assertNull(manager.getNeighbor(next.id, EpisodeDirection.NEXT))
            assertEquals(
                current.id,
                manager.getNeighbor(next.id, EpisodeDirection.PREVIOUS)?.itemId,
            )
        }
    }

    @Test
    fun aMissingAnchorRefreshesLikeEpisodesAndNeverJumpsToTheFirstItem() {
        order = listOf(episode(1), next)
        runBlocking { start() }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.getNeighbor(current.id, EpisodeDirection.NEXT) }
        }
        browserOrder = listOf(episode(1), current, next)
        runBlocking {
            assertEquals(next.id, manager.getNeighbor(current.id, EpisodeDirection.NEXT)?.itemId)
            assertEquals(
                episode(1).id,
                manager.getNeighbor(current.id, EpisodeDirection.PREVIOUS)?.itemId,
            )
        }
    }

    @Test
    fun aTruncatedDetailedListingDoesNotLookLikeTheLastEpisode() = runBlocking {
        order = listOf(current)
        browserOrder = listOf(current, next)
        start()
        assertEquals(next.id, manager.getNeighbor(current.id, EpisodeDirection.NEXT)?.itemId)
        assertNull(manager.getNeighbor(next.id, EpisodeDirection.NEXT))
    }

    @Test
    fun aStaleSourceCannotPopulateTheNewSession() {
        runBlocking { start() }
        sources = { id ->
            manager.reset()
            listOf(source(id))
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { manager.getNeighbor(current.id, EpisodeDirection.NEXT) }
        }
        sources = { id -> listOf(source(id).copy(path = "new-session")) }
        runBlocking {
            start()
            assertEquals(
                "new-session",
                manager.getNeighbor(current.id, EpisodeDirection.NEXT)?.mediaSourceUri,
            )
        }
    }

    @Test
    fun failedSourceIsRetriableWithoutSkippingAndCachedResultsCanBeReinserted() {
        order = listOf(current, next, episode(4))
        runBlocking { start() }
        var calls = 0
        sources = { id ->
            assertEquals(next.id, id)
            calls++
            if (calls == 1) emptyList() else listOf(source(id).copy(path = ""), source(id))
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { manager.getNeighbor(current.id, EpisodeDirection.NEXT) }
        }
        runBlocking {
            repeat(2) {
                val resolved = checkNotNull(manager.getNeighbor(current.id, EpisodeDirection.NEXT))
                assertEquals(next.id, resolved.itemId)
                assertEquals(source(next.id).path, resolved.mediaSourceUri)
                assertEquals(0L, resolved.playbackPosition)
            }
        }
        assertEquals(2, calls)
    }
}
