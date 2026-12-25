package com.shilapi.xcertplay.airplay

data class AirPlayInsets(
    val top: Int = 0,
    val bottom: Int = 0,
    val left: Int = 0,
    val right: Int = 0,
)

data class AirPlayDisplayConfig(
    val widthPixels: Int,
    val heightPixels: Int,
    val widthPhysicalMm: Int? = null,
    val heightPhysicalMm: Int? = null,
    val fps: Int = 60,
    val primaryInputDevice: Int = 1,
    val viewArea: AirPlayInsets? = null,
    val safeArea: AirPlayInsets? = null,
    val safeAreaDrawOutside: Boolean? = null,
    val initialUrl: String? = null,

    val features: Int? = null,
)

data class AirPlayIcon(
    val widthPixels: Int,
    val heightPixels: Int,
    val data: ByteArray,
)

data class AirPlayConfig(
    val deviceName: String,
    val deviceId: String,
    /**
     * 无线 CarPlay 的配件配对标识。必须与 iAP2 `CarPlayStartSession` 里下发的 deviceIdentifier 完全一致：
     * iPhone 会用它找到自己保存的配件长期公钥，再去验 pair-verify M2 的签名；不一致就会被当成陌生配件直接断开。
     */
    val accessoryPairingIdentifier: String? = null,
    val btMac: String,
    val sourceVersion: String,
    val main: AirPlayDisplayConfig,
    val cluster: AirPlayDisplayConfig? = null,
    val rightHandDrive: Boolean = false,

    val dockEdge: Int? = null,

    val port: Int = 7100,
    val entertainmentSampleRate: Int = 48000,
    val hevc: Boolean = false,
    val disableAudioOutput: Boolean = false,

    val btAudioInfoVariant: String = "no_audio",
    val microphone: Boolean = false,

    val opusEncoderAvailable: Boolean = true,
    val manufacturer: String = "xcertplay",
    val model: String = "xcertplay",
    val oemLabel: String = "xcertplay",
    val icons: List<AirPlayIcon> = emptyList(),
)
