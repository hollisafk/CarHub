package com.carhub.easyconn.ui

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.abs

/**
 * 按视频帧宽高比测量的 SurfaceView，避免 MediaCodec 直接把 1376x848 等手机画面
 * 拉伸塞满车机屏幕。
 *
 * [fillToParent] = true ：以车机屏幕为目标比例铺满（等比放大 + 居中裁剪，不拉伸）。
 * [fillToParent] = false：完整显示整幅画面（等比缩小 + 黑边）。
 *
 * 触摸事件坐标相对 SurfaceView 自身，Activity 按 view 宽高直接换算到帧像素，
 * 两种模式都保持触摸位置与画面一致。
 */
class AspectSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    private val fillToParent: Boolean = true,
) : SurfaceView(context, attrs) {

    private var videoRatio: Float = 0f

    fun setVideoSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val ratio = width.toFloat() / height.toFloat()
        if (abs(ratio - videoRatio) > 0.0001f) {
            videoRatio = ratio
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentW = MeasureSpec.getSize(widthMeasureSpec)
        val parentH = MeasureSpec.getSize(heightMeasureSpec)
        if (videoRatio <= 0f || parentW <= 0 || parentH <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val parentRatio = parentW.toFloat() / parentH.toFloat()
        // 画面比例与车机屏幕基本一致时按车机比例铺满；差距过大（如手机仍回竖屏画面）时
        // 退回完整显示留黑边，避免把画面裁掉大半。
        val aspectDiff = abs(videoRatio - parentRatio) / parentRatio
        val useFill = fillToParent && aspectDiff <= 0.12f
        var targetW: Int
        var targetH: Int
        if (useFill) {
            // cover：以车机屏幕比例为容器，短边方向裁剪，长边方向铺满
            if (videoRatio < parentRatio) {
                targetW = parentW
                targetH = (parentW / videoRatio + 0.5f).toInt()
            } else {
                targetH = parentH
                targetW = (parentH * videoRatio + 0.5f).toInt()
            }
        } else {
            // fit：完整显示画面，留黑边
            if (videoRatio > parentRatio) {
                targetW = parentW
                targetH = (parentW / videoRatio + 0.5f).toInt()
            } else {
                targetH = parentH
                targetW = (parentH * videoRatio + 0.5f).toInt()
            }
        }
        setMeasuredDimension(targetW.coerceAtLeast(1), targetH.coerceAtLeast(1))
    }
}