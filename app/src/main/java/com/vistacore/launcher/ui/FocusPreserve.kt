package com.vistacore.launcher.ui

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vistacore.launcher.R

/**
 * D-pad-safe adapter swapping.
 *
 * Every list in this app refreshes by constructing a brand-new adapter and assigning it
 * (`list.adapter = SomeAdapter(...)`). That detaches every view, including the one holding
 * focus — so on a TV the cursor silently vanishes and the scroll position resets. It
 * happens on the most ordinary actions: tuning a channel, toggling a favourite, the EPG
 * arriving, typing a character into a search box.
 *
 * There is no visible pointer on a TV, so a user who loses focus has no idea where they
 * are. The senior this launcher was built for reads it as "the remote stopped working".
 *
 * Use [setAdapterPreservingFocus] instead of assigning `.adapter` directly whenever the
 * list can be rebuilt while the user is browsing it.
 */
object FocusPreserve {
    /** Layout passes to wait for the target row before giving up. */
    const val MAX_RESTORE_ATTEMPTS = 8

    /**
     * Should a horizontal D-pad press at [position] be pinned rather than allowed to
     * search outside the list?
     *
     * True only at the two ends. Pulled out of [RibbonLayoutManager] so the boundary
     * arithmetic can be tested without a Context or a live RecyclerView — an
     * off-by-one here either re-opens the focus-escape bug or traps the user on the
     * last channel, and neither is obvious from reading it.
     *
     * [movingRight] false means LEFT. [itemCount] of 0 pins, since there is nowhere
     * to go at all.
     */
    fun shouldPinFocus(position: Int, movingRight: Boolean, itemCount: Int): Boolean {
        if (itemCount <= 0) return true
        if (position < 0 || position >= itemCount) return false
        val target = if (movingRight) position + 1 else position - 1
        return target < 0 || target >= itemCount
    }

    /**
     * Where a one-item D-pad step from [position] lands, or null when there is nowhere
     * to go: either end of the list, an empty list, or a position we cannot trust.
     *
     * Null always means "stay exactly where you are". Unlike [shouldPinFocus], a stale
     * position is NOT handed back to the framework here — in the poster rows the
     * framework's answer to "I don't know" is to pick the nearest focusable anywhere in
     * the window, which is the bug this exists to prevent.
     */
    fun stepTarget(position: Int, forward: Boolean, itemCount: Int): Int? {
        if (itemCount <= 0 || position < 0 || position >= itemCount) return null
        val target = if (forward) position + 1 else position - 1
        return target.takeIf { it in 0 until itemCount }
    }
}

/**
 * Move D-pad focus one item along this list, from [from], without ever animating toward
 * a position. Always handles the press itself; the caller should consume the key.
 *
 * This replaces `smoothScrollToPosition(target)` + a posted `requestFocus`, which is how
 * the highlight used to drop out of a poster row while RIGHT was held (reproduced with
 * VodBrowserHoldKeyTest against release 1.9.1):
 *
 * While `smoothScrollToPosition` is running, the layout manager keeps an extra screenful
 * of items attached ahead of the scroll. The old code found the next poster among those
 * and focused it while it was still beyond the edge of the screen. Focusing a poster
 * shows its highlight border, which requests a layout — and by then the look-ahead was
 * over, so that layout discarded everything off-screen, the focused poster included.
 * Focus was cleared mid-layout and came to rest on the list itself with nothing lit; the
 * next press, finding no poster focused, fell through to the default focus search and
 * resumed from the first visible poster. Seventy repeats of RIGHT travelled about ten
 * posters.
 *
 * Here there is no scroll animation toward a position, so nothing is attached that is
 * not at least partly on screen:
 *  - target already laid out → `requestFocus`. RecyclerView then scrolls by exactly the
 *    distance needed to reveal it.
 *  - target not laid out → `scrollToPosition`, which is a layout pass, not an animation.
 *    It places the target at the edge it entered from with [from] right beside it, and
 *    focus moves across once that layout has run.
 *
 * A pending target is remembered in a view tag so that a request overtaken by a later
 * key press is dropped instead of yanking the highlight backwards when it finally runs.
 */
fun RecyclerView.stepFocus(from: Int, forward: Boolean) {
    val target = FocusPreserve.stepTarget(from, forward, adapter?.itemCount ?: 0) ?: return

    val holder = findViewHolderForAdapterPosition(target)
    if (holder != null) {
        setTag(R.id.pending_focus_position_tag, null)
        holder.itemView.requestFocus()
        return
    }

    setTag(R.id.pending_focus_position_tag, target)
    scrollToPosition(target)
    focusPendingPosition(target, attempt = 0)
}

private fun RecyclerView.focusPendingPosition(target: Int, attempt: Int) {
    post {
        // A newer press replaced or satisfied this request — it is stale, drop it.
        if (getTag(R.id.pending_focus_position_tag) != target) return@post

        val holder = findViewHolderForAdapterPosition(target)
        when {
            holder != null -> {
                setTag(R.id.pending_focus_position_tag, null)
                holder.itemView.requestFocus()
            }
            attempt < FocusPreserve.MAX_RESTORE_ATTEMPTS -> focusPendingPosition(target, attempt + 1)
            else -> setTag(R.id.pending_focus_position_tag, null)
        }
    }
}

/**
 * Focus something inside the row at [rowPosition] of this (vertical) list of rows, once
 * that row is laid out.
 *
 * [tryFocus] does the actual work and returns true when focus has landed. [stillWanted]
 * lets the caller cancel a request that a later key press has superseded.
 *
 * Built the same way as [stepFocus], for the same reason: nothing is focused while it is
 * attached only as look-ahead for a scroll animation. Adjacent rows are usually already
 * laid out, in which case this focuses immediately and RecyclerView's own bounded scroll
 * reveals the row. Otherwise it jumps with `scrollToPosition` (a layout pass) and focuses
 * once the row exists.
 *
 * If the row never produces a focusable target, focus is put on the row itself rather
 * than left wherever it was — a highlight in roughly the right place beats none.
 */
fun RecyclerView.focusRowWhenLaidOut(
    rowPosition: Int,
    stillWanted: () -> Boolean,
    tryFocus: () -> Boolean,
    attempt: Int = 0,
) {
    post {
        if (!stillWanted()) return@post
        if (tryFocus()) return@post

        if (attempt == 0) scrollToPosition(rowPosition)
        if (attempt < FocusPreserve.MAX_RESTORE_ATTEMPTS) {
            focusRowWhenLaidOut(rowPosition, stillWanted, tryFocus, attempt + 1)
        } else {
            findViewHolderForAdapterPosition(rowPosition)?.itemView?.requestFocus()
        }
    }
}

/**
 * Horizontal layout manager for the channel ribbons that refuses to let D-pad focus
 * escape sideways.
 *
 * Holding RIGHT to run through a few hundred channels used to end with the cursor
 * jumping up into the SEARCH / MOVIES / TV SHOWS bar. Nothing was rebuilding the list
 * — the cause is the end of the ribbon. Once there is no next item, focusSearch finds
 * nothing inside the RecyclerView, so the framework widens the search to the whole
 * window and the top bar is what it lands on.
 *
 * A sighted user with a mouse would see the cursor move. On a TV the ribbon simply
 * stops responding to RIGHT and the highlight is somewhere else entirely, which reads
 * as the remote misbehaving. Pinning focus at the ends is what a channel list should
 * do anyway: run out of channels and stay put.
 *
 * Only LEFT/RIGHT are pinned. UP and DOWN still leave the ribbon normally, so the top
 * bar and the category button stay reachable on purpose rather than by accident.
 */
class RibbonLayoutManager(context: Context) :
    LinearLayoutManager(context, HORIZONTAL, false) {

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        if (direction != View.FOCUS_LEFT && direction != View.FOCUS_RIGHT) {
            return super.onInterceptFocusSearch(focused, direction)
        }

        // `focused` can be a descendant of the row (the favourite heart, say), so
        // resolve up to the row itself before asking for its adapter position.
        val itemView = findContainingItemView(focused)
            ?: return super.onInterceptFocusSearch(focused, direction)
        val position = getPosition(itemView)
        if (position == RecyclerView.NO_POSITION) {
            return super.onInterceptFocusSearch(focused, direction)
        }

        // Returning `focused` means "focus stays exactly here" — the framework never
        // gets to widen the search. Anywhere in the middle of the list we defer to the
        // default handling, which scrolls the next row into view.
        val pin = FocusPreserve.shouldPinFocus(
            position = position,
            movingRight = direction == View.FOCUS_RIGHT,
            itemCount = itemCount
        )
        return if (pin) focused else super.onInterceptFocusSearch(focused, direction)
    }
}

/**
 * Replace this RecyclerView's adapter, restoring scroll position and D-pad focus.
 *
 * If focus was inside the list, it is returned to the same adapter position after the new
 * adapter lays out — clamped to the new item count, so a refresh that shortened the list
 * still lands somewhere sensible instead of nowhere. If focus was elsewhere on screen it
 * is left alone: stealing it back would be its own bug.
 */
fun RecyclerView.setAdapterPreservingFocus(next: RecyclerView.Adapter<*>?) {
    val hadFocus = hasFocus()
    val focusedPosition = if (hadFocus) {
        findFocus()
            ?.let { focused -> findContainingViewHolder(focused)?.bindingAdapterPosition }
            ?.takeIf { it != RecyclerView.NO_POSITION }
    } else null

    // Scroll offset lives in the LayoutManager, which survives the adapter swap.
    val layoutState = layoutManager?.onSaveInstanceState()

    adapter = next

    layoutState?.let { layoutManager?.onRestoreInstanceState(it) }

    if (hadFocus) requestFocusAtPosition(focusedPosition ?: 0)
}

/**
 * Ask for focus on [position] once the row exists.
 *
 * The ViewHolder is usually not attached yet on the frame the adapter is swapped, and for
 * an off-screen position it will not exist until we scroll to it — hence the bounded
 * retry rather than a single `post`.
 */
fun RecyclerView.requestFocusAtPosition(position: Int, attempt: Int = 0) {
    post {
        val count = adapter?.itemCount ?: 0
        if (count == 0) return@post // nothing to focus; caller decides where to go

        val target = position.coerceIn(0, count - 1)
        val holder = findViewHolderForAdapterPosition(target)
        if (holder != null) {
            holder.itemView.requestFocus()
        } else if (attempt < FocusPreserve.MAX_RESTORE_ATTEMPTS) {
            scrollToPosition(target)
            requestFocusAtPosition(position, attempt + 1)
        }
    }
}
