package com.seamless.interconnection

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import androidx.transition.AutoTransition
import androidx.transition.Transition
import com.google.android.material.transition.MaterialSharedAxis

/**
 * Material 3 动效与触感反馈工具：
 * - 页面切换采用 MaterialSharedAxis(X) 水平轻滑 + 淡入淡出，替代可见性硬切；
 * - 交互控件叠加按压微缩放回弹与轻触觉反馈，保留原生 Ripple 水波纹。
 */
object UiMotion {

    val EMPHASIZED_STANDARD = PathInterpolator(0.2f, 0.0f, 0.0f, 1.0f)
    val EMPHASIZED_DECELERATE = PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f)
    private val RELEASE_SPRING = OvershootInterpolator(1.15f)

    fun createSharedAxisTransition(forward: Boolean): Transition {
        return MaterialSharedAxis(MaterialSharedAxis.X, forward).apply {
            duration = 280L
            interpolator = EMPHASIZED_STANDARD
        }
    }

    fun createSmoothLayoutTransition(durationMs: Long = 220L): Transition {
        return AutoTransition().apply {
            duration = durationMs
            interpolator = EMPHASIZED_STANDARD
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun View.applyTactilePress(pressedScale: Float = 0.97f) {
        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(pressedScale)
                        .scaleY(pressedScale)
                        .setDuration(85L)
                        .setInterpolator(EMPHASIZED_STANDARD)
                        .start()
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL,
                -> {
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(210L)
                        .setInterpolator(RELEASE_SPRING)
                        .start()
                }
            }
            false
        }
    }

    fun View.performLightTapHaptic() {
        performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    fun View.startBreathingPulse(): AnimatorSet {
        stopBreathingPulse()
        val alpha = ObjectAnimator.ofFloat(this, View.ALPHA, 1.0f, 0.32f, 1.0f).apply {
            repeatCount = ValueAnimator.INFINITE
            duration = 1400L
            interpolator = EMPHASIZED_STANDARD
        }
        val scaleX = ObjectAnimator.ofFloat(this, View.SCALE_X, 1.0f, 1.24f, 1.0f).apply {
            repeatCount = ValueAnimator.INFINITE
            duration = 1400L
            interpolator = EMPHASIZED_STANDARD
        }
        val scaleY = ObjectAnimator.ofFloat(this, View.SCALE_Y, 1.0f, 1.24f, 1.0f).apply {
            repeatCount = ValueAnimator.INFINITE
            duration = 1400L
            interpolator = EMPHASIZED_STANDARD
        }
        val set = AnimatorSet().apply {
            playTogether(alpha, scaleX, scaleY)
            start()
        }
        setTag(PULSE_ANIM_TAG_KEY, set)
        return set
    }

    fun View.stopBreathingPulse() {
        val existing = getTag(PULSE_ANIM_TAG_KEY) as? AnimatorSet
        existing?.cancel()
        setTag(PULSE_ANIM_TAG_KEY, null)
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
    }

    // 使用高位自定义 tag id，避免与框架资源冲突
    private const val PULSE_ANIM_TAG_KEY = 0x5345414D
}
