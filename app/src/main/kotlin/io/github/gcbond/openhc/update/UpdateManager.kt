package io.github.gcbond.openhc.update

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import io.github.gcbond.openhc.common.CarHubLog
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内自动更新（GitHub Releases）的总调度。
 *
 * 策略：进首页时静默检查（24 小时一次，设置页可关），发现新版在入口页自动弹窗（立即更新 / 跳过此版本），
 * 设置页的更新卡片同样可用；
 * 下载与安装都由用户点按钮触发，**不自动下载、不静默安装**——投屏中安装会杀掉进程，
 * 车机场景不适合全自动。检查、下载、校验都在同一条后台线程串行执行，状态回调切到主线程。
 */
internal object UpdateManager {

    sealed class State {
        /** 还没检查过，或还没开始。 */
        object Idle : State()
        object Checking : State()
        class UpToDate(val checkedAt: Long) : State()
        class Available(val release: UpdateRelease) : State()
        class Downloading(val release: UpdateRelease, val percent: Int) : State()
        class Ready(val release: UpdateRelease, val apk: File) : State()
        class Failed(val message: String) : State()
    }

    interface Listener {
        fun onUpdateState(state: State)
    }

    private const val TAG = "CarHubUpdate"
    private const val PREFS = "carhub_update"
    private const val KEY_AUTO = "auto_check"
    private const val KEY_LAST_CHECK = "last_check_at"
    private const val KEY_SKIPPED_TAG = "skipped_tag"
    private const val UPDATE_DIR = "update"

    private val busy = AtomicBoolean(false)
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "carhub-update").apply { isDaemon = true }
    }

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var state: State = State.Idle

    /** 本次下载完成后是否自动拉起安装器。 */
    @Volatile
    private var installOnReady = false

    /** 安装被「允许安装未知应用」拦下：用户从系统授权页回来后自动重试拉起安装器。 */
    @Volatile
    private var awaitingInstallPermission = false

    /** 应用启动时调一次（MergedApp.onCreate）。 */
    fun install(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 「进入首页时自动检查更新」（24 小时一次），默认开。 */
    var autoCheck: Boolean
        get() = prefs()?.getBoolean(KEY_AUTO, true) ?: true
        set(value) {
            prefs()?.edit()?.putBoolean(KEY_AUTO, value)?.apply()
        }

    private var lastCheckAt: Long
        get() = prefs()?.getLong(KEY_LAST_CHECK, 0L) ?: 0L
        set(value) {
            prefs()?.edit()?.putLong(KEY_LAST_CHECK, value)?.apply()
        }

    /** 用户点过「跳过此版本」的 tag：同一个版本不再自动弹窗，全新版本仍会提示。 */
    fun skippedTag(): String = prefs()?.getString(KEY_SKIPPED_TAG, null).orEmpty()

    fun isSkipped(tag: String): Boolean = tag.isNotEmpty() && skippedTag() == tag

    fun skipVersion(tag: String) {
        prefs()?.edit()?.putString(KEY_SKIPPED_TAG, tag)?.apply()
    }

    fun state(): State = state

    fun addListener(listener: Listener) {
        if (!listeners.contains(listener)) listeners.add(listener)
        val current = state
        main.post { runCatching { listener.onUpdateState(current) } }
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
    }

    private fun publish(newState: State) {
        state = newState
        main.post {
            for (listener in listeners) {
                runCatching { listener.onUpdateState(newState) }
            }
        }
    }

    /** 进首页时调：距上次检查满 24 小时才真正发请求；失败也记时间，避免断网时每次回首页都白等。 */
    fun autoCheckIfDue() {
        if (appContext == null || !autoCheck) return
        if (busy.get()) return
        when (state) {
            is State.Available, is State.Downloading, is State.Ready -> return
            else -> {}
        }
        val elapsed = System.currentTimeMillis() - lastCheckAt
        if (elapsed in 0 until UpdateConfig.AUTO_CHECK_INTERVAL_MS) return
        check(manual = false)
    }

    /** 检查更新；[manual] 为 true 时会把失败原因显示出来。正在检查或下载时忽略重复调用。 */
    fun check(manual: Boolean) {
        val ctx = appContext ?: return
        if (!busy.compareAndSet(false, true)) return
        if (manual) publish(State.Checking)
        executor.execute {
            try {
                val release = UpdateApi.fetchLatest()
                val newer = UpdateVersion.isNewer(release.versionName, UpdateConfig.currentVersionName)
                CarHubLog.i(
                    CarHubLog.Endpoint.Common,
                    TAG,
                    "检查更新完成：latest=${release.tag} current=${UpdateConfig.currentVersionName} newer=$newer",
                )
                if (newer) {
                    val cached = cachedApk(ctx, release)
                    if (cached != null) publish(State.Ready(release, cached)) else publish(State.Available(release))
                } else {
                    publish(State.UpToDate(System.currentTimeMillis()))
                }
            } catch (e: UpdateCheckException) {
                CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "检查更新失败：${e.userMessage}")
                if (manual) publish(State.Failed(e.userMessage))
            } catch (e: Exception) {
                CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "检查更新异常：${e.javaClass.simpleName}: ${e.message}")
                if (manual) publish(State.Failed("检查更新失败，请稍后重试"))
            } finally {
                lastCheckAt = System.currentTimeMillis()
                busy.set(false)
            }
        }
    }

    /**
     * 下载当前可用的更新包并校验；校验通过后进入 [State.Ready]。
     * [autoInstall] 为 true 时（弹窗「立即更新 / 后台更新」与设置页「下载并安装」），
     * 校验一通过就由本管理器直接拉起系统安装器，哪怕用户已经切到别的页面，下载也不会白等。
     */
    fun download(autoInstall: Boolean = true) {
        val ctx = appContext ?: return
        val release = (state as? State.Available)?.release ?: return
        if (!busy.compareAndSet(false, true)) return
        installOnReady = autoInstall
        publish(State.Downloading(release, 0))
        executor.execute {
            try {
                val dir = File(ctx.filesDir, UPDATE_DIR).apply { mkdirs() }
                val dest = File(dir, "CarHub-${release.tag}.apk")
                var lastPercent = -2
                val result = UpdateDownloader.download(release.apkUrl, dest, release.apkSize) { percent ->
                    if (percent != lastPercent) {
                        lastPercent = percent
                        publish(State.Downloading(release, percent))
                    }
                }
                val file = result.file
                if (file == null) {
                    CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "下载更新包失败：${result.message}")
                    failInstall(result.message)
                    publish(State.Failed(result.message))
                    return@execute
                }
                val verified = UpdateVerifier.verify(ctx, file, release)
                if (!verified.ok) {
                    CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "更新包校验失败：${verified.message}")
                    failInstall(verified.message)
                    publish(State.Failed(verified.message))
                    return@execute
                }
                publish(State.Ready(release, file))
                if (installOnReady) {
                    installOnReady = false
                    main.post { launchInstaller(ctx, file) }
                }
            } catch (e: Exception) {
                CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "下载更新包异常：${e.javaClass.simpleName}: ${e.message}")
                val message = "下载失败：${e.message ?: e.javaClass.simpleName}"
                failInstall(message)
                publish(State.Failed(message))
            } finally {
                busy.set(false)
            }
        }
    }

    /** 拉起系统安装器安装已校验的更新包；返回空串表示已拉起，否则是给用户看的提示。 */
    fun install(activity: Activity): String {
        val ready = state as? State.Ready ?: return "没有待安装的更新包"
        return UpdateInstaller.install(activity, ready.apk, activity)
    }

    /** 用户已经点了更新（前台/后台），下载失败时给一句提示，否则会以为没反应。 */
    private fun failInstall(message: String) {
        if (!installOnReady) return
        installOnReady = false
        val ctx = appContext ?: return
        main.post {
            runCatching { Toast.makeText(ctx, message, Toast.LENGTH_LONG).show() }
        }
    }

    private fun launchInstaller(ctx: Context, file: File) {
        val message = runCatching { UpdateInstaller.install(ctx, file) }
            .getOrElse { e ->
                CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "拉起安装器异常：${e.javaClass.simpleName}: ${e.message}")
                "拉起安装器失败，请手动安装：${file.absolutePath}"
            }
        if (message.isNotEmpty()) {
            awaitInstallPermission(message)
        }
    }

    private fun awaitInstallPermission(message: String) {
        awaitingInstallPermission = true
        CarHubLog.w(CarHubLog.Endpoint.Common, TAG, "安装被拦截：$message")
        val ctx = appContext ?: return
        main.post { runCatching { Toast.makeText(ctx, message, Toast.LENGTH_LONG).show() } }
    }

    /**
     * 首页回到前台时调：如果上次自动安装被「允许安装未知应用」拦下，
     * 用户授权后回来会经由这里自动重试拉起安装器，不用再去设置页点一次。
     */
    fun retryInstallOnResume(activity: Activity) {
        if (!awaitingInstallPermission) return
        val ready = state as? State.Ready ?: return
        awaitingInstallPermission = false
        val message = runCatching { UpdateInstaller.install(activity, ready.apk, activity) }
            .getOrElse { e ->
                "拉起安装器失败，请手动安装：${ready.apk.absolutePath}"
            }
        if (message.isNotEmpty()) awaitInstallPermission(message)
    }

    /** 之前下载并校验过同版本安装包时直接用，不用重复下载；校验不过（文件被删/损坏）时删掉重下。 */
    private fun cachedApk(ctx: Context, release: UpdateRelease): File? {
        val file = File(File(ctx.filesDir, UPDATE_DIR), "CarHub-${release.tag}.apk")
        if (!file.isFile) return null
        val verified = UpdateVerifier.verify(ctx, file, release)
        return if (verified.ok) file else null
    }
}
