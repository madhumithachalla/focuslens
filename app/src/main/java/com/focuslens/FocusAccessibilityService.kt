package com.focuslens

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import kotlinx.coroutines.runBlocking
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Watches which app comes to the front. By default it only reads the app's package name,
 * never what is on the screen. Two opt-in settings change that, and only while turned on:
 * the Chrome social-media block reads the address bar, and YouTube's academic/podcast-only
 * mode reads on-screen text for a keyword check, both held in memory for one comparison
 * and discarded. When a blocked app, feature, or site opens, it shows the matching block
 * screen.
 */
class FocusAccessibilityService : AccessibilityService() {

    private val prefs by lazy { FocusPrefs(this) }
    private val handler = Handler(Looper.getMainLooper())
    private var current: String? = null
    private var lastLaunch = 0L

    // Doom-scroll tracking: counts TYPE_VIEW_SCROLLED events in one continuous streak within
    // a tracked social app. A gap of more than SCROLL_IDLE_GAP_MS resets the streak, this is
    // meant to catch continuous scrolling, not ordinary on-and-off browsing across a session.
    private var streakStart = 0L
    private var lastReminderAt = 0L
    private var scrollStreakPkg: String? = null
    private var lastScrollAt = 0L
    private var lastSwipeCountAt = 0L

    companion object {
        private const val SCROLL_IDLE_GAP_MS = 120_000L

        /** True only while Android has this service connected (diagnostic, read by the Focus tab). */
        @Volatile var connected = false

        /** Last time the service's timer ran (epoch millis). A stale value means Android paused it. */
        @Volatile var lastHeartbeat = 0L

        /** The running service, so the Skip reel button can ask it to move on. */
        @Volatile var instance: FocusAccessibilityService? = null

        /** Filter with: adb logcat -s FocusLens */
        const val TAG = "FocusLens"
        /** A reel counts only after this long on screen. */
        const val REEL_WATCHED_MS = 5_000L
    }

    // Windows that should never change which app we think is open.
    private val ignored = setOf(
        "com.android.systemui", "android", "com.google.android.apps.wellbeing"
    )

    // Re-checks every 10 seconds so a 10 minute pass cannot last forever.
    private var ticks = 0

    private val ticker = object : Runnable {
        override fun run() {
            // Heartbeat: lets the Focus tab tell when the service has stopped running.
            lastHeartbeat = System.currentTimeMillis()
            reelTick()
            // Lockdown: re-check the daily and peak-hour limits at most once a minute, off this thread.
            val svc = this@FocusAccessibilityService
            val nowTick = System.currentTimeMillis()
            if (!LockdownPrefs.enabled(svc)) {
                LockdownState.locked = false
            } else if (nowTick - LockdownState.checkedAt > 60_000L) {
                LockdownState.checkedAt = nowTick
                Thread {
                    val (on, why) = LockdownChecker.evaluate(svc, nowTick)
                    LockdownState.reason = why
                    LockdownState.locked = on
                }.start()
            }
            current?.let { pkg ->
                try {
                    check(pkg)
                } catch (e: Exception) {
                    android.util.Log.e(TAG, "Timed rule check failed for $pkg", e)
                }
            }
            // Every 30 minutes, save any finished days of usage history in the background, so no
            // day is missed when the app isn't opened for a while.
            if (++ticks % 180 == 0) saveHistoryInBackground()
            handler.postDelayed(this, 10_000L)
        }
    }

    // Every 4 seconds, while a tracked social app (SectionDetector.tracked) is in front and
    // the screen is on, note which section is showing and add the elapsed time to it.
    private var lastSampleT = 0L
    private val sampler = object : Runnable {
        override fun run() {
            try {
                sample()
            } catch (e: Exception) {
                lastSampleT = 0L
            }
            handler.postDelayed(this, 4_000L)
        }
    }

    private fun sample() {
        val pkg = current
        if (pkg == null) {
            lastSampleT = 0L
            return
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!power.isInteractive) {
            lastSampleT = 0L
            return
        }
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != pkg) return

        when {
            pkg in SectionDetector.tracked -> sampleSocialApp(pkg, root)
            pkg == BrowserDetector.CHROME -> sampleBrowser(root)
            else -> lastSampleT = 0L
        }
    }

    /** Logs time-in-section as before, plus the two feature-level block rules (Reels/Shorts, academic-only YouTube). */
    private fun sampleSocialApp(pkg: String, root: AccessibilityNodeInfo) {
        blockPkg = pkg
        val now = System.currentTimeMillis()
        val section = SectionDetector.detect(pkg, root, prefs)
        val delta = if (lastSampleT == 0L) 0L else minOf(now - lastSampleT, 8_000L)
        lastSampleT = now
        if (delta > 0) prefs.addSection(pkg, section, delta)
        prefs.setLastSeen(pkg, section, SectionDetector.lastScanCapped)
        if (pkg == SectionDetector.INSTAGRAM || pkg == SectionDetector.YOUTUBE) {
            android.util.Log.d(TAG, "$pkg section=$section capped=${SectionDetector.lastScanCapped} " +
                "feature=${SectionDetector.feedFeature[pkg]} blocked=${prefs.isSectionBlocked(pkg, SectionDetector.feedFeature[pkg] ?: "")} " +
                "connected=$connected")
        }
        if (pkg == SectionDetector.INSTAGRAM) lastReelsSection = section
        // The Reels switch is checked first, by its own rule, so no other rule can skip it.
        // Reels, per app and per switch under Focus → Feature blocking.
        // With a daily reel limit: Reels stay open until the limit, then a card (no kick-out).
        // Without a limit: a switched-on Reels section gets the restricted card with Back.
        // Reels inside the feed are covered only when there is no limit.
        val feature = SectionDetector.feedFeature[pkg]
        val switchOn = feature != null && prefs.isSectionBlocked(pkg, feature)
        val reelCap = if (pkg == SectionDetector.INSTAGRAM) prefs.reelLimit() else 0
        // Guard rail 1: with the Reels switch on, Reels is blocked every time it is on screen.
        // Guard rail 2: once today's reel limit is used up, Reels is blocked for the rest of the day.
        // Both are decided on every check, so a block cannot stop firing after a while.
        // Once today's reel cap is used up, Reels is blocked for 12 hours from that moment.
        val overReelCap = pkg == SectionDetector.INSTAGRAM && reelCap > 0 && prefs.reelsToday() >= reelCap
        if (overReelCap && now >= prefs.reelLockUntil()) prefs.setReelLockUntil(now + LIMIT_LOCK_MS)
        val reelsLimitHit = pkg == SectionDetector.INSTAGRAM && section == "Reels" && overReelCap &&
            now < prefs.reelLockUntil()
        if ((switchOn && section == feature) || reelsLimitHit) {
            ReelPlaceholder.clearFull(this)
            ReelPlaceholder.clearRects(this)
            ReelPlaceholder.clearCounter(this)
            ReelPlaceholder.clearBanner(this)
            val blockNow = System.currentTimeMillis()
            if (blockNow - lastLaunch >= 1_500L && !FeatureBlockedActivity.isUp()) {
                lastLaunch = blockNow
                kickHome("$section block")
                val appName = SectionDetector.displayName[pkg] ?: pkg
                if (switchOn && section == feature) {
                    launchFeatureBlock(
                        "$section is blocked",
                        "You turned $section off for $appName in FocusLens. The rest of $appName still works. " +
                            "Turn it back on under Focus → Feature blocking."
                    )
                } else {
                    launchFeatureBlock(
                        "Reels is blocked for today",
                        "You have used your $reelCap reels for today. Reels is blocked for ${Clock.untilHms(prefs.reelLockUntil(), now)}."
                    )
                }
            }
            return
        }
        val back: () -> Unit = { performGlobalAction(GLOBAL_ACTION_BACK) }
        if (pkg == SectionDetector.INSTAGRAM && section == "Reels") {
            val used = prefs.reelsToday()
            val mins = prefs.reelWatchMsToday() / 60_000L
            if (reelCap > 0) {
                ReelPlaceholder.clearFull(this)
                if (used >= reelCap) {
                    // Leave Reels, so the next reel does not play; a short banner says why.
                    ReelPlaceholder.showBanner(this, "Reel limit reached: $used of $reelCap. Back tomorrow after 6am.", back)
                    val now = System.currentTimeMillis()
                    if (now - lastLimitBackAt > 3_000L) {
                        lastLimitBackAt = now
                        back()
                    }
                } else {
                    ReelPlaceholder.clearBanner(this)
                }
                ReelPlaceholder.showCounter(this, "Reels: $used of $reelCap · ${(reelCap - used).coerceAtLeast(0)} left · ${Clock.minutesHuman(mins)} watched")
            } else {
                ReelPlaceholder.clearBanner(this)
                if (switchOn) ReelPlaceholder.showFull(this, onBack = back) else ReelPlaceholder.clearFull(this)
                ReelPlaceholder.showCounter(this, "Reels: $used watched · ${Clock.minutesHuman(mins)} · no limit")
            }
            // The Skip reel button, when it is turned on in Focus: moves to the next reel, like a swipe.
            if (prefs.skipReelEnabled() && !SectionDetector.lastTyping) SkipReelOverlay.show(this) { skipReel() } else SkipReelOverlay.hide(this)
        } else {
            // Reels inside the feed: show the same counter and Skip reel button while you scroll.
            val inFeedReel = pkg == SectionDetector.INSTAGRAM && SectionDetector.lastEmbeddedReelRects.isNotEmpty()
            // The reel counter stays up on every Instagram screen, so you can see it while scrolling.
            if (pkg == SectionDetector.INSTAGRAM) {
                val used = prefs.reelsToday()
                val mins = prefs.reelWatchMsToday() / 60_000L
                ReelPlaceholder.showCounter(this, "Reels today: $used · ${Clock.minutesHuman(mins)}")
            } else {
                ReelPlaceholder.clearCounter(this)
            }
            if (inFeedReel && prefs.skipReelEnabled() && !SectionDetector.lastTyping) {
                SkipReelOverlay.show(this) { skipReel() }
            } else {
                SkipReelOverlay.hide(this)
            }
            if (switchOn && section == feature) ReelPlaceholder.showFull(this, onBack = back)
            else ReelPlaceholder.clearFull(this)
        }
        if (switchOn && pkg == SectionDetector.INSTAGRAM && SectionDetector.lastEmbeddedReelRects.isNotEmpty()) {
            ReelPlaceholder.showOver(this, SectionDetector.lastEmbeddedReelRects)
        } else {
            ReelPlaceholder.clearRects(this)
        }
        if (BlockActivity.showing || HyperFocusBlockActivity.showing || FeatureBlockedActivity.isUp() ||
            SchedulePauseActivity.showing
        ) return
        if (now - lastLaunch < 3_000L) return

        releaseStaleUsageLock(pkg, now)

        // On a break, or locked for the day: sent out even if the app is already open.
        if (now - lastLaunch > 1_500L && (now < prefs.dayLockUntil(pkg) || now < prefs.breakUntil(pkg))) {
            lastLaunch = now
            kickHome("break or day lock while open")
            val appName = SectionDetector.displayName[pkg] ?: pkg
            if (now < prefs.dayLockUntil(pkg)) {
                launchFeatureBlock("$appName is locked", "Back in ${Clock.untilHms(prefs.dayLockUntil(pkg), now)}.")
            } else {
                launchFeatureBlock("On a break from $appName", "Back in ${Clock.untilHms(prefs.breakUntil(pkg), now)}.")
            }
            return
        }

        if (pomodoroBlock(pkg, now)) return

        // Daily screen-time limit reached while using the app: locked for 12 hours from now.
        if (prefs.enabled && prefs.isBlocked(pkg) && now >= prefs.unlockUntil(pkg) &&
            usedMinToday(pkg) >= prefs.limitMin(pkg)
        ) {
            lastLaunch = now
            prefs.bump(pkg, "blocked_attempts")
            prefs.setUsageDayLock(pkg, now + LIMIT_LOCK_MS)
            kickHome("daily limit while open")
            val appName = SectionDetector.displayName[pkg] ?: pkg
            launchFeatureBlock(
                "$appName is locked for 12 hours",
                "You used your ${prefs.limitMin(pkg)} minutes today. Back in ${Clock.untilHms(now + LIMIT_LOCK_MS, now)}."
            )
            return
        }

        val feedFeature = SectionDetector.feedFeature[pkg]
        if (feedFeature != null && section == feedFeature && prefs.isSectionBlocked(pkg, feedFeature)) {
            val appName = SectionDetector.displayName[pkg] ?: pkg
            launchFeatureBlock(
                "$feedFeature is blocked",
                "You've turned off $feedFeature specifically, the rest of $appName still works."
            )
            return
        }

        if (pkg == SectionDetector.YOUTUBE && prefs.youtubeAcademicOnly() &&
            (section == "Watching a video" || section == "Shorts")
        ) {
            val text = YoutubeContent.visibleText(root)
            val kind = YoutubeContent.classify(text)
            if (kind == YoutubeContent.Kind.ENTERTAINMENT || kind == YoutubeContent.Kind.UNRECOGNISED) {
                launchFeatureBlock(
                    "This video is off",
                    "Academic and podcast mode is on. This looks ${kind.label}. " +
                        "It is a keyword check on the title and channel text, so it can be wrong."
                )
            }
        }
    }

    /** Chrome's own address bar, read only while the social-media browser block is on. */
    private fun sampleBrowser(root: AccessibilityNodeInfo) {
        lastSampleT = 0L
        if (!prefs.socialBrowserBlockEnabled()) return
        if (BlockActivity.showing || HyperFocusBlockActivity.showing || FeatureBlockedActivity.isUp()) return
        val now = System.currentTimeMillis()
        if (now - lastLaunch < 3_000L) return
        val urlText = BrowserDetector.currentUrl(root) ?: return
        val host = BrowserDetector.hostOf(urlText)
        if (BrowserDetector.isSocial(host) && !BrowserDetector.isAcademic(host, prefs.customAcademicAllowlist())) {
            launchFeatureBlock(
                "Blocked in Chrome",
                "$host is on your social media block list. Academic sites are never blocked by this rule."
            )
        }
    }

    // Pomodoro state. Focus time counts only while one app stays in front without a break.
    private var pomoSessionPkg: String? = null
    private var pomoSessionStart = 0L
    private var pomoBreakUntil = 0L

    /**
     * Pomodoro: after the focus time of continuous use, the app is blocked for the break.
     * Focus time starts when the app comes to the front and resets when you leave it.
     * Returns true when a break is running, so the caller stops checking that app.
     */
    private fun pomodoroBlock(pkg: String, now: Long): Boolean {
        if (!POMODORO_ENABLED) return false
        // Social media apps are included, except LinkedIn. Any other app you blocked is included too.
        val pomodoroApps = SectionDetector.tracked - SectionDetector.LINKEDIN
        if (!prefs.enabled || !prefs.pomodoroOn() || (pkg !in pomodoroApps && !prefs.isBlocked(pkg))) return false
        if (now >= pomoBreakUntil) {
            if (pomoSessionPkg != pkg) {
                pomoSessionPkg = pkg
                pomoSessionStart = now
            }
            val focusMs = prefs.pomodoroFocusMin() * 60_000L
            if (now - pomoSessionStart < focusMs) return false
            // Focus time is used up: the break starts now. The next focus starts when you come back.
            pomoBreakUntil = now + prefs.pomodoroBreakMin() * 60_000L
            pomoSessionPkg = null
        }
        if (now - lastLaunch >= 1_500L && !FeatureBlockedActivity.isUp()) {
            val appName = SectionDetector.displayName[pkg] ?: pkg
            kickHome("pomodoro break")
            launchFeatureBlock(
                "Break time",
                "$appName is back in ${Clock.untilHms(pomoBreakUntil, now)}. To stop this, turn off Pomodoro on the Focus tab."
            )
        }
        return true
    }

    private fun launchFeatureBlock(title: String, message: String) {
        lastLaunch = System.currentTimeMillis()
        android.util.Log.d(TAG, "block shown: $title")
        // A break or block pauses Spotify, so music does not keep playing while the screen is blocked.
        SpotifyConnector.pauseIfConnected()
        prefs.bump(blockPkg, "blocked_attempts")
        prefs.bump("all", "feature: $title")
        try {
            startActivity(
                Intent(this, FeatureBlockedActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    putExtra("title", title)
                    putExtra("message", message)
                    putExtra("pkg", blockPkg)
                }
            )
        } catch (e: Exception) {
            // Logged so a block that could not open is visible, not silently lost.
            android.util.Log.d(TAG, "block screen failed to open: ${e.message}")
        }
    }

    /** Moves Instagram to the next reel or post: scrolls the first scrollable area forward. */
    fun skipReel() {
        // In Reels: leave Reels altogether and go to the home feed, instead of one reel at a time.
        if (lastReelsSection == "Reels" && openHomeFeed()) return
        // A real swipe up through the middle of the screen, the same as the person would do.
        // It avoids the Skip button in the bottom-right corner.
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val path = android.graphics.Path().apply {
            moveTo(x, dm.heightPixels * 0.78f)
            lineTo(x, dm.heightPixels * 0.22f)
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, 250L)
        val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
        val sent = dispatchGesture(gesture, null, null)
        if (!sent) {
            // Fall back to asking the scrollable area to scroll forward.
            rootInActiveWindow?.let { findScrollable(it, 0)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
        }
    }

    /** Taps Instagram's Home tab, if it is on screen. Returns true when it did. */
    private fun openHomeFeed(): Boolean {
        val root = rootInActiveWindow ?: return false
        val candidates = root.findAccessibilityNodeInfosByText("Home") ?: emptyList()
        val tab = candidates.firstOrNull { it.isClickable } ?: candidates.firstOrNull()
        val clickable = tab?.let { n ->
            var cur: AccessibilityNodeInfo? = n
            while (cur != null && !cur.isClickable) cur = cur.parent
            cur
        }
        return clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    private fun findScrollable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 25) return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findScrollable(child, depth + 1)?.let { return it }
        }
        return null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        instance = this
        android.util.Log.d(TAG, "service connected")
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(sampler)
        handler.post(ticker)
        saveHistoryInBackground()
        handler.post(sampler)
    }

    // Reels: a reel counts only after it has been on screen for REEL_WATCHED_MS.
    private var reelStartAt = 0L
    private var lastWindowPkg = ""
    private var lastLimitBackAt = 0L

    /** Called every ticker beat: adds watch time while Reels is on screen and the screen is on. */
    private fun reelTick() {
        val now = System.currentTimeMillis()
        val inReels = current == SectionDetector.INSTAGRAM && lastReelsSection == "Reels"
        val screenOn = (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isInteractive
        if (inReels && screenOn) {
            if (reelStartAt == 0L) reelStartAt = now
            prefs.addReelWatchMs(10_000L)
        } else {
            finishPendingReel(now)
        }
    }

    private fun finishPendingReel(now: Long) {
        if (reelStartAt > 0L && now - reelStartAt >= REEL_WATCHED_MS) {
            prefs.addReelToday()
            android.util.Log.d(TAG, "reel counted: ${prefs.reelsToday()} today")
        }
        reelStartAt = 0L
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
            val scrolled = event.packageName?.toString()
            // A swipe in Reels moves to the next reel: count the one just left, start timing the next.
            if (scrolled == SectionDetector.INSTAGRAM && lastReelsSection == "Reels") {
                val now = System.currentTimeMillis()
                android.util.Log.d(TAG, "reel swipe")
                finishPendingReel(now)
                reelStartAt = now
            }
            // A scroll in a tracked app re-checks it at once, so a swipe into Reels is blocked straight away.
            if (scrolled != null && scrolled == current && scrolled in SectionDetector.tracked) {
                try {
                    sample()
                } catch (e: Exception) {
                    android.util.Log.e(TAG, "Scroll check failed for $scrolled", e)
                }
            }
            scrolled?.let { refreshReelCounter(it) }
            trackScroll(scrolled)
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        // Labels the last nudge: leaving the app soon after it was right, staying was not.
        DoomScrollModel.windowChanged(this, event.packageName?.toString(), System.currentTimeMillis())
        val pkg = event.packageName?.toString() ?: return
        // A fresh open is a change into the app from somewhere else. Leaving Instagram clears the
        // "Open" approval, so the open check comes back the next time it is opened.
        val freshOpen = pkg != lastWindowPkg
        // FocusLens's own screens (including the open check) do not count as leaving Instagram.
        if (pkg != SectionDetector.INSTAGRAM && pkg != packageName) prefs.setOpenApproved(false)
        // Leaving Instagram ends the Reels section, so its timer and count stop there.
        if (pkg != SectionDetector.INSTAGRAM) {
            if (lastReelsSection == "Reels") finishPendingReel(System.currentTimeMillis())
            lastReelsSection = ""
        }
        // Any change of app (including the home screen and system screens) clears every cover first,
        // so nothing stays on top of the screen the person has moved to.
        if (pkg != lastWindowPkg) {
            lastWindowPkg = pkg
            ReelPlaceholder.hideAll(this)
        }
        // FocusLens itself (or a system screen) is now in front. The previous app is no longer in use,
        // so forget it: otherwise the timer keeps checking that app and can put a block over this screen.
        // The timer checks the last tracked package every 10 seconds. Clear it when
        // FocusLens, system UI, an input method, or the launcher comes forward so an old
        // blocked app cannot put its block screen over the screen the person just opened.
        // The keyboard floats over the app, which is still in use: leave the current app alone.
        if (pkg.contains("inputmethod")) return
        if (pkg == packageName || pkg in ignored || pkg.contains("launcher")) {
            current = null
            pomoSessionPkg = null
            lastSampleT = 0L
            streakStart = 0L
            lastReminderAt = 0L
            scrollStreakPkg = null
            lastScrollAt = 0L
            if (pkg == packageName) SkipReelOverlay.hide(this)
            return
        }
        // The Skip reel button only belongs to Instagram.
        if (current != pkg) ReelPlaceholder.hideAll(this)
        if (current != pkg) {
            pomoSessionPkg = null
            lastSampleT = 0L
            streakStart = 0L
            lastReminderAt = 0L
            scrollStreakPkg = null
            lastScrollAt = 0L
        }
        current = pkg
        // Draw the reel counter before any early return below (open check, blocks), so it always shows on Instagram.
        refreshReelCounter(pkg)
        // Every fresh open of Instagram gets the open check first: Open, or Not now (counted).
        if (freshOpen && pkg == SectionDetector.INSTAGRAM && !prefs.openApproved() && !OpenCheckActivity.showing) {
            startActivity(Intent(this, OpenCheckActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra("pkg", pkg)
            })
            return
        }
        try {
            check(pkg)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Rule check failed for $pkg", e)
        }
    }

    /** Shows "Reels today: N · time" on every Instagram screen, and hides it elsewhere. */
    private fun refreshReelCounter(pkg: String) {
        if (pkg != SectionDetector.INSTAGRAM) {
            ReelPlaceholder.clearCounter(this)
            return
        }
        val used = prefs.reelsToday()
        val mins = prefs.reelWatchMsToday() / 60_000L
        ReelPlaceholder.showCounter(this, "Reels today: $used · ${Clock.minutesHuman(mins)}")
    }


    /** A nudge, not a block, see ScrollReminderActivity. Only tracked social apps (the ones
     *  actually built for an endless scroll) count; a long list in a shopping or news app
     *  doesn't trip this. */
    private fun trackScroll(pkg: String?) {
        if (pkg == null || pkg !in SectionDetector.tracked) return
        blockPkg = pkg
        // One "swipe" per burst of scrolling, not one per scroll event.
        val tNow = System.currentTimeMillis()
        // Quick swipes count too: a swipe is one burst of scroll events, about a second or less.
        if (tNow - lastSwipeCountAt > 900L) {
            prefs.bump(pkg, "swipes")
            lastSwipeCountAt = tNow
            // In Reels, each swipe moves to the next reel, so each one counts toward the limit.
            if (pkg == SectionDetector.INSTAGRAM && lastReelsSection == "Reels") {
                // The previous reel counts only if it was watched for a while; this one starts now.
                val now = System.currentTimeMillis()
                finishPendingReel(now)
                reelStartAt = now
            }
        }
        if (!prefs.doomScrollReminderEnabled()) return
        if (BlockActivity.showing || HyperFocusBlockActivity.showing || FeatureBlockedActivity.isUp() || ScrollReminderActivity.showing) return

        val now = System.currentTimeMillis()
        // A run of scrolling starts fresh after a couple of minutes without any.
        if (pkg != scrollStreakPkg || now - lastScrollAt > SCROLL_IDLE_GAP_MS) {
            scrollStreakPkg = pkg
            streakStart = now
            lastReminderAt = now
        }
        lastScrollAt = now

        val runMinutes = (now - streakStart) / 60_000L
        if (DoomScrollModel.enabled(this)) {
            // On-device model decides when a nudge or a break is due. See DoomScrollModel.
            val x = DoomScrollModel.features(
                streakMin = runMinutes,
                reels = prefs.reelsToday(),
                minutesToday = usedMinToday(pkg).toLong(),
                lateNight = DoomScrollModel.isLateNight(now),
                breaksToday = prefs.breaksToday(pkg)
            )
            val risk = DoomScrollModel.risk(this, x)
            if (risk >= DoomScrollModel.BREAK_AT && runMinutes >= DoomScrollModel.MIN_RUN_MIN) {
                startBreakFor(pkg, now)
                streakStart = now
                lastReminderAt = now
                return
            }
            val sinceNudgeMinutes = (now - lastReminderAt) / 60_000L
            if (risk >= DoomScrollModel.NUDGE_AT && sinceNudgeMinutes >= 3 && now - lastLaunch > 3_000L) {
                lastReminderAt = now
                lastLaunch = now
                DoomScrollModel.nudgeShown(this, x, pkg, now)
                prefs.bump(pkg, "scroll_reminders")
                val appName = SectionDetector.displayName[pkg] ?: pkg
                startActivity(
                    Intent(this, ScrollReminderActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        putExtra("label", appName)
                        putExtra("scrollMinutes", runMinutes.toInt())
                    }
                )
            }
            return
        }
        val breakAfter = prefs.scrollBreakAfterMinutes()
        if (breakAfter > 0 && prefs.breakMinutes() > 0 && runMinutes >= breakAfter) {
            startBreakFor(pkg, now)
            streakStart = now
            lastReminderAt = now
            return
        }
        val remindEvery = prefs.scrollReminderMinutes()
        val sinceReminderMinutes = (now - lastReminderAt) / 60_000L
        if (remindEvery > 0 && sinceReminderMinutes >= remindEvery && now - lastLaunch > 3_000L) {
            lastReminderAt = now
            lastLaunch = now
            prefs.bump(pkg, "scroll_reminders")
            val appName = SectionDetector.displayName[pkg] ?: pkg
            startActivity(
                Intent(this, ScrollReminderActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    putExtra("label", appName)
                    putExtra("scrollMinutes", runMinutes.toInt())
                }
            )
        }
    }

    /** Scrolled too long: a break from the app, or a lock for the rest of the day after too many breaks. */
    private fun startBreakFor(pkg: String, now: Long) {
        val appName = SectionDetector.displayName[pkg] ?: pkg
        val limit = prefs.breaksPerDayLimit()
        prefs.addBreak(pkg)
        val taken = prefs.breaksToday(pkg)
        kickHome("scroll break")
        if (limit > 0 && taken > limit) {
            prefs.setDayLockUntil(pkg, prefs.nextResetAt())
            launchFeatureBlock(
                "$appName locked for today",
                "You've taken $limit breaks from $appName today, so it's locked until 6am."
            )
        } else {
            val minutes = prefs.breakMinutes()
            prefs.startBreak(pkg, now + minutes * 60_000L)
            launchFeatureBlock(
                "Break from $appName",
                "You've scrolled $appName for ${prefs.scrollBreakAfterMinutes()} minutes. " +
                    "Take $minutes minutes away. Break $taken of $limit today."
            )
        }
    }

    /**
     * The Reels block, on its own: if the Reels switch is on and Instagram shows Reels,
     * send the person home with the reason. Every decision is logged as "reels check",
     * so a block that does not fire can be traced to the exact condition that failed.
     */

    /** Sends the person home, and logs why, so the cause is visible in logcat. */
    private fun kickHome(why: String) {
        // No home-screen action any more: sending home first raced the block screen, and it
        // sometimes failed to appear. The block screen now covers the app on its own.
        android.util.Log.d(TAG, "block over $blockPkg: $why")
    }

    /** The app whose rule is being checked right now, so each block is counted against it. */
    private var blockPkg: String = "all"

    private fun defaultDialerPackage(): String? =
        (getSystemService(Context.TELECOM_SERVICE) as? android.telecom.TelecomManager)
            ?.defaultDialerPackage

    private fun check(pkg: String) {
        blockPkg = pkg
        if (BlockActivity.showing || HyperFocusBlockActivity.showing || FeatureBlockedActivity.isUp()) return
        // Lockdown beats every other rule: only the allowed apps and always-open system screens get through.
        if (LockdownState.locked && !LockdownActivity.showing &&
            !LockdownPrefs.isAlwaysOpen(pkg, packageName) && pkg !in LockdownPrefs.allowed(this)
        ) {
            kickHome("lockdown")
            startActivity(Intent(this, LockdownActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra("reason", LockdownState.reason)
            })
            return
        }
        val now = System.currentTimeMillis()

        // On a break, or locked for the day after too many breaks.
        if (pkg in SectionDetector.tracked && now - lastLaunch > 1_500L) {
            val lockedUntil = prefs.dayLockUntil(pkg)
            val breakUntil = prefs.breakUntil(pkg)
            if (now < lockedUntil || now < breakUntil) {
                lastLaunch = now
                kickHome("break or day lock on open")
                val appName = SectionDetector.displayName[pkg] ?: pkg
                if (now < lockedUntil) {
                    launchFeatureBlock("$appName is locked", "Back in ${Clock.untilHms(lockedUntil, now)}.")
                } else {
                    launchFeatureBlock("On a break from $appName", "Back in ${Clock.untilHms(prefs.breakUntil(pkg), now)}.")
                }
                return
            }
        }

        if (prefs.isHyperFocusActive()) {
            val allowed = pkg in prefs.hyperFocusAllowlist() || pkg == defaultDialerPackage()
            if (!allowed) {
                if (now - lastLaunch < 1_500L) return
                lastLaunch = now
                startActivity(
                    Intent(this, HyperFocusBlockActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        putExtra("pkg", pkg)
                    }
                )
            }
            return
        }

        if (pomodoroBlock(pkg, now)) return
        if (!prefs.enabled || !prefs.isBlocked(pkg)) return

        // Daily limit used up: no way in, except a quiz unlock. Checked on a fresh figure, and before
        // any short "allowed for a while" window from earlier, so an old window cannot carry you past it.
        val limitNow = prefs.limitMin(pkg)
        if (now >= prefs.unlockUntil(pkg) && usedMinForBlock(pkg) >= limitNow) {
            if (now - lastLaunch < 1_500L) return
            lastLaunch = now
            prefs.bump(pkg, "blocked_attempts")
            prefs.setUsageDayLock(pkg, now + LIMIT_LOCK_MS)
            startActivity(
                Intent(this, BlockActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    putExtra("pkg", pkg)
                    putExtra("usedMin", usedMinForBlock(pkg).toLong())
                }
            )
            return
        }

        if (now < prefs.allowedUntil(pkg)) return
        // Block schedules: a blocked app opened inside an active schedule window gets the pause screen.
        val schedule = BlockSchedulePrefs(this).activeSchedule(now)
        if (schedule != null) {
            if (now - lastLaunch < 1_500L) return
            lastLaunch = now
            startActivity(
                Intent(this, SchedulePauseActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    putExtra("pkg", pkg)
                    putExtra("name", schedule.name)
                    putExtra("end", schedule.endMinutes)
                    putExtra("strict", schedule.strict)
                }
            )
            return
        }
        if (now - lastLaunch < 1_500L) return
        lastLaunch = now
        prefs.bump(pkg, "blocked_attempts")
        // Screen time used up: say why, send you to the home screen, then show the lock.
        val usedToday = usedMinToday(pkg)
        val limitToday = prefs.limitMin(pkg)
        if (usedToday >= limitToday) {
            val appName = SectionDetector.displayName[pkg] ?: pkg
            prefs.setUsageDayLock(pkg, now + LIMIT_LOCK_MS)
            Toast.makeText(
                this,
                "$appName daily limit reached: $usedToday of $limitToday min used today. Locked for 12 hours.",
                Toast.LENGTH_LONG
            ).show()
            kickHome("daily limit (toast)")
        }
        val intent = Intent(this, BlockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            putExtra("pkg", pkg)
            putExtra("usedMin", usedMinForBlock(pkg).toLong())
        }
        startActivity(intent)
    }

    /** Once a daily limit or the reel cap is used up, the app (or Reels) is locked for this long. */
    private val LIMIT_LOCK_MS = 12L * 60L * 60_000L

    private var lastReelsSection = ""
    private val usageCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Int>>()

    /** Minutes used today on [pkg] since the 6am limit day, cached for a minute. */
    private fun saveHistoryInBackground() {
        Thread {
            try {
                runBlocking {
                    val history = UsageHistoryRepository(this@FocusAccessibilityService, UsageRepository(this@FocusAccessibilityService))
                    history.catchUp()
                    history.catchUpHourly()
                }
            } catch (e: Exception) {
                // Saving history is best-effort; the next attempt tries again.
            }
        }.start()
    }

    /** Minutes used today, read from a background cache. Never queries on the service thread,
     *  which is what made Instagram hang while the limit was being checked. */
    private fun usedMinToday(pkg: String): Int {
        val now = System.currentTimeMillis()
        val cached = usageCache[pkg]
        if (cached == null || now - cached.first > 60_000L) refreshUsage(pkg)
        return cached?.second ?: 0
    }

    /**
     * A 12-hour lock from the daily limit is lifted once a fresh usage figure is back under the
     * limit. Without this, a wrong count (for example from an older build) kept an app locked
     * for hours after the real time was under the limit. Only a figure under a minute old counts.
     */
    private fun releaseStaleUsageLock(pkg: String, now: Long) {
        if (now >= prefs.dayLockUntil(pkg) || !prefs.isUsageDayLock(pkg)) return
        val fresh = usageCache[pkg]?.takeIf { now - it.first < 60_000L }
        if (fresh == null) {
            refreshUsage(pkg)
            return
        }
        if (fresh.second < prefs.limitMin(pkg)) prefs.setDayLockUntil(pkg, 0L)
    }

    /** Minutes used today for the block screen: waits briefly for a fresh figure, so it is not 0. */
    private fun usedMinForBlock(pkg: String): Int {
        // Never wait here: this runs on the accessibility thread, and waiting froze the phone.
        // The block screen refreshes its own figure in the background.
        refreshUsage(pkg)
        return usageCache[pkg]?.second ?: 0
    }

    private fun refreshUsage(pkg: String): Thread {
        val now = System.currentTimeMillis()
        return Thread {
            val ms = try {
                UsageRepository(this).loadCustom(FocusPrefs.limitDayStartMs(now), now, withLaunches = false)
                    .firstOrNull { it.packageName == pkg }?.millis ?: 0L
            } catch (e: Exception) {
                0L
            }
            usageCache[pkg] = System.currentTimeMillis() to (ms / 60_000L).toInt()
        }.also { it.start() }
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        instance = null
        SkipReelOverlay.hide(this)
        android.util.Log.d(TAG, "service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(sampler)
        super.onDestroy()
    }
}
