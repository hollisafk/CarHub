# CarHub

CarHub 是面向 Android 车机的 **HiCar / CarPlay / CarLink / 亿连接收端**，将四套接收功能整合在同一个安装包中。应用包名为 `com.carhub.link`，最低安装版本为 Android 4.1（API 16）。

> CarHub 是社区衍生与整合项目，并非 Apple、华为、OpenHC、DiPlay、领克、吉利或任何车企的官方产品，也未获得其认可。CarPlay、HiCar、CarLink 及相关商标归其各自权利人所有。

**当前 Release：v1.0.3（构建号 4）** · 最新版本新增应用内自动更新、统一 CarHub 品牌与四端顶栏，并增强亿连接收的断流恢复。

## 来源与许可

CarHub 由四套接收端整合而来，各自来源如下：

| 接收端 | 来源 | 在 CarHub 中的形态 | 许可 |
| --- | --- | --- | --- |
| HiCar | [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) `android4-support` 分支，同步基线 `0.3.9-android4`（上游 `280e052`） | `app`、`core:*`、`platform` 等模块 | GPL-3.0 |
| CarPlay | [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay) | `diplay`、`diplay-shared` 模块 | GPL-3.0 |
| CarLink（安卓手机互联） | [Bigcaibird/lynkco-carlink](https://github.com/Bigcaibird/lynkco-carlink)（领克 820A ICCOA 2.0/3.0 无线手机互联；原 `legacy-api22` 工程，包名 `com.lynkco.carlink`） | `carlink` 库模块，1.0.2 并入合并版；1.0.7–1.0.19 补齐 CarWith 4.x 音视频通路 | [CC BY-NC-SA 4.0](carlink/LICENSE)（仅非商业使用，须署名并以相同方式共享） |
| 亿连（EasyConn / CarbitLink） | 本仓库按抓包自行实现，无上游代码；依据见 [协议自研评估](docs/yilian-protocol-selfbuild-plan.md) | `easyconn` 模块，1.0.2 并入合并版 | GPL-3.0-only |

其中 `carlink` 模块沿用上游 **CC BY-NC-SA 4.0**，不随合并改为 GPL-3.0；其余代码采用 [GPL-3.0-only](LICENSE)。两者许可条款不同，分发或二次开发时请分别遵守。本仓库负责将四套接收端整合为一个应用，并维护 CarHub 自身的构建、界面与兼容性改动，上游原有版权与许可声明按项目要求保留。具体的 OpenHC 衍生修改见 [FORK_NOTES.md](FORK_NOTES.md)；移植代码与第三方依赖声明见 [第三方声明](docs/THIRD_PARTY_NOTICES.md)。

## 功能概览

- 在同一应用中使用 HiCar、CarPlay、CarLink 与亿连四套接收功能，首页可选其一，同一时刻只开一个。
- HiCar 支持有线与无线连接；包含车机端投屏、音频与输入相关功能。
- CarPlay 支持兼容设备上的有线与无线连接。
- CarLink（安卓手机互联，ICCOA 接收端）只走无线（BLE + Wi-Fi P2P），需 Android 5.1（API 22）及以上车机。
- 亿连（小米 CarWith / 亿连驾驶助手）支持扫码连接（车机 Wi-Fi Direct GO，2.4G/5G 切换）与热点连接；**车机端不依赖蓝牙，但小米 CarWith 要求手机先连任意蓝牙设备（蓝牙耳机、音箱等均可），再选「扫码连接」**。
- 支持兼容设备上的外置 USB 蓝牙连接方案，HiCar / CarPlay / CarLink 可共用首页公共设置里的「外置蓝牙」开关；适配能力取决于车机、USB 接口与蓝牙适配器。
- 提供面向车机使用的界面与连接设置，深/浅主题四端统一。
- 支持从 GitHub Releases 检查更新：可手动检查，也可每 24 小时静默检查；直连 GitHub 超时后自动尝试镜像，并校验包名、签名证书、构建号和 SHA-256。
- 自动协调 HiCar、CarPlay、CarLink 与亿连之间的蓝牙广播、热点和 Wi-Fi P2P 资源，减少切换接收端时的无线资源抢占。
- 亿连支持意外断流后关闭旧辅助通道并自动回到扫码页重新建立会话。

具体功能和硬件兼容性以实际设备测试为准。最低 Android 版本表示安装门槛，不代表所有 Android 4.1 及以上设备均已验证。

## 下载与安装

从[本仓库 Releases](https://github.com/hollisafk/CarHub/releases/latest)下载 APK。切换自 OpenHC、DiPlay、CarLink 独立包或其他签名不同的版本时，需要先卸载旧应用；卸载会清除旧应用本地数据。同签名的 CarHub 后续版本可直接覆盖安装（构建号须高于已安装版本，降级安装需先卸载）。

安装后按界面提示选择并启动所需的接收功能，并在系统弹窗中授予相应权限。连接方式及配对流程请以应用内提示为准。

## 兼容性与已验证设备

- 安装最低要求：Android 4.1（API 16）。不同 Android 版本、车机固件和外设可能影响运行结果。
- v1.0.0 已在 Android 9（API 28）车机上检查界面与 HiCar 连接流程；无线快速回连曾与 HUAWEI Mate 30 Pro 5G 建立会话并收到设备数据。
- 以上验证不代表其他车机、手机、CarPlay 设备或连接方式均兼容。外置 USB 蓝牙也不保证任意型号适用。

如遇连接问题，请在[Issues](https://github.com/hollisafk/CarHub/issues)提供车机型号与 Android 版本、手机型号与系统版本、连接方式、复现步骤及必要日志。请先移除日志中的个人信息、配对数据和其他敏感内容。

## 从源码构建

需要 JDK 17 和 Android SDK（CI 使用 Android SDK 36）。在项目根目录执行：

```sh
./gradlew --console=plain check assembleDebug
```

调试 APK 输出在 `app/build/outputs/apk/debug/`。配对身份材料与发布签名配置不应提交到仓库；本地构建配置示例见 [`docs/identity.example.json`](docs/identity.example.json)、[`SECURITY.md`](SECURITY.md) 和应用构建脚本。

## 致谢

感谢三套接收端上游及社区的作者与贡献者：

- [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) —— HiCar 接收端及安卓 4.x 兼容适配；
- [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay) —— CarPlay 接收端及其协议实现；
- [Bigcaibird/lynkco-carlink](https://github.com/Bigcaibird/lynkco-carlink) 及其作者 Bigcaibird —— 领克/吉利 CarLink（ICCOA 2.0/3.0）无线手机互联接收端。

也感谢 OpenHarmony（设备认证移植）、Bouncy Castle、ZXing、Linux `btrtl` 固件等开源社区贡献，具体清单见[第三方声明](docs/THIRD_PARTY_NOTICES.md)与[固件说明](diplay-shared/src/main/java/com/shilapi/xcertplay/usbbt/FIRMWARE.md)。
