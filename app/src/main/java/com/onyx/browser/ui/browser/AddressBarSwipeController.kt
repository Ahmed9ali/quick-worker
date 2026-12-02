package com.onyx.browser.ui.browser

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import com.onyx.browser.data.model.TabItem
import com.onyx.browser.databinding.ActivityMainBinding
import kotlin.math.abs

/**
 * Handles horizontal slide gestures on the browser address/search bar during WebView browsing
 * to switch smoothly between the previous (back) and next (front) tabs in the active tab strip.
 */
class AddressBarSwipeController(
    private val binding: ActivityMainBinding,
    private val tabManager: TabCoordinator,
    private val isSearchMode: () -> Boolean,
    private val hasCustomVideoView: () -> Boolean,
    private val onSwitchToTab: (TabItem) -> Unit
) {
    private val density = binding.root.resources.displayMetrics.density
    private val viewConfig = ViewConfiguration.get(binding.root.context)
    private val touchSlop = viewConfig.scaledTouchSlop.toFloat()
    private val minFlingVelocity = (viewConfig.scaledMinimumFlingVelocity * 2.5f).coerceAtLeast(350f * density)
    private val commitDistancePx = 54f * density
    private val minFlingDistancePx = 24f * density
    private val maxBarTranslationPx = 68f * density
    private val maxWebTranslationPx = 44f * density
    private val maxEdgeRubberBandPx = 18f * density

    private var downRawX = 0f
    private var downRawY = 0f
    private var isDraggingHorizontally = false
    private var isTrackingGesture = false
    private var hasCrossedThresholdHaptic = false
    private var velocityTracker: VelocityTracker? = null
    private var lastTouchSource: View? = null

    private val decelerateInterpolator = DecelerateInterpolator(1.6f)

    val isSwiping: Boolean
        get() = isDraggingHorizontally

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        val touchListener = View.OnTouchListener { view, event ->
            handleTouch(view, event)
        }
        binding.etUrl.setOnTouchListener(touchListener)
        binding.searchBarContainer.setOnTouchListener(touchListener)
        binding.ivSslLock.setOnTouchListener(touchListener)
        binding.ivIncognitoIndicator.setOnTouchListener(touchListener)
        binding.topBarBox.setOnTouchListener(touchListener)
    }

    fun resetVisualsImmediate() {
        binding.searchBarContainer.animate().cancel()
        binding.webViewContainer.animate().cancel()
        binding.searchBarContainer.translationX = 0f
        binding.searchBarContainer.alpha = 1f
        binding.webViewContainer.translationX = 0f
        isDraggingHorizontally = false
        isTrackingGesture = false
        hasCrossedThresholdHaptic = false
        recycleVelocityTracker()
    }

    private fun canHandleSwipe(): Boolean {
        if (binding.webViewContainer.visibility != View.VISIBLE) return false
        if (binding.homeLayout.root.visibility == View.VISIBLE) return false
        if (binding.searchOverlay.visibility == View.VISIBLE) return false
        if (isSearchMode() || binding.etUrl.hasFocus()) return false
        if (hasCustomVideoView()) return false
        return tabManager.activeTab.value != null
    }

    private fun handleTouch(view: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!canHandleSwipe()) {
                    isTrackingGesture = false
                    isDraggingHorizontally = false
                    return false
                }
                downRawX = event.rawX
                downRawY = event.rawY
                isTrackingGesture = true
                isDraggingHorizontally = false
                hasCrossedThresholdHaptic = false
                lastTouchSource = view

                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain().apply {
                    addMovement(obtainRawEvent(event))
                }
                // Let normal taps proceed if the user doesn't slide horizontally
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isTrackingGesture) return false

                // Track velocity using raw screen coordinates so view translation never skews velocity
                val rawEvent = obtainRawEvent(event)
                velocityTracker?.addMovement(rawEvent)
                rawEvent.recycle()

                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY

                if (!isDraggingHorizontally) {
                    if (abs(dy) > touchSlop * 1.6f && abs(dy) > abs(dx)) {
                        // Clearly a vertical gesture — abort horizontal tracking
                        isTrackingGesture = false
                        recycleVelocityTracker()
                        return false
                    }
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.2f) {
                        isDraggingHorizontally = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        binding.searchBarContainer.animate().cancel()
                        binding.webViewContainer.animate().cancel()

                        // Cancel pressed/focus/long-press state on the touched child (e.g. EditText)
                        val cancelEvent = MotionEvent.obtain(event).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        view.onTouchEvent(cancelEvent)
                        cancelEvent.recycle()
                        view.isPressed = false
                    } else {
                        return false
                    }
                }

                applyDragFeedback(dx)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!isTrackingGesture) return false
                val wasDragging = isDraggingHorizontally
                val dx = event.rawX - downRawX

                var velocityX = 0f
                velocityTracker?.let { vt ->
                    val rawEvent = obtainRawEvent(event)
                    vt.addMovement(rawEvent)
                    rawEvent.recycle()
                    vt.computeCurrentVelocity(1000)
                    velocityX = vt.xVelocity
                }
                recycleVelocityTracker()
                isTrackingGesture = false

                if (!wasDragging) {
                    return false
                }

                finishHorizontalSwipe(dx, velocityX)
                // Clear swiping flag after the current event dispatch cycle so EditText never steals focus
                binding.root.post {
                    isDraggingHorizontally = false
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                val wasDragging = isDraggingHorizontally
                isTrackingGesture = false
                isDraggingHorizontally = false
                hasCrossedThresholdHaptic = false
                recycleVelocityTracker()
                if (wasDragging) {
                    animateBackToRest()
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun obtainRawEvent(event: MotionEvent): MotionEvent {
        return MotionEvent.obtain(event).apply {
            setLocation(event.rawX, event.rawY)
        }
    }

    private fun getNeighborTab(dx: Float): TabItem? {
        val activeTab = tabManager.activeTab.value ?: return null
        val tabs = if (activeTab.isIncognito) {
            tabManager.incognitoTabs.value
        } else {
            tabManager.normalTabs.value
        }
        if (tabs.size <= 1) return null
        val currentIndex = tabs.indexOfFirst { it.id == activeTab.id }
        if (currentIndex == -1) return null

        // Sliding left (dx < 0) advances to the next (front) tab;
        // sliding right (dx > 0) returns to the previous (back) tab.
        val targetIndex = if (dx < 0f) currentIndex + 1 else currentIndex - 1
        return tabs.getOrNull(targetIndex)
    }

    private fun applyDragFeedback(dx: Float) {
        val neighbor = getNeighborTab(dx)
        if (neighbor != null) {
            val barShift = (dx * 0.42f).coerceIn(-maxBarTranslationPx, maxBarTranslationPx)
            val webShift = (dx * 0.18f).coerceIn(-maxWebTranslationPx, maxWebTranslationPx)
            val progress = (abs(dx) / commitDistancePx).coerceIn(0f, 1f)

            binding.searchBarContainer.translationX = barShift
            binding.searchBarContainer.alpha = 1f - (progress * 0.34f)
            binding.webViewContainer.translationX = webShift

            if (abs(dx) >= commitDistancePx && !hasCrossedThresholdHaptic) {
                hasCrossedThresholdHaptic = true
                binding.searchBarContainer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            } else if (abs(dx) < commitDistancePx * 0.75f && hasCrossedThresholdHaptic) {
                hasCrossedThresholdHaptic = false
            }
        } else {
            // Soft elastic rubber-band feedback at the first/last tab boundary
            val rubberBand = (dx * 0.12f).coerceIn(-maxEdgeRubberBandPx, maxEdgeRubberBandPx)
            binding.searchBarContainer.translationX = rubberBand
            binding.searchBarContainer.alpha = 1f
            binding.webViewContainer.translationX = rubberBand * 0.35f
            hasCrossedThresholdHaptic = false
        }
    }

    private fun finishHorizontalSwipe(dx: Float, velocityX: Float) {
        val neighbor = getNeighborTab(dx)
        val isDirectionConsistentFling = abs(dx) >= minFlingDistancePx &&
            abs(velocityX) >= minFlingVelocity &&
            ((dx < 0f && velocityX < 0f) || (dx > 0f && velocityX > 0f))
        val shouldSwitch = neighbor != null && (abs(dx) >= commitDistancePx || isDirectionConsistentFling)

        if (shouldSwitch && neighbor != null) {
            if (!hasCrossedThresholdHaptic) {
                binding.searchBarContainer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            hasCrossedThresholdHaptic = false

            // Incoming direction: advancing to next tab (dx < 0) slides in from right (+);
            // returning to previous tab (dx > 0) slides in from left (-).
            val incomingSign = if (dx < 0f) 1f else -1f
            val incomingBarOffset = incomingSign * 36f * density
            val incomingWebOffset = incomingSign * 26f * density

            tabManager.selectTab(neighbor)
            onSwitchToTab(neighbor)

            binding.searchBarContainer.animate().cancel()
            binding.searchBarContainer.translationX = incomingBarOffset
            binding.searchBarContainer.alpha = 0.65f
            binding.searchBarContainer.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(175L)
                .setInterpolator(decelerateInterpolator)
                .start()

            binding.webViewContainer.animate().cancel()
            binding.webViewContainer.translationX = incomingWebOffset
            binding.webViewContainer.animate()
                .translationX(0f)
                .setDuration(175L)
                .setInterpolator(decelerateInterpolator)
                .start()
        } else {
            hasCrossedThresholdHaptic = false
            animateBackToRest()
        }
    }

    private fun animateBackToRest() {
        binding.searchBarContainer.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(150L)
            .setInterpolator(decelerateInterpolator)
            .start()

        binding.webViewContainer.animate()
            .translationX(0f)
            .setDuration(150L)
            .setInterpolator(decelerateInterpolator)
            .start()
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
