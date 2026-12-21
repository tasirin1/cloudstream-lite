package com.lagradost.cloudstream3.ui.library

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.databinding.SearchResultGridExpandedBinding
import com.lagradost.cloudstream3.syncproviders.SyncAPI
import com.lagradost.cloudstream3.ui.AutofitRecyclerView
import com.lagradost.cloudstream3.ui.BaseDiffCallback
import com.lagradost.cloudstream3.ui.NoStateAdapter
import com.lagradost.cloudstream3.ui.newSharedPool
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchResultBuilder
import kotlin.math.roundToInt

class PageAdapter(
    private val resView: AutofitRecyclerView,
    val clickCallback: (SearchClickCallback) -> Unit
) :
    NoStateAdapter<SyncAPI.LibraryItem>(diffCallback = BaseDiffCallback(itemSame = { a, b ->
        if (a.id != null || b.id != null) {
            a.id == b.id
        } else {
            a.name == b.name && a.url == b.url
        }
    })) {
    companion object {
        // Slim #11: library pages are poster grids like
        // search, but each ViewPager page had its own
        // default pool (max 5) and its holders were thrown
        // away with the page — re-inflating a screenful of
        // poster cards on every page switch. Share one
        // pool across pages, like SearchAdapter does. A
        // separate pool from SearchAdapter's: this adapter
        // always inflates the expanded card, search may
        // inflate the compact one, and the pool is keyed
        // by view type only.
        val sharedPool =
            newSharedPool { setMaxRecycledViews(CONTENT, 15) }
    }

    private val coverHeight: Int get() = (resView.itemWidth / 0.68).roundToInt()

    override fun onCreateContent(parent: ViewGroup): ViewHolderState<Any> {
        return ViewHolderState(
            SearchResultGridExpandedBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
        )
    }

    override fun onClearView(holder: ViewHolderState<Any>) {
        when (val binding = holder.view) {
            is SearchResultGridExpandedBinding -> {
                clearImage(binding.imageView)
            }
        }
    }

    override fun onBindContent(
        holder: ViewHolderState<Any>,
        item: SyncAPI.LibraryItem,
        position: Int
    ) {
        val binding = holder.view as? SearchResultGridExpandedBinding ?: return

        /** https://stackoverflow.com/questions/8817522/how-to-get-color-code-of-image-view */
        SearchResultBuilder.bind(
            this@PageAdapter.clickCallback,
            item,
            position,
            holder.itemView,
        )

        // See searchAdaptor for this, it basically fixes the height
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            coverHeight
        )
        if (params.height != binding.imageView.layoutParams.height || params.width != binding.imageView.layoutParams.width) {
            binding.imageView.layoutParams = params
        }

        // Audit-27: Elvis binds looser than &&, so the old
        // expression was completed?.let{...} ?: (false && ...)
        // — with completed > 0 and total == null it showed the
        // bar and assigned null to max/progress (NPE unboxing).
        val completed = item.episodesCompleted
        val total = item.episodesTotal
        val showProgress = completed != null && completed > 0 &&
            total != null && total > 0
        binding.watchProgress.isVisible = showProgress
        if (showProgress) {
            binding.watchProgress.max = total
            binding.watchProgress.progress = completed.coerceAtMost(total)
        }

        binding.imageText.text = item.name
    }
}