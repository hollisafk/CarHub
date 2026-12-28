# CarLink 增加外置蓝牙（USB dongle）方案评估

> 目标：CarLink 增加「外置 USB 蓝牙」通道，参考 HiCar 已有的那套栈。
> 状态：方案稿，未改任何代码。

## 一、结论先行

**可行，属「中等改造」而不是「重新做一套栈」。** HiCar 那套外置蓝牙栈（`platform/usbbt`）已经把最难的部分做完——USB 传输、HCI 命令/事件、LE 广播、LE ACL 收发、ATT 服务端骨架。CarLink 需要的 BLE 发现 + GATT 服务，八成能力现成，**缺三样**：128 位 UUID 的 GATT 属性表、CCCD 通知通道、扫描响应（scan response）数据。

改造量集中在 `AttGattServer` 一个文件（约 400 行）加一个 CarLink 侧的适配类；`UsbBtController / UsbHciTransport / HciProtocol / L2capLayer` 一行不用动。

## 二、CarLink 现在怎么用蓝牙（接入面很窄）

CarLink 全程只有一个文件碰蓝牙：`carlink/src/main/java/com/lynkco/carlink/protocol/BleDiscoveryServer.kt`

- 广播：`BluetoothLeAdvertiser`，`ADV_IND` 可连接不定向，低延迟档。
  - adv data：16 位服务 UUID `0xFCFB` + `00000001` 服务数据 16 字节（ver 2.0/1.5、serial、carId 6 字节、modelId、vendorData、rssiThreshold）
  - scan response：`00000002` 服务数据 16（或 17）字节 = 车机名 `Lynk&Co 820A`
- GATT 服务端：`openGattServer` 挂 UnionShare 服务 `2abcc850-9935-4f8a-ba84-123456789100`（**128 位**）
  - `...9101` Client Info：Write / WriteNoResponse（手机会用 prepare/execute 分片长写 JSON）
  - `...9102` Server Connection Info：Read + Notify + Indicate，带 CCCD
- 数据面完全不碰蓝牙：握手拿到 Wi-Fi 信息后走 Wi-Fi P2P/SAP + TCP（视频/音频/触控都在那儿）。

**所以外置蓝牙只需要顶掉「广播 + GATT 服务端」这两处**，数据通路、协议解析、界面一律不动。

## 三、HiCar 那套栈能直接复用什么

| 能力 | 位置 | 可复用性 |
|---|---|---|
| 找 dongle / 列接口端点 | `platform/usbbt/UsbBtDongle(s).kt` | ✅ 直接用 |
| USB 权限申请与保持 | `platform/usbbt/UsbBtPermission.kt` | ✅ 直接用 |
| HCI 初始化、Read BD_ADDR、Set Name、可发现 | `UsbBtController.start(dongle, name, discoverable)` | ✅ 直接用（`StartResult.Started.info.bdAddress` 就是 dongle 地址） |
| LE 广播开/关 | `UsbBtController.startLeAdvertising(advData)` / `stopLeAdvertising()` | ⚠️ 只能给 adv data，**scan response 被写死成空** |
| LE 连接事件 + ACL 收发 | `controller.onLeAcl` / `writeAcl(handle, 0, …)` | ✅ 直接用 |
| ATT/GATT 服务端 | `platform/usbbt/AttGattServer.kt` | ❌ 见下节缺口 |
| 投屏期间关 inquiry 让 2.4G | `UsbBtController.setProjectionActive()` | ✅ 直接用 |
| 单 dongle 独占租约 | `common/UsbDongleLease`（已有 `carplay`/`hicar`） | ⚠️ 需加 `CARLINK` 并接第三处 stop |

## 四、必须补的缺口（关键发现）

`AttGattServer` 是**按 HiCar 的 nearby 协议写死的**，不是通用 GATT 服务端：

1. **只支持 16 位 UUID**：属性表 `Attr(type16, charUuid16)`、`readByType`、特征声明全是 2 字节。CarLink 的服务和两个特征都是 128 位 UUID，服务发现（Read By Group Type / Read By Type）按 128 位走，现在一条都回不出来。
2. **服务表写死** `NearbyGatt.SERVICES`，读写回调写死 `NearbyGattResponder`。CarLink 的语义完全不同（写 JSON 收 ClientInfo、读/ notify 回 Wi-Fi 信息）。
3. **没有 notify/indicate 出口**：CarLink 在收到 ClientInfo 后要 `notifyCharacteristicChanged` 把 ServerConnectionInfo 推给手机；现在只处理对端请求，没有任何主动推送 API，也不记「谁开了 CCCD」。
4. **scan response 写死空**：`LE_SET_SCAN_RESPONSE_DATA` 传的是 `ByteArray(0)`，而 CarLink 的车机名就在 scan response 里（手机靠它显示 "Lynk&Co 820A"）。
5. **MTU 恒回 23**：`LE ACL 缓冲 27 字节` 的注释说明这个上限来自控制器 Read Buffer Size。23 字节 ATT 够跑「所有请求-响应 + prepare/execute 长写」，但要在 4.0.25 上确认它确实走长写而不是要求单包写完。
6. **carId 取值来源要换**：现在从 `Settings.Secure("bluetooth_address")` 读系统适配器 MAC 填进广播 carId。外置模式下手机是照 carId 回连的，必须改成 dongle 的 `bdAddress`，否则手机会去连车机自带蓝牙。

## 五、方案（推荐路线：把 GATT 服务端做成可插拔，双方共用）

### 5.1 结构

```
platform/usbbt/
  UsbBtController.kt          不动
  HciProtocol.kt              不动
  AttServer.kt                ← 由 AttGattServer 重命名改造：通用 ATT 应答机
  GattProfile.kt              ← 新增：属性表 + 读写/CCCD 回调 + notify 接口
  NearbyGattProfile.kt        ← 新增：把现有 NearbyGattResponder 包成 profile（行为不变）
carlink/protocol/
  CarlinkGattProfile.kt       ← 新增：UnionShare 服务表 + ClientInfo/ServerConnInfo 逻辑
  DongleBleDiscovery.kt       ← 新增：与 BleDiscoveryServer 同接口，走 dongle
  BleDiscoveryServer.kt       不动（保留系统蓝牙路径，作为默认/回退）
```

`GattProfile` 大致接口：

```kotlin
interface GattProfile {
    val deviceName: String
    fun attributes(): List<GattAttr>                       // 支持 16 位与 128 位 UUID
    fun onRead(peer: String, attr: GattAttr, offset: Int): ByteArray?   // null = 不可读
    fun onWrite(peer: String, attr: GattAttr, prepared: Boolean, offset: Int, value: ByteArray): Int
    fun onCccdWrite(peer: String, attr: GattAttr, enableNotify: Boolean)
    fun onExecuteWrite(peer: String, execute: Boolean)
}
```

`AttServer` 增加：

- 128 位 UUID 的 Read By Group / Read By Type / 特征声明（0x2803 后跟 16 字节 UUID）
- `fun notify(peer: String, attr: GattAttr, value: ByteArray)`：按 `mtu - 3` 切片，拼 L2CAP CID 4 后交 `UsbBtHost.att.sender`
- CCCD 状态表（哪个 peer 开了哪个特征的通知），供 `notify` 判断该不该发
- MTU 应答改为「按请求与本地上限取小」（先 23 保稳，后续可提到 185）

### 5.2 CarLink 侧适配

`DongleBleDiscovery` 对外暴露与 `BleDiscoveryServer` 完全相同的成员（`start / stop / pauseForActiveSession / resumeAfterSession / restartAdvertise / currentPin / effectiveAuthPin / advertisingRunning / diagnosticSnapshot`），内部：

- adv data：`Flags + 0xFCFB` 的 Service Data（16 字节 payload，沿用现有 `servicePayload` 拼法，ver 2.0/1.5 双档 + serial 轮转）
- scan response：`00000002` Service Data = 车机名（16/17 字节）
- carId 用 `UsbBtController.Info.bdAddress`
- GATT：`CarlinkGattProfile`，把现有 `handleCompleteClientInfo` 里的 JSON 解析、`buildServerConnectionPayload()`、CCCD 判断、writeCache 分片累积整体搬过去
- 60 秒 watchdog / 建链期间不刷广播，这两条策略原样保留

调用方 `CarLinkManager` 只加一层选择：外置开且栈起来了 → `DongleBleDiscovery`，否则 → 原来的 `BleDiscoveryServer`。界面文案按「当前用哪颗蓝牙」显示。

### 5.3 单 dongle 三入口

- `UsbDongleLease` 加 `const val CARLINK = "carlink"`；`MergedApp` 注册 CarLink 的 stop（真正停广播 + 关 GATT）。
- 策略沿用现有语义：进 CarLink 页并启用外置 → `acquire(CARLINK)`，把 HiCar/CarPlay 停掉；进 CarPlay 则反过来。
- 公共设置那个「使用外置蓝牙」开关（`AppSettings.externalBluetooth`）继续做唯一写入点；CarLink 页只显示状态（符合「公共设置单一可写」的既有约定）。

## 六、分阶段实施（每步都可单独验收，不一次性大改）

| 阶段 | 内容 | 验收 | 预估 |
|---|---|---|---|
| 0 | **摸底实验**：用现有 dongle 起栈，广播一条 `0xFCFB` + Service Data，手机用 nRF Connect 扫到；再手工挂一个 128 位服务确认手机能发现 | 手机能扫到车机名与 16 字节 payload | 0.5 天 |
| 1 | `AttGattServer` → `AttServer + GattProfile`，搬 nearby 逻辑为默认 profile，补 128 位 UUID、notify、CCCD 表；`AttGattServerTest` 扩展到 128 位与 notify | HiCar 现有连接行为无回退（真机连一次） | 1 天 |
| 2 | `UsbBtController.startLeAdvertising(adv, scanResponse)` 加参数；补 `CarlinkGattProfile` + `DongleBleDiscovery` | 单测 + 手机上能看到 UnionShare 服务与两个特征 | 1 天 |
| 3 | 接租约、接公共设置、CarLink 页状态展示、投屏期间暂停广播、插拔/开机自启 | 与 HiCar/CarPlay 互切不打架 | 0.5 天 |
| 4 | CarWith 4.0.25 真机全链路：扫到 → 连 GATT → 写 ClientInfo → 拿 Wi-Fi 信息 → 出画面出声；再回归 3.5.6 | 与走系统蓝牙时表现一致 | 0.5–1 天 |

合计 **3.5–4 天**，其中阶段 1 是唯一有回退风险的一步（动 HiCar 已在用的代码）。

## 七、风险与对策

| 风险 | 说明 | 对策 |
|---|---|---|
| 手机要求 LE 加密/绑定 | 现在这套栈没有 LE 配对（只有经典配对）。若某机型连上就发 Security Request 被拒不干活 | 先测 4.0.25；真要求再补 `LE Enable Encryption` + 存 LTK。走系统蓝牙时也没做加密且能连，大概率不需要 |
| MTU 只有 23 | ClientInfo JSON 较长，依赖 prepare/execute 长写；通知只能 20 字节一片 | 先按长写实现；不行再把 MTU 提到 185/247（要看 dongle 的 LE ACL 缓冲，CSR8510 偏小） |
| CSR8510 的 LE 能力 | BT4.0 控制器，只支持 legacy 广播、无 2M PHY | adv 数据控制在 31 字节内即可；现有 payload 拼法本来就是按 legacy 算的 |
| 2.4G 共存 | 广播常驻 + 投屏抢空口 | 沿用「投屏中暂停广播 / 关 inquiry」，再加广播间隔降档 |
| Android 5.1 车机 | USB host 可用，但权限对话框与前台服务在旧系统上的行为不同 | 沿用 HiCar 已有的 `UsbBtPermission` + 自动重连路径，真机验证一次 |
| 系统蓝牙与外置的地址不一致 | 手机会记车机地址，切通道后要重配 | 切换时按现有 `forgetSavedConnections` 的做法清通道相关记录，不改信任库 |

## 八、需要你定的三件事

1. **动机与范围**：CarLink 现在走系统蓝牙是能连的。加外置蓝牙的目的是「系统蓝牙被占/广播失败/共存差时的兜底」，还是准备以后让 CarLink 也走蓝牙经典通道（RFCOMM/L2CAP）？前者只需 BLE 那半套，后者要动用 SDP/RFCOMM，工作量翻倍。
2. **开关归属**：沿用公共设置里那一个「使用外置蓝牙」开关（三入口共用），还是给 CarLink 单开一个？我建议共用，否则 dongle 独占逻辑会出现「两个开关都开」的矛盾。
3. **验收机型**：只在 4.0.25 上验，还是也要把 3.5.6（MIX 4）一起跑一遍外置通道？后者我这边需要你把 MIX 4 接上。
