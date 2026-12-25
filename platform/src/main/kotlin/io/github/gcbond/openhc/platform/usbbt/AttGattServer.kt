package io.github.gcbond.openhc.platform.usbbt

/**
 * HiCar 侧的 ATT/GATT 服务端（nearby 布局：`FE35` / `046A` 两个服务）。
 *
 * 实现已经下沉到通用的 [AttServer]（支持 16 位与 128 位 UUID、CCCD、通知），
 * 这里只保留原来的类名与构造参数，免得本栈的调用方和测试跟着改；
 * CarLink 那套 128 位 `2abcc850-…` 服务用自己实现的 [GattProfile]。
 */
class AttGattServer(
    deviceName: String,
    log: (String) -> Unit,
) : AttServer(NearbyGattProfile(deviceName = deviceName, log = log), log)
