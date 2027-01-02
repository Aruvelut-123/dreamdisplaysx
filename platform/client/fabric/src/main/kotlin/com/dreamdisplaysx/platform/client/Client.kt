package com.dreamdisplaysx.platform.client

//? if >=1.21.11 {
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry
//?} else
/*import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback*/
//? if >=26 {
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents
//?} else
/*
//? if ==1.21.11 {
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents
//?}
//? if <1.21.11 {
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents
//?}
*/
//? if >=1.21.11 {
import net.minecraft.client.renderer.rendertype.RenderType
//?} else
/*import net.minecraft.client.renderer.RenderType*/
//? if >=1.21.11 {
import net.minecraft.resources.Identifier
//?} else
/*import net.minecraft.resources.ResourceLocation as Identifier*/
import com.dreamdisplaysx.api.platform.service.keys.PlatformServices
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.platform.client.login.BilibiliLoginManager
import com.dreamdisplaysx.platform.client.login.PlatformLoginScreen
import com.dreamdisplaysx.platform.client.managers.ClientStateManager
import com.dreamdisplaysx.platform.client.ui.widgets.BilibiliAccountLabel
import com.dreamdisplaysx.media.source.bilibili.BilibiliApi
import com.dreamdisplaysx.platform.client.net.LegacyProbe
import com.dreamdisplaysx.platform.client.net.V2Payload
import com.dreamdisplaysx.platform.client.net.V3Payload
import com.dreamdisplaysx.platform.client.platform.FabricPlatformIntegrationProvider
import com.dreamdisplaysx.platform.client.render.ScreenRenderer
import com.dreamdisplaysx.platform.client.render.UnshadedDisplayPass
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.fabricmc.api.ClientModInitializer
//? if >=1.19 {
//? if >=26 {
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
//?} else
/*import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager*/
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback
//?}
import com.dreamdisplaysx.platform.client.input.DisplayMenuInputHandler
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.minecraft.world.InteractionResult
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
//? if <1.19.4 {
import com.dreamdisplaysx.api.runtime.registry.service.getOrNull
import com.dreamdisplaysx.platform.client.input.MouseButtons
import com.dreamdisplaysx.platform.client.overlay.OverlayManager
import com.dreamdisplaysx.platform.client.ui.FullscreenOverlayManager
import com.dreamdisplaysx.platform.client.ui.MinecraftOverlayRenderContext
import com.dreamdisplaysx.platform.client.ui.compat.GuiGraphics
//?}
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
//? if >=1.20.5 {
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
//?} else
/*import com.dreamdisplaysx.platform.client.net.compat.CompatPayloads
import com.dreamdisplaysx.platform.client.net.compat.CustomPacketPayload
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket*/
import org.slf4j.LoggerFactory
import java.lang.reflect.Proxy
//? if >=1.19 {
import net.minecraft.ChatFormatting
import com.dreamdisplaysx.platform.client.utils.literalText
import com.dreamdisplaysx.platform.client.utils.withChatColor
//?}

class Client : ClientModInitializer, Mod {
    /** If the `LevelRenderContext` has a `BufferSource` API, this is set to true. */
    private var customGeometryUnavailable = false

    /** Called on client initialization. */
    override fun onInitializeClient() {
        // The Platform must be in the registry before onModInit so ClientStartupManager
        // can host the ClientApplication on top of it during bootstrap.
        DreamServices.registry.register(PlatformServices.PLATFORM, FabricPlatformIntegrationProvider.create())
        Initializer.onModInit(this)

        // NeoForge owns registration through RegisterDebugEntriesEvent. Fabric's debug entry
        // registrar is intentionally disabled: mutating the vanilla map here races the F3
        // screen bootstrap on Sodium/modern MC and corrupts overlay layout.
        //? if >=26 && false {
        com.dreamdisplaysx.platform.client.debug.DebugScreenEntryRegistrar.register()
        //?}

        // Note: PayloadTypeRegistry registrations are done in platform/server/ (it's a main entrypoint)
        // which runs on both integrated and dedicated servers, before the client entrypoint.

        //? if >=1.20.5 {
        // Protocol v2: every packet arrives as one opaque envelope payload
        ClientPlayNetworking.registerGlobalReceiver(V2Payload.TYPE) { payload, _ ->
            Initializer.onV2Packet(payload.bytes)
        }
        ClientPlayNetworking.registerGlobalReceiver(V3Payload.TYPE) { payload, _ ->
            Initializer.onV3Packet(payload.bytes)
        }

        // Protocol v1 is unsupported; a v1 reply only tells us the server is outdated
        ClientPlayNetworking.registerGlobalReceiver(LegacyProbe.Premium.PACKET_ID) { _, _ ->
            Initializer.onLegacyServerDetected()
        }
        //?} else
        /*
        ClientPlayNetworking.registerGlobalReceiver(V2Payload.TYPE.id()) { client, _, buf, _ ->
            val bytes = ByteArray(buf.readableBytes()).also(buf::readBytes)
            client.execute { Initializer.onV2Packet(bytes) }
        }
        ClientPlayNetworking.registerGlobalReceiver(LegacyProbe.Premium.PACKET_ID.id()) { client, _, _, _ ->
            client.execute { Initializer.onLegacyServerDetected() }
        }*/

        //? if >=26 {
        LevelRenderEvents.BEFORE_GIZMOS.register { context ->
            val mc = Minecraft.getInstance()
            if (mc.level != null && mc.player != null) {
                renderSubmittedScreens(context, mc)
            }
        }

        LevelRenderEvents.BEFORE_TRANSLUCENT_TERRAIN.register { context ->
            val mc = Minecraft.getInstance()
            if (mc.level != null && mc.player != null) {
                renderBufferedScreens(context, mc)
            }
        }

        LevelRenderEvents.END_MAIN.register { _ ->
            val mc = Minecraft.getInstance()
            if (mc.level != null && mc.player != null) {
                // Render popout windows after all Minecraft / mod rendering is submitted,
                // so any GL-context switch (macOS GLFW backend) does not disturb in-flight commands.
                DisplayRegistry.getScreens().forEach { it.renderPopout() }
            }
        }

        //?} else
        /*WorldRenderEvents.AFTER_ENTITIES.register { context ->
            val mc = Minecraft.getInstance()
            if (mc.level != null && mc.player != null) {
                val stack = worldPoseStack(context)
                val camera = mainCamera(mc)
                UnshadedDisplayPass.capture(stack, camera)
                ScreenRenderer.render(stack, camera)
                DisplayRegistry.getScreens().forEach { it.renderPopout() }
            }
        }*/

        //? if >=26 {
        LevelRenderEvents.BEFORE_BLOCK_OUTLINE.register { _, state -> !isDisplayBlock(state.pos()) }
        //?} else
        /*
        //? if ==1.21.11 {
        WorldRenderEvents.BEFORE_BLOCK_OUTLINE.register { _, state -> !isDisplayBlock(state.pos()) }
        //?}
        //? if <1.21.11 {
        WorldRenderEvents.BLOCK_OUTLINE.register { _, context -> !isDisplayBlock(context.blockPos()) }
        //?}
        */

        //? if >=1.21.11 {
        HudElementRegistry.addLast(
            Identifier.fromNamespaceAndPath(Initializer.MOD_ID, "pip_overlay")
        ) { graphics, deltaTracker ->
            Initializer.onRenderHud(
                Minecraft.getInstance(), graphics,
                deltaTracker.getGameTimeDeltaPartialTick(false)
            )
        }
        //?} else
        /*HudRenderCallback.EVENT.register { graphics, deltaTracker ->
            Initializer.onRenderHud(
                Minecraft.getInstance(),
                //? if >=1.20 {
                graphics,
                //?}
                //? if <1.20 {
                com.dreamdisplaysx.platform.client.ui.compat.GuiGraphics(graphics),
                //?}
                //? if >=1.21.1 {
                deltaTracker.getGameTimeDeltaPartialTick(false)
                //?}
                //? if <1.21.1 {
                deltaTracker
                //?}
            )
        }*/

        ClientTickEvents.END_CLIENT_TICK.register { Initializer.onEndTick(it) }

        // Opens the Bilibili login screen (QR code / phone + password); only usable when not
        // already logged in and when the player is OP on the server.
        //? if >=1.19 {
        ClientCommandRegistrationCallback.EVENT.register { dispatcher, _ ->
            dispatcher.register(
                clientLiteral("dlogin")
                    .executes {
                        if (!ClientStateManager.isAdmin) {
                            sendClientChat("You need OP on this server to log in to Bilibili.")
                            return@executes 0
                        }
                        if (BilibiliApi.cookie.isNotBlank()) {
                            //? if >=26 {
                            Minecraft.getInstance().player?.sendSystemMessage(
                                net.minecraft.network.chat.Component.literal("§eAlready logged in. Use /dlogoff first."))
                            //?} else
                            /*Minecraft.getInstance().player?.displayClientMessage(
                                net.minecraft.network.chat.Component.literal("§eAlready logged in. Use /dlogoff first."), false)*/
                            return@executes 1
                        }
                        // Queue the screen for the next client tick. `Minecraft.execute` runs
                        // synchronously when already on the render thread, so deferring through it
                        // still opened (and immediately closed) the screen inside this dispatch,
                        // which made /dlogin look like a no-op on every version.
                        Initializer.openScreenNextTick(PlatformLoginScreen())
                        1
                    }
            )
            dispatcher.register(
                clientLiteral("dlogoff")
                    .executes {
                        if (!ClientStateManager.isAdmin) {
                            sendClientChat("You need OP on this server to log out of Bilibili.")
                            return@executes 0
                        }
                        if (BilibiliApi.cookie.isBlank()) {
                            //? if >=26 {
                            Minecraft.getInstance().player?.sendSystemMessage(
                                net.minecraft.network.chat.Component.literal("§eNot logged in."))
                            //?} else
                            /*Minecraft.getInstance().player?.displayClientMessage(
                                net.minecraft.network.chat.Component.literal("§eNot logged in."), false)*/
                            return@executes 1
                        }
                        BilibiliLoginManager.logout()
                        BilibiliApi.cookie = ""
                        BilibiliAccountLabel.invalidate()
                        //? if >=26 {
                        Minecraft.getInstance().player?.sendSystemMessage(
                            net.minecraft.network.chat.Component.literal("§aLogged out of Bilibili."))
                        //?} else
                        /*Minecraft.getInstance().player?.displayClientMessage(
                            net.minecraft.network.chat.Component.literal("§aLogged out of Bilibili."), false)*/
                        1
                    }
            )
        }
        //?}

        UseBlockCallback.EVENT.register { _, world, _, _ ->
            if (!world.isClientSide) InteractionResult.PASS
            else if (DisplayMenuInputHandler.tryOpenFromWorld()) InteractionResult.FAIL
            else InteractionResult.PASS
        }
        ClientPlayConnectionEvents.JOIN.register { _, _, client ->
            if (client.level != null && client.player != null) {
                val serverId = if (client.isLocalServer) "singleplayer"
                else client.currentServer?.ip ?: "unknown"
                Initializer.onServerJoined(serverId)
            }
        }

        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            Initializer.onServerLeft()
        }

        ClientLifecycleEvents.CLIENT_STOPPING.register { Initializer.onStop() }

        // Opt-in hotkeys in Options -> Controls. Registered last so a failure here cannot stop the
        // packet/render wiring above from coming up; Fabric needs the loader hook because
        // `KeyMapping` alone only lands in the vanilla list if `KeyBindingHelper` adds it.
        FabricHotkeyRegistration.register()
    }

    /**
     * Client command literal builder; the Fabric command API moved from `ClientCommandManager` to
     * `ClientCommands` in 26.x and only exists at all from 1.19 (Fabric API's `command.v2` package).
     */
    //? if >=1.19 {
    //? if >=26 {
    private fun clientLiteral(name: String) = ClientCommands.literal(name)
    //?} else
    /*private fun clientLiteral(name: String) = ClientCommandManager.literal(name)*/
    //?}

    //? if >=1.19 {
    /** Sends [text] to this client's chat HUD in [color], on the client thread. */
    private fun sendClientChat(text: String, color: ChatFormatting = ChatFormatting.RED) {
        val mc = Minecraft.getInstance()
        val message = literalText(text).withStyle { it.withChatColor(color) }
        mc.execute {
            //? if >=26.2 {
            mc.gui.chatListener().handleSystemMessage(message, false)
            //?}
            //? if >=26.1 <26.2 {
            mc.gui.chat.addClientSystemMessage(message)
            //?}
            //? if <26.1 {
            mc.gui.chat.addMessage(message)
            //?}
        }
    }
    //?}

    /** Packet sender. */
    override fun sendPacket(packet: CustomPacketPayload) {
        //? if >=1.20.5 {
        ClientPlayNetworking.send(packet)
        //?} else
        /*Minecraft.getInstance().connection?.send(
            ServerboundCustomPayloadPacket(packet.type().id(), CompatPayloads.encode(packet)),
        )*/
    }

    private fun isDisplayBlock(pos: BlockPos): Boolean =
        DisplayRegistry.getScreens().any { it.isInScreen(pos) }

    //? if >=26 {
    /** Cached `SubmitNodeCollector$CustomGeometryRenderer` interface, resolved once. */
    private val customGeometryRendererClass: Class<*> by lazy {
        Class.forName("net.minecraft.client.renderer.SubmitNodeCollector\$CustomGeometryRenderer")
    }

    /** Cached `LevelRenderContext.submitNodeCollector` accessor (the context's runtime class is stable). */
    private var submitNodeCollectorMethod: java.lang.reflect.Method? = null

    /** Cached `SubmitNodeCollector.submitCustomGeometry(PoseStack, RenderType, CustomGeometryRenderer)`. */
    private var submitCustomGeometryMethod: java.lang.reflect.Method? = null

    /** Whether the `LevelRenderContext` runtime class exposes `bufferSource` (probed once). */
    private var hasBufferSourceCache: Boolean? = null

    // Upstream 1d9120aa: cache the reflective lookups so the render path stops re-resolving them every frame.
    private var bufferSourceMethod: java.lang.reflect.Method? = null
    private var getBufferMethod: java.lang.reflect.Method? = null
    private var endBatchMethod: java.lang.reflect.Method? = null

    /** Renders the screen using the `submitNodeCollector` API. */
    private fun renderSubmittedScreens(context: LevelRenderContext, mc: Minecraft) {
        val camera = mainCamera(mc)
        if (hasBufferSource(context)) {
            return
        }

        UnshadedDisplayPass.capture(context.poseStack(), camera)

        val submitNodeCollector = runCatching {
            val method = submitNodeCollectorMethod
                ?.takeIf { it.declaringClass.isAssignableFrom(context.javaClass) }
                ?: context.javaClass.getMethod("submitNodeCollector").also { submitNodeCollectorMethod = it }
            method.invoke(context)
        }.getOrNull()

        if (submitNodeCollector == null || customGeometryUnavailable) {
            ScreenRenderer.render(context.poseStack(), camera)
            return
        }

        runCatching {
            ScreenRenderer.render(context.poseStack(), camera) { type, appendVertices ->
                submitCustomGeometry(context.poseStack(), submitNodeCollector, type, appendVertices)
            }
        }.onFailure { e ->
            customGeometryUnavailable = true
            logger.warn("Fabric custom geometry submission unavailable, falling back to immediate rendering: ${e.message}.")
            ScreenRenderer.render(context.poseStack(), camera)
        }
    }

    /** Renders the screen using the `BufferSource` API. */
    private fun renderBufferedScreens(context: LevelRenderContext, mc: Minecraft) {
        if (!hasBufferSource(context)) {
            return
        }
        val camera = mainCamera(mc)
        UnshadedDisplayPass.capture(context.poseStack(), camera)
        renderWithBufferSource(context, camera)
    }

    /** If the `LevelRenderContext` has a `BufferSource` API, returns true. */
    private fun hasBufferSource(context: LevelRenderContext): Boolean =
        hasBufferSourceCache
            ?: runCatching { context.javaClass.getMethod("bufferSource") }.isSuccess.also { hasBufferSourceCache = it }

    /** Renders the screen using the `BufferSource` API. */
    private fun renderWithBufferSource(context: LevelRenderContext, camera: Camera) {
        val bufferSource = runCatching {
            val method = bufferSourceMethod?.takeIf { it.declaringClass.isAssignableFrom(context.javaClass) }
                ?: context.javaClass.getMethod("bufferSource").also { bufferSourceMethod = it }
            method.invoke(context)
        }.getOrNull() ?: return
        val getBuffer = getBufferMethod?.takeIf { it.declaringClass.isAssignableFrom(bufferSource.javaClass) }
            ?: runCatching { bufferSource.javaClass.getMethod("getBuffer", RenderType::class.java) }
                .getOrNull()?.also { getBufferMethod = it } ?: return
        val endBatch = endBatchMethod?.takeIf { it.declaringClass.isAssignableFrom(bufferSource.javaClass) }
            ?: runCatching { bufferSource.javaClass.getMethod("endBatch") }
                .getOrNull()?.also { endBatchMethod = it } ?: return

        ScreenRenderer.render(context.poseStack(), camera) { type, appendVertices ->
            appendVertices(context.poseStack().last(), getBuffer.invoke(bufferSource, type) as VertexConsumer)
        }
        endBatch.invoke(bufferSource)
    }

    /**
     * Submits custom geometry to the GPU. The renderer proxy is per-quad by design: the collector
     * renders deferred, so each submission must capture its own [appendVertices] (the generated
     * proxy class itself is cached by the JDK, so per-call instantiation is just an allocation).
     */
    private fun submitCustomGeometry(
        stack: PoseStack,
        submitNodeCollector: Any,
        type: RenderType,
        appendVertices: (PoseStack.Pose, VertexConsumer) -> Unit,
    ) {
        val rendererClass = customGeometryRendererClass
        val renderer = Proxy.newProxyInstance(rendererClass.classLoader, arrayOf(rendererClass)) { _, method, args ->
            if (method.name == "render" && args != null && args.size == 2) {
                appendVertices(args[0] as PoseStack.Pose, args[1] as VertexConsumer)
            }
            null
        }
        val method = submitCustomGeometryMethod
            ?.takeIf { it.declaringClass.isAssignableFrom(submitNodeCollector.javaClass) }
            ?: submitNodeCollector.javaClass
                .getMethod("submitCustomGeometry", PoseStack::class.java, RenderType::class.java, rendererClass)
                .also { submitCustomGeometryMethod = it }
        method.invoke(submitNodeCollector, stack, type, renderer)
    }
    //?}

    /** Main camera accessor. */
    private fun mainCamera(mc: Minecraft): Camera {
        //? if >=26.2 {
        return mc.gameRenderer.mainCamera()
        //?} else
        /*return mc.gameRenderer.getMainCamera()*/
    }

    /** World pose stack accessor. */
    private fun worldPoseStack(context: Any): PoseStack =
        runCatching { context.javaClass.getMethod("matrixStack") }
            .getOrElse { context.javaClass.getMethod("matrices") }
            .invoke(context) as PoseStack

    private companion object {
        /** Logger. */
        private val logger = LoggerFactory.getLogger(javaClass)
    }
}
