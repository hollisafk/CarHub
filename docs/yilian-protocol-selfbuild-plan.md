# 亿连（net.easyconn）协议自研复刻评估与方案

> 依据：`Yilian/04_文档/亿连V7.0.1_REA逆向分析报告.md`、`亿连vsCarLife_直连流程分析.md`（github-user112/apk），
> 本地 APK 反编译 Java（`D:\temp\yl-re\01_反编译Java`）、`libECSDK.so` 可读字符串（`D:\temp\ecsdk_strings.txt`，38076 条），
> 以及 2026-12-28 在 Xiaomi Pad 6 Max 14（Android 15）上的真机运行日志与 `/proc/net/tcp`。

## 一、结论

自研复刻**必须拆成两层看**，两层难度量级完全不同：

| 层 | 内容 | 资料是否够 | 结论 |
|---|---|---|---|
| **发现/自举层** | mDNS 发布 `_EasyConn._tcp.local.`、动态端口回传、MulticastLock、120s 重扫、断开收尾 | 够，反编译 Java + 真机日志双证据 | **可以自研，2–3 天可落地** |
| **会话/协议层** | 握手鉴权、镜像 RTSP 会话、H.264/AAC 通道、触控回传 | **不够**，全在 `libECSDK.so`（native，8MB） | 需先做动态抓包，1–2 周且存在硬阻断风险 |

一句话：**只靠反编译文件写不出 C**。Java 侧只是门面（`ECSDK` 单类 263 方法，其中 130+ 是 `native_` JNI 入口），
真正的协议在 native 里，必须先拿到网络抓包。

## 二、已经确证的事实（可直接用于实现）

### 2.1 发现层（真机实测）

真机日志（pid 19902，JmDNS）：

```
SRV: EasyConn._EasyConn._tcp.local. -> /192-168-1-3.local.:10930
TXT: 'flavor=3 huname=...'
PTR: _EasyConn._tcp.local. ttl 3600
```

`/proc/net/tcp` 对应监听：`0x2AB2 = 10930`，`0.0.0.0` 全接口，pid 10391 —— 端口来自
`ECSDK.native_getLocalServiceInfo()` 的 `"port"` 字段，**不是写死**。

反编译侧对应实现（`ecsdk/WifiManager.d()`）：

```
等 IP 就绪（500ms 轮询）→ 枚举网卡按 displayName 过滤
→ JmDNS.create(addr, hostAddr)
→ ServiceInfo.create("_EasyConn._tcp.local.", "EasyConn", port, "Wifi Discovery Service for EC")
```

配套：`MulticastLock` 22 处；既 publish 也 `addServiceListener` 浏览；`EcWifiManager.a`
每 120 秒检查一次，传输没打开就重来；断开时 `removeGroup + clearLocalServices + stopPeerDiscovery`。

### 2.2 传输与镜像（Java 侧可见的策略）

- 15 种 `ECTransportType`，我们只需要 `EC_TRANSPORT_ANDROID_WIFI`。
- `bindTransportWifiDevice(type, hostOrAddr)` → `native_bindTransportWiFiDevice`，**只接受 WIFI 类型**。
- 镜像配置（`f.a.i.i.q.V`）：`EC_VIDEO_TYPE_H264`、缓冲 4MB、失败 200ms 重试；
  屏幕方向区分 `HORIZONTAL_ROUND` / `VERTICAL_ROUND`。
- 心跳：`native_ping` 每 2s，RTT>200ms 连续 3 次判"速率低"。

### 2.3 会话层（只有形状，没有内容）

`libECSDK.so` 字符串证明它是**自定义二进制 RTSP**：

```
createRTSPService / destroyRTSPService / createRTSPSocket
createRTSPRequest / createRTSPResponse / parseRTSPMessage / rtsp_handleRTSPMessage
rtsp_sendRTSP / rtsp_recvRTSP / rtsp_sendIDRFrameRequest
[RTSPService]start: {ip=%s, port=%d}
[Sink]startRTSP start,ip=%s,port=%d, mode=%d
```

鉴权/加密同样在 native：

```
CarbitECSDK::JvmContext::sECAuthentication_pwd
CarbitECSDK::ECContext::getSockServerPwd()
CarbitECSDK::LicenseManager::aesEncryptBase64String / aesDecryptBase64String
PEM_read_bio_RSA_PUBKEY / RSA_public_encrypt / RSA_public_decrypt
MD5 全家桶（License 摘要）
native_checkLicense / native_checkLicenseThird
```

**最大的不确定性就在这里**：`AUTH_LICENSE_MODE=1`，License 用 AES+RSA 封装，
若手机端在握手阶段校验车机身份（证书/授权），自研车机端会被直接拒，C 路线即不可行。
这一点**只能靠抓包验证**，看源码得不出结论。

## 三、抓包方案（补齐唯一缺的资料）

目标：拿到一次完整会话的原始字节流，确认「握手是否明文可复刻」。

推荐做法（不需要用户的真车机，也不影响现有设备）：

1. **Android 模拟器做车机端**：SDK 里建 x86_64 AVD（API 28 / targetSdk 28 对齐亿连），`adb root` 后可用 `tcpdump`。
2. **第二台模拟器或真机做手机端**：装「亿连驾驶助手」（`net.easyconn.carman`）。
3. 两端桥接到同一虚拟网段，车机端 `tcpdump -i any -s0 -w /sdcard/yl.pcap port 10930`（端口按 mDNS SRV 实时读）。
4. 抓一次「扫码/热点 → 连上 → 投屏 → 断开」，pcap 拉回本机用 Wireshark 看 TCP 载荷结构。
5. 用 Ghidra 载 `libECSDK.so`（符号未 strip，`CarbitECSDK::*` 全在），按 `parseRTSPMessage` / `createRTSPRequest` 交叉验证字段顺序。

判定标准：

- 握手明文（可读到 `ECAuthentication` 字段、版本号、pwd 为可推导值）→ **C 可行**，进入实现。
- 握手为 RSA/AES 加密且校验车机证书/授权 → **C 不可行**，回退 A（入口级接入）或 B（申请卡比特 SDK 授权）。

## 四、若 C 判定可行，实现拆解（落到 CarLink 模块）

1. `protocol/EasyConnDiscovery.kt`：jmdns 风格发布 + MulticastLock + 120s 重扫（复用现有 `BleDiscovery` 接口，作为第三种发现实现挂进 `BleDiscoveryRouter`）。
2. `protocol/EasyConnSessionServer.kt`：ServerSocket accept、RTSP 报文解析/构造、握手应答。
3. `protocol/EasyConnVideoSink.kt`：H.264 载荷 → 复用我们已有的 `WfdStreamSink` 解码链路（不新写解码）。
4. `protocol/EasyConnInput.kt`：触控回传帧封装。
5. 全部走 `CarLinkPrefs` 的开关，默认关闭，独立于 BLE / 经典蓝牙两条主路径，互不影响。

体积代价：纯 Java 实现，**APK 增量接近 0**（对比 B 方案的 +20~30MB）。

## 五、当前建议

先做第三节的**抓包探针**（预计 1–2 小时，只产出 pcap + 结论，不动工程代码）。
拿到结论再决定是否投入 C 的实现工作量 —— 避免在"握手必须过 license"的死路上写两周代码。
