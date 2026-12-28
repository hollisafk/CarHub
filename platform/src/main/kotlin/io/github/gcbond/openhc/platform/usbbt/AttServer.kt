package io.github.gcbond.openhc.platform.usbbt

import java.util.UUID

/**
 * 裸 ATT/GATT 服务端：只做 ATT 状态机，服务表和业务语义全交给 [GattProfile]。
 *
 * 为什么不用系统的 `openGattServer`：外置 dongle 模式下我们自己是蓝牙主机，
 * 手机的 LE 链路直接落在 USB dongle 上，系统的 GATT 服务端够不到那条链路。
 *
 * 处理的是 LE ACL 上的固定通道（CID 4）：`[4 字节 L2CAP 头][ATT PDU]`。
 *
 * 已实现：MTU 交换、Find Information、Read By Group Type（16 位与 128 位 UUID）、
 * Read By Type（特征声明 7/21 字节、特征值）、Read、Read Blob、Write、Write Command、
 * Prepare Write、Execute Write、Handle Value Notification / Indication。
 *
 * 注意服务发现响应按规范带「分组结束句柄」（16 位 UUID 每项 6 字节、128 位每项 18 字节）：
 * 安卓的 GATT 客户端靠它切分每个服务的特征范围，少了就会把服务发现解析错。
 */
open class AttServer(
    private val profile: GattProfile,
    private val log: (String) -> Unit,
) {

    /** 回 ATT PDU：调用方负责包 L2CAP 头（固定通道 4）再写 ACL。 */
    var sender: ((handle: Int, attPdu: ByteArray) -> Unit)? = null

    private val lock = Object()

    /** 一条 LE 链路：句柄、对端地址、协商到的 MTU、各特征的 CCCD 当前值。 */
    private class Client(val handle: Int, val address: String) {
        var mtu: Int = MIN_MTU
        val clientConfig = HashMap<UUID, ByteArray>()
    }

    private val clients = HashMap<Int, Client>()

    // ── 属性表

    private enum class Kind { SERVICE, CHAR_DECL, VALUE, CCCD }

    private data class Attr(
        val handle: Int,
        val kind: Kind,
        /** 属性类型：服务类型（0x2800）、特征声明（0x2803）、特征值 UUID、CCCD（0x2902）、设备名（0x2A00）。 */
        val type: UUID,
        val service: GattServiceSpec? = null,
        val char: GattCharSpec? = null,
        val serviceEnd: Int = 0,
        val valueHandle: Int = 0,
        val nameBytes: ByteArray? = null,
    )

    private val attrs: List<Attr>

    init {
        val table = ArrayList<Attr>()
        var h = 1

        // GAP：设备名特征（手机读 0x2A00 就能看到车机名）
        val gapService = GattServiceSpec(uuid16(0x1800), emptyList())
        table += Attr(h++, Kind.SERVICE, uuid16(0x2800), service = gapService)
        val nameChar = GattCharSpec(uuid16(0x2A00), PROPERTY_READ, readable = true, writable = false)
        table += Attr(h++, Kind.CHAR_DECL, CHAR_DECL_TYPE, char = nameChar, valueHandle = h)
        table += Attr(h++, Kind.VALUE, uuid16(0x2A00), char = nameChar, nameBytes = profile.deviceName.toByteArray(Charsets.UTF_8))
        table[table.size - 3] = table[table.size - 3].copy(serviceEnd = h - 1)

        // GATT 服务（0x1801）：只挂个壳，服务发现时会看到它
        val gattService = GattServiceSpec(uuid16(0x1801), emptyList())
        table += Attr(h++, Kind.SERVICE, uuid16(0x2800), service = gattService)
        table[table.size - 1] = table[table.size - 1].copy(serviceEnd = h - 1)

        for (service in profile.services) {
            val serviceIndex = table.size
            table += Attr(h++, Kind.SERVICE, uuid16(0x2800), service = service)
            for (ch in service.characteristics) {
                val declHandle = h
                val valueHandle = h + 1
                table += Attr(h++, Kind.CHAR_DECL, CHAR_DECL_TYPE, char = ch, valueHandle = valueHandle)
                table += Attr(h++, Kind.VALUE, ch.uuid, char = ch, valueHandle = valueHandle)
                if (ch.hasClientConfig) {
                    table += Attr(h++, Kind.CCCD, CLIENT_CONFIG_TYPE, char = ch)
                }
            }
            table[serviceIndex] = table[serviceIndex].copy(serviceEnd = h - 1)
        }
        attrs = table
        log("ATT：服务表 ${attrs.size} 个属性，服务 ${profile.services.size + 2} 个（MTU 上限 ${profile.maxMtu}）")
    }

    // ── 入口

    fun onConnected(handle: Int, peerAddress: String) {
        synchronized(lock) {
            clients[handle] = Client(handle, peerAddress)
        }
        profile.onConnected(peerAddress.uppercase())
        log("ATT：对端 $peerAddress 连上（句柄 $handle），GATT 服务端就绪")
    }

    fun onDisconnected(handle: Int, peerAddress: String) {
        synchronized(lock) { clients.remove(handle) }
        profile.onDisconnected(peerAddress.uppercase())
        log("ATT：对端 $peerAddress 断开（句柄 $handle）")
    }

    /** LE ACL 到了：payload = L2CAP 头（4 字节）+ ATT PDU，固定通道 4。 */
    fun onAcl(handle: Int, payload: ByteArray) {
        if (payload.size < 5) return
        val cid = (payload[2].toInt() and 0xFF) or ((payload[3].toInt() and 0xFF) shl 8)
        if (cid != ATT_CHANNEL) return
        val client = synchronized(lock) { clients[handle] } ?: return
        val pdu = payload.copyOfRange(4, payload.size)
        val response = synchronized(lock) { respond(client, pdu) } ?: return
        send(handle, response)
    }

    /**
     * 主动推一个特征值给对端（Notification / Indication）。
     *
     * 对端没有打开 CCCD、或者值超出当前 MTU 一包能带的长度时返回 false（调用方可以退回「让手机来读」）。
     */
    fun notify(peerAddress: String, characteristic: UUID, value: ByteArray): Boolean {
        val client = synchronized(lock) { clients.values.firstOrNull { it.address.equals(peerAddress, true) } } ?: run {
            log("ATT：通知跳过，没有到 $peerAddress 的链路")
            return false
        }
        val attr = synchronized(lock) { attrs.firstOrNull { it.kind == Kind.VALUE && it.type == characteristic } } ?: run {
            log("ATT：通知跳过，服务表里没有特征 $characteristic")
            return false
        }
        val config = synchronized(lock) {
            client.clientConfig[characteristic] ?: attr.char?.clientConfig
        } ?: run {
            log("ATT：通知跳过，${short(characteristic)} 没有 CCCD")
            return false
        }
        val enableNotify = (config[0].toInt() and 0x01) != 0
        val enableIndicate = (config[0].toInt() and 0x02) != 0
        if (!enableNotify && !enableIndicate) {
            log("ATT：通知跳过，对端没有打开 ${short(characteristic)} 的 CCCD（${hex(config)}）")
            return false
        }
        val maxPayload = client.mtu - 1
        if (value.size > maxPayload) {
            log("ATT：通知跳过，${value.size} 字节超过 MTU 单包上限 ${maxPayload}（MTU ${client.mtu}）")
            return false
        }
        val op = if (enableNotify) OP_NOTIFY else OP_INDICATE
        val pdu = ByteWriter(3 + value.size).u8(op).u16(attr.valueHandle).bytes(value).toByteArray()
        send(client.handle, pdu)
        log("ATT：向 ${client.address} 推 ${short(characteristic)} ${value.size} 字节（${if (enableNotify) "通知" else "指示"}）")
        return true
    }

    /** 对端协商到的 MTU（没有链路回 23）。 */
    fun mtuOf(peerAddress: String): Int =
        synchronized(lock) { clients.values.firstOrNull { it.address.equals(peerAddress, true) }?.mtu } ?: MIN_MTU

    fun connectedPeers(): List<String> = synchronized(lock) { clients.values.map { it.address } }

    private fun send(handle: Int, attPdu: ByteArray) {
        sender?.invoke(handle, attPdu)
    }

    // ── ATT 状态机（在 lock 里调用）

    private fun respond(client: Client, pdu: ByteArray): ByteArray? {
        if (pdu.isEmpty()) return null
        val op = pdu[0].toInt() and 0xFF
        return when (op) {
            OP_MTU_REQ -> {
                if (pdu.size < 3) return error(OP_MTU_REQ, 0, AttStatus.INVALID_PDU)
                val requested = u16(pdu, 1)
                client.mtu = minOf(requested, profile.maxMtu).coerceAtLeast(MIN_MTU)
                log("ATT：对端 ${client.address} 要 MTU $requested，回 ${client.mtu}")
                ByteWriter(3).u8(OP_MTU_RSP).u16(client.mtu).toByteArray()
            }

            OP_FIND_INFO_REQ -> findInformation(pdu)
            OP_READ_BY_GROUP_REQ -> readByGroupType(pdu)
            OP_READ_BY_TYPE_REQ -> readByType(client, pdu)
            OP_READ_REQ -> read(client, pdu)
            OP_READ_BLOB_REQ -> readBlob(client, pdu)
            OP_WRITE_REQ -> write(client, pdu, expectReply = true)
            OP_WRITE_CMD -> {
                write(client, pdu, expectReply = false)
                null
            }

            OP_PREPARE_WRITE_REQ -> prepareWrite(client, pdu)
            OP_EXECUTE_WRITE_REQ -> executeWrite(client, pdu)
            OP_VALUE_CONFIRM -> null
            else -> {
                log("ATT：对端 ${client.address} 发来不认识的 opcode 0x${op.toString(16)}，忽略")
                null
            }
        }
    }

    /** Find Information：本表里 16 位与 128 位 UUID 混排，按第一项的宽度统一回一种格式。 */
    private fun findInformation(pdu: ByteArray): ByteArray {
        if (pdu.size < 5) return error(OP_FIND_INFO_REQ, 0, AttStatus.INVALID_HANDLE)
        val start = u16(pdu, 1)
        val end = u16(pdu, 3)
        val found = attrs.filter { it.handle in start..end }
        if (found.isEmpty()) return error(OP_FIND_INFO_REQ, end, AttStatus.ATTRIBUTE_NOT_FOUND)
        val useShort = isUuid16(found.first().type)
        val same = found.filter { isUuid16(it.type) == useShort }
        val uuidLen = if (useShort) 2 else 16
        val out = ByteWriter(2 + same.size * (2 + uuidLen))
        out.u8(OP_FIND_INFO_RSP).u8(if (useShort) 0x01 else 0x02)
        for (a in same) {
            out.u16(a.handle).bytes(uuidBytes(a.type))
        }
        return out.toByteArray()
    }

    /** Read By Group Type（0x2800）：每项 = 起始句柄 + 分组结束句柄 + 服务 UUID（6 或 18 字节）。 */
    private fun readByGroupType(pdu: ByteArray): ByteArray {
        if (pdu.size < 7) return error(OP_READ_BY_GROUP_REQ, 0, AttStatus.INVALID_HANDLE)
        val start = u16(pdu, 1)
        val end = u16(pdu, 3)
        val typeLen = pdu.size - 5
        val type = when (typeLen) {
            2 -> uuid16(u16(pdu, 5))
            16 -> uuidFromBytes(pdu.copyOfRange(5, 21))
            else -> return error(OP_READ_BY_GROUP_REQ, end, AttStatus.INVALID_PDU)
        }
        if (type != uuid16(0x2800)) return error(OP_READ_BY_GROUP_REQ, end, AttStatus.UNSUPPORTED_GROUP_TYPE)
        val services = attrs.filter { it.kind == Kind.SERVICE && it.handle in start..end }
        if (services.isEmpty()) return error(OP_READ_BY_GROUP_REQ, end, AttStatus.ATTRIBUTE_NOT_FOUND)
        val useShort = isUuid16(services.first().service!!.uuid)
        val same = services.filter { isUuid16(it.service!!.uuid) == useShort }
        val uuidLen = if (useShort) 2 else 16
        val out = ByteWriter(2 + same.size * (4 + uuidLen))
        out.u8(OP_READ_BY_GROUP_RSP).u8(4 + uuidLen)
        for (s in same) {
            out.u16(s.handle).u16(s.serviceEnd).bytes(uuidBytes(s.service!!.uuid))
        }
        return out.toByteArray()
    }

    private fun readByType(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 7) return error(OP_READ_BY_TYPE_REQ, 0, AttStatus.INVALID_HANDLE)
        val start = u16(pdu, 1)
        val end = u16(pdu, 3)
        val typeLen = pdu.size - 5
        val type = when (typeLen) {
            2 -> uuid16(u16(pdu, 5))
            16 -> uuidFromBytes(pdu.copyOfRange(5, 21))
            else -> return error(OP_READ_BY_TYPE_REQ, end, AttStatus.INVALID_PDU)
        }
        val inRange = attrs.filter { it.handle in start..end }
        if (type == CHAR_DECL_TYPE) {
            val decls = inRange.filter { it.kind == Kind.CHAR_DECL }
            if (decls.isEmpty()) return error(OP_READ_BY_TYPE_REQ, end, AttStatus.ATTRIBUTE_NOT_FOUND)
            val useShort = isUuid16(decls.first().char!!.uuid)
            val same = decls.filter { isUuid16(it.char!!.uuid) == useShort }
            val uuidLen = if (useShort) 2 else 16
            val out = ByteWriter(2 + same.size * (5 + uuidLen))
            out.u8(OP_READ_BY_TYPE_RSP).u8(5 + uuidLen)
            for (d in same) {
                out.u16(d.handle).u8(d.char!!.properties).u16(d.valueHandle).bytes(uuidBytes(d.char!!.uuid))
            }
            return out.toByteArray()
        }
        // 按类型读值（客户端想一次拿某个特征/描述符的值）
        val matches = inRange.filter { it.kind == Kind.VALUE && it.type == type || it.kind == Kind.CCCD && it.type == type }
        val values = ArrayList<Pair<Attr, ByteArray>>()
        for (a in matches) {
            val value = readValue(client, a, 0) ?: continue
            values += a to value
        }
        if (values.isEmpty()) return error(OP_READ_BY_TYPE_REQ, end, AttStatus.ATTRIBUTE_NOT_FOUND)
        val itemLen = 2 + values.first().second.size
        if (values.any { 2 + it.second.size != itemLen }) {
            return error(OP_READ_BY_TYPE_REQ, end, AttStatus.ATTRIBUTE_NOT_FOUND)
        }
        val out = ByteWriter(2 + values.size * itemLen)
        out.u8(OP_READ_BY_TYPE_RSP).u8(itemLen)
        for ((a, value) in values) {
            out.u16(a.handle).bytes(value)
        }
        return out.toByteArray()
    }

    /** 读单个属性值；不可读返回 null（调用方转成错误响应）。 */
    private fun readValue(client: Client, a: Attr, offset: Int): ByteArray? {
        val name = a.nameBytes
        if (name != null) {
            if (offset > name.size) return null
            return name.copyOfRange(offset, name.size)
        }
        return when (a.kind) {
            Kind.VALUE -> {
                val reply = profile.onRead(client.address.uppercase(), a.type, offset)
                if (reply.status != AttStatus.SUCCESS) null else reply.value ?: ByteArray(0)
            }

            Kind.CCCD -> {
                val current = client.clientConfig[a.char!!.uuid] ?: a.char.clientConfig
                if (current == null) null else if (offset > current.size) null else current.copyOfRange(offset, current.size)
            }

            Kind.CHAR_DECL, Kind.SERVICE -> null
        }
    }

    private fun read(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 3) return error(OP_READ_REQ, 0, AttStatus.INVALID_HANDLE)
        val handle = u16(pdu, 1)
        val attr = byHandle(handle) ?: return error(OP_READ_REQ, handle, AttStatus.INVALID_HANDLE)
        val value = when (attr.kind) {
            Kind.VALUE, Kind.CCCD -> readValue(client, attr, 0) ?: return error(OP_READ_REQ, handle, AttStatus.READ_NOT_PERMITTED)
            Kind.CHAR_DECL -> ByteWriter(5).u8(attr.char!!.properties).u16(attr.valueHandle).u16or128(attr.char!!.uuid).toByteArray()
            Kind.SERVICE -> uuidBytes(attr.service!!.uuid)
        }
        return ByteWriter(1 + value.size).u8(OP_READ_RSP).bytes(value).toByteArray()
    }

    private fun readBlob(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 5) return error(OP_READ_BLOB_REQ, 0, AttStatus.INVALID_HANDLE)
        val handle = u16(pdu, 1)
        val offset = u16(pdu, 3)
        val attr = byHandle(handle) ?: return error(OP_READ_BLOB_REQ, handle, AttStatus.INVALID_HANDLE)
        if (attr.kind != Kind.VALUE && attr.kind != Kind.CCCD) {
            return error(OP_READ_BLOB_REQ, handle, AttStatus.READ_NOT_PERMITTED)
        }
        val full = if (attr.nameBytes != null) attr.nameBytes else {
            val reply = profile.onRead(client.address.uppercase(), attr.type, offset)
            if (reply.status != AttStatus.SUCCESS) return error(OP_READ_BLOB_REQ, handle, reply.status)
            reply.value ?: ByteArray(0)
        }
        if (offset > full.size) return error(OP_READ_BLOB_REQ, handle, AttStatus.INVALID_OFFSET)
        return ByteWriter(1 + (full.size - offset)).u8(OP_READ_BLOB_RSP).bytes(full.copyOfRange(offset, full.size)).toByteArray()
    }

    private fun write(client: Client, pdu: ByteArray, expectReply: Boolean): ByteArray? {
        if (pdu.size < 3) return if (expectReply) error(OP_WRITE_REQ, 0, AttStatus.INVALID_HANDLE) else null
        val handle = u16(pdu, 1)
        val value = pdu.copyOfRange(3, pdu.size)
        val attr = byHandle(handle) ?: return if (expectReply) error(OP_WRITE_REQ, handle, AttStatus.INVALID_HANDLE) else null
        val status: Int = when (attr.kind) {
            Kind.VALUE -> {
                val reply = profile.onWrite(client.address.uppercase(), attr.type, prepared = false, offset = 0, value = value)
                if (reply.status == AttStatus.SUCCESS) {
                    log("ATT：对端 ${client.address} 写 ${short(attr.type)} ${value.size} 字节")
                }
                reply.status
            }

            Kind.CCCD -> {
                if (value.size != 2) {
                    AttStatus.INVALID_ATTRIBUTE_LENGTH
                } else {
                    client.clientConfig[attr.char!!.uuid] = value.copyOf()
                    val notifications = (value[0].toInt() and 0x01) != 0
                    val indications = (value[0].toInt() and 0x02) != 0
                    log("ATT：对端 ${client.address} 设 ${short(attr.char!!.uuid)} 的 CCCD ${hex(value)}（通知=$notifications 指示=$indications）")
                    profile.onClientConfigWrite(client.address.uppercase(), attr.char!!.uuid, notifications, indications)
                    AttStatus.SUCCESS
                }
            }

            Kind.CHAR_DECL, Kind.SERVICE -> AttStatus.WRITE_NOT_PERMITTED
        }
        if (status != AttStatus.SUCCESS) {
            return if (expectReply) error(OP_WRITE_REQ, handle, status) else null
        }
        return if (expectReply) ByteWriter(1).u8(OP_WRITE_RSP).toByteArray() else null
    }

    private fun prepareWrite(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 5) return error(OP_PREPARE_WRITE_REQ, 0, AttStatus.INVALID_HANDLE)
        val handle = u16(pdu, 1)
        val offset = u16(pdu, 3)
        val value = pdu.copyOfRange(5, pdu.size)
        val attr = byHandle(handle) ?: return error(OP_PREPARE_WRITE_REQ, handle, AttStatus.INVALID_HANDLE)
        if (attr.kind != Kind.VALUE) return error(OP_PREPARE_WRITE_REQ, handle, AttStatus.WRITE_NOT_PERMITTED)
        val reply = profile.onWrite(client.address.uppercase(), attr.type, prepared = true, offset = offset, value = value)
        if (reply.status != AttStatus.SUCCESS) return error(OP_PREPARE_WRITE_REQ, handle, reply.status)
        return ByteWriter(5).u8(OP_PREPARE_WRITE_RSP).u16(handle).u16(offset).toByteArray()
    }

    private fun executeWrite(client: Client, pdu: ByteArray): ByteArray {
        if (pdu.size < 2) return error(OP_EXECUTE_WRITE_REQ, 0, AttStatus.INVALID_HANDLE)
        val execute = (pdu[1].toInt() and 0xFF) == 0x01
        profile.onExecuteWrite(client.address.uppercase(), execute)
        return ByteWriter(1).u8(OP_EXECUTE_WRITE_RSP).toByteArray()
    }

    private fun byHandle(handle: Int): Attr? = attrs.firstOrNull { it.handle == handle }

    private fun error(requestOpcode: Int, handle: Int, code: Int): ByteArray =
        ByteWriter(5).u8(OP_ERROR).u8(requestOpcode).u16(handle).u8(code).toByteArray()

    private class ByteWriter(size: Int) {
        private val out = java.io.ByteArrayOutputStream(size)

        fun u8(v: Int): ByteWriter {
            out.write(v and 0xFF)
            return this
        }

        fun u16(v: Int): ByteWriter {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            return this
        }

        /** 特征声明里按 UUID 宽度写 2 或 16 字节（小端）。 */
        fun u16or128(uuid: UUID): ByteWriter = bytes(uuidBytes(uuid))

        fun bytes(data: ByteArray): ByteWriter {
            out.write(data, 0, data.size)
            return this
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    companion object {
        private const val ATT_CHANNEL = 4
        private const val MIN_MTU = 23

        const val PROPERTY_READ = 0x02
        const val PROPERTY_WRITE_NO_RESPONSE = 0x04
        const val PROPERTY_WRITE = 0x08
        const val PROPERTY_NOTIFY = 0x10
        const val PROPERTY_INDICATE = 0x20

        private const val OP_ERROR = 0x01
        private const val OP_MTU_REQ = 0x02
        private const val OP_MTU_RSP = 0x03
        private const val OP_FIND_INFO_REQ = 0x04
        private const val OP_FIND_INFO_RSP = 0x05
        private const val OP_READ_BY_TYPE_REQ = 0x08
        private const val OP_READ_BY_TYPE_RSP = 0x09
        private const val OP_READ_REQ = 0x0A
        private const val OP_READ_RSP = 0x0B
        private const val OP_READ_BLOB_REQ = 0x0C
        private const val OP_READ_BLOB_RSP = 0x0D
        private const val OP_READ_BY_GROUP_REQ = 0x10
        private const val OP_READ_BY_GROUP_RSP = 0x11
        private const val OP_WRITE_REQ = 0x12
        private const val OP_WRITE_RSP = 0x13
        private const val OP_PREPARE_WRITE_REQ = 0x16
        private const val OP_PREPARE_WRITE_RSP = 0x17
        private const val OP_EXECUTE_WRITE_REQ = 0x18
        private const val OP_EXECUTE_WRITE_RSP = 0x19
        private const val OP_NOTIFY = 0x1B
        private const val OP_INDICATE = 0x1D
        private const val OP_VALUE_CONFIRM = 0x1E
        private const val OP_WRITE_CMD = 0x52

        private val BASE: UUID = UUID.fromString("00000000-0000-1000-8000-00805F9B34FB")
        private val CHAR_DECL_TYPE: UUID = uuid16(0x2803)
        private val CLIENT_CONFIG_TYPE: UUID = uuid16(0x2902)

        fun uuid16(value: Int): UUID {
            require(value in 0..0xFFFF) { "16 位 UUID 越界: $value" }
            return UUID(BASE.mostSignificantBits or (value.toLong() shl 32), BASE.leastSignificantBits)
        }

        fun isUuid16(uuid: UUID): Boolean =
            uuid.mostSignificantBits ushr 32 in 0..0xFFFF && uuid.leastSignificantBits == BASE.leastSignificantBits

        /** 空口上的 UUID 字节：16 位 2 字节小端，128 位 16 字节小端。 */
        fun uuidBytes(uuid: UUID): ByteArray {
            if (isUuid16(uuid)) {
                val v = (uuid.mostSignificantBits ushr 32).toInt() and 0xFFFF
                return byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
            }
            val out = ByteArray(16)
            var msb = uuid.mostSignificantBits
            var lsb = uuid.leastSignificantBits
            for (i in 0..7) {
                out[i] = (lsb and 0xFF).toByte()
                lsb = lsb ushr 8
            }
            for (i in 8..15) {
                out[i] = (msb and 0xFF).toByte()
                msb = msb ushr 8
            }
            return out
        }

        fun uuidFromBytes(data: ByteArray): UUID {
            require(data.size == 16) { "128 位 UUID 要 16 字节，实际 ${data.size}" }
            var lsb = 0L
            var msb = 0L
            for (i in 7 downTo 0) {
                lsb = (lsb shl 8) or (data[i].toLong() and 0xFF)
            }
            for (i in 15 downTo 8) {
                msb = (msb shl 8) or (data[i].toLong() and 0xFF)
            }
            return UUID(msb, lsb)
        }

        fun short(uuid: UUID): String {
            if (isUuid16(uuid)) {
                return String.format(java.util.Locale.ROOT, "%04X", (uuid.mostSignificantBits ushr 32).toInt() and 0xFFFF)
            }
            return uuid.toString()
        }

        fun hex(data: ByteArray): String = data.joinToString(" ") { String.format(java.util.Locale.ROOT, "%02X", it) }

        private fun u16(data: ByteArray, offset: Int): Int =
            (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
    }
}
