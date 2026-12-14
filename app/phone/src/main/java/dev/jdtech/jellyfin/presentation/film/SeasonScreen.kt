package dev.jdtech.jellyfin.presentation.film

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.PreviewScreenSizes
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.PlayerActivity
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.core.presentation.dummy.dummySeason
import dev.jdtech.jellyfin.film.presentation.episodebrowser.EpisodeNumberRange
import dev.jdtech.jellyfin.film.presentation.episodebrowser.episodeNumberBands
import dev.jdtech.jellyfin.film.presentation.episodebrowser.visibleEpisodeBand
import dev.jdtech.jellyfin.film.presentation.season.SeasonAction
import dev.jdtech.jellyfin.film.presentation.season.SeasonState
import dev.jdtech.jellyfin.film.presentation.season.SeasonViewModel
import dev.jdtech.jellyfin.models.FindroidItem
import dev.jdtech.jellyfin.presentation.film.components.Direction
import dev.jdtech.jellyfin.presentation.film.components.EpisodeCard
import dev.jdtech.jellyfin.presentation.film.components.ItemButtonsBar
import dev.jdtech.jellyfin.presentation.film.components.ItemHeader
import dev.jdtech.jellyfin.presentation.film.components.ItemPoster
import dev.jdtech.jellyfin.presentation.film.components.ItemTopBar
import dev.jdtech.jellyfin.presentation.film.episodebrowser.EpisodeRangeChips
import dev.jdtech.jellyfin.presentation.theme.FindroidTheme
import dev.jdtech.jellyfin.presentation.theme.spacings
import dev.jdtech.jellyfin.presentation.utils.rememberSafePadding
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.launch
import org.jellyfin.sdk.model.api.BaseItemKind

@Composable
fun SeasonScreen(
    seasonId: UUID,
    navigateBack: () -> Unit,
    navigateHome: () -> Unit,
    navigateToItem: (item: FindroidItem) -> Unit,
    navigateToSeries: (seriesId: UUID) -> Unit,
    targetEpisodeId: UUID? = null,
    onTargetConsumed: () -> Unit = {},
    viewModel: SeasonViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(seasonId) { viewModel.loadSeason(seasonId = seasonId) }

    SeasonScreenLayout(
        state = state,
        targetEpisodeId = targetEpisodeId?.takeIf { state.season?.id == seasonId },
        onTargetConsumed = onTargetConsumed,
        onAction = { action ->
            when (action) {
                is SeasonAction.Play -> {
                    val intent = Intent(context, PlayerActivity::class.java)
                    intent.putExtra("itemId", seasonId.toString())
                    intent.putExtra("itemKind", BaseItemKind.SEASON.serialName)
                    context.startActivity(intent)
                }
                is SeasonAction.OnBackClick -> navigateBack()
                is SeasonAction.OnHomeClick -> navigateHome()
                is SeasonAction.NavigateToItem -> navigateToItem(action.item)
                is SeasonAction.NavigateToSeries -> navigateToSeries(action.seriesId)
                else -> Unit
            }
            viewModel.onAction(action)
        },
    )
}

@Composable
private fun SeasonScreenLayout(
    state: SeasonState,
    targetEpisodeId: UUID? = null,
    onTargetConsumed: () -> Unit = {},
    onAction: (SeasonAction) -> Unit,
) {
    val context = LocalContext.current
    val safePadding = rememberSafePadding()

    val paddingStart = safePadding.start + MaterialTheme.spacings.default
    val paddingEnd = safePadding.end + MaterialTheme.spacings.default
    val paddingBottom = safePadding.bottom + MaterialTheme.spacings.default

    val lazyListState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val episodeRanges =
        remember(state.episodes) {
            state.episodes.map {
                EpisodeNumberRange(it.indexNumber, it.indexNumberEnd ?: it.indexNumber)
            }
        }
    val rangeBands = remember(episodeRanges) { episodeNumberBands(episodeRanges) }
    var preferredBand by rememberSaveable { mutableStateOf<Int?>(null) }
    var highlightedId by rememberSaveable { mutableStateOf<UUID?>(null) }
    val episodeItemsStart = if (rangeBands.isEmpty()) 1 else 2
    val density = LocalDensity.current
    // The overlaid toolbar has 48dp actions. Reserve the range chips only for long seasons.
    val toolbarHeight = safePadding.top + 56.dp
    val toolbarBottom = with(density) { toolbarHeight.roundToPx() }
    val pastHeader by remember { derivedStateOf { lazyListState.firstVisibleItemIndex > 0 } }
    val episodeTop =
        toolbarBottom +
            with(density) {
                (if (rangeBands.isEmpty()) 8.dp else 64.dp).roundToPx()
            }
    val selectedBand by
        remember(episodeRanges, rangeBands, episodeTop) {
            derivedStateOf {
                val visibleEpisode =
                    lazyListState.layoutInfo.visibleItemsInfo
                        .firstOrNull {
                            it.index >= episodeItemsStart && it.offset + it.size > episodeTop
                        }
                        ?.index
                        ?.minus(episodeItemsStart)
                visibleEpisode
                    ?.let { episodeRanges.getOrNull(it) }
                    ?.let { visibleEpisodeBand(it, rangeBands, preferredBand) }
            }
        }
    val recentlyWatchedEpisode =
        remember(state.episodes) {
            state.episodes
                .filter { it.lastPlayedDate != null }
                .maxByOrNull { it.lastPlayedDate ?: LocalDateTime.MIN }
                ?: state.episodes.firstOrNull { !it.played && it.playbackPositionTicks > 0 }
                ?: state.episodes.lastOrNull { it.played }
        }

    suspend fun revealEpisode(id: UUID, animate: Boolean) {
        // Specials and combined episodes do not have a unique, contiguous episode number.
        val index = state.episodes.indexOfFirst { it.id == id }
        if (index < 0) {
            highlightedId = null
            Toast.makeText(context, CoreR.string.episode_not_in_season, Toast.LENGTH_SHORT).show()
            return
        }
        preferredBand = null
        if (animate) {
            lazyListState.animateScrollToItem(index + episodeItemsStart, -episodeTop)
        } else {
            lazyListState.scrollToItem(index + episodeItemsStart, -episodeTop)
        }
        highlightedId = id
    }

    LaunchedEffect(targetEpisodeId, state.season?.id, state.episodes) {
        if (targetEpisodeId != null && state.season != null) {
            revealEpisode(targetEpisodeId, animate = false)
            onTargetConsumed()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        state.season?.let { season ->
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                state = lazyListState,
                contentPadding = PaddingValues(bottom = paddingBottom),
                verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
            ) {
                item {
                    ItemHeader(
                        item = season,
                        lazyListState = lazyListState,
                        content = {
                            Row(
                                modifier =
                                    Modifier.align(Alignment.BottomStart)
                                        .padding(start = paddingStart, end = paddingEnd),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                ItemPoster(
                                    item = season,
                                    direction = Direction.VERTICAL,
                                    modifier =
                                        Modifier.width(120.dp).clip(MaterialTheme.shapes.small),
                                )
                                Spacer(Modifier.width(MaterialTheme.spacings.medium))
                                Column(modifier = Modifier) {
                                    Text(
                                        text = season.seriesName,
                                        overflow = TextOverflow.Ellipsis,
                                        maxLines = 1,
                                        style = MaterialTheme.typography.bodyLarge,
                                    )
                                    Text(
                                        text = season.name,
                                        overflow = TextOverflow.Ellipsis,
                                        maxLines = 3,
                                        style = MaterialTheme.typography.headlineMedium,
                                    )
                                }
                            }
                        },
                    )
                    Spacer(Modifier.height(MaterialTheme.spacings.default.div(2)))
                    ItemButtonsBar(
                        item = season,
                        onPlayClick = { startFromBeginning ->
                            onAction(SeasonAction.Play(startFromBeginning = startFromBeginning))
                        },
                        onMarkAsPlayedClick = {
                            when (season.played) {
                                true -> onAction(SeasonAction.UnmarkAsPlayed)
                                false -> onAction(SeasonAction.MarkAsPlayed)
                            }
                        },
                        onMarkAsFavoriteClick = {
                            when (season.favorite) {
                                true -> onAction(SeasonAction.UnmarkAsFavorite)
                                false -> onAction(SeasonAction.MarkAsFavorite)
                            }
                        },
                        onTrailerClick = {},
                        onDownloadClick = {},
                        onDownloadCancelClick = {},
                        onDownloadDeleteClick = {},
                        modifier =
                            Modifier.padding(start = paddingStart, end = paddingEnd).fillMaxWidth(),
                        canPlay = state.episodes.isNotEmpty(),
                        onJumpToRecentClick =
                            recentlyWatchedEpisode?.let { episode ->
                                { scope.launch { revealEpisode(episode.id, animate = true) } }
                            },
                    )
                }
                if (rangeBands.isNotEmpty()) {
                    stickyHeader(key = "episode-bands") {
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            modifier =
                                Modifier.offset {
                                    val y =
                                        lazyListState.layoutInfo.visibleItemsInfo
                                            .firstOrNull { it.key == "episode-bands" }
                                            ?.offset ?: toolbarBottom
                                    IntOffset(0, (toolbarBottom - y).coerceAtLeast(0))
                                },
                        ) {
                            EpisodeRangeChips(
                                bands = rangeBands,
                                selectedBand = selectedBand,
                                onSelect = { band ->
                                    preferredBand = (band.start - 1) / 100
                                    highlightedId = null
                                    scope.launch {
                                        lazyListState.animateScrollToItem(
                                            band.episodeIndex + episodeItemsStart,
                                            -episodeTop,
                                        )
                                    }
                                },
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            )
                        }
                    }
                }
                items(items = state.episodes, key = { episode -> episode.id }) { episode ->
                    val highlight =
                        if (episode.id == highlightedId) {
                            Modifier.border(
                                    2.dp,
                                    MaterialTheme.colorScheme.primary,
                                    MaterialTheme.shapes.medium,
                                )
                                .semantics { selected = true }
                        } else Modifier
                    EpisodeCard(
                        episode = episode,
                        onClick = { onAction(SeasonAction.NavigateToItem(episode)) },
                        modifier =
                            Modifier.padding(start = paddingStart - 4.dp, end = paddingEnd - 4.dp)
                                .then(highlight)
                                .padding(4.dp),
                    )
                }
            }
        }
            ?: if (state.error != null) {
                Text(
                    stringResource(CoreR.string.error_loading_data),
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }

        // Keep the preceding row from showing through, or receiving taps behind the toolbar.
        if (pastHeader) {
            Surface(modifier = Modifier.fillMaxWidth().height(toolbarHeight)) {}
        }
        ItemTopBar(
            hasBackButton = true,
            hasHomeButton = true,
            onBackClick = { onAction(SeasonAction.OnBackClick) },
            onHomeClick = { onAction(SeasonAction.OnHomeClick) },
        ) {
            Spacer(modifier = Modifier.width(4.dp))
            state.season?.let { season ->
                Button(
                    onClick = { onAction(SeasonAction.NavigateToSeries(season.seriesId)) },
                    modifier = Modifier.alpha(0.7f),
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = Color.Black,
                            contentColor = Color.White,
                        ),
                ) {
                    Text(text = season.seriesName, overflow = TextOverflow.Ellipsis, maxLines = 1)
                }
            }
        }
    }
}

@PreviewScreenSizes
@Composable
private fun SeasonScreenLayoutPreview() {
    FindroidTheme { SeasonScreenLayout(state = SeasonState(season = dummySeason), onAction = {}) }
}
