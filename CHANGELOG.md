# 1.10.8.2 Release
Based on Dream Displays [c1824ffa](https://github.com/arnodoelinger/dreamdisplays/commit/c1824ffa879f11c8a292e84645c287f68402d545).
## Server
### Features
- Valkyrien Skies support, first half: a display created on a ship records the ship it rides, and the base-material census no longer deletes ship displays for reading air at their structure coordinates.
- Sable support (1.21.1, experimental): a display on a sub-level records that sub-level, so the base-material census keeps it.
## Client
### Features
- Hotkeys now appear in `Options -> Controls`, so players can rebind the display menu, play/pause, the display toggle and fullscreen; all ship unbound.
- Valkyrien Skies support, second half: a display on a ship is drawn, sounds and stays loaded at the ship's position instead of its structure coordinates, and follows the hull as it moves.
- A display created on loose blocks and only later assembled into a ship now finds that hull by itself, so the picture follows it instead of staying at the build site. Such a display stores a *world* position (the server sampled it before any hull existed), so the discovered `worldToShip` is captured once and composed with the live matrix — without it the structure would be applied twice and the picture would fly off.
- Fixed a display on a ship flickering between the hull and its old build position: the server rebroadcasts every in-range display once a second, and the client dropped its own discovered hull on each of those packets, so it rediscovered the ship every second and lost it again on the next tick. The reset now only happens when the anchor actually moves.
- Mod logs are mirrored to `DreamDisplaysX/<channel>.log`, rotated and pruned, alongside the vanilla log.
### Fixes
- Fixed the client crashing with `IndexOutOfBoundsException` in `InputConstants.isKeyDown` right after a world loads on 26.3: the unbound hotkey default used the GLFW-era `-1`, which is not `InputConstants.UNKNOWN` on 26.3's SDL scancodes, and `KeyMapping.setAll()` read the key-state buffer with it. Defaults now resolve to the version's own `UNKNOWN`, and `options.txt` entries saved as `key.keyboard.-1` by older builds are repaired on the first tick.
- The mute button and a 0 % volume slider now silence a display: silence is written as libvlc's player-level mute flag instead of `volume = 0`, which does not survive the Android `aout` rebuild that every DASH seek triggers.
- A display no longer drifts quiet after a while on Android: the mixer level and the mute flag are re-asserted on every PLAYING event and polled once per second, so an `aout` rebuild cannot leave the sound at the platform default.
- Fixed Android video going permanently silent a few minutes in: a DASH fragment boundary was mistaken for the end of the stream, and each false end burned two AudioTrack slots until the process hit the platform cap. Only a position within the end window retires the players now; anything else resumes the existing ones in place.
- Fixed a display on a Valkyrien Skies ship leaving its picture behind while the hull sailed away: the client bridge resolved VS's level helper against `ClientLevel`, but `Class.getMethod` matches declared parameter types exactly and VS declares plain `Level`, so the lookup failed and was cached as "the mod is absent".
- Fixed upgraded installs keeping an old libvlc: the downloaded native runtime is now stamped with its release tag, so a mod update that ships newer natives re-downloads once instead of reusing the binaries already on disk.
- Fixed a hull-mounted display not opening its menu on sneak right-click: once blocks are assembled into a Valkyrien Skies shipyard, `Level.clip` walks straight through the vacated space and misses every time. The client now ray-tests ship-anchored displays geometrically through `DisplayScreen.rayHit()` → `DisplayGeometry.rayHitOnShip()`, which maps the look ray into structure space before the slab test; world-anchored displays keep the vanilla block clip so wall occlusion is unchanged.
- Fixed the frame rate collapsing to a few FPS as soon as a video starts on 1.20.1 under a virtualised GLES bridge such as MobileGlues: the `PBO` upload ring was taken unconditionally there (the 1.21.11+ path already checks the backend), and the bridge's emulated fence waits serialise into roughly one upload per 300 ms. The ring is now only used when direct OpenGL is available and falls back to a plain client-memory texture write otherwise; the chosen path is logged once at info level.
- Fixed a display freezing on its last picture while the sound kept playing: the frame queue held a frame until the media clock reached its timestamp, so a clock left far ahead of the delivered frames (a DASH fragment seek) kept every queued frame "in the future" forever, the queue filled to its cap and discarded arriving frames. A frame now waits at most two seconds before it is shown anyway.
- All client and server language files now match the English key set (239 client keys, 127 server keys). The danmaku overlay, sort, display-mode and config-page strings were missing from 10 client languages, and the global Bilibili login/logout strings were missing from 10 server languages.
- Fixed the frame rate collapsing again on the renamed `MobileGL` GLES bridge: the probe only knew the older `MobileGlues` spelling, so the `PBO` ring with its emulated fence waits came back. It now matches the `mobilegl` prefix, and the upload-path line logs the renderer strings it saw.
- Fixed a hull-mounted display juddering against a moving ship: one frame asked for the structure transform from the renderer, the distance census, the acoustic plane and the crosshair test, each paying the full reflective lookup. Those readers now share one read per frame.
- Sable support (1.21.1, experimental): a display on a sub-level is drawn, sounded and kept loaded at the sub-level's position and follows it as it moves.
- The opt-in FFmpeg video pipeline now plays: it can decode a display's video itself while libvlc keeps the audio and the playback clock, so enabling `enable-ffmpeg-pipeline` finally shows a picture instead of being a decode path with nothing wired to it.
- The FFmpeg native runtime is now downloaded and versioned like the libvlc one, so the FFmpeg pipeline works on a clean install instead of only where FFmpeg happened to be on the classpath.
- The opt-in FFmpeg pipeline now opens HLS/DASH links: FFmpeg only whitelists `file,crypto,data` by default, so a manifest's own segments and sub-playlists were refused and the display stayed black while a direct `.mp4` played fine.
- The opt-in FFmpeg pipeline now runs media URLs through the same public-host check as libvlc, so a link redirecting to an internal address is refused instead of fetched.
- The opt-in FFmpeg pipeline now switches audio tracks instead of ignoring the request, and a Bilibili DASH source whose audio is a separate URL finally produces sound: the audio input is opened on its own and resumed at the current playback position.
- Fixed the Forge mod crashing on launch when KotlinForForge is installed: `kotlinx-coroutines-core` ships a top-level `_COROUTINE` package that the fat jar's `kotlinx` relocation never matched, so the JVM module layer refused the duplicate export and aborted before the main menu.

# 1.10.8.1 Release
Based on Dream Displays [c1824ffa](https://github.com/arnodoelinger/dreamdisplays/commit/c1824ffa879f11c8a292e84645c287f68402d545).
## Server
### Features
- Added `DisplayVeto`, so plugins can refuse a display creation, deletion or video change before it happens.
### Fixes
- A pending selection no longer protects blocks: explosions, pistons and block breaks inside a region that has not been turned into a display yet all work again.
- `/display create` rejects an oversized selection before measuring it block by block.
- Selections are dropped when a player disconnects.
- `/display` now answers every completion on the server, so a client never has to resolve a custom argument type; fixes the Forge "Unrecognized argument type" crash on world join.
- `/display login`, `/display logout`, `/display stats` and `/display reload` answer with a missing-permission message instead of looking like unknown commands.


## Client
### Features
- Added 1.18.2, 1.19.4 and 1.20.1 builds for Fabric and Forge.
- Added an opt-in loading animation with a centered logo, flowing-rainbow waving title, and Windows 11-style spinner.
- Added the upstream developer API (`com.dreamdisplays.*`), so an addon built for Dream Displays loads as-is instead of needing a recompile.
- Added fork-only addon handlers: `@OnQualityChanged`, `@OnVolumeChanged`, `@OnBrightnessChanged`, `@OnPlaybackPosition`, `@OnStateChanged`, `@OnFirstFrame` and `@OnEnded`, bound onto an ordinary `@Addon` class; no second addon annotation family exists.

### Fixes

- Fixed the Forge client crashing when opening a display menu: its bundled GUI panel textures were empty files.
- Fixed the search box crashing the client on 1.20.1: `buttonClickSound()` called itself instead of returning the vanilla sound.
- `/dlogin` now actually opens the login screen: the screen is queued for the next client tick instead of being opened inside the command dispatch.
- Forge now registers `/dlogin` and `/dlogoff` at all; both answered "unknown or incomplete command" on 1.19.4–1.20.1 Forge.
- Bilibili resolution failures now name the failing step and Bilibili's own error code (`-404`, `-412`, `-10403`) instead of only "Bilibili video/room could not be reached.".
- Bilibili playback no longer fails with `412 request was banned`: the client now sends the anonymous `buvid3`/`buvid4` device fingerprint Bilibili expects, falls back to the WBI-signed `wbi/view` endpoint when the plain one is throttled, and parks Bilibili requests for a minute after a block instead of retrying ~30 times a second.
- `/dlogin` and `/dlogoff` are no longer hidden by the admin check; they answer with an error instead of doing nothing.
- Chat colour codes in the client commands no longer render as a literal look-alike character.
- Bilibili live share links with a route prefix (`/h5/<room>`, `/blanc/<room>`) resolve to the room again.
- Bilibili share links with a locale prefix (`/zh-Hans/video/<id>`) resolve to the video instead of being handed to libvlc as an HTML page.
- Fixed the display randomly getting quieter while playing: libvlc rebuilds its OpenSL ES audio output on every DASH fragment seek and the fresh mixer forgot the volume, so the level is now re-asserted whenever playback settles and a second-level watchdog restores it.
- Distance attenuation no longer bottoms out at 25% (now a 50% floor) and the volume is seeded even before the local player exists, so a display no longer starts loud and audibly drops a moment later.
- Fixed the GUI card strip disappearing while still clickable on small windows and mobile GUI scales: clip rects now follow the screen's own scale transform.
- Forge jars now bundle the SQLite JDBC driver; fixes the server crashing with "No suitable driver".
- Android now defaults to software avcodec when the launcher cannot provide MediaCodec classes.
- MobileGlues playback uses a bounded software-decoder thread pool and safer player replacement timing.
- Android subtitle and danmaku overlays load CJK-capable system fonts when AWT is available.
- Isolated optional AWT overlays with mixed-script font fallback and fail-closed probing.
- Fixed a frozen picture in CROP stretch mode: the crop copy pass narrowed its source window once per row, so the second row of every frame threw and the frame was never uploaded (audio and the progress bar kept running). Letterbox and crop now map destination pixels back to the source in a single pass.
- Fixed a display coming back silent after rejoining a world: a Bilibili DASH rendition is video-only on the video player, so the separately played audio track's mixer was never watched or re-seeded after an audio-output rebuild.
- Fixed long (60 min+) videos freezing into a slideshow and wasting bandwidth: a 1440p rendition was decoded at full 2560x1442 for a 1080x1080 display and resized per frame on the CPU. libvlc is now asked for a frame no larger than the display texture, and the resize loop gained bulk-copy and integer-downscale fast paths.
- Fixed the quality slider being usable on only some videos: `qn=80` asked Bilibili for one preferred rendition, so most videos came back with a single quality. The full ladder is now requested and the menu lists every rung the account may play.
- Fixed portrait (vertical phone) videos being squashed into a square: the quality-number mapping rewrote the height to a standard rung but left the width alone, turning 1080x1920 into 1080x1080.
- Portrait videos are no longer decoded at full size on Android; the source-to-texture cap measured the width only and skipped every vertical source.
- 360/VR panorama videos now report that they cannot be projected onto a flat display instead of painting a warped sphere map.
- Fixed Android sound working at first and then stopping for the rest of the session: retired players permanently hold an OpenSL ES AudioTrack and the process ran into Android's 32-AudioTrack limit, after which every new audio output failed. Player retirement is now budgeted, and a spent budget reuses the live players instead of churning new ones.
- Aligned libvlc vmem strides and retained per-generation callback buffers during Android playback.
- Disabled MobileGlues direct PBO/BGRA uploads in favor of the command-encoder texture path.
- Kept Android scrub callback sessions rooted after pause-only teardown.
- Hardened Android libvlc EOF teardown by loading JNI before JNA and retaining callback-thread attachment.
- Published display state as soon as the first frame lands (upstream `ab46074`).
- Kept the last decoded frame when a timeline seek arrives while paused (upstream `5c794ade`).
- Removed per-frame allocations and repeated reflection lookups from the render path (upstream `1d9120aa`).

## Server

### Fixes

- Fabric and NeoForge now render the cyan selection-region particle outline, matching Paper.
- Refreshed the project icon with a cyan video-display design.

# 1.10.0.4 Release

Based on Dream Displays [42af16c3](https://github.com/arnodoelinger/dreamdisplays/commit/42af16c320f962becc184590e93ebbf6dbf6d4d7).

## Client

- Simplified the Chinese README by removing internal troubleshooting details.

### Features

- Added per-viewer audio-track and subtitle-track selection, bilingual subtitle rendering, and bounded HLS WebVTT loading.
- Added playlist safeguards so pending items cannot be selected or auto-played.
- Search box now accepts a pasted media link (or bare YouTube id): it plays that video directly instead of text-searching the URL string.
- Bilibili search results whose title or uploader clearly advertises adult content are filtered out.
- Pasting a Bilibili link now shows the video's real title and thumbnail once resolved instead of a bare URL card.

### Fixes

- Fixed direct-file brightness changes freezing playback by applying brightness at render time instead of rewriting every decoded frame on the libvlc callback thread.
- Fixed direct-file displays showing a false 144p quality label when no quality ladder is available.
- Fixed local seek reports being overwritten by stale pre-seek positions during decoder rebuffering.
- Fixed `/display on` and `/display off` not repairing a client that missed the previous toggle packet.
- Fixed percent-encoded WebDAV video links being treated as Bilibili searches instead of direct media cards.
- Fixed video switching only working after closing and reopening the screen: the scrub-preview player's teardown no longer blocks the display's serial swap thread.
- Fixed single-file media (an mp4 direct link) occasionally freezing the game at the end: its audio now goes through the dedicated audio player and Java Sound line like every other source, instead of libvlc's own output, which reported write-index/underflow errors and could wedge the decoder at end of stream.
- Fixed audio stutter and A/V desync: the audio line write respects the device's backpressure again instead of discarding most blocks, and the A/V lead only counts frames that actually reached the line.
- Fixed switching video appearing to do nothing (frozen picture, previous audio still playing) after a video ended: the end-of-stream handler no longer blocks the media control thread.
- Fixed the search box losing its text when the game window is resized.
- Fixed single-file media (an mp4 direct link, or any source without a separate DASH audio stream) playing with no sound at all: the video player is no longer muted in that case, and volume now reaches it.
- Fixed the game freezing when a short video ended: the audio line write no longer blocks libvlc's audio thread, so the decoder fifo drains instead of hanging the input thread after end of stream.
- Fixed display audio still playing after a display is removed or the world is left: shutdown now stops every native player synchronously.
- Fixed a pasted link listing unrelated Bilibili search results below its card: scrolling no longer sends the pasted URL to Bilibili search, and a share-sheet title wrapped around the link is now unwrapped so the link is recognised as a link in the first place.
- Fixed a pasted Bilibili episode link playing a different episode: when the requested episode id is not in the season payload the resolver now reports a failure instead of silently playing the season's first episode (special/preview episodes are searched too).
- Fixed the game freezing right after a video ends: the end-of-stream report no longer blocks libvlc's event pump.
- Fixed CROP and STRETCH stretch modes z-fighting the block face behind the display, which made the picture flicker or disappear until the mode was switched back to letterbox.
- Fixed displays playing with no sound: libvlc's own aout pause (which also fires while the stream rebuffers) no longer gates the PCM feed, so a missing resume can no longer mute a session for good, and the alt-tab mute state can no longer latch on when the option is off.
- Fixed the game hitching during playback: the voxel acoustics probe now re-runs only when the listener actually moves (with a slow heartbeat) instead of every two ticks on the game thread.
- Fixed the game still freezing when a display is unloaded: the blocking libvlc player teardown no longer runs on the client tick thread.
- Fixed the danmaku toggle button showing a mute icon when danmaku was off; it now uses dedicated danmaku sprites.
- Fixed the display menu's stretch mode and danmaku sliders responding to only one click per menu open: the sliders' pending-applied locks were never cleared, so every later click on the same slider was silently ignored until the menu was reopened.
- Fixed the game freezing when switching videos or when a video ends: player swaps are now serialized so overlapping start/stop on the libvlc native player can no longer stack and wedge the control queue.
- Fixed Linux VOD loops freezing after several repeats: normal zero-position loops no longer stop the ended video and dedicated audio inputs on every cycle.
- Fixed synced playlist switches being rewound by the obsolete `serverTime=0` StateManager broadcasts.
- Fixed playlist items with the same URL being skipped by adding a playback generation to queue snapshots.
- Fixed ended Linux video or audio inputs staying dead after a loop; recovery now checks and revives each channel separately.
- Verbose libvlc logs now gzip the previous run and start a fresh `libvlc.log` file.
- Fixed rapid video changes being held behind a buffering player's first-frame wait or duplicate pending load requests.
- Fixed clicking a search result not playing the video: picks only enqueue while the playlist is explicitly enabled and idle; in every other state they fall through to the direct play path, so a click always plays.
- Fixed direct 1080p/1440p links being decoded into an unknown-height 4K callback buffer, which could soften the picture through unnecessary upscaling.
- Fixed stale playlist EOS callbacks advancing the wrong queue item: media generations and item/revision tokens now make automatic NEXT idempotent, and direct playback cannot be reclaimed by an old queue.
- Fixed server default-volume percentages being halved before reaching clients.
- Fixed pasted custom media links showing an empty placeholder card: the first video frame is now extracted and used as the search card's thumbnail.
- Fixed audio-track switching being a metadata-only update; the selected rendition now replaces the live audio channel without restarting desktop video.
- Fixed Android muxed media being treated as separate audio after a redirect, which could duplicate playback; muxed and separate renditions now use distinct native paths.
- Fixed `/cast/`, HLS child, and scrub-thumbnail URLs bypassing public-host validation; selected media fetches remain behind the SSRF guard without probing unused renditions.
- Added conforming-display projection for danmaku and subtitles, with flat fallback packets for clients that do not advertise mesh support.
- Scrub-preview extraction now interrupts timed-out decoder waits and retires dead CDN sessions before retrying.

# 1.10.0.3 Release

Based on Dream Displays [42af16c3](https://github.com/arnodoelinger/dreamdisplays/commit/42af16c320f962becc184590e93ebbf6dbf6d4d7).

## Highlights

- Curved displays: displays can now be placed on stairs and slabs and the picture bends over them.
- Keyboard shortcuts in the display menu.
- Packet protocol v1 dropped, with a proper notice in both directions.
- Playback stability fixes, including videos getting stuck at the end.

## Client

### Features

- Curved displays: stairs and slabs are now valid display surfaces (server 1.10.0 Preview 3 or higher required).
- Added keyboard shortcuts to the display menu:
  - `Space`: play / pause
  - `←` / `→`: seek 5 seconds back / forward (15 seconds with `Shift`)
  - `↑` / `↓`: volume up / down by 5% (10% with `Shift`)
  - `M`: mute / unmute
  - `0`–`9`: jump to 0%–90% of the video
  - `F`: fullscreen
  - `P`: `Picture-in-Picture`
  - Shortcuts are ignored while a text field is focused, and the read-only playback overlay still swallows input.
- An outdated server (protocol v1 only) now tells you in chat that its Dream Displays is too old instead of silently doing nothing.

### Improvements

- Smoother video playback: each frame is now picked at the moment the game draws it.
- Stored frame buffers are capped, so the picture, popout and preview no longer copy a new frame more often than needed.

### Fixes

- Fixed videos getting stuck at the end with play / pause doing nothing until another video was selected ([#234](https://github.com/arnodoelinger/dreamdisplays/issues/234)).
- Fixed emojis in video and stream titles showing up as boxes; they are now hidden ([#232](https://github.com/arnodoelinger/dreamdisplays/issues/232)).
- Fixed texture binding drifting out of sync with the GL state cache.
- Fixed the game freezing when entering a world on some Windows setups ([#227](https://github.com/arnodoelinger/dreamdisplays/issues/227)).
- Fixed the game crashing on Linux when opening the display menu while a video is playing ([#229](https://github.com/arnodoelinger/dreamdisplays/issues/229)).
- Unstable streams now back off between retries instead of reloading forever, and no longer leave a stalled resolve running after a winner is found.

## Server

### Features

- Curved displays support: displays can be fitted onto stairs and slabs.
- Dropped packet protocol v1 support: ancient client versions are no longer supported and are told to update.

# 1.10.0 Preview 3

## Highlights

- Curved displays
- Dropped packet protocol v1 support
- Keyboard shortcuts in the display menu
- Playback stability fixes
- Some fixes and minor improvements

## Client

### Features

- Curved displays: now you can place them on stairs and slabs (server 1.10.0 Preview 3 or higher required)
- Dropped packet protocol v1 support: players can no longer join on servers with an ancient version
- Added keyboard shortcuts to the display menu:
  - `Space`: play / pause
  - `←` / `→`: seek 5 seconds back / forward (15 seconds with `Shift`)
  - `↑` / `↓`: volume up / down by 5% (10% with `Shift`)
  - `M`: mute / unmute
  - `0`–`9`: jump to 0%–90% of the video
  - `F`: fullscreen
  - `P`: `Picture-in-Picture`

### Improvements

- Reduced CPU usage while `Picture-in-Picture` or the menu preview is open, especially on 4K videos
- Reduced CPU usage of paused displays and displays out of render distance
- Smoother video playback: each frame is now picked at the moment the game draws it, which removes micro-stutters
- Faster seeking: playback resumes as soon as both picture and sound are ready instead of after a fixed buffer
- Videos start a bit faster when several displays are loading at once
- Unstable streams now retry with growing pauses and show an error if they keep failing, instead of reloading forever
- Subtitles now load right away, even when many displays are loading at once
- Improved stability during long watching sessions

### Fixes

- Fixed the game freezing when entering a world on some Windows setups ([#227](https://github.com/arnodoelinger/dreamdisplays/issues/227))
- Fixed the game crashing on Linux when opening the display menu while a video is playing ([#229](https://github.com/arnodoelinger/dreamdisplays/issues/229))
- Fixed videos getting stuck at the end with play / pause doing nothing until another video was selected ([#234](https://github.com/arnodoelinger/dreamdisplays/issues/234))
- Fixed emojis in video and stream titles showing up as boxes; they are now hidden ([#232](https://github.com/arnodoelinger/dreamdisplays/issues/232))
- Fixed a video jumping back to the start on some GPUs right after starting or rejoining
- Fixed volume and brightness showing odd values like 194% instead of 195%
- Fixed a glitched first frame when opening `Picture-in-Picture` or the menu preview during playback
- Fixed videos sometimes never starting to load because a background check hung

## Server

### Features

- Curved displays support
- Dropped packet protocol v1 support: ancient client versions are no longer supported

# 1.10.0.2 Release

Based on Dream Displays [6102d461](https://github.com/arnodoelinger/dreamdisplays/commit/6102d4619db2e8fc79170c15454a7fc48dc76e1f).

## Highlights

- Fixed the display menu tab clicks (playlist / settings) not registering on 26.3: the switch from GLFW to SDL changed the left mouse button index from 0 to 1, and the menu still compared against the raw `0`.
- Mouse button handling now goes through the version-aware `MouseButtons.isLeft` / `isRight` helpers everywhere, so clicks behave consistently across 1.21.11 and 26.3.
- Cleaned up the temporary `[DIAG]` probes added during the tab-click investigation.

## Client

### Fixes

- Display menu: left-clicking the playlist / settings tabs now switches panels again on 26.3 (`MouseButtonEvent.button()` reports 1 for left on SDL, not 0).
- Display menu: playlist, popout, audio-track dropdown, and settings scrollbar clicks use the same version-aware left-button check.
- Suggestions panel: card selection (left) and forget (right) clicks use `MouseButtons.isLeft` / `isRight` in the legacy branch as well.
- Removed temporary diagnostic logging from `DisplayMenu` and `UiScreenBase`.

# 1.10.0.1 Release

Based on Dream Displays [6102d461](https://github.com/arnodoelinger/dreamdisplays/commit/6102d4619db2e8fc79170c15454a7fc48dc76e1f).

## Highlights

- Per-display playlists stored in SQLite/MySQL: add, remove, reorder, skip, approve, and clear.
- Configurable end-of-queue behavior (pause / continue / loop) and add-permission policy (everyone / owner approval / owner only), both persisted in the database.
- Two-tab display menu (playlist / display settings).
- Region access levels (`DisplayAccess`: EVERYONE / REGION / LOCKED) replace the locked/unlocked boolean.
- Experimental Protocol V3 envelope, display groups, and Paper remote-control stick.
- Legacy Protocol V1 removed; clients still on V1 are notified on connect.
- Smoother playback: full libvlc rewrite, two-player A/V split, restored 3D DSP audio, hardware decode by default.
- Claim protection (WorldGuard + optional GriefPrevention / Residence / Lands / Towny).
- Video-derived dynamic lighting and Complementary-only shader patcher.
- Experimental ReplayMod and Flashback compatibility.
- Android support restored (PojavLauncher / FCL / Zalith).
- Scrub preview on demand; stretch mode + GPU-scaled rendering.

## Client

- Playlist tab in the display menu with queue rows, pending approvals, skip/remove/reorder actions, and a URL add box.
- End-behavior and enqueue-policy cycle buttons; both persist to the database through the server.
- F3 debug overlay shows video FPS, stream codec/resolution, frame timings, and decoder.
- Bilibili danmaku overlay with per-display toggle and configurable speed, density, opacity, and filters.
- Danmaku area, speed, density, size, and opacity sliders in the display menu; fixed top-anchored rendering, edge clipping, and erratic per-line font sizes.
- Global audio multiplier now applies to already-playing displays immediately and its slider caption shows the real value.
- Fixed short-loop playback storms: early stream end on looped displays re-resolves instead of replaying, and repeated identical video packets no longer recreate the player.
- Bilibili quality labels, CDN mirror ranking, and fresh resolution per play; fixed 4K blur.
- Search is now direct (URL paste, `BV`/`av` ids) without the external resolver.
- Unrecoverable playback errors now log the detailed libvlc reason (player state + recent libvlc log lines).
- Fixed multiple native player stacking during video switches by extending the old player stop timeout with bounded retry loop.
- Playlist rows now show the adding player's name instead of a UUID fragment; legacy entries fall back to the UUID.
- Fixed switch-time player stacking at the root: `MediaPlayer.stop()` now tears the native players down on the calling thread first, so a control queue blocked by a slow CDN attach can no longer delay the stop past the replacement's creation.
- Fixed playback loop when resuming near VOD end (Flashback/saved time) by treating tail positions as completed and restarting from start
- Server-broadcast or end-of-stream tail positions are no longer re-applied, saved, or reported as resume points, so the cold-start guard can no longer be re-armed every broadcast (the recurring "plays a few seconds, jumps to end, restarts" loop)
- Fixed the remaining replay loop for synced displays: a server timeline target parked in the VOD tail (a persisted end-of-stream position) is treated as a stale completion marker, so the follower no longer drags the player to the tail on every seek cooldown (the recurring "plays the opening seconds, then replays" loop)
- Fixed seeking a paused display destroying the decoder session (every seek then spawned a fresh player on resume), and the seek intent now reports the requested target instead of the not-yet-applied live position, so synced playback no longer snaps back to the pre-seek spot
- Queued start tasks now yield to a stop that arrived meanwhile, so a blocked attach can no longer resurrect a stopped player under its replacement.
- Enabled playlists now advance or pause at end-of-stream instead of replaying the current item.
- Seeking after a stalled player now restarts deterministically at the requested position and re-arms end-of-stream handling.
- Fixed far seeks showing pre-seek video or snapping back before the target loads.
- A stream that dies while its duration is still unresolved is now treated as an early end and re-resolved, instead of being counted as a completed video that paused or advanced the queue half a second in.

## Server

- PlaylistManager: per-display queue with end-behavior auto-advance (pause / continue / loop current) and enqueue policies (everyone / owner approval / owner only).
- Removing the currently playing playlist item now actually switches playback to the item that took its slot (wrapping under loop); exhausting the queue keeps the display idle instead of desyncing the index.
- Playlists persisted in SQLite/MySQL tables (`playlists`, `playlist_items`); cleaned up when a display is deleted.
- `/display group` commands for named groups, membership, shared video, and playback control.
- Fullscreen loop/Esc handling and HUD hiding synced from upstream.
- Selected audio track persists; Twitch/Vimeo/Kick/Bilibili resolve in `/display video`.

# 1.10.0 Preview 2

## Highlights

- Added experimental support for 26.3 version
- Fixed duplicated displays on proxy
- Minor rendering fixes and other improvements

## Client

### Features

- Added experimental support for 26.3 version

### Improvements

- Added stabile support of `Window` mode on macOS

### Fixes

- Fixed a bug where changing the GUI scale while watching a Picture-in-Picture video caused the video to render incorrectly
- Fixed `&nbsp;` on the end of some subtitles
- Fixed subtitles blinking

## Server

### Features

- Added experimental support for 26.3 version

### Improvements

- Added `WorldGuard` as an optional dependency in workflow
- Added `LuckPerms` as an optional dependency for proxy in workflow

### Fixes

- Fixed duplicated displays across servers when using proxy
- Fixed `default_volume` not applying to newly created displays (`0` was dropped on the wire; 50 now matches the 50% client slider)

# 1.10.0 Preview 1

## Highlights

- Subtitles support
- Added `WorldGuard` support
- Replaced the display lock with three access levels: `Everyone`, `Region members` (WorldGuard) and `Locked`
- Added Simplified Chinese translation
- Fixes and improvements (like CPU reduction and displays being unaffected by outlines)

## Client

### Features

- Added subtitles support
- Added support for `WorldGuard` ([#194](https://github.com/arnodoelinger/dreamdisplays/issues/194))
- Replaced the display lock with three access levels: `Everyone`, `Region members` (WorldGuard) and `Locked`
- Removed per-display render distance setting; now displays use client's render distance instead
- Added Simplified Chinese translation ([#180](https://github.com/arnodoelinger/dreamdisplays/pull/180))

### Improvements

- Reduced CPU use of video playback
- Now displays are unaffected by outlines

### Fixes

- Fixed playback restarting itself a second after start when the first frame took longer to arrive
- Fixed the game crashing when the server crashes while a display is playing
- Fixed bad command suggestion syntax after creating a display

## Server

### Features

- Added support for `WorldGuard` ([#194](https://github.com/arnodoelinger/dreamdisplays/issues/194))
- Added Simplified Chinese translation ([#180](https://github.com/arnodoelinger/dreamdisplays/pull/180))

### Fixes

- Filter out drop-column statements during schema migration
- Fixed the database connection pool leaking on plugin reload
- Fixed coroutine error when stopping the server
- Fixed rare `bStats` JSON warnings

# 1.9.6 Release

## Highlights

- Minor display menu improvements and fixes
- Fixed bad selection logic when trying to create a display
- Fixed the picked audio track (language) not being remembered after rejoining
- Codebase improvements, minor refactor and updated dependencies

## Client

### Improvements

- Improved video suggestions panel scale on high GUI scale
- Next suggestions now loads earlier instead of right before you hit the end
- Smoother scrolling for video suggestions and the audio track dropdown
- Enhanced versionizing mechanism ([#210](https://github.com/arnodoelinger/dreamdisplays/pull/210))
- Codebase style improvements and minor refactor
- Updated `FFmpeg` from 8.1.0 to 9.0.0
- Updated project dependencies

### Fixes

- Fixed the picked audio track (language) not being remembered after rejoining, and videos now load directly on that track instead of switching to it right after starting
- Fixed no audio for players whose network setup can't reach the TLS ([#209](https://github.com/arnodoelinger/dreamdisplays/issues/209))
- Fixed videos failing to play entirely for players running an HTTP(S) proxy ([#218](https://github.com/arnodoelinger/dreamdisplays/issues/218))
- Fixed HUD elements (hotbar, health / hunger, chat, minimaps, ...) staying visible over fullscreen videos ([#213](https://github.com/arnodoelinger/dreamdisplays/issues/213))
- Fixed fullscreen videos looping forever even without the looped flag ([#214](https://github.com/arnodoelinger/dreamdisplays/issues/214))
- Pressing Esc on a non-forced fullscreen video now fully stops it (audio included) instead of just hiding it and reappearing 
  on rejoin ([#215](https://github.com/arnodoelinger/dreamdisplays/issues/215)) (server must be 1.9.6 or higher)
- Fixed suggestion thumbnails looking squashed on a squeezed strip on high GUI scale
- Fixed suggestion cards touching the scrollbar with no breathing room on a squeezed strip on high GUI scale
- Fixed video suggestions being covered by a black bar on `1.21.1` ([#208](https://github.com/arnodoelinger/dreamdisplays/issues/208))
- Use actual clicked block face for selection instead of player look direction ([#217](https://github.com/arnodoelinger/dreamdisplays/pull/217))
  (server must be 1.9.6 or higher)
- Resolve other platforms than YouTube using `/display video` command ([#207](https://github.com/arnodoelinger/dreamdisplays/pull/207))
  (server must be 1.9.6 or higher)

## Server

### Fixes

- Use actual clicked block face for selection instead of player look direction ([#217](https://github.com/arnodoelinger/dreamdisplays/pull/217))
- Resolve other platforms than YouTube using `/display video` command ([#207](https://github.com/arnodoelinger/dreamdisplays/pull/207))
- Pressing Esc on a non-forced fullscreen video now fully stops the session once nobody's left watching, instead of
  leaving it dismissed-but-alive to reappear on rejoin ([#215](https://github.com/arnodoelinger/dreamdisplays/issues/215))

# 1.9.3.3 Release

Based on Dream Displays [`86ba1b61`](https://github.com/arnodoelinger/dreamdisplays/commit/86ba1b61).

## Highlights

- **`/display create` and `/display rename` on Paper** 閳?create a display by name, and rename an existing 
  display by id / prefix from the console, matching the UI-driven workflow on other platforms.
- **QR login poll fix** 閳?Bilibili QR login now correctly recognizes `expired` / `scanned` states from the poll 
  response's top-level `code`, so the login screen no longer lingers or mis-handles the QR lifecycle.
- **SQLite storage fix** 閳?the bundled SQLite JDBC driver is relocated for mod isolation and its native library 
  is rebuilt with matching JNI symbols, so singleplayer / integrated servers that force SQLite start without 
  crashing.
- **Flashback replay compat** 閳?a Flashback replay server is detected (by world path) and skips opening its 
  SQLite database, so replaying / exporting no longer leaves `dreamdisplaysx.db` locked and Flashback can clean 
  up its temp folder without errors.

## Server

### Features

- Paper `/display create <name>` and `/display rename <id> <new_name>` subcommands now work from the console.
- Custom JDBC URL support in the storage config.

### Fixes

- Bilibili QR poll now reads the result `code` from the top level of the response, so `86038` (expired) and 
  `86090` (scanned) are classified correctly instead of being treated as pending.
- Flashback replay servers now skip the SQLite / credential init entirely, so no `dreamdisplaysx.db` is ever 
  opened on a replay world.

# 1.9.3.2 Release

Based on Dream Displays [`86ba1b61`](https://github.com/arnodoelinger/dreamdisplays/commit/86ba1b61).

Bilibili playurl / metadata requests keep sending the login cookie, so VIP movies, bangumi, and videos still 
  play at their allowed quality when logged in.

## Highlights

- **Bilibili bangumi / movie playback** 閳?paste `https://www.bilibili.com/bangumi/play/ep<id>` (episode) or 
  `.../ss<id>` (season) and it resolves the season's episode, pulls its DASH stream, and shows the episode title
  / cover.
- **Cached displays are scoped to their creation dimension** 閳?softly-unloaded displays only restore when you're
  in the same dimension, so displays don't leak across nether / end / overworld.

## Client

### Features

- Bilibili bangumi episode (`ep`) and season (`ss`) URLs now resolve to playable streams, with the series + 
  episode title and episode cover shown as metadata.
- Bangumi `video_info` low-quality fallback now keys its progressive stream from `durls` (matching upstream).
- Softly-unloaded (render-distance-cached) displays are tagged with their creation dimension and only restore 
  when the player is back in that dimension.

### Fixes

- Metadata cache keys now cover bangumi episodes (`ep:<id>`) and seasons (`season:<id>`), so their titles / 
  thumbnails persist in the metadata cache.
- Removed the automatic "load Bilibili home recommendations when the panel is empty" behavior 閳?an empty 
  suggestions panel now stays blank until you search or play a video, since the recommendation feed did not work
  reliably.

# 1.9.3.1 Release

Based on Dream Displays 1.9.3 (https://github.com/arnodoelinger/dreamdisplays).

## Highlights

- **QR login auto-close** 閳?the login screen now closes itself once the QR scan completes.
- **QR logout reliability** 閳?`/dlogoff` now reliably deletes the saved server-side credential, even when the 
  integrated server is on 1.21.1.
- **Danmaku overlay cleanup** 閳?disabling a display's danmaku toggle now clears the overlay immediately so stale
  lines don't stay stuck on screen.
- **Danmaku UI tuning** 閳?danmaku display area is now fixed to 25 / 50 / 75 / 100 %, and font size is now small 
  / medium / large (0.5x / 1x / 1.5x).

## Client

### Features

- QR login screen auto-closes on successful login.
- Danmaku display area selector now uses fixed presets: 25 / 50 / 75 / 100 %.
- Danmaku font size selector now uses fixed presets: small (0.5x) / medium (1x) / large (1.5x).
- Suggestions panel now searches Bilibili exclusively (video, bangumi, movie).
- Bilibili search results are ranked: bangumi/movies first, then uploader-name matches, then title matches.
- Bilibili media-type filter added to the suggestions panel: all / video / bangumi / movie.
- Bilibili search loads in pages of 20 results on scroll.
- Search result cards now show a pink **婢堆傜窗閸?* tag for VIP-only content and a yellow **娴犳鍨?* tag for pay-per-view;
  free Bilibili results drop the redundant platform tag.
- Removed the view-count popularity floor so bangumi/movie results (which carry no `play` count) always show up.
- Scrolling right / down to the end of the loaded cards now correctly pages in the next 20 Bilibili results, 
  with id + title deduplication so nothing repeats.
- Debug logs added to the Bilibili search, filter-change, pagination, and card-append paths.

### Fixes

- `/dlogoff` now sends the server logout command on all supported versions; singleplayer worlds no longer 
  re-remember the Bilibili account after logout.
- Disabling danmaku on a single display now immediately clears any visible overlay instead of leaving stale 
  lines on screen.
- Bangumi and movie/TV search now return results: movie/TV uses the correct `media_ft` search type (as PiliPlus 
  does), and results show the real series title.

Based on Dream Displays 1.9.3 (https://github.com/arnodoelinger/dreamdisplays).

## Highlights

- **Merged upstream 1.9.3**: pull in all upstream changes (upstream commit `622e4278`).
- **Per-display danmaku settings** 閳?opacity, font size, speed, display area, type filters.
- **Global Bilibili login** 閳?single account per server/network, broadcast to all players, OP-only,
  with LuckPerms support and cross-server credential sync (SQLite/MySQL).
- **Bilibili account info** 閳?avatar, nickname, and VIP badge at display config top-right.
- **Bilibili bangumi / movie** URL support (`/bangumi/play/ep<id>` and `/ss<id>`).
- **Pause reliability improved** 閳?warm park works with external-process FFmpeg.
- **Fork**: renamed mod/plugin to **Dream DisplaysX**; built-in `zh_cn.json`.

## Client

### Features

- Per-display danmaku settings (opacity, font size, speed, display area, type filters).
- Bilibili account label (avatar, nickname, VIP badge with official image).
- `/dlogoff` command (OP-only); `/dlogin` is now OP-only.
- `zh_cn.json` with full Simplified Chinese translation.
- Bilibili bangumi / movie playback (`ep` / `ss` URLs).
- Bilibili search now covers movies and bangumi in the suggestion grid.
- Quality capped at 1080p; 60fps toggle and 2160p/1440p tiers removed.

### Fixes

- Pause reliability: `canHoldWarm()` instead of `canPark()` 閳?works with external FFmpeg.
- Bilibili 60fps / CDN streams no longer 403 (expanded Referer allow-list).
- Danmaku text HTML-unescaped (`&lt;` 閳?`<`, etc.).
- Danmaku font size only affects new messages (like Bilibili).
- Danmaku track spacing scales with font size.
- SettingsSection scissor no longer clips preview buttons and suggestions.
- DanmakuFilterBar and toggle tooltips now properly translate enabled/disabled.
- VIP badge uses official Bilibili image (`img_label_uri_hans_static`).
- Fixed VIP field names (`vipType` 閳?`type`, `vipStatus` 閳?`status`).
- Downgraded noisy "Seek can't go in place" log to debug.
- Bilibili VOD danmaku now uses protobuf segment API (`/x/v2/dm/list/seg.so`) for full danmaku coverage (same as
  Bilibili's own clients, schema from [PiliPlus](https://github.com/bggRGjQaUbCoE/PiliPlus)).
- Fixed danmaku fetch for cids where the V2 JSON segment endpoint returns 404.
- Fixed Bilibili danmaku JSON parsing compilation errors in segment API implementation.
- TOP/BOTTOM danmaku padding now aligns with SCROLL padding (uses 24px top margin).
- Danmaku overlay clears when toggled off or when a live stream is loaded.
- Restored recommendations panel size (was compressed by danmaku settings rows).
- Fixed SettingsSection areaBottom and owner-action Y placement using wrong padding constant.

## Server

### Features

- **Global Bilibili login**: OP-only `/display login` / `/display logout` commands;
  broadcasts `PlatformCredentials` to all online v2 clients.
- **Cross-server credential sync**: SQLite/MySQL via `SqlCredentialSyncBackend`.
- **LuckPerms support**: `dreamdisplaysx.login` and `dreamdisplaysx.logout` nodes (default OP).

# 1.9.5 Release

## Highlights

- Enhanced README file
- Rendering enhancements and fixes
- `NeoForge` `sqlite-jdbc` fix

## Client

### Improvements

- Enhanced README file ([#186](https://github.com/arnodoelinger/dreamdisplays/pull/186))

### Fixes

- Fixed displays turning into a black rectangle when seen through water or glass
- Fixed persistently mapped PBO frame uploads occasionally corrupting or freezing display textures on Windows (
  [#199](https://github.com/arnodoelinger/dreamdisplays/issues/199))

## Server

### Fixes

- Fixed the `NeoForge` server failing to start with a module resolution error when another mod also bundles 
  `sqlite-jdbc` ([#201](https://github.com/arnodoelinger/dreamdisplays/issues/201))

# 1.9.4 Release

## Highlights

- Added support for Bilibili bangumi URLs (episodes and seasons / movies)
- Some visual and config fixes

## Client

### Improvements

- Added support for Bilibili bangumi URLs (episodes and seasons / movies) (
  [#188](https://github.com/arnodoelinger/dreamdisplays/issues/188))

### Fixes

- Fixed displays created in one dimension appearing at the same coordinates in every other dimension (
  [#192](https://github.com/arnodoelinger/dreamdisplays/issues/192))

## Server

### Fixes

- Fixed server config default volume not applied correctly (
  [#190](https://github.com/arnodoelinger/dreamdisplays/issues/190))
- Fixed user-edited language files being overwritten on every server start / reload


# 1.9.3 Release

## Highlights

- Hotfix: fixed displays being visible through blocks and losing their fog
- Fixed "Couldn't place player in world" error on some `Fabric` / `NeoForge` servers
- Live streams fixes

## Client

### Improvements

- Enlarged default Picture-in-Picture mode from 25% to 33% of screen width
- Improved shader support (now displays use shader's fog)
- Update `yt-dlp` binary every day instead of once per weak
- Shortened the drop-out when a live stream stops serving segments
- Bumped `NewPipeExtractor` version

### Fixes

- Fixed displays being visible through blocks and losing their fog
- Fixed live streams jittering in `Synced` / `Broadcast` playback mode (
  [#191](https://github.com/arnodoelinger/dreamdisplays/issues/191))
- Keep live streams playing past the first manifest and stop timeline drift correction on them (
  [#191](https://github.com/arnodoelinger/dreamdisplays/issues/191))

## Server

### Fixes

- Fixed "Couldn't place player in world" error on some `Fabric` / `NeoForge` servers

# 1.9.2 Release

## Highlights

- Performance improvements to frame scaling and pause / resume
- Displays now render on top of shaders instead of being affected by them
- Some improvements like a crash on newer `Velocity` versions
- Minor fixes and codebase refactoring

## Client

### Improvements

- Displays are no longer affected by shaders
- Pausing and resuming playback is now instant
- YouTube connections are pre-warmed on server join, cutting the delay before the first frame resolves
- Frame scaling now runs band-parallel across cores instead of on a single core
- Added `LuckPerms` as an optional dependency in the release workflow
- Removed unused suppression annotations and refactored minor stuff (
  [#183](https://github.com/arnodoelinger/dreamdisplays/pull/183))
- General codebase improvements ([#184](https://github.com/arnodoelinger/dreamdisplays/pull/184))

### Fixes

- Fixed clock jumps when pausing
- Fixed a frame nudge / jump right after resuming from pause
- Fixed duplicated translations on Crowdin

## Server

### Fixes

- Fixed `Velocity` support by using the correct inject annotation for newer versions (
  [#182](https://github.com/arnodoelinger/dreamdisplays/pull/182))

# 1.9.1 Release

## Highlights

- Native playback improvements, more smooth playback and near-instant seeking
- Low connection client improvements
- Minor fixes and improvements

## Client

### Improvements

- Native playback improvements
- Seeking is now near-instant, even when jumping far ahead or across a long video
- Videos now start playing with a small head start instead of racing the stream from the first frame, so an
  uneven connection no longer shows up as stutter
- Reduced the CPU work a playing display costs per video frame
- Stability improvements for low connection clients
- Security improvements for custom media
- Updated project dependencies and its usages
- Simplified codebase documentation
- Some codebase improvements and refactoring

### Fixes

- Fixed stuttering during the first seconds of playback, and again for several seconds after each seek
- Fixed the picture freezing, or crawling at a few frames per second, whenever playback fell behind the sound
- Fixed playback occasionally stopping with an unrecoverable stream error after seeking

## Server

### Improvements

- Security improvements for custom media

# 1.9.0 Release

## Highlights

- Custom media support: paste a direct link, or file-host (Google Drive, Dropbox, imgur, etc.) share link, and 
  play it on
  a display
- Full Twitch, Vimeo, Kick, and Bilibili support
- `NeoForge` server support, including single-player
- New `Fullscreen` and `Borderless` display modes, with a new `/display fullscreen` command for events and 
  presentations
- Proxy support: `Bungeecord` & `Velocity` for all popular server software
- 3D acoustics for displays: occlusion, air absorption, and raytraced room reverb
- Audio track selector: select your language right in the display menu!
- Filter button: filter out unwanted suggestions
- New `/display schedule` and `/display name` commands
- Full `LuckPerms` support on `Fabric` / `NeoForge` servers
- Added YouTube chapter markers
- Improved `Dream Displays` wiki
- Various other fixes and improvements

## Client

### Features

- `NeoForge` server support (including single-player) (
  [#95](https://github.com/arnodoelinger/dreamdisplays/issues/95))
- Full Twitch support
- New Borderless and Fullscreen display modes, with a new `/display fullscreen` command for events and 
  presentations
  ([#135](https://github.com/arnodoelinger/dreamdisplays/pull/135))
- Added custom video support and file-host share link support (Google Drive, Dropbox, imgur, etc.) 閳?paste a 
  direct link
  to any video and play it on a display (server must be 1.9.0 or higher)
- Added Twitch, Kick, Vimeo, and Bilibili support (
  [#129](https://github.com/arnodoelinger/dreamdisplays/pull/129), 
  [#129](https://github.com/arnodoelinger/dreamdisplays/pull/156), 
  [#173](https://github.com/arnodoelinger/dreamdisplays/issues/173))
- Added 3D acoustics for displays: sound is muffled by walls (occlusion), loses highs over distance (air 
  absorption),
  and picks up room / cave reverberation raytraced from nearby blocks and their material; e.g., stone reflects, 
  wool
  absorbs ([#147](https://github.com/arnodoelinger/dreamdisplays/pull/147))
- Added an audio track selector, so you can pick your language right in the display menu
  ([#149](https://github.com/arnodoelinger/dreamdisplays/pull/149))
- Added `/display schedule` command to schedule a video to play at a specific time
- Added `/display name` command ([#151](https://github.com/arnodoelinger/dreamdisplays/pull/151))
- Changed some display commands syntax: now you can choose the display by its ID or by looking at it and typing 
  "this"
- Added support for saving and restoring the last known playback position everywhere, and each display's custom 
  render
  distance across game restarts
- Added distance-based quality: a display now steps its video quality down as you move away from it (one step at
  66% of
  its render distance, two steps at 75%)
- Added YouTube chapter markers
- Added a filter button
- Added click sounds when clicking buttons in the display menu
- Gray-out only seekbar and near buttons when the display isn't ready yet, instead of the whole menu
- Added [Crowdin](https://crowdin.com/project/dreamdisplays) integration
  ([#141](https://github.com/arnodoelinger/dreamdisplays/pull/141))
- Brought back `NeoForge` 1.21.11 releases to the [corporate ad dispenser](https://www.curseforge.com/)

### Improvements

- Improved displays performance ([#131](https://github.com/arnodoelinger/dreamdisplays/pull/131))
- Reduced native decode-path overhead on every frame, for smoother in-process playback
- Increased stall watchdog threshold from 30 to 45 seconds to avoid false positives on slow networks
- Added scrubbing preview on the seek bar (frame preview on hover)
- Repeat all videos for all platforms on every playback mode (server must be 1.9.0 or higher)
- Renamed the `Synchronization` setting to `Playback mode` and its tooltip now briefly explains each mode (
  `Local`,
  `Synced`, `Broadcast`)
- Default video quality is now 1080p instead of 720p, falling back to the closest available lower quality when 
  1080p
  isn't offered
- Raised the `Broadcast` quality cap from 360p to 720p
- The quality performance warning in the display menu now only appears above 1080p instead of at 1080p and up
- Enhanced UI components ([#148](https://github.com/arnodoelinger/dreamdisplays/pull/148))
- Now recommendations are endlessly scrolling
- Enhanced ambient grid ([#136](https://github.com/arnodoelinger/dreamdisplays/pull/136))
- All sliders now have snap behavior and fixed subdivisions for better precision
- Improved popout context menu positioning
- Improved scrollbars: now you can drag them
- Retry on "Not all references are available" error instead of fatal erroring
- Removed the greyed-out buttons state while a display isn't ready yet
- Added an author's avatar and a verified badge next to their name
- Enhanced cursor handling for 1.21.11
- Improved `Gradle` build system, so it looks less like a frankenstein
  ([#150](https://github.com/arnodoelinger/dreamdisplays/pull/150))
- Improved platform resources structure
- Codebase improvements: more Kotlin analogues instead of Java imports, optimized imports
- Improved KDoc documentation in the codebase
- Improved wiki

### Fixes

- Fixed video sometimes freezing indefinitely
- Fixed a `Synced` / `Broadcast` display sometimes getting stuck on "Waiting for video..." forever
  ([#138](https://github.com/arnodoelinger/dreamdisplays/issue/138))
- Fixed "Unrecoverable stream failure" error when using Iris shaders
  ([#146](https://github.com/arnodoelinger/dreamdisplays/issue/146))
- Fixed live resume, live quality switches, and stall recovery blocking every other play / pause / seek / etc. 
  action on
  the display for the whole network re-resolve
- Fixed some videos getting a permanently broken stream (403 Forbidden) instead of falling back to a working one
- Fixed retries being silently unlimited when a resolved stream failed to open right away
- Fixed the background quality refresher endlessly restarting a live stream when the closest available rendition
  didn't
  exactly match the requested quality
- Fixed video getting stuck when seeking right after changing quality
  ([#121](https://github.com/arnodoelinger/dreamdisplays/issues/121))
- Fixed a failed quality switch permanently blocking re-selecting that same quality
- Loop `Local` displays on instead of freezing
- Fixed disappearing suggestions in some cases after a stutter / lag spike, requiring a seek to unstick it
- Fixed disappearing video preview when pausing and returning to the menu
- Fixed restoring display snapshots from prior sessions
- Fixed a display first sighted outside the client's render distance staying invisible until the server's next 
  periodic
  broadcast
- Fixed a stale pre-seek frame occasionally slipping through and briefly rewinding the picture right after a 
  seek
- Fixed the reappearance bridge occasionally playing audio from just before a seek instead of the resumed 
  position
- Fixed occasional stutter and dropped opening frames right after opening or seeking a video, caused by a 
  leftover
  `FFmpeg` buffering flag
- Fixed the warm-park pool TTL being too short
- Fixed the display menu's video preview being fit to the display's own block shape instead of the video's 
  aspect ratio
- Fixed audio diagnostics from a just-ended session occasionally being spliced into the next one's error report
- Suppressed repeat media errors for 15 s after retry

## Server

### Features

- Support `Bungeecord` and `Velocity`
- `NeoForge` server support ([#95](https://github.com/arnodoelinger/dreamdisplays/issues/95))
- New command: `/display fullscreen` for events and presentations
  ([#135](https://github.com/arnodoelinger/dreamdisplays/pull/135))
- Full `LuckPerms` support on `Fabric` / `NeoForge` servers
  ([#128](https://github.com/arnodoelinger/dreamdisplays/pull/128))
- Added a `[custom_media]` config section and a `dreamdisplays.custom` permission to control whether players may
  play
  their own links (Vimeo, Kick, and direct files), with optional per-host allow / blocklists
- `/display video` now accepts any supported link, not only YouTube URLs
- Added `max_displays_per_player` config limit and wired up the `create_bypass` permission and
  `fullscreen.quality_cap` setting
- Added explosion protection for `Fabric` and `NeoForge` servers

### Improvements

- Reduced per-player memory overhead on long-running servers with many unique joins
- `Dream Displays` security improvements
- Added a `storage.use_ssl` option in `config.toml` to enable TLS on the `MySQL` connection (was hardcoded off)
- Repeat all videos for all platforms on every playback mode
  ([#127](https://github.com/arnodoelinger/dreamdisplays/pull/127))
- `Fabric` / `NeoForge` server display deletion now notifies nearby clients itself, matching `Paper`, so a 
  future caller
  can't forget to broadcast
- `/display delete` is now available to everyone for their own displays
- Added hover and preview fade effects, plus a ghost handle, to the seekbar
- More modularization and cleanup, more Kotlin analogues instead of Java imports, optimized imports
- Improved KDoc documentation in the codebase
- Improved wiki

### Fixes

- Fixed display areas not being protected from enderman pickup, wither / silverfish breaking blocks, fire, and
  self-exploding blocks (beds, respawn anchors)
- Fixed some display commands being accepted from a player who isn't actually near the display
- Fixed a forced-locked `Broadcast` display being switchable back to another mode
- Fixed a reported video duration being trusted from any player anywhere on the server
- Fixed the Picture-in-Picture pin packet being able to flood the server with disk writes
- Now fullscreen command flags are fixed to stop command-tree blowup on join
  ([#164](https://github.com/arnodoelinger/dreamdisplays/issue/164))
- Fixed displays removed by the startup material-validation sweep not telling online players to forget them, 
  leaving
  ghost displays until reconnect
- Fixed deleted displays leaking their legacy v1 sync state, which kept being carried by the periodic broadcast
- Fixed the staggered display list send to a joining player not stopping when the player disconnected mid-send

# 1.9.0 Preview 5

## Highlights

- Hotfix: fixed explosion display protection mixin crash
- Fixed audio issues in `Fabric` 1.21.1 & 1.21.11 versions

## Client

### Fixes

- Fixed audio issues when in `Enhanced` / `Advanced` 3D audio mode for `Fabric` 1.21.1 & 1.21.11 versions
- Fixed playback picked the lowest-bitrate rendition of an untagged track

## Server

### Fixes

- Fixed explosion display protection mixin crash (
  [#161](https://github.com/arnodoelinger/dreamdisplays/issue/161))

# 1.9.0 Preview 4

## Highlights

- Custom videos: paste a direct link to any video and play it on a display
- File-host share link support 閳?Google Drive, Dropbox, imgur, etc.
- Kick and Vimeo support
- Filter button
- Some fixes and improvements

## Client

### Features

- Added custom video support, so you can paste a direct link to any video and play it on a display (server must 
  be 1.9.0
  or higher)
- Added file-host share link support 閳?Google Drive, Dropbox, imgur, etc. (server must be 1.9.0 or higher)
- Added Kick support
- Added Vimeo support
- Added filter button

### Improvements

- Repeat all videos for all platforms on every playback mode (server must be 1.9.0 or higher)

## Server

### Features

- Added a `[custom_media]` config section and a `dreamdisplays.custom` permission to control whether players may
  play
  their own links (Vimeo, Kick, and direct files), with optional per-host allow / blocklists
- `/display video` now accepts any supported link, not only YouTube URLs
- Added `max_displays_per_player` config limit and wired up the `create_bypass` permission and 
  `fullscreen.quality_cap`
  setting
- Add explosion protection for `Fabric` and `NeoForge` servers

### Improvements

- Repeat all videos for all platforms on every playback mode

### Fixes

- Fixed the Picture-in-Picture pin packet being able to flood the server with disk writes
- Fixed a reported video duration being trusted from any player anywhere on the server
- Fixed some display commands being accepted from a player who isn't actually near the display
- Fixed a forced-locked `Broadcast` display being switchable back to another mode
- Fixed display areas not being protected from enderman pickup, wither / silverfish breaking blocks, fire, and
  self-exploding blocks (beds, respawn anchors)
- Fixed HTTP responses (media metadata, thumbnails, resolved segments) being buffered into memory with no size 
  limit
- Fixed Velocity / proxy disconnect from unsynced fullscreen command argument type
  ([#138](https://github.com/arnodoelinger/dreamdisplays/issue/153))

# 1.9.0 Preview 3

## Highlights

- 3D audio support
- Language selector right in the display menu
- Now recommendations are endlessly scrolling
- [Crowdin](https://crowdin.com/project/dreamdisplays) platform integration
- Fixed some bugs, including crash on `Fabric` 1.21.11
- New Gradle build system
- Some other minor improvements

## Client

### Features

- Added 3D acoustics for displays: sound is now muffled by walls (occlusion), loses highs over distance (air
  absorption), and picks up room / cave reverberation raytraced from nearby blocks and their material; e.g., 
  stone
  reflects, wool absorbs ([#147](https://github.com/arnodoelinger/dreamdisplays/pull/147))
- Added audio track selector, so you can select your language right in the display menu
  ([#149](https://github.com/arnodoelinger/dreamdisplays/pull/149))
- Added subtitles support ([#151](https://github.com/arnodoelinger/dreamdisplays/pull/151))
- Added click sounds when clicking on buttons in the display menu
- Added [Crowdin](https://crowdin.com/project/dreamdisplays) integration
  ([#141](https://github.com/arnodoelinger/dreamdisplays/pull/141))

### Improvements

- Enhanced UI components ([#148](https://github.com/arnodoelinger/dreamdisplays/pull/148))
- Now recommendations are endlessly scrolling
- Enhanced cursor handling for 1.21.11
- Improved popout context menu positioning
- Improved scrollbars: now you can drag them
- Retry on "Not all references are available" error instead of fatal erroring
- Removed greying out buttons feature when the display is not ready yet
- Added author's avatar by their name
- Added verified badge by author's name
- Improved Gradle build system, so that looks less like a frankenstein
  ([#150](https://github.com/arnodoelinger/dreamdisplays/pull/150))
- Improved platform resources structure
- Use more Kotlin analogues instead of Java imports
- Optimized imports

### Fixes

- Fixed "Unrecoverable stream failure" error when using Iris shaders
  ([#146](https://github.com/arnodoelinger/dreamdisplays/issue/146))
- Fixed a `Synced` / `Broadcast` display sometimes getting stuck on "Waiting for video..." forever
  ([#138](https://github.com/arnodoelinger/dreamdisplays/issue/138))
- Fixed disappearing video preview when pausing and returning to the menu
- Fixed video sometimes freezing indefinitely
- Fixed disappearing suggestions in some cases after a stutter / lag spike, requiring a seek to unstick it
- Fixed retries being silently unlimited when a resolved stream failed to open right away
- Fixed some videos getting a permanently broken stream (403 Forbidden) instead of falling back to a working one
- Loop `Local` displays on instead of freezing

## Server

### Fixes

- Fixed crash on `Fabric` 1.21.11 caused by invalid `BareTokenArgumentType` registration
  ([#137](https://github.com/arnodoelinger/dreamdisplays/issue/137))
- Use more Kotlin analogues instead of Java imports
- Optimized imports

# 1.9.0 Preview 2

## Highlights

- Hotfix: fixed an issue that could significantly increase world loading times for all players
- Brought back `NeoForge` 1.21.11 releases to the [corporate ad dispenser](https://www.curseforge.com/)
- Now you can set video URL in `/display fullscreen` command
- Some other minor improvements

## Client

### Features

- Brought back `NeoForge` 1.21.11 releases to the [corporate ad dispenser](https://www.curseforge.com/)

### Improvements

- Renamed the `Synchronization` setting to `Playback mode` and its tooltip now briefly explains each mode
- (`Local`, `Synced`, `Broadcast`)
- Fullscreen displays in Picture-in-Picture mode are now 33% bigger
- Now fullscreen and Picture-in-Picture displays survive rejoins
- Updated messages mentioning `YouTube` to also reflect `Twitch` support

## Server

### Improvements

- Enhanced target selector format for `/display fullscreen` (e.g. `@a` no longer needs quotes)
- Added `url` option for `/display fullscreen`
- Added `/display fullscreen` to `/display help`, and incomplete `/display fullscreen` commands now show its 
  usage
  instead of a generic error
- Updated messages mentioning `YouTube` to also reflect `Twitch` support
- Added hover and preview fade effects to seekbar
- Added ghost handle when seeking

### Fixes

- Fixed an issue that could significantly increase world loading times
- Fixed players being unable to join at all right after the previous fix, caused by the new 
  `/display fullscreen`
  selector format

# 1.9.0 Preview 1

## Highlights

- `NeoForge` server support, including single-player
- Full Twitch support alongside YouTube
- New `/display fullscreen` command, great for events and presentations
- Scrubbing preview on the seek bar
- Full `LuckPerms` integration
- UI, resolving, codebase improvements and some bugfixes

## Client

### Features

- `NeoForge` server support (including single-player) (
  [#95](https://github.com/arnodoelinger/dreamdisplays/issues/95))
- Full Twitch support ([#129](https://github.com/arnodoelinger/dreamdisplays/pull/129))
- New Borderless and Fullscreen display modes ([#135](https://github.com/arnodoelinger/dreamdisplays/pull/135))
- New command: `/display fullscreen` for events and presentations
  ([#135](https://github.com/arnodoelinger/dreamdisplays/pull/135))
- Added support for saving and restoring the last known playback position everywhere
- Added support for saving and restoring each display's custom render distance across game restarts

### Improvements

- Enhanced UI components
- Now all sliders have snap behavior and fixed subdivisions for better precision
- Improved displays performance ([#131](https://github.com/arnodoelinger/dreamdisplays/pull/131))
- Added scrubbing preview on the seek bar (frame preview on hover)
- Reduced native decode-path overhead on every frame, for smoother in-process playback
- Increased stall watchdog threshold from 30 to 45 seconds to avoid false positives on slow networks
- Enhanced ambient grid ([#136](https://github.com/arnodoelinger/dreamdisplays/pull/136))
- Codebase improvements

### Fixes

- Fixed restoring display snapshots from prior sessions
- Fixed the background quality refresher endlessly restarting a live stream when the closest available rendition
  didn't
  exactly match the requested quality
- Fixed the display menu's video preview being fit to the display's own block shape instead of the video's 
  aspect ratio
- Fixed video getting stuck when seeking right after changing quality
  ([#121](https://github.com/arnodoelinger/dreamdisplays/issues/121))
- Fixed a stale pre-seek frame occasionally slipping through and briefly rewinding the picture right after a 
  seek
- Fixed a failed quality switch permanently blocking re-selecting that same quality
- Fixed the reappearance bridge occasionally playing audio from just before a seek instead of the resumed 
  position
- Fixed live resume, live quality switches, and stall recovery blocking every other play / pause / seek / etc. 
  action on
  the display for the whole network re-resolve
- Fixed a display first sighted outside the client's render distance staying invisible until the server's next 
  periodic
  broadcast
- Fixed audio diagnostics from a just-ended session occasionally being spliced into the next one's error report
- Fixed occasional stutter and dropped opening frames right after opening or seeking a video, caused by a 
  leftover
  `FFmpeg` buffering flag
- Fixed the warm-park pool TTL being too short

## Server

### Features

- `NeoForge` server support ([#95](https://github.com/arnodoelinger/dreamdisplays/issues/95))
- Full `LuckPerms` support on `Fabric` / `NeoForge` servers
  ([#128](https://github.com/arnodoelinger/dreamdisplays/pull/128))
- New command: `/display fullscreen` for events and presentations
  ([#135](https://github.com/arnodoelinger/dreamdisplays/pull/135))

### Improvements

- `/display delete` is now available to everyone for their own displays
- Codebase improvements: more modularization and cleanup
  ([#127](https://github.com/arnodoelinger/dreamdisplays/pull/127))
- `Fabric` / `NeoForge` server display deletion now notifies nearby clients itself, matching `Paper`, so a 
  future caller
  can't forget to broadcast
- Added a `storage.use_ssl` option in `config.toml` to enable TLS on the `MySQL` connection (was hardcoded off)
- Reduced per-player memory overhead on long-running servers with many unique joins
- Dream Displays security improvements
- Codebase improvements

### Fixes

- Fixed displays removed by the startup material-validation sweep not telling online players to forget them, 
  leaving
  ghost displays until reconnect
- Fixed deleted displays leaking their legacy v1 sync state, which kept being carried by the periodic broadcast
- Fixed the staggered display list send to a joining player not stopping when the player disconnected mid-send

# 1.8.8 Release

## Highlights

- UI improvements like gradient fill, shimmer effects, and more place for suggestions
- Enhanced media player stability and performance; now seeks are smoother and faster
- Enhanced native logging and error handling
- Fix `Fabric` 1.21.1 display rendering
- Fixed some minor issues and edge cases

## Client

### Features

- Added gradient fill and shimmer effects for thumbnails and loading states

### Improvements

- Pausing now keeps the decoder warm on every pipeline, so resume is instant instead of restarting the stream
- Seeking no longer tears the whole session down before reconnecting: the picture holds its last frame while the
  target
  position warms up in the background, then jumps 閳?including the loop wrap-around in synced / broadcast modes
- The first decoded frame is now shown immediately on start and seek instead of waiting for the playback cushion
  to fill
- Stream startup got faster: `FFmpeg` no longer probes the container with its default 5 MB / 5 s window
- Stall recovery now reconnects in the background while the picture holds its last frame instead of blanking
- Reduced render overhead on 26.x versions
- Removed unreachable frame-resize handling from the video reader loop
- Updated the in-process YouTube resolver `NewPipeExtractor`
- Enhanced `LAV` decoder with cached packets
- Enhanced natives logging and error handling
- Enhanced thumbnail's quality

### Fixes

- Fixed `Fabric` 1.21.1 display rendering
- Fixed two different videos sharing the same thumbnail when their IDs differed only by letter case
- Fixed a failed thumbnail registration being able to crash the game
- Fixed a rare race during quality switches that could destroy the live display textures and leave the screen 
  rendering
  through dead handles
- Fixed display teardown leaving already-freed textures reachable, which could lead to rendering through dead 
  handles
- Fixed player initialization callbacks getting lost when registered right as initialization finished
- Fixed the reappearance audio bridge potentially starting mid-sample, which could produce noise
- Fixed several retrying displays being able to block every other display's initialization
- Fixed leaked `yt-dlp` subprocesses when the fast in-process resolver crashed mid-race

## Server

### Fixes

- Fixed displays with long URLs on `MySQL`
- Fixed display deletion logic and enhanced `Multiverse`-like projects compatibility
- Fixed legacy sync packets being able to store an arbitrarily large video duration on the server

# 1.8.7 Release

## Highlights

- Hotfix for 1.21.1 servers
- Fixed video freezing / losing audio after seeking
- Fixed default volume protocol
- Better shaders compatibility

## Client

### Improvements

- Enhanced compatibility with specific shaders

### Fixes

- Fixed default volume protocol that was not working
- Fixed video freezing / losing audio after seeking or pausing when the selected quality isn't actually 
  available
  ([#121](https://github.com/arnodoelinger/dreamdisplays/issues/121))
- Fixed video restarting right at the end of a video when the audio track finished a moment before the video did
- Fixed z-fighting when player is very far away from the display

## Server

### Fixes

- Fixed Java 25 conflict in 1.21.1
- Fixed default volume protocol that was not working
- Fixed doubled message about plugin's startup

# 1.8.6 Release

## Highlights

- Hotfix for `Fabric` 1.21.11 & 26.1.2

## Client

### Improvements

- Enhanced versionizing for Modrinth and GitHub releases

### Fixes

- Fix critical crash for `Fabric` 1.21.11 & 26.1.2 (
  [#118](https://github.com/arnodoelinger/dreamdisplays/issues/118))

## Server

No changes.

# 1.8.5 Release

## Highlights

- 1.21.1 support
- All displays now default to 50% volume
- Fix critical crash on `Fabric`
- Some fixes and codebase improvements

## Client

### Features

- Added support for Minecraft 1.21.1

### Improvements

- All displays now default to 50% volume
- Previews have replaced snapshots
- Now versions have pretty style format
- Discord publisher integration
- Replaced `GSON` library with `kotlinx.serialization` for better maintainability and performance
- Enhanced safety comments in unsafe blocks in Rust natives
- Changed author's name arsmotorin to arnodoelinger
- Some dependecies updates

### Fixes

- Fixed Picture-in-Picture playing ahead of the in-world display; it now stays in sync
- Fixed critical crash when trying to delete an invalid display in single-player on `Fabric`

## Server

### Features

- Added support for Minecraft 1.21.1
- Added `default_volume` option in `config.toml`, so server owners can now set the default volume for all 
  players

### Improvements

- Previews have replaced snapshots
- Now versions have pretty style format
- Replaced `GSON` library with `kotlinx.serialization` for better maintainability and performance

### Fixes

- Fixed critical crash when trying to delete an invalid display on `Fabric` servers

# 1.8.4 Release

## Client

### Improvements

- Improved experimental API
- Readded 26.2 version to `Paper` building system
- Improved media playback smoothness, especially around frame pacing and short playback stalls
- Improved pause and resume behavior, including warm resume for supported sessions
- Improved video loading, thumbnails, search suggestions, and replay caches for faster repeated loads
- Improved media links, network requests, and JSON handling for more consistent video resolving
- Improved local display settings saving so settings survive crashes and future updates better
- Reduced extra background threads in media tasks
- Synced and broadcast displays now default to 50% volume instead of 100%
- Improved Dream Displays security

### Fixes

- Fixed incompatibilities with high-quality shaders (
  [#108](https://github.com/arnodoelinger/dreamdisplays/issues/108))
- Fixed unnecessary sync corrections while media is paused or parked
- Fixed a rare internal service lookup issue that could affect features with multiple service implementations

## Server

### Improvements

- Improved experimental API
- Improved report cooldown handling under repeated report attempts
- Improved media links, network requests, and JSON handling for server-side media features
- Improved saved display storage so display data is safer across restarts and crashes
- The mod update notification is now shown once per server session
- Improved Dream Displays security

### Fixes

- Fixed several report cooldown edge cases
- Fixed the mod update notification formatting on `Fabric` servers
- Fixed several packet protocol v2 validation edge cases during connection and packet decoding
- Fixed audio-language validation before saving and rebroadcasting it
- Fixed a rare internal service lookup issue that could affect features with multiple service implementations

# 1.8.3 Release

## Client

### Improvements

- Improved experimental API
- Hardened background maintenance tasks against hanging the game on exit
- Reworked background networking, thumbnail, and cache work onto a unified coroutine scheduler for cleaner 
  shutdown and
  fewer idle threads
- Display targeting now only triggers on the screen's own block face instead of the whole block
- Enhanced documentation in codebase
- Updated version dependencies
- Improved Dream Displays security

### Fixes

- Fixed 360p quality lock in some cases
- Fixed the display menu preview blitting a just-released texture during a quality switch, causing repeated 
  "Missing
  resource" warnings and a GL error

## Server

### Improvements

- Improved experimental API
- Improved display data saving
- Improved version parsing
- Moved webhook reports and `Fabric` database saves off the main server thread
- Enhanced documentation in codebase
- Updated version dependencies
- Improved Dream Displays security

### Fixes

- Fixed periodic display / player update ticks running on an async scheduler on `Paper` servers
- Fixed unsafe async `Bukkit` / `Paper` API usage
- Fixed displays not being saved until the server shuts down cleanly, so a crash could lose newly created or 
  edited
  displays
- Fixed display owners on `Paper` servers needing extra permission to delete their own display, unlike `Fabric`
- Fixed a malformed legacy network packet being able to crash decoding instead of being safely rejected
- Fixed broadcast displays briefly losing their quality clamp right after reconnecting until the server resent 
  it
- Fixed the display cache file being able to get corrupted if the game / server crashed mid-save
- Fixed a race that let concurrent reports slip past the report cooldown
- Fixed default permissions; (local), synced and broadcast are for all players, no only for OPs

# 1.8.2 Release

## Client

### Improvements

- YouTube videos now load a bit faster
- Smoothed out a brief stutter that could happen right when a video changed
- Tightened how video links are handled, with length limits and network-only access to keep them from being 
  abused
- Enhanced error screen when video loading fails
- Enhanced video loading animation
- Added 26.2 version to Paper building system
- Improved Dream Displays security

### Fixes

- Fixed audio cutting out after about 10 seconds (
  [#107](https://github.com/arnodoelinger/dreamdisplays/pull/107))
- Fixed repeating video playback in local playback mode

## Server

### Improvements

- Players can no longer spam the report system
- Improved Dream Displays security

# 1.8.1 Release

## Client

### Features

- Added experimental support of native optimizations for 1.21.11

### Improvements

- Improved translations for Russian and Ukrainian languages
- Improved `FFmpeg` download logging and unpacking flow
- Adopted Rust 2024 edition for natives and enhanced log handling

### Fixes

- Fixed vertex format crash on `Fabric` 1.21.11
- Reduced log spam

## Server

### Improvements

- Improved translations for Russian and Ukrainian languages

### Fixes

- Single-player displays are now stored per-world instead of the global database
- Replaced hardcoded max dimensions with placeholders

# 1.8.0 Release

## Highlights

- Added support for Minecraft 26.2
- Brought back Minecraft 1.21.11 support ([#91](https://github.com/arnodoelinger/dreamdisplays/pull/91))
- Added a native Rust media pipeline with `FFmpeg` and in-process LAV decoding
- Added stable `Vulkan` support for display rendering (`OpenGL` rendering is still supported)
- Replaced the old synchronization mode with new local, synced, and broadcast playback modes
- Added a new packet protocol v2
- Reduced CPU usage by up to 50閳?0鑴?on tested hardware scenarios (Java 25 required)
- Improved video stream resolving speed by up to 10閳?2鑴?in supported cases

## Client

### Features

- Added support for Minecraft 26.2
- Brought back Minecraft 1.21.11 support ([#91](https://github.com/arnodoelinger/dreamdisplays/pull/91))
- Added a new packet protocol v2
- Added fallback support for protocol v1, but v1 is now deprecated and will be removed in the future
- Introduced an unstable client-side API that will be scaled in the future
- Switched the multiversion system to `Stonecutter`, so old versions will be supported too
- Added stable `Vulkan` support for display rendering (`OpenGL` rendering is still supported)
- Replaced the old synchronization mode with new playback modes (server 1.8.0+ required)
- Added local, synced, broadcast playback modes (server 1.8.0+ required)
- Support vertical displays (server 1.8.0+ required)
- Added a native Rust media pipeline
- Integrated `FFmpeg` into the native media pipeline
- Added in-process LAV backend for video decoding
- Added GPU YUV / NV12 rendering path
- Added planar display textures for native video frames
- Added dynamic frame format support for native video frames
- Added improved cursor handling in the display menu
- Increased the default render distance to 96 blocks
- Switched display visibility logic from block-based checks to chunk-based checks
- Increased the effective display rendering range from 2 chunks to 12 chunks
- Reduced CPU usage by up to 50鑴?on tested mid-range hardware scenarios (Java 25 required)
- Reduced CPU usage by up to 70鑴?on tested low-end hardware scenarios (Java 25 required)
- Improved video stream resolving speed by up to 10閳?2鑴?in supported cases
- Added seamless and faster video quality changes
- Improved shader compatibility
- Added more anonymous telemetry data to improve development, compatibility, and stability
- Added a fresher mod icon
- Improved several menu icons

### Improvements

- Improved media player performance thanks to the native media pipeline
- Improved video frame processing stability
- Improved brightness handling in the video frame pipeline
- Added a more efficient native video frame path
- Reduced expensive CPU-side frame conversion work
- Improved GPU upload behavior for video frames
- Improved realtime-safe stream selection
- 60 FPS stream selection is now opt-in
- Improved `yt-dlp` quality fallback logic
- Improved `yt-dlp` resolver failure handling
- Improved video startup behavior when stream resolving fails
- Improved detection of DRM-protected videos
- DRM-protected videos now fail faster and more gracefully
- Improved cookie handling
- Improved process management for external media tools
- Improved display rendering stability on larger displays
- Improved display rendering stability at longer distances
- Improved compatibility with shader mods
- Improved compatibility with `VulkanMod`
- Improved Picture-in-Picture display sizing logic
- Improved display menu behavior on different GUI scales
- Improved display menu icon behavior
- Improved locked display handling
- Improved temporary focus mute behavior
- Improved unsafe filename handling for server display cache files
- Improved client texture creation validation
- Replaced the old `AbstractConfig` usage with the default config implementation
- Replaced custom logging usage with LoggerFactory
- Reorganized the project structure
- Improved Gradle configuration
- Improved workflows
- Improved the publishing system
- Removed old Gradle cache configuration
- Removed INotSleep's utils
- Simplified multiple internal code paths
- Cleaned up old compatibility code
- Updated dependencies
- Added many small internal cleanups, simplifications, and stability improvements

### Fixes

- Fixed a critical crash on `Fabric` 1.21.11
- Fixed a critical `Quilt` entry point crash
- Fixed an ancient `NeoForge` and IntelliJ IDEA compatibility issue
- Fixed `NeoForge` client shutdown on normal server disconnect
- Fixed FFmpeg extraction on Linux ([#93](https://github.com/arnodoelinger/dreamdisplays/issues/93))
- Fixed incompatibility between the popout window and `Vivecraft`
- Fixed GUI scale handling in the display menu
- Fixed several shader compatibility issues
- Fixed `VulkanMod` compatibility issues
- Fixed strange red and green screen blinking while loading videos
- Fixed quality fallback to 360p when `yt-dlp` fails
- Fixed incorrect waiting behavior for DRM-protected videos
- Fixed Picture-in-Picture mode display size calculation
- Fixed render distance localization
- Fixed locked display abuses
- Fixed the false locked display icon in the display menu
- Fixed temporary focus mute overwriting the user's mute setting
- Fixed unsafe server display cache filenames breaking on some systems
- Fixed invalid display sizes creating broken client textures
- Fixed several display menu edge cases
- Fixed several native frame pipeline edge cases
- Fixed several video resolver edge cases
- Fixed several display rendering edge cases
- Fixed multiple small stability issues

## Server

### Features

- Added support for Minecraft 26.2 `Fabric` servers
- Implemented Minecraft 1.21.11 support for `Fabric` servers
- Added support for the new playback modes
- Added Java 21 support for Minecraft 1.21.11 servers
- Added a new packet protocol v2
- Added fallback support for protocol v1, but v1 is now deprecated and will be removed in the future
- Added `dreamdisplays.local`, `dreamdisplays.synced`, `dreamdisplays.broadcast`, `dreamdisplays.lock`,
  `dreamdisplays.delete.others`, and `dreamdisplays.create.bypass` permissions
- Added more anonymous telemetry data to improve development, compatibility, and stability

### Improvements

- Simplified server-side display storage updates
- Removed the old display validator flow
- Improved server-side handling of display-enabled state updates
- Removed the useless report button in single-player
- Improved Gradle configuration
- Improved server module structure
- Updated dependencies
- Added multiple small server-side cleanups and simplifications

### Fixes

- Fixed `MariaDB` compatibility issue ([#88](https://github.com/arnodoelinger/dreamdisplays/pull/88))
- Fixed sending display enabled packets to clients
- Fixed several `Fabric` server compatibility issues
- Fixed several small server-side stability issues

# 1.7.1 Release

## Client

### Features

- A bit fresher mod icon

### Improvements

- Better version publishing on Modrinth
- Reduce JAR size by ~50%

### Fixes

- Fabric config parsing error
- NeoForge `set_locked` packet error

## Server

### Improvements

- Some code refactoring
- Reduce JAR size by ~50%

### Fixes

- `FabricDisplayData` error when server shutdowns

# 1.7.0 Release

## Highlights

- Support 26.1.2 version and Java 25
- Support `Fabric` servers
- Support YouTube shorts
- Windowed and Picture-in-Picture mode
- Hardware-accelerated `FFmpeg` video decoding
- Show max 72 recommended videos based on the current video instead of 24
- Switch from RGBA to RGB24 for improved rendering performance
- Fix the "You have to look at the display block" error when there is actually display
  ([#79](https://github.com/arnodoelinger/dreamdisplays/issues/79))

## Client

### Features

- Support 26.1.2 version and Java 25
- Support `Fabric` servers
- Support YouTube shorts
- Windowed and Picture-in-Picture mode
- Hardware-accelerated `FFmpeg` video decoding
- Show max 72 recommended videos based on the current video instead of 24

### Improvements

- Switch from RGBA to RGB24 for improved rendering performance
- Videos now stop rendering (but still play) when Minecraft is minimized
- Enhance watchdog logic for low-connection networks and stability
- Enhance YouTube's cache for stability
- Skip restoring saved time if sync is active
- Preserve sync mode when switching videos
- Reduce maximum brightness from 200% to 100%
- Deprecate `/display` command (will be replaced by direct interaction with displays in future versions)
- Add dynamic material messages
- Update dependencies and replace some of them with better alternatives

### Fixes

- Fix cropping at display edges
- Fix mute logic and allow players to mute displays in sync mode
- Fix admins can't delete displays through the menu
- Fix the "You have to look at the display block" error when there is actually display
  ([#79](https://github.com/arnodoelinger/dreamdisplays/issues/79))
- Fix a strange version number in the menu ([#81](https://github.com/arnodoelinger/dreamdisplays/issues/81))
- Fix version semantic versioning parsing for mod updates
- Fix tiled thumbnail rendering in the menu
- Fix texture race crash in some rare cases
- Fix a locked quality bug ([#80](https://github.com/arnodoelinger/dreamdisplays/issues/80))
- Fix seek time overwriting the current playback time
- Fix hanging `yt-dlp` when cookies are unavailable

## Server

### Features

- Support `Fabric` servers
- Follow client's feature of lock / unlock displays
- Deprecate `/display` command (will be replaced by direct interaction with displays in future versions)

### Improvements

- Preserve sync mode when switching videos
- Broadcast synced display state every 2 seconds
- Add dynamic material messages
- Update dependencies and replace some of them with better alternatives

# 1.6.3 Release

## Mod

- Faster YouTube web operations and video loading
- Show max 24 recommended videos based on the current video instead of 12
- Load 3 displays simultaneously instead of 4 to avoid `yt-dlp` overloading
- Don't prefetch suggestions videos to avoid unnecessary `yt-dlp` calls
- Use different browser list for macOS for better compatibility
- Add `yt-dlp` proxy option in config
- Fix critical bug where displays prefetching even far away from the player
- Standardize logs, warnings and errors
- Reformat codebase

## Server

- Standardize logs, warnings and errors
- Reformat codebase

# 1.6.2 Release

## Mod

- Switch from `GStreamer` to `FFmpeg` which is more reliable and performant library for video playback
- Rewrite mod in Kotlin for better maintainability
- Huge mod optimizations and stability improvements
- Reduced CPU / GPU resource usage and improved performance significantly
- Allow seeking to any position on the progress slider
- Add `FFmpeg` automatic HTTP reconnection flags for resilient streaming over unstable networks
- Add watchdog timer that detects stalled `FFmpeg` processes and restarts streams automatically
- Retry on all transient errors (403, 404, 429, 5xx, connection resets, timeouts)
- Add error handling for expired YouTube URLs
- Fix brightness not saving properly
- Fix client null error in window focus handling
- Fix list of available qualities
- Fix `BufferOverflow` in specific edge cases
- Fix some edge cases of audio desynchronization after long playback
- Fix suggestion scroller not showing up when in large menu mode
- Fix language selector ([#73](https://github.com/arnodoelinger/dreamdisplays/issues/73))
- Fix volume reset after leaving active display distance
  ([#76](https://github.com/arnodoelinger/dreamdisplays/issues/76))
- Enhance project structure and code quality in some places

## Server

- Rate-limit sync packet broadcasting to prevent flooding when owner seeks rapidly
- Batch display info packets on player join to prevent client overload on servers with many displays
- Validate sync packet time values to reject out-of-range data

# 1.6.1 Release

## Mod

- Correct suggestion translations
- Fix video playback failing with a 403 Forbidden error when cached YouTube URLs expire 閳?the player now 
  automatically
  invalidates the stale cache entry and re-fetches fresh URLs from `yt-dlp` instead of permanently marking the 
  screen as
  errored
- Reduce format URL cache TTL from 5 hours to 2 hours to avoid serving near-expired YouTube CDN links
- Improve error handling and timeout management in `yt-dlp` process execution

## Server

- No changes

# 1.6.0 Release

## Highlights

- Switch mod channel from Beta to Release
- Support YouTube livestreams (live, premi鐚玶e, and regular streams)
- Direct searching and playback of YouTube videos without leaving the game
- Switch to Paper plugin, drop Bukkit and Spigot support
- Progress slider with seeking support
- Single unified pipeline for all content (merged video + audio)
- Rewrite seek and quality-change to use a single reliable pipeline rebuild
- Improved video quality and format detection

## Mod

- Switch mod channel from Beta to Release
- Support YouTube livestreams (live, premi鐚玶e, and regular streams)
- Direct searching and playback of YouTube videos without leaving the game
- Suggested videos based on current video
- Progress slider with seeking support
- Mute and unmute buttons
- Improved display configuration UI
- Better UI icons in configuration
- Improved video quality and format detection
- Faster video loading and seeking with improved buffering and caching
- Rewrite seek and quality-change to use a single reliable pipeline rebuild
- Single unified pipeline for all content (merged video + audio)
- Better synchronization for video playback
- Video metadata caching system
- Some stability improvements
- Various optimizations and some small bug fixes
- Update dependencies

## Server

- Switch to Paper plugin
- Drop Bukkit and Spigot support
- Inform player about a display if they don't have the mod installed when they try to touch it
- Various optimizations and some small bug fixes

# 1.5.0 Release

## Highlights

- Switch YouTube playback to `yt-dlp`
- Improve video playback stability and reduce some lags
- Improve seeking, synchronization and buffering behavior
- Better detection of system GStreamer library path on macOS and Linux

## Mod

- Switch YouTube playback to `yt-dlp`
- Improve video playback stability and reduce some lags
- Improve seeking, synchronization and buffering behavior
- Improve video quality detection
- Better detection of system GStreamer library path on macOS and Linux
- Update Gradle to 9.4.0

## Server

- No changes

# 1.4.4 Release

## Mod

- Add Spanish, French and Italian translations

## Server

- Add `/display info` command for quick display information
- Add `/display list` filters (`mine`, `world <name>`, `owner <name>`, `sync`)
- Add translation for `/display list` command
- Improve `/display video` error feedback (separate invalid URL/not owner/wrong target block)
- Add total value output to `/display stats`
- Add admin target mode for `/display on|off <player>`
- Improve `/display reload` output with what was reloaded

# 1.4.3 Release

## Mod

- Update concurrency settings in build workflow
- Update dependencies
- Improve media player initialization handling and quality parsing
- Use thread-safe `ConcurrentHashMap` for display management
- Improved display sync stability

## Server

- Improved `/display video` URL parsing: now accepts direct video IDs and more YouTube link formats
  (watch/shorts/embed/live/youtu.be).
- Add paginated display listing with improved formatting
- Improved tab-completion: now it's case-insensitive
- Language suggestions for `/display video` when typing language parameter
- Add permission and validation checks for display deletion
- Better config mapping
- Improved display sync stability
- Player-only `/display` subcommands now return a clear console message instead of failing silently
- Fixed scheduler timing mismatch between Bukkit and Folia

# 1.4.2 Release

## Mod

- Update dependencies
- Fix remaining displays when world resets
- Fix floating displays without base material
- Remove unnecessary warnings and logs

## Server

- Fix remaining displays when world resets
- Fix floating displays without base material
- Handle failed config gracefully
- Remove unnecessary warnings and logs

# 1.4.1 Release

## Mod

- Fix releasing snapshots when pull requesting
- Add Kolyakot33 as a contributor
- Cleanup codebase

## Server

- Fix Bukkit/Spigot server support
- Fix selection visualizer for Folia servers
- Temporary disabled mod detection for Folia servers due to Folia scheduler problems
- Fix releasing snapshots when pull requesting
- Add Kolyakot33 as a contributor

# 1.4.0 Release

## Highlights

- Support Quilt
- Fix display directions not being created properly in some cases

## Mod

- Support Quilt
- Update dependencies
- Improve building workflow
- Cleanup codebase

## Server

- Fix display directions not being created properly in some cases
- Cleanup codebase

# 1.3.2 Release

## Mod

- Fix display deletion not working properly

## Server

- No changes

# 1.3.1 Release

## Mod

- Fix displays disappearing permanently when player walks out of render distance
- Displays now load immediately when entering render distance
- Fewer logs
- Updated dependencies

## Server

- Detect snapshot versions correctly

# 1.3.0 Release

## Highlights

- We've created a [Discord server](https://discord.gg/uwMMZ2KWk6)!
- Video brightness control
- Change maximum of render distance to 128 blocks (
  [#59](https://github.com/arnodoelinger/dreamdisplays/issues/59))
- Change maximum volume to 200% ([#60](https://github.com/arnodoelinger/dreamdisplays/issues/60))
- Support CurseForge releases
- Smoother video playback and some optimizations

## Mod

- We've created [Discord server](https://discord.gg/uwMMZ2KWk6)!
- Smoother video playback and some optimizations
- Video brightness control
- Store paused state of display
- Change maximum of render distance to 128 blocks (
  [#59](https://github.com/arnodoelinger/dreamdisplays/issues/59))
- Change maximum volume to 200% ([#60](https://github.com/arnodoelinger/dreamdisplays/issues/60))
- Fix playing videos after changing quality
- Support CurseForge releases
- Documentation in codebase of the mod

## Server

- Refactors and small improvements
- Documentation in codebase of the plugin
- Improve update logic and fix ignoring mod versions (
  [#63](https://github.com/arnodoelinger/dreamdisplays/issues/63))

# 1.2.0 Release

## Highlights

- New, refreshed logo
- All messages from plugin are in client's language now
- New languages: Belarusian, Czech, German and Hebrew for plugin messages
- Add `/display help` and `/display stats` commands
- Fix an issue when after re-enabling displays they don't load until relog

## Mod

- New, refreshed logo
- All messages from plugin are in client's language now
- Add missing messages for some commands
- Remove client command `/displays` and move its functionality to plugin's `/display` command
- Improve README and wiki
- Show report button only if server has configured webhook URL
- Fix an issue when after re-enabling displays they don't load until relog

## Server

- New languages: Belarusian, Czech, German and Hebrew for plugin messages
- Improve permissions handling for `/display create` and `/display video`
- Add permission message when player lacks permission
- Improve `/display list` command output
- Add `/display help` and `/display stats` commands
- Add links to some messages
- Fix reporting message not showing correctly
- Fix wrong command usage message logic

# 1.1.3 Release

## Mod

- Fix sync packet registration issues
- Fix video playback time saving for non-synced displays
- Fix texture errors when changing video quality
- Fix NeoForge screen loading on server join

## Server

- No changes

# 1.1.2 Release

## Mod

- Fix missing translations
- Fix snapshot version detection as stable
- Better releases system of mod
- Update mappings

## Server

- Add message when client doesn't have the mod installed
- Better releases system of mod

# 1.1.1 Release

## Mod

- Fix display desynchronization with server and client
- A bit improved screen rendering
- Less logging
- Code cleanup

## Server

- Fix display desynchronization with server and client

# 1.1.0 Release

## Highlights

- Support 1.21.11 version
- Support NeoForge
- Huge reduction of CPU usage, more stable and optimized
- Store all displays from the servers
- Support more YouTube links
- Switched to Mojang mappings
- Plugin rewritten in Kotlin
- bStats

## Mod

- Support 1.21.11 version
- Support NeoForge
- Huge reduction of CPU usage, more stable and optimized
- Store all displays from the servers
- Support more YouTube links
- Don閳ユ獩 mute displays on alt-tab by default
- Better volume UI
- Switched to Mojang mappings
- Improved overall code quality
- Enhanced logging
- Improved wiki

## Server

- Fixed repeated update notifications when switching dimensions
- Refined, new configuration
- Enhanced particle effects for selections
- Created messages for empty report, display deletion, etc.
- Separated update logic between mod and plugin
- Plugin rewritten in Kotlin
- Improved overall code quality
- Corrected premium permission name
- Removed hourly update notifications from the console
- bStats

# 1.0.8 Release

## Mod

- Expanded max quality from 1080p to 4K
- Tips for removing and reporting display
- Warn player when switching to 1080p+

## Server

- Support Spigot and Bukkit servers
- New commands: /display list and /display reload
- More languages for plugin configuration
- .toml format for configuration files

# 1.0.7 Release

## Mod

- Discontinue FrogDisplays channel support

## Server

- Folia support
- Better comments in plugin configuration
- Discontinue FrogDisplays channel support

# 1.0.6 Release

## Mod

- Added Hebrew, Czech and Belarussian languages support
- Disabled volume relativity to Minecraft's volume
- Vanilla language system
- Improved volume configuration options
- Default video quality is now 720p instead of 480p
- Fixed GStreamer dead link

## Server

- Bump version

# 1.0.5 Release

## Mod

- Added multi-language support for Russian, Ukrainian, Polish and German

## Server

- Bump version

# 1.0.4 Release

## Mod

- Release channel is now Beta for Fabric
- Project is now pen-source with LGPL-3.0 license
- English is now the default language instead of Russian
- New documentation with proper project information
- Cleaned up redundant code and improved code quality
- Added support for old mod versions
- Added mod information
- New icon

## Server

- Release channel is now Release
- English as the default language
- New configuration
- New mod name Dream Displays
- Added support for old mod clients
- Added plugin information

# 1.0.3 Release

## Mod

- Ignore GStreamer library if macOS

## Server

- First public version

# 1.0.2 Release

## Mod

- Added other languages for videos

## Server

- Bump version (not public)

# 1.0.1 Release

## Mod

- Fix client crash

## Server

- Bump version (not public)

# 1.0.0 Release

## Highlights

- First version

## Mod

- First version

## Server

- First version (not public)
