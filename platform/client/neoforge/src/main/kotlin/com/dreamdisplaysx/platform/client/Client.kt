package com.dreamdisplaysx.platform.client

import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.platform.client.login.PlatformLoginScreen
import com.dreamdisplaysx.platform.client.platform.NeoForgePlatformIntegrationProvider
import com.dreamdisplaysx.api.platform.service.keys.PlatformServices
import com.dreamdisplaysx.platform.client.login.BilibiliLoginManager
import com.dreamdisplaysx.platform.client.managers.ClientStateManager
import com.dreamdisplaysx.platform.client.render.ScreenRenderer
import com.dreamdisplaysx.platform.client.ui.widgets.BilibiliAccountLabel
import com.dreamdisplaysx.platform.client.Mod as DreamMod
import com.dreamdisplaysx.media.source.bilibili.BilibiliApi
import com.mojang.blaze3d.systems.RenderSystem
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.commands.Commands
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.neoforged.api.distmarker.Dist
import net.neoforged.bus.api.IEventBus
import net.neoforged.bus.api.SubscribeEvent
import net.neoforged.fml.common.Mod
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent
import net.neoforged.neoforge.client.event.ClientTickEvent
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent
import net.neoforged.neoforge.client.event.RenderGuiEvent
import net.neoforged.neoforge.client.event.RenderLevelStageEvent
//? if >=1.21.11 {
import net.neoforged.neoforge.client.event.lifecycle.ClientStoppingEvent
//?}
import net.neoforged.neoforge.common.NeoForge
import net.minecraft.ChatFormatting
import com.dreamdisplaysx.platform.client.utils.literalText
import com.dreamdisplaysx.platform.client.utils.withChatColor

@Mod(value = Initializer.MOD_ID, dist = [Dist.CLIENT])
class Client(modEventBus: IEventBus) : DreamMod {
    init {
        // The Platform must be in the registry before onModInit, so ClientStartupManager
        // can host the ClientApplication on top of it during bootstrap.
        DreamServices.registry.register(PlatformServices.PLATFORM, NeoForgePlatformIntegrationProvider.create())
        Initializer.onModInit(this)
        // Register the Cloth Config screen as the in-game config UI (requires Cloth Config installed);
        // without Cloth there is no in-game editor — Config.toml remains the source of truth.
        registerConfigScreenFactory()

        //? if >=26 {
        modEventBus.addListener(::onRegisterDebugEntries)
        //?}
        // `RegisterKeyMappingsEvent` is an IModBusEvent, so it must go through modEventBus; on the
        // game bus it would simply never fire and the hotkeys would stay invisible in Controls.
        modEventBus.addListener(NeoForgeHotkeyRegistration::onRegister)

        // Payload registration lives entirely in NeoForgeServer.registerPayloads (see
        // platform/server/.../Main.kt): that class loads unconditionally on every dist, unlike this
        // one (dist = [Dist.CLIENT]), and NeoForge rejects registering the same payload id twice,
        // so there can only be one registrar per mod, not one per @Mod class.

        // RegisterClientCommandsEvent is a game-bus (NeoForge.EVENT_BUS) event, not an
        // IModBusEvent, so it must not go through modEventBus.
        NeoForge.EVENT_BUS.addListener(this::onRegisterClientCommands)
        NeoForge.EVENT_BUS.register(this)
    }

    /** Registers client-side commands. */
    private fun onRegisterClientCommands(event: RegisterClientCommandsEvent) {
        // Opens the Bilibili login screen (QR code / phone + password) — only usable when not
        // already logged in and when the player is OP on the server.
        event.dispatcher.register(
            Commands.literal("dlogin")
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
        // Logs out of Bilibili — only usable when logged in and OP.
        event.dispatcher.register(
            Commands.literal("dlogoff")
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

    /** On server join / leave events. */
    @SubscribeEvent
    fun onLogin(event: ClientPlayerNetworkEvent.LoggingIn) {
        val mc = Minecraft.getInstance()
        if (mc.level != null && mc.player != null) {
            val serverId = if (mc.hasSingleplayerServer()) "singleplayer"
            else mc.currentServer?.ip ?: "unknown"
            Initializer.onServerJoined(serverId)
        }
    }

    /** On server join / leave events. */
    @SubscribeEvent
    fun onDisconnect(event: ClientPlayerNetworkEvent.LoggingOut) {
        Initializer.onServerLeft()
    }

    //? if >=1.21.11 {
    /** On client shutdown. */
    @SubscribeEvent
    fun onClientStopping(event: ClientStoppingEvent) {
        Initializer.onStop()
    }
    //?}

    /** Registers the Cloth Config screen factory when Cloth is present on the classpath. */
    private fun registerConfigScreenFactory() {
        val clothConfigClass = try {
            Class.forName("me.shedaniel.clothconfig2.api.ConfigBuilder")
            true
        } catch (_: Exception) {
            false
        }
        if (!clothConfigClass) return
        // IConfigScreenFactory is a functional interface: Screen createScreen(ModContainer, Screen)
        // Using reflection to avoid a compile dependency on the NeoForge client API.
        val factoryClass = try {
            Class.forName("net.neoforged.neoforge.client.gui.IConfigScreenFactory")
        } catch (_: Exception) {
            return
        }
        val container = net.neoforged.fml.ModLoadingContext.get().getActiveContainer()
        val registerMethod = container.javaClass.getMethod("registerExtensionPoint", Class::class.java, Any::class.java)
        val factory = java.lang.reflect.Proxy.newProxyInstance(
            factoryClass.classLoader, arrayOf(factoryClass),
        ) { _, _, args ->
            // The first argument is the ModContainer (ignored), the second is the parent Screen.
            val parent = args[1] as? net.minecraft.client.gui.screens.Screen
            com.dreamdisplaysx.platform.client.config.NeoForgeClothConfigScreen.create(parent)
        }
        registerMethod.invoke(container, factoryClass, factory)
    }

    //? if >=1.21.11 {
    /** On render events. */
    @SubscribeEvent
    fun onRenderAfterLevel(event: RenderLevelStageEvent.AfterLevel) {
        val mc = Minecraft.getInstance()
        if (mc.level == null || mc.player == null) return
        val modelViewStack = RenderSystem.getModelViewStack()
        modelViewStack.pushMatrix()
        try {
            modelViewStack.mul(event.modelViewMatrix)
            ScreenRenderer.render(event.poseStack, mainCamera(mc))
        } finally {
            modelViewStack.popMatrix()
        }
    }
    //?} else
    /*
    // On render events.
    @SubscribeEvent fun onRenderAfterLevel(event: RenderLevelStageEvent) {
        val mc = Minecraft.getInstance()
        if (mc.level == null || mc.player == null) return
        if (event.stage != RenderLevelStageEvent.Stage.AFTER_PARTICLES) return
        ScreenRenderer.render(event.poseStack, event.camera)
    }*/

    /** Main camera accessor. */
    private fun mainCamera(mc: Minecraft): Camera {
        //? if >=26.2 {
        return mc.gameRenderer.mainCamera()
        //?} else
        /*return mc.gameRenderer.getMainCamera()*/
    }

    //? if >=26 {
    /** Registers the Dream DisplaysX debug entry for the F3 overlay. */
    private fun onRegisterDebugEntries(event: net.neoforged.neoforge.client.event.RegisterDebugEntriesEvent) {
        event.register(
            net.minecraft.resources.Identifier.fromNamespaceAndPath(Initializer.MOD_ID, "debug"),
            com.dreamdisplaysx.platform.client.debug.DreamDisplaysDebugEntry,
        )
    }
    //?}

    /** On tick events. */
    @SubscribeEvent
    fun onEndTick(event: ClientTickEvent.Post) {
        Initializer.onEndTick(Minecraft.getInstance())
    }

    /** On render events. */
    @SubscribeEvent
    fun onRenderGui(event: RenderGuiEvent.Post) {
        Initializer.onRenderHud(
            Minecraft.getInstance(),
            event.guiGraphics,
            event.partialTick.getGameTimeDeltaPartialTick(false)
        )
        // Render popout windows after all Minecraft/mod rendering is submitted,
        // so any GL-context switch (macOS GLFW backend) does not disturb in-flight commands.
        DisplayRegistry.getScreens().forEach { it.renderPopout() }
    }

    override fun sendPacket(packet: CustomPacketPayload) {
        /** Packet sender. */
        Minecraft.getInstance().connection?.send(packet)
    }
}
