package dev.jdtech.jellyfin

import android.app.AppOpsManager
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Rational
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import dagger.hilt.android.AndroidEntryPoint
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.databinding.ActivityPlayerBinding
import dev.jdtech.jellyfin.player.local.R as PlayerR
import dev.jdtech.jellyfin.player.local.domain.EpisodeAvailability
import dev.jdtech.jellyfin.player.local.domain.EpisodeDirection
import dev.jdtech.jellyfin.player.local.presentation.PlayerEvents
import dev.jdtech.jellyfin.player.local.presentation.PlayerViewModel
import dev.jdtech.jellyfin.presentation.player.PlayerEpisodePanel
import dev.jdtech.jellyfin.presentation.player.SpeedSelectionDialogFragment
import dev.jdtech.jellyfin.presentation.player.TrackSelectionDialogFragment
import dev.jdtech.jellyfin.presentation.theme.FindroidTheme
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.jdtech.jellyfin.utils.PlayerGestureHelper
import dev.jdtech.jellyfin.utils.PreviewScrubListener
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

var isControlsLocked: Boolean = false

@AndroidEntryPoint
class PlayerActivity : BasePlayerActivity() {

    @Inject lateinit var appPreferences: AppPreferences

    lateinit var binding: ActivityPlayerBinding
    private var playerGestureHelper: PlayerGestureHelper? = null
    override val viewModel: PlayerViewModel by viewModels()
    private var previewScrubListener: PreviewScrubListener? = null
    private var wasZoom: Boolean = false
    private var episodesPanelVisible by mutableStateOf(false)
    private var skipButtonTimeoutExpired: Boolean = true

    private lateinit var skipSegmentButton: Button

    private val isPipSupported by lazy {
        // Check if device has PiP feature
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            return@lazy false
        }

        // Check if PiP is enabled for the app
        val appOps = getSystemService(APP_OPS_SERVICE) as AppOpsManager?
        appOps?.checkOpNoThrow(
            AppOpsManager.OPSTR_PICTURE_IN_PICTURE,
            Process.myUid(),
            packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }

    private val handler = Handler(Looper.getMainLooper())
    private val skipButtonTimeout = Runnable {
        if (!binding.playerView.isControllerFullyVisible) {
            skipSegmentButton.isVisible = false
            skipButtonTimeoutExpired = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val itemId = UUID.fromString(intent.extras!!.getString("itemId"))
        val itemKind = intent.extras!!.getString("itemKind")
        val startFromBeginning = intent.extras!!.getBoolean("startFromBeginning")

        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        configurePlayerControlsLayout()
        binding.playerView.controllerShowTimeoutMs =
            appPreferences.getValue(appPreferences.playerControlsTimeout).toIntOrNull() ?: 5000
        val episodesComposeView = ComposeView(this)
        binding.root.addView(episodesComposeView, FrameLayout.LayoutParams(-1, -1))
        episodesComposeView.setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            FindroidTheme {
                if (
                    episodesPanelVisible &&
                        !viewModel.isInPictureInPictureMode &&
                        !isControlsLocked &&
                        state.nextEpisode != EpisodeAvailability.NOT_EPISODIC &&
                        state.currentItemId != null
                ) {
                    PlayerEpisodePanel(
                        currentEpisodeId = state.currentItemId,
                        next = state.nextEpisode,
                        onRetryNext = { viewModel.retryEpisode(EpisodeDirection.NEXT) },
                        onDismiss = { episodesPanelVisible = false },
                        onSelect = { episode ->
                            viewModel.playEpisode(episode.id) { succeeded ->
                                if (succeeded) episodesPanelVisible = false
                                else
                                    Toast.makeText(
                                            this@PlayerActivity,
                                            getString(
                                                dev.jdtech.jellyfin.core.R.string
                                                    .episode_switch_failed,
                                            ),
                                            Toast.LENGTH_LONG,
                                        )
                                        .show()
                            }
                        },
                    )
                }
            }
        }
        binding.playerView.findViewById<TextView>(R.id.btn_episodes).setOnClickListener {
            if (!isControlsLocked && !viewModel.isInPictureInPictureMode)
                episodesPanelVisible = true
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        binding.playerView.player = viewModel.player
        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                if (visibility == View.GONE) {
                    hideSystemUI()
                }
            },
        )

        val playerControls = binding.playerView.findViewById<View>(R.id.player_controls)
        val lockedControls = binding.playerView.findViewById<View>(R.id.locked_player_view)

        isControlsLocked = false

        configureInsets(playerControls)
        configureInsets(lockedControls)

        if (appPreferences.getValue(appPreferences.playerGestures)) {
            playerGestureHelper =
                PlayerGestureHelper(
                    appPreferences,
                    this,
                    binding.playerView,
                    getSystemService(AUDIO_SERVICE) as AudioManager,
                )
        }

        binding.playerView.findViewById<View>(R.id.back_button).setOnClickListener {
            finishPlayback()
        }

        val videoNameTextView = binding.playerView.findViewById<TextView>(R.id.video_name)

        val audioButton = binding.playerView.findViewById<ImageButton>(R.id.btn_audio_track)
        val subtitleButton = binding.playerView.findViewById<ImageButton>(R.id.btn_subtitle)
        val speedButton = binding.playerView.findViewById<ImageButton>(R.id.btn_speed)
        skipSegmentButton = binding.playerView.findViewById(R.id.btn_skip_segment)
        val pipButton = binding.playerView.findViewById<ImageButton>(R.id.btn_pip)
        val lockButton = binding.playerView.findViewById<ImageButton>(R.id.btn_lockview)
        val unlockButton = binding.playerView.findViewById<ImageButton>(R.id.btn_unlock)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { uiState ->
                        Timber.d("$uiState")
                        uiState.apply {
                            renderEpisodeControls(uiState)
                            // Title
                            videoNameTextView.text = currentItemTitle

                            // Media segment
                            currentSegment?.let { segment ->
                                // Skip Button - text
                                skipSegmentButton.text = getString(currentSkipButtonStringRes)
                                // Skip Button - visibility
                                skipSegmentButton.isVisible = !isInPictureInPictureMode
                                if (skipSegmentButton.isVisible) {
                                    skipButtonTimeoutExpired = false
                                    handler.removeCallbacks(skipButtonTimeout)
                                    handler.postDelayed(
                                        skipButtonTimeout,
                                        viewModel.segmentsSkipButtonDuration * 1000,
                                    )
                                }
                                // Skip Button - onClick
                                skipSegmentButton.setOnClickListener {
                                    viewModel.skipSegment(segment)
                                    skipSegmentButton.isVisible = false
                                }
                            } ?: run { skipSegmentButton.isVisible = false }

                            binding.playerView.setControllerVisibilityListener(
                                PlayerView.ControllerVisibilityListener { visibility ->
                                    if (skipButtonTimeoutExpired && currentSegment != null) {
                                        skipSegmentButton.visibility = visibility
                                    }
                                },
                            )

                            // Trickplay
                            previewScrubListener?.let { it.currentTrickplay = currentTrickplay }

                            playerGestureHelper?.let { it.currentTrickplay = currentTrickplay }

                            // Chapters
                            val playerControlView =
                                findViewById<PlayerControlView>(R.id.exo_controller)
                            if (currentChapters.isNotEmpty()) {
                                val numOfChapters = currentChapters.size
                                playerControlView.setExtraAdGroupMarkers(
                                    LongArray(numOfChapters) { index ->
                                        currentChapters[index].startPosition
                                    },
                                    BooleanArray(numOfChapters) { false },
                                )
                            } else {
                                playerControlView.setExtraAdGroupMarkers(null, null)
                            }

                            // File Loaded
                            if (fileLoaded) {
                                audioButton.isEnabled = true
                                audioButton.imageAlpha = 255
                                lockButton.isEnabled = true
                                lockButton.imageAlpha = 255
                                subtitleButton.isEnabled = true
                                subtitleButton.imageAlpha = 255
                                speedButton.isEnabled = true
                                speedButton.imageAlpha = 255
                                pipButton.isEnabled = true
                                pipButton.imageAlpha = 255
                            }
                        }
                    }
                }

                launch {
                    viewModel.eventsChannelFlow.collect { event ->
                        when (event) {
                            is PlayerEvents.NavigateBack -> finishPlayback()
                            is PlayerEvents.IsPlayingChanged -> {
                                if (event.isPlaying) {
                                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                } else {
                                    window.clearFlags(
                                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                                    )
                                }

                                if (appPreferences.getValue(appPreferences.playerPipGesture)) {
                                    try {
                                        setPictureInPictureParams(pipParams(event.isPlaying))
                                    } catch (_: IllegalArgumentException) {}
                                }
                            }
                        }
                    }
                }

                launch {
                    while (true) {
                        viewModel.updatePlaybackProgress()
                        delay(5000L)
                    }
                }

                if (
                    appPreferences.getValue(appPreferences.playerMediaSegmentsSkipButton) ||
                        appPreferences.getValue(appPreferences.playerMediaSegmentsAutoSkip)
                ) {
                    launch {
                        while (true) {
                            viewModel.updateCurrentSegment()
                            delay(1000L)
                        }
                    }
                }
            }
        }

        audioButton.isEnabled = false
        audioButton.imageAlpha = 75

        lockButton.isEnabled = false
        lockButton.imageAlpha = 75

        subtitleButton.isEnabled = false
        subtitleButton.imageAlpha = 75

        speedButton.isEnabled = false
        speedButton.imageAlpha = 75

        if (isPipSupported) {
            pipButton.isEnabled = false
            pipButton.imageAlpha = 75
        } else {
            val pipSpace = binding.playerView.findViewById<Space>(R.id.space_pip)
            pipButton.isVisible = false
            pipSpace.isVisible = false
        }

        audioButton.setOnClickListener {
            TrackSelectionDialogFragment(C.TRACK_TYPE_AUDIO, viewModel)
                .show(supportFragmentManager, "trackselectiondialog")
        }

        val exoPlayerControlView = findViewById<FrameLayout>(R.id.player_controls)
        val lockedLayout = findViewById<FrameLayout>(R.id.locked_player_view)

        lockButton.setOnClickListener {
            episodesPanelVisible = false
            exoPlayerControlView.visibility = View.GONE
            lockedLayout.visibility = View.VISIBLE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            isControlsLocked = true
        }

        unlockButton.setOnClickListener {
            exoPlayerControlView.visibility = View.VISIBLE
            lockedLayout.visibility = View.GONE
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            isControlsLocked = false
        }

        subtitleButton.setOnClickListener {
            TrackSelectionDialogFragment(C.TRACK_TYPE_TEXT, viewModel)
                .show(supportFragmentManager, "trackselectiondialog")
        }

        speedButton.setOnClickListener {
            SpeedSelectionDialogFragment(viewModel)
                .show(supportFragmentManager, "speedselectiondialog")
        }

        pipButton.setOnClickListener { pictureInPicture() }

        // Set marker color
        val timeBar = binding.playerView.findViewById<DefaultTimeBar>(R.id.exo_progress)
        timeBar.setAdMarkerColor(Color.WHITE)

        if (appPreferences.getValue(appPreferences.playerTrickplay)) {
            val imagePreview = binding.playerView.findViewById<ImageView>(R.id.image_preview)
            previewScrubListener = PreviewScrubListener(imagePreview, timeBar, viewModel.player)

            timeBar.addListener(previewScrubListener!!)
        }

        viewModel.initializePlayer(
            itemId = itemId,
            itemKind = itemKind ?: "",
            startFromBeginning = startFromBeginning,
        )
        hideSystemUI()
    }

    private fun renderEpisodeControls(state: PlayerViewModel.UiState) {
        val episodic = state.nextEpisode != EpisodeAvailability.NOT_EPISODIC
        binding.playerView.findViewById<TextView>(R.id.btn_episodes).isVisible = episodic
        renderEpisodeButton(
            R.id.btn_previous_episode,
            EpisodeDirection.PREVIOUS,
            state.previousEpisode,
        )
        renderEpisodeButton(R.id.btn_next_episode, EpisodeDirection.NEXT, state.nextEpisode)
        if (state.waitingForNext && !isControlsLocked && !isInPictureInPictureMode) {
            binding.playerView.showController()
        }
    }

    // Media3's generic "previous" can restart the current item. Use explicit episode
    // actions here, with a retry affordance that isn't disabled by an empty Media3 queue.
    private fun renderEpisodeButton(
        id: Int,
        direction: EpisodeDirection,
        status: EpisodeAvailability,
    ) {
        val button = binding.playerView.findViewById<ImageButton>(id)
        if (button.tag == status) return
        button.tag = status
        button.isVisible = status != EpisodeAvailability.NOT_EPISODIC
        if (!button.isVisible) return
        val next = direction == EpisodeDirection.NEXT
        val label =
            when (status) {
                EpisodeAvailability.LOADING ->
                    if (next) PlayerR.string.player_loading_next
                    else PlayerR.string.player_loading_previous
                EpisodeAvailability.RETRY ->
                    if (next) PlayerR.string.player_retry_next
                    else PlayerR.string.player_retry_previous
                EpisodeAvailability.BOUNDARY ->
                    if (next) PlayerR.string.player_last_episode
                    else PlayerR.string.player_first_episode
                else ->
                    if (next) PlayerR.string.player_controls_next_episode
                    else PlayerR.string.player_controls_previous_episode
            }
        button.contentDescription = getString(label)
        button.tooltipText = button.contentDescription
        button.setImageResource(
            when (status) {
                EpisodeAvailability.RETRY -> CoreR.drawable.ic_rotate_ccw
                EpisodeAvailability.LOADING -> R.drawable.ic_episode_pending
                else -> if (next) CoreR.drawable.ic_skip_forward else CoreR.drawable.ic_skip_back
            },
        )
        button.isEnabled =
            status == EpisodeAvailability.AVAILABLE || status == EpisodeAvailability.RETRY
        button.alpha = if (status == EpisodeAvailability.BOUNDARY) 0.38f else 1f
        button.setOnClickListener {
            val player = viewModel.player
            if (status == EpisodeAvailability.RETRY) {
                viewModel.retryEpisode(direction)
            } else if (next && player.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)) {
                player.seekToNextMediaItem()
            } else if (
                !next && player.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            ) {
                player.seekToPreviousMediaItem()
            }
        }
    }

    private fun configurePlayerControlsLayout() {
        val controls = binding.playerView.findViewById<View>(R.id.player_controls)
        val opacity = appPreferences.getValue(appPreferences.playerControlsOpacity)
        val contrast = appPreferences.getValue(appPreferences.playerControlsContrast)
        val compact =
            appPreferences.getValue(appPreferences.playerControlsLayout) == "compact_bottom"
        val scrim = binding.playerView.findViewById<View>(R.id.compact_bottom_scrim)
        val contrastScrim = binding.playerView.findViewById<View>(R.id.control_contrast_scrim)

        val showButtonBackplates = contrast == "buttons" || contrast == "both"
        val showBottomGradient = contrast == "gradient" || contrast == "both"
        contrastScrim.isVisible = showBottomGradient
        contrastScrim.alpha = 0.7f
        val contrastButtonIds =
            intArrayOf(
                R.id.back_button,
                R.id.btn_lockview,
                R.id.btn_pip,
                R.id.btn_speed,
                R.id.btn_audio_track,
                R.id.btn_subtitle,
                R.id.btn_previous_episode,
                R.id.exo_rew,
                R.id.exo_ffwd,
                R.id.btn_next_episode,
                R.id.exo_play_pause,
            )

        if (opacity != "default") {
            val alpha = (opacity.toIntOrNull() ?: 100).coerceIn(0, 100) / 100f
            if (compact) {
                scrim.alpha = alpha
            } else {
                controls.setBackgroundColor(Color.argb((alpha * 255).toInt(), 0, 0, 0))
            }
        }

        if (compact) {
            controls.setBackgroundColor(Color.TRANSPARENT)
            scrim.isVisible = true

            val transportControls =
                binding.playerView.findViewById<LinearLayout>(R.id.transport_controls)
            val layoutParams = transportControls.layoutParams as FrameLayout.LayoutParams
            layoutParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            layoutParams.bottomMargin =
                resources.getDimensionPixelSize(R.dimen.player_controls_compact_bottom_margin)
            transportControls.layoutParams = layoutParams

            val compactButtonGap =
                resources.getDimensionPixelSize(R.dimen.player_controls_compact_button_gap)
            for (index in 0 until transportControls.childCount) {
                val button = transportControls.getChildAt(index) as? ImageButton ?: continue
                val buttonParams = button.layoutParams as LinearLayout.LayoutParams
                if (buttonParams.marginStart > 0) buttonParams.marginStart = compactButtonGap
                if (buttonParams.marginEnd > 0) buttonParams.marginEnd = compactButtonGap
                button.layoutParams = buttonParams
            }

            binding.playerView.findViewById<ImageButton>(R.id.exo_play_pause).apply {
                if (!showButtonBackplates) {
                    setBackgroundResource(CoreR.drawable.transparent_circle_background)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                }
            }
        }

        for (buttonId in contrastButtonIds) {
            binding.playerView.findViewById<ImageButton>(buttonId)?.apply {
                if (showButtonBackplates) {
                    setBackgroundResource(R.drawable.player_controls_button_backplate)
                    imageTintList = ColorStateList.valueOf(Color.WHITE)
                }
            }
        }
        if (showButtonBackplates) {
            binding.playerView
                .findViewById<TextView>(R.id.btn_episodes)
                ?.setBackgroundResource(R.drawable.player_controls_text_backplate)
        }

        val requestedSize = appPreferences.getValue(appPreferences.playerControlsSize)
        val narrowPortrait = resources.configuration.screenWidthDp <= 380
        val sizePaddingDp =
            when {
                resources.configuration.screenWidthDp <= 336 && requestedSize == "large" -> 16
                requestedSize == "small" -> 12
                requestedSize == "large" -> 20
                else -> 16
            }
        val padding = (sizePaddingDp * resources.displayMetrics.density).toInt()
        val minTarget = resources.getDimensionPixelSize(R.dimen.player_controls_min_touch_target)
        val iconScale =
            when (requestedSize) {
                "small" -> 0.8f
                "large" -> 1.25f
                else -> 1f
            }
        val transportControls =
            binding.playerView.findViewById<LinearLayout>(R.id.transport_controls)
        for (index in 0 until transportControls.childCount) {
            val button = transportControls.getChildAt(index) as? ImageButton ?: continue
            button.setPadding(padding, padding, padding, padding)
            button.minimumWidth = minTarget
            button.minimumHeight = minTarget
            button.scaleType = ImageView.ScaleType.MATRIX
            button.addOnLayoutChangeListener(
                object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(
                        view: View,
                        left: Int,
                        top: Int,
                        right: Int,
                        bottom: Int,
                        oldLeft: Int,
                        oldTop: Int,
                        oldRight: Int,
                        oldBottom: Int,
                    ) {
                        val icon = button.drawable ?: return
                        val contentWidth = button.width - button.paddingLeft - button.paddingRight
                        val contentHeight = button.height - button.paddingTop - button.paddingBottom
                        val matrix =
                            Matrix().apply {
                                setScale(iconScale, iconScale)
                                postTranslate(
                                    (contentWidth - icon.intrinsicWidth * iconScale) / 2f,
                                    (contentHeight - icon.intrinsicHeight * iconScale) / 2f,
                                )
                            }
                        button.imageMatrix = matrix
                        button.removeOnLayoutChangeListener(this)
                    }
                },
            )
            val buttonParams = button.layoutParams as LinearLayout.LayoutParams
            val targetGapDp =
                when {
                    requestedSize == "small" -> 12
                    requestedSize == "large" -> 36
                    else -> 32
                }
            val buttonWidthDp = maxOf(48, 24 + sizePaddingDp * 2)
            val availableGapDp =
                ((resources.configuration.screenWidthDp - buttonWidthDp * 5) / 4).coerceAtLeast(4)
            val gapDp = if (compact || narrowPortrait) 4 else minOf(targetGapDp, availableGapDp)
            val gap = (gapDp * resources.displayMetrics.density).toInt()
            if (buttonParams.marginStart > 0) buttonParams.marginStart = gap
            if (buttonParams.marginEnd > 0) buttonParams.marginEnd = gap
            button.layoutParams = buttonParams
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        episodesPanelVisible = false

        val itemId = UUID.fromString(intent.extras!!.getString("itemId"))
        val itemKind = intent.extras!!.getString("itemKind")
        val startFromBeginning = intent.extras!!.getBoolean("startFromBeginning")

        viewModel.initializePlayer(
            itemId = itemId,
            itemKind = itemKind ?: "",
            startFromBeginning = startFromBeginning,
        )
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
                appPreferences.getValue(appPreferences.playerPipGesture) &&
                viewModel.player.isPlaying &&
                !isControlsLocked
        ) {
            pictureInPicture()
        }
    }

    private fun finishPlayback() {
        try {
            viewModel.player.clearVideoSurfaceView(
                binding.playerView.videoSurfaceView as SurfaceView,
            )
        } catch (e: Exception) {
            Timber.e(e)
        }
        handler.removeCallbacks(skipButtonTimeout)
        finish()
    }

    private fun pipParams(
        enableAutoEnter: Boolean = viewModel.player.isPlaying,
    ): PictureInPictureParams {
        val displayAspectRatio = Rational(binding.playerView.width, binding.playerView.height)

        val aspectRatio =
            binding.playerView.player?.videoSize?.let {
                Rational(
                    it.width.coerceAtMost((it.height * 2.39f).toInt()),
                    it.height.coerceAtMost((it.width * 2.39f).toInt()),
                )
            }

        val sourceRectHint =
            if (displayAspectRatio < aspectRatio!!) {
                val space =
                    ((binding.playerView.height -
                            (binding.playerView.width.toFloat() / aspectRatio.toFloat())) / 2)
                        .toInt()
                Rect(
                    0,
                    space,
                    binding.playerView.width,
                    (binding.playerView.width.toFloat() / aspectRatio.toFloat()).toInt() + space,
                )
            } else {
                val space =
                    ((binding.playerView.width -
                            (binding.playerView.height.toFloat() * aspectRatio.toFloat())) / 2)
                        .toInt()
                Rect(
                    space,
                    0,
                    (binding.playerView.height.toFloat() * aspectRatio.toFloat()).toInt() + space,
                    binding.playerView.height,
                )
            }

        val builder =
            PictureInPictureParams.Builder()
                .setAspectRatio(aspectRatio)
                .setSourceRectHint(sourceRectHint)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(enableAutoEnter)
        }

        return builder.build()
    }

    private fun pictureInPicture() {
        if (!isPipSupported) {
            return
        }

        try {
            enterPictureInPictureMode(pipParams())
        } catch (_: IllegalArgumentException) {}
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        viewModel.isInPictureInPictureMode = isInPictureInPictureMode
        if (isInPictureInPictureMode) episodesPanelVisible = false
        when (isInPictureInPictureMode) {
            true -> {
                binding.playerView.useController = false
                skipSegmentButton.isVisible = false

                wasZoom = playerGestureHelper?.isZoomEnabled == true
                playerGestureHelper?.updateZoomMode(false)

                // Brightness mode Auto
                window.attributes =
                    window.attributes.apply {
                        screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    }
            }

            false -> {
                binding.playerView.useController = true
                playerGestureHelper?.updateZoomMode(wasZoom)

                // Override auto brightness
                if (
                    appPreferences.getValue(appPreferences.playerGesturesVB) &&
                        appPreferences.getValue(appPreferences.playerGesturesBrightnessRemember)
                ) {
                    window.attributes =
                        window.attributes.apply {
                            screenBrightness =
                                appPreferences.getValue(appPreferences.playerBrightness)
                        }
                }
            }
        }
    }
}
