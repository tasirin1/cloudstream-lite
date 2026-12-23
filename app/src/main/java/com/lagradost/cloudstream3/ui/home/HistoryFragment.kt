package com.lagradost.cloudstream3.ui.home

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentHistoryBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.result.START_ACTION_RESUME_LATEST
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_SHOW_METADATA
import com.lagradost.cloudstream3.ui.search.SearchAdapter
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchHelper
import com.lagradost.cloudstream3.ui.setRecycledViewPool
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showOptionSelectStringRes
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.getSpanCount
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Dedicated watch-history page (owner request, CineFlow-style):
 * the full continue-watching list as its own screen instead of
 * a shelf on home, where a handful of items left most of the
 * row empty and pushed the category grid down. Same stored
 * data and same tap/long-press behaviour as the old home row:
 * tap resumes playback, long-press offers play/info/remove,
 * and the header button clears the whole history.
 */
class HistoryFragment : BaseFragment<FragmentHistoryBinding>(
    BindingCreator.Bind(FragmentHistoryBinding::bind)
) {
    override fun pickLayout(): Int = R.layout.fragment_history

    override fun fixLayout(view: View) {
        fixSystemBarsPadding(
            view,
            padBottom = isLandscape(),
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    private var loadJob: Job? = null

    override fun onBindingCreated(binding: FragmentHistoryBinding, savedInstanceState: Bundle?) {
        binding.historyBack.setOnClickListener { dispatchBackPressed() }
        binding.historyClear.setOnClickListener { confirmClearAll() }

        val recycler = binding.historyRecycler
        recycler.spanCount = requireContext().getSpanCount(false)
        recycler.setRecycledViewPool(SearchAdapter.sharedPool)
        recycler.adapter = SearchAdapter(recycler, false) { callback ->
            if (callback.action != SEARCH_ACTION_SHOW_METADATA) {
                // Tap = resume playback (PLAY_FILE for resume
                // cards), exactly like the old home row.
                SearchHelper.handleSearchClickCallback(callback)
                return@SearchAdapter
            }
            // Long-press menu, copied from the old home row:
            // TV has no popup, so it also offers Play.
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
                    0 -> SearchHelper.handleSearchClickCallback(
                        SearchClickCallback(
                            START_ACTION_RESUME_LATEST,
                            callback.view,
                            -1,
                            callback.card
                        )
                    )
                    // info
                    1 -> SearchHelper.handleSearchClickCallback(
                        SearchClickCallback(
                            SEARCH_ACTION_LOAD,
                            callback.view,
                            -1,
                            callback.card
                        )
                    )
                    // remove this one item
                    2 -> {
                        val card = callback.card
                        if (card is DataStoreHelper.ResumeWatchingResult) {
                            DataStoreHelper.removeLastWatched(card.parentId)
                            loadHistory()
                        }
                    }
                }
            }
        }
        loadHistory()
    }

    override fun onResume() {
        super.onResume()
        // Returning from playback/detail may have changed
        // positions or finished an item; refresh the list.
        if (binding != null) loadHistory()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        loadJob = null
        super.onDestroyView()
    }

    private fun loadHistory() {
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val items = try {
                HomeViewModel.getResumeWatching().orEmpty()
            } catch (t: Throwable) {
                logError(t)
                emptyList()
            }
            val binding = binding ?: return@launch
            (binding.historyRecycler.adapter as? SearchAdapter)?.submitList(items)
            binding.historyEmpty.isVisible = items.isEmpty()
            binding.historyClear.isGone = items.isEmpty()
            // D-pad lands on the first poster (or the clear
            // button stays reachable above the grid).
            if (isLayout(TV or EMULATOR) && items.isNotEmpty() &&
                binding.root.findFocus() == null
            ) {
                binding.historyRecycler.post {
                    binding.historyRecycler.findViewHolderForAdapterPosition(0)
                        ?.itemView?.requestFocus()
                }
            }
        }
    }

    private fun confirmClearAll() {
        val context = context ?: return
        try {
            AlertDialog.Builder(context).apply {
                setTitle(R.string.clear_history)
                setMessage(
                    context.getString(R.string.delete_message).format(
                        context.getString(R.string.watch_history)
                    )
                )
                setNegativeButton(R.string.cancel) { _, _ -> /*NO-OP*/ }
                setPositiveButton(R.string.delete) { _, _ ->
                    DataStoreHelper.deleteAllResumeStateIds()
                    loadHistory()
                }
                show().setDefaultFocus()
            }
        } catch (t: Throwable) {
            logError(t)
        }
    }
}
