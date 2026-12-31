package com.vistacore.launcher.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vistacore.launcher.R
import com.vistacore.launcher.data.ContentCache
import com.vistacore.launcher.data.FavoritesManager
import com.vistacore.launcher.data.RecentChannelsManager
import com.vistacore.launcher.iptv.Channel
import com.vistacore.launcher.iptv.ContentType
import com.vistacore.launcher.system.ChannelUpdateWorker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Switches between category filters with the remote and checks what the user is left
 * looking at: on the Simple Rows home ("Categories" tile → pick a category) and in Live
 * TV ("Category: … ▾" button → pick a category).
 *
 * Both screens are the real activities. The catalog is synthetic: live channels are
 * written to the on-disk channel cache the way the background refresh writes them, and
 * movies / shows are handed over through [ContentCache]. Stream URLs point at
 * `test.invalid`, so nothing is fetched.
 *
 * After every switch the rule is the same: the list shows the chosen category from its
 * first item, and the highlight never leaves that list on the way.
 *
 * What this showed against release 1.9.1:
 *  - Live TV kept the previous list's scroll position. Browse to channel 28 in All, pick
 *    a 40-channel category, and it opened on its 28th channel.
 *  - On the home screen the highlight flashed up to the Search chip and back on every
 *    category change.
 *
 * One thing it cannot tell you: on a phone emulator the picker opens with the highlight
 * on its first entry, not on the active category. That comes from the device type (the
 * framework's default touch mode), so it says nothing about a TV box. The test therefore
 * always walks to the top of the picker before counting down to an entry.
 *
 * Run it like VodBrowserHoldKeyTest: TV-sized emulator, `-e pre16 true` on Android 16.
 */
@RunWith(AndroidJUnit4::class)
class CategoryFilterSwitchTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** See VodBrowserHoldKeyTest.pre16 — pass `-e pre16 true` on an Android 16 emulator. */
    private val pre16 = InstrumentationRegistry.getArguments().getString("pre16") == "true"

    private class Pre16Linear(context: Context, orientation: Int) :
        LinearLayoutManager(context, orientation, false) {
        override fun requestChildRectangleOnScreen(
            parent: RecyclerView, child: View, rect: Rect, immediate: Boolean
        ): Boolean = false
    }

    private val focusLog = mutableListOf<String>()
    @Volatile private var describer: (View?) -> String = { it?.javaClass?.simpleName ?: "nothing" }

    @Before
    fun setUp() {
        val live = (1..LIVE_CATS).flatMap { c ->
            (1..LIVE_PER_CAT).map { i ->
                Channel(
                    id = "live_${c}_$i", name = "LiveC$c N${"%02d".format(i)}",
                    streamUrl = "http://test.invalid/live/$c/$i.ts",
                    category = "LCat$c", number = (c - 1) * LIVE_PER_CAT + i,
                    contentType = ContentType.LIVE,
                )
            }
        }
        ChannelUpdateWorker.cacheChannels(context, live, ChannelUpdateWorker.LIVE_ONLY)

        ContentCache.movieItems = (1..MOVIE_CATS).flatMap { c ->
            (1..MOVIES_PER_CAT).map { i ->
                Channel(
                    id = "mov_${c}_$i", name = "MovieC$c N${"%02d".format(i)}",
                    streamUrl = "http://test.invalid/movie/$c/$i.mp4",
                    category = "MCat$c", contentType = ContentType.MOVIE,
                )
            }
        }
        ContentCache.showItems = (1..SHOW_CATS).flatMap { c ->
            (1..SHOWS_PER_CAT).map { i ->
                Channel(
                    id = "show_${c}_$i", name = "ShowC$c N${"%02d".format(i)}",
                    streamUrl = "http://test.invalid/show/$c/$i.mp4",
                    category = "SCat$c", contentType = ContentType.SERIES,
                )
            }
        }

        // Three recents and three favourites, from categories 2 and 3.
        val recents = RecentChannelsManager(context)
        recents.clearRecents()
        listOf("live_2_5", "live_3_7", "live_2_9").forEach { recents.addRecent(it) }
        val favorites = FavoritesManager(context)
        favorites.getFavoriteChannelIds().forEach { favorites.removeFavoriteChannel(it) }
        listOf("live_3_1", "live_3_2", "live_2_1").forEach { favorites.addFavoriteChannel(it) }

        instrumentation.setInTouchMode(false)
    }

    @After
    fun tearDown() {
        ContentCache.movieItems = null
        ContentCache.showItems = null
    }

    // ---- Simple Rows home ----------------------------------------------------------

    @Test
    fun home_switchingCategories_showsTheChosenCategoryAndKeepsTheHighlightInTheRow() {
        homeSwitching(slowBox = false)
    }

    @Test
    fun home_switchingCategories_onASlowBox_showsTheChosenCategoryAndKeepsTheHighlightInTheRow() {
        homeSwitching(slowBox = true)
    }

    private fun homeSwitching(slowBox: Boolean) {
        val scenario = ActivityScenario.launch(HomeSimpleRowsActivity::class.java)
        val problems = mutableListOf<String>()
        try {
            scenario.onActivity { a ->
                describer = { v -> describeHome(a, v) }
                watchFocus(a)
                if (pre16) {
                    for (id in HOME_ROWS.keys) {
                        a.findViewById<RecyclerView>(id).layoutManager = Pre16Linear(a, RecyclerView.HORIZONTAL)
                    }
                }
            }
            settle()
            requireWindowFocus(scenario)
            Log.i(TAG, "home launched (slow=$slowBox, pre16=$pre16): ${where(scenario)}")

            val stop = if (slowBox) startStalls() else AtomicBoolean(true)
            try {
                // Dialog order for Live: All, Recents, Favorites, LCat1..6.
                // For Movies / Shows: All, then the categories.
                val plan = listOf(
                    Pick(R.id.hs_live_row, R.id.hs_live_header, 3, "LiveC1", "Live TV · LCat1"),
                    Pick(R.id.hs_live_row, R.id.hs_live_header, 6, "LiveC4", "Live TV · LCat4"),
                    Pick(R.id.hs_live_row, R.id.hs_live_header, 1, null, "Live TV · Recents"),
                    Pick(R.id.hs_live_row, R.id.hs_live_header, 2, null, "Live TV · Favorites"),
                    Pick(R.id.hs_live_row, R.id.hs_live_header, 0, "LiveC1", "Live TV"),
                    Pick(R.id.hs_movies_row, R.id.hs_movies_header, 2, "MovieC2", "Movies · MCat2"),
                    Pick(R.id.hs_movies_row, R.id.hs_movies_header, 5, "MovieC5", "Movies · MCat5"),
                    Pick(R.id.hs_movies_row, R.id.hs_movies_header, 0, "MovieC1", "Movies"),
                    Pick(R.id.hs_shows_row, R.id.hs_shows_header, 3, "ShowC3", "TV Shows · SCat3"),
                    Pick(R.id.hs_shows_row, R.id.hs_shows_header, 1, "ShowC1", "TV Shows · SCat1"),
                )
                for (pick in plan) {
                    // Walk the highlight a little way along the row first, as a user
                    // browsing would have, then go to its Categories tile and open it.
                    focusTile(scenario, pick.rowId, 1)
                    repeat(7) { tap(KeyEvent.KEYCODE_DPAD_RIGHT) }
                    focusTile(scenario, pick.rowId, 0)
                    synchronized(focusLog) { focusLog.clear() }

                    tap(KeyEvent.KEYCODE_DPAD_CENTER)           // open the picker
                    Thread.sleep(700)
                    chooseEntry(pick.index)
                    settle(); settle()

                    val state = homeRowState(scenario, pick.rowId, pick.headerId)
                    val focus = where(scenario)
                    val path = synchronized(focusLog) { focusLog.joinToString(" → ") }
                    Log.i(TAG, "home pick '${pick.header}': focus=$focus | $state | focus path: $path")

                    if (!state.header.equals(pick.header, ignoreCase = true)) {
                        problems += "'${pick.header}': header reads '${state.header}'"
                    }
                    if (state.firstVisible != 0) {
                        problems += "'${pick.header}': row starts at tile ${state.firstVisible}, not at its beginning"
                    }
                    if (pick.prefix != null && state.labels.drop(1).any { !it.startsWith(pick.prefix) }) {
                        problems += "'${pick.header}': row shows ${state.labels}"
                    }
                    val strayed = synchronized(focusLog) { focusLog.filter { it.endsWith(" chip") } }
                    if (strayed.isNotEmpty()) {
                        problems += "'${pick.header}': highlight jumped to ${strayed.first()} on the way"
                    }
                    if (!focus.startsWith("${HOME_ROWS[pick.rowId]} tile 1 ")) {
                        problems += "'${pick.header}': highlight ended on $focus"
                    }
                }
            } finally {
                stop.set(true)
            }
        } finally {
            scenario.close()
        }
        Log.i(TAG, "home (slow=$slowBox) problems: $problems")
        assertTrue("switching categories on the home screen: $problems", problems.isEmpty())
    }

    private data class Pick(val rowId: Int, val headerId: Int, val index: Int, val prefix: String?, val header: String)

    private data class RowState(val header: String, val count: Int, val firstVisible: Int, val labels: List<String>) {
        override fun toString() = "header='$header' tiles=$count firstVisible=$firstVisible shows=$labels"
    }

    private fun homeRowState(scenario: ActivityScenario<HomeSimpleRowsActivity>, rowId: Int, headerId: Int): RowState {
        lateinit var state: RowState
        scenario.onActivity { a ->
            val row = a.findViewById<RecyclerView>(rowId)
            val lm = row.layoutManager as LinearLayoutManager
            val labels = (0 until row.childCount).map { i ->
                row.getChildAt(i).findViewById<TextView>(R.id.nf_label)?.text?.toString().orEmpty()
            }
            state = RowState(
                header = a.findViewById<TextView>(headerId).text.toString(),
                count = row.adapter?.itemCount ?: 0,
                firstVisible = lm.findFirstVisibleItemPosition(),
                labels = labels,
            )
        }
        return state
    }

    private fun focusTile(scenario: ActivityScenario<HomeSimpleRowsActivity>, rowId: Int, position: Int) {
        scenario.onActivity { a -> a.findViewById<RecyclerView>(rowId).scrollToPosition(position) }
        settle()
        scenario.onActivity { a ->
            a.findViewById<RecyclerView>(rowId).findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
        }
        settle()
    }

    private fun describeHome(a: Activity, view: View?): String {
        if (view == null) return "nothing"
        when (view.id) {
            R.id.hs_btn_search -> return "the Search chip"
            R.id.hs_btn_help -> return "the Help chip"
            R.id.hs_btn_settings -> return "the Settings chip"
        }
        for ((id, name) in HOME_ROWS) {
            val row = a.findViewById<RecyclerView>(id)
            if (view === row) return "$name row itself (no tile lit)"
            val item = row.findContainingItemView(view) ?: continue
            val pos = item.getTag(R.id.tile_position_tag)
            val label = item.findViewById<TextView>(R.id.nf_label)?.text
            return "$name tile $pos '$label'"
        }
        return view.javaClass.simpleName
    }

    // ---- Live TV -------------------------------------------------------------------

    @Test
    fun liveTv_switchingCategories_showsTheChosenCategoryFromItsFirstChannel() {
        val scenario = ActivityScenario.launch(LiveTVImmersiveActivity::class.java)
        val problems = mutableListOf<String>()
        try {
            scenario.onActivity { a ->
                describer = { v -> describeLive(a, v) }
                watchFocus(a)
            }
            settle(); settle()
            requireWindowFocus(scenario)
            Log.i(TAG, "live launched: ${where(scenario)} | ${liveState(scenario)}")

            // Picker order: Recent, Favorites, All, LCat1..6 (no sports channels here).
            // The screen opens on Recent (index 0).
            val plan = listOf(
                LivePick(2, "All", LIVE_CATS * LIVE_PER_CAT, "LiveC1 N01", browse = 0),
                LivePick(5, "LCat3", LIVE_PER_CAT, "LiveC3 N01", browse = 25),
                LivePick(6, "LCat4", LIVE_PER_CAT, "LiveC4 N01", browse = 12),
                LivePick(1, "Favorites", 3, "LiveC3 N01", browse = 12),
                LivePick(3, "LCat1", LIVE_PER_CAT, "LiveC1 N01", browse = 1),
                LivePick(2, "All", LIVE_CATS * LIVE_PER_CAT, "LiveC1 N01", browse = 20),
            )
            for (pick in plan) {
                // Browse along the current list first, then go up to the picker.
                if (pick.browse > 0) {
                    scenario.onActivity { a ->
                        val ribbon = a.findViewById<RecyclerView>(R.id.imm_channel_ribbon)
                        (ribbon.findViewHolderForAdapterPosition(0)?.itemView ?: ribbon.getChildAt(0))?.requestFocus()
                    }
                    settle()
                    repeat(pick.browse) { tap(KeyEvent.KEYCODE_DPAD_RIGHT) }
                    settle()
                }
                val before = liveState(scenario)
                scenario.onActivity { a -> a.findViewById<Button>(R.id.imm_category_chips).requestFocus() }
                settle()
                synchronized(focusLog) { focusLog.clear() }

                tap(KeyEvent.KEYCODE_DPAD_CENTER)
                Thread.sleep(700)
                chooseEntry(pick.index)
                settle(); settle()

                val state = liveState(scenario)
                val focus = where(scenario)
                // Then the natural next press: DOWN into the list.
                tap(KeyEvent.KEYCODE_DPAD_DOWN)
                settle()
                val afterDown = where(scenario)
                val path = synchronized(focusLog) { focusLog.joinToString(" → ") }
                Log.i(TAG, "live pick '${pick.name}': before=[$before] after=[$state] focus=$focus, DOWN → $afterDown | path: $path")

                if (!state.button.contains(pick.name)) problems += "'${pick.name}': button reads '${state.button}'"
                if (state.count != pick.count) problems += "'${pick.name}': ${state.count} channels listed, expected ${pick.count}"
                if (state.firstVisible != 0) {
                    problems += "'${pick.name}': list opens at channel ${state.firstVisible + 1} " +
                        "(${state.firstLabel}), not its first channel — it was at ${before.firstVisible + 1} in the previous category"
                } else if (!state.firstLabel.contains(pick.first)) {
                    problems += "'${pick.name}': first channel shown is '${state.firstLabel}', expected ${pick.first}"
                }
                if (!afterDown.startsWith("channel ")) problems += "'${pick.name}': DOWN from the picker landed on $afterDown"
            }
        } finally {
            scenario.close()
        }
        Log.i(TAG, "live problems: $problems")
        assertTrue("switching categories in Live TV: $problems", problems.isEmpty())
    }

    private data class LivePick(val index: Int, val name: String, val count: Int, val first: String, val browse: Int)

    private data class LiveState(val button: String, val count: Int, val firstVisible: Int, val firstLabel: String) {
        override fun toString() = "button='$button' channels=$count firstVisible=$firstVisible '$firstLabel'"
    }

    private fun liveState(scenario: ActivityScenario<LiveTVImmersiveActivity>): LiveState {
        lateinit var state: LiveState
        scenario.onActivity { a ->
            val ribbon = a.findViewById<RecyclerView>(R.id.imm_channel_ribbon)
            val lm = ribbon.layoutManager as LinearLayoutManager
            val first = lm.findFirstVisibleItemPosition()
            state = LiveState(
                button = a.findViewById<Button>(R.id.imm_category_chips).text.toString(),
                count = ribbon.adapter?.itemCount ?: 0,
                firstVisible = first,
                firstLabel = lm.findViewByPosition(first)?.let { textsOf(it) }.orEmpty(),
            )
        }
        return state
    }

    private fun describeLive(a: Activity, view: View?): String {
        if (view == null) return "nothing"
        when (view.id) {
            R.id.imm_category_chips -> return "the Category button"
            R.id.imm_channel_search -> return "the search box"
        }
        val ribbon = a.findViewById<RecyclerView>(R.id.imm_channel_ribbon)
        if (view === ribbon) return "the channel list itself (nothing lit)"
        val item = ribbon.findContainingItemView(view)
        if (item != null) return "channel ${ribbon.getChildAdapterPosition(item) + 1} '${textsOf(item)}'"
        return view.javaClass.simpleName
    }

    private fun textsOf(view: View): String {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v is TextView && v.visibility == View.VISIBLE && v.text.isNotBlank()) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(view)
        return out.joinToString(" / ")
    }

    // ---- Shared --------------------------------------------------------------------

    private fun watchFocus(activity: Activity) {
        activity.window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            synchronized(focusLog) { if (focusLog.size < 40) focusLog += describer(newFocus) }
        }
    }

    private fun <A : Activity> where(scenario: ActivityScenario<A>): String {
        var where = ""
        scenario.onActivity { where = describer(it.currentFocus) }
        return where
    }

    private fun <A : Activity> requireWindowFocus(scenario: ActivityScenario<A>) {
        var focused = false
        scenario.onActivity { focused = it.hasWindowFocus() }
        assertTrue(
            "test setup: the screen does not have window focus — a system dialog is probably " +
                "on top of it and taking the key presses",
            focused
        )
    }

    /** In an open picker: go to the first entry, down to [index], and choose it. */
    private fun chooseEntry(index: Int) {
        repeat(12) { tap(KeyEvent.KEYCODE_DPAD_UP) }
        repeat(index) { tap(KeyEvent.KEYCODE_DPAD_DOWN) }
        tap(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    private fun tap(keyCode: Int) {
        instrumentation.sendKeyDownUpSync(keyCode)
        Thread.sleep(180)
    }

    private fun startStalls(): AtomicBoolean {
        val stop = AtomicBoolean(false)
        val random = Random(1996)
        Thread {
            while (!stop.get()) {
                val stall = 60L + random.nextInt(190)
                mainHandler.post { if (!stop.get()) Thread.sleep(stall) }
                Thread.sleep(100L + random.nextInt(200))
            }
        }.start()
        return stop
    }

    private fun settle() {
        repeat(3) {
            instrumentation.waitForIdleSync()
            Thread.sleep(200)
        }
    }

    private companion object {
        const val TAG = "FilterSwitch"
        const val LIVE_CATS = 6
        const val LIVE_PER_CAT = 40
        const val MOVIE_CATS = 8
        const val MOVIES_PER_CAT = 60
        const val SHOW_CATS = 5
        const val SHOWS_PER_CAT = 30
        val HOME_ROWS = linkedMapOf(
            R.id.hs_continue_row to "Continue",
            R.id.hs_live_row to "Live",
            R.id.hs_movies_row to "Movies",
            R.id.hs_shows_row to "Shows",
            R.id.hs_apps_row to "Apps",
        )
    }
}
