package com.lagradost.cloudstream3.ui.download

import android.annotation.SuppressLint
import android.text.format.Formatter.formatShortFileSize
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.CheckBox
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.viewbinding.ViewBinding
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.DownloadChildEpisodeBinding
import com.lagradost.cloudstream3.databinding.DownloadHeaderEpisodeBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.NoStateAdapter
import com.lagradost.cloudstream3.ui.ViewHolderState
import com.lagradost.cloudstream3.ui.download.button.DownloadStatusTell
import com.lagradost.cloudstream3.utils.AppContextUtils.getNameFull
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects

const val DOWNLOAD_ACTION_PLAY_FILE = 0
const val DOWNLOAD_ACTION_DELETE_FILE = 1
const val DOWNLOAD_ACTION_RESUME_DOWNLOAD = 2
const val DOWNLOAD_ACTION_PAUSE_DOWNLOAD = 3
const val DOWNLOAD_ACTION_DOWNLOAD = 4
const val DOWNLOAD_ACTION_LONG_CLICK = 5
const val DOWNLOAD_ACTION_CANCEL_PENDING = 6

const val DOWNLOAD_ACTION_GO_TO_CHILD = 0
const val DOWNLOAD_ACTION_LOAD_RESULT = 1

sealed class VisualDownloadCached {
    abstract val currentBytes: Long
    abstract val totalBytes: Long
    abstract val data: DownloadObjects.DownloadCached
    abstract var isSelected: Boolean
    // Audit-25 #3: resolved completion (explicit marker or
    // exact total), never inferred from an HLS estimate.
    abstract val isComplete: Boolean

    data class Child(
        override val currentBytes: Long,
        override val totalBytes: Long,
        override val data: DownloadObjects.DownloadEpisodeCached,
        override var isSelected: Boolean,
        override val isComplete: Boolean = false,
    ) : VisualDownloadCached()

    data class Header(
        override val currentBytes: Long,
        override val totalBytes: Long,
        override val data: DownloadObjects.DownloadHeaderCached,
        override var isSelected: Boolean,
        val child: DownloadObjects.DownloadEpisodeCached?,
        val totalDownloads: Int,
        override val isComplete: Boolean = false,
    ) : VisualDownloadCached()
}

data class DownloadClickEvent(
    val action: Int,
    val data: DownloadObjects.DownloadEpisodeCached
)

data class DownloadHeaderClickEvent(
    val action: Int,
    val data: DownloadObjects.DownloadHeaderCached
)

class DownloadAdapter(
    private val onHeaderClickEvent: (DownloadHeaderClickEvent) -> Unit,
    private val onItemClickEvent: (DownloadClickEvent) -> Unit,
    private val onItemSelectionChanged: (Int, Boolean) -> Unit,
) : NoStateAdapter<VisualDownloadCached>(DiffCallback()) {

    private var isMultiDeleteState: Boolean = false

    companion object {
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_CHILD = 1
    }


    private fun bindHeader(binding: ViewBinding, card: VisualDownloadCached.Header?) {
        if (binding !is DownloadHeaderEpisodeBinding || card == null) return

        val data = card.data
        binding.apply {
            episodeHolder.apply {
                if (isMultiDeleteState) {
                    setOnClickListener {
                        toggleIsChecked(deleteCheckbox, data.id)
                    }
                    setOnLongClickListener {
                        toggleIsChecked(deleteCheckbox, data.id)
                        true
                    }
                } else {
                    setOnLongClickListener {
                        onItemSelectionChanged.invoke(data.id, true)
                        true
                    }
                }
            }

            downloadHeaderPoster.apply {
                loadImage(data.poster)
                if (isMultiDeleteState) {
                    setOnClickListener {
                        toggleIsChecked(deleteCheckbox, data.id)
                    }
                } else {
                    setOnClickListener {
                        onHeaderClickEvent.invoke(
                            DownloadHeaderClickEvent(
                                DOWNLOAD_ACTION_LOAD_RESULT,
                                data
                            )
                        )
                    }
                }

                setOnLongClickListener {
                    toggleIsChecked(deleteCheckbox, data.id)
                    true
                }
            }
            downloadHeaderTitle.text = data.name
            // Audit-28 #6: total 0 = unknown; size text shows bytes present.
            val formattedSize = formatShortFileSize(
                binding.root.context,
                maxOf(card.totalBytes, card.currentBytes)
            )

            if (card.child != null) {
                handleChildDownload(card, formattedSize)
            } else handleParentDownload(card, formattedSize)

            // Audit-26 #27: clear the listener BEFORE assigning
            // isChecked. The old order installed the new item's
            // listener first, so binding a recycled holder whose
            // checkbox state differed fired onItemSelectionChanged
            // for the new id with the old holder's state —
            // selecting/deselecting items the user never touched.
            deleteCheckbox.setOnCheckedChangeListener(null)
            deleteCheckbox.apply {
                isVisible = isMultiDeleteState
                isChecked = card.isSelected
            }
            if (isMultiDeleteState) {
                deleteCheckbox.setOnCheckedChangeListener { _, isChecked ->
                    onItemSelectionChanged.invoke(data.id, isChecked)
                }
            }
        }
    }

    private fun DownloadHeaderEpisodeBinding.handleChildDownload(
        card: VisualDownloadCached.Header,
        formattedSize: String
    ) {
        card.child ?: return
        downloadHeaderGotoChild.isVisible = false

        val posDur = getViewPos(card.data.id)
        watchProgressContainer.isVisible = true
        downloadHeaderEpisodeProgress.apply {
            isVisible = posDur != null
            posDur?.let {
                val max = (it.duration / 1000).toInt()
                val progress = (it.position / 1000).toInt()

                if (max > 0 && progress >= (0.95 * max).toInt()) {
                    playIcon.setImageResource(R.drawable.ic_baseline_check_24)
                    isVisible = false
                } else {
                    playIcon.setImageResource(R.drawable.netflix_play)
                    this.max = max
                    this.progress = progress
                    isVisible = true
                }
            }
        }

        downloadButton.resetView()
        val status = downloadButton.getStatus(card.child.id, card.currentBytes, card.totalBytes, card.isComplete)
        if (status == DownloadStatusTell.IsDone) {
            // We do this here instead if we are finished downloading
            // so that we can use the value from the view model
            // rather than extra unneeded disk operations and to prevent a
            // delay in updating download icon state.
            downloadButton.setProgress(card.currentBytes, card.totalBytes)
            downloadButton.applyMetaData(card.child.id, card.currentBytes, card.totalBytes, card.isComplete)
            // We will let the view model handle this
            downloadButton.doSetProgress = false
            downloadButton.progressBar.progressDrawable =
                downloadButton.getDrawableFromStatus(status)
                    ?.let { ContextCompat.getDrawable(downloadButton.context, it) }
            downloadHeaderInfo.text = formattedSize
        } else {
            // We need to make sure we restore the correct progress
            // when we refresh data in the adapter.
            val drawable = downloadButton.getDrawableFromStatus(status)?.let {
                ContextCompat.getDrawable(downloadButton.context, it)
            }
            downloadButton.statusView.setImageDrawable(drawable)
            downloadButton.progressBar.progressDrawable =
                ContextCompat.getDrawable(
                    downloadButton.context,
                    downloadButton.progressDrawable
                )
        }

        downloadHeaderInfo.isVisible = true
        downloadButton.setDefaultClickListener(card.child, downloadHeaderInfo, onItemClickEvent)
        downloadButton.isVisible = !isMultiDeleteState

        if (!isMultiDeleteState) {
            episodeHolder.setOnClickListener {
                onItemClickEvent.invoke(
                    DownloadClickEvent(
                        DOWNLOAD_ACTION_PLAY_FILE,
                        card.child
                    )
                )
            }
        }
    }

    private fun DownloadHeaderEpisodeBinding.handleParentDownload(
        card: VisualDownloadCached.Header,
        formattedSize: String
    ) {
        downloadButton.resetViewData()
        watchProgressContainer.isVisible = false
        downloadButton.isVisible = false
        downloadHeaderEpisodeProgress.isVisible = false
        downloadHeaderGotoChild.isVisible = !isMultiDeleteState

        try {
            downloadHeaderInfo.isVisible = true
            downloadHeaderInfo.text =
                downloadHeaderInfo.context.getString(R.string.extra_info_format).format(
                    card.totalDownloads,
                    downloadHeaderInfo.context.resources.getQuantityString(
                        R.plurals.episodes,
                        card.totalDownloads
                    ),
                    formattedSize
                )
        } catch (e: Exception) {
            downloadHeaderInfo.text = null
            logError(e)
        }

        if (!isMultiDeleteState) {
            episodeHolder.setOnClickListener {
                onHeaderClickEvent.invoke(
                    DownloadHeaderClickEvent(
                        DOWNLOAD_ACTION_GO_TO_CHILD,
                        card.data
                    )
                )
            }
        }
    }

    private fun bindChild(binding: ViewBinding, card: VisualDownloadCached.Child?) {
        if (binding !is DownloadChildEpisodeBinding || card == null) return

        val data = card.data
        binding.apply {
            val posDur = getViewPos(data.id)
            downloadChildEpisodeProgress.apply {
                isVisible = posDur != null
                posDur?.let {
                    val max = (it.duration / 1000).toInt()
                    val progress = (it.position / 1000).toInt()

                    if (max > 0 && progress >= (0.95 * max).toInt()) {
                        downloadChildEpisodePlay.setImageResource(R.drawable.ic_baseline_check_24)
                        isVisible = false
                    } else {
                        downloadChildEpisodePlay.setImageResource(R.drawable.play_button_transparent)
                        this.max = max
                        this.progress = progress
                        isVisible = true
                    }
                }
            }

            downloadButton.resetView()
            val status = downloadButton.getStatus(data.id, card.currentBytes, card.totalBytes, card.isComplete)
            if (status == DownloadStatusTell.IsDone) {
                // We do this here instead if we are finished downloading
                // so that we can use the value from the view model
                // rather than extra unneeded disk operations and to prevent a
                // delay in updating download icon state.
                downloadButton.setProgress(card.currentBytes, card.totalBytes)
                downloadButton.applyMetaData(data.id, card.currentBytes, card.totalBytes, card.isComplete)
                // We will let the view model handle this
                downloadButton.doSetProgress = false
                downloadButton.progressBar.progressDrawable =
                    downloadButton.getDrawableFromStatus(status)
                        ?.let { ContextCompat.getDrawable(downloadButton.context, it) }
                downloadChildEpisodeTextExtra.text =
                    formatShortFileSize(
                        downloadChildEpisodeTextExtra.context,
                        maxOf(card.totalBytes, card.currentBytes)
                    )
            } else {
                // We need to make sure we restore the correct progress
                // when we refresh data in the adapter.
                val drawable = downloadButton.getDrawableFromStatus(status)?.let {
                    ContextCompat.getDrawable(downloadButton.context, it)
                }
                downloadButton.statusView.setImageDrawable(drawable)
                downloadButton.progressBar.progressDrawable =
                    ContextCompat.getDrawable(
                        downloadButton.context,
                        downloadButton.progressDrawable
                    )
            }

            downloadButton.setDefaultClickListener(
                data,
                downloadChildEpisodeTextExtra,
                onItemClickEvent
            )
            downloadButton.isVisible = !isMultiDeleteState

            downloadChildEpisodeText.apply {
                text = context.getNameFull(data.name, data.episode, data.season)
                isSelected = true // Needed for text repeating
            }

            downloadChildEpisodeHolder.setOnClickListener {
                onItemClickEvent.invoke(DownloadClickEvent(DOWNLOAD_ACTION_PLAY_FILE, data))
            }

            downloadChildEpisodeHolder.apply {
                when {
                    isMultiDeleteState -> {
                        setOnClickListener {
                            toggleIsChecked(deleteCheckbox, data.id)
                        }
                        setOnLongClickListener {
                            toggleIsChecked(deleteCheckbox, data.id)
                            true
                        }
                    }

                    else -> {
                        setOnClickListener {
                            onItemClickEvent.invoke(
                                DownloadClickEvent(
                                    DOWNLOAD_ACTION_PLAY_FILE,
                                    data
                                )
                            )
                        }

                        setOnLongClickListener {
                            onItemSelectionChanged.invoke(data.id, true)
                            true
                        }
                    }
                }
            }

            // Audit-26 #27: see bindHeader — no callback while
            // binding the recycled checkbox.
            deleteCheckbox.setOnCheckedChangeListener(null)
            deleteCheckbox.apply {
                isVisible = isMultiDeleteState
                isChecked = card.isSelected
            }
            if (isMultiDeleteState) {
                deleteCheckbox.setOnCheckedChangeListener { _, isChecked ->
                    onItemSelectionChanged.invoke(data.id, isChecked)
                }
            }
        }
    }

    override fun onCreateCustomContent(parent: ViewGroup, viewType: Int): ViewHolderState<Any> {
        val inflater = LayoutInflater.from(parent.context)
        val binding = when (viewType) {
            VIEW_TYPE_HEADER -> DownloadHeaderEpisodeBinding.inflate(inflater, parent, false)
            VIEW_TYPE_CHILD -> DownloadChildEpisodeBinding.inflate(inflater, parent, false)
            else -> throw IllegalArgumentException("Invalid view type")
        }
        return ViewHolderState(binding)
    }

    override fun onBindContent(
        holder: ViewHolderState<Any>,
        item: VisualDownloadCached,
        position: Int
    ) {
        when (val binding = holder.view) {
            is DownloadHeaderEpisodeBinding -> bindHeader(
                binding,
                item as? VisualDownloadCached.Header
            )

            is DownloadChildEpisodeBinding -> bindChild(
                binding,
                item as? VisualDownloadCached.Child
            )
        }
    }

    override fun customContentViewType(item: VisualDownloadCached): Int {
        return when (item) {
            is VisualDownloadCached.Child -> VIEW_TYPE_CHILD
            is VisualDownloadCached.Header -> VIEW_TYPE_HEADER
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    fun setIsMultiDeleteState(value: Boolean) {
        if (isMultiDeleteState == value) return
        isMultiDeleteState = value
        notifyDataSetChanged() // This is shit, but what can you do?
    }

    private fun toggleIsChecked(checkbox: CheckBox, itemId: Int) {
        // Audit-26 #27: assigning isChecked already fires the
        // checked-change listener bound in multi-delete state;
        // the extra manual invoke delivered every toggle twice.
        // Outside multi-delete there is no listener (poster
        // long-press entering selection), so invoke manually.
        val isChecked = !checkbox.isChecked
        checkbox.isChecked = isChecked
        if (!isMultiDeleteState) {
            onItemSelectionChanged.invoke(itemId, isChecked)
        }
    }

    class DiffCallback : DiffUtil.ItemCallback<VisualDownloadCached>() {
        override fun areItemsTheSame(
            oldItem: VisualDownloadCached,
            newItem: VisualDownloadCached
        ): Boolean {
            return oldItem.data.id == newItem.data.id
        }

        override fun areContentsTheSame(
            oldItem: VisualDownloadCached,
            newItem: VisualDownloadCached
        ): Boolean {
            return oldItem == newItem
        }
    }
}