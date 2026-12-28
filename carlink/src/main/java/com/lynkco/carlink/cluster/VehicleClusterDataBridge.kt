package com.lynkco.carlink.cluster

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.lynkco.carlink.carlink.MusicSnapshot
import java.lang.reflect.Proxy

/**
 * Snapshot of 100% real, verified Lynk&Co 820A vehicle + media signals for ClusterThemeOverlayView.
 * Null values indicate sensor unavailable on current device/trim (UI renders clean fallback, never fake numbers).
 */
data class ClusterTelemetryData(
    val speedKmh: Float = 0f,
    val doorFlOpen: Boolean = false,
    val doorFrOpen: Boolean = false,
    val doorRlOpen: Boolean = false,
    val doorRrOpen: Boolean = false,
    val hoodOpen: Boolean = false,
    val trunkOpen: Boolean = false,
    val tireFlBar: Float? = null,
    val tireFrBar: Float? = null,
    val tireRlBar: Float? = null,
    val tireRrBar: Float? = null,
    val driverTempC: Float? = null,
    val passengerTempC: Float? = null,
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val mediaLyric: String = "",
    val mediaPlaying: Boolean = false,
) {
    fun anyDoorOrLidOpen(): Boolean =
        doorFlOpen || doorFrOpen || doorRlOpen || doorRrOpen || hoodOpen || trunkOpen

    fun doorSummaryText(): String {
        val open = ArrayList<String>(4)
        if (doorFlOpen) open.add("主驾门")
        if (doorFrOpen) open.add("副驾门")
        if (doorRlOpen) open.add("左后门")
        if (doorRrOpen) open.add("右后门")
        if (hoodOpen) open.add("机盖")
        if (trunkOpen) open.add("尾门")
        return if (open.isEmpty()) "四门 / 机盖 / 尾门 · 全闭" else "未关：${open.joinToString(" ")}"
    }
}

/**
 * Reflection-safe bridge reading real Lynk&Co 820A vehicle body, TPMS, HVAC, and media signals:
 * - Doors/Hood/Trunk: CarSignalManager -> AdaptAPI ICarFunction(BCM_FUNC_DOOR_POS) -> fallback safe false
 * - TPMS: AdaptAPI ISensor (tire pressure) -> CarPropertyManager TIRE_PRESSURE
 * - HVAC: AdaptAPI ICarFunction(HVAC_FUNC_TEMP)
 * - Media/Lyrics: standard media metadata broadcasts (QQMusic/Netease/CarMedia/Android)
 */
class VehicleClusterDataBridge(
    private val context: Context,
    private val onUpdate: (ClusterTelemetryData) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    @Volatile
    private var running = false
    private val latestLock = Any()
    @Volatile
    private var latest = ClusterTelemetryData()
    @Volatile
    private var phoneMusicActive = false

    private fun updateLatest(transform: (ClusterTelemetryData) -> ClusterTelemetryData) {
        val next: ClusterTelemetryData
        val changed: Boolean
        synchronized(latestLock) {
            val prev = latest
            next = transform(prev)
            changed = next != prev
            if (changed) {
                latest = next
            }
        }
        if (changed) {
            mainHandler.post { onUpdate(next) }
        }
    }

    private var carSignalMgr: Any? = null
    private var adaptCarHandle: Any? = null
    private var adaptCarFunction: Any? = null
    private var adaptSensorMgr: Any? = null
    private var adaptTpms: Any? = null
    private var tpmsConnected: Boolean = false
    private var reflectInitialized = false

    private val mediaReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent == null) return
            val title = intent.getStringExtra("track")
                ?: intent.getStringExtra("title")
                ?: intent.getStringExtra("songName")
                ?: intent.getStringExtra("name")
                ?: ""
            val artist = intent.getStringExtra("artist")
                ?: intent.getStringExtra("singer")
                ?: intent.getStringExtra("singerName")
                ?: ""
            val lyric = intent.getStringExtra("lyric")
                ?: intent.getStringExtra("lrc")
                ?: intent.getStringExtra("lyrics")
                ?: ""
            val playing = intent.getBooleanExtra("playing", true)
            if (phoneMusicActive) return
            if (title.isNotBlank() || lyric.isNotBlank()) {
                updateLatest { cur ->
                    cur.copy(
                        mediaTitle = title.ifBlank { cur.mediaTitle },
                        mediaArtist = artist.ifBlank { cur.mediaArtist },
                        mediaLyric = lyric.ifBlank { cur.mediaLyric },
                        mediaPlaying = playing,
                    )
                }
            }
        }
    }

    private var pollTickCount = 0

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running) return
            pollVehicleOnce(pollFull = (pollTickCount % 6 == 0))
            pollTickCount++
            workerHandler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        val wt = HandlerThread("CarLinkTelemetry").apply { start() }
        val wh = Handler(wt.looper)
        workerThread = wt
        workerHandler = wh
        registerMediaReceiver()
        wh.post {
            if (!running) return@post
            ensureReflectInit()
            pollTask.run()
        }
    }

    fun stop() {
        if (!running) return
        running = false
        workerHandler?.removeCallbacksAndMessages(null)
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
        try {
            context.unregisterReceiver(mediaReceiver)
        } catch (_: Throwable) {
        }
    }

    /** Push phone-side ICCOA `NOTIFY_MUSIC_INFO` metadata directly to the cluster overlay. */
    fun injectPhoneMusic(music: MusicSnapshot) {
        phoneMusicActive = music.title.isNotBlank() || music.isPlaying
        updateLatest { cur ->
            cur.copy(
                mediaTitle = music.title,
                mediaArtist = music.artist,
                mediaLyric = music.lyrics,
                mediaPlaying = music.isPlaying,
            )
        }
    }

    fun getLatestTelemetry(): ClusterTelemetryData = latest

    private fun registerMediaReceiver() {
        val filter = IntentFilter().apply {
            addAction("com.android.music.metachanged")
            addAction("com.android.music.playstatechanged")
            addAction("com.tencent.qqmusiccar.METACHANGED")
            addAction("com.tencent.qqmusiccar.LYRIC_CHANGED")
            addAction("com.ecarx.mediacenter.LYRIC_UPDATE")
            addAction("com.cardesk.launcher.CLUSTER_LYRIC")
        }
        try {
            context.registerReceiver(mediaReceiver, filter)
        } catch (_: Throwable) {
        }
    }

    private fun ensureReflectInit() {
        if (reflectInitialized) return
        reflectInitialized = true
        // Guard against async onCarServiceConnected SecurityException on main thread:
        // se.cevt.vehiclesignals.VehicleSignalManager requires CAR_VENDOR_EXTENSION.
        // 用 ContextCompat.checkSelfPermission：Context.checkSelfPermission 是 API 23 才有的方法，
        // 安卓 5.1 车机上一调就 NoSuchMethodError（这里靠 catch(Throwable) 兜住了，但仪表数据会整块失效）。
        val hasVendorPerm = try {
            ContextCompat.checkSelfPermission(context, "android.car.permission.CAR_VENDOR_EXTENSION") ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!hasVendorPerm) {
            carSignalMgr = null
            adaptCarFunction = null
            adaptSensorMgr = null
            return
        }
        // 1. CarSignalManager (ecarx.car.hardware.signal.CarSignalManager)
        try {
            val cls = Class.forName("ecarx.car.hardware.signal.CarSignalManager")
            val getInstance = cls.methods.firstOrNull {
                it.name == "getInstance" && it.parameterTypes.size == 1
            }
            carSignalMgr = getInstance?.invoke(null, context.applicationContext)
        } catch (_: Throwable) {
            carSignalMgr = null
        }

        // 2. AdaptAPI Car.create(ctx) -> registerConnectWatcher + connect() -> getICarFunction() / getSensorManager()
        try {
            val carCls = Class.forName("com.ecarx.xui.adaptapi.car.Car")
            val create = carCls.getMethod("create", Context::class.java)
            val iCar = create.invoke(null, context.applicationContext)
            if (iCar != null) {
                adaptCarHandle = iCar
                attachConnectWatcher(iCar, "CarLinkAdaptCarWatcher") {
                    refreshAdaptCarSubHandles(iCar)
                }
                try {
                    iCar.javaClass.getMethod("connect").invoke(iCar)
                } catch (_: Throwable) {
                }
                refreshAdaptCarSubHandles(iCar)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AdaptAPI Car init failed: ${t.message}")
            adaptCarFunction = null
            adaptSensorMgr = null
        }

        // 3. AdaptAPI TPMS.create(ctx) -> registerConnectWatcher + connect() -> getTireState(1/3/2/4) + ITireStateMonitor
        try {
            val tpmsCls = Class.forName("com.ecarx.xui.adaptapi.tpms.TPMS")
            val create = tpmsCls.getMethod("create", Context::class.java)
            val tpmsObj = create.invoke(null, context.applicationContext)
            if (tpmsObj != null) {
                adaptTpms = tpmsObj
                attachConnectWatcher(tpmsObj, "CarLinkTpmsWatcher") {
                    tpmsConnected = true
                    registerTpmsMonitor(tpmsObj)
                    readTpmsAllIntoLatest(tpmsObj)
                }
                try {
                    tpmsObj.javaClass.getMethod("connect").invoke(tpmsObj)
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AdaptAPI TPMS init failed: ${t.message}")
            adaptTpms = null
        }
    }

    private fun refreshAdaptCarSubHandles(iCar: Any) {
        adaptCarFunction = try {
            iCar.javaClass.getMethod("getICarFunction").invoke(iCar)
        } catch (_: Throwable) {
            adaptCarFunction
        }
        adaptSensorMgr = try {
            iCar.javaClass.getMethod("getSensorManager").invoke(iCar)
        } catch (_: Throwable) {
            adaptSensorMgr
        }
    }

    private fun attachConnectWatcher(connectable: Any, tagName: String, onConnected: () -> Unit) {
        try {
            val watcherIface = Class.forName("com.ecarx.xui.adaptapi.binder.IConnectable\$IConnectWatcher")
            val proxy = Proxy.newProxyInstance(watcherIface.classLoader, arrayOf(watcherIface)) { proxyObj, method, args ->
                when (method.name) {
                    "onConnected" -> {
                        workerHandler?.post { onConnected() }
                        null
                    }
                    "onDisConnected" -> null
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "equals" -> (args?.firstOrNull() === proxyObj)
                    "toString" -> tagName
                    else -> null
                }
            }
            connectable.javaClass.methods.firstOrNull {
                it.name == "registerConnectWatcher" && it.parameterTypes.size == 1
            }?.invoke(connectable, proxy)
        } catch (t: Throwable) {
            Log.w(TAG, "$tagName registerConnectWatcher failed: ${t.message}")
        }
    }

    private fun registerTpmsMonitor(tpmsObj: Any) {
        try {
            val monitorIface = Class.forName("com.ecarx.xui.adaptapi.tpms.TPMS\$ITireStateMonitor")
            val proxy = Proxy.newProxyInstance(monitorIface.classLoader, arrayOf(monitorIface)) { proxyObj, method, args ->
                when (method.name) {
                    "onTireStateChanged" -> {
                        val pos = args?.getOrNull(0) as? Int ?: 0
                        val stateObj = args?.getOrNull(1)
                        val bar = stateObj?.let { readTpmsStateBar(it) }
                        if (bar != null) {
                            workerHandler?.post {
                                updateLatest { cur ->
                                    when (pos) {
                                        TPMS_POS_FL -> cur.copy(tireFlBar = bar)
                                        TPMS_POS_FR -> cur.copy(tireFrBar = bar)
                                        TPMS_POS_RL -> cur.copy(tireRlBar = bar)
                                        TPMS_POS_RR -> cur.copy(tireRrBar = bar)
                                        else -> cur
                                    }
                                }
                            }
                        }
                        null
                    }
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "equals" -> (args?.firstOrNull() === proxyObj)
                    "toString" -> "CarLinkTpmsMonitor"
                    else -> null
                }
            }
            tpmsObj.javaClass.methods.firstOrNull {
                it.name == "registerTireStateMonitor" && it.parameterTypes.size == 1
            }?.invoke(tpmsObj, proxy)
        } catch (t: Throwable) {
            Log.w(TAG, "TPMS registerTireStateMonitor failed: ${t.message}")
        }
    }

    private fun readTpmsAllIntoLatest(tpmsObj: Any) {
        val (fl, fr, rl, rr) = queryTpmsFourWheels(tpmsObj)
        updateLatest { cur ->
            cur.copy(
                tireFlBar = fl ?: cur.tireFlBar,
                tireFrBar = fr ?: cur.tireFrBar,
                tireRlBar = rl ?: cur.tireRlBar,
                tireRrBar = rr ?: cur.tireRrBar,
            )
        }
    }

    private fun queryTpmsFourWheels(tpmsObj: Any): Array<Float?> {
        val out = arrayOfNulls<Float>(4)
        val getState = tpmsObj.javaClass.methods.firstOrNull {
            it.name == "getTireState" && it.parameterTypes.size == 1
        } ?: return out
        val mapping = intArrayOf(TPMS_POS_FL, TPMS_POS_FR, TPMS_POS_RL, TPMS_POS_RR)
        for (i in mapping.indices) {
            val stateObj = try {
                getState.invoke(tpmsObj, mapping[i])
            } catch (_: Throwable) {
                null
            } ?: continue
            out[i] = readTpmsStateBar(stateObj)
        }
        return out
    }

    private fun readTpmsStateBar(stateObj: Any): Float? = try {
        val m = stateObj.javaClass.methods.firstOrNull {
            it.name == "getPressure" && it.parameterTypes.isEmpty()
        }
        val raw = (m?.invoke(stateObj) as? Number)?.toFloat()
        normalizeTireBar(raw)
    } catch (_: Throwable) {
        null
    }

    private fun pollVehicleOnce(pollFull: Boolean = true) {
        // Real-time vehicle speed (polled at 250ms for smooth cluster speedometer arc)
        var speedKmh = latest.speedKmh
        val sm = adaptSensorMgr
        if (sm != null) {
            readSpeedKmhFromSensor(sm)?.let { speedKmh = it }
        }

        var flDoor = latest.doorFlOpen
        var frDoor = latest.doorFrOpen
        var rlDoor = latest.doorRlOpen
        var rrDoor = latest.doorRrOpen
        var hood = latest.hoodOpen
        var trunk = latest.trunkOpen
        var drvTemp = latest.driverTempC
        var pasTemp = latest.passengerTempC
        var tFl = latest.tireFlBar
        var tFr = latest.tireFrBar
        var tRl = latest.tireRlBar
        var tRr = latest.tireRrBar

        if (pollFull) {
            // Priority 1: CarSignalManager getters (verified in vehicle-body-signals-read.md)
            val csm = carSignalMgr
            if (csm != null) {
                readIntGetter(csm, "getDoorDrvrSts")?.let { flDoor = it == 1 }
                readIntGetter(csm, "getDoorPassSts")?.let { frDoor = it == 1 }
                readIntGetter(csm, "getDoorDrvrReSts")?.let { rlDoor = it == 1 }
                readIntGetter(csm, "getDoorPassReSts")?.let { rrDoor = it == 1 }
                readIntGetter(csm, "getHoodSts")?.let { hood = it == 1 }
                readIntGetter(csm, "getTrSts")?.let { trunk = it == 1 }
            } else {
                // Priority 2: AdaptAPI BCM_FUNC_DOOR_POS (553779968) zones 1, 4, 16, 64
                val fn = adaptCarFunction
                if (fn != null) {
                    readFunctionInt(fn, BCM_FUNC_DOOR_POS, 1)?.let { flDoor = interpretDoorOpen(it) }
                    readFunctionInt(fn, BCM_FUNC_DOOR_POS, 4)?.let { frDoor = interpretDoorOpen(it) }
                    readFunctionInt(fn, BCM_FUNC_DOOR_POS, 16)?.let { rlDoor = interpretDoorOpen(it) }
                    readFunctionInt(fn, BCM_FUNC_DOOR_POS, 64)?.let { rrDoor = interpretDoorOpen(it) }
                }
            }

            // HVAC dual-zone temperatures via AdaptAPI ICarFunction(HVAC_FUNC_TEMP)
            val fn = adaptCarFunction
            if (fn != null) {
                readFunctionFloat(fn, HVAC_FUNC_TEMP, 1)?.takeIf { it in 14f..32f }?.let { drvTemp = it }
                readFunctionFloat(fn, HVAC_FUNC_TEMP, 4)?.takeIf { it in 14f..32f }?.let { pasTemp = it }
            }

            // TPMS 4-wheel tire pressure via verified AdaptAPI TPMS service (pos: FL=1, FR=3, RL=2, RR=4)
            val tpmsObj = adaptTpms
            if (tpmsObj != null && tpmsConnected) {
                val wheels = queryTpmsFourWheels(tpmsObj)
                wheels[0]?.let { tFl = it }
                wheels[1]?.let { tFr = it }
                wheels[2]?.let { tRl = it }
                wheels[3]?.let { tRr = it }
            }
            // Lazily retry sub-handles if Car.connect() completed asynchronously
            if (adaptSensorMgr == null || adaptCarFunction == null) {
                adaptCarHandle?.let { refreshAdaptCarSubHandles(it) }
            }
        }

        updateLatest { cur ->
            cur.copy(
                speedKmh = speedKmh,
                doorFlOpen = flDoor,
                doorFrOpen = frDoor,
                doorRlOpen = rlDoor,
                doorRrOpen = rrDoor,
                hoodOpen = hood,
                trunkOpen = trunk,
                tireFlBar = tFl,
                tireFrBar = tFr,
                tireRlBar = tRl,
                tireRrBar = tRr,
                driverTempC = drvTemp,
                passengerTempC = pasTemp,
            )
        }
    }

    private fun readIntGetter(target: Any, methodName: String): Int? = try {
        (target.javaClass.getMethod(methodName).invoke(target) as? Number)?.toInt()
    } catch (_: Throwable) {
        null
    }

    private fun readFunctionInt(fn: Any, funcId: Int, zone: Int): Int? = try {
        val m = fn.javaClass.getMethod("getFunctionValue", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        (m.invoke(fn, funcId, zone) as? Number)?.toInt()
    } catch (_: Throwable) {
        null
    }

    private fun readFunctionFloat(fn: Any, funcId: Int, zone: Int): Float? = try {
        val m = fn.javaClass.getMethod("getCustomizeFunctionValue", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        (m.invoke(fn, funcId, zone) as? Number)?.toFloat()
    } catch (_: Throwable) {
        null
    }

    private fun readSpeedKmhFromSensor(sm: Any): Float? = try {
        val m = sm.javaClass.getMethod("getSensorLatestValue", Int::class.javaPrimitiveType)
        val raw = (m.invoke(sm, SENSOR_CAR_SPEED) as? Number)?.toFloat()
        if (raw != null && !raw.isNaN() && !raw.isInfinite() && raw in 0f..125.5f) {
            (raw * 3.6f).coerceIn(0f, 240f)
        } else {
            null
        }
    } catch (_: Throwable) {
        null
    }

    private fun readSensorFloat(sm: Any, sensorType: Int): Float? = try {
        val m = sm.javaClass.getMethod("getSensorLatestValue", Int::class.javaPrimitiveType)
        val v = (m.invoke(sm, sensorType) as? Number)?.toFloat()
        if (v != null && v > 0f && !v.isNaN()) v else null
    } catch (_: Throwable) {
        null
    }

    /**
     * Normalize raw TPMS pressure to bar, filtering ECARX invalid markers (Float.MIN_VALUE <= 1e-4, >= 637.5 kPa):
     * - < 10.0  -> bar (e.g. 2.4 bar)
     * - < 150.0 -> psi (e.g. 34 psi -> 2.34 bar)
     * - >= 150.0 -> kPa (820A native: e.g. 240.0 kPa -> 2.40 bar)
     */
    private fun normalizeTireBar(raw: Float?): Float? {
        if (raw == null || raw.isNaN() || raw.isInfinite() || raw <= 1e-4f) return null
        val kpa = when {
            raw < 10f -> raw * 100f
            raw < 150f -> raw / 0.14504f
            else -> raw
        }
        if (kpa < 30f || kpa >= 637.5f) return null
        return kpa / 100f
    }

    private fun interpretDoorOpen(raw: Int): Boolean =
        raw == 1 || raw == 553844993 || raw == 553844994 || raw == 553779457 || raw in 6..100

    companion object {
        private const val TAG = "VehicleClusterBridge"
        private const val POLL_INTERVAL_MS = 250L
        private const val BCM_FUNC_DOOR_POS = 553779968
        private const val HVAC_FUNC_TEMP = 268566784
        // Verified 820A ISensor.SENSOR_TYPE_CAR_SPEED (returns m/s, *3.6 = km/h)
        private const val SENSOR_CAR_SPEED = 1048832
        // Verified 820A AdaptAPI TPMS wheel position constants (AdaptapiTpms.kt)
        private const val TPMS_POS_FL = 1
        private const val TPMS_POS_FR = 3
        private const val TPMS_POS_RL = 2
        private const val TPMS_POS_RR = 4
    }
}
