plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

/**
 * 亿连（EasyConn / CarbitLink）独立入口：与 CarLink 并列的一套接收端。
 *
 * 只做无线：Wi-Fi Direct（车机当 GO）+ mDNS + 蓝牙 RFCOMM 握手 + 10930/10922/10921/10920 会话。
 * 不做热点兜底，也不依赖 CarLink 的任何类。
 */
android {
    namespace = "com.carhub.easyconn"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
        // 权限统一声明在 app Manifest，库模块单独检查时不可见。
        disable += "MissingPermission"
    }
}

dependencies {
    implementation(project(":common"))
    implementation(libs.zxing.core)
    implementation("androidx.core:core-ktx:1.12.0")

    testImplementation("junit:junit:4.13.2")
}
