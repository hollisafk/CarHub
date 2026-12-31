plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// DiPlay 的 xcertplay 协议/传输层（CarPlay 侧），保持独立 library：
// 依赖公共模块、平台底座（共用唯一 VpnService）与 jmdns。
android {
    namespace = "com.shilapi.xcertplay"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = 16
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    lint {
        abortOnError = false
        // 权限统一声明在 app Manifest，库模块单独检查时不可见。
        disable += "MissingPermission"
    }
}

dependencies {
    api(project(":common"))
    // 有线 link-local TUN 与 HiCar 共用 platform 的 WiredVpnService。
    api(project(":platform"))
    // 无线发现（Bonjour/mDNS），仅 CarPlay 侧使用。
    api("org.jmdns:jmdns:3.5.1")
}
