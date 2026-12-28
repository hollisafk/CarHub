package io.github.gcbond.openhc.platform.usbbt

import io.github.gcbond.openhc.core.nearby.NearbyGatt
import io.github.gcbond.openhc.core.nearby.NearbyGattResponder
import java.util.UUID

/**
 * HiCar（nearby 协议）在 [AttServer] 上的适配：服务表取自 [NearbyGatt]，读写语义全部交给 [NearbyGattResponder]。
 *
 * 这一层是为重构而生的「胶水」，行为与改造前逐字节一致（`AttGattServerTest` 就是它的回归契约）。
 */
class NearbyGattProfile(
    override val deviceName: String,
    private val log: (String) -> Unit = {},
    private val responder: NearbyGattResponder = NearbyGattResponder(),
) : GattProfile {

    override val services: List<GattServiceSpec> = NearbyGatt.SERVICES.map { service ->
        GattServiceSpec(
            service.uuid,
            service.characteristics.map { ch ->
                GattCharSpec(ch.uuid, ch.properties, ch.readable, ch.writable, ch.clientConfig)
            },
        )
    }

    override fun onRead(peer: String, characteristic: UUID, offset: Int): GattReply =
        responder.readCharacteristic(peer, characteristic, offset).toGatt()

    override fun onWrite(peer: String, characteristic: UUID, prepared: Boolean, offset: Int, value: ByteArray): GattReply {
        val write = responder.writeCharacteristic(peer, characteristic, prepared, offset, value)
        val received = write.received
        if (write.reply.status == NearbyGattResponder.STATUS_SUCCESS && received != null) {
            log("ATT：对端 $peer 写 ${NearbyGatt.short(characteristic)}：${NearbyGattResponder.describe(received)}")
        }
        return write.reply.toGatt()
    }

    override fun onExecuteWrite(peer: String, execute: Boolean) {
        val write = responder.executeWrite(peer, execute)
        val characteristic = write.characteristic
        val received = write.received
        if (characteristic != null && received != null) {
            log("ATT：对端 $peer 执行分段写 ${NearbyGatt.short(characteristic)}：${NearbyGattResponder.describe(received)}")
        }
    }

    override fun onConnected(peer: String) {
        responder.connected(peer)
    }

    override fun onDisconnected(peer: String) {
        responder.disconnected(peer)
    }

    private fun NearbyGattResponder.Reply.toGatt(): GattReply = GattReply(status, value)
}
