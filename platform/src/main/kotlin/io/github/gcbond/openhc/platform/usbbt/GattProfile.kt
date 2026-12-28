package io.github.gcbond.openhc.platform.usbbt

import java.util.UUID

/**
 * GATT 服务端的「规格 + 回调」抽象。
 *
 * 外置蓝牙栈里有两个完全不同的使用者：
 * - HiCar（nearby 协议）：16 位 UUID 的 `FE35` / `046A` 服务，[NearbyGattProfile]
 * - CarLink（ICCOA UnionShare）：128 位 UUID 的 `2abcc850-…` 服务，carlink 模块自己实现
 *
 * [AttServer] 只负责 ATT 状态机（发现、读、写、分段写、通知），服务表与业务语义全在这里。
 * 状态码统一用 ATT 错误码（0 表示成功）。
 */
interface GattProfile {

    /** GAP 0x2A00 设备名特征里的值。 */
    val deviceName: String

    /** 要挂出来的服务，按顺序排（句柄按这个顺序分配）。 */
    val services: List<GattServiceSpec>

    /**
     * 服务端愿意接受的 ATT MTU 上限（最小 23）。
     *
     * 默认 23：外置 dongle 的 LE ACL 缓冲通常只有 27 字节，ATT PDU 23 正好一包；
     * 长值写入靠 prepare/execute 分段完成（安卓客户端会自动这么做）。
     */
    val maxMtu: Int get() = 23

    /** 读特征值。[offset] 是长读的偏移。 */
    fun onRead(peer: String, characteristic: UUID, offset: Int): GattReply

    /** 写特征值；[prepared] 为 true 表示这是分段写的一段（先攒着，等 [onExecuteWrite]）。 */
    fun onWrite(peer: String, characteristic: UUID, prepared: Boolean, offset: Int, value: ByteArray): GattReply

    /** 分段写收尾：`execute = true` 提交，`false` 丢弃。 */
    fun onExecuteWrite(peer: String, execute: Boolean) {}

    /** 客户端写了 CCCD。引擎已经把值记下来了，这里只做业务侧的额外反应（可选）。 */
    fun onClientConfigWrite(peer: String, characteristic: UUID, notificationsEnabled: Boolean, indicationsEnabled: Boolean) {}

    fun onConnected(peer: String) {}

    fun onDisconnected(peer: String) {}
}

/** 一个特征的规格。[readable] / [writable] 是业务上的访问许可；[clientConfig] 非 null 表示带 CCCD，值为初值。 */
class GattCharSpec(
    val uuid: UUID,
    val properties: Int,
    val readable: Boolean,
    val writable: Boolean,
    clientConfig: ByteArray? = null,
) {
    private val config = clientConfig?.copyOf()

    /** CCCD 初值；没有 CCCD 为 null。 */
    val clientConfig: ByteArray? get() = config?.copyOf()

    val hasClientConfig: Boolean get() = config != null
}

/** 一个服务的规格。 */
class GattServiceSpec(val uuid: UUID, val characteristics: List<GattCharSpec>)

/** 读写回应：ATT 状态码 + 可选的值。 */
class GattReply(status: Int, value: ByteArray? = null) {
    val status: Int = status

    private val bytes = value?.copyOf()

    val value: ByteArray? get() = bytes?.copyOf()

    companion object {
        fun ok(value: ByteArray? = null): GattReply = GattReply(AttStatus.SUCCESS, value)
    }
}

/** ATT 错误码（蓝牙核心规范 Vol 3 Part F）。 */
object AttStatus {
    const val SUCCESS = 0x00
    const val INVALID_HANDLE = 0x01
    const val READ_NOT_PERMITTED = 0x02
    const val WRITE_NOT_PERMITTED = 0x03
    const val INVALID_PDU = 0x04
    const val INSUFFICIENT_AUTHENTICATION = 0x05
    const val REQUEST_NOT_SUPPORTED = 0x06
    const val INVALID_OFFSET = 0x07
    const val INSUFFICIENT_AUTHORIZATION = 0x08
    const val PREPARE_QUEUE_FULL = 0x09
    const val ATTRIBUTE_NOT_FOUND = 0x0A
    const val UNSUPPORTED_GROUP_TYPE = 0x10
    const val INVALID_ATTRIBUTE_LENGTH = 0x0D
}
