# 外置蓝牙公共管理器（ExternalBtHub）改造方案

> 目标：把「谁在用外置蓝牙 dongle」这件事收进一个公共工具类里统一管，HiCar / CarPlay / CarLink 三个入口不再各自抢 USB 接口；切换入口时由管理器负责把上一侧真正停掉、释放接口。
> 本文只是方案，未改任何代码。

## 一、现状（读代码得到的事实）

### 1. 已有的一半：`common/.../UsbDongleLease.kt`

已经是一份进程内单例租约，做了三件事：

- 三侧各注册一个「怎么真停掉我」的回调：`register(CARPLAY/HICAR/CARLINK, stop)`；
- 谁要用 dongle 谁 `acquire(who)`，会把另一侧的回调放到子线程跑掉、`join` 最多 3s、再睡 400ms 让 USB core 冷静；
- `release(who)` 只有持有者自己能还。

注册点：`MergedApp`（HiCar、CarLink）、`diplay/.../LiteApp`（CarPlay）。

### 2. 缺口：离开入口时没人释放

| 入口 | 进入时 | 离开（回首页/退出）时 |
| --- | --- | --- |
| HiCar `openhc/MainActivity` | 由用户点「启用」或插拔自启拉起 `UsbBluetooth.start()` | 无任何 stop；只有用户手动点「停止」才停 |
| CarPlay `diplay/MainActivity` | `UsbBtStandby.start()`（standby 常驻广播） | `onDestroy` 里按条件 `UsbBtStandby.stop()`，但正常「回首页」只是 Activity 退到后台，不一定 `onDestroy` |
| CarLink `carlink/ui/MainActivity` | `onResume` → `carLinkManager.ensureStarted()`（内部 `DongleBleDiscovery.start()` → `acquire(CARLINK)`） | `onStop` 只 `removeListener`；「回首页」只是 `finish()`；`CarLinkManager.stop()` 存在但**没人调用** |

也就是说：**只有「下一侧 acquire」时才被动踢掉上一侧**。如果从 CarLink 回首页就停在那里，CarLink 的 dongle 栈（HCI + LE 广播 + ATT 服务端）会一直在跑，占着 USB 接口和 2.4G 空口；此时插拔 dongle、HiCar 自启、CarPlay standby 都会撞上「接口被占」——日志里那句 `打开失败：接口被内核驱动占用（btusb 之类）` 就是这么来的。

### 3. 还有三份重复的「找 dongle / 开 dongle」代码

- CarPlay：`diplay-shared/.../usbbt/UsbBtHost.kt`（自己的 HCI/RFCOMM/iAP2 服务端）
- HiCar：`app/.../usb/UsbBluetooth.kt` + `platform/.../UsbBtController.kt`
- CarLink：`carlink/.../protocol/DongleBleDiscovery.kt` + `platform/.../UsbBtBleEndpoint.kt`

VID/PID 过滤（`0a12:0001`）、`openDevice`、`claimInterface`、初始化序列三处各写一份。

## 二、方案（推荐：方案 A）

### 方案 A：公共管理器统一生命周期，三套协议栈保留各自实现

不清算三套栈（CarPlay 的 iAP2/RFCOMM 与 HiCar 的 HFP/ATT 差异太大，硬合并风险极高），只把**「谁持有、什么时候拿、什么时候放」**收进一个公共类。

#### 1. 新增 `common/.../ExternalBtHub.kt`

```kotlin
object ExternalBtHub {
    enum class Entry { HICAR, CARPLAY, CARLINK }

    class Side(
        val entry: Entry,
        val start: (Context) -> Boolean,  // 真把这一侧栈拉起来
        val stop: () -> Unit,             // 真把这一侧栈停掉、释放 USB 接口
        val isRunning: () -> Boolean,
    )

    fun register(side: Side)                       // Application 启动时注册（取代 register(who, stop)）
    fun enter(entry: Entry)                        // 入口 Activity onCreate/onResume：抢租约 + 停掉别人 + start
    fun leave(entry: Entry)                        // 入口真离开：stop + release
    fun onHomeShown()                              // HubActivity.onResume：把除「待机 owner」外的持有者停掉并释放
    fun standbyOwner(): Entry?                     // 首页由谁待机广播（见待确认项）
    val owner: Entry?
    fun describe(): String
}
```

内部状态机与互斥：

```
IDLE ──enter(A)──> 若 owner=B：stop(B)〔子线程 + join 3s + settle 400ms〕→ HOLDING(A)
HOLDING(A) ──leave(A)──> IDLE（stop(A) + release）
HOLDING(A) ──enter(B)──> 交接（同上）
```

要点：

- **串行化**：整个 `enter/leave` 走一把锁 + 单线程 executor，避免两个入口同时进来各停一次。
- **交接超时兜底**：`stop()` 超 3s 就打日志强行走下去，并记「上一侧可能没停干净」；紧接着的 `openDevice` 返回 null 时按 300ms 间隔重试 3 次（这几次重试比现在的单次 `sleep(400)` 更抗内核延迟）。
- **单一真值**：`owner` 只由这个类改，三侧谁都不许自己判断「现在轮到我了吗」。
- 现有 `UsbDongleLease` 保留成薄壳（`acquire/release` 转调 `ExternalBtHub`），避免一次性改三侧调用点导致回归。

#### 2. 生命周期接线（这是解决「切走了还占着」的关键）

| 位置 | 改动 |
| --- | --- |
| `HubActivity.onResume()` | 调 `ExternalBtHub.onHomeShown()`：上一侧停栈 + 释放（首页要保留待机广播的话见待确认项） |
| HiCar `MainActivity.onResume()` | `ExternalBtHub.enter(HICAR)`（仅当外置蓝牙开关打开；原来「用户没点启用就不自动拉」的语义保留在 `start` 回调里） |
| HiCar `MainActivity.onDestroy()` | `ExternalBtHub.leave(HICAR)` |
| CarPlay `MainActivity.onResume()` | `ExternalBtHub.enter(CARPLAY)` |
| CarPlay `MainActivity.onDestroy()` | `ExternalBtHub.leave(CARPLAY)` |
| CarLink `MainActivity.onResume()` | `ExternalBtHub.enter(CARLINK)`，内部再调 `carLinkManager.ensureStarted()` |
| CarLink `MainActivity.onStop()`/`onDestroy()` | `ExternalBtHub.leave(CARLINK)` → 内部 `carLinkManager.stop()` + `DongleBleDiscovery.stop()`（现在 `stop()` 根本没人调，这是主要 bug） |

说明：`leave` 不只挂在 `onDestroy`，因为「回首页」是 `finish()`，老车机上 `onDestroy` 不一定及时；`onHomeShown()` 是第二道保险。

#### 3. 把「找 dongle」也收进公共层（可选，第二阶段）

在 `common` 里加 `UsbDongleFinder`（VID/PID 过滤、权限申请、`openDevice` 重试），三侧只拿「已打开好的 UsbDevice + 接口号」。这一步不改协议栈，但能消掉三份重复的枚举代码，也让「谁在用」的判断只有一处。

#### 4. 诊断

`ExternalBtHub` 统一打日志：`dongle 使用权 HiCar → CarLink（上一侧 stop 用时 320ms）`、`交接失败：CarPlay stop 超时`。CarLink 页面底部那行「BLE：外置蓝牙」改成读 `ExternalBtHub.describe()`，车主一眼能看到现在谁占着。

### 方案 B：把 USB/HCI 层做成公共 dongle 服务，三侧只做协议

把 `platform` 的 `UsbBtController` + `AttGattServer` 抽成一个「dongle 服务」，CarPlay 侧也改用它（`UsbBtHost` 里的 HCI/RFCOMM 部分重写到这套上）。

- 优点：真正一份 USB 栈，物理上不可能抢占。
- 代价：CarPlay 的 iAP2/RFCOMM/L2CAP 全部要迁到新 API，`diplay-shared` 里 6 个文件大改，回归面覆盖 CarPlay 全链路（配对、认证、投屏、音频）。按之前的经验，这块一动就容易出现「单独装能用、合并包不行」。
- 结论：不建议现在做，等方案 A 稳定后再评估。

## 三、改动清单（方案 A）

| 文件 | 改动 |
| --- | --- |
| `common/.../ExternalBtHub.kt` | 新增：单例管理器 + 状态机 + 串行 executor + 日志 |
| `common/.../UsbDongleLease.kt` | 改成薄壳，转调 `ExternalBtHub` |
| `app/.../MergedApp.kt` | 注册 HiCar/CarLink 两侧 `Side(start/stop/isRunning)` |
| `diplay/.../LiteApp.kt` | 注册 CarPlay 侧 `Side` |
| `app/.../hub/HubActivity.kt` | `onResume` → `onHomeShown()` |
| `app/.../MainActivity.kt`（HiCar） | `onResume` enter、`onDestroy` leave |
| `diplay/.../lite/MainActivity.kt` | `onResume` enter、`onDestroy` leave（去掉现在分散的 `UsbBtStandby.stop()` 判断） |
| `carlink/.../ui/MainActivity.kt` | `onResume` enter、`onStop`/`onDestroy` leave（新增，这是修 bug 的关键） |
| `carlink/.../protocol/DongleBleDiscovery.kt` | 去掉自己 `acquire/release`，改由 Hub 统一（保留内部 stop 逻辑） |
| `CHANGELOG.md` / `README.md` | 记录「外置蓝牙统一由公共管理器接管」 |

不改：任何协议实现、CarPlay 的 iAP2、CarLink 的 ICC0A 通路、UI 样式。

## 四、风险

1. **首页待机广播**：现在 HiCar 插上 dongle 会自动拉栈，手机从首页直接连 HiCar 是通的；`onHomeShown()` 一刀切释放会砍掉这个能力 → 见待确认项。
2. **Activity 重建**：CarPlay 投屏时 Activity 可能被重建，`onDestroy → leave` 会误停正在用的会话。处理：`leave` 只在 `isFinishing` 或「回首页」标记下执行，重建路径不 leave（CarPlay 现有代码里已有 `isChangingConfigurations` 一类的判断，沿用它）。
3. **交接期间的空窗**：stop 到 start 之间有 400ms～1s 没有 dongle 在工作，手机侧可能看到一次广播消失（CarLink 的 60s 看门狗能兜住）。

## 五、待确认（需要你定）

1. **首页（Hub）要不要保留一路待机广播？**
   - A1：保留 HiCar 待机（现状最接近，手机从首页能直接连 HiCar/CarPlay 之外的路径不变）
   - A2：保留 CarPlay 待机
   - A3：首页谁都不占，必须先进某个入口才有广播（最干净，但手机主动连要先进入口）
2. 方案 A 直接实施，还是先只修 CarLink 那一段「离开不停栈」的 bug？
