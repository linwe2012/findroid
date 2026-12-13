package dev.jdtech.jellyfin.player.local.domain

import androidx.core.net.toUri
import androidx.media3.common.MimeTypes
import dev.jdtech.jellyfin.models.FindroidChapter
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.models.FindroidSourceType
import dev.jdtech.jellyfin.models.FindroidSources
import dev.jdtech.jellyfin.player.core.domain.models.ExternalSubtitle
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.TrickplayInfo
import dev.jdtech.jellyfin.repository.JellyfinRepository
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber

class PlaylistManager @Inject internal constructor(private val repository: JellyfinRepository) {
    data class PreparedPlaylist(
        val startItem: FindroidItem,
        val episodes: List<FindroidEpisode>,
        val playerItem: PlayerItem,
    )

    private var startItem: FindroidItem? = null
    private var items: List<FindroidEpisode> = emptyList()
    private var checkedSeasonEnd = false
    // A resolved source is not proof that Media3 accepted it into the queue. Return cache
    // hits as well: a superseded transition or rejected insertion must be able to retry.
    private val playerItems = mutableMapOf<UUID, PlayerItem>()
    private val playlistGeneration = PlaylistGenerationGuard()

    val isEpisodic: Boolean
        get() = startItem is FindroidEpisode

    fun reset() {
        playlistGeneration.advance()
        startItem = null
        items = emptyList()
        checkedSeasonEnd = false
        playerItems.clear()
    }

    private suspend fun playableEpisodes(
        seriesId: UUID,
        seasonId: UUID,
        fields: List<ItemFields> = listOf(ItemFields.CHAPTERS, ItemFields.TRICKPLAY),
    ): List<FindroidEpisode> =
        repository
            .getEpisodes(seriesId = seriesId, seasonId = seasonId, fields = fields)
            .filter { !it.missing && it.canPlay }
            .distinctBy { it.id }

    suspend fun prepareInitialPlaylist(
        itemId: UUID,
        itemKind: BaseItemKind,
        mediaSourceIndex: Int? = null,
        startFromBeginning: Boolean = false,
    ): PreparedPlaylist? {
        val (initialItem, episodes) =
            when (itemKind) {
                BaseItemKind.MOVIE -> repository.getMovie(itemId) to emptyList<FindroidEpisode>()
                BaseItemKind.SERIES -> {
                    val nextUp =
                        repository.getNextUp(itemId).firstOrNull { !it.missing && it.canPlay }
                    val seasonId =
                        nextUp?.seasonId
                            ?: repository.getSeasons(itemId).firstOrNull()?.id
                            ?: return null
                    val list = playableEpisodes(itemId, seasonId)
                    val episode = nextUp ?: list.firstOrNull() ?: return null
                    episode to list
                }
                BaseItemKind.SEASON -> {
                    val season = repository.getSeason(itemId)
                    val list = playableEpisodes(season.seriesId, season.id)
                    (list.firstOrNull() ?: return null) to list
                }
                BaseItemKind.EPISODE -> {
                    val episode = repository.getEpisode(itemId)
                    if (episode.missing || !episode.canPlay) return null
                    val list =
                        try {
                            playableEpisodes(episode.seriesId, episode.seasonId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Direct playback is still possible. Resolve the season again on
                            // preload.
                            Timber.w(e, "Could not load episode order")
                            emptyList()
                        }
                    episode to list
                }
                else -> return null
            }
        val position = if (startFromBeginning) 0L else initialItem.playbackPositionTicks / 10000
        return PreparedPlaylist(
            initialItem,
            episodes,
            initialItem.toPlayerItem(mediaSourceIndex, position),
        )
    }

    fun commitInitialPlaylist(prepared: PreparedPlaylist) {
        playlistGeneration.advance()
        startItem = prepared.startItem
        items = prepared.episodes
        checkedSeasonEnd = false
        playerItems.clear()
        playerItems[prepared.playerItem.itemId] = prepared.playerItem
    }

    /** Null means a real episode boundary, never a failed source request or a missing anchor. */
    suspend fun getNeighbor(currentId: UUID, direction: EpisodeDirection): PlayerItem? {
        val start = startItem as? FindroidEpisode ?: return null
        val generation = playlistGeneration.current()
        var currentIndex = items.indexOfFirst { it.id == currentId }
        val unconfirmedEnd =
            direction == EpisodeDirection.NEXT &&
                currentIndex == items.lastIndex &&
                !checkedSeasonEnd
        if (currentIndex < 0 || unconfirmedEnd) {
            // A partial season must neither jump to index zero nor look like the real finale.
            // Check the lightweight Episodes listing once, requiring the exact playing ID.
            val refreshed =
                playableEpisodes(start.seriesId, start.seasonId, listOf(ItemFields.OVERVIEW))
            if (!playlistGeneration.isCurrent(generation)) throw CancellationException()
            currentIndex = refreshed.indexOfFirst { it.id == currentId }
            check(currentIndex >= 0) { "Playing episode absent from season" }
            val detailed = items.associateBy { it.id }
            items = refreshed.map { detailed[it.id] ?: it }
            checkedSeasonEnd = true
        }
        val neighbor = items.getOrNull(currentIndex + direction.offset) ?: return null
        playerItems[neighbor.id]?.let {
            return it
        }
        val result = neighbor.toPlayerItem(null, 0L)
        if (!playlistGeneration.isCurrent(generation)) throw CancellationException()
        playerItems[neighbor.id] = result
        return result
    }

    private suspend fun FindroidItem.toPlayerItem(
        mediaSourceIndex: Int?,
        playbackPosition: Long,
    ): PlayerItem {
        Timber.d("Converting FindroidItem ${this.id} to PlayerItem")

        val mediaSources = repository.getMediaSources(id, true)
        val mediaSource =
            if (mediaSourceIndex == null) {
                mediaSources.firstOrNull {
                    it.type == FindroidSourceType.LOCAL && it.path.isNotBlank()
                }
                    ?: mediaSources.firstOrNull { it.path.isNotBlank() }
                    ?: error("No playable media source")
            } else {
                mediaSources[mediaSourceIndex]
            }
        val externalSubtitles =
            mediaSource.mediaStreams
                .filter { mediaStream ->
                    mediaStream.isExternal &&
                        mediaStream.type == MediaStreamType.SUBTITLE &&
                        !mediaStream.path.isNullOrBlank()
                }
                .map { mediaStream ->
                    ExternalSubtitle(
                        mediaStream.title,
                        mediaStream.language,
                        mediaStream.path!!.toUri(),
                        when (mediaStream.codec) {
                            "subrip" -> MimeTypes.APPLICATION_SUBRIP
                            "webvtt" -> MimeTypes.APPLICATION_SUBRIP
                            "ass" -> MimeTypes.TEXT_SSA
                            else -> MimeTypes.TEXT_UNKNOWN
                        },
                    )
                }
        val trickplayInfo =
            when (this) {
                is FindroidSources -> {
                    this.trickplayInfo?.get(mediaSource.id)?.let {
                        TrickplayInfo(
                            width = it.width,
                            height = it.height,
                            tileWidth = it.tileWidth,
                            tileHeight = it.tileHeight,
                            thumbnailCount = it.thumbnailCount,
                            interval = it.interval,
                            bandwidth = it.bandwidth,
                        )
                    }
                }
                else -> null
            }
        return PlayerItem(
            name = name,
            itemId = id,
            mediaSourceId = mediaSource.id,
            mediaSourceUri = mediaSource.path,
            playbackPosition = playbackPosition,
            parentIndexNumber = if (this is FindroidEpisode) parentIndexNumber else null,
            indexNumber = if (this is FindroidEpisode) indexNumber else null,
            indexNumberEnd = if (this is FindroidEpisode) indexNumberEnd else null,
            externalSubtitles = externalSubtitles,
            chapters = chapters.toPlayerChapters(),
            trickplayInfo = trickplayInfo,
        )
    }

    private fun List<FindroidChapter>.toPlayerChapters(): List<PlayerChapter> {
        return this.map { chapter ->
            PlayerChapter(startPosition = chapter.startPosition, name = chapter.name)
        }
    }
}
