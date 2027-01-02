package com.dreamdisplaysx.platform.server.utils.net

import com.dreamdisplaysx.api.protocol.model.PacketDirection
import com.dreamdisplaysx.core.protocol.common.PacketRegistry
import com.dreamdisplaysx.platform.client.net.V3Payload
import io.github.arnodoelinger.platformweaver.FabricOnly
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking

/** Generation-3 batch receiver for Fabric servers. */
@FabricOnly
object FabricV3Networking {
    fun registerReceivers() {
        // V3 envelopes ride the typed-payload API, so a pre-1.20.5 server only ever speaks V2.
        //? if >=1.20.5 {
        ServerPlayNetworking.registerGlobalReceiver(V3Payload.TYPE) { payload, context ->
            runCatching {
                PacketRegistry.decodeV3(payload.bytes, PacketDirection.CLIENT_TO_SERVER).forEach {
                    FabricV2Networking.dispatch(context.player(), context.server(), it)
                }
            }
        }
        //?}
    }
}
