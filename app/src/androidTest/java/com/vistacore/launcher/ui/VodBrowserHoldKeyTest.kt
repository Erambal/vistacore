package com.vistacore.launcher.ui

import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vistacore.launcher.R
import com.vistacore.launcher.data.ContentCache
import com.vistacore.launcher.data.PrefsManager
import com.vistacore.launcher.iptv.Channel
import com.vistacore.launcher.iptv.ContentType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Drives the real Movies browser with a held D-pad key and watches where the highlight
 * goes. Written for the report "the marker goes out of the section when I hold a
 * direction key to see the rest of the movies in a category".
 *
 * The screen is the genuine [VODBrowserActivity] with its genuine layouts and key
 * handling. Only the catalog is synthetic (a banner and twelve categories of 150 movies,
 * no artwork, no network), handed over through [ContentCache] exactly as Splash does.
 *
 * A hold is injected the way the system delivers one: an initial ACTION_DOWN, then
 * repeats every 50 ms whether or not the app has caught up. The "slow box" variants also
 * stall the main thread at random while the key is down, standing in for a 2 GB box that
 * is decoding posters and reclaiming memory.
 *
 * The rule under test: while only LEFT/RIGHT are pressed, the highlight stays on a poster
 * in the row it started in. Every departure is recorded with the press that preceded it,
 * and the first two are logged (tag VodBrowserHold) with who moved focus and what the row
 * looked like just before.
 *
 * What this showed against release 1.9.1, on an emulator sized like a 1080p TV: holding
 * RIGHT lost the highlight every eight to ten posters. The old stepping gave focus to the
 * next poster while it was still off-screen — attached only as look-ahead for the scroll
 * animation — and the re-layout caused by the highlight border appearing threw off-screen
 * posters away, the focused one included. Focus then sat on the list with nothing lit,
 * and the next press resumed from the first visible poster. Seventy repeats of RIGHT
 * reached poster 1–12. With [stepFocus] the same holds never leave the row.
 *
 * Running it:
 *  - Size the emulator like a TV first: `adb shell wm size 1920x1080`, `wm density 320`.
 *  - On an Android 16 emulator pass `-e pre16 true` (see [pre16]). Real boxes run older
 *    Android TV, and Android 16 scrolls differently on focus.
 *  - If the setup complains about window focus, a system dialog ("… isn't responding")
 *    is on top of the app and swallowing the keys. Dismiss it and run again.
 */
@RunWith(AndroidJUnit4::class)
class VodBrowserHoldKeyTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var scenario: ActivityScenario<VODBrowserActivity>

    private var startRow: RecyclerView? = null
    private val departures = mutableListOf<String>()
    private val furthestRight = mutableListOf<Int>()
    @Volatile private var lastPress = "setup"
    @Volatile private var watching = false

    /**
     * Run with `-e pre16 true` on an Android 16 emulator to behave like the Android TV
     * versions on real boxes. Android 16 makes a second scroll request on every focus
     * gain (View.onFocusChanged → requestRectangleOnScreen, behind the
     * requestRectangleWithSource flag); for a poster that is not on screen yet the
     * rectangle it passes is wrong and the list scrolls far past the row. Older versions
     * do not make that request, so with this on it is ignored.
     */
    private val pre16 = InstrumentationRegistry.getArguments().getString("pre16") == "true"

    /**
     * LinearLayoutManager that ignores scroll requests arriving through
     * View.requestRectangleOnScreen (the 4-argument entry point). RecyclerView's own
     * "keep the focused child on screen" uses the 5-argument one and is untouched.
     */
    private class Pre16Linear(context: Context, orientation: Int) :
        LinearLayoutManager(context, orientation, false) {
        override fun requestChildRectangleOnScreen(
            parent: RecyclerView, child: View, rect: Rect, immediate: Boolean
        ): Boolean = false
    }

    @Before
    fun setUp() {
        val context = instrumentation.targetContext
        // No trailer lookups — they would go out to the network for made-up titles.
        PrefsManager(context).bannerAutoplayTrailer = false

        val rows = mutableListOf<NetflixRow>()
        val all = mutableListOf<Channel>()
        for (c in 1..CATEGORIES) {
            val items = (1..ROW_LENGTH).map { i ->
                Channel(
                    id = "test_${c}_$i",
                    name = "Movie $c-$i",
                    streamUrl = "http://test.invalid/$c/$i.mp4",
                    category = "Category $c",
                    contentType = ContentType.MOVIE,
                )
            }
            all += items
            rows += NetflixRow.CategoryRow("Category $c", items)
        }
        rows.add(0, NetflixRow.Banner(all.first()))
        ContentCache.movieItems = all
        ContentCache.movieRows = rows

        instrumentation.setInTouchMode(false)
        scenario = ActivityScenario.launch(
            Intent(context, VODBrowserActivity::class.java)
                .putExtra(VODBrowserActivity.EXTRA_CONTENT_TYPE, VODBrowserActivity.TYPE_MOVIES)
        )
        scenario.onActivity { activity ->
            activity.window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { oldFocus, newFocus ->
                if (!watching) return@addOnGlobalFocusChangeListener
                note("focus ${posOf(oldFocus)}→${posOf(newFocus)} ${rowState()}")
                // Leaving the row, or landing on the row container itself (no poster lit).
                if (newFocus == null || rowOf(newFocus) !== startRow || newFocus === startRow) {
                    departures += "after $lastPress → ${describe(newFocus)}"
                    if (departures.size <= 2) {
                        Log.i(TAG, "DEPARTURE ${departures.last()} VIA ${storyOf(Throwable())}")
                        Log.i(TAG, "BEFORE IT: " + synchronized(recent) { recent.joinToString(" | ") })
                    }
                }
            }
            if (pre16) {
                val list = activity.findViewById<RecyclerView>(R.id.netflix_list)
                // Each row gets a fresh layout manager when it is bound, so swap it as the
                // row is attached, before it is measured.
                list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
                    override fun onChildViewAttachedToWindow(view: View) {
                        val inner = view.findViewById<RecyclerView>(R.id.row_recycler) ?: return
                        if (inner.layoutManager !is Pre16Linear) {
                            inner.layoutManager = Pre16Linear(activity, RecyclerView.HORIZONTAL)
                        }
                    }
                    override fun onChildViewDetachedFromWindow(view: View) {}
                })
                list.layoutManager = Pre16Linear(activity, RecyclerView.VERTICAL)
            }
        }
        settle()
        var hasWindowFocus = false
        scenario.onActivity { activity ->
            hasWindowFocus = activity.hasWindowFocus()
            activity.findViewById<View>(R.id.banner_play)?.requestFocus()
        }
        assertTrue(
            "test setup: the Movies screen does not have window focus — a system dialog is " +
                "probably on top of it and taking the key presses",
            hasWindowFocus
        )
        settle()
        Log.i(TAG, "launched: ${whereIsFocus()} (pre16=$pre16, sdk=${Build.VERSION.SDK_INT})")

        // Walk down off the banner into a category row and note which row that is.
        for (press in 1..4) {
            tap(KeyEvent.KEYCODE_DPAD_DOWN)
            settle()
            var onPoster = false
            scenario.onActivity { a -> onPoster = a.currentFocus?.let { rowOf(it) } != null }
            if (onPoster) break
        }
        scenario.onActivity { activity ->
            startRow = activity.currentFocus?.let { rowOf(it) }
        }
        assertTrue("test setup: focus should be on a poster, was ${whereIsFocus()}", startRow != null)
        Log.i(TAG, "start: ${whereIsFocus()}")
        watching = true
    }

    @After
    fun tearDown() {
        watching = false
        scenario.close()
        ContentCache.movieItems = null
        ContentCache.movieRows = null
    }

    // ---- Along a row ---------------------------------------------------------------

    @Test
    fun holdRightThenLeft_onAFastDevice_staysInTheRow() {
        holdRightThenLeft(slowBox = false)
    }

    @Test
    fun holdRightThenLeft_onASlowBox_staysInTheRow() {
        holdRightThenLeft(slowBox = true)
    }

    @Test
    fun holdLeftAtTheStartOfTheRow_onASlowBox_staysInTheRow() {
        // Bring the highlight to the first poster, then lean on LEFT.
        hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 10, label = "LEFT to the start")
        settle()
        val stop = startStalls()
        try {
            hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 60, label = "LEFT at start")
            settle()
        } finally {
            stop.set(true)
        }
        Log.i(TAG, "left at start: ${whereIsFocus()}, departures=$departures")
        assertTrue("highlight left the row: $departures", departures.isEmpty())
        assertEquals(0, focusedPosition())
    }

    /** Deep in a category, hold LEFT to go back through the movies. */
    @Test
    fun holdLeftFromDeepInTheRow_onAFastDevice_staysInTheRow() {
        holdLeftFromDeep(slowBox = false)
    }

    @Test
    fun holdLeftFromDeepInTheRow_onASlowBox_staysInTheRow() {
        holdLeftFromDeep(slowBox = true)
    }

    private fun holdRightThenLeft(slowBox: Boolean) {
        val stop = if (slowBox) startStalls() else AtomicBoolean(true)
        try {
            repeat(CYCLES) { cycle ->
                hold(KeyEvent.KEYCODE_DPAD_RIGHT, repeats = 70, label = "RIGHT (cycle ${cycle + 1})")
                settle()
                Log.i(TAG, "slow=$slowBox cycle ${cycle + 1} after RIGHT: ${whereIsFocus()}")
                furthestRight += focusedPosition()
                hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 90, label = "LEFT (cycle ${cycle + 1})")
                settle()
                Log.i(TAG, "slow=$slowBox cycle ${cycle + 1} after LEFT: ${whereIsFocus()}")
            }
        } finally {
            stop.set(true)
        }
        Log.i(TAG, "slow=$slowBox done: ${whereIsFocus()}, departures=$departures")
        assertTrue("highlight left the row: $departures", departures.isEmpty())
        assertTrue(
            "70 repeats of RIGHT should travel well into the row, got to $furthestRight",
            furthestRight.all { it >= 20 }
        )
        // 90 LEFT repeats outrun 70 RIGHT ones, so the highlight must be back at the start.
        assertEquals("should have run back to the first poster", 0, focusedPosition())
    }

    private fun holdLeftFromDeep(slowBox: Boolean) {
        // Put the highlight on poster 100 directly (not under test), then hold LEFT.
        watching = false
        scenario.onActivity { startRow!!.scrollToPosition(DEEP) }
        settle()
        scenario.onActivity {
            startRow!!.findViewHolderForAdapterPosition(DEEP)!!.itemView.requestFocus()
        }
        settle()
        assertEquals("test setup", DEEP, focusedPosition())
        watching = true

        val stop = if (slowBox) startStalls() else AtomicBoolean(true)
        try {
            hold(KeyEvent.KEYCODE_DPAD_LEFT, repeats = 60, label = "LEFT from poster $DEEP")
            settle()
        } finally {
            stop.set(true)
        }
        Log.i(TAG, "slow=$slowBox deep LEFT done: ${whereIsFocus()}, departures=$departures")
        assertTrue("highlight left the row: $departures", departures.isEmpty())
        val end = focusedPosition()
        assertTrue("should have moved left from $DEEP without jumping, ended on $end", end in (DEEP - 61) until DEEP)
    }

    // ---- Between rows --------------------------------------------------------------

    /** One press of DOWN or UP is one row. */
    @Test
    fun downAndUp_moveOneRowPerPress() {
        // On Android 16 without the filter the list overshoots on every focus gain.
        assumeTrue(pre16 || Build.VERSION.SDK_INT < 36)
        watching = false
        assertTrue("setup should start in the first category: ${whereIsFocus()}", whereIsFocus().contains("\"Category 1 "))

        for (press in 1..6) {
            tap(KeyEvent.KEYCODE_DPAD_DOWN)
            settle()
            val where = whereIsFocus()
            Log.i(TAG, "DOWN $press: $where")
            assertTrue("DOWN $press should land in Category ${press + 1}, was $where", where.contains("\"Category ${press + 1} "))
        }
        for (press in 1..6) {
            tap(KeyEvent.KEYCODE_DPAD_UP)
            settle()
            val where = whereIsFocus()
            Log.i(TAG, "UP $press: $where")
            assertTrue("UP $press should land in Category ${6 - press + 1}, was $where", where.contains("\"Category ${6 - press + 1} "))
        }
        tap(KeyEvent.KEYCODE_DPAD_UP)
        settle()
        assertEquals("the banner's Play button", whereIsFocus())
    }

    /** Holding DOWN through the categories ends on a poster; holding UP ends at the top. */
    @Test
    fun holdDownThenUp_onASlowBox_alwaysEndsOnSomethingLit() {
        assumeTrue(pre16 || Build.VERSION.SDK_INT < 36)
        watching = false
        val stop = startStalls()
        try {
            hold(KeyEvent.KEYCODE_DPAD_DOWN, repeats = 25, label = "DOWN")
            settle()
            val bottom = whereIsFocus()
            Log.i(TAG, "after holding DOWN: $bottom")
            assertTrue("after holding DOWN the highlight should be on a poster, was $bottom", bottom.startsWith("poster "))

            hold(KeyEvent.KEYCODE_DPAD_UP, repeats = 40, label = "UP")
            settle()
            val top = whereIsFocus()
            Log.i(TAG, "after holding UP: $top")
            assertTrue(
                "after holding UP the highlight should be at the top of the screen, was $top",
                top == "the banner's Play button" || top == "the search box"
            )
        } finally {
            stop.set(true)
        }
    }

    // ---- Input ---------------------------------------------------------------------

    /** One press and release, waiting for the app to handle it. */
    private fun tap(keyCode: Int) {
        instrumentation.sendKeyDownUpSync(keyCode)
        instrumentation.waitForIdleSync()
        Thread.sleep(250)
    }

    /**
     * Hold a key: first ACTION_DOWN, the system's initial delay, then a repeat every
     * 50 ms. Injected without waiting for the app, as a real held key is — if the main
     * thread is behind, the repeats queue up and arrive in a burst.
     */
    private fun hold(keyCode: Int, repeats: Int, label: String) {
        val ui = instrumentation.uiAutomation
        val downTime = SystemClock.uptimeMillis()
        fun event(action: Int, repeat: Int) = KeyEvent(
            downTime, SystemClock.uptimeMillis(), action, keyCode, repeat, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD
        )
        for (i in 0..repeats) {
            lastPress = "$label #$i"
            note("key #$i")
            ui.injectInputEvent(event(KeyEvent.ACTION_DOWN, i), false)
            Thread.sleep(if (i == 0) 400L else 50L)
        }
        ui.injectInputEvent(event(KeyEvent.ACTION_UP, 0), true)
    }

    /**
     * Stall the main thread at random until the returned flag is set: 60–250 ms every
     * 100–300 ms. Seeded, so a failure replays.
     */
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
        repeat(4) {
            instrumentation.waitForIdleSync()
            Thread.sleep(200)
        }
    }

    // ---- What happened? ------------------------------------------------------------

    /** The last few key presses and focus moves, for the log line after a departure. */
    private val recent = ArrayDeque<String>()

    private fun note(what: String) = synchronized(recent) {
        recent.addLast("${SystemClock.uptimeMillis() % 100000} $what")
        while (recent.size > 14) recent.removeFirst()
    }

    private fun posOf(view: View?): String {
        if (view == null) return "none"
        val lp = view.layoutParams as? RecyclerView.LayoutParams ?: return view.javaClass.simpleName
        return "p${lp.viewLayoutPosition}"
    }

    /** The start row as it stands: scroll state and which posters are attached where. */
    private fun rowState(): String {
        val row = startRow ?: return ""
        val lm = row.layoutManager ?: return ""
        val kids = (0 until row.childCount).joinToString(",") { i ->
            val c = row.getChildAt(i); "${row.getChildLayoutPosition(c)}@${c.left}"
        }
        return "[scroll=${row.scrollState} smooth=${lm.isSmoothScrolling} inLayout=${row.isComputingLayout} kids=$kids]"
    }

    /** The frames of a stack that say who moved focus, innermost first. */
    private fun storyOf(t: Throwable): String = t.stackTrace
        .filter { f ->
            f.className.startsWith("androidx.recyclerview") ||
                f.className.startsWith("com.vistacore") ||
                f.className.startsWith("android.view.View")
        }
        .filterNot { it.className.contains("VodBrowserHoldKeyTest") }
        .filterNot { it.methodName == "onRequestFocusInDescendants" || it.methodName == "requestFocus" }
        .take(22)
        .joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    // ---- Where is focus? -----------------------------------------------------------

    /** The horizontal poster row containing [view], or null if it is not in one. */
    private fun rowOf(view: View): RecyclerView? {
        var v: View? = view
        while (v != null) {
            if (v is RecyclerView && v.id == R.id.row_recycler) return v
            v = v.parent as? View
        }
        return null
    }

    private fun describe(view: View?): String {
        if (view == null) return "nothing focused"
        val row = rowOf(view)
        return when {
            view.id == R.id.banner_play -> "the banner's Play button"
            view.id == R.id.netflix_search_input -> "the search box"
            view === row -> "the row container itself (no poster lit)"
            view is RecyclerView && view.id == R.id.netflix_list -> "the whole list (no poster lit)"
            row != null -> {
                val title = (row.parent as? View)?.findViewById<TextView>(R.id.row_title)?.text
                val pos = row.findContainingItemView(view)?.let { row.getChildAdapterPosition(it) }
                "poster $pos in \"$title\"" + if (startRow == null || row === startRow) "" else " (a different row)"
            }
            else -> view.javaClass.simpleName
        }
    }

    private fun whereIsFocus(): String {
        var where = ""
        scenario.onActivity { where = describe(it.currentFocus) }
        return where
    }

    private fun focusedPosition(): Int {
        var position = -1
        scenario.onActivity { activity ->
            val focused = activity.currentFocus ?: return@onActivity
            val row = rowOf(focused) ?: return@onActivity
            if (row === startRow) {
                position = row.findContainingItemView(focused)?.let { row.getChildAdapterPosition(it) } ?: -1
            }
        }
        return position
    }

    private companion object {
        const val TAG = "VodBrowserHold"
        const val CATEGORIES = 12
        const val ROW_LENGTH = 150
        const val CYCLES = 3
        const val DEEP = 100
    }
}
