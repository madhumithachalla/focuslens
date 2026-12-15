package com.focuslens

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Works out which part of a social app is on screen (for example Reels or Feed in
 * Instagram, Shorts in YouTube, For You in TikTok) by looking at the app's own screen
 * element names and which bottom/top tab is selected.
 *
 * Privacy: it never keeps text from the screen. It only keeps the app's internal element
 * names (like "clips_tab") and a short fixed list of tab words (like "reels" or "home").
 * One narrow exception on Instagram: it checks on-screen text against a short, fixed list of
 * known button labels ("view full reel" and similar) to tell a reel embedded in Feed/Stories
 * apart from ordinary content, only a match/no-match result is kept, never the text itself.
 *
 * Instagram and YouTube's detection also checks internal view-ID patterns, found by
 * sampling real screens; the other apps below rely on tab content-description words alone
 * (the words Android accessibility services see on nav tabs), since that's the one signal
 * that reliably survives an app update where internal IDs get renamed or obfuscated, less
 * precise, but less brittle. Any of this can break when an app changes its screens; when it
 * can't tell, it reports "Other" and saves the element names it saw (see FocusPrefs.debugIds)
 * so the matching rules can be corrected.
 */
object SectionDetector {

    const val INSTAGRAM = "com.instagram.android"
    const val YOUTUBE = "com.google.android.youtube"
    const val TIKTOK = "com.zhiliaoapp.musically"
    const val SNAPCHAT = "com.snapchat.android"
    const val FACEBOOK = "com.facebook.katana"
    const val TWITTER = "com.twitter.android"
    const val REDDIT = "com.reddit.frontpage"
    const val PINTEREST = "com.pinterest"
    const val THREADS = "com.instagram.barcelona"
    const val LINKEDIN = "com.linkedin.android"

    val tracked = setOf(INSTAGRAM, YOUTUBE, TIKTOK, SNAPCHAT, FACEBOOK, TWITTER, REDDIT, PINTEREST, THREADS, LINKEDIN)

    val displayName: Map<String, String> = mapOf(
        INSTAGRAM to "Instagram", YOUTUBE to "YouTube", TIKTOK to "TikTok", SNAPCHAT to "Snapchat",
        FACEBOOK to "Facebook", TWITTER to "X (Twitter)", REDDIT to "Reddit", PINTEREST to "Pinterest",
        THREADS to "Threads", LINKEDIN to "LinkedIn"
    )

    /** The one endless-scroll feed worth a dedicated "block just this" toggle, per app —
     *  not every tracked app has an obvious single one (Pinterest's whole point is browsing;
     *  Reddit's front page isn't a single named tab the same way), so those are left out. */
    val feedFeature: Map<String, String> = mapOf(
        INSTAGRAM to "Reels", YOUTUBE to "Shorts", TIKTOK to "For You", SNAPCHAT to "Spotlight",
        FACEBOOK to "Reels", TWITTER to "For You", THREADS to "For You"
    )

    // Longest first so "search and explore" wins over "search".
    private val tabWords = listOf(
        "search and explore", "subscriptions", "notifications", "messages", "profile",
        "explore", "library", "direct", "create", "search", "shorts", "reels", "home", "you",
        "for you", "following", "friends", "chat", "spotlight", "stories", "map", "watch",
        "marketplace", "groups", "popular", "today", "updates", "saved", "activity", "discover",
        "inbox", "camera", "lenses"
    )

    /** Diagnostic: true when the last scan stopped at its node cap before finishing. */
    @Volatile var lastScanCapped = false
    /** Screen rectangles of reels embedded in the feed (Instagram). Covered, not blocked. */
    @Volatile var lastEmbeddedReelRects: List<Rect> = emptyList()
    /** True when the last Instagram scan found a focused text box, so the person is typing. */
    @Volatile var lastTyping = false

    fun detect(pkg: String, root: AccessibilityNodeInfo, prefs: FocusPrefs): String {
        val ids = HashSet<String>()
        val selectedIds = ArrayList<String>()
        val words = ArrayList<String>()
        // LinkedIn: short visible labels, to spot the Jobs and Easy Apply screens.
        val shortTexts = HashSet<String>()

        // Only for Instagram: a reel embedded in Feed/Explore/Stories shows a short, fixed
        // banner/button label, "View full reel" / "Show full reel", that genuine Stories or
        // ordinary posts never do, plus a small reel-icon badge on the video itself (its
        // accessible name is a short, exact "Reel"/"Reels", unlike a tab's longer label like
        // "Reels, tab 2 of 5"). Both are stronger, more direct signals than ids/tab words alone,
        // reported from the actual device, so they're checked specifically rather than guessed
        // at. Narrow and privacy-bounded on purpose: only matches short, fixed labels, nothing
        // else on screen is ever read or kept.
        var hasFullReelBanner = false
        val fullReelPhrases = listOf("view full reel", "show full reel", "watch full reel")
        var hasReelIcon = false
        val reelIconLabels = setOf("reel", "reels")
        val embedded = ArrayList<Rect>()
        // A focused text box on Instagram means the person is typing (a message, a comment or a
        // search). Shared reels and posts inside a chat are not a feed to cover or block then.
        var typing = false

        // Instagram's bottom navigation bar always has a Reels button labelled "Reels", on every
        // screen. Only icon badges above that bar count, so the home feed is not read as Reels.
        val rootRect = Rect()
        root.getBoundsInScreen(rootRect)
        val navCutTop = rootRect.top + (rootRect.height() * 0.85f).toInt()

        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < 700) {
            val (node, depth) = queue.removeFirst()
            visited++
            val id = node.viewIdResourceName?.substringAfter(":id/")?.lowercase() ?: ""
            if (id.isNotEmpty()) ids.add(id)
            if (pkg == LINKEDIN) {
                listOf(node.text, node.contentDescription).forEach { t ->
                    val v = t?.toString()?.trim()?.lowercase() ?: ""
                    if (v.isNotEmpty() && v.length <= 40) shortTexts.add(v)
                }
            }
            if (node.isSelected) {
                if (id.isNotEmpty()) selectedIds.add(id)
                val d = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
                if (d.isNotEmpty() && d.length <= 40) {
                    // Match "reels" or "reels, tab 2 of 5", but not words that merely start the same.
                    tabWords.firstOrNull {
                        d == it || d.startsWith("$it,") || d.startsWith("$it ") || d.startsWith("$it:")
                    }?.let { words.add(it) }
                }
            }
            if (pkg == INSTAGRAM && node.isFocused && node.className?.toString()?.contains("EditText") == true) {
                typing = true
            }
            if (pkg == INSTAGRAM) {
                val bannerText = node.text?.toString()?.trim()?.lowercase() ?: ""
                if (bannerText.isNotEmpty() && bannerText.length <= 40 && fullReelPhrases.any { bannerText == it || bannerText.contains(it) }) {
                    hasFullReelBanner = true
                    embedded += ancestorRect(node, 3)
                }
                // A post or reel in the feed shows "Original audio" under the username. Treat it as a
                // reel and cover the post area around it. Exact label only, so ordinary posts do not match.
                if (bannerText == "original audio" || bannerText.startsWith("original audio") && bannerText.length <= 40) {
                    hasFullReelBanner = true
                    embedded += ancestorRect(node, 6)
                }
                if (!node.isSelected) {
                    // Deliberately NOT the same check as the tab-word match above: an icon
                    // badge's accessible name is just "Reel"/"Reels" on its own, not a tab's
                    // longer "Reels, tab 2 of 5", checked as its own exact match so a random
                    // unrelated element merely containing the word doesn't trigger it.
                    val iconLabel = node.contentDescription?.toString()?.trim()?.lowercase() ?: ""
                    if (iconLabel in reelIconLabels) {
                        val r = Rect()
                        node.getBoundsInScreen(r)
                        if (r.top < navCutTop) {
                            hasReelIcon = true
                            embedded += ancestorRect(node, 3)
                        }
                    }
                }
            }
            if (depth < 25) {
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.add(it to depth + 1) }
                }
            }
        }

        lastScanCapped = queue.isNotEmpty()
        // Only very large rectangles are ignored: a reel is a single post-sized block, never the whole feed.
        // Only a rectangle the full height of the screen is ignored. A feed reel is usually nearly
        // full-screen, so the old 70% cut-off dropped exactly the reels that needed covering.
        lastEmbeddedReelRects = if (pkg == INSTAGRAM && !typing) embedded.filter { it.height() < rootRect.height() * 0.98f } else emptyList()
        lastTyping = pkg == INSTAGRAM && typing
        val rawResult = when (pkg) {
            INSTAGRAM -> instagram(ids, selectedIds, words)
            YOUTUBE -> youtube(ids, words)
            TIKTOK -> tiktok(words)
            SNAPCHAT -> snapchat(words)
            FACEBOOK -> facebook(ids, words)
            TWITTER -> twitter(words)
            REDDIT -> reddit(words)
            PINTEREST -> pinterest(words)
            THREADS -> threads(words)
            LINKEDIN -> linkedin(words, shortTexts)
            else -> "Other"
        }
        // While typing in Instagram, a "Reels" read from a shared reel in a chat is not the Reels tab.
        // Only the selected Reels tab counts then, so the chat is not locked while you type.
        val result = if (pkg == INSTAGRAM && typing && rawResult == "Reels" &&
            selectedIds.none { it.contains("clips_tab") }
        ) "Messages" else rawResult

        // Keep a small sample of element names for tuning the rules later.
        selectedIds.forEach { prefs.addDebugId(pkg, "selected:$it") }
        if (result == "Other") ids.take(40).forEach { prefs.addDebugId(pkg, it) }
        return result
    }

    /** The bounds of [node] and up to [levels] of its parents: the post-sized block a reel sits in. */
    private fun ancestorRect(node: AccessibilityNodeInfo, levels: Int): Rect {
        var n: AccessibilityNodeInfo = node
        repeat(levels) { n.parent?.let { n = it } }
        val r = Rect()
        n.getBoundsInScreen(r)
        return r
    }

    private fun instagram(ids: Set<String>, selIds: List<String>, words: List<String>): String {
        fun has(vararg k: String) = ids.any { id -> k.any { id.contains(it) } }
        fun sel(vararg k: String) = selIds.any { id -> k.any { id.contains(it) } }
        return when {
            // Recording or creating a post or reel: the camera and capture controls are up. Checked
            // first, so a reel-style camera screen is not read as watching Reels and blocked.
            has("camera", "capture", "shutter", "creation") || "camera" in words -> "Creating a post"
            // Checked first, and wins even when Stories-viewer ids are also present: real
            // Reels-player elements (clips_viewer/clips_video/clips_swipe, the dedicated Reels
            // tab, a "reels" tab word, the "View/Show full reel" banner, or a reel-icon badge —
            // hasReelSignal covers the last two) are the definitive signal that reel-style short
            // video is actually on screen, which Instagram shows embedded inside Feed/Explore
            // ("for you"-style recommendations) and inside the Stories tray/between Stories, not
            // only on the dedicated Reels tab. Blocking Reels is meant to catch all of those, per
            // explicit instruction, even though that means an Explore or Stories screen that
            // happens to have a Reels unit mixed into it gets blocked too.
            sel("clips_tab") || has("clips_viewer", "clips_video", "clips_swipe") ||
                "reels" in words -> "Reels"
            // Falls through here only when there is Stories-viewer evidence and no Reels-player
            // evidence at all, genuine Stories viewing, not mixed with a Reels unit.
            has("reel_viewer", "story_viewer", "stories_viewer") -> "Stories"
            sel("direct_tab") || "messages" in words || "direct" in words ||
                has("direct_thread", "direct_inbox", "row_thread") -> "Messages"
            sel("feed_tab") || "home" in words -> "Feed"
            sel("search_tab") || "search" in words || "search and explore" in words || "explore" in words ->
                "Explore and search"
            sel("profile_tab") || "profile" in words -> "Profile"
            sel("creation_tab") || "create" in words -> "Creating a post"
            else -> "Other"
        }
    }

    private fun youtube(ids: Set<String>, words: List<String>): String {
        fun has(vararg k: String) = ids.any { id -> k.any { id.contains(it) } }
        return when {
            // Shorts only when the Shorts player is up, or the Shorts tab is the selected one.
            // Generic "reel_recycler"/"shorts_" ids also appear as shelves on Home and Search,
            // which is what was closing the front page, so those no longer count on their own.
            has("reel_player") || "shorts" in words -> "Shorts"
            has("watch_while", "watch_player", "player_view") -> "Watching a video"
            "subscriptions" in words -> "Subscriptions"
            "home" in words -> "Home feed"
            "you" in words || "library" in words -> "Library"
            else -> "Other"
        }
    }

    // The apps below are tab-word-only (no view-ID sampling behind them yet), less precise
    // than Instagram/YouTube's detection, best-effort like the rest of this file.

    /**
     * LinkedIn: best effort from visible labels. "Jobs / applications" is set only by the Jobs tab
     * or an exact Easy Apply / Applied label, so a post that merely mentions a job is not counted.
     */
    private fun linkedin(words: List<String>, texts: Set<String>): String = when {
        "jobs" in words || texts.any { it == "jobs" || it == "easy apply" || it == "applied" || it == "job search" } ->
            "Jobs / applications"
        "messaging" in words || "messages" in words || texts.any { it == "messaging" } -> "Messages"
        "my network" in words || "network" in words || texts.any { it == "my network" } -> "My network"
        "notifications" in words -> "Notifications"
        "me" in words || "profile" in words -> "Profile"
        "search" in words -> "Search"
        "home" in words -> "Feed (posts)"
        else -> "Other"
    }

    private fun tiktok(words: List<String>): String = when {
        "for you" in words -> "For You"
        "following" in words -> "Following"
        "friends" in words -> "Friends"
        "inbox" in words || "messages" in words -> "Inbox"
        "profile" in words || "you" in words -> "Profile"
        "create" in words -> "Creating a post"
        else -> "Other"
    }

    private fun snapchat(words: List<String>): String = when {
        "spotlight" in words -> "Spotlight"
        "stories" in words || "discover" in words -> "Stories"
        "chat" in words || "inbox" in words -> "Chat"
        "map" in words -> "Map"
        "camera" in words || "lenses" in words -> "Camera"
        "profile" in words -> "Profile"
        else -> "Other"
    }

    private fun facebook(ids: Set<String>, words: List<String>): String {
        fun has(vararg k: String) = ids.any { id -> k.any { id.contains(it) } }
        return when {
            "reels" in words || has("reels_tab", "reels_player") -> "Reels"
            "watch" in words -> "Watch"
            "marketplace" in words -> "Marketplace"
            "groups" in words -> "Groups"
            "notifications" in words -> "Notifications"
            "home" in words -> "Home feed"
            "friends" in words -> "Friends"
            else -> "Other"
        }
    }

    private fun twitter(words: List<String>): String = when {
        "for you" in words -> "For You"
        "following" in words -> "Following"
        "explore" in words || "search" in words -> "Explore and search"
        "notifications" in words -> "Notifications"
        "messages" in words || "direct" in words -> "Messages"
        "home" in words -> "Home feed"
        else -> "Other"
    }

    private fun reddit(words: List<String>): String = when {
        "popular" in words || "explore" in words -> "Popular"
        "chat" in words || "inbox" in words -> "Chat"
        "create" in words -> "Creating a post"
        "profile" in words -> "Profile"
        "home" in words -> "Home feed"
        else -> "Other"
    }

    private fun pinterest(words: List<String>): String = when {
        "today" in words -> "Today"
        "search" in words -> "Search"
        "create" in words -> "Creating a pin"
        "updates" in words || "notifications" in words -> "Updates"
        "saved" in words || "profile" in words -> "Saved"
        else -> "Other"
    }

    private fun threads(words: List<String>): String = when {
        "for you" in words -> "For You"
        "following" in words -> "Following"
        "search" in words -> "Search"
        "activity" in words || "notifications" in words -> "Activity"
        "profile" in words -> "Profile"
        else -> "Other"
    }
}
