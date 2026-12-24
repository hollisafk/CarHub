package com.lynkco.carlink

import android.app.Application
import com.lynkco.carlink.carlink.CarLinkManager
import com.lynkco.carlink.cluster.ClusterMapController
import com.lynkco.carlink.config.CarLinkPrefs
import com.lynkco.carlink.diagnostics.DiagnosticLogger

/**
 * CarLink 接收端的运行时容器。
 *
 * 曾经是单应用工程里的 `Application` 子类；合进「车机互联」以后进程里只能有一个 Application
 * （[io.github.gcbond.openhc.MergedApp]），所以这里改成普通类，由 MergedApp 启动时调
 * [install] 装配，其余代码继续用 `LynkcoCarLinkApp.app` 取到同一份实例。
 */
class LynkcoCarLinkApp private constructor(private val host: Application) {

    lateinit var prefs: CarLinkPrefs
        private set

    lateinit var carLinkManager: CarLinkManager
        private set

    lateinit var clusterController: ClusterMapController
        private set

    init {
        DiagnosticLogger.init(host)
        prefs = CarLinkPrefs(host)
        carLinkManager = CarLinkManager(host, prefs)
        clusterController = ClusterMapController(host, prefs, carLinkManager)
        carLinkManager.clusterController = clusterController
    }

    /** 需要 Context 的地方（服务、通知、绑定等）用这个。 */
    val context: Application get() = host

    companion object {
        @Volatile
        lateinit var app: LynkcoCarLinkApp
            private set

        /** MergedApp 启动时调用；重复调用返回同一份实例。 */
        @Synchronized
        fun install(application: Application): LynkcoCarLinkApp {
            if (Companion::app.isInitialized) return app
            val created = LynkcoCarLinkApp(application)
            app = created
            return created
        }
    }
}
