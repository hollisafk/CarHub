package com.lynkco.carlink.carlink

enum class LinkPhase(val label: String) {
    IDLE("未启动"),
    INITIALIZING("正在初始化 SDK…"),
    ADVERTISING("等待手机连接（BLE 广播中）"),
    CONNECTING("正在建立无线通道…"),
    CONNECTED("已连接"),
    CASTING("投屏进行中"),
    ERROR("初始化/连接异常")
}

enum class VideoTarget(val label: String) {
    CENTER("中控屏"),
    CLUSTER("仪表副屏（地图专用）")
}

data class NaviSnapshot(
    val navigating: Boolean = false,
    val directionIcon: ByteArray? = null,
    val distance: String = "",
    val distanceUnit: String = "",
    val operation: String = "",
    val where: String = "",
    val title1: String = "",
    val title2: String = "",
    val updatedAtMs: Long = 0L,
) {
    /**
     * Vivo Jovi InCar frequently emits NOTIFY_NAVIGATION_INFO in pairs: a full TBT packet
     * immediately followed (2–100ms later) by a `nav=true` status/ETA-only packet whose
     * distance/operation/where/icon fields are empty. Preserve previous TBT fields while
     * navigating instead of wiping the cluster TBT card back to the standby placeholder.
     */
    fun mergeWith(incoming: NaviSnapshot): NaviSnapshot {
        if (!incoming.navigating) return incoming
        if (!navigating) return incoming
        val incomingHasTurn = incoming.distance.isNotBlank() ||
            incoming.operation.isNotBlank() ||
            incoming.where.isNotBlank()
        val incomingIcon = incoming.directionIcon?.takeIf { it.isNotEmpty() }
        return if (incomingHasTurn) {
            incoming.copy(
                directionIcon = incomingIcon ?: directionIcon,
                title1 = incoming.title1.ifBlank { title1 },
                title2 = incoming.title2.ifBlank { title2 },
            )
        } else {
            copy(
                navigating = true,
                directionIcon = incomingIcon ?: directionIcon,
                title1 = incoming.title1.ifBlank { title1 },
                title2 = incoming.title2.ifBlank { title2 },
                updatedAtMs = incoming.updatedAtMs,
            )
        }
    }
}

data class MusicSnapshot(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val lyrics: String = "",
    val durationMs: Long = 0L,
    val currentTimeMs: Int = 0,
    val isFavorite: Boolean = false,
    val isPlaying: Boolean = false,
    val coverArt: ByteArray? = null,
    val appId: Int = 0,
    val mediaId: String = "",
    val updatedAtMs: Long = 0L,
) {
    /**
     * Merge incremental NOTIFY_MUSIC_INFO frames:
     * - `appId == -1` indicates media session destroyed per `ucar.proto`.
     * - Progress/play-state-only ticks preserve existing title/artist/cover/lyrics for the same track.
     */
    fun mergeWith(incoming: MusicSnapshot): MusicSnapshot {
        if (incoming.appId == -1) return MusicSnapshot(updatedAtMs = incoming.updatedAtMs)
        val hasIncrementalUpdate = incoming.isPlaying || incoming.currentTimeMs > 0 || incoming.lyrics.isNotBlank()
        if (incoming.title.isBlank() && incoming.mediaId.isBlank() && !hasIncrementalUpdate) {
            return MusicSnapshot(updatedAtMs = incoming.updatedAtMs)
        }
        val sameTrack = (incoming.mediaId.isNotBlank() && incoming.mediaId == mediaId) ||
            (incoming.title.isNotBlank() && incoming.title == title) ||
            (incoming.title.isBlank() && incoming.mediaId.isBlank() && title.isNotBlank())
        return incoming.copy(
            title = incoming.title.ifBlank { if (sameTrack) title else "" },
            artist = incoming.artist.ifBlank { if (sameTrack) artist else "" },
            album = incoming.album.ifBlank { if (sameTrack) album else "" },
            lyrics = incoming.lyrics.ifBlank { if (sameTrack) lyrics else "" },
            durationMs = if (incoming.durationMs > 0L) incoming.durationMs else if (sameTrack) durationMs else 0L,
            coverArt = incoming.coverArt?.takeIf { it.isNotEmpty() } ?: if (sameTrack) coverArt else null,
            mediaId = incoming.mediaId.ifBlank { if (sameTrack) mediaId else "" },
            appId = if (incoming.appId > 0) incoming.appId else if (sameTrack) appId else 0,
        )
    }
}

data class PhoneStateSnapshot(
    val callState: Int = 0,
    val isScreenLocked: Boolean = false,
    val isWechatQqCall: Boolean = false,
    val isVoiceAssistantActive: Boolean = false,
    val isLowPower: Boolean = false,
    val isOverheat: Boolean = false,
)

data class CarLinkState(
    val phase: LinkPhase = LinkPhase.IDLE,
    val pinCode: String = "------",
    val deviceName: String = "Lynk&Co 820A",
    val peerDeviceId: String = "",
    val progress: Int = 0,
    val videoTarget: VideoTarget = VideoTarget.CENTER,
    val activeMapApp: Boolean = false,
    val activeAppName: String = "",
    val clusterDisplayLabel: String = "未检测到副屏",
    val clusterDimActive: Boolean = false,
    val navi: NaviSnapshot = NaviSnapshot(),
    val music: MusicSnapshot = MusicSnapshot(),
    val phoneState: PhoneStateSnapshot = PhoneStateSnapshot(),
    val mirrorState: Int = -1,
    val statusDetail: String = "点击下方或自动开始广播",
    val centerVideoRotation: Int = 0,
    val centerVideoW: Int = 0,
    val centerVideoH: Int = 0,
    val centerAppPkg: String = "",
    val scheme3Active: Boolean = false,
)
