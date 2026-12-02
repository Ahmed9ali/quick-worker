package com.onyx.browser.ui.browser

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.onyx.browser.R
import com.onyx.browser.data.model.TabItem
import com.onyx.browser.data.preferences.BrowserPreferences
import com.onyx.browser.databinding.ActivityMainBinding
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * Handles smooth, physics-driven horizontal slide gestures on the browser search/address bar
 * during WebView browsing to transition seamlessly between the previous (back) and next (front)
 * tabs in the active tab strip.
 *
 * Uses a synchronized dual-pane slide (live outgoing WebView + hardware-composited incoming tab
 * preview) with velocity-matched ease-out completion and a frame-synced crossfade handoff so
 * tab transitions glide smoothly with zero visual jumps or blank flashes.
 */
class AddressBarSwipeController(
    private val binding: ActivityMainBinding,
    private val tabManager: TabCoordinator,
    private val isSearchMode: () -> Boolean,
    private val hasCustomVideoView: () -> Boolean,
    private val onSwitchToTab: (TabItem) -> Unit
) {
    private val context = binding.root.context
    private val density = binding.root.resources.displayMetrics.density
    private val viewConfig = ViewConfiguration.get(context)
    private val touchSlop = viewConfig.scaledTouchSlop.toFloat()
    private val minFlingVelocity = (viewConfig.scaledMinimumFlingVelocity * 2.2f).coerceAtLeast(320f * density)
    private val minCommitDistancePx = 56f * density
    private val minFlingDistancePx = 22f * density
    private val pageGapPx = 12f * density
    private val maxEdgeRubberBandPx = 42f * density
    private val edgeRubberResistancePx = 140f * density
    private val maxBarShiftPx = 44f * density

    // Smooth quintic-like ease-out curve (crisp launch, buttery deceleration settle)
    private val smoothOutInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val quickOutInterpolator = PathInterpolator(0.2f, 0f, 0f, 1f)

    private var downRawX = 0f
    private var downRawY = 0f
    private var isDraggingHorizontally = false
    private var isTrackingGesture = false
    private var hasCrossedThresholdHaptic = false
    private var velocityTracker: VelocityTracker? = null

    private var activeSlideAnimator: ValueAnimator? = null
    private var activeFadeAnimator: ValueAnimator? = null
    private var incomingPreviewView: FrameLayout? = null
    private var previewTabId: String? = null
    private var previewDirectionSign: Int = 0 // -1 = next (from right), +1 = prev (from left)
    private var pendingSwitchTab: TabItem? = null

    val isSwiping: Boolean
        get() = isDraggingHorizontally

    private val viewportHost: FrameLayout?
        get() = binding.swipeRefreshLayout.parent as? FrameLayout

    private val slidingPageView: View
        get() = binding.swipeRefreshLayout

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
        cancelRunningAnimations(commitPendingTab = false)
        slidingPageView.translationX = 0f
        slidingPageView.scaleX = 1f
        slidingPageView.scaleY = 1f
        slidingPageView.alpha = 1f
        binding.webViewContainer.translationX = 0f
        binding.searchBarContainer.animate().cancel()
        binding.searchBarContainer.translationX = 0f
        binding.searchBarContainer.alpha = 1f
        removeIncomingPreview()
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
                // If the user starts a rapid second swipe while the previous transition is settling,
                // finalize the pending swap cleanly right away so rapid swiping feels instantaneous.
                if (activeSlideAnimator != null || activeFadeAnimator != null || incomingPreviewView != null) {
                    cancelRunningAnimations(commitPendingTab = true)
                    restorePageRestProperties()
                    removeIncomingPreview()
                }

                downRawX = event.rawX
                downRawY = event.rawY
                isTrackingGesture = true
                isDraggingHorizontally = false
                hasCrossedThresholdHaptic = false

                recycleVelocityTracker()
                velocityTracker = VelocityTracker.obtain().apply {
                    addMovement(obtainRawEvent(event))
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isTrackingGesture) return false

                val rawEvent = obtainRawEvent(event)
                velocityTracker?.addMovement(rawEvent)
                rawEvent.recycle()

                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY

                if (!isDraggingHorizontally) {
                    if (abs(dy) > touchSlop * 1.6f && abs(dy) > abs(dx)) {
                        isTrackingGesture = false
                        recycleVelocityTracker()
                        return false
                    }
                    if (abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                        isDraggingHorizontally = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        binding.searchBarContainer.animate().cancel()
                        cancelRunningAnimations(commitPendingTab = false)

                        // Cancel pending tap/focus/long-press on touched child (e.g. EditText)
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

                applyLiveDrag(dx)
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

    private fun getViewportWidth(): Float {
        val w = viewportHost?.width?.takeIf { it > 0 }
            ?: slidingPageView.width.takeIf { it > 0 }
            ?: binding.root.width.takeIf { it > 0 }
            ?: (360f * density).roundToInt()
        return w.toFloat()
    }

    private fun getCommitThresholdPx(): Float {
        return (getViewportWidth() * 0.22f).coerceAtLeast(minCommitDistancePx)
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

        // Sliding left (dx < 0) goes to next (front) tab; sliding right (dx > 0) goes to previous (back) tab.
        val targetIndex = if (dx < 0f) currentIndex + 1 else currentIndex - 1
        return tabs.getOrNull(targetIndex)
    }

    private fun applyLiveDrag(dx: Float) {
        val pageWidth = getViewportWidth()
        val stride = pageWidth + pageGapPx
        val commitThreshold = getCommitThresholdPx()
        val neighbor = getNeighborTab(dx)

        if (neighbor != null) {
            val dirSign = if (dx < 0f) -1 else 1
            ensureIncomingPreview(neighbor, dirSign)

            // Smooth near-1:1 horizontal tracking with subtle depth scale dip at mid-drag
            val clampedShift = (dx * 0.92f).coerceIn(-stride, stride)
            val progress = (abs(clampedShift) / pageWidth).coerceIn(0f, 1f)
            val depthDip = 1f - (0.025f * kotlin.math.sin(progress * Math.PI).toFloat())

            slidingPageView.translationX = clampedShift
            slidingPageView.scaleX = depthDip
            slidingPageView.scaleY = depthDip

            incomingPreviewView?.let { preview ->
                val incomingStart = if (dirSign < 0) stride else -stride
                preview.translationX = incomingStart + clampedShift
                val incomingScale = 0.975f + (0.025f * progress)
                preview.scaleX = incomingScale
                preview.scaleY = incomingScale
                preview.alpha = 1f
            }

            // Address bar glides smoothly in sync with gentle crossfade
            val barShift = (dx * 0.22f).coerceIn(-maxBarShiftPx, maxBarShiftPx)
            val barProgress = (abs(dx) / (commitThreshold * 1.4f)).coerceIn(0f, 1f)
            binding.searchBarContainer.translationX = barShift
            binding.searchBarContainer.alpha = 1f - (barProgress * 0.42f)

            if (abs(dx) >= commitThreshold && !hasCrossedThresholdHaptic) {
                hasCrossedThresholdHaptic = true
                binding.searchBarContainer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            } else if (abs(dx) < commitThreshold * 0.72f && hasCrossedThresholdHaptic) {
                hasCrossedThresholdHaptic = false
            }
        } else {
            // No tab in this direction: remove any stale preview and apply smooth asymptotic rubber-band
            if (incomingPreviewView != null) {
                removeIncomingPreview()
            }
            val elasticShift = sign(dx) * maxEdgeRubberBandPx * (1f - exp(-abs(dx) / edgeRubberResistancePx))
            slidingPageView.translationX = elasticShift
            slidingPageView.scaleX = 1f
            slidingPageView.scaleY = 1f

            binding.searchBarContainer.translationX = elasticShift * 0.45f
            binding.searchBarContainer.alpha = 1f
            hasCrossedThresholdHaptic = false
        }
    }

    private fun finishHorizontalSwipe(dx: Float, velocityX: Float) {
        val neighbor = getNeighborTab(dx)
        val commitThreshold = getCommitThresholdPx()
        val isDirectionConsistentFling = abs(dx) >= minFlingDistancePx &&
            abs(velocityX) >= minFlingVelocity &&
            ((dx < 0f && velocityX < 0f) || (dx > 0f && velocityX > 0f))
        val shouldSwitch = neighbor != null && (abs(dx) >= commitThreshold || isDirectionConsistentFling)

        if (shouldSwitch && neighbor != null) {
            if (!hasCrossedThresholdHaptic) {
                binding.searchBarContainer.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            hasCrossedThresholdHaptic = false

            val dirSign = if (dx < 0f) -1 else 1
            ensureIncomingPreview(neighbor, dirSign)
            animateCommitSwitch(neighbor, dirSign, velocityX)
        } else {
            hasCrossedThresholdHaptic = false
            animateBackToRest()
        }
    }

    private fun animateCommitSwitch(targetTab: TabItem, dirSign: Int, velocityX: Float) {
        cancelRunningAnimations(commitPendingTab = false)
        pendingSwitchTab = targetTab

        val pageWidth = getViewportWidth()
        val stride = pageWidth + pageGapPx
        val targetOutgoingX = if (dirSign < 0) -stride else stride

        val startOutgoingX = slidingPageView.translationX
        val startOutgoingScale = slidingPageView.scaleX
        val preview = incomingPreviewView
        val startIncomingX = preview?.translationX ?: -targetOutgoingX
        val startIncomingScale = preview?.scaleX ?: 0.975f
        val startBarX = binding.searchBarContainer.translationX
        val startBarAlpha = binding.searchBarContainer.alpha
        val targetBarOutX = if (dirSign < 0) -maxBarShiftPx else maxBarShiftPx

        // Dynamically scale duration with remaining distance and release fling speed for natural momentum
        val remainingFraction = (abs(targetOutgoingX - startOutgoingX) / stride).coerceIn(0.15f, 1f)
        val speedBoost = (abs(velocityX) / (pageWidth * 4.5f)).coerceIn(0f, 0.42f)
        val durationMs = (245f * remainingFraction * (1f - speedBoost)).roundToInt().coerceIn(145, 255).toLong()

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = smoothOutInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                slidingPageView.translationX = lerp(startOutgoingX, targetOutgoingX, f)
                val outScale = lerp(startOutgoingScale, 0.975f, f)
                slidingPageView.scaleX = outScale
                slidingPageView.scaleY = outScale

                preview?.let { p ->
                    p.translationX = lerp(startIncomingX, 0f, f)
                    val inScale = lerp(startIncomingScale, 1f, f)
                    p.scaleX = inScale
                    p.scaleY = inScale
                }

                // Smoothly finish sliding out the old URL text during the first half
                val barOutF = (f * 1.4f).coerceIn(0f, 1f)
                binding.searchBarContainer.translationX = lerp(startBarX, targetBarOutX, barOutF)
                binding.searchBarContainer.alpha = lerp(startBarAlpha, 0.15f, barOutF)
            }
            addListener(object : AnimatorListenerAdapter() {
                private var wasCancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    wasCancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (activeSlideAnimator === animation) {
                        activeSlideAnimator = null
                    }
                    if (wasCancelled) return

                    val tabToCommit = pendingSwitchTab ?: return
                    pendingSwitchTab = null

                    // Perform the actual tab switch cleanly underneath the settled incoming preview
                    restorePageRestProperties()
                    tabManager.selectTab(tabToCommit)
                    onSwitchToTab(tabToCommit)

                    // Glide the new tab's URL text smoothly into the search bar from the incoming side
                    val incomingBarStart = if (dirSign < 0) 26f * density else -26f * density
                    binding.searchBarContainer.animate().cancel()
                    binding.searchBarContainer.translationX = incomingBarStart
                    binding.searchBarContainer.alpha = 0.2f
                    binding.searchBarContainer.animate()
                        .translationX(0f)
                        .alpha(1f)
                        .setDuration(175L)
                        .setInterpolator(smoothOutInterpolator)
                        .start()

                    // Wait one frame for the newly attached WebView/Home screen to composite, then crossfade away
                    val settledPreview = incomingPreviewView
                    if (settledPreview != null) {
                        settledPreview.postOnAnimation {
                            if (incomingPreviewView !== settledPreview) return@postOnAnimation
                            val fadeOut = ValueAnimator.ofFloat(settledPreview.alpha, 0f).apply {
                                duration = 95L
                                interpolator = quickOutInterpolator
                                addUpdateListener { fa ->
                                    settledPreview.alpha = fa.animatedValue as Float
                                }
                                addListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        if (activeFadeAnimator === animation) {
                                            activeFadeAnimator = null
                                        }
                                        if (incomingPreviewView === settledPreview) {
                                            removeIncomingPreview()
                                        }
                                    }
                                })
                            }
                            activeFadeAnimator = fadeOut
                            fadeOut.start()
                        }
                    }
                }
            })
        }

        activeSlideAnimator = animator
        animator.start()
    }

    private fun animateBackToRest() {
        cancelRunningAnimations(commitPendingTab = false)

        val pageWidth = getViewportWidth()
        val stride = pageWidth + pageGapPx
        val startOutgoingX = slidingPageView.translationX
        val startOutgoingScale = slidingPageView.scaleX
        val preview = incomingPreviewView
        val startIncomingX = preview?.translationX ?: 0f
        val targetIncomingX = if (previewDirectionSign < 0) stride else -stride
        val startBarX = binding.searchBarContainer.translationX
        val startBarAlpha = binding.searchBarContainer.alpha

        if (abs(startOutgoingX) < 0.5f && abs(startBarX) < 0.5f && preview == null) {
            restorePageRestProperties()
            binding.searchBarContainer.translationX = 0f
            binding.searchBarContainer.alpha = 1f
            return
        }

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 210L
            interpolator = smoothOutInterpolator
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                slidingPageView.translationX = lerp(startOutgoingX, 0f, f)
                val s = lerp(startOutgoingScale, 1f, f)
                slidingPageView.scaleX = s
                slidingPageView.scaleY = s

                preview?.let { p ->
                    p.translationX = lerp(startIncomingX, targetIncomingX, f)
                }

                binding.searchBarContainer.translationX = lerp(startBarX, 0f, f)
                binding.searchBarContainer.alpha = lerp(startBarAlpha, 1f, f)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (activeSlideAnimator === animation) {
                        activeSlideAnimator = null
                    }
                    restorePageRestProperties()
                    binding.searchBarContainer.translationX = 0f
                    binding.searchBarContainer.alpha = 1f
                    removeIncomingPreview()
                }
            })
        }

        activeSlideAnimator = animator
        animator.start()
    }

    private fun ensureIncomingPreview(neighbor: TabItem, dirSign: Int) {
        val host = viewportHost ?: return
        if (incomingPreviewView != null && previewTabId == neighbor.id && previewDirectionSign == dirSign) {
            return
        }

        removeIncomingPreview()

        val preview = buildIncomingPreviewView(neighbor)
        val stride = getViewportWidth() + pageGapPx
        preview.translationX = if (dirSign < 0) stride else -stride
        preview.elevation = 6f * density

        host.addView(
            preview,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        incomingPreviewView = preview
        previewTabId = neighbor.id
        previewDirectionSign = dirSign
    }

    private fun buildIncomingPreviewView(tab: TabItem): FrameLayout {
        val isDark = isDarkThemeActive()
        val bgColor = if (isDark) Color.parseColor("#18181B") else Color.parseColor("#F7F8FA")
        val fgColor = if (isDark) Color.parseColor("#E6E6EA") else Color.parseColor("#1C1D22")
        val subFgColor = if (isDark) Color.parseColor("#9A9AA3") else Color.parseColor("#5F6368")

        val container = FrameLayout(context).apply {
            setBackgroundColor(bgColor)
            isClickable = false
            isFocusable = false
        }

        val snapshot: Bitmap? = tabManager.getSnapshot(tab.id)
        if (snapshot != null && !snapshot.isRecycled) {
            val imageView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.MATRIX
                setImageBitmap(snapshot)
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    if (v.width > 0 && v.height > 0 && !snapshot.isRecycled) {
                        val scale = maxOf(
                            v.width.toFloat() / snapshot.width.toFloat(),
                            v.height.toFloat() / snapshot.height.toFloat()
                        )
                        val dx = (v.width - snapshot.width * scale) * 0.5f
                        imageMatrix = Matrix().apply {
                            setScale(scale, scale)
                            postTranslate(dx, 0f)
                        }
                    }
                }
            }
            container.addView(
                imageView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        } else {
            // Clean minimal tab card fallback when no snapshot has been captured yet
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding((32 * density).roundToInt(), 0, (32 * density).roundToInt(), 0)
            }

            val iconBadge = FrameLayout(context).apply {
                val badgeSize = (64 * density).roundToInt()
                layoutParams = LinearLayout.LayoutParams(badgeSize, badgeSize)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (isDark) Color.parseColor("#2A2A30") else Color.parseColor("#E6E9EF"))
                }
            }
            val iconView = ImageView(context).apply {
                val iconSize = (28 * density).roundToInt()
                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                val iconRes = when {
                    tab.isIncognito -> R.drawable.ic_incognito
                    tab.url.isBlank() -> R.drawable.ic_home
                    else -> R.drawable.ic_web
                }
                setImageDrawable(ContextCompat.getDrawable(context, iconRes))
                setColorFilter(fgColor)
            }
            iconBadge.addView(iconView)
            col.addView(iconBadge)

            val titleLabel = TextView(context).apply {
                text = tab.title.ifBlank {
                    if (tab.url.isBlank()) context.getString(R.string.new_tab) else extractHost(tab.url)
                }
                setTextColor(fgColor)
                textSize = 17f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (16 * density).roundToInt()
                }
            }
            col.addView(titleLabel)

            val hostText = extractHost(tab.url)
            if (hostText.isNotBlank() && hostText != titleLabel.text.toString()) {
                val subLabel = TextView(context).apply {
                    text = hostText
                    setTextColor(subFgColor)
                    textSize = 13f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (6 * density).roundToInt()
                    }
                }
                col.addView(subLabel)
            }

            container.addView(
                col,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        return container
    }

    private fun extractHost(url: String): String {
        if (url.isBlank()) return ""
        return try {
            Uri.parse(url).host?.removePrefix("www.") ?: url
        } catch (_: Exception) {
            url
        }
    }

    private fun isDarkThemeActive(): Boolean {
        val prefs = BrowserPreferences.getInstance(context)
        return when (prefs.themeMode) {
            BrowserPreferences.THEME_DARK -> true
            BrowserPreferences.THEME_LIGHT -> false
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun restorePageRestProperties() {
        slidingPageView.translationX = 0f
        slidingPageView.scaleX = 1f
        slidingPageView.scaleY = 1f
        slidingPageView.alpha = 1f
        binding.webViewContainer.translationX = 0f
    }

    private fun removeIncomingPreview() {
        val preview = incomingPreviewView ?: return
        incomingPreviewView = null
        previewTabId = null
        previewDirectionSign = 0
        (preview.parent as? ViewGroup)?.removeView(preview)
    }

    private fun cancelRunningAnimations(commitPendingTab: Boolean) {
        activeFadeAnimator?.cancel()
        activeFadeAnimator = null
        activeSlideAnimator?.cancel()
        activeSlideAnimator = null
        val pending = pendingSwitchTab
        pendingSwitchTab = null
        if (commitPendingTab && pending != null) {
            tabManager.selectTab(pending)
            onSwitchToTab(pending)
        }
    }

    private fun lerp(start: Float, end: Float, fraction: Float): Float {
        return start + (end - start) * fraction
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
