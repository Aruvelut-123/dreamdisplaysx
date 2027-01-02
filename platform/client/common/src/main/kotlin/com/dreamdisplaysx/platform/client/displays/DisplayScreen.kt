package com.dreamdisplaysx.platform.client.displays

import com.dreamdisplaysx.util.log.DreamLog
//? if >=1.21.11 {
import net.minecraft.client.renderer.rendertype.RenderType
//?} else
/*import net.minecraft.client.renderer.RenderType*/
//? if >=1.21.11 {
import net.minecraft.resources.Identifier
//?} else
/*import net.minecraft.resources.ResourceLocation as Identifier*/
import com.dreamdisplaysx.api.display.geometry.AffineTransform
import com.dreamdisplaysx.api.display.geometry.BoxRayHit
import com.dreamdisplaysx.api.display.geometry.ShipAnchorDetectPolicy
import com.dreamdisplaysx.api.capability.ServerFeature
import com.dreamdisplaysx.api.display.model.property.DisplayRotation
import com.dreamdisplaysx.api.display.model.property.DisplayFacing
import com.dreamdisplaysx.api.media.model.DreamMediaException
import com.dreamdisplaysx.api.media.model.StretchMode
import com.dreamdisplaysx.api.media.model.VideoQuality
import com.dreamdisplaysx.api.media.audio.model.AcousticEnvironment
import com.dreamdisplaysx.api.media.audio.model.AcousticQuality
import com.dreamdisplaysx.api.media.audio.model.SourceAcousticState
import com.dreamdisplaysx.api.media.audio.model.SourcePlane
import com.dreamdisplaysx.api.media.audio.service.keys.AudioAcousticsServices
import com.dreamdisplaysx.api.media.stream.model.MediaStream
import com.dreamdisplaysx.api.media.source.model.SubtitleTrack
import com.dreamdisplaysx.api.playback.model.DisplayAccess
import com.dreamdisplaysx.api.playback.model.FullscreenMode
import com.dreamdisplaysx.api.playback.model.PlaybackAction
import com.dreamdisplaysx.api.playback.model.PlaybackContext
import com.dreamdisplaysx.api.playback.model.PlaybackMode
import com.dreamdisplaysx.api.playback.model.PlaylistCommandAction
import com.dreamdisplaysx.api.playback.model.PlaylistEndBehavior
import com.dreamdisplaysx.api.playback.model.WatchPartyAction
import com.dreamdisplaysx.api.playback.model.WatchPartySessionState
import com.dreamdisplaysx.api.playback.policy.PlaybackPermissions
import com.dreamdisplaysx.api.display.model.settings.ClientDisplaySettings
import com.dreamdisplaysx.api.watchparty.model.WatchPartySession
import com.dreamdisplaysx.core.protocol.common.hasFeature
import com.dreamdisplaysx.core.protocol.common.packets.*
import com.dreamdisplaysx.media.player.MediaPlayer
import com.dreamdisplaysx.platform.client.Initializer
import com.dreamdisplaysx.platform.client.audio.ListenerPoseTracker
import com.dreamdisplaysx.platform.client.audio.VoxelAcousticsProbe
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.danmaku.ClientDanmakuController
import com.dreamdisplaysx.platform.client.displays.DisplayScreen.Companion.DEFAULT_QUALITY
import com.dreamdisplaysx.platform.client.displays.DisplayScreen.Companion.ENV_PROBE_INTERVAL_TICKS
import com.dreamdisplaysx.platform.client.managers.ClientPacketManager
import com.dreamdisplaysx.platform.client.managers.ClientStateManager
import com.dreamdisplaysx.platform.client.managers.DisplayPopoutManager
import com.dreamdisplaysx.platform.client.managers.PlaylistStateStore
import com.dreamdisplaysx.platform.client.render.*
import com.dreamdisplaysx.platform.client.storage.ClientSettingsStore
import com.dreamdisplaysx.platform.client.ui.DisplayMenu
import com.dreamdisplaysx.platform.client.ui.PipCorner
import com.dreamdisplaysx.platform.client.ui.widgets.SuggestionsController
import com.dreamdisplaysx.platform.client.utils.MinecraftScreenUtil
import com.dreamdisplaysx.util.FacingUtil
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.core.BlockPos
import java.nio.ByteBuffer
import java.util.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.math.abs

/** Represents a video display screen in the game world. */
class DisplayScreen(
    /** Stable unique id of this display, shared with the server. */
    val uuid: UUID,

    /** ID of the player who created and owns this display. */
    val ownerUuid: UUID,

    /** Anchor block X coordinate. */
    private var x: Int,

    /** Anchor block Y coordinate. */
    private var y: Int,

    /** Anchor block Z coordinate. */
    private var z: Int,

    /** Direction the screen surface faces. */
    var facing: DisplayFacing,

    /** Screen width in blocks. */
    var width: Int,

    /** Screen height in blocks. */
    var height: Int,

    /** Current base playback mode (`LOCAL` / `SYNCED` / `BROADCAST`). */
    var mode: PlaybackMode,

    /** Hard quality cap in pixel height for Broadcast, or `0` for no cap. */
    var qualityCap: Int = 0,

    /** Content rotation; only used for floor/ceiling (`UP`/`DOWN`) screens. */
    var rotation: DisplayRotation = DisplayRotation.NONE,

    val dimensionKey: String = "",

    /** Blocks the screen extends away from [facing]. `1` for a flat wall. */
    var depth: Int = 1,

    /** True when the picture hugs slabs and stairs instead of one flat quad. */
    var conforming: Boolean = false,

    /**
     * Structure id the anchor coordinates belong to, or `0` for a world-anchored display.
     *
     * The id is opaque here: a Valkyrien Skies ship and a Sable sub-level share the field, and the
     * encoding in [SubLevelId] keeps the two families from colliding. [x] / [y] / [z] stay in the
     * structure's own space, so a moving structure needs no data update here: the renderer applies
     * the structure-to-world matrix around the usual block translation.
     */
    var shipId: Long = 0L,
) {
    /**
     * Structure id the client discovered for itself, or `0` while nothing has been found.
     *
     * Only consulted when [shipId] is `0`: the server's answer always wins, because it is the only
     * one that can be authoritative about a structure the client has never streamed in. See
     * [ShipAnchorDetectPolicy] for why discovery is needed at all.
     */
    private var detectedShipId: Long = 0L

    /**
     * `worldToStructure` captured when [detectedShipId] was discovered, or `null`.
     *
     * Non-null only for the case the server could not stamp: a display built on loose blocks that
     * were assembled into a structure afterwards, whose stored coordinates are still **world** space.
     * The renderer then draws `structureToWorld_now * this * pos` instead of `structureToWorld_now *
     * pos`, which would otherwise apply the structure's transform twice.
     */
    private var detectedCorrection: DoubleArray? = null

    /** True once the discovery outcome has been logged, so the probe stays quiet afterwards. */
    private var discoveryLogged = false

    /** True once the "skipped for having no texture" line has been logged, so the render loop stays quiet. */
    private var textureSkipLogged = false

    /**
     * Reports whether the caller should log that this display was skipped for having no texture yet, and
     * marks it logged so a per-frame loop cannot flood the file.
     *
     * `ScreenRenderer` skips a display whose texture has never been filled, which is correct but was
     * silent: a display the client had just discovered and placed correctly, but which had not uploaded
     * a frame yet, produced exactly the same (empty) screen as one that was drawn and invisible. That
     * made the 1.10.8.2 "the video is not rendered" report impossible to diagnose from a log.
     */
    internal fun logTextureSkipOnce(): Boolean {
        if (textureSkipLogged) return false
        textureSkipLogged = true
        return true
    }

    /** Game time of the last discovery probe, or [ShipAnchorDetectPolicy.NEVER_PROBED]. */
    private var lastProbeTick: Long = ShipAnchorDetectPolicy.NEVER_PROBED

    /**
     * The structure id to render with: the server's, falling back to the client's own discovery.
     *
     * Probing happens here rather than in [tick] so every reader (renderer, distance census, acoustics)
     * sees the same value even on the very first frame a display is drawn. The policy throttles it, so
     * the reflection behind it runs a handful of times per second at most, and only for displays the
     * server left world-anchored.
     */
    val anchoredShipId: Long
        get() {
            val now = probeClock()
            // Once a hull is found there is nothing left to discover: the row is pinned for the rest of
            // the session. Re-probing would also be actively harmful, because the world-space paths that
            // produced the hit no longer apply (the blocks now live in the shipyard, and the stored
            // position is world space while the bounds are structure space), so every recheck would log
            // a spurious miss. A hull that genuinely disappears is handled where it belongs: the matrix
            // source returns `null` and `ShipAnchorPolicy` falls back to the stored coordinates.
            if (detectedShipId > 0L) {
                return ShipAnchorDetectPolicy.effectiveShipId(shipId, detectedShipId)
            }
            if (ShipAnchorDetectPolicy.shouldProbe(shipId, detectedShipId, lastProbeTick, now)) {
                lastProbeTick = now
                // Dispatching through the facade, not through one bridge: the display may ride a
                // Valkyrien Skies ship or a Sable sub-level, and the stored id already says which.
                val found = StructureClientCompat.discoverAt(levelOrNull(), x, y, z)
                // Log the first outcome, then only transitions. A probe runs a few times a second for
                // as long as a display stays world-anchored, so logging each one would bury the file;
                // logging the first result *including a miss* keeps exactly the evidence needed to
                // tell "never found a hull" from "found it, but placed it wrongly" — the 1.10.8.2
                // report could not answer that because the probe was silent. The owner is part of the
                // line so a log can distinguish the two physics mods without a separate probe.
                if (!discoveryLogged || found.structureId != detectedShipId) {
                    discoveryLogged = true
                    logger.info(
                        "Structure anchor discovery: display {} at ({}, {}, {}) -> {} {} (correction: {})",
                        uuid, x, y, z, found.owner, found.structureId, found.hasCorrection,
                    )
                }
                if (found.structureId > 0L) {
                    detectedShipId = found.structureId
                    detectedCorrection = found.worldToStructure
                }
            }
            return ShipAnchorDetectPolicy.effectiveShipId(shipId, detectedShipId)
        }

    /**
     * Monotonic-ish tick source for the discovery throttle.
     *
     * `Level.gameTime` is the natural choice but is not guaranteed to be readable while the client is
     * still joining or has already left the world, and the getter above runs from the render path.
     * Falling back to a wall-clock-derived tick keeps the throttle working instead of collapsing to
     * "never probe again", which would silently pin the display in world space.
     */
    private fun probeClock(): Long {
        val gameTime = runCatching { Minecraft.getInstance().level?.gameTime }.getOrNull()
        if (gameTime != null && gameTime > 0L) return gameTime
        return System.nanoTime() / 50_000_000L
    }

    /** The client level, or `null` while the client is still starting up or leaving a world. */
    private fun levelOrNull(): net.minecraft.client.multiplayer.ClientLevel? =
        runCatching { Minecraft.getInstance().level }.getOrNull()

    /** Per-display client settings (volume, quality, mute, ...) loaded from disk. */
    internal val savedSettings = ClientSettingsStore.getSettings(uuid, defaultVolume(), defaultStretchMode())

    /** True if the local player owns this display. */
    var owner: Boolean = Minecraft.getInstance().player?.gameProfile?.id?.toString() == ownerUuid.toString()

    /** True if the local player has admin (OP) permissions. */
    val isAdmin: Boolean get() = ClientStateManager.isAdmin

    /** Server-reported lock state, or `null` until the server reports it. */
    var isLocked: Boolean? = null

    /** Server-reported access level, or `null` until the server reports it. */
    var access: DisplayAccess? = null

    /** True when the server says this display stands inside a WorldGuard region. */
    var inRegion: Boolean = false

    /** Whether the local player belongs to that region (server-answered; meaningful for REGION level). */
    var viewerInRegion: Boolean = false

    /** The level a display in this spot starts at: shared with the region when it stands in one. */
    val defaultAccess: DisplayAccess
        get() = if (inRegion) DisplayAccess.REGION else DisplayAccess.DEFAULT

    /** Epoch millis of a pending scheduled play / pause, or `0` when none is set (see [com.dreamdisplaysx.core.protocol.common.packets.DisplayInfo]). */
    var scheduledStartEpochMillis: Long = 0

    /** Wire ordinal of the scheduled [com.dreamdisplaysx.api.playback.model.PlaybackAction] (`PLAY`/`PAUSE`), or `-1` when none is set. */
    var scheduledAction: Int = -1

    /** Monotonic mark of the last [retryVideo], or `null` if never retried this session. */
    @Volatile
    private var lastRetryMark: TimeSource.Monotonic.ValueTimeMark? = null

    /**
     * The last media failure on this display, or `null` when healthy. New failures within
     * [ERROR_RETRY_COOLDOWN] of a retry are swallowed.
     */
    @Volatile
    var mediaError: DreamMediaException? = null
        set(value) {
            if (value != null && lastRetryMark?.elapsedNow()?.let { it < ERROR_RETRY_COOLDOWN } == true) return
            field = value
        }

    /** True while a media error is active. */
    val errored: Boolean get() = mediaError != null

    /** True if the local player may edit this display (owner, admin, or not effectively locked). */
    val canEdit: Boolean get() = owner || isAdmin || !effectiveLocked

    /** Whether the user has muted this display. */
    var muted: Boolean = savedSettings.muted

    /** 3D acoustics engine (directivity, occlusion, reverb); false = legacy distance-gain only. */
    var acousticsEnabled: Boolean = savedSettings.acousticsEnabled

    /** Whether the Bilibili danmaku overlay is shown for this display (viewer-local). */
    var danmakuEnabled: Boolean = savedSettings.danmakuEnabled

    /** Legacy mirror of [mode]; true only for [PlaybackMode.SYNCED]. */
    val isSync: Boolean get() = mode == PlaybackMode.SYNCED

    /** Live watch-party session over this display, or null when none is running. */
    @Volatile
    var watchParty: WatchPartySession? = null; internal set

    /** Whether the local player has marked themselves ready in the current session (UI toggle state). */
    @Volatile
    var localWatchPartyReady: Boolean = false; internal set

    /** Suggestions-panel state; survives menu close/reopen. */
    val suggestionsController = SuggestionsController()

    /** The effective mode the player experiences — `WATCH_PARTY` while a session is live. */
    val effectiveMode: PlaybackMode get() = if (watchParty != null) PlaybackMode.WATCH_PARTY else mode

    /** Local player permission context. */
    private fun ctx(): PlaybackContext = PlaybackContext(
        mode = effectiveMode,
        isOwner = owner,
        isAdmin = isAdmin,
        isLocked = PlaybackPermissions.isEffectivelyLocked(effectiveMode, lockedForMe()),
        hasActiveParty = watchParty != null,
        isPartyHost = watchParty?.isHost == true,
    )

    /**
     * Whether the display's access level shuts *this* player out, mirroring the server's own rule
     * (see `PlaybackContexts.of`). Region membership can only be answered server-side, so it arrives
     * per-viewer in [viewerInRegion] rather than being derived here.
     */
    private fun lockedForMe(): Boolean = when (access) {
        DisplayAccess.EVERYONE -> false
        DisplayAccess.REGION -> !viewerInRegion
        DisplayAccess.LOCKED -> true
        null -> isLocked == true // Pre-hello, or a server too old to send a level
    }

    /** True if the local player may play/pause here. Locked displays allow only owner / admin controls. */
    val canControlPlayback: Boolean get() = PlaybackPermissions.canPlayPause(ctx())

    /** True if the local player may seek here. */
    val canSeekHere: Boolean get() = PlaybackPermissions.canSeek(ctx())

    /** True if the (personal) quality may be changed — false for Broadcast's hard cap. */
    val canChangeQualityHere: Boolean get() = PlaybackPermissions.canChangeQuality(ctx())

    /** True if the local player may change the display's video here (suggestions / SetVideo). */
    val canSetVideoHere: Boolean get() = PlaybackPermissions.canSetVideo(ctx())

    /** True if the local player may open the popout here — false in Broadcast for everyone. */
    val canPopoutHere: Boolean get() = PlaybackPermissions.canPopout(ctx())

    /** True if the base lock may be toggled (impossible in Watch Party / Broadcast). */
    val canToggleLockHere: Boolean get() = PlaybackPermissions.canToggleLock(ctx())

    /** Updates the video-derived lighting color and forwards it to optional light integrations. */
    internal fun updateAmbientLightColor(color: Int) {
        ambientLightColor = color
        DynamicDisplayLights.update(uuid, pos, color, isVideoStarted && !paused)
    }

    /** True if the base mode may be switched. */
    val canSetModeHere: Boolean get() = PlaybackPermissions.canSetMode(ctx())

    /** True if the local player may start a watch party here. */
    val canStartWatchPartyHere: Boolean get() = PlaybackPermissions.canStartWatchParty(ctx())

    /** True if the local player may close the active watch party. */
    val canCloseWatchPartyHere: Boolean get() = PlaybackPermissions.canCloseWatchParty(ctx())

    /** The lock the player actually sees: base lock, or forced on by Watch Party / Broadcast. */
    val effectiveLocked: Boolean get() = PlaybackPermissions.isEffectivelyLocked(effectiveMode, lockedForMe())

    /** Backing store for this display's GPU texture(s) and render types. */
    private val textureResource = DisplayTextureResource(uuid)

    /** The live RGBA texture, or `null` in YUV mode / before allocation. */
    val texture: DynamicTexture? get() = textureResource.texture

    /** Resource identifier of the live texture, or `null` before allocation. */
    val textureId: Identifier? get() = textureResource.textureId

    /** [RenderType] used to draw the live video frame, or `null` before allocation. */
    val renderType: RenderType? get() = textureResource.renderType

    /** True once either texture flavor (RGBA or YUV planes) is allocated and the screen can be drawn. */
    val hasTexture: Boolean get() = textureResource.hasTexture

    /** True when the GPU-side YUV path backs this display (brightness is applied in the shader). */
    val isYuvTexture: Boolean get() = textureResource.isYuv

    /** [RenderType] for the loading / error color quads (differs from [renderType] in YUV mode). */
    @Suppress("UNUSED")
    val fallbackRenderType: RenderType? get() = textureResource.fallbackRenderType

    // During a quality handoff the new decoder must target the pending (new-resolution) texture,
    // not the live one — otherwise its frames never match the staged texture and the display freezes.
    val textureWidth: Int get() = if (textureResource.hasPending) textureResource.pendingWidth else textureResource.width
    val textureHeight: Int get() = if (textureResource.hasPending) textureResource.pendingHeight else textureResource.height

    /** Aspect ratio of the decoded video content (width / height); `0.0` until the first frame. */
    @Volatile
    var videoContentAspect: Double = 0.0

    /** Pixel height of the decoded video content (e.g. 2160 for 4K); `0` until the first frame.
     *  Used by [createTexture] to allocate a texture large enough for the source even when the
     *  user's quality setting is lower (e.g. Auto → 1080p but the actual stream is 4K). */
    @Volatile
    var videoContentHeight: Int = 0

    /** User-set volume (`0.0`..`1.0`); writes apply the effective volume and persist the setting. */
    var volume: Float = savedSettings.volume
        set(value) {
            field = value
            applyEffectiveVolume()
            ClientSettingsStore.updateSettings(uuid, value, quality, brightness, muted, paused)
            DisplayRegistry.recordScreen(this)
        }

    /** Display brightness (`0`..`2`); writes push to the player and persist the setting. */
    var brightness: Float = savedSettings.brightness
        set(value) {
            field = value.coerceIn(0f, 2f)
            ClientSettingsStore.updateSettings(uuid, volume, quality, field, muted, paused)
            DisplayRegistry.recordScreen(this)
        }

    /** Video stretch mode (LETTERBOX / STRETCH / CROP); writes push to the player and persist the setting. */
    var stretchMode: StretchMode = StretchMode.parse(savedSettings.stretchMode)
        set(value) {
            field = value
            mediaPlayer?.setStretchMode(value)
            ClientSettingsStore.setStretchMode(uuid, value)
            DisplayRegistry.recordScreen(this)
        }

    /** Requested video quality; writes push the effective quality to the player and persist the setting. */
    var quality: VideoQuality = VideoQuality.parse(savedSettings.quality)
        set(value) {
            field = value
            mediaPlayer?.setQuality(effectiveQuality(value), userInitiated = qualityWriteIsViewerAction)
            ClientSettingsStore.updateSettings(uuid, volume, value, brightness, muted, paused)
            DisplayRegistry.recordScreen(this)
        }

    /** Set only for the duration of a [setQualityByViewer] write; see that method. Main thread only. */
    private var qualityWriteIsViewerAction = false

    /**
     * Applies a viewer-chosen [value]. Identical to assigning [quality], except the player is told the
     * change was asked for, so the UI may report it as being applied. Settings restores, server echoes
     * and the automatic distance ladder all assign [quality] directly and stay silent — otherwise every
     * video swap would flash an "applying quality" hint the viewer never triggered.
     */
    fun setQualityByViewer(value: VideoQuality) {
        qualityWriteIsViewerAction = true
        try {
            quality = value
        } finally {
            qualityWriteIsViewerAction = false
        }
    }

    private var audioTrackPreference: String? = savedSettings.audioTrackLang

    /** Requested audio track (resolved stream URL); the stable language/name preference is persisted. */
    var audioTrack: String = ""
        set(value) {
            field = value
            mediaPlayer?.setAudioTrack(value)
            val selected = audioTrackList.firstOrNull { it.url == value }
            audioTrackPreference = selected?.audioSelectionKey
            ClientSettingsStore.setAudioTrackLang(uuid, audioTrackPreference)
        }

    private var subtitleTrackPreference: String? = savedSettings.subtitleTrackLang.takeIf { savedSettings.subtitlesEnabled }
    private var subtitleSecondaryPreference: String? = savedSettings.subtitleSecondaryLang

    /** Subtitle track selection key, or null to turn subtitles off. */
    var subtitleTrack: String?
        get() = subtitleTrackPreference
        set(value) {
            subtitleTrackPreference = value
            mediaPlayer?.setSubtitleTracks(value, subtitleSecondaryPreference)
            ClientSettingsStore.setSubtitleTrackLang(uuid, value)
        }

    /** Optional secondary subtitle selection key rendered below the primary cue. */
    var subtitleSecondaryTrack: String?
        get() = subtitleSecondaryPreference
        set(value) {
            subtitleSecondaryPreference = value
            mediaPlayer?.setSubtitleTracks(subtitleTrackPreference, value)
            ClientSettingsStore.setSubtitleSecondaryLang(uuid, value)
        }

    /** Changes both subtitle selections in one generation, avoiding a transient second fetch. */
    fun setSubtitleTracks(primaryLanguage: String?, secondaryLanguage: String?) {
        subtitleTrackPreference = primaryLanguage
        subtitleSecondaryPreference = secondaryLanguage
        mediaPlayer?.setSubtitleTracks(primaryLanguage, secondaryLanguage)
        ClientSettingsStore.setSubtitleTrackLang(uuid, primaryLanguage)
        ClientSettingsStore.setSubtitleSecondaryLang(uuid, secondaryLanguage)
    }

    /** Broadcast pins to cap; otherwise applies distance steps. */
    private fun effectiveQuality(requested: VideoQuality = quality): VideoQuality {
        val base = if (qualityCap > 0) VideoQuality.Fixed(qualityCap) else requested
        return applyDistanceSteps(base)
    }

    /** How many rungs down [QUALITY_LADDER] the current distance has pushed the effective quality; 0 when close. */
    private var distanceQualitySteps = 0

    /** Re-derives distance quality steps and re-pushes if changed. */
    private fun updateDistanceQuality(fraction: Float) {
        var steps = distanceQualitySteps
        while (steps < DISTANCE_STEP_THRESHOLDS.size && fraction >= DISTANCE_STEP_THRESHOLDS[steps]) steps++
        while (steps > 0 && fraction < DISTANCE_STEP_THRESHOLDS[steps - 1] - DISTANCE_STEP_HYSTERESIS) steps--
        if (steps == distanceQualitySteps) return
        distanceQualitySteps = steps
        reloadQuality()
    }

    /** Moves [base] down [distanceQualitySteps] rungs in [QUALITY_LADDER]; a no-op at 0 steps. */
    private fun applyDistanceSteps(base: VideoQuality): VideoQuality {
        if (distanceQualitySteps <= 0) return base
        val baseHeight = base.targetHeight ?: DEFAULT_QUALITY
        val idx = QUALITY_LADDER.indexOfFirst { it <= baseHeight }.let { if (it < 0) QUALITY_LADDER.lastIndex else it }
        val target = QUALITY_LADDER[(idx + distanceQualitySteps).coerceAtMost(QUALITY_LADDER.lastIndex)]
        return VideoQuality.Fixed(target)
    }

    /** True once the controller has applied the screen's initial state to the current player. */
    internal val videoStarted: Boolean get() = media.videoStarted

    /** True while the pause left by a finished video is still unhandled (cleared on the next load). */
    private var pausedByEnded = false

    /** Local paused state (user intent / server-followed). */
    internal var paused: Boolean = savedSettings.paused
        set(value) {
            // Any fresh play state invalidates the "paused because the previous video ended" marker;
            // only an explicit pause can re-arm it (set by onPlaybackEnded).
            if (!value) pausedByEnded = false
            field = value
        }

    /** Temporary mute applied while the game window is unfocused; does not change [muted]. */
    private var focusMuted: Boolean = false

    /** Distance in blocks past which the display is unloaded; mirrors the client's own render distance option. */
    val renderDistance: Int get() = clientRenderDistanceBlocks()

    /** Last known playback position in nanoseconds, restored on reconnect. */
    var savedTimeNanos: Long = 0

    /** Tick counter throttling how often this LOCAL screen reports its position to the server. */
    private var positionReportTicks = 0

    /** Target of the most recent local seek while libvlc is still settling its clock. */
    @Volatile
    private var pendingPositionReportNanos = Long.MIN_VALUE

    /** Monotonic deadline through which a stale pre-seek clock must not be reported. */
    @Volatile
    private var pendingPositionReportUntilNanos = 0L

    /** Follows the server-authoritative timeline (Synced / Broadcast / watch party). */
    internal val timelineFollower = TimelineFollower(this)

    /** Owns the media player lifecycle (creation, swaps, teardown). */
    private val media = DisplayMediaController(this)

    /** Emits the local player's watch-party control intents. */
    private val watchPartyController = WatchPartyController(this)

    /** Pushes decoded frames into the GPU texture(s) on the render thread. */
    private val frameUploader = DisplayFrameUploader(uuid)

    /** The active media player, or `null` between videos. */
    private val mediaPlayer: MediaPlayer? get() = media.player

    /** Latest average RGB color sampled from the playing video for lighting integrations. */
    @Volatile
    var ambientLightColor: Int = 0
        private set

    /** Warm-parked out of render distance: decoder + audio open, instant resume. */
    @Volatile
    var isDormant: Boolean = false; private set

    /** [System.nanoTime] when the display entered warm park; used for TTL eviction. */
    private var dormantSinceNanos = 0L

    /** Manages the PiP / window / fullscreen popout for this display. */
    private val popoutManager = DisplayPopoutManager(this)

    /** The currently loaded video URL, or `null` when idle. */
    var videoUrl: String? = null; private set

    /** The URL that was loaded before [videoUrl] (used to release per-video scrub extractors). */
    var previousVideoUrl: String? = null; private set

    /** True while a client-side URL override is active (suppresses server URL changes). */
    private var clientUrlOverride: Boolean = false

    /** Cached [BlockPos] for the anchor, lazily rebuilt when [x]/[y]/[z] change. */
    @Transient
    private var blockPos: BlockPos? = null

    /** True once a frame uploaded; holds last frame across quality handoff. Reset by [createTexture]. */
    @Transient
    @Volatile
    private var hasEverRendered = false

    /** [System.nanoTime] of the first uploaded frame, driving to appear fade-in. `0` = none yet. */
    @Transient
    @Volatile
    private var firstFrameNanos = 0L

    /** True while waiting for the server's first timeline before showing the video (Synced / Broadcast / WP). */
    @Transient
    @Volatile
    private var waitingForInitialTimeline = false

    /** Timeline wait timeout tracker (self-heals stranded "Waiting..." on stale packet). */
    @Transient
    @Volatile
    private var waitingSinceNanos = 0L

    /** Re-checks initial timeline wait; self-clears on timeout. */
    private fun stillWaitingForInitialTimeline(): Boolean {
        if (waitingForInitialTimeline && waitingSinceNanos != 0L &&
            System.nanoTime() - waitingSinceNanos > WAITING_FOR_TIMELINE_TIMEOUT_NANOS
        ) {
            markInitialTimelineReady()
        }
        return waitingForInitialTimeline
    }

    /** Audio track / language of the current video, or `null` when idle. */
    var lang: String? = null; private set

    /** True once the video is effectively playing: not awaiting the initial timeline and a frame has filled. */
    val isVideoStarted: Boolean get() = !stillWaitingForInitialTimeline() && (hasEverRendered || mediaPlayer?.textureFilled() == true)

    /**
     * Last value of [isVideoStarted] that was published to the registry.
     *
     * `isVideoStarted` is a derived getter, so it flips between ticks (as soon as the first frame fills
     * or the initial timeline resolves) without anything telling the server. Folding the flip into
     * [tick] means the published display state follows the first frame instead of waiting for some
     * unrelated state change to piggyback on — upstream ab46074, fixes #268.
     */
    private var publishedVideoStarted = false

    /** Re-publishes this screen when [isVideoStarted] changes, so the server learns the video started. */
    private fun publishStartedFlip() {
        val started = isVideoStarted
        if (started == publishedVideoStarted) return
        publishedVideoStarted = started
        DisplayRegistry.recordScreen(this)
    }

    /** Marks that a frame has rendered, stamping the first-frame time so to appear fade-in can run. */
    private fun markRendered() {
        if (!hasEverRendered) firstFrameNanos = System.nanoTime()
        hasEverRendered = true
    }

    /** First-frame fade-in progress (0..1 eased); 1 = no fade or replay reappear. */
    internal fun appearProgress(): Float {
        val start = firstFrameNanos
        if (start == 0L || mediaPlayer?.isResumingFromReplay() == true) return 1f
        val dt = System.nanoTime() - start
        if (dt >= APPEAR_FADE_NANOS) return 1f
        val t = (dt.toFloat() / APPEAR_FADE_NANOS).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t) // Smoothstep
    }

    /** True while a PiP or window popout is open for this display. */
    val isPopoutActive: Boolean; get() = popoutManager.isActive

    /** True for a fullscreen broadcast's synthetic display. */
    var virtual: Boolean = false

    /** Anchor block position of the display (cached). */
    val pos: BlockPos; get() = blockPos ?: BlockPos(x, y, z).also { blockPos = it }

    // Resume position, not the raw clock: while a replay -> live bridge is mid-flight this reports the live
    // edge instead of the replay playhead, so unloading then (rapid leave / return) never regresses the
    // saved / captured position by the replay lead. Identical to the clock in normal playback.
    val currentTimeNanos: Long get() = mediaPlayer?.getResumePositionNanos() ?: 0L

    /** True when the current stream is a live broadcast (no seekable duration). */
    val isLive: Boolean get() = mediaPlayer?.isLive() == true

    /** Total duration of the current video in nanoseconds, or `0` if unknown / live. */
    val mediaPlayerDurationNanos: Long get() = mediaPlayer?.getDuration() ?: 0L

    /** Raw stream URL for seek-bar scrub-preview frame extraction; null for live/unresolved. */
    val scrubPreviewRawUrl: String? get() = mediaPlayer?.capturedStreamRawUrl()

    /** Delivered video FPS for the debug label (0 when idle); only meaningful with -Ddreamdisplaysx.debugFps. */
    val videoFps: Double get() = mediaPlayer?.currentVideoFps() ?: 0.0

    /** Current stream description (codec/resolution/source fps) for the F3 debug screen; null when idle. */
    val streamInfo: String? get() = mediaPlayer?.currentStreamInfo()

    /** Frame-interval "min/avg/max ms" of vout displays for the F3 debug screen; null when idle. */
    val frameIntervalInfo: String? get() = mediaPlayer?.frameIntervalInfo()

    /** Whether scrub previews for this display must seek by decoding forward; see `MediaStream.seekByDecoding`. */
    val scrubPreviewSeeksByDecoding: Boolean get() = mediaPlayer?.capturedStreamSeeksByDecoding() == true

    /** Pixel heights of the qualities available for the current video. */
    val qualityList: List<Int>
        get() = mediaPlayer?.getAvailableQualities() ?: emptyList()

    /** Subtitle tracks available for the current video. */
    val subtitleTrackList: List<SubtitleTrack>
        get() = mediaPlayer?.getAvailableSubtitleTracks() ?: emptyList()

    /** Language of the currently selected subtitle track, or null when subtitles are off. */
    val currentSubtitleLang: String?
        get() = mediaPlayer?.getCurrentSubtitleLang()
            ?: subtitleTrackList.firstOrNull { it.selectionKey == subtitleTrack }?.language

    /** Stable key of the selected subtitle rendition, used to distinguish same-language tracks. */
    val currentSubtitleSelectionKey: String?
        get() = mediaPlayer?.getCurrentSubtitleSelectionKey() ?: subtitleTrack

    /** Stable key of the optional secondary subtitle rendition. */
    val currentSubtitleSecondarySelectionKey: String?
        get() = mediaPlayer?.getCurrentSubtitleSecondarySelectionKey() ?: subtitleSecondaryTrack

    /** True while this viewer has subtitles enabled. */
    val subtitlesEnabled: Boolean
        get() = mediaPlayer?.isSubtitlesEnabled()
            ?: (subtitleTrack != null && subtitleTrackList.any { it.selectionKey == subtitleTrack })

    /** Subtitle text active at the current playback position, including bilingual text. */
    val currentSubtitleText: String?
        get() = mediaPlayer?.getCurrentSubtitleText()

    /** Audio tracks available for the current video (more than one only when the provider exposes dubs). */
    val audioTrackList: List<MediaStream>
        get() = mediaPlayer?.getAvailableAudioTracks() ?: emptyList()

    /** Resolved URL of the audio track currently playing, or empty before a stream has resolved. */
    val currentAudioTrackUrl: String
        get() = mediaPlayer?.getCurrentAudioTrack() ?: ""

    /** True while an audio-track switch is in flight; the audio can lag the picked track by a few seconds. */
    val isSwitchingAudioTrack: Boolean
        get() = mediaPlayer?.isSwitchingAudioTrack() == true

    /** True while a quality change is still being applied; the new resolution lands a few seconds later. */
    val isApplyingQuality: Boolean
        get() = mediaPlayer?.isApplyingQuality() == true

    init {
        // Ask the server for the current timeline / session; it replies only if it has one
        sendRequestSyncPacket()
    }

    /** Loads a new video from [videoUrl], preserving the current paused state. */
    fun loadVideo(videoUrl: String, lang: String) {
        if (!clientUrlOverride) ClientSettingsStore.setUrlOverride(uuid, null, null)
        // A pause left over from the previous video reaching its natural end is not user intent:
        // the new video must autoplay instead of inheriting the ended-pause and sitting frozen
        // on its first frame. (An explicit user pause is preserved, as before.)
        if (pausedByEnded) paused = false
        loadVideoInternal(videoUrl, lang, true)
    }

    /** Re-attempts current video after failure; purely local, no server packet. */
    fun retryVideo() {
        val url = videoUrl ?: return
        lastRetryMark = TimeSource.Monotonic.markNow()
        loadVideoInternal(url, lang ?: "", preservePausedState = true)
    }

    /** Requests a server-authoritative video change from a picked suggestion. */
    fun playSuggestedVideo(videoUrl: String, lang: String): Boolean {
        if (!canSetVideoHere) return false
        clientUrlOverride = false
        ClientSettingsStore.setUrlOverride(uuid, null, null)
        if (!com.dreamdisplaysx.platform.client.render.ReplayModCompat.isReplayActive) {
            com.dreamdisplaysx.platform.client.render.ReplayModCompat.recordActionPayload("video", uuid, videoUrl)
        }
        Initializer.sendPacket(SetVideo(uuid, videoUrl, lang))
        return true
    }

    /** Internal loader: delegates the player swap to the [media] controller. */
    private fun loadVideoInternal(videoUrl: String, lang: String, preservePausedState: Boolean) {
        media.load(videoUrl, lang, preservePausedState)
    }

    /** Restarts a playlist item whose URL is unchanged, using the server's new playback generation. */
    internal fun replayPlaylistItem(videoUrl: String, lang: String) {
        if (this.videoUrl != videoUrl || this.lang != lang) return
        pausedByEnded = false
        paused = false
        savedTimeNanos = 0L
        media.load(videoUrl, lang, preservePausedState = false, forceReload = true)
        if (requiresServerTimeline()) sendRequestSyncPacket()
    }

    /** Records the new [videoUrl] and [lang] when the media controller swaps players. */
    internal fun onVideoSwapped(videoUrl: String, lang: String) {
        previousVideoUrl = this.videoUrl
        this.videoUrl = videoUrl
        this.lang = lang
        savedTimeNanos = 0L
        waitingForInitialTimeline = requiresServerTimeline()
        waitingSinceNanos = if (waitingForInitialTimeline) System.nanoTime() else 0L
    }
    /** True while the screen is holding back the picture until the server's first timeline arrives. */
    internal val isWaitingForInitialTimeline: Boolean get() = stillWaitingForInitialTimeline()

    /** Clears the initial-timeline gate so the video may render. */
    internal fun markInitialTimelineReady() {
        waitingForInitialTimeline = false
        waitingSinceNanos = 0L
    }

    /** Primes the player to begin at [positionNanos] so the first frame lands on the synced position. */
    internal fun primeTimelineStart(positionNanos: Long, advancing: Boolean = false) {
        mediaPlayer?.primeStartPosition(positionNanos.coerceAtLeast(0L), advancing)
    }

    /** Drops the rendered frame so the screen re-fades in after a timeline-driven seek. */
    internal fun clearRenderedFrameForTimeline() {
        hasEverRendered = false
        firstFrameNanos = 0L
        mediaPlayer?.clearFrame()
    }

    /** True when the current mode takes its timeline from the server (Synced / Broadcast / watch party). */
    private fun requiresServerTimeline(): Boolean =
        mode == PlaybackMode.SYNCED || mode == PlaybackMode.BROADCAST || watchParty != null

    /** Sizes the GPU texture buffers for the current dimensions and quality before the first frame. */
    internal fun prepareTextureDimensions() {
        textureResource.prepareDimensions(width, height, effectiveTextureHeight(), videoContentAspect)
    }

    /** Re-attaches the popout sink chain to a freshly created [player]. */
    internal fun attachPopout(player: MediaPlayer) {
        popoutManager.attachTo(player) { videoContentAspect }
    }

    /** Attaches or clears the menu preview raw-frame sink on the current player. */
    fun setPreviewFrameSink(sink: ((ByteBuffer, Int, Int, UploadPixelFormat) -> Unit)?) {
        mediaPlayer?.setPreviewSink(
            if (sink == null) null else { buf, w, h, fmt -> sink(buf, w, h, fmt.toUploadFormat()) },
        )
    }

    /** Lazily created menu-preview texture, kept alive across menu close/reopen (see [PreviewFrameTexture]). */
    @Transient
    private var previewFrameCache: PreviewFrameTexture? = null

    /** The display's persistent preview texture, created on first use and released in [unregister]. */
    internal fun previewFrameTexture(): PreviewFrameTexture =
        previewFrameCache ?: PreviewFrameTexture(uuid).also { previewFrameCache = it }

    @Transient
    private var subtitleOverlayCache: SubtitleOverlayTexture? = null

    internal fun subtitleOverlayTexture(): SubtitleOverlayTexture =
        subtitleOverlayCache ?: SubtitleOverlayTexture().also { subtitleOverlayCache = it }

    @Transient
    private var danmakuControllerCache: ClientDanmakuController? = null

    /** The per-display Bilibili danmaku controller, created on first use and released in [unregister]. */
    internal fun danmakuController(): ClientDanmakuController =
        danmakuControllerCache ?: ClientDanmakuController(this).also { danmakuControllerCache = it }

    /** Updates position, dimensions, and video URL from an incoming [DisplayInfo] packet. */
    fun updateData(packet: DisplayInfo) {
        virtual = packet.virtual
        // The server re-sends DisplayInfo for every in-range display once a second (the timeline
        // broadcast tick). Forgetting the client's own discovery on every one of those packets throws
        // away a hull the player is already riding: the probe rediscovers it, the next packet clears it
        // again, and the log fills with `-> ship 0` once a second while the picture flickers between
        // the hull and the old world position. That was exactly the 1.10.8.2 report. A discovery only
        // becomes stale when the anchor really moves, so compare first and reset only then.
        val anchorChanged = ShipAnchorDetectPolicy.anchorMoved(x, y, z, shipId, packet.x, packet.y, packet.z, packet.shipId)
        x = packet.x
        y = packet.y
        z = packet.z
        blockPos = null
        if (anchorChanged) {
            // The display moved or was re-stamped, so a previously discovered structure id belongs to
            // whatever used to be at these coordinates. Keeping it would draw the picture against the
            // wrong hull; forgetting it costs one probe on the next frame.
            detectedShipId = 0L
            detectedCorrection = null
            discoveryLogged = false
            lastProbeTick = ShipAnchorDetectPolicy.NEVER_PROBED
        }
        facing = FacingUtil.fromPacket(packet.facing.toByte()).toDisplayFacing()
        rotation = DisplayRotation.fromQuarterTurns(packet.rotation)
        width = packet.width
        height = packet.height
        depth = packet.depth.coerceAtLeast(1)
        conforming = packet.conforming
        shipId = packet.shipId

        val nextMode = if (packet.mode == PlaybackMode.LOCAL.wire && packet.isSync) {
            PlaybackMode.SYNCED
        } else {
            PlaybackMode.fromWire(packet.mode)
        }
        mode = nextMode

        qualityCap = packet.qualityCap
        isLocked = packet.isLocked
        access = DisplayAccess.fromWire(packet.access)
        inRegion = packet.inRegion
        viewerInRegion = packet.viewerInRegion
        scheduledStartEpochMillis = packet.scheduledStartEpochMillis
        scheduledAction = packet.scheduledAction
        owner = Minecraft.getInstance().player?.gameProfile?.id?.toString() == packet.ownerId.toString()

        // Server-persisted seek position: apply it when the URL is unchanged so playback resumes there.
        // A VOD-tail position must never be re-applied: the server persists the last reported position
        // and re-broadcasts it, and re-stamping the tail here re-arms the cold-start guard on every
        // broadcast (the replay loop).
        if (packet.positionNanos > 0 && packet.url == videoUrl && !isTailResumePosition(packet.positionNanos)) {
            savedTimeNanos = packet.positionNanos
        }

        if (videoUrl != packet.url || lang != packet.lang) {
            val previousUrl = videoUrl
            if (clientUrlOverride && canSetVideoHere) return
            if (clientUrlOverride) {
                clientUrlOverride = false
                ClientSettingsStore.setUrlOverride(uuid, null, null)
            }

            val ds = ClientSettingsStore.getSettings(uuid)
            val override = ds.urlOverride

            if (!override.isNullOrEmpty() && canSetVideoHere) {
                clientUrlOverride = true
                val overrideLang = ds.langOverride ?: packet.lang
                paused = false
                if (override != previousUrl) savedTimeNanos = 0L
                loadVideo(override, overrideLang)
                return
            } else if (!override.isNullOrEmpty()) {
                ClientSettingsStore.setUrlOverride(uuid, null, null)
            }

            paused = false
            if (packet.url != previousUrl) savedTimeNanos = 0L
            loadVideo(packet.url, packet.lang)
            sendRequestSyncPacket()
        }
    }

    /** Sends a [RequestSync] packet to ask the server for the current playback state. */
    private fun sendRequestSyncPacket() {
        Initializer.sendPacket(RequestSync(uuid))
    }


    /** Applies the authoritative server timeline: matches pause state and corrects drift. */
    fun updateData(packet: DisplaySync) {
        if (watchParty != null) return
        timelineFollower.apply(packet.currentTimeMs, packet.serverTimeMs, packet.isPaused, packet.loop)
    }

    /** True when the server advertises authoritative v2 timeline metadata. */
    private fun usesV2Timeline(): Boolean =
        ClientPacketManager.serverSnapshot.hasFeature(ServerFeature.MODES)

    /** Applies watch-party snapshot: tracks session, loads host video, follows timeline. */
    fun updateWatchParty(packet: WatchPartyState) {
        if (packet.sessionId.isEmpty()) {
            watchParty = null
            localWatchPartyReady = false
            sendRequestSyncPacket() // Pull the base-mode timeline back
            return
        }
        if (watchParty?.sessionId != packet.sessionId) localWatchPartyReady = false
        val localId = Minecraft.getInstance().player?.gameProfile?.id
        val state = WatchPartySessionState.fromWire(packet.state)
        watchParty = WatchPartySession(
            sessionId = packet.sessionId,
            state = state,
            isHost = localId != null && localId == packet.hostId,
            hostName = packet.hostName,
            readyCount = packet.readyCount,
            nearbyCount = packet.nearbyCount,
            positionMs = packet.positionMs,
            // Both stamps are server-time, so this is immune to client / server wall-clock skew
            countdownRemainingMs = (packet.countdownStartEpochMs - packet.serverTimeMs)
                .takeIf { state == WatchPartySessionState.COUNTDOWN && it > 0 },
        )

        if (packet.url.isNotEmpty() && packet.url != videoUrl) loadVideo(packet.url, packet.lang)

        when (state) {
            WatchPartySessionState.PLAYING, WatchPartySessionState.PAUSED ->
                timelineFollower.apply(packet.positionMs, packet.serverTimeMs, packet.paused, loop = false)

            else -> if (!isPaused && videoStarted) applyServerPaused(true)
        }
    }

    /** Forces the pause state and starts playback; used by the sync controller before the video has started. */
    internal fun beginPlaybackPaused(desiredPaused: Boolean) {
        paused = desiredPaused
        startVideo()
    }

    /** True if the media player's playback clock is currently advancing. */
    internal fun isClockRunning(): Boolean = mediaPlayer?.isClockRunning() == true

    /** True while a seek task is currently queued or running on the media player. */
    internal fun isMediaSeeking(): Boolean = mediaPlayer?.isSeeking() == true

    /** Monotonic timestamp when the most recent seek task finished (0 = none). */
    internal fun lastMediaSeekCompletedNanos(): Long = mediaPlayer?.lastSeekCompletedNanos() ?: 0L

    /** The current media/player generation, used by the sync controller to detect stale video swaps. */
    internal val mediaGeneration: Long get() = media.generationNow

    /** Recreates the GPU texture (e.g. after a resolution change). */
    fun reloadTexture() = createTexture()

    /** Pushes the current quality setting to the media player (clamped to [qualityCap]). */
    fun reloadQuality() {
        mediaPlayer?.setQuality(effectiveQuality())
    }

    /** Returns true if [pos] falls within the screen's block bounding box. */
    fun isInScreen(pos: BlockPos): Boolean =
        DisplayGeometry.isInBounds(pos, x, y, z, width, height, facing)

    /**
     * Shortest distance from the player's block to this screen, honouring a ship anchor.
     *
     * A display on a Valkyrien Skies ship stores structure-space coordinates, so comparing them with a
     * world position directly would report any ship that has moved as "far away" and unload a screen
     * the player is standing in front of. When the anchor resolves, the observer is mapped back into
     * structure space first. When it does not (mod absent, ship not loaded yet) the plain block
     * comparison stays in place, which is exactly the old behaviour.
     */
    fun getDistanceToScreen(pos: BlockPos): Double =
        DisplayGeometry.distanceToOnShip(
            pos.x.toDouble(), pos.y.toDouble(), pos.z.toDouble(),
            shipTransformOrIdentity(), x, y, z, width, height, facing,
        )

    /** The live structure transform, or identity for a world-anchored screen. */
    private fun shipTransformOrIdentity(): AffineTransform = anchoredTransform

    /**
     * Where a look ray from ([originX], [originY], [originZ]) along ([dirX], [dirY], [dirZ]) enters
     * this screen's box, in world space, or `null` when it misses.
     *
     * Runs through [DisplayGeometry.rayHitOnShip] with [shipTransformOrIdentity], so a hull-anchored
     * screen is tested in structure space through the same matrix the renderer draws with — a
     * world-space `Level.clip` cannot find blocks that were moved into the shipyard. For a
     * world-anchored screen the transform is identity, so the slab test is an exact block-box test.
     */
    fun rayHit(
        originX: Double, originY: Double, originZ: Double,
        dirX: Double, dirY: Double, dirZ: Double,
        maxDistance: Double,
    ): BoxRayHit? = DisplayGeometry.rayHitOnShip(
        originX, originY, originZ, dirX, dirY, dirZ,
        shipTransformOrIdentity(), x, y, z, width, height, facing, depth, maxDistance,
    )

    /**
     * The structure transform to draw this display with, or [AffineTransform.IDENTITY].
     *
     * Normally that is just the live ship-to-world matrix. It is composed with the discovery-time
     * correction when the stored coordinates are world space — the case where the display was built
     * on loose blocks and assembled into a hull afterwards, which the server could not stamp. Then the
     * correct mapping is `shipToWorld_now * worldToShip_then`, which applies the structure once and
     * starts as the identity, so the picture stays exactly where the player left it and only starts
     * following the hull once the hull moves.
     *
     * Every reader goes through this one property (renderer, depth/visibility checks, acoustics) so
     * the correction cannot be applied on one path and forgotten on another.
     */
    val anchoredTransform: AffineTransform
        get() {
            val id = anchoredShipId
            if (id <= 0L) return AffineTransform.IDENTITY
            // The facade routes the id to whichever physics mod stamped it, so nothing here has to
            // know whether this display rides a Valkyrien Skies ship or a Sable sub-level.
            val live = StructureClientCompat.transformFor(id)
            return StructureClientCompat.correctedTransform(live, detectedCorrection)
        }

    /** Whether this screen rides a structure whose transform is currently resolvable. */
    val isOnLoadedShip: Boolean
        get() = anchoredShipId > 0L && !anchoredTransform.isIdentity

    /**
     * Builds the world-space planar sound source fed to the acoustics engine (see [tick]).
     *
     * A ship-anchored display stores structure-space coordinates, so the plane has to be mapped into
     * the world before it reaches the acoustic mixer — otherwise the sound stays behind at the
     * shipyard while the hull (and the visible picture) sails away. Both the centre and the three
     * basis axes go through the same transform; the axes use the no-translation variant, which
     * renormalises so a scaled structure does not distort the plane's extent.
     */
    private fun toSourcePlane(): SourcePlane {
        val pose = DisplayGeometry.worldPose(x, y, z, width, height, facing)
        val transform = anchoredTransform
        if (transform.isIdentity) return pose.toSourcePlane(width, height)

        val centre = transform.transformPoint(pose.centerX, pose.centerY, pose.centerZ)
        val normal = transform.transformDirection(pose.normalX, pose.normalY, pose.normalZ)
        val uAxis = transform.transformDirection(pose.uAxisX, pose.uAxisY, pose.uAxisZ)
        val vAxis = transform.transformDirection(pose.vAxisX, pose.vAxisY, pose.vAxisZ)
        return SourcePlane(
            centre[0], centre[1], centre[2],
            normal[0], normal[1], normal[2],
            uAxis[0], uAxis[1], uAxis[2],
            vAxis[0], vAxis[1], vAxis[2],
            width.toDouble(), height.toDouble(),
        )
    }

    /** Packing step shared by the paired and the structure-space path, so both stay in sync. */
    private fun ScreenPose.toSourcePlane(width: Int, height: Int): SourcePlane = SourcePlane(
        centerX, centerY, centerZ,
        normalX, normalY, normalZ,
        uAxisX, uAxisY, uAxisZ,
        vAxisX, vAxisY, vAxisZ,
        width.toDouble(), height.toDouble(),
    )

    /** Uploads the latest decoded frame to the GPU texture(s). Called on the render thread once per frame. */
    fun fitTexture() {
        val mp = mediaPlayer ?: return
        frameUploader.upload(mp, textureResource, ::markRendered)
    }

    /** Renders frame to popout; call after all Minecraft / mod rendering to avoid GL-context corruption. */
    fun renderPopout() {
        popoutManager.renderFrame()
    }

    /** Passes [volume] directly to the media player without persisting to settings. */
    fun setVideoVolume(volume: Float) {
        mediaPlayer?.setVolume(volume)
    }

    /** Applies effective volume (0 if muted/unfocused, else user volume). */
    internal fun applyEffectiveVolume() {
        val global = runCatching {
            com.dreamdisplaysx.platform.client.managers.ClientStateManager.config.globalAudioMultiplier
        }.getOrDefault(1.0).coerceIn(0.0, 2.0)
        setVideoVolume(if (muted || focusMuted) 0f else (volume * global).toFloat())
    }

    /** Opens or focuses the `GLFW` window mode. Closes PiP if active. */
    fun activateWindowMode() {
        if (!canPopoutHere) return
        val mp = mediaPlayer ?: return
        popoutManager.activateWindowMode(mp, textureWidth, textureHeight) { videoContentAspect }
    }

    /** Shows the in-game PiP overlay at [corner]. Closes window mode if active. */
    fun activatePipMode(corner: PipCorner = PipCorner.BOTTOM_RIGHT) {
        if (!canPopoutHere) return
        val mp = mediaPlayer ?: return
        popoutManager.activatePipMode(mp, corner) { videoContentAspect }
    }

    /** Closes whichever popout mode is active. */
    fun deactivatePopout() {
        popoutManager.deactivate(mediaPlayer)
    }

    /** Whether the active fullscreen overlay should stay open (re-showing) past the video's end instead of auto-closing. */
    private var fullscreenLoop = false

    /** Last applied fullscreen state; survives server switch but not display re-creation. */
    @Volatile
    internal var lastFullscreenState: FullscreenState? = null

    /** Shows this display's video as a fullscreen overlay in [mode]. Closes PiP if active. */
    fun activateFullscreenMode(
        mode: FullscreenMode = FullscreenMode.STANDARD,
        forced: Boolean = false,
        sessionId: String? = null,
        loop: Boolean = false,
    ) {
        if (!canPopoutHere && !forced) return
        val mp = mediaPlayer ?: return
        fullscreenLoop = loop
        popoutManager.activateFullscreenMode(mp, mode, forced, sessionId) { videoContentAspect }
    }

    /** Closes the fullscreen overlay, keeping other popout surfaces alive. */
    fun deactivateFullscreen() {
        popoutManager.deactivateFullscreen(mediaPlayer)
    }

    /** Swaps fullscreen to non-interactive PiP (forced-broadcast Esc behavior). */
    fun minimizeFullscreenToPip() {
        popoutManager.minimizeFullscreenToPip(mediaPlayer, interactive = false)
    }

    /** True while this display is shown in the fullscreen overlay. */
    val isFullscreenActive: Boolean get() = popoutManager.isFullscreenActive

    /** Whether the active fullscreen presentation should loop when its video ends. */
    internal fun shouldLoopFullscreen(): Boolean = fullscreenLoop

    /**
     * Whether the media player should replay the current VOD when it reaches the end.
     * A looping fullscreen overlay replays on purpose (its own loop flag). A plain wall display
     * without a queue keeps the upstream TV-loop behavior. An enabled playlist owns the end
     * behavior instead: EOS must fire [onPlaybackEnded] so the queue can advance (CONTINUE /
     * LOOP_CURRENT) or hold the last frame (PAUSE) rather than replaying the same item forever.
     */
    internal fun shouldLoopOnEnd(): Boolean {
        if (isFullscreenActive) return fullscreenLoop
        val state = PlaylistStateStore.stateOf(uuid)
        return state == null || !state.enabled
    }

    /** Re-applies stable viewer track preferences after a resolver refresh. */
    internal fun restoreTrackPreferences() {
        val preferredAudio = audioTrackPreference
        if (!preferredAudio.isNullOrBlank()) {
            audioTrackList.firstOrNull { it.matchesAudioPreference(preferredAudio) }
                ?.let { if (it.url != currentAudioTrackUrl) audioTrack = it.url }
        }
        val preferredSubtitle = subtitleTrack
        if (!preferredSubtitle.isNullOrBlank() && subtitleTrackList.isNotEmpty()) {
            mediaPlayer?.setSubtitleTracks(preferredSubtitle, subtitleSecondaryTrack)
        }
    }

    /** Applies volume, brightness, and paused state to the media player, then seeks to the saved position. */
    fun startVideo() = media.start()

    /** Whether playback is currently paused. */
    val isPaused: Boolean get() = paused

    /** Applies a recorded ReplayMod action without permissions, network packets, or marker recursion. */
    internal fun applyReplayAction(action: String, payload: String) {
        when (action) {
            "pause" -> applyPausedLocal(true)
            "resume" -> applyPausedLocal(false)
            "seek" -> payload.toLongOrNull()?.let { mediaPlayer?.seekTo(it * 1_000_000L, false) }
            "video" -> if (payload.isNotBlank()) loadVideoInternal(payload, lang ?: "", true)
            "open" -> DisplayMenu.open(this)
            "close" -> {
                val screen = MinecraftScreenUtil.currentScreen(Minecraft.getInstance())
                if (screen is DisplayMenu && screen.displayScreen === this) screen.onClose()
            }
        }
    }

    /** User intent to pause / resume: applied locally for instant feedback and emitted upstream. */
    fun setPaused(paused: Boolean) {
        if (!canControlPlayback) return
        if (!com.dreamdisplaysx.platform.client.render.ReplayModCompat.isReplayActive) {
            com.dreamdisplaysx.platform.client.render.ReplayModCompat.recordAction(if (paused) "pause" else "resume", uuid)
        }
        applyPausedLocal(paused)
        emitPlaybackIntent(if (paused) PlaybackAction.PAUSE else PlaybackAction.PLAY)
    }

    /** Applies the server's pause state without emitting any upstream intent (timeline-follower path). */
    internal fun applyServerPaused(paused: Boolean) = applyPausedLocal(paused)

    /** Toggles the local player's pause state and persists it; never touches the network. */
    private fun applyPausedLocal(paused: Boolean) {
        if (!videoStarted) {
            this.paused = paused
            DisplayRegistry.recordScreen(this)
            waitForMFInit { startVideo() }
            return
        }
        if (this.paused == paused) return
        this.paused = paused
        if (paused) mediaPlayer?.pause() else mediaPlayer?.play()
        ClientSettingsStore.updateSettings(uuid, volume, quality, brightness, muted, paused)
        DisplayRegistry.recordScreen(this)
    }

    /** Marks a local VOD as finished without emitting playback commands upstream; also auto-closes a non-looping fullscreen overlay. */
    internal fun onPlaybackEnded(positionNanos: Long, playbackGeneration: Long = mediaGeneration) {
        // The callback is bounced through Minecraft.execute, so a retired player's runnable may run
        // after a newer video has already replaced the screen state. Reject it before touching
        // fullscreen, resume, or playlist state.
        if (playbackGeneration != mediaGeneration) return
        if (isFullscreenActive && !fullscreenLoop) deactivateFullscreen()

        if (effectiveMode != PlaybackMode.LOCAL) return
        // Never persist the tail as a resume point: the next start would immediately reach EOS and
        // re-enter the replay loop. Reset to the beginning instead.
        val duration = mediaPlayerDurationNanos
        savedTimeNanos = if (duration > 0L && isTailResumePosition(positionNanos, duration)) 0L
        else positionNanos.coerceAtLeast(0L)
        // LOCAL playlist auto-advance: an enabled queue moves on at EOS (the server's NEXT handler
        // wraps under LOOP_CURRENT and rejects a CONTINUE overrun). Only the owner's / an admin's
        // NEXT passes the server gate, so several viewers hitting EOS together cannot double-advance.
        if (advanceLocalPlaylistOnEnd()) return
        if (paused) return
        // Mark WHY we are pausing: a natural end is not user intent, so the next video load
        // (playlist advance, suggestion, ...) clears it via the paused setter and autoplays.
        pausedByEnded = true
        paused = true
        ClientSettingsStore.updateSettings(uuid, volume, quality, brightness, muted, paused)
        DisplayRegistry.recordScreen(this)
    }

    /**
     * Sends [com.dreamdisplaysx.api.playback.model.PlaylistCommandAction.NEXT] for an enabled LOCAL
     * queue whose end behavior advances on completion. Returns true when the advance was handed to
     * the server (which broadcasts the new video through the normal set-video path); false lets the
     * caller fall through to the ended-pause.
     */
    private fun advanceLocalPlaylistOnEnd(): Boolean {
        // A looping fullscreen overlay replays one video on purpose; the queue must not hijack it.
        if (isFullscreenActive && fullscreenLoop) return false
        val state = PlaylistStateStore.stateOf(uuid) ?: return false
        if (!state.enabled) return false
        val behavior = PlaylistEndBehavior.fromWire(state.endBehavior)
        if (behavior == PlaylistEndBehavior.PAUSE) return false
        val index = state.currentIndex
        val currentItem = state.items.getOrNull(index) ?: return false
        // A delayed EOS callback from an old player must not advance a newer queue item.
        if (currentItem.pending || currentItem.url != videoUrl || currentItem.lang != lang) return false
        val hasNextPlayable = when (behavior) {
            PlaylistEndBehavior.CONTINUE -> state.items.drop(index + 1).any { !it.pending }
            PlaylistEndBehavior.LOOP_CURRENT -> state.items.any { !it.pending }
            PlaylistEndBehavior.PAUSE -> false
        }
        // Avoid sending a command that the server must reject when every remaining row is pending.
        if (!hasNextPlayable) return false
        PlaylistStateStore.send(
            uuid,
            PlaylistCommandAction.NEXT.wire,
            expectedPlayRevision = state.playRevision,
            expectedItemId = currentItem.itemId,
        )
        return true
    }

    /** Emits the upstream intent for the current mode (no-op for Local / Broadcast / non-host). */
    private fun emitPlaybackIntent(action: PlaybackAction, positionMs: Long = currentTimeNanos / 1_000_000L) {
        when (effectiveMode) {
            PlaybackMode.SYNCED -> Initializer.sendPacket(PlaybackCommand(uuid, action.wire, positionMs))
            PlaybackMode.WATCH_PARTY -> if (watchParty?.isHost == true)
                Initializer.sendPacket(WatchPartyControl(uuid, action.toWatchPartyAction().wire, positionMs))

            else -> {}
        }
    }

    /** Maps a generic playback action onto its watch-party equivalent. */
    private fun PlaybackAction.toWatchPartyAction(): WatchPartyAction = when (this) {
        PlaybackAction.PLAY -> WatchPartyAction.RESUME
        PlaybackAction.PAUSE -> WatchPartyAction.PAUSE
        PlaybackAction.SEEK -> WatchPartyAction.SEEK
        PlaybackAction.RESTART -> WatchPartyAction.RESTART
    }

    /** Drops a seek target that belongs to a previous video before a new player is installed. */
    internal fun clearPendingPositionReport() {
        pendingPositionReportNanos = Long.MIN_VALUE
        pendingPositionReportUntilNanos = 0L
    }

    /** Seeks [seconds] seconds relative to the current playback position (negative = backward). */
    fun seekVideoRelative(seconds: Double) {
        if (!canSeekHere) return
        val mp = mediaPlayer ?: return
        if (mp.canSeek()) {
            val targetMs = (mp.getCurrentTime() / 1_000_000L + (seconds * 1000.0).toLong()).coerceAtLeast(0L)
            if (!com.dreamdisplaysx.platform.client.render.ReplayModCompat.isReplayActive) {
                com.dreamdisplaysx.platform.client.render.ReplayModCompat.recordAction("seek", uuid, targetMs)
            }
            mp.seekRelative(seconds)
        }
    }

    /** Seeks to an absolute position [nanos] without firing the sync event (used for incoming sync packets). */
    internal fun seekVideoTo(nanos: Long) {
        val mp = mediaPlayer ?: return
        if (mp.canSeek()) mp.seekTo(nanos, false)
    }

    /** Seeks to [ms] and fires the seek event so [afterSeek] emits the intent upstream (Synced / WP host). */
    fun seekToMillis(ms: Long) {
        if (!canSeekHere) return
        if (!com.dreamdisplaysx.platform.client.render.ReplayModCompat.isReplayActive) {
            com.dreamdisplaysx.platform.client.render.ReplayModCompat.recordAction("seek", uuid, ms)
        }
        val mp = mediaPlayer ?: return
        if (mp.canSeek()) mp.seekTo(ms * 1_000_000L, true)
    }

    /** Stops the media player, releases GPU texture, closes any popout, and closes the display menu if open. */
    fun unregister() {
        DynamicDisplayLights.remove(uuid)
        captureReplayCache()
        val currentPlayer = media.shutdown()
        popoutManager.unregister(currentPlayer)
        // Non-blocking: this runs on the client tick / render thread, and libvlc's synchronous stop
        // waits on the input / vout / aout worker threads (seconds behind a throttled CDN edge), which
        // froze the game on every display unload. stopAsync pauses the native players immediately
        // (so no further frames reach the texture being released below) and tears them down off-thread.
        currentPlayer?.stopAsync()

        textureResource.releaseAsync()
        previewFrameCache?.closeAsync()
        previewFrameCache = null
        subtitleOverlayCache?.dispose()
        subtitleOverlayCache = null
        danmakuControllerCache?.dispose()
        danmakuControllerCache = null

        val mc = Minecraft.getInstance()
        val screen = MinecraftScreenUtil.currentScreen(mc)
        if (screen is DisplayMenu && screen.displayScreen === this) screen.onClose()
    }

    /**
     * Synchronously stops this display's media player. SHUTDOWN ONLY: libvlc's stop blocks until its
     * input / vout / aout threads have finished, so this must never run on the client tick thread
     * during normal play ([unregister] uses the async path for that reason). It exists because the
     * async teardown queued by [unregister] can be dropped once the client executors are shut down,
     * which left a display's audio playing after the world was closed.
     */
    internal fun stopMediaBlocking() {
        runCatching { media.shutdown()?.stop() }
    }

    /** Captures a native replay snapshot before a local display is softly unloaded. */
    private fun captureReplayCache() {        if (mode != PlaybackMode.LOCAL || watchParty != null || isLive) return
        val url = videoUrl ?: return
        val mp = mediaPlayer ?: return
        val position = currentTimeNanos
        val started = System.nanoTime()
        val snapshot = mp.captureReplaySnapshot() ?: return
        val audioPcm = mp.captureReplayAudio()
        val prepared = mp.capturePreparedMedia()
        DisplayReplayCache.put(uuid, url, position, snapshot, audioPcm, prepared)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000.0
        logger.debug(
            "{} captured replay snapshot bytes={} audioPcm={}B at {} ms in {} ms.",
            uuid,
            snapshot.size,
            audioPcm?.size ?: 0,
            "%.1f".format(position / 1_000_000.0),
            "%.1f".format(elapsedMs)
        )
    }

    /** Mutes or unmutes the screen; no-op if already in the requested state. */
    fun mute(status: Boolean) {
        if (muted == status) return
        muted = status
        applyEffectiveVolume()
        ClientSettingsStore.updateSettings(uuid, volume, quality, brightness, muted, paused)
        DisplayRegistry.recordScreen(this)
    }

    /** Applies temporary focus mute without changing the user's persisted mute setting. */
    fun setFocusMuted(status: Boolean) {
        if (focusMuted == status) return
        focusMuted = status
        applyEffectiveVolume()
    }

    /** Allocates (or reallocates) the GPU texture and render type for the current quality setting. */
    fun createTexture() {
        hasEverRendered = false
        firstFrameNanos = 0L
        textureResource.allocate(width, height, effectiveTextureHeight(), videoContentAspect)
    }

    /** Stages new-resolution texture; live frame renders until first new frame (render thread only). */
    fun beginQualityHandoff() {
        textureResource.allocatePending(width, height, effectiveTextureHeight(), videoContentAspect)
    }

    /** Drops any staged quality-handoff texture (e.g. when a full session restart supersedes it). */
    fun cancelQualityHandoff() {
        textureResource.discardPendingAsync()
    }

    /** Switches the persistent base mode (`LOCAL` / `SYNCED` / `BROADCAST`); the server validates and echoes. */
    fun requestMode(newMode: PlaybackMode) {
        if (!canSetModeHere) return
        if (PlaybackMode.isBaseMode(newMode)) {
            Initializer.sendPacket(SetMode(uuid, newMode.wire, currentTimeNanos / 1_000_000L))
        }
    }

    /** Starts a watch party here with the current (or given) video; the local player becomes host. */
    fun startWatchParty(url: String = videoUrl ?: "", lang: String = this.lang ?: "") =
        watchPartyController.start(url, lang)

    /** Marks the local player ready / not-ready in the active watch party. */
    fun setWatchPartyReady(ready: Boolean) = watchPartyController.setReady(ready)

    /** Host action: starts the countdown for the active watch party. */
    fun beginWatchParty() = watchPartyController.begin()

    /** Host action: ends the active watch party (freezes on the final frame). */
    fun endWatchParty() = watchPartyController.end()

    /** Host action: restarts an ended watch party from preparation. */
    fun restartWatchParty() = watchPartyController.restart()

    /** Closes the watch party, handing the display back to its base mode (host / owner / admin). */
    fun closeWatchParty() = watchPartyController.close()

    /**
     * True when [positionNanos] sits within the VOD tail guard of [durationNanos] (unknown / zero
     * duration reports false, so a position is never wrongly discarded before the duration is known).
     */
    private fun isTailResumePosition(positionNanos: Long, durationNanos: Long = mediaPlayerDurationNanos): Boolean =
        durationNanos > 0L && positionNanos >= (durationNanos - RESTORE_TAIL_GUARD_NS).coerceAtLeast(0L)

    /** Seeks to the saved playback position after reconnection; only meaningful for Local displays. */
    fun restoreSavedTime() {
        if (mode != PlaybackMode.LOCAL) return
        val mp = mediaPlayer ?: return
        if (abs(mp.getCurrentTime() - savedTimeNanos) <= RESTORE_SEEK_TOLERANCE_NS) return
        val duration = mp.getDuration()
        // Do not restore a position parked at the VOD tail: seeking there after a fresh
        // player start immediately reaches EOS and can trigger a replay loop.
        if (duration > 0L && savedTimeNanos >= (duration - RESTORE_TAIL_GUARD_NS).coerceAtLeast(0L)) {
            // Consume the stale tail position so every subsequent reconnect does not cold-start
            // and hit the same guard again.
            savedTimeNanos = 0L
            ClientSettingsStore.updateSettings(uuid, volume, quality, brightness, muted, paused)
            DisplayRegistry.recordScreen(this)
            return
        }
        if (savedTimeNanos > 0) mp.seekTo(savedTimeNanos, false)
    }

    /** Reports this LOCAL display's playback position to the server (throttled) so it can persist it. */
    private fun reportPositionToServer() {
        // ReplayMod changes the client camera timeline independently of server time. Never persist
        // a replay camera's temporary media position back to the live server display.
        if (com.dreamdisplaysx.platform.client.render.ReplayModCompat.isReplayActive) return
        if (mode != PlaybackMode.LOCAL || watchParty != null || paused) return
        if (++positionReportTicks % POSITION_REPORT_INTERVAL_TICKS != 0) return
        val nowNanos = System.nanoTime()
        val pendingTarget = pendingPositionReportNanos.takeIf {
            nowNanos < pendingPositionReportUntilNanos
        } ?: run {
            pendingPositionReportNanos = Long.MIN_VALUE
            Long.MIN_VALUE
        }
        // libvlc updates its clock asynchronously.  During that short re-buffer window the old
        // position can be sampled and written back to the server, which later makes a local seek
        // jump back.  Keep reporting the requested target until the seek has settled.
        val nanos = if (pendingTarget != Long.MIN_VALUE) pendingTarget else currentTimeNanos
        // Do not report a completed VOD tail as a resume point; the server would persist it and
        // feed it back on the next display update, re-triggering the cold-start guard.
        val reportNanos = if (isTailResumePosition(nanos)) 0L else nanos
        savedTimeNanos = reportNanos
        Initializer.sendPacket(ReportPosition(uuid, reportNanos))
    }

    /** Primes player volume before prelude audio to avoid blast on return. */
    internal fun primeNewPlayerVolume(mp: MediaPlayer) {
        // The distance must be seeded even when the local player is not available yet (early join,
        // dimension change): skipping the whole call left VolumeController at its 100% default, so
        // the first seconds played unattenuated and the volume audibly dropped once tick() caught up.
        val maxRadius = if (isPopoutActive) Double.MAX_VALUE else ClientStateManager.config.defaultDistance.toDouble()
        val distance = Minecraft.getInstance().player?.let { getDistanceToScreen(it.blockPosition()) } ?: 0.0
        mp.primeVolume(if (muted || focusMuted) 0f else volume, distance, maxRadius)
    }

    /** Whether this display can be parked warm when it leaves render distance (Local VOD on the
     *  in-process-libav decoder), rather than torn down and rebuilt from a snapshot on return. */
    fun canWarmPark(): Boolean =
        mode == PlaybackMode.LOCAL && watchParty == null && !isLive && mediaPlayer?.canPark() == true

    /** Parks the display warm: stops rendering/advancing but keeps the decoder + audio open and frozen. */
    fun goDormant() {
        if (isDormant) return
        mediaPlayer?.park()
        dormantSinceNanos = System.nanoTime()
        isDormant = true
    }

    /** Wakes a [goDormant] display: resumes its warm session from the frozen position and renders again. */
    fun wake() {
        if (!isDormant) return
        mediaPlayer?.unpark()
        isDormant = false
    }

    /** True once a dormant display has sat parked longer than [ttlNanos] (caller then tears it down). */
    fun dormantExpired(ttlNanos: Long): Boolean = isDormant && System.nanoTime() - dormantSinceNanos > ttlNanos

    /** Monotonic timestamp when this display entered full warm park, or [Long.MAX_VALUE] when active. */
    fun dormantSinceNanos(): Long = if (isDormant) dormantSinceNanos else Long.MAX_VALUE

    /** Approximate GPU texture bytes held by this display, including staged quality-handoff textures. */
    fun estimatedTextureBytes(): Long = textureResource.estimatedBytes()

    /** Takes a one-shot replay bootstrap matching [url] and this screen's saved restore position. */
    internal fun takeReplayBootstrap(url: String): MediaPlayer.ReplayBootstrap? {
        if (mode != PlaybackMode.LOCAL || watchParty != null || savedTimeNanos <= 0L) return null
        return DisplayReplayCache.take(uuid, url, savedTimeNanos)
    }

    /** Returns true if the media player is ready and the stream supports seeking. */
    fun canSeek(): Boolean = mediaPlayer?.canSeek() == true

    /** Runs [action] once the current media player is initialized; guards against stale generations. */
    fun waitForMFInit(action: () -> Unit) = media.whenInitialized(action)

    /**
     * Resolves the current quality to a target pixel height, clamped to [qualityCap] when set
     * ([VideoQuality.Auto] falls back to [DEFAULT_QUALITY]). Broadcast caps every client at 720p.
     */
    private fun parseQualityOrDefault(): Int {
        if (qualityCap > 0) return qualityCap
        return quality.targetHeight ?: DEFAULT_QUALITY
    }

    /**
     * The pixel height used for GPU texture allocation: follows the resolved source height so a
     * 480p stream is never CPU-upscaled to 1080p on mobile devices, while still honoring any
     * explicit [qualityCap] (such as broadcast's 720p cap).
     */
    private fun effectiveTextureHeight(): Int =
        resolveEffectiveTextureHeight(quality.targetHeight, qualityCap, videoContentHeight)

    /** Last raytraced acoustic environment, refreshed on the [ENV_PROBE_INTERVAL_TICKS] cadence. */
    private var cachedEnvironment: AcousticEnvironment = AcousticEnvironment.OPEN_AIR

    /** Ticks remaining before the next voxel-acoustics re-probe; jittered per-display to avoid synchronized spikes. */
    private var envProbeCountdown: Int = uuid.hashCode().mod(ENV_PROBE_INTERVAL_TICKS)

    /** Listener position the acoustic environment was last probed from (NaN = never probed). */
    private var envProbeX = Double.NaN
    private var envProbeY = Double.NaN
    private var envProbeZ = Double.NaN

    /** Ticks elapsed since the last forced re-probe while the listener stayed still. */
    private var envProbeHeartbeat: Int = 0

    /** Last ReplayMod pause state applied to this display. */
    private var replayPauseApplied = false
    private var replayMediaHeld = false
    private var replayLastTimelineMs = -1L
    private var replayLastMediaTargetMs = -1L
    private var replayActionsConsumedThroughMs = -1L

    /** Keeps local display media paused/resumed with ReplayMod and aligns it to the replay timeline. */
    internal fun syncReplayFrame() {
        val timelineMs = com.dreamdisplaysx.platform.client.render.ReplayModCompat.currentTimelineMs()
        if (timelineMs == null) {
            if (replayPauseApplied || replayMediaHeld) {
                replayPauseApplied = false
                replayMediaHeld = false
                if (mode == PlaybackMode.LOCAL && !paused) mediaPlayer?.play()
            }
            replayLastTimelineMs = -1L
            replayLastMediaTargetMs = -1L
            replayActionsConsumedThroughMs = -1L
            return
        }
        val previous = replayLastTimelineMs
        val rewound = previous >= 0L && timelineMs < previous
        if (rewound) replayActionsConsumedThroughMs = -1L
        if (timelineMs >= 0L && (previous < 0L || rewound || timelineMs >= previous)) {
            val from = if (rewound) -1L else previous
            com.dreamdisplaysx.platform.client.render.ReplayModCompat.consumeActions(from, timelineMs) { action, id, payload ->
                if (id == uuid) applyReplayAction(action, payload)
            }
        }
        replayActionsConsumedThroughMs = timelineMs
        val replayPaused = com.dreamdisplaysx.platform.client.render.ReplayModCompat.isReplayPaused
        if (replayPaused != replayPauseApplied) replayPauseApplied = replayPaused
        if (mode == PlaybackMode.LOCAL && mediaPlayer != null) {
            // ReplayMod's render loop can be slower than the media decoder and can stop client
            // ticks while paused. Freeze the real-time media clock for the entire replay and drive
            // the visible frame exclusively from the replay playhead below.
            replayMediaHeld = true
            mediaPlayer?.pause()
            val target = timelineMs * 1_000_000L
            if (mediaPlayer!!.canSeek()) {
                val drift = kotlin.math.abs(mediaPlayer!!.getCurrentTime() - target)
                // Seek on every advancing replay timestamp. The player is paused immediately after
                // the request, so no wall-clock A/V clock can advance between export frames.
                if (replayPaused || timelineMs != replayLastMediaTargetMs || drift > 1_000_000L) {
                    replayLastMediaTargetMs = timelineMs
                    mediaPlayer!!.seekToLatest(target)
                }
            }
        }
        replayLastTimelineMs = timelineMs
    }

    /** Called every game tick to update distance-based volume attenuation from [pos]. */
    fun tick(pos: BlockPos) {
        syncReplayFrame()
        val maxRadius = if (isPopoutActive) Double.MAX_VALUE else ClientStateManager.config.defaultDistance.toDouble()
        val distance = getDistanceToScreen(pos)
        mediaPlayer?.tick(distance, maxRadius)
        publishStartedFlip()
        if (!isVideoStarted || paused) DynamicDisplayLights.remove(uuid)
        reportPositionToServer()
        if (isPopoutActive) {
            if (distanceQualitySteps != 0) {
                distanceQualitySteps = 0
                reloadQuality()
            }
        } else {
            updateDistanceQuality((distance / renderDistance.coerceAtLeast(1)).toFloat())
        }
        if (ClientStateManager.config.audioAcoustics == AcousticQuality.OFF) return
        val plane = toSourcePlane()
        // The acoustics engine computes its own output gain from SourceAcousticState.userVolume, so the
        // global audio multiplier must be folded in here (not just in applyEffectiveVolume, which only
        // drives the raw VLC volume) or the sound-settings multiplier has no effect on acoustics output.
        val globalMultiplier = runCatching {
            ClientStateManager.config.globalAudioMultiplier
        }.getOrDefault(1.0).coerceIn(0.0, 2.0)
        DreamServices.registry.getOrNull(AudioAcousticsServices.ACOUSTICS)?.updateSource(
            uuid,
            SourceAcousticState(
                plane = plane,
                userVolume = (volume * globalMultiplier).toFloat(),
                muted = muted || focusMuted,
                bypassSpatial = isPopoutActive,
                acousticsEnabled = acousticsEnabled,
                environment = probeEnvironment(plane),
            ),
        )
    }


    /**
     * Acoustic environment for the 3D DSP. The voxel raytrace behind it is expensive — 5 occlusion
     * rays x up to [VoxelAcousticsProbe]'s 5 `level.clip` steps plus 24 reverb rays x up to 6 pierce
     * steps (up to ~49 block raycasts) — and it runs on the game thread, so re-probing it on a fixed
     * fast cadence regardless of movement made the client hitch every couple of ticks. Instead the
     * environment is re-probed only when the listener actually moved, with a slow heartbeat so a
     * stationary world change still refreshes eventually; the cached result is returned otherwise.
     */
    private fun probeEnvironment(plane: SourcePlane): AcousticEnvironment {
        val tier = ClientStateManager.config.audioAcoustics
        if (isPopoutActive || !acousticsEnabled || (tier != AcousticQuality.ADVANCED && tier != AcousticQuality.ULTRA)) {
            cachedEnvironment = AcousticEnvironment.OPEN_AIR
            envProbeCountdown = 0
            return cachedEnvironment
        }
        if (envProbeCountdown > 0) {
            envProbeCountdown--
            return cachedEnvironment
        }
        envProbeCountdown = ENV_PROBE_INTERVAL_TICKS
        val pose = ListenerPoseTracker.currentPose(Minecraft.getInstance())
        val px = pose.x
        val py = pose.y
        val pz = pose.z
        val movedSq = if (envProbeX.isNaN()) Double.MAX_VALUE else {
            val dx = px - envProbeX
            val dy = py - envProbeY
            val dz = pz - envProbeZ
            dx * dx + dy * dy + dz * dz
        }
        envProbeHeartbeat++
        if (movedSq < ENV_PROBE_MOVE_EPSILON_SQ && envProbeHeartbeat < ENV_PROBE_HEARTBEAT_TICKS) {
            return cachedEnvironment
        }
        envProbeHeartbeat = 0
        envProbeX = px
        envProbeY = py
        envProbeZ = pz
        cachedEnvironment = VoxelAcousticsProbe.probe(plane, pose)
        return cachedEnvironment
    }

    /**
     * Called after a user-initiated seek to [positionNanos] completes; emits the seek intent upstream
     * per mode. The reported position must be the requested target: the decoder applies the seek
     * asynchronously, so reading the live player position here would report the PRE-seek spot and
     * the server timeline (then the follower on every other viewer) would drag playback back.
     */
    fun afterSeek(positionNanos: Long) {
        if (!canSeekHere) return
        pendingPositionReportNanos = positionNanos.coerceAtLeast(0L)
        pendingPositionReportUntilNanos = System.nanoTime() + LOCAL_SEEK_REPORT_GUARD_NANOS
        // The user's seek starts its own re-buffer window; arm the timeline follower's cooldown so
        // the post-seek stall is not misread as drift and corrected with a second seek (which
        // restarts the decoder again — the "keeps auto pause/resuming until it loads" loop).
        timelineFollower.onLocalSeek()
        emitPlaybackIntent(PlaybackAction.SEEK, positionNanos / 1_000_000L)
    }

    companion object {
        /** Logger for replay-capture and diagnostic messages. */
        private val logger = DreamLog.of("DisplayScreen")

        /** Ticks between voxel-acoustics re-probes; the DSP chain smooths across this gap. */
        private const val ENV_PROBE_INTERVAL_TICKS = 2

        /** Re-probe the acoustic environment at least this often even while the listener is still (ticks). */
        private const val ENV_PROBE_HEARTBEAT_TICKS = 40

        /** Squared listener movement (blocks²) below which the environment is not re-probed. */
        private const val ENV_PROBE_MOVE_EPSILON_SQ = 1.0

        /** Grace window after a manual retry during which new media errors are swallowed rather than shown. */
        private val ERROR_RETRY_COOLDOWN = 15.seconds

        /** Initial per-display volume for newly seen displays. */
        internal fun defaultVolume(): Float {
            val serverDefault = ClientPacketManager.serverSnapshot.defaultVolume
            if (serverDefault >= 0f) return serverDefault.coerceIn(0f, MAX_SERVER_DEFAULT_VOLUME) // No to bad servers
            return ClientDisplaySettings.DEFAULT_VOLUME
        }

        /** Initial per-display stretch mode for newly seen displays (server default, else LETTERBOX). */
        internal fun defaultStretchMode(): String {
            val serverDefault = ClientPacketManager.serverSnapshot.defaultStretchMode
            if (serverDefault.isNotBlank()) return serverDefault
            return "LETTERBOX"
        }

        /** Fallback target quality (pixel height) when none is resolvable. */
        private const val DEFAULT_QUALITY = 1080

        /**
         * Resolves GPU texture height from the selected quality, optional cap, and source height.
         * Uses native source height when known (respecting [qualityCap] if positive) so lower-res
         * videos are not needlessly upscaled on CPU before GPU upload.
         */
        internal fun resolveEffectiveTextureHeight(
            qualityTargetHeight: Int?,
            qualityCap: Int,
            videoContentHeight: Int,
            defaultQuality: Int = DEFAULT_QUALITY,
        ): Int {
            val fallback = if (qualityCap > 0) qualityCap else (qualityTargetHeight ?: defaultQuality)
            if (videoContentHeight <= 0) return fallback
            return if (qualityCap > 0) minOf(videoContentHeight, qualityCap) else videoContentHeight
        }

        /** Quality rungs [applyDistanceSteps] moves down through, highest to lowest. */
        private val QUALITY_LADDER = intArrayOf(1080, 720, 480, 360, 240, 144)

        /** Distance quality step down-thresholds as render-distance fraction. */
        private val DISTANCE_STEP_THRESHOLDS = floatArrayOf(0.66f, 0.75f)

        /** Hysteresis to prevent quality flip-flop at step boundaries. */
        private const val DISTANCE_STEP_HYSTERESIS = 0.05f

        /** Skip the restore seek when already within this tolerance of the saved position. */
        private const val RESTORE_SEEK_TOLERANCE_NS = 250_000_000L

        /** A saved resume position at or beyond [duration - this] is treated as "already at the end" and not seeked to. */
        private const val RESTORE_TAIL_GUARD_NS = 500_000_000L

        /** Every N ticks a LOCAL display reports its position to the server (~1s at 20 TPS). */
        private const val POSITION_REPORT_INTERVAL_TICKS = 20

        /** Keep stale pre-seek samples out of LOCAL position reports while the decoder re-buffers. */
        private const val LOCAL_SEEK_REPORT_GUARD_NANOS = 7_000_000_000L

        /** Duration of the first-frame fade-in (see [appearProgress]). */
        private const val APPEAR_FADE_NANOS = 260_000_000L

        /** Self-heal timeout for [waitingForInitialTimeline] (prevents stranded "Waiting for video..."). */
        private const val WAITING_FOR_TIMELINE_TIMEOUT_NANOS = 5_000_000_000L

        /** Maximum server-prescribed default volume accepted by the client (200% in the UI). */
        private const val MAX_SERVER_DEFAULT_VOLUME = 1.0f

        /** The client's own chunk render distance option, converted to blocks. */
        internal fun clientRenderDistanceBlocks(): Int {
            val minecraft = Minecraft.getInstance()
            //? if >=1.19 {
            val render = minecraft.options.renderDistance().get()
            //?} else
            /*val render = minecraft.options.renderDistance*/
            return render * 16
        }
    }
}
