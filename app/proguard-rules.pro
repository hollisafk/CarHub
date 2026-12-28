# 合并版（车车互联）R8 规则。
#
# 策略：只做「裁剪 + 优化」，**不混淆**（-dontobfuscate）。
# 原因：这个包要兼容 Android 4.1～7.x 车机，代码里大量走隐藏 API 反射（ConnectivityManager.startTethering、
# BluetoothDevice.isConnected 等）、JNI 按类名+方法名注册（libxcertplay_opus / liblwip_ncm_relay /
# libusb_host_compat），混淆带来的收益远小于「某个入口在某个 OEM 车机上 NoSuchMethodError」的风险。
# 裁剪掉的是三个入口里从未被执行到的类/方法，体积收益已经是大头。

-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# BouncyCastle / JmDNS 有大量可选依赖，缺类不算错
-dontwarn org.bouncycastle.**
-dontwarn javax.jmdns.**
-dontwarn org.slf4j.**

# JNI：Java_包名_类名_方法名 是按名字查找的，混淆/裁剪掉就 NoSuchMethodError。
-keepclasseswithmembernames class com.shilapi.xcertplay.** {
    native <methods>;
}
-keepclasseswithmembernames class io.github.gcbond.openhc.** {
    native <methods>;
}
-keepclasseswithmembernames class com.lynkco.carlink.** {
    native <methods>;
}
-keep class com.shilapi.xcertplay.transport.LegacyUsbHostNative { *; }

# Gson：按字段名反序列化，字段名不能动（这里再保一层，防止后续有人打开混淆）
-keep class io.github.gcbond.openhc.identity.** { *; }
-keep class io.github.gcbond.openhc.settings.PcmFallbackBook** { *; }

# 枚举：values()/valueOf() 常被反射式使用，各入口状态机依赖它
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 清单里声明、由系统反射实例化的组件（Activity/Service/Receiver/Provider）自动保留，
# 这里只补上通过字符串类名动态加载的两个：
-keep class com.lynkco.carlink.ipc.FusionAppsProvider { *; }
-keep class com.lynkco.carlink.cluster.ClusterThemeOverlayView { *; }
