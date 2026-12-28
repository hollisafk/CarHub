package io.github.gcbond.openhc.platform.bluetooth

/**
 * 开 RFCOMM 监听时的额外策略（默认值就是普通车型的老行为）。
 *
 * @param avoidChannel 自动分配通道号时要避开的 SCN：这个号上可能还有一条活着的 RFCOMM 连接
 *   （控制监听已让出、但已 accept 的控制连接没断）。平台若发现系统把监听分到了该号，
 *   关掉后改用 [avoidChannel] 之外的固定通道号直接开（不登记 SDP；认证子通道号是经控制通道
 *   直接回给手机的，手机不靠 SDP 找它）。null 表示不避号。
 * @param rounds 带服务记录开法的重试轮数；快探时传 1，失败尽快交回会话层换策略。
 */
data class RfcommListenOptions(
    val avoidChannel: Int? = null,
    val rounds: Int = RfcommListeners.ROUNDS,
) {
    init {
        require(avoidChannel == null || RfcommChannel.isValid(avoidChannel)) {
            "要避开的 RFCOMM 通道号必须在 ${RfcommChannel.MIN}..${RfcommChannel.MAX}：$avoidChannel"
        }
        require(rounds >= 1) { "至少试一轮" }
    }
}
