package com.dreamdisplaysx.platform.client.render

//? if >=26 {
//?} else
/*import com.mojang.blaze3d.systems.RenderSystem*/
//? if >=26.2 {
//?} else
/*import com.mojang.blaze3d.vertex.Tesselator*/
//? if >=1.21.11 {
import net.minecraft.client.renderer.rendertype.RenderType
//?} else
/*import net.minecraft.client.renderer.RenderType*/
import com.dreamdisplaysx.api.display.geometry.AffineTransform
import com.dreamdisplaysx.api.display.geometry.ConformQuad

import com.dreamdisplaysx.api.display.model.property.DisplayRotation
import com.dreamdisplaysx.api.display.model.property.DisplayFacing
import com.dreamdisplaysx.api.display.model.property.DisplayId
import com.dreamdisplaysx.api.media.model.StretchMode
import com.dreamdisplaysx.api.render.backend.service.RenderContext
import com.dreamdisplaysx.api.render.texture.model.TextureHandle
import com.dreamdisplaysx.api.runtime.registry.service.getOrNull
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.danmaku.ClientDanmakuController
import com.dreamdisplaysx.platform.client.danmaku.DanmakuTextLayoutCache
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.platform.client.displays.DisplayScreen
import com.dreamdisplaysx.platform.client.render.ScreenRenderer.drawLayer
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
//? if <26.3 {
import com.mojang.blaze3d.vertex.VertexFormat
//?}
import net.minecraft.client.Camera
import kotlin.math.sin

/** Renders screens in the world. Better not to touch this shit. */
object ScreenRenderer : ClientRenderService {
    /** Logger. */
    private val logger = com.dreamdisplaysx.util.log.DreamLog.of("ScreenRenderer")
    private typealias QuadAppender = (PoseStack.Pose, VertexConsumer) -> Unit
    private typealias QuadRenderer = (RenderType, QuadAppender) -> Unit

    /**
     * Iterates all registered screens and renders each one relative to [camera]. Pass `replay = true`
     * for [UnshadedDisplayPass]'s second draw of a frame already on screen.
     */
    fun render(stack: PoseStack, camera: Camera, replay: Boolean = false) {
        render(stack, camera, replay) { type, appendVertices ->
            drawImmediate(stack, type, appendVertices)
        }
    }

    /**
     * [ClientRenderService] render entry point. Unwraps a [MinecraftRenderContext] and delegates to
     * [render]; any other [RenderContext] type is a no-op (this renderer can only draw through a live
     * [PoseStack] / [Camera]).
     */
    override fun renderAll(context: RenderContext) {
        val ctx = context as? MinecraftRenderContext ?: return
        render(ctx.stack, ctx.camera)
    }

    /** No-op: live screens are created by [DisplayRegistry] from network packets, not flat entries. */
    override fun registerDisplay(entry: DisplayRenderEntry) = Unit

    /** Unregisters the live screen matching [displayId], delegating to [DisplayRegistry]. */
    override fun unregisterDisplay(displayId: DisplayId) {
        ConformingWorldMesh.forget(displayId.uuid)
        DisplayRegistry.getScreens()
            .firstOrNull { it.uuid == displayId.uuid }
            ?.let { DisplayRegistry.unregisterScreen(it) }
    }

    /** No-op: each [DisplayScreen] owns its own GPU texture lifecycle in the current model. */
    override fun updateTexture(displayId: DisplayId, handle: TextureHandle) = Unit

    /** Number of live screens with an uploaded texture. Those this renderer will actually draw. */
    override val registeredCount: Int; get() = DisplayRegistry.getScreens().count { it.hasTexture }

    /** Iterates all registered screens and lets the caller submit quads through the active renderer. */
    fun render(stack: PoseStack, camera: Camera, replay: Boolean = false, drawQuad: QuadRenderer) {
        if (replay && !FlashbackCompat.renderDisplays) return
        val cameraPos =
            //? if >=1.21.11 {
            camera.position()
        //?} else
        /*camera.getPosition()*/
        if (replay) ReplayModCompat.beginRenderFrame()
        try {
            for (displayScreen in DisplayRegistry.getScreens()) {
                displayScreen.syncReplayFrame()
                if (displayScreen.isDormant) continue
                if (!displayScreen.hasTexture) {
                    // Silent skip is why the 1.10.8.2 "the video is not rendered" report could not be
                    // diagnosed: a display that is discovered and placed but has never had a frame
                    // uploaded looks exactly like one that is drawn and simply invisible. Log every
                    // screen once so the next log tells "no texture yet" apart from "drawn but not
                    // visible", without flooding a per-frame loop.
                    if (displayScreen.logTextureSkipOnce()) {
                        val p = displayScreen.pos
                        logger.info(
                            "Skip display {} at ({}, {}, {}): no texture yet (videoStarted={}, ship={})",
                            displayScreen.uuid, p.x, p.y, p.z,
                            displayScreen.isVideoStarted, displayScreen.anchoredShipId,
                        )
                    }
                    continue
                }

                stack.pushPose()

                // Upstream 1d9120aa: translate by raw deltas instead of building (and subtracting) a Vec3
                // per screen per frame — this loop runs for every display on every rendered frame.
                val pos = displayScreen.pos
                // A display on a Valkyrien Skies ship stores structure-space coordinates, so the world
                // position is `shipToWorld * pos`. Resolving that here (rather than storing world
                // coordinates) is what lets the picture follow a moving hull without a data update.
                val shipTransform = shipTransformOf(displayScreen)
                val placed = shipTransform != null &&
                    DisplayGeometry.applyShipPlacement(
                        stack, shipTransform, pos.x, pos.y, pos.z,
                        cameraPos.x, cameraPos.y, cameraPos.z,
                    )
                if (!placed) {
                    // World-anchored, mod absent, or a matrix that cannot be decomposed: draw at the
                    // stored coordinates. A vanished ship must not teleport its display to the origin.
                    stack.translate(pos.x - cameraPos.x, pos.y - cameraPos.y, pos.z - cameraPos.z)
                }

                renderScreenTexture(displayScreen, stack, replay, drawQuad)

                stack.popPose()
            }
        } finally {
            if (replay) ReplayModCompat.endRenderFrame()
        }

        // The registered RenderHook extends the world pass after the mod's own screens.
        // ClientRenderModule installs the default hook for API-registered surfaces.
        // The world render hooks do not surface a partial tick, hence the 0f tickDelta.
        // Only on the level-pass draw: the replay would run every surface a second time.
        if (!replay) DreamServices.registry.getOrNull<RenderHook>()
            ?.onRender(MinecraftRenderContext(stack, camera, 0f))
    }

    /** Distance the [UnshadedDisplayPass] replay is lifted off the level-pass quad it repeats, in blocks. */
    private const val REPLAY_LIFT = 0.01f

    /**
     * The structure transform to draw [screen] with, or `null` when it must use its stored world
     * coordinates.
     *
     * Three cases return `null` and all of them are ordinary: a world-anchored display (`shipId`
     * left at `0`), a client without the physics mod, and a ship that is not loaded — the last one is
     * a per-frame condition on a client whose chunks have not caught up. `ShipAnchorPolicy` collapses
     * all of them to [AffineTransform.IDENTITY], which is reported as `null` here so the caller can
     * skip the extra pose work entirely instead of multiplying by an identity.
     */
    private fun shipTransformOf(screen: DisplayScreen): AffineTransform? {
        // `anchoredTransform` folds in the client's own discovery *and* the discovery-time correction
        // for a row whose stored coordinates are still world space, so the renderer and the other
        // readers can never disagree about where the picture belongs.
        val transform = screen.anchoredTransform
        return if (transform.isIdentity) null else transform
    }

    /**
     * Base depth lift for every flat display overlay, in blocks. Keeps the quads off the block face they
     * cover so they cannot z-fight it; see [renderScreenTexture]. Small enough to stay invisible (about
     * an eighth of a texture pixel at the vanilla 16 px/block), and less than [OVERLAY_LIFT] so the
     * existing per-layer separations (backdrop < video < danmaku) are unchanged.
     */
    private const val SURFACE_LIFT = 0.005f

    /** Translates and rotates the pose for [displayScreen]'s facing direction, then renders the video or fallback color. */
    private fun renderScreenTexture(
        displayScreen: DisplayScreen, stack: PoseStack, replay: Boolean, drawQuad: QuadRenderer,
    ) {
        if (!replay) displayScreen.fitTexture()
        val facing = displayScreen.facing
        val w = displayScreen.width
        val h = displayScreen.height
        val loadingFrame = LoadingScreenRenderer.frame(displayScreen, replay)

        // A conforming display hugs the selected slabs/stairs: the picture is drawn on the surfaces the
        // server found instead of one flat quad, so the flat transform is skipped while overlays follow
        // the same wrapped mesh.
        if (displayScreen.conforming) {
            val wrapped = ConformingWorldMesh.quads(displayScreen)
            if (wrapped != null) {
                val conformingLift = if (replay) REPLAY_LIFT else 0f
                if (loadingFrame != null) {
                    LoadingScreenRenderer.renderConforming(displayScreen, wrapped, loadingFrame, conformingLift, replay, drawQuad)
                } else {
                    ConformingScreenDraw.render(displayScreen, wrapped, conformingLift, drawQuad)
                }
                renderDanmakuOverlay(
                    displayScreen, stack, facing, w, h,
                    lift = conformingLift, drawQuad = drawQuad, conformingQuads = wrapped,
                )
                renderSubtitleOverlay(
                    displayScreen, stack, facing, w, h,
                    lift = conformingLift, drawQuad = drawQuad, conformingQuads = wrapped,
                )
                return
            }
        }

        // Every flat overlay (video, letterbox backdrop, placeholder, danmaku) sits on this base lift.
        // It must never be 0: [drawLayer] skips `liftTowardViewer` entirely when the lift is 0, which
        // left the quad exactly coplanar with the block face it covers. LETTERBOX masked that behind
        // its OVERLAY_LIFT video quad, but CROP and STRETCH draw a single quad at the base depth, so
        // they z-fought the wall (flicker, or the picture vanishing behind the block face) until the
        // mode was switched back to LETTERBOX.
        val lift = if (replay) REPLAY_LIFT else SURFACE_LIFT

        if (displayScreen.isVideoStarted && displayScreen.hasTexture && displayScreen.renderType != null) {
            // Each quad is drawn through its own drawLayer so the backdrop and video can sit at distinct
            // z-depths: liftTowardViewer is applied BEFORE the transform's z-flattening scale, and
            // drawLayer does exactly that (the same per-layer separation the loading placeholder uses).
            // The replay lift is added on top so the UnshadedDisplayPass repaint sits just in front of
            // the level-pass draw it repeats (water/glass fix).
            renderVideo(stack, displayScreen, drawQuad, lift)
        } else if (loadingFrame != null) {
            LoadingScreenRenderer.renderFlat(displayScreen, stack, loadingFrame, lift, replay, drawQuad)
        } else {
            renderPlaceholder(
                stack,
                drawQuad,
                DisplayYuvRenderTypes.solidColorType(),
                facing,
                w,
                h,
                displayScreen.errored,
                lift,
            )
        }

        renderDanmakuOverlay(displayScreen, stack, facing, w, h, lift, drawQuad)
        renderSubtitleOverlay(displayScreen, stack, facing, w, h, lift, drawQuad)
    }

    /** Renders the selected subtitle cue as a viewer-local textured overlay. */
    private fun renderSubtitleOverlay(
        displayScreen: DisplayScreen, stack: PoseStack, facing: DisplayFacing, w: Int, h: Int,
        lift: Float, drawQuad: QuadRenderer, conformingQuads: List<ConformQuad>? = null,
    ) {
        if (!displayScreen.isVideoStarted || !displayScreen.hasTexture || !displayScreen.subtitlesEnabled) return
        val overlay = displayScreen.subtitleOverlayTexture()
        overlay.update(displayScreen.currentSubtitleText)
        val type = overlay.renderType() ?: return
        val aspect = overlay.aspectRatio.coerceAtLeast(0.1f)
        val qWidth = 0.84f
        val qHeight = (qWidth * w.toFloat() / h.coerceAtLeast(1) / aspect).coerceIn(0.035f, 0.42f)
        val x0 = (1f - qWidth) / 2f
        val x1 = x0 + qWidth
        val y0 = (0.065f).coerceAtMost(0.92f - qHeight)
        val y1 = y0 + qHeight
        if (conformingQuads != null) {
            ConformingScreenDraw.renderTexturedOverlay(
                displayScreen, conformingQuads, type,
                x0, y0, x1, y1,
                0f, 1f, 1f, 0f,
                lift + OVERLAY_LIFT * 3f,
                drawQuad = drawQuad,
            )
        } else {
            drawLayer(stack, facing, w, h, lift + OVERLAY_LIFT * 3f) {
                drawQuad(type) { pose, vb ->
                    addTexturedVertex(pose, vb, x0, y0, 0f, 255, 255, 255, 0f, 1f, 255f)
                    addTexturedVertex(pose, vb, x1, y0, 0f, 255, 255, 255, 1f, 1f, 255f)
                    addTexturedVertex(pose, vb, x1, y1, 0f, 255, 255, 255, 1f, 0f, 255f)
                    addTexturedVertex(pose, vb, x0, y1, 0f, 255, 255, 255, 0f, 0f, 255f)
                }
            }
        }
    }

    /** Renders each Bilibili danmaku as an independent transparent text glyph; no subtitle-style background. */
    private fun renderDanmakuOverlay(
        displayScreen: DisplayScreen, stack: PoseStack, facing: DisplayFacing, w: Int, h: Int,
        lift: Float, drawQuad: QuadRenderer, conformingQuads: List<ConformQuad>? = null,
    ) {
        // Danmaku only exists on top of a rendered video: before the first frame arrives the screen
        // shows the loading placeholder, and queueing danmaku onto it looks like the text appears
        // out of nowhere. Gate on the same condition that selects the video quad (isVideoStarted +
        // texture filled) so danmaku never races ahead of the first frame.
        if (!displayScreen.isVideoStarted || !displayScreen.hasTexture) return
        val controller = displayScreen.danmakuController()
        controller.update()
        val items = controller.renderables()
        if (items.isEmpty()) return
        val canvasWidth = (360f * w.toFloat() / h.coerceAtLeast(1)).coerceIn(240f, 1280f)
        items.forEachIndexed { index, item ->
            val glyph = DanmakuTextLayoutCache.glyph(item.text, item.color, item.scale) ?: return@forEachIndexed
            val rawX0 = item.x / canvasWidth
            val rawX1 = (item.x + item.width) / canvasWidth
            // Controller coordinates grow downward from the video top; display-face coordinates grow upward.
            val rawY0 = 1f - (item.y + item.height) / 360f
            val rawY1 = 1f - item.y / 360f
            val x0 = maxOf(0f, rawX0)
            val x1 = minOf(1f, rawX1)
            val y0 = maxOf(0f, rawY0)
            val y1 = minOf(1f, rawY1)
            if (x1 <= x0 || y1 <= y0 || rawX1 <= rawX0 || rawY1 <= rawY0) return@forEachIndexed
            val u0 = ((x0 - rawX0) / (rawX1 - rawX0)).coerceIn(0f, 1f)
            val u1 = ((x1 - rawX0) / (rawX1 - rawX0)).coerceIn(0f, 1f)
            val vTop = (1f - (y0 - rawY0) / (rawY1 - rawY0)).coerceIn(0f, 1f)
            val vBottom = (1f - (y1 - rawY0) / (rawY1 - rawY0)).coerceIn(0f, 1f)
            val overlayLift = lift + OVERLAY_LIFT * 2f + index * 0.00001f
            if (conformingQuads != null) {
                ConformingScreenDraw.renderTexturedOverlay(
                    displayScreen, conformingQuads, glyph.renderType,
                    x0, y0, x1, y1,
                    u0, vTop, u1, vBottom,
                    overlayLift,
                    alpha = (item.opacity.coerceIn(0f, 1f) * 255f).toInt(),
                    drawQuad = drawQuad,
                )
            } else {
                drawLayer(stack, facing, w, h, overlayLift) {
                    drawQuad(glyph.renderType) { pose, vb ->
                        addTexturedVertex(pose, vb, x0, y0, 0f, 255, 255, 255, u0, vTop, item.opacity)
                        addTexturedVertex(pose, vb, x1, y0, 0f, 255, 255, 255, u1, vTop, item.opacity)
                        addTexturedVertex(pose, vb, x1, y1, 0f, 255, 255, 255, u1, vBottom, item.opacity)
                        addTexturedVertex(pose, vb, x0, y1, 0f, 255, 255, 255, u0, vBottom, item.opacity)
                    }
                }
            }
        }
    }
    /** Draws a unit quad using the screen's GPU texture, ramping up the first-appear fade.
     *  The texture is allocated at the video's NATIVE aspect (see [com.dreamdisplaysx.platform.client.render.DisplayTextureResource]),
     *  so the quad maps it onto the block face per the active stretch mode: STRETCH fills the block
     *  (distorting when aspects differ), LETTERBOX draws a black backdrop and fits the video inside
     *  with bars, CROP covers the block sampling the centered sub-rectangle of the texture. The GPU
     *  sampler does the scaling, keeping the vout thread on a direct bulk copy. */
    /** Draws the video (and, in LETTERBOX, its backdrop) using the screen's GPU texture, ramping up the
     *  first-appear fade. The texture is allocated at the video's NATIVE aspect (see
     *  [com.dreamdisplaysx.platform.client.render.DisplayTextureResource]), so the quad maps it onto the
     *  block face per the active stretch mode: STRETCH fills the block (distorting when aspects differ),
     *  LETTERBOX draws a black backdrop and fits the video inside with bars, CROP covers the block
     *  sampling the centered sub-rectangle of the texture. The GPU sampler does the scaling, keeping the
     *  vout thread on a direct bulk copy.
     *
     *  Each quad is drawn through its own [drawLayer], which applies `liftTowardViewer` BEFORE the
     *  transform's z-flattening scale. Lifting after the transform would be flattened to z=0 (dead), which
     *  is exactly why the backdrop and video previously sat coplanar and z-fought. Here the video is lifted
     *  one extra layer above the backdrop so the two LETTERBOX quads hold distinct depths — the same
     *  per-layer separation the loading placeholder already uses. */
    private fun renderVideo(stack: PoseStack, displayScreen: DisplayScreen, drawQuad: QuadRenderer, lift: Float) {
        val appear = displayScreen.appearProgress()
        // Apply brightness in the vertex colour for both YUV and RGBA textures. Keeping the
        // decoded RGBA bytes untouched avoids a per-pixel CPU pass on libvlc's vout callback,
        // which could stall decoding whenever the slider moved away from 100%.
        val base = displayScreen.brightness.coerceIn(0f, 1f) * 255f
        val c = (base * appear).toInt().coerceIn(0, 255)
        val facing = displayScreen.facing
        val w = displayScreen.width
        val h = displayScreen.height
        val blockAspect = w.toDouble() / h.coerceAtLeast(1)
        val contentAspect = displayScreen.videoContentAspect
        val mode = if (contentAspect <= 0.0) StretchMode.STRETCH else displayScreen.stretchMode
        val letterbox = mode == StretchMode.LETTERBOX && contentAspect > 0.0

        // Content rect (fractions of the block face) and UV rect (fractions of the video texture).
        val (qx0, qy0, qx1, qy1, u0, v0, u1, v1) = fitRect(blockAspect, contentAspect, mode)

        if (letterbox) {
            // Black backdrop covers the whole block face at the base depth.
            drawLayer(stack, facing, w, h, lift) {
                drawQuad(DisplayYuvRenderTypes.solidColorType()) { pose, builder ->
                    appendQuad(pose, builder, 0, 0, 0, displayScreen.rotation)
                }
            }
        }

        // Video quad: in LETTERBOX it is lifted one extra layer above the backdrop; otherwise it sits at
        // the base depth (single quad, no coplanar neighbour).
        drawLayer(stack, facing, w, h, lift + if (letterbox) OVERLAY_LIFT else 0f) {
            drawQuad(displayScreen.renderType!!) { pose, builder ->
                appendQuad(pose, builder, c, c, c, displayScreen.rotation, qx0, qy0, qx1, qy1, u0, v0, u1, v1)
            }
        }
    }

    /** Computes the quad rect (block-face fractions) and UV rect (texture fractions) for [mode]. */
    private fun fitRect(blockAspect: Double, contentAspect: Double, mode: StretchMode): FitRect {
        if (contentAspect <= 0.0 || mode == StretchMode.STRETCH) {
            return FitRect(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f)
        }
        return when (mode) {
            StretchMode.LETTERBOX -> {
                if (contentAspect > blockAspect) {
                    // Video wider than block: fills the width, bars top & bottom.
                    val frac = (blockAspect / contentAspect).toFloat()
                    FitRect(0f, (1f - frac) / 2f, 1f, (1f + frac) / 2f, 0f, 0f, 1f, 1f)
                } else {
                    // Block wider than video: fills the height, bars left & right.
                    val frac = (contentAspect / blockAspect).toFloat()
                    FitRect((1f - frac) / 2f, 0f, (1f + frac) / 2f, 1f, 0f, 0f, 1f, 1f)
                }
            }
            StretchMode.CROP -> {
                if (contentAspect > blockAspect) {
                    // Video wider than block: fills the height, crops left & right of the texture.
                    val frac = (blockAspect / contentAspect).toFloat()
                    FitRect(0f, 0f, 1f, 1f, (1f - frac) / 2f, 0f, (1f + frac) / 2f, 1f)
                } else {
                    // Block wider than video: fills the width, crops top & bottom of the texture.
                    val frac = (contentAspect / blockAspect).toFloat()
                    FitRect(0f, 0f, 1f, 1f, 0f, (1f - frac) / 2f, 1f, (1f + frac) / 2f)
                }
            }
            StretchMode.STRETCH -> FitRect(0f, 0f, 1f, 1f, 0f, 0f, 1f, 1f)
        }
    }

    /** Quad sub-rect (block-face fractions) + UV sub-rect (texture fractions). */
    private data class FitRect(
        val qx0: Float, val qy0: Float, val qx1: Float, val qy1: Float,
        val u0: Float, val v0: Float, val u1: Float, val v1: Float,
    )

    /** Depth-layer spacing between placeholder elements, in blocks toward the viewer (see [drawLayer]). */
    private const val OVERLAY_LIFT = 0.01f

    /**
     * Loading / error placeholder. Loading is a faintly breathing dark backdrop with an indeterminate progress bar;
     * error swaps in a static red tint.
     */
    private fun renderPlaceholder(
        stack: PoseStack, drawQuad: QuadRenderer, type: RenderType,
        facing: DisplayFacing, w: Int, h: Int, error: Boolean, lift: Float,
    ) {
        // Backdrop on the screen plane
        drawLayer(stack, facing, w, h, lift) {
            val (r, g, b) = if (error) {
                Triple(28, 6, 6)
            } else {
                val breathe = (sin(System.nanoTime() / 2_000_000_000.0 * 2.0 * Math.PI).toFloat() + 1f) * 0.5f
                val v = (8 + breathe * 6f).toInt()
                Triple(v, v, v)
            }
            drawQuad(type) { pose, vb -> appendRect(pose, vb, 0f, 0f, 1f, 1f, r, g, b) }
        }

        val y0 = 0.045f
        val y1 = 0.075f
        val x0 = 0.06f
        val x1 = 0.94f

        // Bar track, lifted off the backdrop.
        drawLayer(stack, facing, w, h, lift + OVERLAY_LIFT) {
            val (r, g, b) = if (error) Triple(120, 30, 30) else Triple(22, 24, 34)
            drawQuad(type) { pose, vb -> appendRect(pose, vb, x0, y0, x1, y1, r, g, b) }
        }
        if (error) return

        // Accent segment sweeping across the track, clipped at the ends so it grows in and shrinks out,
        // lifted again so it never fights the track.
        val period = 1_300_000_000L
        val phase = (System.nanoTime() % period).toFloat() / period
        val segW = 0.28f
        val travel = (x1 - x0) + segW
        val segStart = x0 - segW + travel * phase
        val sx0 = segStart.coerceIn(x0, x1)
        val sx1 = (segStart + segW).coerceIn(x0, x1)
        if (sx1 > sx0) drawLayer(stack, facing, w, h, lift + OVERLAY_LIFT * 2f) {
            drawQuad(type) { pose, vb -> appendRect(pose, vb, sx0, y0, sx1, y1, 40, 110, 255) }
        }
    }

    /**
     * Runs [body] with the screen transform applied and the layer lifted [lift] blocks toward the
     * viewer (in world space, before the transform's z-flattening scale) so stacked overlay quads
     * occupy distinct depths.
     */
    private inline fun drawLayer(
        stack: PoseStack, facing: DisplayFacing, w: Int, h: Int, lift: Float, body: () -> Unit,
    ) {
        stack.pushPose()
        if (lift != 0f) DisplayGeometry.liftTowardViewer(stack, facing, lift)
        DisplayGeometry.applyScreenTransform(stack, facing, w, h)
        body()
        stack.popPose()
    }

    /**
     * Appends a solid-color rectangle spanning [[x0], [y0] and [x1],[y1]] in unit-quad space (UV is ignored: the
     * overlay type samples a 1x1 white texture). Wound CCW to match the video quad.
     */
    private fun appendRect(
        pose: PoseStack.Pose, builder: VertexConsumer,
        x0: Float, y0: Float, x1: Float, y1: Float, r: Int, g: Int, b: Int,
    ) {
        addVertex(pose, builder, x0, y0, 0f, r, g, b, 0f, 0f)
        addVertex(pose, builder, x1, y0, 0f, r, g, b, 0f, 0f)
        addVertex(pose, builder, x1, y1, 0f, r, g, b, 0f, 0f)
        addVertex(pose, builder, x0, y1, 0f, r, g, b, 0f, 0f)
    }

    /** Texture corners in vertex order; rotating the list by [rotation] spins the image. */
    private val baseUv = arrayOf(0f to 1f, 1f to 1f, 1f to 0f, 0f to 0f)

    /**
     * Appends a quad with the given [rotation] and color [[r], [g], [b] (0..255), covering the
     * sub-rectangle [[qx0],[qy0]]..[[qx1],[qy1]] of the block face (defaults to the full face) and
     * sampling the sub-rectangle [[u0],[v0]]..[[u1],[v1]] of the texture (defaults to the full UV).
     */
    private fun appendQuad(
        pose: PoseStack.Pose,
        builder: VertexConsumer,
        r: Int,
        g: Int,
        b: Int,
        rotation: DisplayRotation,
        qx0: Float = 0f,
        qy0: Float = 0f,
        qx1: Float = 1f,
        qy1: Float = 1f,
        u0: Float = 0f,
        v0: Float = 0f,
        u1: Float = 1f,
        v1: Float = 1f,
    ) {
        val rot = rotation.quarterTurns
        // Upstream 1d9120aa: corner UVs are resolved through arithmetic instead of materialising a
        // 4-element Pair array per quad per frame. Vertex order is (0,0),(1,0),(1,1),(0,1); rotating
        // the index list by [rotation] spins the image.
        val i0 = rot % 4
        val i1 = (1 + rot) % 4
        val i2 = (2 + rot) % 4
        val i3 = (3 + rot) % 4
        addVertex(pose, builder, qx0, qy0, 0f, r, g, b, cornerU(i0, u0, u1), cornerV(i0, v0, v1))
        addVertex(pose, builder, qx1, qy0, 0f, r, g, b, cornerU(i1, u0, u1), cornerV(i1, v0, v1))
        addVertex(pose, builder, qx1, qy1, 0f, r, g, b, cornerU(i2, u0, u1), cornerV(i2, v0, v1))
        addVertex(pose, builder, qx0, qy1, 0f, r, g, b, cornerU(i3, u0, u1), cornerV(i3, v0, v1))
    }

    /**
     * U coordinate of rotated corner [index]; corners 0 and 3 sit at [u0], 1 and 2 at [u1].
     * Keeping this as a method (rather than a Pair array) avoids a per-quad allocation every frame.
     */
    private fun cornerU(index: Int, u0: Float, u1: Float): Float =
        if (index == 1 || index == 2) u1 else u0

    /** V coordinate of rotated corner [index]; corners 0 and 1 sit at [v1], 2 and 3 at [v0]. */
    private fun cornerV(index: Int, v0: Float, v1: Float): Float =
        if (index == 2 || index == 3) v0 else v1

    /** Adds a vertex with the given [r,g,b] (0..255) and [u,v] (0..1) coordinates. */
    private fun addVertex(
        pose: PoseStack.Pose,
        builder: VertexConsumer,
        x: Float,
        y: Float,
        z: Float,
        r: Int,
        g: Int,
        b: Int,
        u: Float,
        v: Float,
    ) {
        //? if >=1.21.1 {
        //? if >=1.21.1 {
        builder.addVertex(pose, x, y, z).setUv(u, v).setColor(r, g, b, 255)
        //?} else
        /*builder.vertex(pose.pose(), x, y, z).uv(u, v).color(r, g, b, 255).endVertex()*/
        //?} else
        /*builder.vertex(pose.pose(), x, y, z).uv(u, v).color(r, g, b, 255).endVertex()*/
    }

    /** Adds a textured vertex with an explicit alpha for transparent danmaku glyphs. */
    private fun addTexturedVertex(
        pose: PoseStack.Pose,
        builder: VertexConsumer,
        x: Float,
        y: Float,
        z: Float,
        r: Int,
        g: Int,
        b: Int,
        u: Float,
        v: Float,
        opacity: Float,
    ) {
        //? if >=1.21.1 {
        builder.addVertex(pose, x, y, z).setUv(u, v).setColor(r, g, b, (opacity.coerceIn(0f, 1f) * 255f).toInt())
        //?} else
        /*builder.vertex(pose.pose(), x, y, z).uv(u, v).color(r, g, b, (opacity.coerceIn(0f, 1f) * 255f).toInt()).endVertex()*/
    }

    /** Draws a quad using the given [type] and [appendVertices] function. A bit of a hack. */
    private fun drawImmediate(stack: PoseStack, type: RenderType, appendVertices: QuadAppender) {
        ImmediateRenderCompat.draw(stack, type, appendVertices)
    }

    /** Compatibility layer for the new immediate mode API. */
    private object ImmediateRenderCompat {
        fun draw(stack: PoseStack, type: RenderType, appendVertices: QuadAppender) {
            //? if >=26.2 {
            draw262(stack, type, appendVertices)
            //?} else
            /*run {
                //? if <1.21.11 {
                RenderSystem.setShaderColor(1f, 1f, 1f, 1f)
                //?}
                try {
                    //? if >=1.21.1 {
                    val builder = Tesselator.getInstance().begin(type.mode(), type.format())
                    appendVertices(stack.last(), builder)
                    type.draw(builder.buildOrThrow())
                    //?}
                    //? if <1.21.1 {
                    val builder = Tesselator.getInstance().builder
                    builder.begin(type.mode(), type.format())
                    appendVertices(stack.last(), builder)
                    //? if >=1.20 {
                    type.end(builder, RenderSystem.getVertexSorting())
                    //?}
                    //? if <1.20 {
                    type.end(builder, 0, 0, 0)
                    //?}
                    //?}
                } finally {
                    //? if <1.21.11 {
                    RenderSystem.setShaderColor(1f, 1f, 1f, 1f)
                    //?}
                }
            }*/
        }

        //? if >=26.2 {
        /** Staged-buffer class and constructor for the 26.2+ draw path, resolved once. */
        private val stagedClass: Class<*> by lazy { Class.forName("net.minecraft.client.renderer.StagedVertexBuffer") }
        private val stagedCtor by lazy {
            stagedClass.getConstructor(java.util.function.Supplier::class.java, Int::class.javaPrimitiveType)
        }

        /** Per-class method cache so the staged draw resolves each method once, not per quad per frame. */
        private val methodCache = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method>()

        /** Looks up a public method on [owner] through the cache. */
        private fun method(owner: Class<*>, name: String, vararg params: Class<*>): java.lang.reflect.Method =
            methodCache.computeIfAbsent("${owner.name}#$name") { owner.getMethod(name, *params) }

        private fun draw262(stack: PoseStack, type: RenderType, appendVertices: QuadAppender) {
            val staged = stagedCtor.newInstance(java.util.function.Supplier { "dream-displays-immediate" }, 1536)
            try {
                val primitiveTopology = method(type.javaClass, "primitiveTopology").invoke(type)
                val draw = method(stagedClass, "appendDraw", VertexFormat::class.java, primitiveTopology.javaClass)
                    .invoke(staged, type.format(), primitiveTopology)
                val builder = method(stagedClass, "getVertexBuilder", draw.javaClass)
                    .invoke(staged, draw) as VertexConsumer
                appendVertices(stack.last(), builder)
                method(stagedClass, "upload").invoke(staged)
                val executeInfo = method(stagedClass, "getExecuteInfo", draw.javaClass).invoke(staged, draw) ?: return
                val prepared = method(type.javaClass, "prepare").invoke(type)
                method(prepared.javaClass, "drawFromBuffer", executeInfo.javaClass).invoke(prepared, executeInfo)
            } finally {
                (staged as AutoCloseable).close()
            }
        }
        //?}
    }
}
