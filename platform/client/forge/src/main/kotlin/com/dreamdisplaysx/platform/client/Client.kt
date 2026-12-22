//? if >=1.19 {
package com.dreamdisplaysx.platform.client

import com.dreamdisplaysx.api.runtime.registry.service.getOrNull
import com.dreamdisplaysx.api.platform.service.keys.PlatformServices
import com.dreamdisplaysx.platform.client.core.DreamServices
import com.dreamdisplaysx.platform.client.displays.DisplayRegistry
import com.dreamdisplaysx.platform.client.input.DisplayMenuInputHandler
import com.dreamdisplaysx.platform.client.input.MouseButtons
import com.dreamdisplaysx.platform.client.login.PlatformLoginScreen
import com.dreamdisplaysx.platform.client.login.BilibiliLoginManager
import com.dreamdisplaysx.platform.client.managers.ClientStateManager
import com.dreamdisplaysx.platform.client.ui.widgets.BilibiliAccountLabel
import com.dreamdisplaysx.media.source.bilibili.BilibiliApi
import com.dreamdisplaysx.platform.client.utils.literalText
import com.dreamdisplaysx.platform.client.utils.withChatColor
import net.minecraft.ChatFormatting
import net.minecraft.commands.Commands
import com.dreamdisplaysx.platform.client.net.compat.CustomPacketPayload
import com.dreamdisplaysx.platform.client.overlay.CrosshairPolicy
import com.dreamdisplaysx.platform.client.overlay.OverlayManager
import com.dreamdisplaysx.platform.client.platform.ForgePlatformIntegrationProvider
import com.dreamdisplaysx.platform.client.render.ScreenRenderer
import com.dreamdisplaysx.platform.client.render.UnshadedDisplayPass
import com.dreamdisplaysx.platform.client.ui.FullscreenOverlayManager
import com.dreamdisplaysx.platform.client.ui.MinecraftOverlayRenderContext
import com.dreamdisplaysx.platform.client.utils.MinecraftScreenUtil
import com.dreamdisplaysx.platform.client.net.compat.CompatPayloads
//? if <1.20 {
import com.dreamdisplaysx.platform.client.ui.compat.GuiGraphics
//?}
import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket
import net.minecraft.world.InteractionResult
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.RegisterClientCommandsEvent
import net.minecraftforge.client.event.RenderGuiEvent
import net.minecraftforge.client.event.RenderGuiOverlayEvent
import net.minecraftforge.client.event.RenderHighlightEvent
import net.minecraftforge.client.event.RenderLevelStageEvent
import net.minecraftforge.client.event.ScreenEvent
import net.minecraftforge.client.gui.overlay.VanillaGuiOverlay
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.event.GameShuttingDownEvent
import net.minecraftforge.event.TickEvent
import net.minecraftforge.event.entity.player.PlayerInteractEvent
import net.minecraftforge.eventbus.api.SubscribeEvent
import net.minecraftforge.fml.ModList
import net.minecraftforge.fml.ModLoadingContext

/** `Forge` client side, brought up by `ForgeServer` on the client dist. */
object Client : Mod {
    private val hiddenHudOverlays = listOf(
        VanillaGuiOverlay.HOTBAR, VanillaGuiOverlay.ARMOR_LEVEL, VanillaGuiOverlay.FOOD_LEVEL,
        VanillaGuiOverlay.AIR_LEVEL, VanillaGuiOverlay.MOUNT_HEALTH, VanillaGuiOverlay.JUMP_BAR,
        VanillaGuiOverlay.EXPERIENCE_BAR, VanillaGuiOverlay.ITEM_NAME, VanillaGuiOverlay.PLAYER_HEALTH,
        VanillaGuiOverlay.CHAT_PANEL, VanillaGuiOverlay.SCOREBOARD, VanillaGuiOverlay.PLAYER_LIST,
        VanillaGuiOverlay.BOSS_EVENT_PROGRESS,
    ).map { it.id() }.toSet()

    /** Registers the client side. */
    fun init() {
        // The legacy Forge source set ships no Cloth config screen (only Fabric and NeoForge do),
        // so 1.18.2-1.20.1 has no in-game settings screen.

        DreamServices.registry.register(PlatformServices.PLATFORM, ForgePlatformIntegrationProvider.create())
        Initializer.onModInit(this)

        MinecraftForge.EVENT_BUS.register(this)
        // RegisterClientCommandsEvent is a game-bus event on Forge too, and it is the only way to
        // get a client-only command (/dlogin, /dlogoff). This module previously registered none,
        // so both commands answered "unknown or incomplete command" on 1.18.2-1.20.1 Forge.
        MinecraftForge.EVENT_BUS.addListener(this::onRegisterClientCommands)
        // `RegisterKeyMappingsEvent` lives on the mod bus, not the game bus, and is the only way to
        // get the hotkeys into Options -> Controls on Forge.
        ForgeHotkeyRegistration.register()
    }

    /** On server join event. */
    @SubscribeEvent
    fun onLogin(event: ClientPlayerNetworkEvent.LoggingIn) {
        val mc = Minecraft.getInstance()
        if (mc.level != null && mc.player != null) {
            val serverId = if (mc.hasSingleplayerServer()) "singleplayer"
            else mc.currentServer?.ip ?: "unknown"
            Initializer.onServerJoined(serverId)
        }
    }

    /** On server leave event. */
    @SubscribeEvent
    fun onDisconnect(event: ClientPlayerNetworkEvent.LoggingOut) {
        Initializer.onServerLeft()
    }

    /** On client shutdown. */
    @SubscribeEvent
    fun onShutdown(event: GameShuttingDownEvent) {
        Initializer.onStop()
    }

    @SubscribeEvent
    fun onRenderLevel(event: RenderLevelStageEvent) {
        val mc = Minecraft.getInstance()
        if (mc.level == null || mc.player == null) return
        when (event.stage) {
            RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES -> {
                UnshadedDisplayPass.capture(event.poseStack, event.camera)
                ScreenRenderer.render(event.poseStack, event.camera)
            }
            //? if >=1.20 {
            RenderLevelStageEvent.Stage.AFTER_LEVEL -> UnshadedDisplayPass.drawPending()
            //?} else
            /*RenderLevelStageEvent.Stage.AFTER_WEATHER -> UnshadedDisplayPass.drawPending()*/
            else -> Unit
        }
    }

    @SubscribeEvent
    fun onRenderBlockHighlight(event: RenderHighlightEvent.Block) {
        if (isDisplayBlock(event.target.blockPos)) {
            event.isCanceled = true
        }
    }

    @SubscribeEvent
    fun onUseBlock(event: PlayerInteractEvent.RightClickBlock) {
        if (!event.level.isClientSide) return
        if (DisplayMenuInputHandler.tryOpenFromWorld()) {
            event.cancellationResult = InteractionResult.FAIL
            event.isCanceled = true
        }
    }

    private fun isDisplayBlock(pos: BlockPos): Boolean =
        DisplayRegistry.getScreens().any { it.isInScreen(pos) }

    @SubscribeEvent
    fun onClientTick(event: TickEvent.ClientTickEvent) {
        if (event.phase == TickEvent.Phase.END) Initializer.onEndTick(Minecraft.getInstance())
    }

    @SubscribeEvent
    fun onRenderGui(event: RenderGuiEvent.Post) {
        //? if >=1.20 {
        Initializer.onRenderHud(Minecraft.getInstance(), event.guiGraphics, event.partialTick)
        //?} else
        /*Initializer.onRenderHud(Minecraft.getInstance(), GuiGraphics(event.poseStack), event.partialTick)*/
        DisplayRegistry.getScreens().forEach { it.renderPopout() }
    }

    @SubscribeEvent
    fun onRenderOverlay(event: RenderGuiOverlayEvent.Pre) {
        val id = event.overlay.id()
        if (id == VanillaGuiOverlay.CROSSHAIR.id()) {
            val suppress = DreamServices.registry.getOrNull<CrosshairPolicy>()
                ?.shouldSuppressCrosshair()
                ?: ClientStateManager.isOnScreen
            if (suppress) event.isCanceled = true
        } else if (id in hiddenHudOverlays && FullscreenOverlayManager.shouldHideVanillaHud) {
            event.isCanceled = true
        }
    }

    @SubscribeEvent
    fun onScreenRenderPre(event: ScreenEvent.Render.Pre) {
        if (FullscreenOverlayManager.isEmpty) return
        val mc = Minecraft.getInstance()
        FullscreenOverlayManager.onClientTick(mc)
        if (FullscreenOverlayManager.isEmpty) return
        if (MinecraftScreenUtil.isTransientLoadingScreen(MinecraftScreenUtil.currentScreen(mc))) return
        //? if >=1.20 {
        FullscreenOverlayManager.renderAll(mc, event.guiGraphics, event.partialTick)
        //?} else
        /*FullscreenOverlayManager.renderAll(mc, GuiGraphics(event.poseStack), event.partialTick)*/
    }

    @SubscribeEvent
    fun onScreenRenderPost(event: ScreenEvent.Render.Post) {
        val mc = Minecraft.getInstance()
        //? if >=1.20 {
        val graphics = event.guiGraphics
        //?} else
        /*val graphics = GuiGraphics(event.poseStack)*/
        if (!FullscreenOverlayManager.isEmpty &&
            MinecraftScreenUtil.isTransientLoadingScreen(MinecraftScreenUtil.currentScreen(mc))
        ) {
            FullscreenOverlayManager.renderAll(mc, graphics, event.partialTick)
        }
        val overlays = DreamServices.registry.getOrNull<OverlayManager>() ?: return
        if (overlays.isEmpty) return
        overlays.renderAll(
            MinecraftOverlayRenderContext(
                mc, graphics, event.mouseX, event.mouseY, MouseButtons.hardwareLeftDown(), event.partialTick,
            )
        )
    }

    /** Registers the client-only Bilibili commands; Forge 1.18.2-1.20.1 needs this explicitly. */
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
                        chatToPlayer("Already logged in. Use /dlogoff first.")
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
                        chatToPlayer("Not logged in.")
                        return@executes 1
                    }
                    BilibiliLoginManager.logout()
                    BilibiliApi.cookie = ""
                    BilibiliAccountLabel.invalidate()
                    chatToPlayer("Logged out of Bilibili.", ChatFormatting.GREEN)
                    1
                }
        )
    }

    /** Sends [text] to this client's chat HUD in [color], on the client thread. */
    private fun sendClientChat(text: String, color: ChatFormatting = ChatFormatting.RED) {
        val mc = Minecraft.getInstance()
        val message = literalText(text).withStyle { it.withChatColor(color) }
        mc.execute {
            mc.gui.chat.addMessage(message)
        }
    }

    /** Sends a pre-coloured [text] line to this client's chat HUD. */
    private fun chatToPlayer(text: String, color: ChatFormatting = ChatFormatting.YELLOW) {
        val mc = Minecraft.getInstance()
        val message = literalText(text).withStyle { it.withChatColor(color) }
        mc.execute {
            mc.player?.displayClientMessage(message, false)
        }
    }

    override fun sendPacket(packet: CustomPacketPayload) {
        Minecraft.getInstance().connection?.send(ServerboundCustomPayloadPacket(packet.type().id(), CompatPayloads.encode(packet)))
    }
}
//?}
