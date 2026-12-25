# CarHub

CarHub 是面向 Android 车机的 **HiCar / CarPlay / CarLink 接收端**，将三套接收功能整合在同一个安装包中。应用包名为 `com.carhub.link`，最低安装版本为 Android 4.1（API 16）。

> CarHub 是社区衍生与整合项目，并非 Apple、华为、OpenHC、DiPlay、领克、吉利或任何车企的官方产品，也未获得其认可。CarPlay、HiCar、CarLink 及相关商标归其各自权利人所有。

## 上游来源与许可

CarHub 基于以下开源项目整合开发：

| 上游项目 | 在 CarHub 中的来源 | 许可 |
| --- | --- | --- |
| [LinkeZhang/OpenHC](https://github.com/LinkeZhang/OpenHC) | HiCar 接收端；本仓库沿用 `android4-support` 分支，并以 `0.3.9-android4` 为同步基线 | GPL-3.0 |
| [shihabal3amri/DiPlay](https://github.com/shihabal3amri/DiPlay) | CarPlay 接收端及其协议实现 | GPL-3.0 |

本仓库负责将多套接收端整合为一个应用，并维护 CarHub 自身的构建、界面与兼容性改动。上游原有版权与许可声明按项目要求保留。具体的 OpenHC 衍生修改见 [FORK_NOTES.md](FORK_NOTES.md)；依赖及移植代码声明见 [第三方声明](docs/THIRD_PARTY_NOTICES.md)。项目整体采用 [GPL-3.0-only](LICENSE)。

## 功能概览

- 在同一应用中使用 HiCar、CarPlay 与 CarLink 三套接收功能，首页可选其一，同一时刻只开一个。
- HiCar 支持有线与无线连接；包含车机端投屏、音频与输入相关功能。
- CarPlay 支持兼容设备上的有线与无线连接。
- CarLink（安卓手机互联，ICCOA 接收端）只走无线（BLE + Wi-Fi P2P），需 Android 5.1（API 22）及以上车机。
- 支持兼容设备上的外置 USB 蓝牙连接方案，三端可共用首页公共设置里的「外置蓝牙」开关；适配能力取决于车机、USB 接口与蓝牙适配器。
- 提供面向车机使用的界面与连接设置，深/浅主题三端统一。

具体功能和硬件兼容性以实际设备测试为准。最低 Android 版本表示安装门槛，不代表所有 Android 4.1 及以上设备均已验证。

## 下载与安装

从[本仓库 Releases](https://github.com/hollisafk/CarHub/releases/latest)下载 APK。切换自 OpenHC、DiPlay 或其他签名不同的版本时，需要先卸载旧应用；卸载会清除旧应用本地数据。同签名的 CarHub 后续版本可直接覆盖安装。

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

感谢 [OpenHC](https://github.com/LinkeZhang/OpenHC)、[DiPlay](https://github.com/shihabal3amri/DiPlay) 及其贡献者的开源工作。另有移植代码和第三方依赖，详见[第三方声明](docs/THIRD_PARTY_NOTICES.md)。
