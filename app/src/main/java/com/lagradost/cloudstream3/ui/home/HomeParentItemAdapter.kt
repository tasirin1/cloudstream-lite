package com.lagradost.cloudstream3.ui.home

import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
            a.list.list == b.list.list
        })
) {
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
        (binding.homeChildRecyclerview.adapter as? HomeChildItemAdapter)?.submitList(item.list.list)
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
            val childId = id + 100 + java.util.zip.CRC32().apply {
                update(item.list.name.toByteArray(Charsets.UTF_8))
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

            if (gridMode) {
                // Full grid: span from screen width and
                // the fixed poster card width, nested
                // scroll off so the parent list scrolls
                // (and pages) as one surface.
                val posterWidth = if (info.isHorizontalImages) {
                    HomeChildItemAdapter.maxPosterSize
                } else HomeChildItemAdapter.minPosterSize
                val span = if (posterWidth > 0) {
                    (homeChildRecyclerview.resources.displayMetrics.widthPixels /
                        (posterWidth + 16)).coerceIn(2, 10)
                } else 3
                val current = homeChildRecyclerview.layoutManager
                if (current !is GridLayoutManager || current.spanCount != span) {
                    homeChildRecyclerview.layoutManager =
                        GridLayoutManager(homeChildRecyclerview.context, span)
                }
                homeChildRecyclerview.isNestedScrollingEnabled = false
                homeChildRecyclerview.nextFocusLeftId = startFocus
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

            // Audit-4 #15: this bind runs for every (re)bind and the
            // listener was never removed, so a recycled row
            // accumulated one listener per bind — each with its own
            // expandCount, firing expandCallback again for the same
            // list and leaking the captured item. This RecyclerView
            // has no other scroll listeners, so clearing first
            // keeps exactly the newest bind's listener.
            homeChildRecyclerview.clearOnScrollListeners()
            homeChildRecyclerview.addOnScrollListener(object :
                RecyclerView.OnScrollListener() {
                var expandCount = 0
                val name = item.list.name

                override fun onScrollStateChanged(
                    recyclerView: RecyclerView,
                    newState: Int
                ) {
                    super.onScrollStateChanged(recyclerView, newState)

                    val adapter = recyclerView.adapter
                    if (adapter !is HomeChildItemAdapter) return

                    val count = adapter.itemCount
                    val hasNext = adapter.hasNext
                    if (!recyclerView.isRecyclerScrollable() && hasNext && expandCount != count) {
                        expandCount = count
                        expandCallback?.invoke(name)
                    }
                }
            })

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