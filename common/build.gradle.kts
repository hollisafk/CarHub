plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// 合并版公共模块：两个接收端（OpenHC / DiPlay）共用的底座。
// 这里只放「语义完全一致、谁用都不会变味」的东西：权限、通知渠道、设备信息、字节/十六进制、日志落盘。
// 协议层各自的日志语义差别太大（OpenHC 单文件轮转、DiPlay 按会话分文件），不下沉到这里。
android {
    namespace = "io.github.gcbond.openhc.common"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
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
    // 两个模块都要做证书/配对相关的 ASN.1 与密码学运算，只保留一份 BouncyCastle。
    // OpenHC 原本用 bcprov-jdk18on 1.79，DiPlay 原本用 bcprov-jdk15on 1.70——包名相同，
    // 同时打进一个 APK 会 duplicate class，这里统一到 jdk18on。
    api(libs.bouncycastle.prov)
    // 图标控件用 androidx 的 PathParser，和 app 侧同一份实现。
    // 版本必须跟 app 分支对齐（1.12.0 的 minSdk 是 14）；用 1.16.0 会把整个包的 minSdk 顶到 21。
    api("androidx.core:core-ktx:1.12.0")
}
