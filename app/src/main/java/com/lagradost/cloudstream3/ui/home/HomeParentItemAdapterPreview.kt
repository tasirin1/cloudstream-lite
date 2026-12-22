package com.lagradost.cloudstream3.ui.home

import android.os.Bundle
import android.os.Parcelable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.databinding.FragmentHomeHeadBinding
import com.lagradost.cloudstream3.databinding.FragmentHomeHeadTvBinding
import com.lagradost.cloudstream3.mvvm.logError
import androidx.lifecycle.Observer
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.result.LinearListLayout
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_SHOW_METADATA
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showOptionSelectStringRes
import com.lagradost.cloudstream3.utils.UIHelper.fixPaddingStatusbarView
import com.lagradost.cloudstream3.ui.setRecycledViewPool

class HomeParentItemAdapterPreview(
    private val viewModel: HomeViewModel,
    // CineFlow-style category chips switch the one
    // active home category (fragment/ViewModel own it).
    private val categoryClickCallback: (String) -> Unit = {}
) : ParentItemAdapter(
    id = "HomeParentItemAdapterPreview".hashCode(),
    clickCallback = {
        viewModel.click(it)
    }, moreInfoClickCallback = {
        viewModel.popup(it)
    }, expandCallback = {
        viewModel.expand(it)
    }, limitChildPrefetch = true, gridMode = true) {
    override val headers = 1
    override fun onCreateHeader(parent: ViewGroup): ViewHolderState<Bundle> {
        val inflater = LayoutInflater.from(parent.context)
        val binding = if (isLayout(TV or EMULATOR)) FragmentHomeHeadTvBinding.inflate(
            inflater,
            parent,
            false
        ) else FragmentHomeHeadBinding.inflate(inflater, parent, false)

        if (binding is FragmentHomeHeadTvBinding && isLayout(EMULATOR)) {
            binding.homeBookmarkParentItemMoreInfo.isVisible = true

            val marginInDp = 50
            val density = binding.horizontalScrollChips.context.resources.displayMetrics.density
            val marginInPixels = (marginInDp * density).toInt()

            val params = binding.horizontalScrollChips.layoutParams as ViewGroup.MarginLayoutParams
            params.marginEnd = marginInPixels
            binding.horizontalScrollChips.layoutParams = params
            binding.homeWatchParentItemTitle.setCompoundDrawablesWithIntrinsicBounds(
                null,
                null,
                ContextCompat.getDrawable(
                    parent.context,
                    R.drawable.ic_baseline_arrow_forward_24
                ),
                null
            )
        }

        return HeaderViewHolder(binding, viewModel, categoryClickCallback)
    }

    override fun onBindHeader(holder: ViewHolderState<Bundle>) {
        (holder as? HeaderViewHolder)?.bind()
    }

    override fun onViewAttachedToWindow(holder: ViewHolderState<Bundle>) {
        when (holder) {
            is HeaderViewHolder -> {
                holder.onViewAttachedToWindow()
            }
        }
    }

    private class HeaderViewHolder(
        val binding: ViewBinding,
        val viewModel: HomeViewModel,
        private val categoryClickCallback: (String) -> Unit,
    ) :
        ViewHolderState<Bundle>(binding) {

        override fun save(): Bundle =
            Bundle().apply {
                putParcelable(
                    "resumeRecyclerView",
                    resumeRecyclerView.layoutManager?.onSaveInstanceState()
                )
                putParcelable(
                    "bookmarkRecyclerView",
                    bookmarkRecyclerView.layoutManager?.onSaveInstanceState()
                )
            }

        override fun restore(state: Bundle) {
            state.getSafeParcelable<Parcelable>("resumeRecyclerView")?.let { recycle ->
                resumeRecyclerView.layoutManager?.onRestoreInstanceState(recycle)
            }
            state.getSafeParcelable<Parcelable>("bookmarkRecyclerView")?.let { recycle ->
                bookmarkRecyclerView.layoutManager?.onRestoreInstanceState(recycle)
            }
        }

        private val resumeAdapter = ResumeItemAdapter(
            nextFocusUp = itemView.nextFocusUpId,
            nextFocusDown = itemView.nextFocusDownId,
            removeCallback = { v ->
                try {
                    val context = v.context ?: return@ResumeItemAdapter
                    val builder: AlertDialog.Builder =
                        AlertDialog.Builder(context)
                    // Copy pasted from https://github.com/recloudstream/cloudstream/pull/1658/files
                    builder.apply {
                        setTitle(R.string.clear_history)
                        setMessage(
                            context.getString(R.string.delete_message).format(
                                context.getString(
                                    R.string.continue_watching
                                )
                            )
                        )
                        setNegativeButton(R.string.cancel) { _, _ -> /*NO-OP*/ }
                        setPositiveButton(R.string.delete) { _, _ ->
                            DataStoreHelper.deleteAllResumeStateIds()
                            viewModel.reloadStored()
                        }
                        show().setDefaultFocus()
                    }
                } catch (t: Throwable) {
                    // This may throw a formatting error
                    logError(t)
                }
            },
            clickCallback = { callback ->
                if (callback.action != SEARCH_ACTION_SHOW_METADATA) {
                    viewModel.click(callback)
                    return@ResumeItemAdapter
                }
                // Audit-28: showOptionSelectStringRes ignores
                // its tvOptions list and always shows the first
                // list, so the TV long-press menu never offered
                // Play. Pass the TV list as the shown options
                // on TV layouts and map indices accordingly.
                val tvMenu = isLayout(TV or EMULATOR)
                callback.view.context?.getActivity()?.showOptionSelectStringRes(
                    callback.view,
                    callback.card.posterUrl,
                    if (tvMenu) listOf(
                        R.string.action_open_play,
                        R.string.action_open_watching,
                        R.string.action_remove_watching
                    ) else listOf(
                        R.string.action_open_watching,
                        R.string.action_remove_watching
                    )
                ) { (_, actionId) ->
                    when (actionId + if (tvMenu) 0 else 1) {
                        // play
                        0 -> {
                            viewModel.click(
                                SearchClickCallback(
                                    START_ACTION_RESUME_LATEST,
                                    callback.view,
                                    -1,
                                    callback.card
                                )
                            )
                        }
                        //info
                        1 -> {
                            viewModel.click(
                                SearchClickCallback(
                                    SEARCH_ACTION_LOAD,
                                    callback.view,
                                    -1,
                                    callback.card
                                )
                            )
                        }
                        // remove
                        2 -> {
                            val card = callback.card
                            if (card is DataStoreHelper.ResumeWatchingResult) {
                                DataStoreHelper.removeLastWatched(card.parentId)
                                viewModel.reloadStored()
                            }
                        }
                    }
                }
            })
        private val bookmarkAdapter = HomeChildItemAdapter(
            id = "bookmarkAdapter".hashCode(),
            nextFocusUp = itemView.nextFocusUpId,
            nextFocusDown = itemView.nextFocusDownId
        ) { callback ->
            if (callback.action != SEARCH_ACTION_SHOW_METADATA) {
                viewModel.click(callback)
                return@HomeChildItemAdapter
            }

            (callback.view.context?.getActivity() as? MainActivity)?.loadPopup(
                callback.card,
                load = false
            )
            
        }

        private val resumeHolder: View = itemView.findViewById(R.id.home_watch_holder)
        private val resumeRecyclerView: RecyclerView =
            itemView.findViewById(R.id.home_watch_child_recyclerview)
        private val bookmarkHolder: View = itemView.findViewById(R.id.home_bookmarked_holder)
        private val bookmarkRecyclerView: RecyclerView =
            itemView.findViewById(R.id.home_bookmarked_child_recyclerview)

        private val homeNonePadding: View = itemView.findViewById(R.id.home_none_padding)

        private val toggleList = listOf<Pair<Chip, WatchType>>(
            Pair(itemView.findViewById(R.id.home_type_watching_btt), WatchType.WATCHING),
            Pair(itemView.findViewById(R.id.home_type_completed_btt), WatchType.COMPLETED),
            Pair(itemView.findViewById(R.id.home_type_dropped_btt), WatchType.DROPPED),
            Pair(itemView.findViewById(R.id.home_type_on_hold_btt), WatchType.ONHOLD),
            Pair(itemView.findViewById(R.id.home_plan_to_watch_btt), WatchType.PLANTOWATCH),
        )

        private val toggleListHolder: ChipGroup? = itemView.findViewById(R.id.home_type_holder)

        fun bind() = Unit

        init {
            resumeRecyclerView.adapter = resumeAdapter
            bookmarkRecyclerView.setRecycledViewPool(HomeChildItemAdapter.sharedPool)
            bookmarkRecyclerView.adapter = bookmarkAdapter

            resumeRecyclerView.setLinearListLayout(
                nextLeft = R.id.nav_rail_view,
                nextRight = FOCUS_SELF
            )

            bookmarkRecyclerView.setLinearListLayout(
                nextLeft = R.id.nav_rail_view,
                nextRight = FOCUS_SELF
            )

            if (isLayout(TV)) {
                // Perf2 #3: header rows follow the same rule
                // as home rows on TV/STB — no prefetch binding
                // (poster Coil loads) beyond the visible
                // posters, one cached holder.
                listOf(resumeRecyclerView, bookmarkRecyclerView).forEach { row ->
                    row.setItemViewCacheSize(1)
                    row.layoutManager?.apply {
                        isItemPrefetchEnabled = false
                        (this as? LinearListLayout)?.initialPrefetchItemCount = 0
                    }
                }
            }

            // No hero feed: chips sit at the top, so
            // keep them clear of the phone status bar.
            if (!isLayout(TV or EMULATOR)) {
                fixPaddingStatusbarView(homeNonePadding)
            }

            for ((chip, watch) in toggleList) {
                chip.isChecked = false
                chip.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) {
                        viewModel.loadStoredData(setOf(watch))
                    }
                    // Else if all are unchecked -> Do not load data
                    else if (toggleList.all { !it.first.isChecked }) {
                        viewModel.loadStoredData(emptySet())
                    }
                }
            }
        }

        private fun updateResume(resumeWatching: List<SearchResponse>) {
            resumeHolder.isVisible = resumeWatching.isNotEmpty()
            resumeAdapter.submitList(resumeWatching)

            if (
                binding is FragmentHomeHeadBinding ||
                binding is FragmentHomeHeadTvBinding &&
                isLayout(EMULATOR)
            ) {
                val title = (binding as? FragmentHomeHeadBinding)?.homeWatchParentItemTitle
                    ?: (binding as? FragmentHomeHeadTvBinding)?.homeWatchParentItemTitle

                title?.setOnClickListener {
                    viewModel.popup(
                        HomeViewModel.ExpandableHomepageList(
                            HomePageList(
                                title.text.toString(),
                                resumeWatching,
                                false
                            ), 1, false
                        ),
                        deleteCallback = {
                            viewModel.deleteResumeWatching()
                        }
                    )
                }
            }
        }

        private fun updateBookmarks(data: Pair<Boolean, List<SearchResponse>>) {
            val (visible, list) = data
            bookmarkHolder.isVisible = visible
            bookmarkAdapter.submitList(list)

            if (
                binding is FragmentHomeHeadBinding ||
                binding is FragmentHomeHeadTvBinding &&
                isLayout(EMULATOR)
            ) {
                val title = (binding as? FragmentHomeHeadBinding)?.homeBookmarkParentItemTitle
                    ?: (binding as? FragmentHomeHeadTvBinding)?.homeBookmarkParentItemTitle

                title?.setOnClickListener {
                    val items = toggleList.map { it.first }.filter { it.isChecked }
                    if (items.isEmpty()) return@setOnClickListener // we don't want to show an empty dialog
                    val textSum = items
                        .mapNotNull { it.text }.joinToString()

                    viewModel.popup(
                        HomeViewModel.ExpandableHomepageList(
                            HomePageList(
                                textSum,
                                list,
                                false
                            ), 1, false
                        ), deleteCallback = {
                            viewModel.deleteBookmarks(list)
                        }
                    )
                }
            }
        }

        // CineFlow-style chips: one row of providers,
        // one row of shelf categories, no hero feed.
        // Chips are focusable buttons, so D-pad walks
        // them left/right and down into the shelves.
        private fun makeChip(
            group: ChipGroup,
            text: String,
            checked: Boolean,
            onClick: () -> Unit
        ): Chip {
            val chip = Chip(group.context).apply {
                this.text = text
                tag = text
                isCheckable = true
                isChecked = checked
                isFocusable = true
                setOnClickListener {
                    // Single-active rows: clear siblings now
                    // so two chips never read checked while
                    // the switch loads; a failed switch
                    // re-posts the old active value and the
                    // in-place update below restores it.
                    for (i in 0 until group.childCount) {
                        (group.getChildAt(i) as? Chip)?.isChecked =
                            group.getChildAt(i) === this
                    }
                    onClick()
                }
            }
            group.addView(chip)
            return chip
        }

        // Audit-30 #3 (E2/F5): the checked name used to be
        // part of the rebuild signature, so every provider/
        // category switch removeAllViews()-ed the chip row
        // and destroyed the D-pad-focused chip — focus fell
        // out of the header entirely. Rebuild only when the
        // name list itself changes (restoring focus to the
        // same chip), otherwise update checked in place.
        private fun populateChips(
            group: ChipGroup,
            names: List<String>,
            checkedName: String?,
            onClick: (String) -> Unit
        ) {
            val existing = (0 until group.childCount)
                .mapNotNull { group.getChildAt(it) as? Chip }
            if (existing.map { it.tag as? String } == names) {
                for (chip in existing) {
                    chip.isChecked = chip.tag == checkedName
                }
                group.isGone = names.isEmpty()
                return
            }
            val focusedChip = existing.firstOrNull { it.hasFocus() }
            val focusedName = focusedChip?.tag as? String
            val focusedIndex = focusedChip?.let { existing.indexOf(it) } ?: -1
            group.removeAllViews()
            val chips = names.map { name ->
                makeChip(group, name, name == checkedName) { onClick(name) }
            }
            group.isGone = names.isEmpty()
            val target = chips.firstOrNull { it.tag == focusedName }
                ?: if (focusedIndex >= 0 && chips.isNotEmpty()) {
                    chips[focusedIndex.coerceIn(0, chips.lastIndex)]
                } else {
                    chips.firstOrNull { it.isChecked }
                }
            target?.post {
                if (focusedIndex >= 0 && target.isAttachedToWindow) {
                    target.requestFocus()
                }
                // Keep the checked/focused chip on screen
                // when a long row rebuilds off-screen.
                (group.parent as? HorizontalScrollView)?.smoothScrollTo(
                    (target.left - group.paddingStart).coerceAtLeast(0), 0
                )
            }
        }

        private fun populateProviderChips(currentApi: String?) {
            val group = itemView.findViewById<ChipGroup>(R.id.home_provider_chips)
                ?: return
            val providers = group.context.filterProviderByPreferredMedia()
            populateChips(
                group,
                // Audit-30 #10: duplicate provider names
                // (same plugin loaded twice) rendered as
                // identical chips; selection is by name.
                providers.map { it.name }.distinct(),
                currentApi
            ) { name ->
                // Audit-30 #10: tapping the already-active
                // provider force-reloaded home and threw
                // away grid scroll/focus; the reload button
                // exists for that. Read the live value —
                // the in-place chip update keeps this
                // listener across provider switches.
                if (name == viewModel.apiName.value) return@populateChips
                viewModel.loadAndCancel(name, forceReload = true, fromUI = true)
            }
        }

        private var categoryChipNames: List<String> = emptyList()
        private var activeCategoryName: String? = null

        private fun populateCategoryChips() {
            val group = itemView.findViewById<ChipGroup>(R.id.home_category_chips)
                ?: return
            val clean = categoryChipNames.filter { it.isNotBlank() }.distinct()
            populateChips(group, clean, activeCategoryName) { name ->
                categoryClickCallback(name)
            }
        }

        // Audit-30 #1 (E1/F1): the shared View.observe()
        // helper calls removeObservers(owner) first, and
        // the header shares the fragment view's lifecycle
        // owner — attaching the header silently deleted
        // the fragment's own apiName/activeCategory
        // observers (stale provider label, cached-category
        // switches never resubmitted). Observe directly,
        // exactly once per holder, without removing
        // anyone else's observers.
        private var headerObserversAttached = false

        fun onViewAttachedToWindow() {
            if (headerObserversAttached) return
            val owner = itemView.findViewTreeLifecycleOwner() ?: return
            headerObserversAttached = true
            viewModel.resumeWatching.observe(owner, Observer { updateResume(it) })
            viewModel.bookmarks.observe(owner, Observer { updateBookmarks(it) })
            viewModel.apiName.observe(owner, Observer { apiName ->
                populateProviderChips(apiName)
            })
            viewModel.categoryNames.observe(owner, Observer { names ->
                categoryChipNames = names
                populateCategoryChips()
            })
            viewModel.activeCategory.observe(owner, Observer { active ->
                activeCategoryName = active
                populateCategoryChips()
            })
            viewModel.availableWatchStatusTypes.observe(owner, Observer { (checked, visible) ->
                for ((chip, watch) in toggleList) {
                    chip.apply {
                        isVisible = visible.contains(watch)
                        isChecked = checked.contains(watch)
                    }
                }
                toggleListHolder?.isGone = visible.isEmpty()
            })
        }
    }
}
