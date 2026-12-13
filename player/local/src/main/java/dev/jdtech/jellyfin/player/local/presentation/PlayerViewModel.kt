package dev.jdtech.jellyfin.player.local.presentation

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.jdtech.jellyfin.models.FindroidSegment
import dev.jdtech.jellyfin.models.FindroidSegmentType
import dev.jdtech.jellyfin.player.core.domain.models.PlayerChapter
import dev.jdtech.jellyfin.player.core.domain.models.PlayerItem
import dev.jdtech.jellyfin.player.core.domain.models.Trickplay
import dev.jdtech.jellyfin.player.local.R
import dev.jdtech.jellyfin.player.local.domain.EpisodeAvailability
import dev.jdtech.jellyfin.player.local.domain.EpisodeDirection
import dev.jdtech.jellyfin.player.local.domain.PlaybackEndDecision
import dev.jdtech.jellyfin.player.local.domain.PlaybackEndTracker
import dev.jdtech.jellyfin.player.local.domain.PlayerSessionGuard
import dev.jdtech.jellyfin.player.local.domain.PlaylistManager
import dev.jdtech.jellyfin.player.local.domain.awaitNeighborPreloadAndDecide
import dev.jdtech.jellyfin.player.local.domain.decidePlaybackEnd
import dev.jdtech.jellyfin.player.local.domain.insertNeighborsAroundCurrent
import dev.jdtech.jellyfin.player.local.domain.isAuthoritativeEndOfItemPause
import dev.jdtech.jellyfin.player.local.domain.isAuthoritativePlaybackEnded
import dev.jdtech.jellyfin.player.local.mpv.MPVPlayer
import dev.jdtech.jellyfin.repository.JellyfinRepository
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.settings.domain.Constants
import dev.jdtech.jellyfin.settings.domain.PlaybackSpeeds
import java.util.UUID
import javax.inject.Inject
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.sdk.model.api.BaseItemKind
import timber.log.Timber

@HiltViewModel
class PlayerViewModel
@Inject
constructor(
    private val application: Application,
    private val playlistManager: PlaylistManager,
    private val repository: JellyfinRepository,
    private val appPreferences: AppPreferences,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel(), Player.Listener {
    val player: Player

    private val _uiState =
        MutableStateFlow(
            UiState(
                currentItemTitle = "",
                currentSegment = null,
                currentSkipButtonStringRes = R.string.player_controls_skip_intro,
                currentTrickplay = null,
                currentChapters = emptyList(),
                fileLoaded = false,
            ),
        )
    val uiState = _uiState.asStateFlow()

    private val eventsChannel = Channel<PlayerEvents>()
    val eventsChannelFlow = eventsChannel.receiveAsFlow()

    data class UiState(
        val currentItemTitle: String,
        val currentItemId: UUID? = null,
        val currentSegment: FindroidSegment?,
        val currentSkipButtonStringRes: Int,
        val currentTrickplay: Trickplay?,
        val currentChapters: List<PlayerChapter>,
        val fileLoaded: Boolean,
        val previousEpisode: EpisodeAvailability = EpisodeAvailability.NOT_EPISODIC,
        val nextEpisode: EpisodeAvailability = EpisodeAvailability.NOT_EPISODIC,
        val waitingForNext: Boolean = false,
    )

    private var items: MutableList<PlayerItem> = mutableListOf()

    private val trackSelector = DefaultTrackSelector(application)
    var playWhenReady = true
    private var currentMediaItemIndex = savedStateHandle["mediaItemIndex"] ?: 0
    private var playbackPosition: Long = savedStateHandle["position"] ?: 0
    private var currentMediaItemSegments: List<FindroidSegment> = emptyList()
    private var transitionJob: Job? = null
    private var neighborPreloadJob: Job? = null
    private var previousPreloadJob: Job? = null
    private var episodeSelectionJob: Job? = null
    private var initializationJob: Job? = null
    private var terminalEndJob: Job? = null
    private var episodeSelectionGeneration = 0
    private var transitionGeneration = 0
    private val playerSessionGuard = PlayerSessionGuard()
    private val playbackEndTracker = PlaybackEndTracker()
    private var activePlayerSession = 0
    private var playerListenerRegistered = false
    private var episodeSelectionPending = false
    private var pendingEpisodeSelectionId: String? = null
    private var endDuringSelection = false

    // Segments preferences
    var segmentsSkipButton: Boolean = false
    private var segmentsSkipButtonTypes: Set<String> = emptySet()
    var segmentsSkipButtonDuration: Long = 0L
    var segmentsAutoSkip: Boolean = false
    private var segmentsAutoSkipTypes: Set<String> = emptySet()
    private var segmentsAutoSkipMode: String = "always"

    var playbackSpeed: Float = 1f
    val availablePlaybackSpeeds: List<Float> =
        PlaybackSpeeds.parse(appPreferences.getValue(appPreferences.playerPlaybackSpeeds))
            ?: PlaybackSpeeds.parse(PlaybackSpeeds.DEFAULT)!!
    private val defaultPlaybackSpeed: Float =
        appPreferences.getValue(appPreferences.playerDefaultPlaybackSpeed).toFloatOrNull()?.takeIf {
            it.isFinite() &&
                it in PlaybackSpeeds.MIN..PlaybackSpeeds.MAX &&
                it in availablePlaybackSpeeds
        } ?: availablePlaybackSpeeds.firstOrNull { it == 1f } ?: availablePlaybackSpeeds.first()

    var isInPictureInPictureMode: Boolean = false

    init {
        segmentsSkipButton = appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton)
        segmentsSkipButtonTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonType)
        segmentsSkipButtonDuration =
            appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButtonDuration)
        segmentsAutoSkip = appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
        segmentsAutoSkipTypes =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipType)
        segmentsAutoSkipMode =
            appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkipMode)

        val audioAttributes =
            AudioAttributes.Builder()
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .setUsage(C.USAGE_MEDIA)
                .build()

        trackSelector.setParameters(
            trackSelector
                .buildUponParameters()
                .setTunnelingEnabled(true)
                .setPreferredAudioLanguage(
                    appPreferences.getValue(appPreferences.preferredAudioLanguage),
                )
                .setPreferredTextLanguage(
                    appPreferences.getValue(appPreferences.preferredSubtitleLanguage),
                ),
        )

        val playerBackend = appPreferences.getValue(appPreferences.playerBackend)
        player =
            when (playerBackend) {
                "exoplayer" -> {
                    val renderersFactory =
                        DefaultRenderersFactory(application)
                            .setExtensionRendererMode(
                                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
                            )
                    ExoPlayer.Builder(application, renderersFactory)
                        .setAudioAttributes(audioAttributes, true)
                        .setTrackSelector(trackSelector)
                        .setSeekBackIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekBackInc),
                        )
                        .setSeekForwardIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekForwardInc),
                        )
                        .setPauseAtEndOfMediaItems(true)
                        .build()
                }
                "mpv" -> {
                    MPVPlayer.Builder(application)
                        .setAudioAttributes(audioAttributes, true)
                        .setTrackSelectionParameters(trackSelector.parameters)
                        .setSeekBackIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekBackInc),
                        )
                        .setSeekForwardIncrementMs(
                            appPreferences.getValue(appPreferences.playerSeekForwardInc),
                        )
                        .setPauseAtEndOfMediaItems(true)
                        .setVideoOutput(appPreferences.getValue(appPreferences.playerMpvVo))
                        .setAudioOutput(appPreferences.getValue(appPreferences.playerMpvAo))
                        .setHwDec(appPreferences.getValue(appPreferences.playerMpvHwdec))
                        .build()
                }

                else -> throw RuntimeException("$playerBackend is not a valid player backend")
            }
    }

    fun initializePlayer(itemId: UUID, itemKind: String, startFromBeginning: Boolean) {
        val session = playerSessionGuard.begin()
        activePlayerSession = session
        transitionGeneration++
        episodeSelectionGeneration++
        initializationJob?.cancel()
        transitionJob?.cancel()
        neighborPreloadJob?.cancel()
        previousPreloadJob?.cancel()
        episodeSelectionJob?.cancel()
        terminalEndJob?.cancel()
        playbackEndTracker.reset()
        endDuringSelection = false
        episodeSelectionPending = false
        pendingEpisodeSelectionId = null

        if (!playerListenerRegistered) {
            player.addListener(this)
            playerListenerRegistered = true
        }

        playlistManager.reset()
        items.clear()
        currentMediaItemIndex = 0
        playbackPosition = 0L
        savedStateHandle["mediaItemIndex"] = 0
        savedStateHandle["position"] = 0L
        _uiState.update {
            it.copy(
                currentItemTitle = "",
                currentItemId = null,
                previousEpisode = EpisodeAvailability.NOT_EPISODIC,
                nextEpisode = EpisodeAvailability.NOT_EPISODIC,
                waitingForNext = false,
                currentSegment = null,
                currentTrickplay = null,
                currentChapters = emptyList(),
                fileLoaded = false,
            )
        }
        player.pause()
        // MPVPlayer supports replacing the playlist but does not implement removeMediaItems(),
        // which Media3's clearMediaItems() delegates to. Replacing with an empty playlist resets
        // both ExoPlayer and MPVPlayer without relying on that unsupported mutation API.
        player.setMediaItems(mutableListOf(), 0, C.TIME_UNSET)

        initializationJob = viewModelScope.launch {
            val preparedPlaylist =
                try {
                    playlistManager.prepareInitialPlaylist(
                        itemId = itemId,
                        itemKind = BaseItemKind.fromName(itemKind),
                        mediaSourceIndex = null,
                        startFromBeginning = startFromBeginning,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    Toast.makeText(application, e.localizedMessage, Toast.LENGTH_LONG).show()
                    null
                }

            if (!playerSessionGuard.isCurrent(session) || preparedPlaylist == null) {
                Timber.e("No start item, stopping player initialization")
                return@launch
            }

            playlistManager.commitInitialPlaylist(preparedPlaylist)
            val startItem = preparedPlaylist.playerItem
            items = listOfNotNull(startItem).toMutableList()
            currentMediaItemIndex = items.indexOf(startItem)

            // Commit the first successor before MPV can report EOF for a short first episode.
            // Failure to load that successor is non-fatal; the current item still starts.
            val mediaItems = mutableListOf(startItem.toMediaItem())
            try {
                // Leave an uncertain season boundary to the background transition preload.
                val index = preparedPlaylist.episodes.indexOfFirst { it.id == startItem.itemId }
                val nextItem =
                    if (index >= 0 && index < preparedPlaylist.episodes.lastIndex) {
                        withTimeoutOrNull(3_000L) {
                            playlistManager.getNeighbor(startItem.itemId, EpisodeDirection.NEXT)
                        }
                    } else null
                if (!playerSessionGuard.isCurrent(session)) return@launch
                if (nextItem != null) {
                    mediaItems.add(nextItem.toMediaItem())
                    items.add(nextItem)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The normal transition preload will try again after playback starts.
                Timber.w(e, "Initial successor unavailable")
            }

            val startPosition =
                if (playbackPosition == 0L) {
                    items.getOrNull(currentMediaItemIndex)?.playbackPosition ?: C.TIME_UNSET
                } else {
                    playbackPosition
                }

            if (!playerSessionGuard.isCurrent(session)) return@launch
            player.setMediaItems(mediaItems, 0, startPosition)
            player.setPlaybackSpeed(defaultPlaybackSpeed)
            playbackSpeed = defaultPlaybackSpeed
            player.prepare()
            player.play()
        }
    }

    private fun PlayerItem.toMediaItem(): MediaItem {
        val streamUrl = mediaSourceUri
        val mediaSubtitles = externalSubtitles.map { externalSubtitle ->
            MediaItem.SubtitleConfiguration.Builder(externalSubtitle.uri)
                .setLabel(
                    externalSubtitle.title.ifBlank { application.getString(R.string.external) },
                )
                .setMimeType(externalSubtitle.mimeType)
                .setLanguage(externalSubtitle.language)
                .build()
        }

        val mediaItem =
            MediaItem.Builder()
                .setMediaId(itemId.toString())
                .setUri(streamUrl)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(name).build())
                .setSubtitleConfigurations(mediaSubtitles)
                .build()

        return mediaItem
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun releasePlayer() {
        val mediaId = player.currentMediaItem?.mediaId
        val position = player.currentPosition
        val duration = player.duration
        GlobalScope.launch {
            delay(200L)
            try {
                if (mediaId != null && duration != C.TIME_UNSET) {
                    Timber.d("Sending playback stop")
                    repository.postPlaybackStop(
                        UUID.fromString(mediaId),
                        position.times(10000),
                        position.div(duration.toFloat()).times(100).toInt(),
                    )
                }
            } catch (e: Exception) {
                Timber.e(e)
            }
        }

        _uiState.update { it.copy(currentTrickplay = null) }
        playWhenReady = false
        playbackPosition = 0L
        currentMediaItemIndex = 0
        player.removeListener(this)
        player.release()
    }

    fun updatePlaybackProgress() {
        Timber.d("Updating playback progress")
        viewModelScope.launch(Dispatchers.Main) {
            savedStateHandle["position"] = player.currentPosition
            if (player.currentMediaItem != null && player.currentMediaItem!!.mediaId.isNotEmpty()) {
                val itemId = UUID.fromString(player.currentMediaItem!!.mediaId)
                try {
                    repository.postPlaybackProgress(
                        itemId,
                        player.currentPosition.times(10000),
                        !player.isPlaying,
                    )
                } catch (e: Exception) {
                    Timber.e(e)
                }
            }
        }
    }

    fun updateCurrentSegment() {
        Timber.d("Updating current segment")
        viewModelScope.launch(Dispatchers.Main) {
            if (currentMediaItemSegments.isEmpty()) {
                return@launch
            }

            val milliSeconds = player.currentPosition

            // Get current segment, - 100 milliseconds to avoid showing button after segment ends
            val currentSegment = currentMediaItemSegments.find { segment ->
                milliSeconds in segment.startTicks..<(segment.endTicks - 100L)
            }

            if (currentSegment == null) {
                // Remove button if not pressed and there is no current segment
                if (_uiState.value.currentSegment != null) {
                    _uiState.update { it.copy(currentSegment = null) }
                }
                return@launch
            }

            Timber.tag("SegmentInfo").d("currentSegment: %s", currentSegment)

            if (
                segmentsAutoSkip &&
                    segmentsAutoSkipTypes.contains(currentSegment.type.toString()) &&
                    (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.ALWAYS ||
                        (segmentsAutoSkipMode == Constants.PlayerMediaSegmentsAutoSkip.PIP &&
                            isInPictureInPictureMode))
            ) {
                // Auto Skip segment
                skipSegment(currentSegment)
            } else if (segmentsSkipButtonTypes.contains(currentSegment.type.toString())) {
                // Skip Button segment
                _uiState.update {
                    it.copy(
                        currentSegment = currentSegment,
                        currentSkipButtonStringRes = getSkipButtonTextStringId(currentSegment),
                    )
                }
            } else {
                _uiState.update { it.copy(currentSegment = null) }
            }
        }
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        Timber.d("Playing MediaItem: ${mediaItem?.mediaId}")
        val transitionedId = mediaItem?.mediaId ?: return
        val session = activePlayerSession
        if (
            !playerSessionGuard.isCurrentTransition(
                session,
                transitionedId,
                player.currentMediaItem?.mediaId,
            )
        )
            return
        val item = items.firstOrNull { it.itemId.toString() == transitionedId } ?: return
        // A late callback must not cancel the active item's in-flight successor.
        savedStateHandle["mediaItemIndex"] = player.currentMediaItemIndex
        transitionJob?.cancel()
        neighborPreloadJob?.cancel()
        previousPreloadJob?.cancel()
        endDuringSelection = false
        val generation = ++transitionGeneration
        val initialAvailability =
            if (playlistManager.isEpisodic) EpisodeAvailability.LOADING
            else EpisodeAvailability.NOT_EPISODIC
        val itemTitle =
            if (item.parentIndexNumber != null && item.indexNumber != null) {
                if (item.indexNumberEnd == null) {
                    "S${item.parentIndexNumber}:E${item.indexNumber} - ${item.name}"
                } else {
                    "S${item.parentIndexNumber}:E${item.indexNumberEnd} - ${item.name}"
                }
            } else {
                item.name
            }
        _uiState.update {
            it.copy(
                currentItemTitle = itemTitle,
                currentItemId = item.itemId,
                previousEpisode = initialAvailability,
                nextEpisode = initialAvailability,
                waitingForNext = false,
                currentSegment = null,
                currentTrickplay = null,
                currentChapters = item.chapters,
                fileLoaded = false,
            )
        }
        currentMediaItemSegments = emptyList()
        if (pendingEpisodeSelectionId == transitionedId) {
            episodeSelectionPending = false
            pendingEpisodeSelectionId = null
        }
        if (playlistManager.isEpisodic) {
            neighborPreloadJob = viewModelScope.launch {
                preloadNeighbor(item.itemId, EpisodeDirection.NEXT, session, generation)
                if (!isCurrentTransition(session, transitionedId, generation)) return@launch
                // A slow previous episode must neither hold up EOF nor change insertion order.
                previousPreloadJob = viewModelScope.launch {
                    preloadNeighbor(item.itemId, EpisodeDirection.PREVIOUS, session, generation)
                }
            }
        }

        viewModelScope.launch {
            try {
                repository.postPlaybackStart(item.itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }

        transitionJob = viewModelScope.launch {
            try {
                if (segmentsSkipButton || segmentsAutoSkip) {
                    val segments = getSegments(item.itemId)
                    if (!isCurrentTransition(session, transitionedId, generation)) return@launch
                    currentMediaItemSegments = segments
                }

                if (appPreferences.getValue(appPreferences.playerTrickplay)) {
                    val trickplay = getTrickplay(item)
                    if (!isCurrentTransition(session, transitionedId, generation)) return@launch
                    _uiState.update { it.copy(currentTrickplay = trickplay) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    private suspend fun preloadNeighbor(
        currentId: UUID,
        direction: EpisodeDirection,
        session: Int,
        generation: Int,
    ) {
        val next = direction == EpisodeDirection.NEXT
        fun isCurrent() = isCurrentTransition(session, currentId.toString(), generation)
        fun publish(state: EpisodeAvailability) {
            if (!isCurrent()) return
            _uiState.update {
                if (next) it.copy(nextEpisode = state) else it.copy(previousEpisode = state)
            }
        }
        if (!isCurrent()) return
        publish(EpisodeAvailability.LOADING)
        val result =
            try {
                withTimeoutOrNull(8_000L) {
                    val neighbor =
                        playlistManager.getNeighbor(currentId, direction)
                            ?: return@withTimeoutOrNull EpisodeAvailability.BOUNDARY
                    if (!isCurrent()) return@withTimeoutOrNull null
                    items.insertNeighborsAroundCurrent(
                        currentIndex = items.indexOfFirst { it.itemId == currentId },
                        previous = if (next) null else neighbor,
                        next = if (next) neighbor else null,
                        keyOf = PlayerItem::itemId,
                    ) { insertion ->
                        player.addMediaItem(insertion.index, insertion.item.toMediaItem())
                    }
                    val queued =
                        if (next) player.hasNextMediaItem() else player.hasPreviousMediaItem()
                    if (queued) EpisodeAvailability.AVAILABLE else EpisodeAvailability.RETRY
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "Could not prepare %s episode", direction)
                null
            }
        publish(result ?: EpisodeAvailability.RETRY)
    }

    fun retryEpisode(direction: EpisodeDirection) {
        val state = uiState.value
        val id = state.currentItemId ?: return
        val session = activePlayerSession
        val generation = transitionGeneration
        val next = direction == EpisodeDirection.NEXT
        val status = if (next) state.nextEpisode else state.previousEpisode
        if (episodeSelectionPending || status != EpisodeAvailability.RETRY) return
        val job = viewModelScope.launch {
            preloadNeighbor(id, direction, session, generation)
            if (
                next &&
                    isCurrentTransition(session, id.toString(), generation) &&
                    !episodeSelectionPending &&
                    uiState.value.waitingForNext &&
                    player.hasNextMediaItem()
            ) {
                player.seekToNextMediaItem()
                player.play()
            }
        }
        if (next) neighborPreloadJob = job else previousPreloadJob = job
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (playWhenReady && uiState.value.waitingForNext) {
            _uiState.update { it.copy(waitingForNext = false) }
            playbackEndTracker.forget(activePlayerSession, transitionGeneration)
        }
        if (
            isAuthoritativeEndOfItemPause(
                callbackPlayWhenReady = playWhenReady,
                callbackReasonIsEndOfItem =
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
                currentPlayWhenReady = player.playWhenReady,
                currentPlaybackStateIsReady = player.playbackState == ExoPlayer.STATE_READY,
            )
        ) {
            handleMediaItemEnd()
        }
    }

    override fun onPlaybackStateChanged(state: Int) {
        var stateString = "UNKNOWN_STATE             -"
        when (state) {
            ExoPlayer.STATE_IDLE -> {
                stateString = "ExoPlayer.STATE_IDLE      -"
            }
            ExoPlayer.STATE_BUFFERING -> {
                stateString = "ExoPlayer.STATE_BUFFERING -"
            }
            ExoPlayer.STATE_READY -> {
                stateString = "ExoPlayer.STATE_READY     -"
                _uiState.update { it.copy(fileLoaded = true) }
                if (pendingEpisodeSelectionId == player.currentMediaItem?.mediaId) {
                    episodeSelectionPending = false
                    pendingEpisodeSelectionId = null
                }
            }
            ExoPlayer.STATE_ENDED -> {
                stateString = "ExoPlayer.STATE_ENDED     -"
                if (
                    isAuthoritativePlaybackEnded(
                        reportedStateIsEnded = state == ExoPlayer.STATE_ENDED,
                        currentStateIsEnded = player.playbackState == ExoPlayer.STATE_ENDED,
                    )
                ) {
                    handleMediaItemEnd()
                }
            }
        }
        Timber.d("Changed player state to $stateString")
    }

    private fun handleMediaItemEnd() {
        if (episodeSelectionPending) {
            endDuringSelection = true
            return
        }
        val mediaId = player.currentMediaItem?.mediaId ?: return
        val session = activePlayerSession
        if (
            !playerSessionGuard.isCurrentTransition(
                session,
                mediaId,
                player.currentMediaItem?.mediaId,
            )
        )
            return
        val occurrence = transitionGeneration
        if (!playbackEndTracker.markHandled(session, occurrence)) return

        val position = player.currentPosition
        val duration = player.duration
        val pendingNeighborPreload = neighborPreloadJob
        terminalEndJob = viewModelScope.launch {
            val decision =
                awaitNeighborPreloadAndDecide(
                    pendingNeighborPreload,
                    retry = {
                        preloadNeighbor(
                            UUID.fromString(mediaId),
                            EpisodeDirection.NEXT,
                            session,
                            occurrence,
                        )
                    },
                ) {
                    decidePlaybackEnd(
                        isCurrentSession = playerSessionGuard.isCurrent(session),
                        isCurrentItem =
                            !episodeSelectionPending &&
                                transitionGeneration == occurrence &&
                                player.currentMediaItem?.mediaId == mediaId,
                        hasNextItem = player.hasNextMediaItem(),
                        next = uiState.value.nextEpisode,
                    )
                }
            when (decision) {
                PlaybackEndDecision.ADVANCE -> {
                    player.seekToNextMediaItem()
                    player.play()
                }
                PlaybackEndDecision.FINISH -> eventsChannel.trySend(PlayerEvents.NavigateBack)
                PlaybackEndDecision.RETRY -> {
                    // Keep the player and Episodes browser accessible instead of treating
                    // a network/queue failure as the end of the season.
                    _uiState.update { it.copy(waitingForNext = true) }
                }
                PlaybackEndDecision.IGNORE -> return@launch
            }
            reportPlaybackStop(mediaId, position, duration)
        }
    }

    private fun reportPlaybackStop(mediaId: String, position: Long, duration: Long) {
        val percentPlayed = if (duration > 0L) (position.toDouble() / duration * 100).toInt() else 0
        viewModelScope.launch {
            try {
                repository.postPlaybackStop(
                    UUID.fromString(mediaId),
                    position * 10000,
                    percentPlayed,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e)
            }
        }
    }

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        this.playbackSpeed = playbackParameters.speed
    }

    override fun onCleared() {
        super.onCleared()
        Timber.d("Clearing Player ViewModel")
        releasePlayer()
    }

    fun switchToTrack(trackType: @C.TrackType Int, index: Int) {
        // Index -1 equals disable track
        if (index == -1) {
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .clearOverridesOfType(trackType)
                    .setTrackTypeDisabled(trackType, true)
                    .build()
        } else {
            player.trackSelectionParameters =
                player.trackSelectionParameters
                    .buildUpon()
                    .setOverrideForType(
                        TrackSelectionOverride(
                            player.currentTracks.groups
                                .filter { it.type == trackType && it.isSupported }[index]
                                .mediaTrackGroup,
                            0,
                        ),
                    )
                    .setTrackTypeDisabled(trackType, false)
                    .build()
        }
    }

    fun selectSpeed(speed: Float) {
        player.setPlaybackSpeed(speed)
        playbackSpeed = speed
    }

    private fun keepCurrentEpisode() {
        episodeSelectionPending = false
        pendingEpisodeSelectionId = null
        if (endDuringSelection) {
            endDuringSelection = false
            playbackEndTracker.forget(activePlayerSession, transitionGeneration)
            handleMediaItemEnd()
        }
    }

    fun playEpisode(itemId: UUID, onComplete: (Boolean) -> Unit = {}) {
        if (player.currentMediaItem?.mediaId == itemId.toString()) {
            // A pending different selection must not win after the user chooses the current item.
            episodeSelectionGeneration++
            episodeSelectionJob?.cancel()
            keepCurrentEpisode()
            onComplete(true)
            return
        }
        val generation = ++episodeSelectionGeneration
        episodeSelectionJob?.cancel()
        episodeSelectionPending = true
        pendingEpisodeSelectionId = itemId.toString()
        // Leave the old queue and its preload alive until a replacement really is ready.
        if (terminalEndJob?.isActive == true) {
            endDuringSelection = true
            terminalEndJob?.cancel()
        }
        episodeSelectionJob = viewModelScope.launch {
            val prepared =
                try {
                    playlistManager.prepareInitialPlaylist(itemId, BaseItemKind.EPISODE)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e)
                    null
                }
            if (generation != episodeSelectionGeneration) return@launch
            if (prepared == null) {
                keepCurrentEpisode()
                onComplete(false)
                return@launch
            }
            val mediaItem =
                try {
                    prepared.playerItem.toMediaItem()
                } catch (e: Exception) {
                    Timber.e(e)
                    keepCurrentEpisode()
                    onComplete(false)
                    return@launch
                }
            if (generation != episodeSelectionGeneration) return@launch
            transitionGeneration++
            neighborPreloadJob?.cancel()
            previousPreloadJob?.cancel()
            transitionJob?.cancel()
            val previousId = player.currentMediaItem?.mediaId
            if (previousId != null) {
                reportPlaybackStop(previousId, player.currentPosition, player.duration)
            }
            if (generation != episodeSelectionGeneration) return@launch
            val resumePlayback =
                player.playWhenReady || endDuringSelection || uiState.value.waitingForNext
            endDuringSelection = false
            val next = prepared.playerItem
            playlistManager.commitInitialPlaylist(prepared)
            _uiState.update {
                it.copy(
                    previousEpisode = EpisodeAvailability.LOADING,
                    nextEpisode = EpisodeAvailability.LOADING,
                    waitingForNext = false,
                    currentSegment = null,
                    currentTrickplay = null,
                    currentChapters = emptyList(),
                    fileLoaded = false,
                )
            }
            currentMediaItemSegments = emptyList()
            items = mutableListOf(next)
            currentMediaItemIndex = 0
            savedStateHandle["mediaItemIndex"] = 0
            savedStateHandle["position"] = 0L
            playbackPosition = 0L
            player.setMediaItem(mediaItem, next.playbackPosition)
            player.prepare()
            player.playWhenReady = resumePlayback
            onComplete(true)
        }
    }

    private fun isCurrentTransition(
        session: Int,
        mediaId: String,
        generation: Int,
    ): Boolean =
        transitionGeneration == generation &&
            playerSessionGuard.isCurrentTransition(
                session,
                mediaId,
                player.currentMediaItem?.mediaId,
            )

    private suspend fun getSegments(itemId: UUID): List<FindroidSegment> {
        return try {
            repository.getSegments(itemId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e)
            emptyList()
        }
    }

    private suspend fun getTrickplay(item: PlayerItem): Trickplay? {
        val trickplayInfo = item.trickplayInfo ?: return null
        Timber.d("Trickplay Resolution: ${trickplayInfo.width}")

        val bitmaps =
            withContext(Dispatchers.Default) {
                val maxIndex =
                    ceil(
                            trickplayInfo.thumbnailCount
                                .toDouble()
                                .div(trickplayInfo.tileWidth * trickplayInfo.tileHeight),
                        )
                        .toInt()
                val bitmaps = mutableListOf<Bitmap>()

                for (i in 0..maxIndex) {
                    repository.getTrickplayData(item.itemId, trickplayInfo.width, i)?.let {
                        byteArray ->
                        val fullBitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                        for (offsetY in
                            0..<trickplayInfo.height * trickplayInfo.tileHeight step
                                trickplayInfo.height) {
                            for (offsetX in
                                0..<trickplayInfo.width * trickplayInfo.tileWidth step
                                    trickplayInfo.width) {
                                val bitmap =
                                    Bitmap.createBitmap(
                                        fullBitmap,
                                        offsetX,
                                        offsetY,
                                        trickplayInfo.width,
                                        trickplayInfo.height,
                                    )
                                bitmaps.add(bitmap)
                            }
                        }
                    }
                }
                bitmaps
            }
        return Trickplay(trickplayInfo.interval, bitmaps)
    }

    fun skipSegment(segment: FindroidSegment) {
        if (shouldSkipToNextEpisode(segment)) {
            player.seekToNextMediaItem()
        } else {
            player.seekTo(segment.endTicks)
        }
        _uiState.update { it.copy(currentSegment = null) }
    }

    // Check if the outro segment's end time is within n milliseconds of the player's total duration
    private fun shouldSkipToNextEpisode(segment: FindroidSegment): Boolean {
        return if (segment.type == FindroidSegmentType.OUTRO && player.hasNextMediaItem()) {
            val segmentEndTimeMillis = segment.endTicks
            val playerDurationMillis = player.duration
            val thresholdMillis =
                playerDurationMillis -
                    appPreferences.getValue(appPreferences.playerMediaSegmentsNextEpisodeThreshold)

            segmentEndTimeMillis > thresholdMillis
        } else {
            false
        }
    }

    private fun getSkipButtonTextStringId(segment: FindroidSegment): Int {
        return when (shouldSkipToNextEpisode(segment)) {
            true -> R.string.player_controls_next_episode
            false ->
                when (segment.type) {
                    FindroidSegmentType.INTRO -> R.string.player_controls_skip_intro
                    FindroidSegmentType.OUTRO -> R.string.player_controls_skip_outro
                    FindroidSegmentType.RECAP -> R.string.player_controls_skip_recap
                    FindroidSegmentType.COMMERCIAL -> R.string.player_controls_skip_commercial
                    FindroidSegmentType.PREVIEW -> R.string.player_controls_skip_preview
                    else -> R.string.player_controls_skip_unknown
                }
        }
    }

    /**
     * Get chapters of current item
     *
     * @return list of [PlayerChapter]
     */
    private fun getChapters(): List<PlayerChapter> {
        return uiState.value.currentChapters
    }

    /**
     * Get the index of the current chapter
     *
     * @return the index of the current chapter
     */
    private fun getCurrentChapterIndex(): Int? {
        val chapters = getChapters()

        for (i in chapters.indices.reversed()) {
            if (chapters[i].startPosition < player.currentPosition) {
                return i
            }
        }

        return null
    }

    /**
     * Get the index of the next chapter
     *
     * @return the index of the next chapter
     */
    private fun getNextChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        return minOf(chapters.size - 1, currentChapterIndex + 1)
    }

    /**
     * Get the index of the previous chapter. Only use this for seeking as it will return the
     * current chapter when player position is more than 5 seconds past the start of the chapter
     *
     * @return the index of the previous chapter
     */
    private fun getPreviousChapterIndex(): Int? {
        val chapters = getChapters()
        val currentChapterIndex = getCurrentChapterIndex() ?: return null

        // Return current chapter when more than 5 seconds past chapter start
        if (player.currentPosition > chapters[currentChapterIndex].startPosition + 5000L) {
            return currentChapterIndex
        }

        return maxOf(0, currentChapterIndex - 1)
    }

    fun isLastChapter(): Boolean =
        getChapters().let { chapters -> getCurrentChapterIndex() == chapters.size - 1 }

    /**
     * Seek to chapter
     *
     * @param [chapterIndex] the index of the chapter to seek to
     * @return the [PlayerChapter] which has been sought to
     */
    private fun seekToChapter(chapterIndex: Int): PlayerChapter? {
        return getChapters().getOrNull(chapterIndex)?.also { chapter ->
            player.seekTo(chapter.startPosition)
        }
    }

    /**
     * Seek to the next chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToNextChapter(): PlayerChapter? {
        return getNextChapterIndex()?.let { seekToChapter(it) }
    }

    /**
     * Seek to the previous chapter Will seek to start of current chapter if player position is more
     * than 5 seconds past start of chapter
     *
     * @return the [PlayerChapter] which has been sought to
     */
    fun seekToPreviousChapter(): PlayerChapter? {
        return getPreviousChapterIndex()?.let { seekToChapter(it) }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        super.onIsPlayingChanged(isPlaying)
        eventsChannel.trySend(PlayerEvents.IsPlayingChanged(isPlaying))
    }
}

sealed interface PlayerEvents {
    data object NavigateBack : PlayerEvents

    data class IsPlayingChanged(val isPlaying: Boolean) : PlayerEvents
}
