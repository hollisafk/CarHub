package com.lynkco.carlink.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import org.json.JSONObject
import java.security.SecureRandom
import java.util.UUID

/**
 * Pure Kotlin ICCOA BLE Discovery & GATT Server:
 * - Advertises ICCOA service UUID 0000FCFB with car info payload on 00000001
 * - Exposes UnionShare GATT service 2abcc850-9935-4f8a-ba84-123456789100
 *   - Client Info char:            2abcc850-9935-4f8a-ba84-123456789101 (Write)
 *   - Server Connection Info char: 2abcc850-9935-4f8a-ba84-123456789102 (Read / Notify)
 * - Includes 30-second stop+start advertise watchdog so dismissed phone popups return automatically.
 */
class BleDiscoveryServer(
    private val context: Context,
    private val onLog: (String) -> Unit,
    private val onPinGenerated: (String) -> Unit,
    private val onPhoneBleConnected: (String) -> Unit,
    private val wifiInfoProvider: (phoneManufacturer: String) -> JSONObject,
    private val carNameProvider: () -> String = { "Lynk&Co 820A" },
    private val protocolCompat10Provider: () -> Boolean = { false },
) : BleDiscovery {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val random = SecureRandom()

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var serialByte: Int = 1

    @Volatile
    override var currentPin: String = generatePin()
        private set

    @Volatile
    override var lastReconnectZeroPin: Boolean = false
        private set

    @Volatile
    override var lastPhoneManufacturer: String = ""
        private set

    @Volatile
    override var lastPhoneModel: String = ""
        private set

    override val effectiveAuthPin: String
        get() = if (lastReconnectZeroPin) "000000" else currentPin

    @Volatile
    private var active = false

    @Volatile
    private var pausedForSession = false
    @Volatile
    private var isAdvertising = false
    @Volatile
    private var lastAdvertiseStartAt = 0L

    /** 广播 carId 的缓存（算一次就固定，避免每次重启广播都去读系统设置）。 */
    @Volatile
    private var cachedCarId: ByteArray? = null

    /** 广播是否已经在跑（给上层做「别重复重启」判断，重复 start 只会拿到 code=3 ALREADY_STARTED）。 */
    override val advertisingRunning: Boolean
        get() = isAdvertising

    /** 系统蓝牙这条路没有「起不来就退回」的语义，永远不回调。 */
    override var onUnavailable: ((String) -> Unit)? = null

    /**
     * 广播启动是异步的：刚 start 完 [isAdvertising] 还是 false，这时如果上层又踢一次
     * restartAdvertise，就会撞出 code=3 ALREADY_STARTED。加个短窗口把重复调用吞掉。
     */
    private fun advertiseStartPending(): Boolean =
        !isAdvertising && SystemClock.elapsedRealtime() - lastAdvertiseStartAt < 2000L
    @Volatile
    private var lastAdvertiseError = -1
    @Volatile
    private var lastGattError = ""
    private val cccdEnabled = java.util.Collections.synchronizedSet(HashSet<String>())

    private val watchdog = Runnable {
        if (!active || pausedForSession) return@Runnable
        onLog("BLE Watchdog: 60s stop+start refresh (new serial=${(serialByte + 1) and 0xFF}, keeping PIN)")
        // Keep currentPin stable during background refresh so user typing PIN on phone isn't invalidated
        restartAdvertise(regeneratePin = false)
    }

    private var btReceiverRegistered = false
    private val btStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: android.content.Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (st == BluetoothAdapter.STATE_TURNING_OFF || st == BluetoothAdapter.STATE_OFF) {
                onLog("Bluetooth state=$st -> stopping BLE advertising & closing GATT server")
                stopAdvertiseInternal()
                closeGattServer("bluetooth off")
                return
            }
            if (st == BluetoothAdapter.STATE_ON && active && !pausedForSession) {
                onLog("Bluetooth turned ON -> recovering BLE GATT server & advertising")
                // The old BluetoothGattServer handle belongs to the previous Bluetooth process.
                // Always drop it and open a fresh GATT server against the new stack instance.
                closeGattServer("bluetooth on recovery")
                setupGattServer()
                restartAdvertise(regeneratePin = false)
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
            lastAdvertiseError = -1
            onLog("BLE Advertise started (UUID=0000FCFB, pin=$currentPin)")
        }

        override fun onStartFailure(errorCode: Int) {
            // code=3 ALREADY_STARTED 说明之前那次其实已经起来了，别把状态翻成未广播。
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                isAdvertising = true
                lastAdvertiseError = -1
                onLog("BLE Advertise already started (code=3)")
                return
            }
            isAdvertising = false
            lastAdvertiseError = errorCode
            onLog("BLE Advertise failed code=$errorCode")
        }
    }

    @SuppressLint("MissingPermission")
    override fun start() {
        active = true
        pausedForSession = false
        currentPin = generatePin()
        onLog("BLE start: active=true pin=$currentPin nearby=${nearbyPermissionState()}")
        prewarmCarId()
        onPinGenerated(currentPin)
        if (!btReceiverRegistered) {
            try {
                context.applicationContext.registerReceiver(
                    btStateReceiver,
                    android.content.IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                )
                btReceiverRegistered = true
            } catch (_: Throwable) {
            }
        }
        setupGattServer()
        startAdvertiseInternal()
        scheduleWatchdog()
        mainHandler.postDelayed({
            if (active && !pausedForSession && !isAdvertising) {
                onLog("BLE not advertising after start -> retry (adapter=${safeAdapterDesc()})")
                setupGattServer()
                startAdvertiseInternal()
            }
        }, 1200L)
    }

    override fun pauseForActiveSession() {
        pausedForSession = true
        mainHandler.removeCallbacks(watchdog)
        stopAdvertiseInternal()
        onLog("BLE paused for active session (advertising stopped, GATT server kept)")
    }

    override fun resumeAfterSession() {
        pausedForSession = false
        onLog("BLE resume after session: active=$active")
        if (active) {
            restartAdvertise(regeneratePin = true)
        }
    }

    override fun restartAdvertise(regeneratePin: Boolean) {
        if (advertiseStartPending()) {
            onLog("BLE restartAdvertise skipped: previous start still in flight")
            return
        }
        if (regeneratePin) {
            currentPin = generatePin()
            onPinGenerated(currentPin)
        }
        onLog("BLE restartAdvertise: regeneratePin=$regeneratePin pin=$currentPin active=$active paused=$pausedForSession")
        serialByte = (serialByte + 1) and 0xFF
        stopAdvertiseInternal()
        mainHandler.postDelayed({
            if (active && !pausedForSession) {
                setupGattServer()
                startAdvertiseInternal()
                scheduleWatchdog()
            }
        }, 250L)
    }

    @SuppressLint("MissingPermission")
    override fun stop() {
        active = false
        onLog("BLE stop")
        mainHandler.removeCallbacks(watchdog)
        stopAdvertiseInternal()
        if (btReceiverRegistered) {
            try {
                context.applicationContext.unregisterReceiver(btStateReceiver)
            } catch (_: Throwable) {
            }
            btReceiverRegistered = false
        }
        closeGattServer("stop")
    }

    @SuppressLint("MissingPermission")
    private fun setupGattServer() {
        if (gattServer != null) {
            onLog("BLE GATT already registered (server=${gattServer != null})")
            return
        }
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (bm == null) {
            lastGattError = "BluetoothManager unavailable"
            onLog("BLE GATT init failed: BluetoothManager unavailable")
            return
        }
        val adapter = try {
            bm.adapter
        } catch (t: Throwable) {
            lastGattError = "adapter access ${t.javaClass.simpleName}: ${t.message}"
            onLog("BLE GATT init failed: adapter access ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        if (adapter == null) {
            lastGattError = "BluetoothAdapter null"
            onLog("BLE GATT init failed: BluetoothAdapter null")
            return
        }
        val enabled = try {
            adapter.isEnabled
        } catch (t: Throwable) {
            lastGattError = "isEnabled ${t.javaClass.simpleName}: ${t.message}"
            onLog("BLE GATT init failed: adapter.isEnabled ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        if (!enabled) {
            lastGattError = "BluetoothAdapter disabled"
            onLog("BluetoothAdapter disabled (state=${try { adapter.state } catch (t: Throwable) { -1 }}); BLE GATT server in standby")
            return
        }
        try {
            val server = bm.openGattServer(context, gattCallback)
            if (server == null) {
                lastGattError = "openGattServer returned null"
                onLog("BLE GATT init failed: openGattServer returned null")
                return
            }
            val service = BluetoothGattService(SHARE_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)

            val clientInfoChar = BluetoothGattCharacteristic(
                CLIENT_INFO_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            val serverConnChar = BluetoothGattCharacteristic(
                SERVER_CONN_INFO_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                    BluetoothGattCharacteristic.PROPERTY_INDICATE,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            serverConnChar.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                )
            )
            service.addCharacteristic(clientInfoChar)
            service.addCharacteristic(serverConnChar)
            val added = server.addService(service)
            gattServer = server
            lastGattError = if (added) "" else "addService returned false"
            onLog("BLE GATT UnionShare service registered (addService=$added)")
        } catch (t: Throwable) {
            lastGattError = "${t.javaClass.simpleName}: ${t.message}"
            onLog("BLE GATT init skipped: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGattServer(reason: String) {
        val old = gattServer ?: return
        gattServer = null
        synchronized(writeCache) { writeCache.clear() }
        cccdEnabled.clear()
        try {
            old.close()
            onLog("BLE GATT server closed ($reason)")
        } catch (t: Throwable) {
            onLog("BLE GATT close failed ($reason): ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertiseInternal() {
        // 已经有一路广播在跑就直接复用；重复 start 会撞 ADVERTISE_FAILED_TOO_MANY_ADVERTISERS(2)
        // 并让控制器里的广播实例越积越多，手机端反而扫不到车机。
        if (isAdvertising && !advertiseStartPending()) {
            onLog("BLE Advertise skip: already advertising (pin=$currentPin)")
            return
        }
        val bm = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = try { bm?.adapter } catch (t: Throwable) {
            onLog("BLE advertiser adapter access failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (adapter == null) {
            onLog("BLE advertiser unavailable: adapter null")
            return
        }
        val adv = try {
            adapter.bluetoothLeAdvertiser
        } catch (t: Throwable) {
            onLog("BLE advertiser access failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        if (adv == null) {
            onLog("BluetoothLeAdvertiser unavailable (enabled=${try { adapter.isEnabled } catch (t: Throwable) { false }}, state=${try { adapter.state } catch (t: Throwable) { -1 }}, pin=$currentPin)")
            return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .build()

        // Exact ICCOA 16-byte 00000001 Service Data layout:
        // - Default (compat=false): ver=2.0 [0x02,0x00] (vivo ICCOA 2.0/3.0 dual-stream, untouched)
        // - Xiaomi/OPPO compat (compat=true): ver=1.5 [0x01,0x05] (ICCOA 1.5 with SoftAP support)
        val compat15 = protocolCompat10Provider()
        val verMajor: Byte = if (compat15) 0x01 else 0x02
        val verMinor: Byte = if (compat15) 0x05 else 0x00
        val macBytes = carIdBytes()
        val servicePayload = byteArrayOf(
            verMajor, verMinor,                 // 2.0 (vivo dual-stream default) or 1.5 (Xiaomi/OPPO compat)
            serialByte.toByte(),                // serial number (1B)
            macBytes[0], macBytes[1], macBytes[2], macBytes[3], macBytes[4], macBytes[5], // carId (6B)
            0x00, 0x01, 0x00, 0x01,             // modelId: vendor_id 0001 + product_id 0001 (4B)
            0x00, 0x00,                         // vendorData (2B)
            (-75).toByte(),                     // rssiThreshold (1B)
        )
        onLog("BLE Advertise ver=${if (compat15) "1.5" else "2.0"} carId=${macBytes.joinToString(":") { "%02X".format(it) }}")
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(ADV_SERVICE_UUID))
            .addServiceData(ParcelUuid(ADV_CAR_INFO_1_UUID), servicePayload)
            .build()

        // 00000002 ScanResponse: 16B for vivo 2.0 (untouched), 17B (16B + 0x00) for ICCOA 1.5 compat
        val nameRaw = carNameProvider().toByteArray(Charsets.UTF_8)
        val scanNameBytes = ByteArray(if (compat15) 17 else 16)
        System.arraycopy(nameRaw, 0, scanNameBytes, 0, minOf(nameRaw.size, 16))
        val scanResponse = AdvertiseData.Builder()
            .addServiceData(ParcelUuid(ADV_CAR_INFO_2_UUID), scanNameBytes)
            .build()
        try {
            lastAdvertiseStartAt = SystemClock.elapsedRealtime()
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (t: Throwable) {
            onLog("startAdvertising exception: ${t.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopAdvertiseInternal() {
        try {
            advertiser?.stopAdvertising(advertiseCallback)
        } catch (t: Throwable) {
            onLog("BLE stopAdvertising exception: ${t.message}")
        }
        isAdvertising = false
    }

    private fun scheduleWatchdog() {
        mainHandler.removeCallbacks(watchdog)
        mainHandler.postDelayed(watchdog, WATCHDOG_MS)
    }

    private val writeCache = HashMap<String, java.io.ByteArrayOutputStream>()

    private val gattCallback = object : BluetoothGattServerCallback() {
        @SuppressLint("MissingPermission")
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            onLog("BLE GATT onServiceAdded status=$status uuid=${service.uuid}")
        }

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            onLog("BLE GATT state change: dev=${device.address} status=$status newState=$newState")
            if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED && active && !pausedForSession) {
                // Defer 60s BLE advertise refresh while a phone is actively handshaking/typing PIN
                // so the controller does not rotate its BLE RPA address mid-pairing.
                scheduleWatchdog()
            } else if (newState == android.bluetooth.BluetoothProfile.STATE_DISCONNECTED) {
                synchronized(writeCache) { writeCache.remove(device.address) }
                cccdEnabled.remove(device.address)
            }
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            val enable = value != null && value.isNotEmpty() && (value[0].toInt() and 1) != 0
            if (enable) cccdEnabled.add(device.address) else cccdEnabled.remove(device.address)
            onLog("BLE GATT CCCD write from ${device.address}: uuid=${descriptor.uuid} enable=$enable value=${value?.joinToString("") { "%02x".format(it) }}")
            if (responseNeeded) {
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                onLog("BLE CCCD sendResponse ok=$ok")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            onLog("BLE GATT MTU changed: dev=${device.address} mtu=$mtu")
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            onLog("BLE GATT read: dev=${device.address} uuid=${characteristic.uuid} offset=$offset")
            if (characteristic.uuid == SERVER_CONN_INFO_CHAR_UUID) {
                val payload = buildServerConnectionPayload()
                val slice = if (offset < payload.size) payload.copyOfRange(offset, payload.size) else ByteArray(0)
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
                onLog("BLE read ServerConnectionInfo offset=$offset slice=${slice.size}B/${payload.size}B sendResponse=$ok")
            } else {
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, ByteArray(0))
                onLog("BLE read unknown char sendResponse=$ok")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            onLog("BLE GATT write: dev=${device.address} uuid=${characteristic.uuid} prepared=$preparedWrite responseNeeded=$responseNeeded offset=$offset len=${value?.size ?: 0}")
            if (responseNeeded) {
                val ok = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                onLog("BLE write sendResponse ok=$ok")
            }
            if (characteristic.uuid == CLIENT_INFO_CHAR_UUID && value != null) {
                if (preparedWrite) {
                    val total = synchronized(writeCache) {
                        val buf = writeCache.getOrPut(device.address) { java.io.ByteArrayOutputStream() }
                        if (offset == 0) buf.reset()
                        buf.write(value)
                        buf.size()
                    }
                    onLog("BLE ClientInfo chunk (+${value.size}B, offset=$offset, total=${total}B) from ${device.address}")
                } else {
                    handleCompleteClientInfo(device, value)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onExecuteWrite(device: BluetoothDevice, requestId: Int, execute: Boolean) {
            gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
            val full = synchronized(writeCache) { writeCache.remove(device.address)?.toByteArray() }
            if (execute && full != null) {
                handleCompleteClientInfo(device, full)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleCompleteClientInfo(device: BluetoothDevice, data: ByteArray) {
        val text = data.toString(Charsets.UTF_8)
        lastReconnectZeroPin = text.contains("\"pinCodeOrAuthentication\":\"000000\"")
        try {
            val j = JSONObject(text)
            lastPhoneManufacturer = j.optString("manufactures").ifBlank { j.optString("manufacturer") }
            lastPhoneModel = j.optString("model").ifBlank { j.optString("name") }
        } catch (t: Throwable) {
            onLog("BLE ClientInfo JSON parse failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        onLog("BLE ClientInfo complete (${data.size}B, mfg=$lastPhoneManufacturer, model=$lastPhoneModel, reconnectZero=$lastReconnectZeroPin, effectivePin=$effectiveAuthPin) from ${device.address}: ${text.take(512)}")
        if (active && !pausedForSession) {
            scheduleWatchdog()
        }
        onPhoneBleConnected(device.address)

        // Push ServerConnectionInfo back to phone via GATT notification/indication
        val server = gattServer
        if (server == null) {
            onLog("BLE notify skipped: gattServer is null")
            return
        }
        val char = server.getService(SHARE_SERVICE_UUID)?.getCharacteristic(SERVER_CONN_INFO_CHAR_UUID)
        if (char == null) {
            onLog("BLE notify skipped: ServerConnectionInfo characteristic missing")
            return
        }
        val payload = buildServerConnectionPayload()
        char.value = payload
        val ok = server.notifyCharacteristicChanged(device, char, true)
        val cccd = device.address in cccdEnabled
        onLog("BLE pushed ServerConnectionInfo (${payload.size}B, ok=$ok, cccdEnabled=$cccd, props=0x${Integer.toHexString(char.properties)}) -> ${device.address}")
    }

    override fun diagnosticSnapshot(): String = buildString {
        val adapter = systemBluetoothAdapter()
        appendLine("active=$active pausedForSession=$pausedForSession isAdvertising=$isAdvertising")
        appendLine("nearbyPermissions=${nearbyPermissionState()}")
        appendLine("gattRegistered=${gattServer != null} lastGattError='$lastGattError'")
        appendLine("adapter=${if (adapter == null) "null" else "enabled=${adapter.isEnabled} state=${adapter.state} name=${adapter.name}"}")
        appendLine("advertiserAvailable=${try { adapter?.bluetoothLeAdvertiser != null } catch (_: Throwable) { false }} lastAdvertiseError=$lastAdvertiseError")
        appendLine("serialByte=$serialByte currentPin=$currentPin effectivePin=$effectiveAuthPin reconnectZeroPin=$lastReconnectZeroPin")
        appendLine("lastPhoneManufacturer=$lastPhoneManufacturer lastPhoneModel=$lastPhoneModel")
        appendLine("cccdEnabled=$cccdEnabled pendingWriteChunks=${synchronized(writeCache) { writeCache.keys.toList() }}")
    }

    private fun nearbyPermissionState(): String {
        if (android.os.Build.VERSION.SDK_INT < 31) return "granted(<31 装即授予)"
        fun ok(p: String) = context.checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return "scan=${ok(android.Manifest.permission.BLUETOOTH_SCAN)} " +
            "connect=${ok(android.Manifest.permission.BLUETOOTH_CONNECT)} " +
            "advertise=${ok(android.Manifest.permission.BLUETOOTH_ADVERTISE)}"
    }

    /**
     * 取系统蓝牙适配器。Android 4.1/4.2（API 16/17）没有 [BluetoothManager] 这个类，
     * 只能用老的 [BluetoothAdapter.getDefaultAdapter]，否则会 NoClassDefFoundError。
     */
    @Suppress("DEPRECATION")
    private fun systemBluetoothAdapter(): BluetoothAdapter? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } else {
            BluetoothAdapter.getDefaultAdapter()
        }
    } catch (_: Throwable) {
        null
    }

    private fun safeAdapterDesc(): String {
        return try {
            val a = systemBluetoothAdapter()
            if (a == null) "null" else "enabled=${a.isEnabled} state=${a.state} name=${a.name}"
        } catch (t: Throwable) {
            "err:${t.javaClass.simpleName}:${t.message}"
        }
    }

    private fun buildServerConnectionPayload(): ByteArray {
        val json = wifiInfoProvider(lastPhoneManufacturer)
        onLog("ServerConnectionInfo JSON: $json")
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * 广播里的 carId（手机端用它认车）。
     *
     * 只允许用"不碰 WiFi 服务 binder"的便宜来源，且在广播路径上算一次就缓存：
     * 1. `Settings.Secure["bluetooth_address"]`（有值才用；5.1 上常被厂商写成全 0）
     * 2. `/sys/class/net/wlan0/address`（普通文件读，5.1 上能拿到真 MAC）
     * 3. 固定兜底
     *
     * 绝不能在广播路径上同步调 `WifiManager.getConnectionInfo()`：5.1 的 WifiService
     * 正在重启/P2P 建组时这个调用会长时间不返回，把广播线程卡死，手机端就既扫不到也不弹窗。
     * WiFi MAC 只在后台预热线程里读，读到后给下一次广播（60s watchdog 重启时）用。
     */
    private fun carIdBytes(): ByteArray {
        cachedCarId?.let { return it }
        parseMacBytes(readSecureBluetoothAddress())?.let { return cacheCarId(it, "bluetooth_address") }
        parseMacBytes(readSysfsWlanMac())?.let { return cacheCarId(it, "sysfs wlan0") }
        return DEFAULT_CAR_ID
    }

    private fun cacheCarId(bytes: ByteArray, source: String): ByteArray {
        cachedCarId = bytes
        onLog("BLE carId=$source -> ${bytes.joinToString(":") { "%02X".format(it) }}")
        return bytes
    }

    /** 后台预热：只在这里碰 WifiManager，算出来留给之后的广播用。 */
    private fun prewarmCarId() {
        if (cachedCarId != null) return
        Thread({
            try {
                val mac = parseMacBytes(readWifiMacAddress()) ?: return@Thread
                if (cachedCarId == null) cacheCarId(mac, "wifi connectionInfo")
            } catch (_: Throwable) {
                // 预热失败无所谓，advertise 会继续用便宜来源/兜底值
            }
        }, "carlink-carid-prewarm").apply { isDaemon = true }.start()
    }

    private fun readSecureBluetoothAddress(): String? = try {
        android.provider.Settings.Secure.getString(context.contentResolver, "bluetooth_address")
    } catch (_: Throwable) {
        null
    }

    private fun readSysfsWlanMac(): String? = try {
        java.io.File("/sys/class/net/wlan0/address").readText().trim()
    } catch (_: Throwable) {
        null
    }

    @Suppress("DEPRECATION")
    private fun readWifiMacAddress(): String? = try {
        val wifi = context.applicationContext
            .getSystemService(Context.WIFI_SERVICE) as? WifiManager
        wifi?.connectionInfo?.macAddress
    } catch (_: Throwable) {
        null
    }

    /** 只接受看着像真的 MAC：6 段十六进制、不全 0、不是占位 02:00:00:00:00:00。 */
    private fun parseMacBytes(value: String?): ByteArray? {
        val parts = value?.trim()?.split(":") ?: return null
        if (parts.size != 6) return null
        val bytes = ByteArray(6)
        for (i in 0 until 6) {
            val octet = parts[i].toIntOrNull(16) ?: return null
            if (octet !in 0..0xFF) return null
            bytes[i] = octet.toByte()
        }
        if (bytes.all { it == 0.toByte() }) return null
        if (bytes.contentEquals(byteArrayOf(0x02, 0, 0, 0, 0, 0))) return null
        return bytes
    }

    private fun generatePin(): String = "%06d".format(random.nextInt(1_000_000))

    companion object {
        private const val WATCHDOG_MS = 60_000L
        private const val ADVERTISE_FAILED_ALREADY_STARTED = 3

        /** carId 兜底值（读不到任何真 MAC 时用，和改造前一致，保证不改变老行为）。 */
        private val DEFAULT_CAR_ID = byteArrayOf(0x02, 0x00, 0x00, 0x82.toByte(), 0x0A, 0x01)
        val ADV_SERVICE_UUID: UUID = UUID.fromString("0000FCFB-0000-1000-8000-00805F9B34FB")
        val ADV_CAR_INFO_1_UUID: UUID = UUID.fromString("00000001-0000-1000-8000-00805F9B34FB")
        val ADV_CAR_INFO_2_UUID: UUID = UUID.fromString("00000002-0000-1000-8000-00805F9B34FB")
        val SHARE_SERVICE_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789100")
        val CLIENT_INFO_CHAR_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789101")
        val SERVER_CONN_INFO_CHAR_UUID: UUID = UUID.fromString("2abcc850-9935-4f8a-ba84-123456789102")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")
    }
}
