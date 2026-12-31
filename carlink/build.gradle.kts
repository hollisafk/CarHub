plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

/**
 * 领克/吉利 CarLink 接收端（原 D:\CarLink legacy-api22 单应用工程），作为合并版里的第三套接收端。
 *
 * 只做无线：BLE 引导 + Wi-Fi P2P/投屏 + 音频与触控回传，不碰 USB/AOA 有线通路。
 * 作为合并版里的一个功能域处理：
 * - 不再有自己的 applicationId / 启动图标，入口统一收在 Hub；
 * - minSdk 跟着合并版走 16（合并版要能装到安卓 4.1 车机上），
 *   CarLink 本身用到 API 21/22 的能力，入口在 Hub 里按 SDK_INT 判断，低于 22 不进；
 * - 主题/配色慢慢改走 common 的 Brand / ThemePrefs，和 HiCar、CarPlay 两侧统一深浅。
 */
android {
    namespace = "com.lynkco.carlink"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("proguard-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // library 模块的 BuildConfig 没有 VERSION_NAME/VERSION_CODE，这四处界面/日志要用，
        // 显式补上（值跟 CarLink 自己那份 legacy-api22 版本对齐，合并版整体版本看 Hub）。
        buildConfigField("String", "VERSION_NAME", "\"0.1.3-legacy22-carhub\"")
        buildConfigField("int", "VERSION_CODE", "14")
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
    // 外置 USB 蓝牙（BLE 广播 + 裸 ATT/GATT 服务端）走合并版自建的 HCI 栈。
    implementation(project(":platform"))

    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.media:media:1.6.0")

    // 车机厂商私有 API（ECARX），只在车机 ROM 上存在，编译期用桩 jar。
    compileOnly(files("stubs/ecarx.adapterapi.jar"))

    testImplementation("junit:junit:4.13.2")
}
