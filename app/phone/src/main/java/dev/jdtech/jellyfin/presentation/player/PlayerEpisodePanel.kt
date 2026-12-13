package dev.jdtech.jellyfin.presentation.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.film.presentation.episodebrowser.EpisodeBrowserViewModel
import dev.jdtech.jellyfin.models.FindroidEpisode
import dev.jdtech.jellyfin.player.local.R as PlayerR
import dev.jdtech.jellyfin.player.local.domain.EpisodeAvailability
import dev.jdtech.jellyfin.presentation.film.episodebrowser.EpisodeBrowser
import dev.jdtech.jellyfin.presentation.theme.spacings
import java.util.UUID

@Composable
fun PlayerEpisodePanel(
    currentEpisodeId: UUID?,
    next: EpisodeAvailability,
    onRetryNext: () -> Unit,
    onDismiss: () -> Unit,
    onSelect: (FindroidEpisode) -> Unit,
    viewModel: EpisodeBrowserViewModel = hiltViewModel(),
) {
    LaunchedEffect(currentEpisodeId) { currentEpisodeId?.let(viewModel::loadFromEpisode) }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Row(
            Modifier.fillMaxSize().clickable(onClick = onDismiss),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                Modifier.fillMaxHeight().width(380.dp).clickable {},
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(Modifier.fillMaxSize().padding(MaterialTheme.spacings.medium)) {
                    EpisodeBrowser(
                        viewModel = viewModel,
                        onSelect = onSelect,
                        modifier = Modifier.weight(1f),
                        onClose = onDismiss,
                    )
                    AutoplayStatus(next, onRetryNext)
                }
            }
        }
    }
}

@Composable
private fun AutoplayStatus(next: EpisodeAvailability, onRetry: () -> Unit) {
    val message =
        when (next) {
            EpisodeAvailability.NOT_EPISODIC -> return
            EpisodeAvailability.AVAILABLE -> PlayerR.string.player_autoplay_next
            EpisodeAvailability.LOADING -> PlayerR.string.player_loading_next
            EpisodeAvailability.BOUNDARY -> PlayerR.string.player_last_episode
            EpisodeAvailability.RETRY -> PlayerR.string.player_next_failed
        }
    Row(
        modifier =
            Modifier.fillMaxWidth().padding(top = MaterialTheme.spacings.small).semantics {
                liveRegion = LiveRegionMode.Polite
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(message),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (next == EpisodeAvailability.RETRY) {
            TextButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(CoreR.string.retry))
            }
        }
    }
}
