package com.vistacore.launcher.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.vistacore.launcher.R
import com.vistacore.launcher.data.ContentCache
import com.vistacore.launcher.data.PrefsManager
import com.vistacore.launcher.data.WatchHistoryManager
import com.vistacore.launcher.iptv.*
import com.vistacore.launcher.system.ChannelUpdateWorker
import kotlinx.coroutines.*

/**
 * Kids section — discovery-driven layout with age bands.
 *
 * Sidebar tabs are age bands (Toddler / Younger / Older / All Ages) instead
 * of content type (Movies / Shows / Live TV) — kids and grandparents pick
 * "what's appropriate?" first, "what kind?" never.
 *
 * Right pane shows shelves: Continue Watching → Franchise rows
 * (Bluey, Paw Patrol, etc.) → Mood rows (Animals, Vehicles, Sing-Along…) →
 * source category rows. Adult-coded items are filtered out via KidsDiscovery.BLOCK_RE.
 */
class KidsBrowserActivity : BaseActivity() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var contentList: RecyclerView
    private lateinit var tabToddler: LinearLayout
    private lateinit var tabYounger: LinearLayout
    private lateinit var tabOlder: LinearLayout
    private lateinit var tabAll: LinearLayout
    private lateinit var loadingView: View
    private lateinit var emptyView: TextView
    private lateinit var searchInput: EditText

    private lateinit var bandPrefs: KidsBandPrefs
    private var currentBand: KidsDiscovery.AgeBand = KidsDiscovery.AgeBand.ALL

    private var allKidsContent: List<Channel> = emptyList()
    private var kidsShowIndex: Map<String, List<Channel>>? = null
    // In-flight search-or-shelf-rebuild job. Cancelled before launching a
    // new one so a slow earlier query (or band change) can't paint over a
    // newer one.
    private var searchJob: Job? = null
    // True once the list is actually bound to a search-results / no-match
    // state. Used so a sub-2-char keystroke (including backspacing from
    // "bluey" → "b") triggers a shelf rebuild only when we *were* showing
    // search results — not on every stray character while shelves are up.
    private var showingSearchResults: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_kids_browser)

        contentList = findViewById(R.id.kids_content_list)
        // The 3 original tabs were repurposed; IDs kept so this binding stays stable.
        tabToddler = findViewById(R.id.kids_tab_movies)
        tabYounger = findViewById(R.id.kids_tab_shows)
        tabOlder = findViewById(R.id.kids_tab_live)
        tabAll = findViewById(R.id.kids_tab_all)
        loadingView = findViewById(R.id.kids_loading)
        emptyView = findViewById(R.id.kids_empty)
        searchInput = findViewById(R.id.kids_search_input)

        bandPrefs = KidsBandPrefs(this)
        currentBand = bandPrefs.get()

        contentList.layoutManager = LinearLayoutManager(this)
        // Holding the D-pad down fires rapid fling scrolls on the outer
        // rows list. With default item animations enabled, RecyclerView's
        // internal state can fall out of sync with the adapter (the user
        // saw a crash). Disabling item animations keeps the scroll path
        // deterministic.
        contentList.itemAnimator = null
        setupSearch()

        fun setupTab(tab: LinearLayout, band: KidsDiscovery.AgeBand) {
            tab.setOnClickListener { selectBand(band) }
            tab.setOnFocusChangeListener { v, focused ->
                MainActivity.animateFocus(v, focused)
                if (focused) selectBand(band)
            }
        }
        setupTab(tabToddler, KidsDiscovery.AgeBand.TODDLER)
        setupTab(tabYounger, KidsDiscovery.AgeBand.YOUNGER)
        setupTab(tabOlder, KidsDiscovery.AgeBand.OLDER)
        setupTab(tabAll, KidsDiscovery.AgeBand.ALL)

        loadContent()
    }

    /**
     * D-pad navigation. Holding RIGHT while focused on a poster should step
     * one tile to the right; UP/DOWN should jump to the next row. Default
     * Android focus search picks the nearest focusable, which with tinted
     * row backgrounds and laggy poster layout sometimes lands on the
     * wrong item (especially: RIGHT from a sidebar tab not entering the
     * row at all). Pre-scroll + explicit requestFocus keeps it smooth.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> if (kidsJumpRow(true)) return true
                KeyEvent.KEYCODE_DPAD_UP -> if (kidsJumpRow(false)) return true
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (kidsStepPoster(true)) return true
                KeyEvent.KEYCODE_DPAD_LEFT -> if (kidsStepPoster(false)) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun kidsStepPoster(right: Boolean): Boolean {
        val focused = currentFocus ?: return false
        var parent: android.view.ViewParent? = focused.parent
        var innerRv: RecyclerView? = null
        while (parent != null) {
            if (parent is RecyclerView && parent.id != R.id.kids_content_list) {
                innerRv = parent
                break
            }
            parent = parent.parent
        }
        if (innerRv == null) {
            // Focus is outside the rows — handle the case the comment above
            // claims is fixed: RIGHT from a sidebar age-band tab should land
            // on the first poster of the first row. Default focus search
            // misses with tinted hero rows whose inner RV hasn't laid out
            // yet, so we explicitly jump.
            if (right && focused.isOnSidebarTab()) return jumpToFirstPosterInVisibleRow()
            return false
        }
        val rv = innerRv
        // From here on focus is on a poster, so the press is always consumed: handing
        // it back to the framework on a momentary miss is how the highlight used to
        // leave the row (see RecyclerView.stepFocus in FocusPreserve.kt).
        val posterView = rv.findContainingItemView(focused) ?: return true
        val pos = rv.getChildAdapterPosition(posterView)
        if (pos == RecyclerView.NO_POSITION) return true

        if (!right && pos == 0) {
            // LEFT at the first poster: return to the active sidebar tab
            // instead of consuming the press (which stranded the user in the
            // content area with no D-pad way back to the age-band sidebar).
            activeSidebarTab().requestFocus()
            return true
        }

        // Stays put at the last poster instead of escaping to a sibling row.
        rv.stepFocus(from = pos, forward = right)
        return true
    }

    private fun View.isOnSidebarTab(): Boolean =
        this == tabToddler || this == tabYounger || this == tabOlder || this == tabAll

    /** The sidebar tab matching the currently-selected age band. */
    private fun activeSidebarTab(): View = when (currentBand) {
        KidsDiscovery.AgeBand.TODDLER -> tabToddler
        KidsDiscovery.AgeBand.YOUNGER -> tabYounger
        KidsDiscovery.AgeBand.OLDER -> tabOlder
        else -> tabAll
    }

    private fun jumpToFirstPosterInVisibleRow(): Boolean {
        val list = contentList
        val lm = list.layoutManager as? LinearLayoutManager ?: return false
        val firstVisible = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        fun tryFocus(): Boolean {
            val rowVH = list.findViewHolderForAdapterPosition(firstVisible) ?: return false
            val innerRv = rowVH.itemView.findViewById<RecyclerView>(R.id.row_recycler)
                ?: return false
            return innerRv.findViewHolderForAdapterPosition(0)
                ?.itemView?.requestFocus() == true
        }
        if (tryFocus()) return true
        // The inner row adapter may not have laid out yet on first paint;
        // post + delayed retry mirrors the same pattern as kidsJumpRow.
        list.post { if (!tryFocus()) list.postDelayed({ tryFocus() }, 160) }
        return true
    }

    private fun kidsJumpRow(down: Boolean): Boolean {
        val focused = currentFocus ?: return false
        val list = contentList
        val rowView = list.findContainingItemView(focused) ?: return false
        val currentRow = list.getChildAdapterPosition(rowView)
        // On a row but its position is momentarily unknown: drop the press rather than
        // let default focus search pick a landing spot somewhere else in the window.
        if (currentRow == RecyclerView.NO_POSITION) return true

        val adapter = list.adapter ?: return false
        val targetRow = if (down) currentRow + 1 else currentRow - 1
        // UP from the top row is how the search box is reached — leave it to the framework.
        if (targetRow < 0) return false
        // DOWN on the last row: nothing below, so stay.
        if (targetRow >= adapter.itemCount) return true

        val horizPos = rowView.findViewById<RecyclerView>(R.id.row_recycler)?.let { innerRv ->
            innerRv.findContainingItemView(focused)
                ?.let { innerRv.getChildAdapterPosition(it) }
                ?.coerceAtLeast(0)
        } ?: 0

        // Adjacent rows are usually already laid out and focus immediately. A row that
        // was recycled off-screen is jumped to with a layout pass, not a scroll animation —
        // see RecyclerView.focusRowWhenLaidOut.
        val request = ++rowFocusRequest
        list.focusRowWhenLaidOut(
            rowPosition = targetRow,
            stillWanted = { request == rowFocusRequest },
            tryFocus = {
                val vh = list.findViewHolderForAdapterPosition(targetRow)
                val innerRv = vh?.itemView?.findViewById<RecyclerView>(R.id.row_recycler)
                val innerCount = innerRv?.adapter?.itemCount ?: 0
                if (innerRv == null || innerCount == 0) false
                else {
                    val target = horizPos.coerceIn(0, innerCount - 1)
                    val itemView = innerRv.findViewHolderForAdapterPosition(target)?.itemView
                        ?: innerRv.findViewHolderForAdapterPosition(0)?.itemView
                    itemView?.requestFocus() == true
                }
            }
        )
        return true
    }

    /** Bumped on every row move so an overtaken request can tell it is stale. */
    private var rowFocusRequest = 0

    private fun loadContent() {
        // Try the preloaded ContentCache first for instant display.
        // Read the global once into a local: kidsItems is a var on an object
        // singleton that SettingsActivity nulls when preload settings change, so
        // the old null-check-then-!! pattern was three independent reads with a
        // window between them. One read means the check and the use can't
        // disagree.
        val kids = ContentCache.kidsItems
        if (!kids.isNullOrEmpty()) {
            val filtered = filterToKids(kids)
            kidsShowIndex = ContentCache.kidsShowIndex
                ?: filtered
                    .filter { it.contentType == ContentType.SERIES }
                    .groupBy { extractShowName(it.name) }
            allKidsContent = dedupShowEpisodes(filtered)
            applyCurrentBand()
            return
        }

        showLoading(true)
        scope.launch {
            try {
                val combined = withContext(Dispatchers.IO) {
                    val movies = ChannelUpdateWorker.getCachedMovies(this@KidsBrowserActivity) ?: emptyList()
                    val series = ChannelUpdateWorker.getCachedSeries(this@KidsBrowserActivity) ?: emptyList()
                    val live = ChannelUpdateWorker.getCachedChannels(this@KidsBrowserActivity) ?: emptyList()
                    val all = movies + series + live
                    filterToKids(all)
                }
                showLoading(false)
                if (combined.isEmpty()) { showEmpty(); return@launch }
                kidsShowIndex = combined
                    .filter { it.contentType == ContentType.SERIES }
                    .groupBy { extractShowName(it.name) }
                allKidsContent = dedupShowEpisodes(combined)
                applyCurrentBand()
            } catch (e: Exception) {
                showLoading(false)
                Toast.makeText(this@KidsBrowserActivity, "Failed to load kids content", Toast.LENGTH_LONG).show()
                showEmpty()
            }
        }
    }

    private fun filterToKids(items: List<Channel>): List<Channel> {
        // The kids classifier blocks adult tokens (BLOCK_RE) but not rating
        // tokens like "(R)" or "TV-MA", and franchise matches like Toy
        // Story or Madagascar are explicitly allowed regardless of name.
        // Honour the global Hide-Restricted-Ratings pref here so a
        // restricted-by-name title never reaches the Kids catalog when
        // the user has the toggle on, matching the Movies/Shows browser.
        val kids = items.filter { KidsDiscovery.isKidsItem(it) }
        val hideRestricted = PrefsManager(this).hideRestrictedRatings
        return Discovery.applyRestrictedFilter(kids, hideRestricted)
    }

    /**
     * Collapse multi-episode M3U shows down to one representative entry per
     * show name. Without this, raw episode lists (very common from M3U
     * providers) flood shelves and search with many cards for the same show
     * — e.g. 24 "Bluey - S01E04" entries on the Bluey franchise shelf.
     * Non-series items pass through untouched. The full episode list is
     * still preserved in kidsShowIndex for click-to-detail resolution.
     *
     * The representative also has its name rewritten to the cleaned show
     * name so poster titles read "Bluey" instead of "Bluey - S01E03".
     * extractShowName is idempotent, so kidsShowIndex lookups still hit.
     */
    private fun dedupShowEpisodes(items: List<Channel>): List<Channel> {
        val seen = mutableSetOf<String>()
        return items.mapNotNull { ch ->
            if (ch.contentType != ContentType.SERIES) return@mapNotNull ch
            val showName = extractShowName(ch.name)
            if (seen.add(showName)) ch.copy(name = showName) else null
        }
    }

    private fun selectBand(band: KidsDiscovery.AgeBand) {
        if (currentBand == band && contentList.adapter != null) return
        currentBand = band
        bandPrefs.set(band)
        // Update the highlight up front. selectBand is the source of truth
        // for the current band — if we leave the highlight refresh to
        // applyCurrentBand() it never runs on the search-active path
        // (showSearchResults doesn't touch tab styling), so the user can
        // see results from the new band while the old tab stays gold.
        updateTabHighlights()
        // Preserve an active search across band changes so the user doesn't
        // see the typed query but unfiltered shelves underneath. With <2
        // chars (no real search), fall back to shelves for the new band.
        val q = searchInput.text?.toString()?.trim().orEmpty()
        if (q.length >= 2) showSearchResults(q) else applyCurrentBand()
    }

    private fun applyCurrentBand() {
        updateTabHighlights()
        searchJob?.cancel()
        if (allKidsContent.isEmpty()) {
            showingSearchResults = false
            showEmpty()
            return
        }
        searchJob = scope.launch {
            val rows = withContext(Dispatchers.IO) { buildKidsDiscoveryRows(currentBand) }
            if (rows.isEmpty()) showEmpty() else showContent(rows)
            showingSearchResults = false
        }
    }

    /** Build the stack of shelves: Continue Watching → franchises → moods → categories. */
    private fun buildKidsDiscoveryRows(band: KidsDiscovery.AgeBand): List<NetflixRow> {
        // Hide streams already known to fail (404). Matches resolved movie URLs;
        // series wrappers fail per-episode at play time, so this prunes movies.
        val deadUrls = com.vistacore.launcher.data.DeadStreamManager(this).deadUrls()
        val pool = KidsDiscovery.all(allKidsContent, band).filter { it.streamUrl !in deadUrls }
        if (pool.isEmpty()) return emptyList()

        val rows = mutableListOf<NetflixRow>()

        // Continue Watching — oversized hero row at the top. Built from the
        // saved watch entries directly (see Discovery.continueWatchingTiles)
        // rather than a catalog join, which missed every series episode because
        // the kids catalog only holds one deduped tile per show.
        val history = WatchHistoryManager(this)
        // Build from the saved entries directly (see Discovery.continueWatchingTiles).
        // Keep only kid-appropriate entries by re-running the kids classifier on
        // the entry name; dedupe series episodes down to one card per show.
        val seenShows = HashSet<String>()
        val cw = Discovery.continueWatchingTiles(
            history = history,
            deadUrls = deadUrls,
            keep = keep@{ entry ->
                val synthetic = Channel(id = "", name = entry.name, streamUrl = entry.streamUrl)
                if (!KidsDiscovery.isKidsItem(synthetic)) return@keep false
                // Dedupe series down to one card per show; movies always pass.
                if (Discovery.isSeriesEntry(entry)) seenShows.add(extractShowName(entry.name)) else true
            }
        )
        if (cw.isNotEmpty()) {
            rows.add(NetflixRow.CategoryRow(
                title = "▶  Pick Up Where You Left Off",
                items = cw,
                hero = true,
                origin = "kids-continue"
            ))
        }
        val seenUrls = Discovery.seenStreamUrls(history)

        // Personalized order inside category rows. Profile is built from the
        // watch history; empty profile (no watches yet, or no enriched
        // entries) means the sort is a no-op so the cold path is unchanged.
        com.vistacore.launcher.data.KeywordCache.ensureLoaded(this)
        val keywordCache = com.vistacore.launcher.data.KeywordCache.snapshot()
        val keywordProfile = Discovery.buildKeywordProfile(history, keywordCache)

        // Franchise shelves — Bluey, Paw Patrol, Disney, Pixar, Marvel, Star Wars, etc.
        for (fr in KidsDiscovery.FRANCHISES) {
            val items = KidsDiscovery.byFranchise(pool, fr, band)
            if (items.isEmpty()) continue
            rows.add(NetflixRow.CategoryRow(
                title = "${fr.emoji}  ${fr.label}",
                items = items,
                tintHex = fr.tintHex,
                origin = "kids-franchise:${fr.key}"
            ))
        }

        // Mood shelves — Animals, Vehicles, Sing-Along, etc. Skip in-progress items
        // so we don't keep showing the same poster after a few rewatches.
        for (mood in KidsDiscovery.MOODS) {
            val items = KidsDiscovery.byMood(pool, mood, band, exclude = seenUrls)
            if (items.size < 3) continue
            rows.add(NetflixRow.CategoryRow(
                title = "${mood.emoji}  ${mood.label}",
                items = items,
                tintHex = mood.tintHex,
                origin = "kids-mood:${mood.key}"
            ))
        }

        // Source categories last — only the largest few, to give a familiar fallback.
        val grouped = pool.groupBy { it.category }
            .filter { (_, list) -> list.size >= 3 }
            .entries.sortedByDescending { it.value.size }
            .take(8)
        for ((cat, items) in grouped) {
            val ordered = Discovery.sortByKeywordSimilarity(
                items = items,
                profile = keywordProfile,
                cache = keywordCache,
                seenUrls = seenUrls
            )
            rows.add(NetflixRow.CategoryRow(cat, ordered))
        }

        // Sparse-band fallback: if nothing above qualified (no franchise
        // matches, no mood >= 3, no category >= 3), the user otherwise
        // sees an empty screen even though `pool` had matching items.
        // Surface them in a single "More for Kids" shelf so the band
        // selection always produces something usable.
        if (rows.isEmpty()) {
            rows.add(NetflixRow.CategoryRow(
                title = "More for Kids",
                items = pool.take(60),
                origin = "kids-fallback"
            ))
        }

        return rows
    }

    /** Resume a Continue Watching tile straight in the player at its saved
     *  position. The tile's streamUrl is the real, already-resolved URL. */
    private fun resumeFromHistory(item: Channel) {
        val resumeMs = WatchHistoryManager(this).getPosition(item.streamUrl)
        startActivity(Intent(this, IPTVPlayerActivity::class.java).apply {
            putExtra(IPTVPlayerActivity.EXTRA_STREAM_URL, item.streamUrl)
            putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_NAME, item.name)
            putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_LOGO, item.logoUrl)
            putExtra(IPTVPlayerActivity.EXTRA_IS_VOD, true)
            if (resumeMs > 0) putExtra(IPTVPlayerActivity.EXTRA_RESUME_POSITION, resumeMs)
        })
    }

    private fun updateTabHighlights() {
        fun style(tab: LinearLayout, label: TextView, selected: Boolean) {
            if (selected) {
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f
                    setColor(0x33FFC107) // kids_yellow 20% opacity
                }
                tab.background = bg
                label.setTextColor(0xFFFFC107.toInt())
            } else {
                tab.background = ColorDrawable(Color.TRANSPARENT)
                label.setTextColor(0xCCB0B8C8.toInt())
            }
        }
        val toddlerLabel = findViewById<TextView>(R.id.kids_tab_movies_label)
        val youngerLabel = findViewById<TextView>(R.id.kids_tab_shows_label)
        val olderLabel = findViewById<TextView>(R.id.kids_tab_live_label)
        val allLabel = findViewById<TextView>(R.id.kids_tab_all_label)
        style(tabToddler, toddlerLabel, currentBand == KidsDiscovery.AgeBand.TODDLER)
        style(tabYounger, youngerLabel, currentBand == KidsDiscovery.AgeBand.YOUNGER)
        style(tabOlder, olderLabel, currentBand == KidsDiscovery.AgeBand.OLDER)
        style(tabAll, allLabel, currentBand == KidsDiscovery.AgeBand.ALL)
    }

    private fun showContent(rows: List<NetflixRow>) {
        contentList.visibility = View.VISIBLE
        emptyView.visibility = View.GONE
        contentList.adapter = KidsNetflixAdapter(rows, this)
        contentList.scrollToPosition(0)
    }

    private fun setupSearch() {
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val query = s?.toString()?.trim() ?: ""
                searchJob?.cancel()
                when {
                    query.length >= 2 -> showSearchResults(query)
                    showingSearchResults -> {
                        // Sub-2-char (including empty) and we were showing
                        // search results / a no-match empty — restore the
                        // shelves so stale results don't linger.
                        applyCurrentBand()
                    }
                    // else: shelves already up; sub-2-char keystroke is a no-op
                }
            }
        })
    }

    private fun showSearchResults(query: String) {
        searchJob?.cancel()
        searchJob = scope.launch {
            val rows = withContext(Dispatchers.IO) {
                val pool = KidsDiscovery.all(allKidsContent, currentBand)
                val results = pool.filter {
                    it.name.contains(query, ignoreCase = true) ||
                            it.category.contains(query, ignoreCase = true)
                }
                if (results.isNotEmpty())
                    listOf(NetflixRow.CategoryRow("Results for \"$query\"", results.take(50)))
                else emptyList()
            }
            if (rows.isNotEmpty()) showContent(rows)
            else {
                contentList.adapter = KidsNetflixAdapter(emptyList(), this@KidsBrowserActivity)
                emptyView.visibility = View.VISIBLE
                emptyView.text = "No results for \"$query\""
            }
            showingSearchResults = true
        }
    }

    /** Upper bound on how long the double-open guard can stay armed. */
    private val ITEM_OPEN_GUARD_TIMEOUT_MS = 15_000L

    /** Guards against a second OK press while an episode fetch is still running. */
    private var itemOpenInFlight = false

    /**
     * Failsafe release for [itemOpenInFlight]. onResume clears it in the normal case
     * (returning from the screen we opened), but a fetch that fails without navigating
     * anywhere would otherwise leave the guard stuck and every poster dead until the user
     * left and came back.
     */
    private val clearItemGuard = Runnable { itemOpenInFlight = false }

    fun onItemClicked(item: Channel) {
        // The "Loading…" panel is not clickable or focusable, so the posters underneath
        // stayed live during a multi-second series fetch. A second press — entirely
        // natural when nothing appears to be happening — stacked another detail screen,
        // sometimes for a different show than the one that eventually opened.
        if (itemOpenInFlight) return
        itemOpenInFlight = true
        handler.removeCallbacks(clearItemGuard)
        handler.postDelayed(clearItemGuard, ITEM_OPEN_GUARD_TIMEOUT_MS)

        // Continue Watching tiles carry the real playable URL — resume directly.
        if (item.id.startsWith(Discovery.CW_RESUME_PREFIX)) {
            resumeFromHistory(item)
            return
        }
        if (item.contentType == ContentType.SERIES) {
            val xtreamSeriesId = if (item.id.startsWith("xt_series_"))
                item.id.removePrefix("xt_series_").toIntOrNull() else null
            // Jellyfin series tiles carry a `jellyfin://series/<id>` marker
            // URL that the player can't actually stream — episode listing has
            // to come from JellyfinClient.getEpisodes(). Without this branch,
            // a Kids user clicking a Jellyfin show would launch the marker
            // URL in IPTVPlayerActivity and see a load failure.
            val jellyfinSeriesId = if (item.id.startsWith("jf_series_"))
                item.id.removePrefix("jf_series_") else null

            if (jellyfinSeriesId != null) {
                val showName = extractShowName(item.name)
                showLoading(true)
                scope.launch {
                    val episodes = withContext(Dispatchers.IO) {
                        try {
                            val prefs = PrefsManager(this@KidsBrowserActivity)
                            val jf = JellyfinClient(
                                JellyfinAuth(prefs.jellyfinServer, prefs.jellyfinUsername, prefs.jellyfinPassword)
                            )
                            jf.authenticate()
                            jf.getEpisodes(jellyfinSeriesId)
                        } catch (_: Exception) { emptyList() }
                    }
                    showLoading(false)
                    if (episodes.isNotEmpty())
                        ShowDetailActivity.launch(
                            this@KidsBrowserActivity, showName, item.category, item.logoUrl, episodes
                        )
                    else
                        Toast.makeText(this@KidsBrowserActivity, "Could not load episodes", Toast.LENGTH_SHORT).show()
                }
            } else if (xtreamSeriesId != null) {
                val showName = extractShowName(item.name)
                showLoading(true)
                scope.launch {
                    val episodes = withContext(Dispatchers.IO) {
                        try {
                            val prefs = PrefsManager(this@KidsBrowserActivity)
                            val auth = XtreamAuth(prefs.xtreamServer, prefs.xtreamUsername, prefs.xtreamPassword)
                            XtreamClient(auth).getSeriesInfo(xtreamSeriesId)
                        } catch (_: Exception) { emptyList() }
                    }
                    showLoading(false)
                    if (episodes.isNotEmpty())
                        ShowDetailActivity.launch(
                            this@KidsBrowserActivity, showName, item.category, item.logoUrl, episodes,
                            xtreamSeriesId = xtreamSeriesId
                        )
                    else
                        Toast.makeText(this@KidsBrowserActivity, "Could not load episodes", Toast.LENGTH_SHORT).show()
                }
            } else {
                // M3U series — always route through ShowDetailActivity, even
                // for single-episode shows, matching VODBrowserActivity's
                // shows path. Skipping straight to the player on size==1
                // bypasses season/episode context and the detail-screen
                // rating gate, so a kids-classified-but-actually-restricted
                // single-episode series would otherwise play unchecked.
                val showName = extractShowName(item.name)
                if (kidsShowIndex == null) {
                    val allSeries = allKidsContent.filter { it.contentType == ContentType.SERIES }
                    kidsShowIndex = allSeries.groupBy { extractShowName(it.name) }
                }
                val episodes = kidsShowIndex?.get(showName) ?: listOf(item)
                ShowDetailActivity.launch(this, showName, item.category, item.logoUrl, episodes)
            }
        } else if (item.contentType == ContentType.MOVIE && item.id.startsWith("xt_vod_")) {
            // Route Xtream movies through MovieDetailActivity so the per-title
            // MPAA gate (applyMpaa) can block restricted titles when Hide
            // Restricted Ratings is on. Without this, a restricted movie
            // that slipped past KidsDiscovery.isKidsItem (e.g. an R-rated
            // film mis-tagged "Family" by the provider) would play
            // straight out of Kids with no second-line check.
            val vodId = item.id.removePrefix("xt_vod_").toIntOrNull() ?: 0
            val year = Regex("""\((\d{4})\)""").find(item.name)?.groupValues?.get(1).orEmpty()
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
            startActivity(Intent(this, IPTVPlayerActivity::class.java).apply {
                putExtra(IPTVPlayerActivity.EXTRA_STREAM_URL, item.streamUrl)
                putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_NAME, item.name)
                putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_LOGO, item.logoUrl)
                if (item.contentType == ContentType.LIVE) {
                    putExtra(IPTVPlayerActivity.EXTRA_CHANNEL_ID, item.id)
                } else {
                    putExtra(IPTVPlayerActivity.EXTRA_IS_VOD, true)
                }
            })
        }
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
        loadingView.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showEmpty() {
        contentList.visibility = View.GONE
        emptyView.visibility = View.VISIBLE
        emptyView.text = "No kids content for this age band.\nTry switching to All Ages."
    }

    override fun onResume() {
        super.onResume()
        // Returning from a detail/player screen — re-arm item opening.
        handler.removeCallbacks(clearItemGuard)
        itemOpenInFlight = false
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
    }
}

// ─── Kids adapter — applies tint/hero/origin from the row metadata. ───

class KidsNetflixAdapter(
    private val rows: List<NetflixRow>,
    private val activity: KidsBrowserActivity
) : RecyclerView.Adapter<KidsNetflixAdapter.RowVH>() {

    override fun getItemCount() = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowVH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_netflix_row, parent, false)
        return RowVH(view)
    }

    override fun onBindViewHolder(holder: RowVH, position: Int) {
        val row = rows[position] as? NetflixRow.CategoryRow ?: return
        holder.bind(row)
    }

    inner class RowVH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val title: TextView = itemView.findViewById(R.id.row_title)
        private val recycler: RecyclerView = itemView.findViewById(R.id.row_recycler)

        fun bind(row: NetflixRow.CategoryRow) {
            title.text = if (row.origin.isNotEmpty()) row.title
                         else "${row.title} (${row.items.size})"
            title.textSize = if (row.hero) 22f else 18f

            // Tinted background wash so kids can navigate by color even
            // before they can read the headers.
            if (row.tintHex.isNotBlank()) {
                try {
                    val base = Color.parseColor(row.tintHex)
                    val bg = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(
                            Color.argb(48, Color.red(base), Color.green(base), Color.blue(base)),
                            Color.TRANSPARENT
                        )
                    )
                    bg.cornerRadius = 20f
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
            val posterAdapter = KidsPosterAdapter(row.items, activity, row.hero, row.tintHex)
            recycler.adapter = posterAdapter
            recycler.clearOnScrollListeners()
            // Reused for a different row now — drop any focus request still pending
            // against the previous row's contents.
            recycler.setTag(R.id.pending_focus_position_tag, null)
        }
    }
}

class KidsPosterAdapter(
    private val items: List<Channel>,
    private val activity: KidsBrowserActivity,
    private val hero: Boolean = false,
    private val tintHex: String = ""
) : RecyclerView.Adapter<KidsPosterAdapter.VH>() {

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        val image: ImageView = itemView.findViewById(R.id.poster_image)
        val title: TextView = itemView.findViewById(R.id.poster_title)
        // The shared poster layout already carries this; Kids just never bound it, so
        // its shelves had NO focus indicator at all — the user navigated blind, with no
        // way to tell what OK would open.
        val focusBorder: View = itemView.findViewById(R.id.poster_focus_border)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_netflix_poster, parent, false)
        // Bigger tiles for the Kids section overall — easier remote targeting.
        // Hero shelves (Continue Watching) get bigger still.
        val density = parent.context.resources.displayMetrics.density
        val widthDp = if (hero) 250 else 220
        val heightDp = if (hero) 360 else 320
        view.layoutParams = view.layoutParams?.also { it.width = (widthDp * density).toInt() }
            ?: ViewGroup.LayoutParams((widthDp * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        (view as? ViewGroup)?.getChildAt(0)?.let { card ->
            card.layoutParams = card.layoutParams?.apply { height = (heightDp * density).toInt() }
        }
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.title.text = item.name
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
        holder.focusBorder.visibility = if (holder.itemView.hasFocus()) View.VISIBLE else View.GONE
        holder.itemView.setOnClickListener { activity.onItemClicked(item) }
        holder.itemView.setOnFocusChangeListener { v, f ->
            holder.focusBorder.visibility = if (f) View.VISIBLE else View.GONE
            MainActivity.animateFocus(v, f)
        }
    }

    override fun getItemCount() = items.size
}
