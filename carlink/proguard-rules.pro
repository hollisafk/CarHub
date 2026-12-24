# Keep line numbers for readable diagnostics on Lynk&Co 820A
-keepattributes SourceFile,LineNumberTable,*Annotation*

# Keep our own public components, providers, and enums intact
-keep class com.lynkco.carlink.ipc.FusionAppsProvider { *; }
-keep class com.lynkco.carlink.cluster.ClusterThemeOverlayView { *; }
-keepclassmembers enum com.lynkco.carlink.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Suppress warnings for optional OEM framework classes accessed via reflection
-dontwarn ecarx.**
-dontwarn com.ecarx.**
-dontwarn android.car.**
-dontwarn android.net.IConnectivityManager
