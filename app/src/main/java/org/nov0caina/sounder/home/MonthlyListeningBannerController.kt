package org.nov0caina.sounder.home

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import kotlin.math.abs
import kotlin.math.sign
import org.nov0caina.sounder.ui.MotionPhysics
import org.nov0caina.sounder.ui.animateScaleSpring
import org.nov0caina.sounder.ui.attachSpringTouchFeedback
import org.nov0caina.sounder.ui.cancelScaleSpring

/**
 * Coordinates interactive gestures and lifecycle-safe animations for the monthly listening summary
 * banner inside `CoordinatorAppBarLayout`.
 *
 * Supports:
 * - Tapping the card to open the monthly insights sheet (with spring press feedback).
 * - Tapping the 48dp close button (with haptic feedback) to collapse and snooze.
 * - Horizontal swipe-to-dismiss with 24dp edge exclusion and dominance locking so Android system
 *   back gestures, vertical scrolling, and the `ViewPager2` below remain unaffected.
 * - Reduced-motion fallback when [ValueAnimator.areAnimatorsEnabled] is false.
 */
@SuppressLint("ClickableViewAccessibility")
class MonthlyListeningBannerController(
    private val card: View,
    private val closeButton: View,
    private val onOpenSummary: () -> Unit,
    private val onDismissed: () -> Unit,
) {
    private val viewConfig = ViewConfiguration.get(card.context)
    private val density = card.resources.displayMetrics.density
    private val edgeExclusionPx = EDGE_EXCLUSION_DP * density
    private val touchSlop = viewConfig.scaledTouchSlop
    private val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity.toFloat()
    private val interpolator = FastOutSlowInInterpolator()

    private var heightAnimator: ValueAnimator? = null
    private var translateSpring: SpringAnimation? = null
    private var alphaAnimator: ValueAnimator? = null
    private var velocityTracker: VelocityTracker? = null

    private var downRawX = 0f
    private var downRawY = 0f
    private var ignoreGestureFromEdge = false
    private var isDraggingHorizontally = false
    private var isDismissing = false

    private val touchListener = View.OnTouchListener { v, event ->
        if (isDismissing) return@OnTouchListener true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val screenWidth = v.resources.displayMetrics.widthPixels.toFloat()
                downRawX = event.rawX
                downRawY = event.rawY
                ignoreGestureFromEdge =
                    downRawX < edgeExclusionPx || downRawX > screenWidth - edgeExclusionPx
                isDraggingHorizontally = false
                translateSpring?.cancel()
                alphaAnimator?.cancel()
                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                if (!ignoreGestureFromEdge) {
                    v.animateScaleSpring(
                        MotionPhysics.DEFAULT_SQUISH_SCALE,
                        MotionPhysics.TOUCH_PRESS_SPRING,
                    )
                }
                false
            }
            MotionEvent.ACTION_MOVE -> {
                if (ignoreGestureFromEdge) return@OnTouchListener false
                velocityTracker?.addMovement(event)
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!isDraggingHorizontally) {
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * HORIZONTAL_DOMINANCE_RATIO) {
                        isDraggingHorizontally = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        v.animateScaleSpring(1f, MotionPhysics.TOUCH_RELEASE_SPRING)
                        v.isPressed = false
                    } else if (abs(dy) > touchSlop) {
                        v.animateScaleSpring(1f, MotionPhysics.TOUCH_RELEASE_SPRING)
                        return@OnTouchListener false
                    }
                }
                if (isDraggingHorizontally) {
                    v.translationX = dx
                    val width = v.width.coerceAtLeast(1).toFloat()
                    v.alpha = (1f - (abs(dx) / (width * FADE_DISTANCE_FACTOR))).coerceIn(MIN_DRAG_ALPHA, 1f)
                    true
                } else {
                    false
                }
            }
            MotionEvent.ACTION_UP -> {
                v.animateScaleSpring(1f, MotionPhysics.TOUCH_RELEASE_SPRING)
                val dx = event.rawX - downRawX
                var vx = 0f
                velocityTracker?.let { tracker ->
                    tracker.addMovement(event)
                    tracker.computeCurrentVelocity(1000)
                    vx = tracker.xVelocity
                }
                recycleVelocityTracker()

                if (isDraggingHorizontally) {
                    isDraggingHorizontally = false
                    val width = v.width.coerceAtLeast(1).toFloat()
                    val passedDistance = abs(dx) >= width * DISMISS_THRESHOLD_RATIO
                    val passedFling =
                        abs(vx) >= minFlingVelocity * FLING_VELOCITY_MULTIPLIER &&
                            sign(vx) == sign(dx) &&
                            abs(dx) > touchSlop
                    if (passedDistance || passedFling) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        val direction = if (dx >= 0f) 1f else -1f
                        animateCollapse(slideDirection = direction, notifyDismiss = true)
                    } else {
                        springBackToRest()
                    }
                    true
                } else {
                    false
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                v.animateScaleSpring(1f, MotionPhysics.TOUCH_RELEASE_SPRING)
                recycleVelocityTracker()
                if (isDraggingHorizontally) {
                    isDraggingHorizontally = false
                    springBackToRest()
                }
                false
            }
            else -> false
        }
    }

    init {
        card.setOnTouchListener(touchListener)
        card.setOnClickListener {
            if (!isDismissing && !isDraggingHorizontally) {
                onOpenSummary()
            }
        }
        closeButton.attachSpringTouchFeedback(MotionPhysics.ICON_SQUISH_SCALE)
        closeButton.setOnClickListener { view ->
            if (!isDismissing) {
                view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                animateCollapse(slideDirection = 0f, notifyDismiss = true)
            }
        }
    }

    fun setVisibleImmediate(visible: Boolean) {
        cancelAnimations()
        isDismissing = false
        resetVisualProps()
        card.layoutParams = card.layoutParams.apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        }
        card.isVisible = visible
    }

    fun animateExpand() {
        cancelAnimations()
        isDismissing = false
        if (!ValueAnimator.areAnimatorsEnabled()) {
            setVisibleImmediate(true)
            return
        }
        val parentWidth = (card.parent as? View)?.width?.takeIf { it > 0 }
            ?: card.resources.displayMetrics.widthPixels
        val lp = card.layoutParams as? ViewGroup.MarginLayoutParams
        val horizontalMargins = (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0)
        val availableWidth = (parentWidth - horizontalMargins).coerceAtLeast(1)
        val widthSpec = View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        card.measure(widthSpec, heightSpec)
        val targetHeight = card.measuredHeight.coerceAtLeast(1)

        card.translationX = 0f
        card.alpha = 0f
        card.layoutParams = card.layoutParams.apply { height = 0 }
        card.isVisible = true

        heightAnimator =
            ValueAnimator.ofInt(0, targetHeight).apply {
                duration = EXPAND_DURATION_MS
                this.interpolator = this@MonthlyListeningBannerController.interpolator
                addUpdateListener { anim ->
                    val h = anim.animatedValue as Int
                    card.layoutParams = card.layoutParams.apply { height = h }
                    card.alpha = anim.animatedFraction
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var canceled = false

                        override fun onAnimationCancel(animation: Animator) {
                            canceled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            heightAnimator = null
                            if (!canceled) {
                                resetVisualProps()
                                card.layoutParams = card.layoutParams.apply {
                                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                                }
                                card.isVisible = true
                            }
                        }
                    }
                )
                start()
            }
    }

    fun animateCollapse(slideDirection: Float = 0f, notifyDismiss: Boolean = false) {
        if (!card.isVisible && !isDismissing) {
            if (notifyDismiss) onDismissed()
            return
        }
        cancelAnimations()
        if (!ValueAnimator.areAnimatorsEnabled()) {
            setVisibleImmediate(false)
            if (notifyDismiss) onDismissed()
            return
        }

        isDismissing = true
        val startHeight = card.height.takeIf { it > 0 } ?: card.measuredHeight.coerceAtLeast(1)
        val startAlpha = card.alpha
        val startTranslationX = card.translationX
        val targetTranslationX =
            if (slideDirection != 0f) {
                slideDirection * (card.width.coerceAtLeast(1).toFloat())
            } else {
                0f
            }

        heightAnimator =
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = COLLAPSE_DURATION_MS
                this.interpolator = this@MonthlyListeningBannerController.interpolator
                addUpdateListener { anim ->
                    val t = anim.animatedFraction
                    card.layoutParams = card.layoutParams.apply {
                        height = (startHeight * (1f - t)).toInt().coerceAtLeast(0)
                    }
                    card.alpha = startAlpha * (1f - t)
                    if (slideDirection != 0f) {
                        card.translationX =
                            startTranslationX + (targetTranslationX - startTranslationX) * t
                    }
                }
                addListener(
                    object : AnimatorListenerAdapter() {
                        private var canceled = false

                        override fun onAnimationCancel(animation: Animator) {
                            canceled = true
                        }

                        override fun onAnimationEnd(animation: Animator) {
                            heightAnimator = null
                            isDismissing = false
                            if (!canceled) {
                                card.isVisible = false
                                resetVisualProps()
                                card.layoutParams = card.layoutParams.apply {
                                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                                }
                                if (notifyDismiss) onDismissed()
                            }
                        }
                    }
                )
                start()
            }
    }

    fun detach() {
        cancelAnimations()
        recycleVelocityTracker()
        card.setOnTouchListener(null)
        card.setOnClickListener(null)
        closeButton.setOnTouchListener(null)
        closeButton.setOnClickListener(null)
        card.cancelScaleSpring(resetScale = true)
        closeButton.cancelScaleSpring(resetScale = true)
        resetVisualProps()
    }

    private fun springBackToRest() {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            resetVisualProps()
            return
        }
        val startX = card.translationX
        translateSpring?.cancel()
        translateSpring =
            SpringAnimation(FloatValueHolder(startX)).apply {
                spring = SpringForce(0f)
                    .setStiffness(SpringForce.STIFFNESS_MEDIUM)
                    .setDampingRatio(SpringForce.DAMPING_RATIO_NO_BOUNCY)
                setMinimumVisibleChange(DynamicAnimation.MIN_VISIBLE_CHANGE_PIXELS)
                addUpdateListener { _, value, _ -> card.translationX = value }
                addEndListener { _, canceled, _, _ ->
                    if (!canceled) card.translationX = 0f
                }
                start()
            }
        alphaAnimator?.cancel()
        alphaAnimator =
            ValueAnimator.ofFloat(card.alpha, 1f).apply {
                duration = SNAP_BACK_ALPHA_MS
                addUpdateListener { anim -> card.alpha = anim.animatedValue as Float }
                start()
            }
    }

    private fun cancelAnimations() {
        heightAnimator?.cancel()
        heightAnimator = null
        translateSpring?.cancel()
        translateSpring = null
        alphaAnimator?.cancel()
        alphaAnimator = null
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun resetVisualProps() {
        card.alpha = 1f
        card.translationX = 0f
        card.scaleX = 1f
        card.scaleY = 1f
    }

    private companion object {
        const val EDGE_EXCLUSION_DP = 24f
        const val HORIZONTAL_DOMINANCE_RATIO = 1.5f
        const val DISMISS_THRESHOLD_RATIO = 0.35f
        const val FLING_VELOCITY_MULTIPLIER = 3.5f
        const val FADE_DISTANCE_FACTOR = 0.9f
        const val MIN_DRAG_ALPHA = 0.25f
        const val COLLAPSE_DURATION_MS = 220L
        const val EXPAND_DURATION_MS = 240L
        const val SNAP_BACK_ALPHA_MS = 160L
    }
}
