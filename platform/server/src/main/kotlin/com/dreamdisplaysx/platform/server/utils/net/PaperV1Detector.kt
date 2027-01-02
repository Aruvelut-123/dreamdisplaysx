package com.dreamdisplaysx.platform.server.utils.net

import com.dreamdisplaysx.platform.server.PaperServer
import com.dreamdisplaysx.platform.server.utils.MessageUtil
import io.github.arnodoelinger.platformweaver.PaperOnly
import org.bukkit.entity.Player
import org.bukkit.plugin.messaging.PluginMessageListener
import org.jspecify.annotations.NullMarked
import java.util.concurrent.ConcurrentHashMap

/** Receives the frozen v1 `version` probe on Paper and asks v1-only clients to update. */
@PaperOnly
@NullMarked
object PaperV1Detector : PluginMessageListener {
    private val notified = ConcurrentHashMap.newKeySet<java.util.UUID>()
    private val plugin: PaperServer by lazy { PaperServer.getInstance() }

    fun notify(player: Player) {
        if (V2PlayerTracker.isV2(player.uniqueId)) return
        if (notified.add(player.uniqueId)) {
            MessageUtil.sendMessage(player, "outdatedClient")
        }
    }

    override fun onPluginMessageReceived(channel: String, player: Player, message: ByteArray) {
        if (channel == "dreamdisplaysx:version") notify(player)
    }
}
