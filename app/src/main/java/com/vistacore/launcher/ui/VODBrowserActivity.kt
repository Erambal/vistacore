package com.vistacore.launcher.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.vistacore.launcher.R
import com.vistacore.launcher.data.PrefsManager
import com.vistacore.launcher.databinding.ActivityVodNetflixBinding
import com.vistacore.launcher.data.ContentCache
import com.vistacore.launcher.iptv.*
import com.vistacore.launcher.system.ChannelUpdateWorker
import kotlinx.coroutines.*

class VODBrowserActivity : BaseActivity() {

    companion object {
        const val EXTRA_CONTENT_TYPE = "content_type"
        const val EXTRA_FILTER = "filter"
        const val TYPE_MOVIES = "movies"
        const val TYPE_SHOWS = "shows"
        const val FILTER_KIDS = "kids"
        private const val BANNER_ROTATE_MS = 10000L
    }

    private lateinit var binding: ActivityVodNetflixBinding
    private lateinit var prefs: PrefsManager
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())

    private var allItems: List<Channel> = emptyList()
    private var contentType: String = TYPE_MOVIES
    private var filter: String? = null
    private var bannerItems: List<Channel> = emptyList()
    private var bannerIndex = 0
    private var bannerRunnable: Runnable? = null
    // Tracks the in-flight search/rebuild coroutine so a slow earlier query
    // can't paint over a faster later one. Cancelled before launching a new
    // job from the search field's TextWatcher.
    private var searchJob: Job? = null
    // Whether the list is currently bound to a search-results / no-match
    // state (vs. the full row layout). Sub-2-character queries are not real
    // searches, so when the user backspaces from "ali" → "a" we still need
    // to swap the stale results back out — but only if we *were* searching.
    // If the user is on the row layout and types one stray character, we
    // skip the rebuild to avoid flicker.
    private var showingSearchResults = false

    // Where we want focus to land when the user comes back from a detail
    // page. EditText (the search bar) otherwise grabs focus by default,
    // which yanks the user away from the show they were just looking at.
    private var lastFocusedItemId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVodNetflixBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)
        contentType = intent.getStringExtra(EXTRA_CONTENT_TYPE) ?: TYPE_MOVIES
        filter = intent.getStringExtra(EXTRA_FILTER)

        binding.netflixList.layoutManager = LinearLayoutManager(this)

        setupSearch()
        loadContent()
    }

    /**
     * D-pad DOWN/UP while focused on a poster or the banner's play button jumps
     * straight to the neighboring row. Android's default focus search needs two
     * presses here because the next row's inner RecyclerView isn't laid out yet
     * when the outer list starts scrolling — we pre-scroll and focus atomically.
     * Horizontal position is preserved where possible.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (jumpRow(true)) return true
                KeyEvent.KEYCODE_DPAD_UP -> if (jumpRow(false)) return true
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (stepPoster(true)) return true
                KeyEvent.KEYCODE_DPAD_LEFT -> if (stepPoster(false)) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * D-pad LEFT/RIGHT inside a row.
     *
     * Once focus is on a poster this ALWAYS consumes the key. Every `return false` that
     * used to live here handed the press to Android's default focus search, which on a
     * momentary miss (a view mid-rebind, a position not yet known) picks the nearest
     * focusable anywhere in the window — so the highlight left the row. An unanswerable
     * press is now simply dropped; with a held key the next repeat is 50ms behind it.
     *
     * The move itself is [stepFocus] — see there for why this no longer smooth-scrolls.
     */
    private fun stepPoster(right: Boolean): Boolean {
        // Nothing focused at all: put the highlight back on a poster rather than let
        // the framework choose a landing spot.
        val focused = currentFocus ?: return focusFirstVisibleRow()

        // Find the inner row RecyclerView (skip the outer netflix_list)
        var parent: android.view.ViewParent? = focused.parent
        var innerRv: RecyclerView? = null
        while (parent != null) {
            if (parent is RecyclerView && parent.id != R.id.netflix_list) {
                innerRv = parent
                break
            }
            parent = parent.parent
        }
        // Not on a poster (search box, banner Play button): default handling is right.
        val rv = innerRv ?: return false

        val posterView = rv.findContainingItemView(focused) ?: return true
        val pos = rv.getChildAdapterPosition(posterView)
        if (pos == RecyclerView.NO_POSITION) return true

        // Stays put at either end of the row instead of escaping to a sibling row.
        rv.stepFocus(from = pos, forward = right)
        return true
    }

    private fun jumpRow(down: Boolean): Boolean {
        val focused = currentFocus ?: return focusFirstVisibleRow()
        val list = binding.netflixList
        // Focus is outside the list (the search box): let it move normally.
        val rowView = list.findContainingItemView(focused) ?: return false
        val currentRow = list.getChildAdapterPosition(rowView)
        if (currentRow == RecyclerView.NO_POSITION) return true

        val adapter = list.adapter as? NetflixAdapter ?: return false
        val targetRow = if (down) currentRow + 1 else currentRow - 1
        // UP from the top row is the one way to reach the search box — leave it be.
        if (targetRow < 0) return false

        // Ensure the target row is in the window of bound items
        while (down && targetRow >= adapter.itemCount && adapter.itemCount < adapter.totalRows()) {
            adapter.loadMore()
        }
        // DOWN on the last row: there is nothing below, so stay.
        if (targetRow >= adapter.itemCount) return true

        val horizPos = rowView.findViewById<RecyclerView>(R.id.row_recycler)?.let { innerRv ->
            innerRv.findContainingItemView(focused)
                ?.let { innerRv.getChildAdapterPosition(it) }
                ?.coerceAtLeast(0)
        } ?: 0

        focusRow(targetRow, horizPos)
        return true
    }

    /** Bumped on every row move so an overtaken request can tell it is stale. */
    private var rowFocusRequest = 0

    private fun focusRow(rowPos: Int, horizPos: Int) {
        val list = binding.netflixList
        val request = ++rowFocusRequest

        list.focusRowWhenLaidOut(
            rowPosition = rowPos,
            stillWanted = { request == rowFocusRequest },
            tryFocus = {
                val vh = list.findViewHolderForAdapterPosition(rowPos)
                val play = vh?.itemView?.findViewById<View>(R.id.banner_play)
                val innerRv = vh?.itemView?.findViewById<RecyclerView>(R.id.row_recycler)
                val innerCount = innerRv?.adapter?.itemCount ?: 0
                when {
                    vh == null -> false
                    play != null -> play.requestFocus()
                    innerRv == null || innerCount == 0 -> false
                    else -> {
                        val target = horizPos.coerceIn(0, innerCount - 1)
                        val itemView = innerRv.findViewHolderForAdapterPosition(target)?.itemView
                            ?: innerRv.findViewHolderForAdapterPosition(0)?.itemView
                        itemView?.requestFocus() == true
                    }
                }
            }
        )
    }

    /**
     * Recover when a D-pad press arrives with nothing focused: land on the first
     * visible row (the banner's Play button, or a row's first laid-out poster).
     * Returns false only when there is no content to land on yet.
     */
    private fun focusFirstVisibleRow(): Boolean {
        val list = binding.netflixList
        if (list.visibility != View.VISIBLE) return false
        val lm = list.layoutManager as? LinearLayoutManager ?: return false
        val first = lm.findFirstVisibleItemPosition()
        if (first == RecyclerView.NO_POSITION) return false
        focusRow(first, 0)
        return true
    }

    private fun setupSearch() {
        binding.netflixSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim() ?: ""
                searchJob?.cancel()
                if (query.length >= 2) {
                    showSearchResults(query)
                } else if (showingSearchResults) {
                    // Sub-2-char (including empty) and we're currently showing
                    // search results / a no-match empty state. Restore the
                    // full row layout so stale results don't linger.
                    searchJob = scope.launch {
                        val rows = withContext(Dispatchers.IO) { buildRows(allItems) }
                        showNetflixRows(rows)
                        showingSearchResults = false
                    }
                }
            }
        })

        // Pressing the IME search/Done key hides the keyboard and drops focus
        // into the results so the user can D-pad through posters immediately.
        binding.netflixSearchInput.setOnEditorActionListener { v, _, _ ->
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(v.windowToken, 0)
            v.clearFocus()
            binding.netflixList.post {
                binding.netflixList.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
            }
            true
        }
    }

    private fun loadContent() {
        // Check preloaded cache first (instant)
        val preloadedRows = if (contentType == TYPE_MOVIES) ContentCache.movieRows else ContentCache.showRows
        val preloadedItems = if (contentType == TYPE_MOVIES) ContentCache.movieItems else ContentCache.showItems

        if (preloadedRows != null && preloadedItems != null && preloadedRows.isNotEmpty()) {
            allItems = preloadedItems
            if (contentType == TYPE_SHOWS) {
                showEpisodesIndex = ContentCache.showEpisodesIndex
            }
            showNetflixRows(preloadedRows)
            return
        }

        // Fallback: read from cache file
        showLoading(true)

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val cached = if (contentType == TYPE_MOVIES)
                    ChannelUpdateWorker.getCachedMovies(this@VODBrowserActivity)
                else
                    ChannelUpdateWorker.getCachedSeries(this@VODBrowserActivity)

                if (cached != null && cached.isNotEmpty()) {
                    val filtered = applyFilter(cached)
                    if (contentType == TYPE_SHOWS) {
                        // Try loading precomputed show names from disk (no regex needed)
                        var nameMap = ContentCache.showNameMap
                            ?: ContentCache.loadShowNameMap(this@VODBrowserActivity)

                        if (nameMap == null || nameMap.size < filtered.size / 2) {
                            // No cached map or too stale — compute (only happens once)
                            val computed = HashMap<String, String>(filtered.size)
                            for (ch in filtered) computed[ch.id] = extractShowName(ch.name)
                            nameMap = computed
                            ContentCache.saveShowNameMap(this@VODBrowserActivity, computed)
                        }

                        ContentCache.showNameMap = nameMap
                        precomputedShowNames = nameMap

                        val idx = HashMap<String, MutableList<Channel>>()
                        for (ch in filtered) {
                            idx.getOrPut(nameMap[ch.id] ?: ch.name) { mutableListOf() }.add(ch)
                        }
                        showEpisodesIndex = idx
                    }
                    val rows = buildRows(filtered)
                    Pair(filtered, rows)
                } else null
            }

            if (result != null) {
                allItems = result.first
                showLoading(false)
                showNetflixRows(result.second)
            } else {
                ChannelUpdateWorker.refreshNow(this@VODBrowserActivity)
                showLoading(false)
                binding.netflixEmpty.text = "Content is being downloaded.\nThis may take 2–3 minutes. Please wait or press Back and try again."
                showEmpty()
            }
        }
    }

    private fun applyFilter(items: List<Channel>): List<Channel> {
        if (filter != FILTER_KIDS) return items
        val kidsKeywords = listOf("kids", "family", "animation", "cartoon", "disney", "pixar",
            "children", "nickelodeon", "nick", "junior", "jr", "baby", "sesame", "paw patrol")
        return items.filter { ch ->
            val cat = ch.category.lowercase()
            val name = ch.name.lowercase()
            kidsKeywords.any { cat.contains(it) || name.contains(it) }
        }
    }

    private fun refreshInBackground() {
        ChannelUpdateWorker.refreshNow(this)
    }

    // --- Netflix Layout Builder ---

    /** For shows, deduplicate episodes → one entry per show (first episode as representative) */
    private fun deduplicateShows(items: List<Channel>): List<Channel> {
        if (contentType != TYPE_SHOWS) return items
        val nameMap = precomputedShowNames
        val seen = mutableSetOf<String>()
        return items.filter { ch ->
            val showName = nameMap?.get(ch.id) ?: extractShowName(ch.name)
            seen.add(showName)
        }
    }

    /** Build rows on background thread — no UI access. Limits to top categories for speed. */
    private fun buildRows(items: List<Channel>): List<NetflixRow> {
        if (items.isEmpty()) return emptyList()

        // Respect the "Hide R-rated content" toggle before any shelving.
        val prefs = PrefsManager(this)
        // Hide streams we've already seen fail to play (404). The dead set holds
        // resolved movie URLs; series wrappers won't match (episodes fail at
        // play time), so this just prunes known-broken movies from the rows.
        val deadUrls = com.vistacore.launcher.data.DeadStreamManager(this).deadUrls()
        val filteredItems = com.vistacore.launcher.iptv.Discovery
            .applyRestrictedFilter(items, prefs.hideRestrictedRatings)
            .filter { it.streamUrl !in deadUrls }
        val displayItems = deduplicateShows(filteredItems)
        val rows = mutableListOf<NetflixRow>()

        // Banner: pick random items with posters (sample from first 500 to avoid scanning all 60K)
        val samplePool = displayItems.take(500)
        val withPosters = samplePool.filter { it.logoUrl.isNotBlank() }.shuffled().take(5)
        if (withPosters.isNotEmpty()) {
            bannerItems = withPosters
            rows.add(NetflixRow.Banner(withPosters.first()))
        }

        // ─── Discovery shelves (built before category rows) ───────────────
        // Continue Watching, Just Added, mood/decade rows.
        // Items already started/finished are hidden from discovery rows so the
        // user doesn't keep seeing the same posters they've already watched.
        val watchHistory = com.vistacore.launcher.data.WatchHistoryManager(this)
        val seenUrls = Discovery.seenStreamUrls(watchHistory)

        // Personalized in-category ordering: build a keyword-frequency
        // profile from items the user has watched (TMDB tags cached as
        // those titles' detail pages were opened), then later sort each
        // category by overlap so "Adventure" leads with picks similar to
        // what they've actually watched. Empty profile = pre-enrichment;
        // sortByKeywordSimilarity short-circuits and the order stays as-is.
        com.vistacore.launcher.data.KeywordCache.ensureLoaded(this)
        val keywordCache = com.vistacore.launcher.data.KeywordCache.snapshot()
        val keywordProfile = Discovery.buildKeywordProfile(watchHistory, keywordCache)

        // Build Continue Watching from the saved entries themselves (not a
        // catalog join) so it works for series episodes and dropped titles.
        // Movies section shows non-series entries; Shows section shows series.
        val isShowsSection = contentType == TYPE_SHOWS
        val cw = Discovery.continueWatchingTiles(
            history = watchHistory,
            deadUrls = deadUrls,
            hideRestricted = prefs.hideRestrictedRatings,
            keep = { entry -> Discovery.isSeriesEntry(entry) == isShowsSection }
        )
        if (cw.isNotEmpty()) {
            rows.add(NetflixRow.CategoryRow(
                title = "▶  Pick Up Where You Left Off",
                items = cw,
                hero = true,
                origin = "continue"
            ))
        }

        // Just Added — filter to items with parsable years, sort newest first
        val fresh = Discovery.justAdded(displayItems, limit = 24, exclude = seenUrls)
        if (fresh.size >= 4) {
            rows.add(NetflixRow.CategoryRow("✨  Just Added", fresh, origin = "just-added"))
        }

        // Mood shelves — sorted by user click history so favorites bubble up
        val moodPrefs = MoodPrefsManager(this)
        for (mood in moodPrefs.sortMoods(Discovery.MOVIE_MOODS)) {
            val moodItems = Discovery.byMood(displayItems, mood, exclude = seenUrls)
            if (moodItems.size >= 4) {
                rows.add(NetflixRow.CategoryRow(
                    title = "${mood.emoji}  ${mood.label}",
                    items = moodItems,
                    origin = "mood:${mood.key}"
                ))
            }
        }

        // Decade shelves (movies only — series episode names rarely have years)
        if (contentType == TYPE_MOVIES) {
            for (decade in listOf(1980, 1970, 1960, 1990, 2000)) {
                val decItems = Discovery.byDecade(displayItems, decade, exclude = seenUrls)
                if (decItems.size >= 4) {
                    val short = decade.toString().substring(2)
                    rows.add(NetflixRow.CategoryRow(
                        title = "From the ${short}s",
                        items = decItems,
                        origin = "decade:$decade"
                    ))
                }
            }
        }
        // ─────────────────────────────────────────────────────────────────

        // Group by category, filter hidden, sort by user usage then size
        val tracker = com.vistacore.launcher.data.UsageTracker(this)
        val grouped = displayItems.groupBy { it.category }
            .filter { !tracker.isCategoryHidden(it.key) } // Remove hidden categories

        // Boost categories matching the app language, then most-used, then by size
        val langKeywords = languageKeywords()
        val sortedCategories = grouped.entries.sortedWith(
            compareByDescending<Map.Entry<String, List<Channel>>> { entry ->
                val catLower = entry.key.lowercase()
                if (langKeywords.any { catLower.contains(it) }) 1 else 0
            }
                .thenByDescending { tracker.getCategoryUsage(it.key) }
                .thenByDescending { it.value.size }
        ).take(25)

        for ((category, categoryItems) in sortedCategories) {
            val ordered = Discovery.sortByKeywordSimilarity(
                items = categoryItems,
                profile = keywordProfile,
                cache = keywordCache,
                seenUrls = seenUrls
            )
            rows.add(NetflixRow.CategoryRow(category, ordered))
        }

        return rows
    }

    /** Returns keywords for boosting categories that match the app language. */
    private fun languageKeywords(): List<String> {
        val lang = com.vistacore.launcher.data.PrefsManager(this).appLanguage
        return when (lang) {
            "es" -> listOf("spanish", "español", "latino", "latina")
            "fr" -> listOf("french", "français", "francais")
            "pt" -> listOf("portuguese", "português", "portugues", "brasileiro", "brazil")
            "de" -> listOf("german", "deutsch")
            else -> emptyList() // English — no boost needed
        }
    }

    /** Apply pre-built rows to the UI — must run on main thread */
    private fun showNetflixRows(rows: List<NetflixRow>) {
        if (rows.isEmpty()) {
            showEmpty()
            return
        }

        val adapter = NetflixAdapter(rows, this)
        binding.netflixList.adapter = adapter
        binding.netflixEmpty.visibility = View.GONE
        binding.netflixList.visibility = View.VISIBLE

        // Drop any pagination listener attached to a previous adapter so we
        // don't accumulate stale ones across initial-load → search → clear
        // cycles (each rebuild would otherwise leave its callback wired up).
        binding.netflixList.clearOnScrollListeners()
        // Load more rows as user scrolls down
        binding.netflixList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 2) {
                    adapter.loadMore()
                }
            }
        })

        if (bannerItems.size > 1) {
            startBannerRotation()
        }
    }

    private fun normalizeApostrophes(text: String): String =
        text.replace('\u2018', '\'')  // left single quote
            .replace('\u2019', '\'')  // right single quote
            .replace('\u02BC', '\'')  // modifier letter apostrophe
            .replace('\u0060', '\'')  // grave accent
            .replace('\u00B4', '\'')  // acute accent

    private fun showSearchResults(query: String) {
        searchJob = scope.launch {
            val prefs = PrefsManager(this@VODBrowserActivity)
            val rows = withContext(Dispatchers.IO) {
                val normalizedQuery = normalizeApostrophes(query)
                val pool = com.vistacore.launcher.iptv.Discovery
                    .applyRestrictedFilter(allItems, prefs.hideRestrictedRatings)
                val results = pool.filter {
                    val name = normalizeApostrophes(it.name)
                    val showName = precomputedShowNames?.get(it.id)?.let { sn -> normalizeApostrophes(sn) }
                    name.contains(normalizedQuery, ignoreCase = true) ||
                            it.category.contains(normalizedQuery, ignoreCase = true) ||
                            (showName != null && showName.contains(normalizedQuery, ignoreCase = true))
                }
                val display = deduplicateShows(results)
                if (display.isNotEmpty()) {
                    listOf(NetflixRow.CategoryRow("Results for \"$query\"", display.take(50)))
                } else emptyList()
            }
            if (rows.isEmpty()) {
                binding.netflixEmpty.text = "No results matching \"$query\""
                showEmpty()
            } else {
                showNetflixRows(rows)
            }
            showingSearchResults = true
        }
    }

    private fun startBannerRotation() {
        bannerRunnable?.let { handler.removeCallbacks(it) }
        bannerRunnable = object : Runnable {
            override fun run() {
                if (bannerItems.size > 1) {
                    bannerIndex = (bannerIndex + 1) % bannerItems.size
                    val adapter = binding.netflixList.adapter as? NetflixAdapter
                    adapter?.updateBanner(bannerItems[bannerIndex])
                }
                handler.postDelayed(this, BANNER_ROTATE_MS)
            }
        }
        handler.postDelayed(bannerRunnable!!, BANNER_ROTATE_MS)
    }

    // Pre-built index: show name → list of episodes (built once, not on every click)
    private var showEpisodesIndex: Map<String, List<Channel>>? = null
    // Precomputed show names to avoid re-running regex
    private var precomputedShowNames: Map<String, String>? = null

    private fun getShowEpisodes(showName: String): List<Channel> {
        if (showEpisodesIndex == null) {
            showEpisodesIndex = allItems.groupBy { extractShowName(it.name) }
        }
        return showEpisodesIndex?.get(showName) ?: emptyList()
    }

    private val usageTracker by lazy { com.vistacore.launcher.data.UsageTracker(this) }

    fun onItemClicked(item: Channel) {
        // Continue Watching tiles carry the real playable URL — resume it
        // directly instead of routing back through a detail screen.
        if (item.id.startsWith(Discovery.CW_RESUME_PREFIX)) {
            resumeFromHistory(item)
            return
        }

        // Track category usage for personalization
        usageTracker.trackCategoryUsage(item.category)

        if (contentType == TYPE_SHOWS) {
            val showName = precomputedShowNames?.get(item.id) ?: extractShowName(item.name)

            // Xtream series: fetch episodes from API
            val xtreamSeriesId = if (item.id.startsWith("xt_series_")) {
                item.id.removePrefix("xt_series_").toIntOrNull()
            } else null

            // Jellyfin series: fetch episodes from Jellyfin API
            val jellyfinSeriesId = if (item.id.startsWith("jf_series_")) {
                item.id.removePrefix("jf_series_")
            } else null

            if (jellyfinSeriesId != null) {
                showLoading(true)
                scope.launch {
                    val episodes = withContext(Dispatchers.IO) {
                        try {
                            val prefs = PrefsManager(this@VODBrowserActivity)
                            val jf = com.vistacore.launcher.iptv.JellyfinClient(
                                com.vistacore.launcher.iptv.JellyfinAuth(
                                    prefs.jellyfinServer, prefs.jellyfinUsername, prefs.jellyfinPassword
                                )
                            )
                            jf.authenticate()
                            jf.getEpisodes(jellyfinSeriesId)
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                    showLoading(false)
                    if (episodes.isNotEmpty()) {
                        ShowDetailActivity.launch(this@VODBrowserActivity, showName, item.category, item.logoUrl, episodes)
                    } else {
                        Toast.makeText(this@VODBrowserActivity, "Could not load episodes", Toast.LENGTH_SHORT).show()
                    }
                }
            } else if (xtreamSeriesId != null) {
                showLoading(true)
                scope.launch {
                    val episodes = withContext(Dispatchers.IO) {
                        try {
                            val prefs = PrefsManager(this@VODBrowserActivity)
                            val auth = XtreamAuth(prefs.xtreamServer, prefs.xtreamUsername, prefs.xtreamPassword)
                            XtreamClient(auth).getSeriesInfo(xtreamSeriesId)
                        } catch (e: Exception) {
                            emptyList()
                        }
                    }
                    showLoading(false)
                    if (episodes.isNotEmpty()) {
                        // Pass the Xtream id through so ShowDetailActivity can fetch
                        // the rich metadata block (plot, cast, rating, trailer).
                        ShowDetailActivity.launch(
                            this@VODBrowserActivity,
                            showName, item.category, item.logoUrl, episodes,
                            xtreamSeriesId = xtreamSeriesId
                        )
                    } else {
                        Toast.makeText(this@VODBrowserActivity, "Could not load episodes", Toast.LENGTH_SHORT).show()
                    }
                }
            } else {
                // M3U-based series: episodes already in the index
                val episodes = getShowEpisodes(showName)
                ShowDetailActivity.launch(this, showName, item.category, item.logoUrl, episodes)
            }
        } else {
            openMovieDetailOrPlay(item)
        }
    }

    /**
     * Xtream movies have an id like `xt_vod_1234`. We extract the numeric
     * id so MovieDetailActivity can pull plot/cast/trailer from get_vod_info.
     *
     * M3U-only movies (no vod id) skip the detail screen and go straight to
     * the player — there's nothing richer to show, and forcing an empty
     * detail page would just add a click.
     */
    /** Resume a Continue Watching tile straight in the player at its saved
     *  position. The tile's streamUrl is the real, already-resolved URL. */
    private fun resumeFromHistory(item: Channel) {
        val resumeMs = com.vistacore.launcher.data.WatchHistoryManager(this)
            .getPosition(item.streamUrl)
        val intent = Intent(this, IPTVPlayerActivity::class.java).apply {
            putExtra(IPTVPlayerActivity.EXTRA_STREAM_URL, item.streamUrl)
            putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_NAME, item.name)
            putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_LOGO, item.logoUrl)
            putExtra(IPTVPlayerActivity.EXTRA_IS_VOD, true)
            if (resumeMs > 0) putExtra(IPTVPlayerActivity.EXTRA_RESUME_POSITION, resumeMs)
        }
        startActivity(intent)
    }

    private fun openMovieDetailOrPlay(item: Channel) {
        val yearMatch = Regex("""\((\d{4})\)""").find(item.name)
        val year = yearMatch?.groupValues?.get(1) ?: ""
        val vodId = if (item.id.startsWith("xt_vod_")) {
            item.id.removePrefix("xt_vod_").toIntOrNull() ?: 0
        } else 0

        if (vodId > 0) {
            MovieDetailActivity.launch(
                activity = this,
                title = item.name,
                category = item.category,
                posterUrl = item.logoUrl,
                streamUrl = item.streamUrl,
                vodId = vodId,
                year = year
            )
        } else {
            val intent = Intent(this, IPTVPlayerActivity::class.java).apply {
                putExtra(IPTVPlayerActivity.EXTRA_STREAM_URL, item.streamUrl)
                putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_NAME, item.name)
                putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_LOGO, item.logoUrl)
                putExtra(IPTVPlayerActivity.EXTRA_IS_VOD, true)
                if (year.isNotBlank()) putExtra(IPTVPlayerActivity.EXTRA_CONTENT_YEAR, year)
            }
            startActivity(intent)
        }
    }

    fun getDisplayName(item: Channel): String {
        if (contentType != TYPE_SHOWS) return item.name
        return precomputedShowNames?.get(item.id) ?: extractShowName(item.name)
    }

    private val showNameStripper = Regex(
        """[\s.,-]*(?:[Ss]\d{1,2}[\s.,-]*[Ee]\d{1,3}|\d{1,2}[xX]\d{1,3}|[Ss]eason\s*\d+|\bEp\.?\s*\d+|\bEpisode\s*\d+).*""",
        RegexOption.IGNORE_CASE
    )
    private val showNameCleanup = Regex(
        """[\s-]+\d{1,3}\s*$|\s*[\(\[]\d{4}[\)\]]|\s*\b(?:HD|FHD|SD|4K|UHD)\b.*$""",
        RegexOption.IGNORE_CASE
    )

    private fun extractShowName(name: String): String {
        var cleaned = showNameStripper.replace(name, "")
        cleaned = showNameCleanup.replace(cleaned, "")
        return cleaned.trim().ifBlank { name.trim() }
    }

    private fun showLoading(show: Boolean) {
        binding.netflixLoading.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showEmpty() {
        binding.netflixList.visibility = View.GONE
        binding.netflixEmpty.visibility = View.VISIBLE
    }

    /** True when onStop paused the banner and onStart should resume it. */
    private var bannerWasRotating = false

    override fun onStop() {
        super.onStop()
        // This activity had no onPause/onStop at all: the banner kept cycling every 10s
        // while off-screen, and each tick rebound the banner ViewHolder — which autoplays
        // a YouTube trailer in a WebView. So starting a movie left a second video
        // decoding behind the player, on a box that is already RAM-tight.
        bannerWasRotating = bannerRunnable != null
        bannerRunnable?.let { handler.removeCallbacks(it) }
        stopBannerTrailer()
    }

    override fun onStart() {
        super.onStart()
        if (bannerWasRotating && bannerItems.size > 1) startBannerRotation()
    }

    /** Stop whatever the banner ViewHolder is currently playing, if it is attached. */
    private fun stopBannerTrailer() {
        val vh = binding.netflixList.findViewHolderForAdapterPosition(0)
        (vh as? NetflixAdapter.BannerVH)?.stopTrailer()
    }

    override fun onDestroy() {
        super.onDestroy()
        bannerRunnable?.let { handler.removeCallbacks(it) }
        stopBannerTrailer()
        scope.cancel()
    }
}

// --- Netflix Data Models ---

sealed class NetflixRow {
    data class Banner(val item: Channel) : NetflixRow()
    /**
     * `tintHex` (#RRGGBB) decorates the row with a subtle background wash —
     * used by Kids franchise/mood shelves. Empty string = no tint.
     * `hero=true` renders the row with bigger tiles for high-priority shelves
     * like Continue Watching.
     * `origin` is a tag like "mood:funny" or "franchise:bluey" used to bump
     * MoodPrefs counts when an item in the row is opened.
     */
    data class CategoryRow(
        val title: String,
        val items: List<Channel>,
        val tintHex: String = "",
        val hero: Boolean = false,
        val origin: String = ""
    ) : NetflixRow()
}

// --- Netflix Main Adapter (banner + category rows) ---

class NetflixAdapter(
    private val rows: List<NetflixRow>,
    private val activity: VODBrowserActivity
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        const val TYPE_BANNER = 0
        const val TYPE_ROW = 1
        private const val INITIAL_ROWS = 5 // banner + a few discovery shelves
    }

    private var currentBanner: Channel? = (rows.firstOrNull() as? NetflixRow.Banner)?.item
    private var visibleCount = minOf(INITIAL_ROWS, rows.size)

    override fun getItemViewType(position: Int) = when (rows[position]) {
        is NetflixRow.Banner -> TYPE_BANNER
        is NetflixRow.CategoryRow -> TYPE_ROW
    }

    override fun getItemCount() = visibleCount

    fun loadMore() {
        if (visibleCount >= rows.size) return
        val prev = visibleCount
        visibleCount = minOf(visibleCount + 3, rows.size)
        notifyItemRangeInserted(prev, visibleCount - prev)
    }

    fun totalRows(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            TYPE_BANNER -> {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_netflix_banner, parent, false)
                BannerVH(view)
            }
            else -> {
                val view = LayoutInflater.from(parent.context).inflate(R.layout.item_netflix_row, parent, false)
                RowVH(view)
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        // The banner holds a WebView playing a trailer; recycling it without stopping
        // leaves audio/video decoding for a view that is no longer on screen.
        (holder as? BannerVH)?.stopTrailer()
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is NetflixRow.Banner -> (holder as BannerVH).bind(currentBanner ?: row.item)
            is NetflixRow.CategoryRow -> (holder as RowVH).bind(row)
        }
    }

    fun updateBanner(item: Channel) {
        currentBanner = item
        if (rows.isNotEmpty() && rows[0] is NetflixRow.Banner) {
            notifyItemChanged(0)
        }
    }

    inner class BannerVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val image: ImageView = itemView.findViewById(R.id.banner_image)
        private val trailer: android.webkit.WebView = itemView.findViewById(R.id.banner_trailer)
        private val title: TextView = itemView.findViewById(R.id.banner_title)
        private val category: TextView = itemView.findViewById(R.id.banner_category)
        private val playBtn: Button = itemView.findViewById(R.id.banner_play)
        // Scope for trailer lookups. Bound to the VH — cancelled on
        // rebind so an in-flight lookup from an earlier banner never
        // fires after the user has rotated past it.
        private val bannerScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.SupervisorJob()
        )
        private var trailerJob: kotlinx.coroutines.Job? = null
        private var boundItemId: String = ""

        /**
         * Stop playback and cancel any pending lookup. Called when the activity leaves the
         * foreground — otherwise the muted trailer keeps decoding behind whatever the user
         * opened next.
         */
        fun stopTrailer() {
            trailerJob?.cancel()
            TrailerPlayer.stop(trailer)
            trailer.visibility = View.GONE
        }

        init {
            // Configure the trailer WebView once; we'll load URLs into it as
            // the banner rotates, without rebuilding the view. Muted YouTube
            // iframe is allowed to autoplay on Android WebView.
            @Suppress("SetJavaScriptEnabled")
            trailer.settings.javaScriptEnabled = true
            trailer.settings.mediaPlaybackRequiresUserGesture = false
            trailer.settings.domStorageEnabled = true
            trailer.setBackgroundColor(android.graphics.Color.BLACK)
            trailer.isVerticalScrollBarEnabled = false
            trailer.isHorizontalScrollBarEnabled = false
            trailer.webChromeClient = android.webkit.WebChromeClient()
        }

        fun bind(item: Channel) {
            title.text = activity.getDisplayName(item)
            category.text = item.category
            boundItemId = item.id

            if (item.logoUrl.isNotBlank()) {
                Glide.with(itemView.context).load(item.logoUrl).into(image)
            }

            playBtn.setOnClickListener { activity.onItemClicked(item) }
            playBtn.setOnFocusChangeListener { v, f -> MainActivity.animateFocus(v, f) }

            // Cancel any in-flight trailer lookup from the previous bound
            // item, and reset the overlay so we start on the poster image.
            trailerJob?.cancel()
            trailer.visibility = View.GONE
            trailer.alpha = 0f
            trailer.loadUrl("about:blank")

            if (PrefsManager(itemView.context).bannerAutoplayTrailer) {
                loadTrailerFor(item)
            }
        }

        /**
         * Resolve a YouTube trailer id for [item] and, if found, fade the
         * WebView in over the poster a moment later. Stays aware of banner
         * rotation — if the banner has moved on by the time the lookup
         * completes, we no-op.
         */
        private fun loadTrailerFor(item: Channel) {
            trailerJob = bannerScope.launch {
                val title = activity.getDisplayName(item)
                val year = com.vistacore.launcher.iptv.Discovery.yearOf(item)?.toString().orEmpty()

                // 1) If this is an Xtream movie we already have a vod id for,
                //    check Xtream's info block first — it sometimes includes
                //    a trailer and doing so skips a TMDB roundtrip.
                val xtTrailer = withContext(Dispatchers.IO) {
                    val vodId = item.id.removePrefix("xt_vod_").toIntOrNull() ?: return@withContext ""
                    try {
                        val prefs = PrefsManager(activity)
                        val auth = XtreamAuth(prefs.xtreamServer, prefs.xtreamUsername, prefs.xtreamPassword)
                        XtreamClient(auth).getVodInfo(vodId)?.trailer ?: ""
                    } catch (_: Exception) { "" }
                }

                val ytId = TrailerPlayer.extractId(xtTrailer) ?: withContext(Dispatchers.IO) {
                    try {
                        val tmdb = com.vistacore.launcher.iptv.TmdbClient(activity)
                        val type = if (item.contentType == com.vistacore.launcher.iptv.ContentType.SERIES)
                            com.vistacore.launcher.iptv.TmdbType.TV
                        else com.vistacore.launcher.iptv.TmdbType.MOVIE
                        val id = tmdb.searchId(title, year, type) ?: return@withContext null
                        tmdb.getTrailerYoutubeId(id, type)
                    } catch (_: Exception) { null }
                }

                if (ytId.isNullOrBlank()) return@launch
                // Bail if the banner rotated to a different item while we waited.
                if (boundItemId != item.id) return@launch

                // Load the YouTube embed URL directly. Wrapping it in a
                // data:-scheme HTML page creates a null-origin context
                // that YouTube blocks (black screen). loadUrl keeps the
                // proper youtube.com origin and the player starts cleanly.
                trailer.alpha = 0f
                trailer.visibility = View.VISIBLE
                TrailerPlayer.configureBackdropPreview(trailer, ytId) {
                    // Only fade in once YouTube reports PLAYING so the
                    // user never sees the embed title text or spinner.
                    if (boundItemId == item.id) {
                        trailer.animate().alpha(1f).setDuration(500).start()
                    }
                }
            }
        }

    }

    inner class RowVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val title: TextView = itemView.findViewById(R.id.row_title)
        private val recycler: RecyclerView = itemView.findViewById(R.id.row_recycler)

        fun bind(row: NetflixRow.CategoryRow) {
            // Discovery shelves (origin set) hide the count — it's noisy in
            // headers like "✨ Just Added (24)". Categories keep it.
            title.text = if (row.origin.isNotEmpty()) row.title
                         else "${row.title} (${row.items.size})"
            // Hero shelves (Continue Watching) get a slightly larger title
            title.textSize = if (row.hero) 22f else 18f

            // Subtle tinted wash for color-coded shelves (kids franchises/moods)
            if (row.tintHex.isNotBlank()) {
                try {
                    val base = android.graphics.Color.parseColor(row.tintHex)
                    val bg = android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                        intArrayOf(
                            android.graphics.Color.argb(36, android.graphics.Color.red(base), android.graphics.Color.green(base), android.graphics.Color.blue(base)),
                            android.graphics.Color.TRANSPARENT
                        )
                    )
                    bg.cornerRadius = 18f
                    itemView.background = bg
                    itemView.setPadding(28, 24, 28, 12)
                } catch (_: Exception) {
                    itemView.background = null
                }
            } else {
                itemView.background = null
                itemView.setPadding(0, 0, 0, 0)
            }

            recycler.layoutManager = LinearLayoutManager(
                itemView.context, LinearLayoutManager.HORIZONTAL, false
            )
            val posterAdapter = PosterAdapter(row.items, activity, row.origin, row.hero)
            recycler.adapter = posterAdapter
            recycler.clearOnScrollListeners()
            // This RecyclerView is reused for a different row now; a focus request
            // still waiting on the previous row's contents must not fire into this one.
            recycler.setTag(R.id.pending_focus_position_tag, null)
        }
    }
}

// --- Poster Adapter (horizontal row of posters) ---

class PosterAdapter(
    private val items: List<Channel>,
    private val activity: VODBrowserActivity,
    private val origin: String = "",
    private val hero: Boolean = false
) : RecyclerView.Adapter<PosterAdapter.VH>() {

    // Cached so we don't allocate per-click.
    private val moodPrefs by lazy { MoodPrefsManager(activity) }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val image: ImageView = itemView.findViewById(R.id.poster_image)
        val title: TextView = itemView.findViewById(R.id.poster_title)
        val focusBorder: View = itemView.findViewById(R.id.poster_focus_border)
        val sourceBadge: ImageView = itemView.findViewById(R.id.poster_source_badge)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_netflix_poster, parent, false)
        // Hero rows (Continue Watching) get bigger tiles — 250dp wide, 360dp tall —
        // so the most-likely click lands the user's eye.
        if (hero) {
            val density = parent.context.resources.displayMetrics.density
            val widthPx = (250 * density).toInt()
            val heightPx = (360 * density).toInt()
            view.layoutParams = view.layoutParams?.also { it.width = widthPx }
                ?: ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            // Resize the inner CardView (poster art) to match
            (view as? ViewGroup)?.getChildAt(0)?.let { card ->
                card.layoutParams = card.layoutParams?.apply { height = heightPx }
            }
        }
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.title.text = activity.getDisplayName(item)

        if (item.logoUrl.isNotBlank()) {
            Glide.with(holder.itemView.context)
                .load(item.logoUrl)
                .placeholder(R.drawable.ic_movies)
                .error(R.drawable.ic_movies)
                .into(holder.image)
        } else {
            holder.image.setImageResource(R.drawable.ic_movies)
            holder.image.scaleType = ImageView.ScaleType.CENTER
        }

        if (item.source == com.vistacore.launcher.iptv.ContentSource.JELLYFIN) {
            holder.sourceBadge.setImageResource(R.drawable.ic_source_jellyfin)
            holder.sourceBadge.visibility = View.VISIBLE
        } else {
            holder.sourceBadge.visibility = View.GONE
        }

        holder.itemView.setOnClickListener {
            // Bump the mood-pref counter so the user's favorite shelves
            // float to the top of the discovery view next time.
            if (origin.startsWith("mood:")) moodPrefs.bump(origin.removePrefix("mood:"))
            activity.onItemClicked(item)
        }
        holder.itemView.setOnFocusChangeListener { v, f ->
            MainActivity.animateFocus(v, f)
            holder.focusBorder.visibility = if (f) View.VISIBLE else View.GONE
        }
    }

    override fun getItemCount() = items.size
}
