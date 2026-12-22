package com.dreamdisplaysx.platform.server.utils.net

import com.dreamdisplaysx.platform.client.net.LegacyProbe
import com.dreamdisplaysx.platform.server.utils.MessageUtil
import io.github.arnodoelinger.platformweaver.FabricOnly
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import java.util.concurrent.ConcurrentHashMap

/**
 * Receives the frozen v1 `version` probe on Fabric. Every client sends it after its v2 hello, so one
 * arriving from a player who never negotiated v2 means a v1-only client that must update.
 */
@FabricOnly
object FabricV1Detector {
    private val notified = ConcurrentHashMap.newKeySet<java.util.UUID>()

    fun register() {
        //? if >=1.20.5 {
        ServerPlayNetworking.registerGlobalReceiver(LegacyProbe.Version.PACKET_ID) { _, context ->
            val player = context.player()
            if (V2PlayerTracker.isV2(player.uuid)) return@registerGlobalReceiver
            if (notified.add(player.uuid)) {
                MessageUtil.sendMessage(player, "outdatedClient")
            }
        }
        //?} else
        /*ServerPlayNetworking.registerGlobalReceiver(LegacyProbe.Version.PACKET_ID.id()) { _, player, _, buf, _ ->
            // Drain the probe body so the buffer is not left half-read.
            runCatching { buf.readUtf() }
            if (V2PlayerTracker.isV2(player.uuid)) return@registerGlobalReceiver
            if (notified.add(player.uuid)) {
                MessageUtil.sendMessage(player, "outdatedClient")
            }
        }*/
    }
}
