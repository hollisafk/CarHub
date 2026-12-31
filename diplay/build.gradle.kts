plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// DiPlay Lite 原本是独立 application 模块；合并进 OpenHC 后改成 library，
// 保留自己的 namespace / R / manifest 组件，入口 Activity 由合并版 Hub 拉起。
// 原生库（usb_host_compat / lwip_ncm_relay / opus）本来就是预编译 .so 放在 jniLibs，不需要 NDK。
android {
    namespace = "com.shilapi.diplay.lite"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = 16
        // 原构建脚本里有三个 BuildConfig 常量，代码里直接读，改成 library 后照样要生成。
        buildConfigField("String", "GITEE_LOG_TOKEN", "\"\"")
        buildConfigField("boolean", "WIRED_NCM_GUARD_ENABLED", "false")
        buildConfigField("boolean", "FE6_ROOT_PROBE", "true")
        // library 的 BuildConfig 不会自动生成 VERSION_*/APPLICATION_ID；DiPlay 代码里要用，
        // 这里按合并包的实际情况补上（包名/版本号必须和 app 模块一致）。
        buildConfigField("String", "APPLICATION_ID", "\"io.github.gcbond.openhc\"")
        buildConfigField("String", "VERSION_NAME", "\"0.4.7-openhc-diplay\"")
        buildConfigField("int", "VERSION_CODE", "337")
        // 合并包里 DiPlay 不再是独立包，应用内“检查更新”会把整包换掉，所以关掉。
        buildConfigField("boolean", "MERGED_BUILD", "true")
    }

    buildFeatures {
        buildConfig = true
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
        checkReleaseBuilds = false
        // 权限唯一真值在 app/src/main/AndroidManifest.xml，库模块单独 lint 时看不到合并结果；
        // 完整权限检查由 app 的 lint 负责。
        disable += "MissingPermission"
    }
}

dependencies {
    implementation(project(":diplay-shared"))
    implementation(project(":common"))
}
