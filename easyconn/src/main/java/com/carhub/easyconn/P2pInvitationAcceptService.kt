package com.carhub.easyconn

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log

/**
 * 自动接受 Wi-Fi Direct / 亿连扫码连接时系统弹出的「连接邀请」确认框。
 *
 * 平板作 GO 时，手机 CarWith 主动 connect 会触发 com.android.wifi.dialog 的
 * WifiDialogActivity（标题“连接邀请”，按钮“拒绝/接受”）。Android 15 的
 * WifiP2pManager.addExternalApprover 需要 MANAGE_WIFI_NETWORK_SELECTION 签名权限，
 * 普通应用无法使用；因此这里用无障碍服务监听该弹窗并自动点击“接受”。
 */
class P2pInvitationAcceptService : AccessibilityService() {
    private var lastClickAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "无障碍自动接受服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        val cls = event.className?.toString().orEmpty()
        if (pkg != WIFI_DIALOG_PKG && !cls.contains("WifiDialog")) return
        val root = rootInActiveWindow ?: return
        // 仅在确实出现“连接邀请/接受”时点击，避免误触其它 Wi-Fi 弹窗。
        val acceptNode = findAcceptNode(root) ?: return
        val now = System.currentTimeMillis()
        if (now - lastClickAt < 250) return
        lastClickAt = now
        if (clickNode(acceptNode)) {
            Log.i(TAG, "已自动点击「连接邀请」-> 接受 pkg=$pkg cls=$cls")
        }
    }

    private fun findAcceptNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val texts = listOf("接受", "接受连接", "允许")
        for (text in texts) {
            val list = runCatching { root.findAccessibilityNodeInfosByText(text) }.getOrNull() ?: continue
            for (node in list) {
                if (node == null) continue
                val t = node.text?.toString().orEmpty()
                if (t == text && node.isEnabled) return node
            }
        }
        // 兜底：按资源 id（AlertDialog 默认 positive button 常为 button1）
        val ids = listOf("android:id/button1", "com.android.wifi.dialog:id/accept")
        for (id in ids) {
            val list = runCatching { root.findAccessibilityNodeInfosByViewId(id) }.getOrNull() ?: continue
            list.firstOrNull { it != null && it.isEnabled }?.let { return it }
        }
        return null
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 4) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
            depth++
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        // 点击不生效时按控件中心坐标做手势点击（API24+）
        if (Build.VERSION.SDK_INT >= 24) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                val path = Path().apply { moveTo(rect.exactCenterX(), rect.exactCenterY()) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
                    .build()
                if (dispatchGesture(gesture, null, null)) return true
            }
        }
        return false
    }

    override fun onInterrupt() {
        // no-op
    }

    companion object {
        private const val TAG = "CarHub/P2pAccept"
        const val WIFI_DIALOG_PKG = "com.android.wifi.dialog"
    }
}
