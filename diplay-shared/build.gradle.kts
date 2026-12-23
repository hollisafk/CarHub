plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// DiPlay 的 xcertplay 协议/传输层（CarPlay 侧），保持独立 library：
// 只依赖公共模块与 jmdns，不引 OpenHC 的任何东西。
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
    }
}

dependencies {
    api(project(":common"))
    // 无线发现（Bonjour/mDNS），仅 CarPlay 侧使用。
    api("org.jmdns:jmdns:3.5.1")
}
