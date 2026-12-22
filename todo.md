# Dream DisplaysX roadmap

- [ ] Smoke-test the opt-in animated video-loading placeholder on Fabric/NeoForge and Android: default-off UI, first-frame handoff, errors/retry, rotated flat/curved displays, resource reload, and shader replay.
- [ ] Repeat natural-EOF playback on ARM64 FCL/Pojav with the new JNI load-order mitigation and confirm no `libvlc.so+0xef7418` crash.
- [ ] Smoke-test the cyan selection outline on Fabric and NeoForge with `display.particles = true` and the disabled setting.
- [ ] If EOF crashes persist, add temporary native instrumentation for JNA/VLC pthread-key creation and destructor order.
- [ ] Find why keyword search returns nothing on Forge: `SuggestionsController.runSearch` calls `BilibiliApi` directly, so the cause is not the Forge networking layer.
- [ ] Smoke-test the display hotkeys in `Options -> Controls` with runClient on Fabric/NeoForge/Forge: the four catalog bindings should appear under their own categories, be rebindable, and stay unbound by default. Compile-only verification so far (no JVM-only seam).
- [ ] Extend the CI `unit-test` job to `:platform:client:common:test` once `./gradlew :platform:client:common:test` has been seen green somewhere — `ModKeyMappingsTest`/`DisplayHotkeysTest` currently never run in CI.
- [ ] Build and run the Windows FFmpeg JavaCPP JNI shims on windows-x86, windows-x86_64 and windows-aarch64, including the runtime smoke test.
- [ ] Smoke-test the opt-in FFmpeg audio path on a real device: switch between two audio tracks in one container, and open a Bilibili DASH display (separate audio URL) to confirm it is not silent. The native demuxer/decoder/PCM chain has no JVM seam, so `FfmpegAudioSourcePolicyTest` only pins the "which input" decision.
- [ ] FFmpeg replay cache: verify `FfmpegSession.startReplayVideoOnly()`/`attachLiveAfterReplay()` on a real display unload/reappear (packet window + PCM tail).
- [x] FFmpeg parallel quality-switch warm-up channel: `FfmpegSession.beginQualitySwitch()` starts a second demuxer/solver/thread into its own `FrameSurface`, and `hasIncoming()`/`updateIncomingFrame()`/`promoteIncoming()` drive the handoff (JVM-only gate covered by `FfmpegIncomingChannelTest`). Still needs a real-display check that the picture snaps over without a freeze.
- [ ] FFmpeg migration endgame: flip `enableFfmpegPipeline` default to `true` once replay/quality-switch parity is verified on real hardware, then remove the libvlc path (`LibVlcSessionManager`, `LibVlc`, `LibVlcAudioOutput`, `CompositeSession`, `FfmpegVideoOwnership` split branches, `libvlc` native manifest entries and the JNA dependency).
