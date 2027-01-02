package org.coldsol.signer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow

/**
 * The values of a request that must have been on the screen before it can be signed: recipients, spenders and the like.
 * With a large font or many warnings they start below the visible part, while the sign button is always in reach.
 */
@OptIn(ExperimentalFoundationApi::class)
class MustSee {
    private class Item(val key: Any, val view: BringIntoViewRequester) { val seen = SeenRange(); var width = 0f }
    private val known = HashMap<Any, Item>()
    private val unseen = mutableStateListOf<Item>()

    val left: Int get() = unseen.size

    /** Scrolls to the first value that has not been seen, by at most [step] pixels of it. */
    suspend fun showNext(step: Float) {
        val item = unseen.firstOrNull() ?: return
        // Only the next part: a long message is read on from where it was left, not jumped to its end.
        val from = item.seen.upTo
        val to = item.seen.height.takeIf { it > 0 }?.coerceAtMost(from + step)
        item.view.bringIntoView(to?.let { Rect(0f, from, item.width, it) })
    }

    /** Marks an element; [key] identifies it, so showing it again later does not ask for it twice. */
    @Composable
    fun mark(key: Any): Modifier {
        val item = remember(key) { known.getOrPut(key) { Item(key, BringIntoViewRequester()).also { unseen += it } } }
        return Modifier.bringIntoViewRequester(item.view).onGloballyPositioned { c ->
            val shown = c.boundsInWindow() // already cut by the scrolling area
            if (!c.isAttached) return@onGloballyPositioned
            val y = c.positionInWindow().y
            item.width = c.size.width.toFloat()
            if (item.seen.show(shown.top - y, shown.bottom - y, c.size.height.toFloat())) unseen.remove(item)
        }
    }
}

/** How far an element has been on the screen, read from its top without a gap. It may be taller than the screen. */
internal class SeenRange {
    var upTo = 0f; private set
    var height = 0f; private set

    /** The part from [top] to [bottom] of an element of this [height] is visible. True once all of it has been. */
    fun show(top: Float, bottom: Float, height: Float): Boolean {
        if (height != this.height) { this.height = height; upTo = 0f } // laid out anew: the old positions mean nothing
        if (bottom > top && top <= upTo + 1) upTo = maxOf(upTo, bottom)
        return height > 0 && upTo >= height - 1
    }
}
