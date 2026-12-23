package com.lagradost.cloudstream3.ui.home

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isGone
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.HomepageParentBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.BaseAdapter
import com.lagradost.cloudstream3.ui.BaseDiffCallback
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.newSharedPool
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.LinearListLayout
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.setRecycledViewPool
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.isRecyclerScrollable

class LoadClickCallback(
    val action: Int = 0,
    val view: View,
    val position: Int,
    val response: LoadResponse
)

open class ParentItemAdapter(
    id: Int,
    private val clickCallback: (SearchClickCallback) -> Unit,
    private val moreInfoClickCallback: (HomeViewModel.ExpandableHomepageList) -> Unit,
    private val expandCallback: ((String) -> Unit)? = null,
    // Perf2 #3: opt-in (home only, Search keeps
    // the previous behaviour) — cap child-row poster
    // prefetch on the TV layout.
    private val limitChildPrefetch: Boolean = false,
    // Single active category (home only): the one
    // shelf renders as a full vertical grid instead
    // of a horizontal row. Search keeps rows.
    private val gridMode: Boolean = false,
) : BaseAdapter<HomeViewModel.ExpandableHomepageList, Bundle>(
    id,
    diffCallback = BaseDiffCallback(
        itemSame = { a, b -> a.list.name == b.list.name },
        contentSame = { a, b ->
            // Audit-30 #8: hasNext/isHorizontal flips with
            // an identical poster list (final page of pure
            // duplicates) were invisible to the diff, so
            // the child adapter kept paging past the end.
            a.list.list == b.list.list &&
                a.hasNext == b.hasNext &&
                a.list.isHorizontalImages == b.list.isHorizontalImages
        })
) {
    // Audit-30 #9: provider name for the home grid, so
    // a same-named category ("Trending") from another
    // provider does not reuse this row's child adapter
    // and its scroll position. Search leaves it empty.
    var gridNamespace: String = ""

    companion object {
        val sharedPool =
            newSharedPool { setMaxRecycledViews(CONTENT, 4) }
    }

    data class ParentItemHolder(val binding: ViewBinding) : ViewHolderState<Bundle>(binding) {
        override fun save(): Bundle = Bundle().apply {
            val recyclerView = (binding as? HomepageParentBinding)?.homeChildRecyclerview
            putParcelable(
                "value",
                recyclerView?.layoutManager?.onSaveInstanceState()
            )
            (recyclerView?.adapter as? BaseAdapter<*, *>)?.save(recyclerView)
        }

        override fun restore(state: Bundle) {
            (binding as? HomepageParentBinding)?.homeChildRecyclerview?.layoutManager?.onRestoreInstanceState(
                state.getSafeParcelable<Parcelable>("value")
            )
        }
    }

    override fun submitList(
        list: Collection<HomeViewModel.ExpandableHomepageList>?,
        commitCallback: Runnable?
    ) {
        super.submitList(list?.sortedBy { it.list.list.isEmpty() }, commitCallback)
    }

    override fun onUpdateContent(
        holder: ViewHolderState<Bundle>,
        item: HomeViewModel.ExpandableHomepageList,
        position: Int
    ) {
        val binding = holder.view
        if (binding !is HomepageParentBinding) return
        // Audit-30 #8: the payload-update path only
        // submitted posters; title, orientation and
        // hasNext stayed at the previous bind's values.
        binding.homeChildMoreInfo.text = item.list.name
        (binding.homeChildRecyclerview.adapter as? HomeChildItemAdapter)?.apply {
            isHorizontal = item.list.isHorizontalImages
            hasNext = item.hasNext
            submitList(item.list.list)
        }
    }

    override fun onBindContent(
        holder: ViewHolderState<Bundle>,
        item: HomeViewModel.ExpandableHomepageList,
        position: Int
    ) {
        val startFocus = R.id.nav_rail_view
        val endFocus = FOCUS_SELF
        val binding = holder.view
        if (binding !is HomepageParentBinding) return
        val info = item.list
        binding.apply {
            // Audit-5 #39: the child adapter id namespaces its
            // saved scroll states (BaseAdapter.layoutManagerStates),
            // but it was derived from the row POSITION — after the
            // parent list changed, a row inherited the scroll state
            // of whatever row previously sat at that position. The
            // parent diff already defines row identity as the list
            // name, so derive the child id from the name instead,
            // and do not reuse an adapter whose namespace belongs
            // to a different list.
            // Audit-6 #37: CRC32 of the name instead of
            // String.hashCode() — the polynomial hash collides
            // trivially ("Aa"/"BB" both hash to 2112), which made
            // one shelf reuse another's adapter and scroll state.
            // CRC32 distributes uniformly, so an accidental
            // collision among a screenful of shelves is negligible.
            if (gridMode) {
                // Shelf title is hidden in grid mode (see
                // below); D-pad UP from the first poster
                // row goes geometric (bookmark row when
                // visible, else the category chips). Set
                // before the child adapter captures it.
                homeChildRecyclerview.nextFocusUpId = View.NO_ID
            }
            val childId = id + 100 + java.util.zip.CRC32().apply {
                update(
                    (if (gridMode) gridNamespace + "\u0000" else "")
                        .plus(item.list.name).toByteArray(Charsets.UTF_8)
                )
            }.value.toInt()
            val currentAdapter = (homeChildRecyclerview.adapter as? HomeChildItemAdapter)
                ?.takeIf { it.id == childId }
            if (currentAdapter == null) {
                homeChildRecyclerview.setRecycledViewPool(HomeChildItemAdapter.sharedPool)
                homeChildRecyclerview.adapter = HomeChildItemAdapter(
                    id = childId,
                    clickCallback = clickCallback,
                    nextFocusUp = homeChildRecyclerview.nextFocusUpId,
                    nextFocusDown = homeChildRecyclerview.nextFocusDownId,
                ).apply {
                    isHorizontal = info.isHorizontalImages
                    hasNext = item.hasNext
                    submitList(item.list.list)
                }
                if (gridMode) {
                    // Audit-30 #9: a new category/provider
                    // grid starts at the top; the layout
                    // manager otherwise keeps the previous
                    // grid's scroll offset.
                    homeChildRecyclerview.scrollToPosition(0)
                }
            } else {
                currentAdapter.apply {
                    isHorizontal = info.isHorizontalImages
                    hasNext = item.hasNext
                    this.clickCallback = this@ParentItemAdapter.clickCallback
                    nextFocusUp = homeChildRecyclerview.nextFocusUpId
                    nextFocusDown = homeChildRecyclerview.nextFocusDownId
                    submitIncomparableList(item.list.list)
                }
            }

            var gridSpan = 0
            if (gridMode) {
                // Audit-30 #2 (F2): the grid used to be
                // wrap_content inside the wrap_content
                // parent list, so RecyclerView auto-measure
                // bound EVERY poster (Coil loads included)
                // and nothing ever recycled — a hard STB
                // regression as pages appended. Bound the
                // grid to one viewport (minus the shelf
                // title) and let it scroll internally:
                // only visible posters bind, holders
                // recycle, and the scroll listener below
                // pages near the end. Sticky chips
                // (owner request): the grid fills only
                // the space below the header, nested
                // scrolling is off and the master list
                // cannot scroll, so chips/navigation
                // stay pinned and only posters move.
                val posterWidth = if (info.isHorizontalImages) {
                    HomeChildItemAdapter.maxPosterSize
                } else HomeChildItemAdapter.minPosterSize
                val availableWidth = homeChildRecyclerview.width.takeIf { it > 0 }
                    ?: (homeChildRecyclerview.resources.displayMetrics.widthPixels -
                        ((homeChildRecyclerview.layoutParams as? ViewGroup.MarginLayoutParams)
                            ?.let { it.marginStart + it.marginEnd } ?: 0))
                gridSpan = if (posterWidth > 0) {
                    (availableWidth / (posterWidth + 16)).coerceIn(2, 10)
                } else 3
                val current = homeChildRecyclerview.layoutManager
                if (current !is GridLayoutManager || current.spanCount != gridSpan) {
                    homeChildRecyclerview.layoutManager =
                        GridLayoutManager(homeChildRecyclerview.context, gridSpan)
                }
                val parentRecycler = binding.root.parent as? RecyclerView
                val viewportHeight =
                    (parentRecycler?.height ?: 0).takeIf { it > 0 }
                        ?: homeChildRecyclerview.resources.displayMetrics.heightPixels
                val density = homeChildRecyclerview.resources.displayMetrics.density
                // Grid mode hides the shelf title below
                // (the active category chip already names
                // it), so it takes no height here.
                val titleHeight = 0
                // Header (chips + optional watch/bookmark
                // rows) is item 0; subtract its real height
                // so header + title + grid fit one screen.
                // Fallback estimate covers the first bind
                // before the header is laid out; the post
                // below re-fits once it is.
                fun fitGrid() {
                    val headerHeight = parentRecycler
                        ?.findViewHolderForAdapterPosition(0)?.itemView?.height
                        ?.takeIf { it > 0 }
                        ?: ((if (isLayout(TV)) 172 else 112) * density).toInt()
                    val gridHeight =
                        (viewportHeight - headerHeight - titleHeight)
                            .coerceAtLeast((120 * density).toInt())
                    if (homeChildRecyclerview.layoutParams.height != gridHeight) {
                        homeChildRecyclerview.layoutParams =
                            homeChildRecyclerview.layoutParams.apply {
                                height = gridHeight
                            }
                    }
                }
                fitGrid()
                homeChildRecyclerview.post {
                    fitGrid()
                    // Watch/bookmark rows load async and
                    // grow the header after first layout;
                    // re-fit the grid when that happens so
                    // its bottom never slides off-screen.
                    val headerView = parentRecycler
                        ?.findViewHolderForAdapterPosition(0)?.itemView
                    if (headerView != null && headerView.tag != "stickyFit") {
                        headerView.tag = "stickyFit"
                        headerView.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                            if (bottom - top != oldBottom - oldTop) fitGrid()
                        }
                    }
                }
                homeChildRecyclerview.isNestedScrollingEnabled = false
                homeChildRecyclerview.nextFocusLeftId = startFocus
                (homeChildRecyclerview.adapter as? HomeChildItemAdapter)?.let { child ->
                    if (child.gridSpan != gridSpan) {
                        child.gridSpan = gridSpan
                        // Rebind visible posters so their
                        // first-row/column focus ids match.
                        if (child.itemCount > 0) {
                            @SuppressLint("NotifyDataSetChanged")
                            child.notifyDataSetChanged()
                        }
                    }
                }
            } else {
                homeChildRecyclerview.setLinearListLayout(
                    isHorizontal = true,
                    nextLeft = startFocus,
                    nextRight = endFocus,
                )
            }
            if (limitChildPrefetch && isLayout(TV)) {
                // Perf2 #3: posters outside the visible part
                // of the row are not prefetched/bound (hence
                // not Coil-loaded) on TV/STB; they load when
                // scrolled/focused into view. The row data
                // itself is submitted in full as before.
                homeChildRecyclerview.setItemViewCacheSize(1)
                homeChildRecyclerview.layoutManager?.apply {
                    isItemPrefetchEnabled = false
                    (this as? LinearListLayout)?.initialPrefetchItemCount = 0
                }
            }
            homeChildMoreInfo.text = info.name
            // Home grid: the active category chip already
            // shows this name; the duplicate title row
            // only ate top space. Search rows keep it.
            homeChildMoreInfo.isGone = gridMode

            // Audit-4 #15: this bind runs for every (re)bind and the
            // listener was never removed, so a recycled row
            // accumulated one listener per bind — each with its own
            // expandCount, firing expandCallback again for the same
            // list and leaking the captured item. This RecyclerView
            // has no other scroll listeners, so clearing first
            // keeps exactly the newest bind's listener.
            homeChildRecyclerview.clearOnScrollListeners()
            val gridScrollListener = object : RecyclerView.OnScrollListener() {
                var expandCount = -1
                var lastExpandAttempt = 0L
                val name = item.list.name
                val span = gridSpan

                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    super.onScrolled(recyclerView, dx, dy)
                    // D-pad focus moves scroll without a
                    // scroll-state change on TV.
                    if (span > 0) maybeExpand(recyclerView)
                }

                override fun onScrollStateChanged(
                    recyclerView: RecyclerView,
                    newState: Int
                ) {
                    super.onScrollStateChanged(recyclerView, newState)
                    maybeExpand(recyclerView)
                }

                fun maybeExpand(recyclerView: RecyclerView) {
                    val adapter = recyclerView.adapter
                    if (adapter !is HomeChildItemAdapter) return
                    val count = adapter.itemCount
                    if (!adapter.hasNext || count == 0) return
                    val nearEnd = if (span > 0) {
                        val lastVisible =
                            (recyclerView.layoutManager as? GridLayoutManager)
                                ?.findLastVisibleItemPosition()
                                ?: RecyclerView.NO_POSITION
                        lastVisible != RecyclerView.NO_POSITION &&
                            lastVisible >= count - span * 2
                    } else {
                        !recyclerView.isRecyclerScrollable()
                    }
                    // Audit-30 #2: a failed expand leaves the
                    // count unchanged; allow a retry on a
                    // later scroll instead of locking paging
                    // for this bind, but throttle repeats.
                    val now = System.currentTimeMillis()
                    if (nearEnd && (expandCount != count ||
                            now - lastExpandAttempt > 2_000)
                    ) {
                        expandCount = count
                        lastExpandAttempt = now
                        expandCallback?.invoke(name)
                    }
                }
            }
            homeChildRecyclerview.addOnScrollListener(gridScrollListener)
            if (gridMode) {
                // First page may not fill the bounded grid:
                // page right away instead of waiting for a
                // scroll that can never happen.
                homeChildRecyclerview.post {
                    if (homeChildRecyclerview.height > 0 &&
                        !homeChildRecyclerview.canScrollVertically(1)
                    ) {
                        gridScrollListener.maybeExpand(homeChildRecyclerview)
                    }
                }
            }

            if (isLayout(PHONE or EMULATOR)) {
                homeChildMoreInfo.setOnClickListener {
                    moreInfoClickCallback.invoke(item)
                }
            }
        }
    }

    override fun onCreateContent(parent: ViewGroup): ParentItemHolder {
        val layoutResId = when {
            isLayout(TV) -> R.layout.homepage_parent_tv
            isLayout(EMULATOR) -> R.layout.homepage_parent_emulator
            else -> R.layout.homepage_parent
        }

        val inflater = LayoutInflater.from(parent.context)
        val binding = try {
            HomepageParentBinding.bind(inflater.inflate(layoutResId, parent, false))
        } catch (t: Throwable) {
            logError(t)
            // just in case someone forgot we don't want to crash
            HomepageParentBinding.inflate(inflater)
        }

        return ParentItemHolder(binding)
    }
}

@Suppress("DEPRECATION")
inline fun <reified T> Bundle.getSafeParcelable(key: String): T? =
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) getParcelable(key)
    else getParcelable(key, T::class.java)