package org.coldsol.signer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow

/**
 * The values of a request that must have been on the screen before it can be signed: recipients, spenders and the like.
 * With a large font or many warnings they start below the visible part, while the sign button is always in reach.
 */
@OptIn(ExperimentalFoundationApi::class)
class MustSee {
    private class Item(val key: Any, val view: BringIntoViewRequester) { var top = false; var bottom = false }
    private val known = HashMap<Any, Item>()
    private val unseen = mutableStateListOf<Item>()

    val left: Int get() = unseen.size

    /** Scrolls to the first value that has not been seen. */
    suspend fun showNext() { unseen.firstOrNull()?.view?.bringIntoView() }

    /** Marks an element; [key] identifies it, so showing it again later does not ask for it twice. */
    @Composable
    fun mark(key: Any): Modifier {
        val item = remember(key) { known.getOrPut(key) { Item(key, BringIntoViewRequester()).also { unseen += it } } }
        return Modifier.bringIntoViewRequester(item.view).onGloballyPositioned { c ->
            val shown = c.boundsInWindow() // already cut by the scrolling area
            if (!c.isAttached || shown.height <= 0f) return@onGloballyPositioned
            val y = c.positionInWindow().y
            // Both ends, not all at once: an element taller than the screen can still be seen by scrolling.
            if (shown.top <= y + 1) item.top = true
            if (shown.bottom >= y + c.size.height - 1) item.bottom = true
            if (item.top && item.bottom) unseen.remove(item)
        }
    }
}
