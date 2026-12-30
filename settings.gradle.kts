pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "openhc"

// 协议核心：纯 Kotlin/JVM，不依赖安卓，可在电脑上直接跑测试。按协议分层拆模块。
include(":core:common")
include(":core:nearby")
include(":core:auth")
include(":core:dmsdp")
include(":core:hisight")
// 会话编排：把上面几层串成一次完整连接，并提供基于 java.net 的阻塞 I/O 执行器（纯 JVM）。
include(":core:session")

// 安卓适配层（USB、网络、解码、蓝牙、WiFi）。
include(":platform")

// 应用本体。
include(":app")

// 合并版：CarPlay 接收端（DiPlay Lite）与它的协议层，以及两个接收端共用的底座。
include(":common")
include(":diplay")
include(":diplay-shared")

// 第三套接收端：领克/吉利 CarLink（只做无线：BLE + Wi-Fi P2P 投屏，音频与触控回传）。
include(":carlink")

// 第四套接收端：亿连（EasyConn / CarbitLink），与 CarLink 并列、独立模块。
// 小米 CarWith / 亿连助手扫码 → 车机 Wi-Fi Direct GO → 10930/10922/10921/10920 会话。
include(":easyconn")

// 开发工具：在电脑的 JVM 上直接连真手机跑完整会话（不打进安装包）。
include(":tools:desktop")
// 真机实测用的小工具，不进应用本体。
include(":tools:btprobe")
