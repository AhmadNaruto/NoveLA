package my.noveldokusha.features.reader.domain

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListUpdateCallback
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.utils.inflater
import my.noveldokusha.core.utils.refererFor
import my.noveldokusha.reader.R
import my.noveldokusha.coreui.R as CoreUiR
import my.noveldokusha.strings.R as StringsR
import my.noveldokusha.reader.databinding.ActivityReaderListItemBodyBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemDividerBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemErrorBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemGoogleTranslateAttributionBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemImageBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemPaddingBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemProgressBarBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemSpecialTitleBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemTitleBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemTranslateAttributionBinding
import my.noveldokusha.reader.databinding.ActivityReaderListItemTranslatingBinding
import timber.log.Timber

internal class ReaderItemAdapter(
    private val ctx: Context,
    private val sourceList: List<ReaderItem>,
    private val bookUrl: String,
    private val currentTextSelectability: () -> Boolean,
    private val currentFontSize: () -> Float,
    private val currentLineHeight: () -> Float,
    private val currentParagraphSpacing: () -> Float,
    private val currentLetterSpacing: () -> Float,
    private val currentParagraphIndent: () -> Boolean = { false },
    private val currentParagraphFirstLetterBold: () -> Boolean = { false },
    private val currentTypeface: () -> Typeface,
    private val currentTypefaceBold: () -> Typeface,
    private val currentTextJustify: () -> Boolean,
    private val currentTextHyphenation: () -> Boolean,
    private val currentTextBold: () -> Boolean,
    private val currentTextItalic: () -> Boolean,
    private val currentTextUnderline: () -> Boolean,
    private val currentTextShadow: () -> Boolean,
    private val currentTextSmooth: () -> Boolean,
    private val currentMarginLeft: () -> Float,
    private val currentMarginRight: () -> Float,
    private val currentMarginTop: () -> Float,
    private val currentMarginBottom: () -> Float,
    private val currentParallelEnabled: () -> Boolean,
    private val currentParallelOrder: () -> String,
    private val onChapterStartVisible: (chapterUrl: String) -> Unit,
    private val onChapterEndVisible: (chapterUrl: String) -> Unit,
    private val onReloadReader: () -> Unit,
    private val onRetryChapter: (chapterIndex: Int) -> Unit,
    private val onOpenChapterInBrowser: (url: String) -> Unit,
    private val onClick: () -> Unit,
    private val currentTextColor: () -> String = { "" },
    private val currentManualHighlight: () -> HighlightPosition? = { null },
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val appFileResolver = AppFileResolver(ctx)
    private val displayMetrics = ctx.resources.displayMetrics
    private val bookStartText by lazy { ctx.getString(StringsR.string.reader_first_chapter) }
    private val bookEndText by lazy { ctx.getString(StringsR.string.reader_no_more_chapters) }
    private val currentReadingAloudDrawable by lazy {
        AppCompatResources.getDrawable(ctx, CoreUiR.drawable.translucent_current_reading_text_background)
    }

    // Immutable committed snapshot backing RecyclerView reads (pos 0 and itemCount - 1 wrap top/bottom Padding).
    private var snapshot: List<ReaderItem> = sourceList.toList()
    private var activeManualHighlight: HighlightPosition? = currentManualHighlight()

    // Cached typography & layout values to avoid per-bind pref reads and allocations while scrolling.
    private var cachedSpacingDp = Float.NaN
    private var cachedPaddingVerticalPx = 0
    private var cachedMarginLeftDp = Float.NaN
    private var cachedMarginLeftPx = 0
    private var cachedMarginRightDp = Float.NaN
    private var cachedMarginRightPx = 0
    private var cachedMarginTopDp = Float.NaN
    private var cachedMarginTopPx = 0
    private var cachedMarginBottomDp = Float.NaN
    private var cachedMarginBottomPx = 0

    private var cachedBaseTypeface: Typeface? = null
    private var cachedTypefaceStyle = -1
    private var cachedStyledTypeface: Typeface? = null

    private var cachedTextColorHex: String? = null
    private var cachedTextColorInt: Int? = null

    private var styleDirty = true
    private lateinit var cachedStyle: ReaderStyleSnapshot

    private val topPadding = ReaderItem.Padding(chapterIndex = Int.MIN_VALUE)
    private val bottomPadding = ReaderItem.Padding(chapterIndex = Int.MAX_VALUE)

    private val offsetListUpdateCallback = object : ListUpdateCallback {
        override fun onInserted(position: Int, count: Int) {
            notifyItemRangeInserted(position + 1, count)
        }

        override fun onRemoved(position: Int, count: Int) {
            notifyItemRangeRemoved(position + 1, count)
        }

        override fun onMoved(fromPosition: Int, toPosition: Int) {
            notifyItemMoved(fromPosition + 1, toPosition + 1)
        }

        override fun onChanged(position: Int, count: Int, payload: Any?) {
            notifyItemRangeChanged(position + 1, count, payload)
        }
    }

    private class ReaderStyleSnapshot(
        val textSelectable: Boolean,
        val fontSizeSp: Float,
        val originalFontSizeSp: Float,
        val lineHeight: Float,
        val letterSpacing: Float,
        val paragraphIndent: Boolean,
        val bodyIndentPx: Int,
        val originalIndentPx: Int,
        val paragraphFirstLetterBold: Boolean,
        val bodyTypeface: Typeface,
        val typefaceBold: Typeface,
        val textJustify: Boolean,
        val textHyphenation: Boolean,
        val textUnderline: Boolean,
        val textShadow: Boolean,
        val textSmooth: Boolean,
        val padLeftPx: Int,
        val padRightPx: Int,
        val padTopPx: Int,
        val padBottomPx: Int,
        val parallelEnabled: Boolean,
        val parallelTranslationFirst: Boolean,
        val textColorInt: Int?,
    )

    private class AppliedTextViewStyle {
        var rawText: String? = null
        var indentPx: Int = -1
        var firstLetterBold: Boolean = false
        var fontSizeSp: Float = Float.NaN
        var lineHeight: Float = Float.NaN
        var letterSpacing: Float = Float.NaN
        var typeface: Typeface? = null
        var underline: Boolean? = null
        var shadow: Boolean? = null
        var smooth: Boolean? = null
        var justify: Boolean? = null
        var hyphenation: Boolean? = null
        var colorInitialized: Boolean = false
        var textColorInt: Int? = null
        var padLeft: Int = -1
        var padTop: Int = -1
        var padRight: Int = -1
        var padBottom: Int = -1
    }

    /**
     * Synchronizes adapter snapshot with [sourceList] using [DiffUtil] synchronously on the Main
     * thread so immediate post-update scroll anchoring sees exact item positions and counts.
     */
    fun syncList() {
        activeManualHighlight = currentManualHighlight()
        val oldSnapshot = snapshot
        val newSnapshot = sourceList.toList()
        if (oldSnapshot.isEmpty() && newSnapshot.isEmpty()) return
        snapshot = newSnapshot
        when {
            oldSnapshot.isEmpty() -> notifyItemRangeInserted(1, newSnapshot.size)
            newSnapshot.isEmpty() -> notifyItemRangeRemoved(1, oldSnapshot.size)
            else -> {
                val diffResult = DiffUtil.calculateDiff(
                    ReaderDiffCallback(oldSnapshot, newSnapshot),
                    false
                )
                diffResult.dispatchUpdatesTo(offsetListUpdateCallback)
            }
        }
    }

    /** Rebinds only visible/cached styleable ViewHolders without detaching views or reloading images. */
    fun notifyStyleChanged() {
        styleDirty = true
        if (snapshot.isNotEmpty()) {
            notifyItemRangeChanged(1, snapshot.size, PAYLOAD_STYLE)
        }
    }

    /** Updates background highlight on at most the previous and newly highlighted items. */
    fun onManualHighlightChanged(newHighlight: HighlightPosition?) {
        val oldHighlight = activeManualHighlight
        if (oldHighlight == newHighlight) return
        activeManualHighlight = newHighlight

        oldHighlight?.toAdapterPosition()?.let { pos ->
            notifyItemChanged(pos, PAYLOAD_HIGHLIGHT)
        }
        newHighlight?.toAdapterPosition()?.let { pos ->
            notifyItemChanged(pos, PAYLOAD_HIGHLIGHT)
        }
    }

    private fun HighlightPosition.toAdapterPosition(): Int? {
        val index = indexOfReaderItem(
            list = snapshot,
            chapterIndex = chapterIndex,
            chapterItemPosition = chapterItemPosition,
        )
        return if (index != -1) fromIndexToPosition(index) else null
    }

    override fun getItemCount(): Int = snapshot.size + 2

    fun getItem(position: Int): ReaderItem = when (position) {
        0 -> topPadding
        itemCount - 1 -> bottomPadding
        else -> snapshot[position - 1]
    }

    fun getFirstVisibleItemIndexGivenPosition(firstVisiblePosition: Int): Int =
        when (firstVisiblePosition) {
            in 1 until (itemCount - 1) -> firstVisiblePosition - 1
            0 -> 0
            itemCount - 1 -> itemCount - 1
            else -> -1
        }

    fun fromPositionToIndex(position: Int): Int = when (position) {
        in 1 until (itemCount - 1) -> position - 1
        else -> -1
    }

    fun fromIndexToPosition(index: Int): Int = when (index) {
        in 0 until snapshot.size -> index + 1
        else -> -1
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is ReaderItem.Body -> VIEW_TYPE_BODY
        is ReaderItem.Image -> VIEW_TYPE_IMAGE
        is ReaderItem.BookEnd -> VIEW_TYPE_BOOK_END
        is ReaderItem.BookStart -> VIEW_TYPE_BOOK_START
        is ReaderItem.Divider -> VIEW_TYPE_DIVIDER
        is ReaderItem.Error -> VIEW_TYPE_ERROR
        is ReaderItem.Padding -> VIEW_TYPE_PADDING
        is ReaderItem.Progressbar -> VIEW_TYPE_PROGRESSBAR
        is ReaderItem.Title -> VIEW_TYPE_TITLE
        is ReaderItem.Translating -> VIEW_TYPE_TRANSLATING
        is ReaderItem.GoogleTranslateAttribution -> VIEW_TYPE_GOOGLE_ATTRIBUTION
        is ReaderItem.TranslateAttribution -> VIEW_TYPE_TRANSLATE_ATTRIBUTION
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = parent.inflater
        return when (viewType) {
            VIEW_TYPE_BODY -> BodyViewHolder(
                ActivityReaderListItemBodyBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_IMAGE -> ImageViewHolder(
                ActivityReaderListItemImageBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_BOOK_END, VIEW_TYPE_BOOK_START -> SpecialTitleViewHolder(
                ActivityReaderListItemSpecialTitleBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_DIVIDER -> StaticViewHolder(
                ActivityReaderListItemDividerBinding.inflate(inflater, parent, false).root
            )
            VIEW_TYPE_ERROR -> ErrorViewHolder(
                ActivityReaderListItemErrorBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_PADDING -> StaticViewHolder(
                ActivityReaderListItemPaddingBinding.inflate(inflater, parent, false).root
            )
            VIEW_TYPE_PROGRESSBAR -> StaticViewHolder(
                ActivityReaderListItemProgressBarBinding.inflate(inflater, parent, false).root
            )
            VIEW_TYPE_TITLE -> TitleViewHolder(
                ActivityReaderListItemTitleBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_TRANSLATING -> TranslatingViewHolder(
                ActivityReaderListItemTranslatingBinding.inflate(inflater, parent, false)
            )
            VIEW_TYPE_GOOGLE_ATTRIBUTION -> StaticViewHolder(
                ActivityReaderListItemGoogleTranslateAttributionBinding.inflate(inflater, parent, false).root
            )
            VIEW_TYPE_TRANSLATE_ATTRIBUTION -> TranslateAttributionViewHolder(
                ActivityReaderListItemTranslateAttributionBinding.inflate(inflater, parent, false)
            )
            else -> error("Unknown reader viewType=$viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val item = getItem(position)
        when (holder) {
            is BodyViewHolder -> holder.bind(item as ReaderItem.Body, invokeCallbacks = true)
            is ImageViewHolder -> holder.bind(item as ReaderItem.Image, invokeCallbacks = true)
            is SpecialTitleViewHolder -> holder.bind(item)
            is ErrorViewHolder -> holder.bind(item as ReaderItem.Error)
            is TitleViewHolder -> holder.bind(item as ReaderItem.Title)
            is TranslatingViewHolder -> holder.bind(item as ReaderItem.Translating)
            is TranslateAttributionViewHolder -> holder.bind(item as ReaderItem.TranslateAttribution)
            is StaticViewHolder -> Unit
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        var needStyle = false
        var needHighlight = false
        for (payload in payloads) {
            when (payload) {
                PAYLOAD_STYLE -> needStyle = true
                PAYLOAD_HIGHLIGHT -> needHighlight = true
                else -> {
                    onBindViewHolder(holder, position)
                    return
                }
            }
        }
        val item = getItem(position)
        if (needStyle) {
            when (holder) {
                is BodyViewHolder -> holder.bind(item as ReaderItem.Body, invokeCallbacks = false)
                is TitleViewHolder -> holder.bind(item as ReaderItem.Title)
                is SpecialTitleViewHolder -> holder.bind(item)
                is ErrorViewHolder -> holder.bind(item as ReaderItem.Error)
                else -> Unit
            }
        } else if (needHighlight) {
            when (holder) {
                is BodyViewHolder -> holder.updateHighlight(getItemReadingStateBackground(item))
                is TitleViewHolder -> holder.updateHighlight(getItemReadingStateBackground(item))
                else -> Unit
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        when (holder) {
            is BodyViewHolder -> {
                holder.binding.bodyTranslated.clearSelectionIfActive()
                holder.binding.bodyOriginal.clearSelectionIfActive()
            }
            is TitleViewHolder -> holder.binding.titleTranslated.clearSelectionIfActive()
            is SpecialTitleViewHolder -> holder.binding.specialTitle.clearSelectionIfActive()
            is ErrorViewHolder -> holder.binding.error.clearSelectionIfActive()
        }
        super.onViewRecycled(holder)
    }

    private class StaticViewHolder(root: View) : RecyclerView.ViewHolder(root)

    private inner class BodyViewHolder(
        val binding: ActivityReaderListItemBodyBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ReaderItem.Body, invokeCallbacks: Boolean) {
            val style = currentStyle()
            val parallelEnabled = style.parallelEnabled && item.textTranslated != null

            if (parallelEnabled) {
                val primaryText = if (style.parallelTranslationFirst) item.textTranslated else item.text
                val secondaryText = if (style.parallelTranslationFirst) item.text else item.textTranslated

                bindBodyTextView(
                    tv = binding.bodyTranslated,
                    rawText = primaryText,
                    fontSizeSp = style.fontSizeSp,
                    indentPx = style.bodyIndentPx,
                    style = style,
                )
                bindBodyTextView(
                    tv = binding.bodyOriginal,
                    rawText = secondaryText,
                    fontSizeSp = style.originalFontSizeSp,
                    indentPx = style.originalIndentPx,
                    style = style,
                )
                if (binding.bodyOriginal.visibility != View.VISIBLE) {
                    binding.bodyOriginal.visibility = View.VISIBLE
                }
            } else {
                bindBodyTextView(
                    tv = binding.bodyTranslated,
                    rawText = item.textToDisplay,
                    fontSizeSp = style.fontSizeSp,
                    indentPx = style.bodyIndentPx,
                    style = style,
                )
                if (binding.bodyOriginal.visibility != View.GONE) {
                    binding.bodyOriginal.visibility = View.GONE
                }
            }

            updateHighlight(getItemReadingStateBackground(item))

            if (invokeCallbacks) {
                when (item.location) {
                    ReaderItem.Location.FIRST -> onChapterStartVisible(item.chapterUrl)
                    ReaderItem.Location.LAST -> onChapterEndVisible(item.chapterUrl)
                    else -> Unit
                }
            }
        }

        fun updateHighlight(bg: Drawable?) {
            if (binding.root.background !== bg) {
                binding.root.background = bg
            }
        }
    }

    private inner class ImageViewHolder(
        private val binding: ActivityReaderListItemImageBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ReaderItem.Image, invokeCallbacks: Boolean) {
            if (binding.image.heightToWidthRatio != item.image.yrel) {
                binding.image.heightToWidthRatio = item.image.yrel
            }

            val imageModel = appFileResolver.resolvedBookImagePath(
                bookUrl = bookUrl,
                imagePath = item.image.path,
                isCover = false
            )
            val previousModel = binding.image.getTag(R.id.reader_image_model)
            val previousFailed = binding.image.getTag(R.id.reader_image_failed) as? Boolean ?: false

            if (previousModel != imageModel || previousFailed) {
                binding.image.setTag(R.id.reader_image_model, imageModel)
                binding.image.setTag(R.id.reader_image_proxy_tried, false)
                binding.image.setTag(R.id.reader_image_failed, false)

                // ponytail: Referer для прямых URL — чтобы серверы-источники не блокировали загрузку
                val referer = (imageModel as? String)
                    ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?.let(::refererFor)

                binding.image.load(imageModel) {
                    scale(coil3.size.Scale.FIT)
                    size(1024)
                    if (!referer.isNullOrEmpty()) {
                        httpHeaders(NetworkHeaders.Builder().set("Referer", referer).build())
                    }
                    listener(onError = { _, _ ->
                        Timber.d("viewImage: load error for path=%s", item.image.path)
                        val proxyTried = binding.image.getTag(R.id.reader_image_proxy_tried) as? Boolean ?: false
                        if (!proxyTried && item.image.path.startsWith("http")) {
                            binding.image.setTag(R.id.reader_image_proxy_tried, true)
                            val proxyUrl = "https://images.weserv.nl/?url=${android.net.Uri.encode(item.image.path)}"
                            Timber.d("viewImage: trying proxy url=%s", proxyUrl)
                            binding.image.load(proxyUrl) {
                                scale(coil3.size.Scale.FIT)
                                size(1024)
                                error(CoreUiR.drawable.ic_baseline_error_outline_24)
                                listener(onError = { _, _ ->
                                    binding.image.setTag(R.id.reader_image_failed, true)
                                })
                            }
                        } else {
                            binding.image.setTag(R.id.reader_image_failed, true)
                        }
                    })
                }
            }

            if (invokeCallbacks) {
                when (item.location) {
                    ReaderItem.Location.FIRST -> onChapterStartVisible(item.chapterUrl)
                    ReaderItem.Location.LAST -> onChapterEndVisible(item.chapterUrl)
                    else -> Unit
                }
            }
        }
    }

    private inner class SpecialTitleViewHolder(
        val binding: ActivityReaderListItemSpecialTitleBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ReaderItem) {
            val rawText = when (item) {
                is ReaderItem.BookStart -> bookStartText
                is ReaderItem.BookEnd -> bookEndText
                else -> return
            }
            val style = currentStyle()
            bindSimpleStyledText(
                tv = binding.specialTitle,
                rawText = rawText,
                typeface = style.typefaceBold,
                textSelectable = style.textSelectable,
                textColorInt = style.textColorInt,
            )
        }
    }

    private inner class TitleViewHolder(
        val binding: ActivityReaderListItemTitleBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ReaderItem.Title) {
            val style = currentStyle()
            bindSimpleStyledText(
                tv = binding.titleTranslated,
                rawText = item.textToDisplay,
                typeface = style.typefaceBold,
                textSelectable = style.textSelectable,
                textColorInt = style.textColorInt,
            )
            updateHighlight(getItemReadingStateBackground(item))
            if (binding.titleOriginal.visibility != View.GONE) {
                binding.titleOriginal.visibility = View.GONE
            }
        }

        fun updateHighlight(bg: Drawable?) {
            if (binding.root.background !== bg) {
                binding.root.background = bg
            }
        }
    }

    private inner class ErrorViewHolder(
        val binding: ActivityReaderListItemErrorBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundItem: ReaderItem.Error? = null

        init {
            binding.reloadButton.setOnClickListener {
                boundItem?.let { onRetryChapter(it.chapterIndex) }
            }
            binding.openInBrowserButton.setOnClickListener {
                boundItem?.let { onOpenChapterInBrowser(it.authUrl ?: it.chapterUrl) }
            }
        }

        fun bind(item: ReaderItem.Error) {
            boundItem = item
            val style = currentStyle()
            bindSimpleStyledText(
                tv = binding.error,
                rawText = item.text,
                typeface = null,
                textSelectable = style.textSelectable,
                textColorInt = style.textColorInt,
            )
            val showBrowserBtn = item.chapterUrl.isNotBlank() || item.authUrl != null
            val targetVisibility = if (showBrowserBtn) View.VISIBLE else View.GONE
            if (binding.openInBrowserButton.visibility != targetVisibility) {
                binding.openInBrowserButton.visibility = targetVisibility
            }
        }
    }

    private inner class TranslatingViewHolder(
        private val binding: ActivityReaderListItemTranslatingBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private var lastLangPair: Pair<String, String>? = null

        fun bind(item: ReaderItem.Translating) {
            val langPair = item.sourceLang to item.targetLang
            if (lastLangPair != langPair) {
                lastLangPair = langPair
                binding.text.text = ctx.getString(
                    StringsR.string.translating_from_lang_a_to_lang_b,
                    item.sourceLang,
                    item.targetLang
                )
            }
        }
    }

    private class TranslateAttributionViewHolder(
        private val binding: ActivityReaderListItemTranslateAttributionBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ReaderItem.TranslateAttribution) {
            val expected = when (item.provider) {
                "gemini" -> "Powered by Gemini"
                else -> "Powered by Google Translate"
            }
            if (binding.attributionText.text != expected) {
                binding.attributionText.text = expected
            }
        }
    }

    private class ReaderDiffCallback(
        private val oldList: List<ReaderItem>,
        private val newList: List<ReaderItem>,
    ) : DiffUtil.Callback() {

        override fun getOldListSize(): Int = oldList.size
        override fun getNewListSize(): Int = newList.size

        override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
            val oldItem = oldList[oldItemPosition]
            val newItem = newList[newItemPosition]
            if (oldItem === newItem) return true
            if (oldItem::class != newItem::class) return false
            return when (oldItem) {
                is ReaderItem.Position -> {
                    val other = newItem as ReaderItem.Position
                    oldItem.chapterIndex == other.chapterIndex &&
                        oldItem.chapterItemPosition == other.chapterItemPosition
                }
                else -> oldItem.chapterIndex == newItem.chapterIndex
            }
        }

        override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
            val oldItem = oldList[oldItemPosition]
            val newItem = newList[newItemPosition]
            return oldItem === newItem || oldItem == newItem
        }
    }

    private fun currentStyle(): ReaderStyleSnapshot {
        if (!styleDirty && ::cachedStyle.isInitialized) return cachedStyle

        val fontSize = currentFontSize()
        val originalFontSize = fontSize * 0.85f
        val baseTypeface = currentTypeface()
        val bold = currentTextBold()
        val italic = currentTextItalic()
        val style = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val paragraphIndent = currentParagraphIndent()
        val bodyIndentPx = if (paragraphIndent) (spToPx(fontSize) * 0.5f).toInt() else -1
        val origIndentPx = if (paragraphIndent) (spToPx(originalFontSize) * 0.5f).toInt() else -1
        val paddingVertical = resolvePaddingVerticalPx()

        val styleSnapshot = ReaderStyleSnapshot(
            textSelectable = currentTextSelectability(),
            fontSizeSp = fontSize,
            originalFontSizeSp = originalFontSize,
            lineHeight = currentLineHeight(),
            letterSpacing = currentLetterSpacing(),
            paragraphIndent = paragraphIndent,
            bodyIndentPx = bodyIndentPx,
            originalIndentPx = origIndentPx,
            paragraphFirstLetterBold = currentParagraphFirstLetterBold(),
            bodyTypeface = resolveStyledTypeface(baseTypeface, style),
            typefaceBold = currentTypefaceBold(),
            textJustify = currentTextJustify(),
            textHyphenation = currentTextHyphenation(),
            textUnderline = currentTextUnderline(),
            textShadow = currentTextShadow(),
            textSmooth = currentTextSmooth(),
            padLeftPx = resolveMarginLeftPx(),
            padRightPx = resolveMarginRightPx(),
            padTopPx = resolveMarginTopPx() + paddingVertical,
            padBottomPx = resolveMarginBottomPx() + paddingVertical,
            parallelEnabled = currentParallelEnabled(),
            parallelTranslationFirst = currentParallelOrder() == "TRANSLATION_FIRST",
            textColorInt = parseTextColor(currentTextColor()),
        )
        cachedStyle = styleSnapshot
        styleDirty = false
        return styleSnapshot
    }

    private fun dpToPx(dp: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        dp,
        displayMetrics
    ).toInt()

    private fun spToPx(sp: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        sp,
        displayMetrics
    )

    private fun resolveStyledTypeface(base: Typeface, style: Int): Typeface {
        if (style == Typeface.NORMAL) return base
        if (cachedBaseTypeface === base && cachedTypefaceStyle == style) {
            cachedStyledTypeface?.let { return it }
        }
        return Typeface.create(base, style).also {
            cachedBaseTypeface = base
            cachedTypefaceStyle = style
            cachedStyledTypeface = it
        }
    }

    private fun resolvePaddingVerticalPx(): Int {
        val dp = currentParagraphSpacing()
        if (dp != cachedSpacingDp) {
            cachedSpacingDp = dp
            cachedPaddingVerticalPx = dpToPx(dp)
        }
        return cachedPaddingVerticalPx
    }

    private fun resolveMarginLeftPx(): Int {
        val dp = currentMarginLeft()
        if (dp != cachedMarginLeftDp) {
            cachedMarginLeftDp = dp
            cachedMarginLeftPx = dpToPx(dp)
        }
        return cachedMarginLeftPx
    }

    private fun resolveMarginRightPx(): Int {
        val dp = currentMarginRight()
        if (dp != cachedMarginRightDp) {
            cachedMarginRightDp = dp
            cachedMarginRightPx = dpToPx(dp)
        }
        return cachedMarginRightPx
    }

    private fun resolveMarginTopPx(): Int {
        val dp = currentMarginTop()
        if (dp != cachedMarginTopDp) {
            cachedMarginTopDp = dp
            cachedMarginTopPx = dpToPx(dp)
        }
        return cachedMarginTopPx
    }

    private fun resolveMarginBottomPx(): Int {
        val dp = currentMarginBottom()
        if (dp != cachedMarginBottomDp) {
            cachedMarginBottomDp = dp
            cachedMarginBottomPx = dpToPx(dp)
        }
        return cachedMarginBottomPx
    }

    private fun bindBodyTextView(
        tv: TextView,
        rawText: String,
        fontSizeSp: Float,
        indentPx: Int,
        style: ReaderStyleSnapshot,
    ) {
        val applied = (tv.getTag(R.id.reader_tv_style_state) as? AppliedTextViewStyle)
            ?: AppliedTextViewStyle().also { tv.setTag(R.id.reader_tv_style_state, it) }

        if (applied.fontSizeSp != fontSizeSp) {
            applied.fontSizeSp = fontSizeSp
            tv.textSize = fontSizeSp
        }
        if (applied.typeface !== style.bodyTypeface) {
            applied.typeface = style.bodyTypeface
            tv.typeface = style.bodyTypeface
        }
        if (applied.underline != style.textUnderline) {
            applied.underline = style.textUnderline
            tv.paintFlags = if (style.textUnderline) {
                tv.paintFlags or Paint.UNDERLINE_TEXT_FLAG
            } else {
                tv.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
            }
        }
        if (applied.shadow != style.textShadow) {
            applied.shadow = style.textShadow
            if (style.textShadow) tv.setShadowLayer(1f, 1f, 1f, 0x66000000.toInt())
            else tv.setShadowLayer(0f, 0f, 0f, 0)
        }
        if (applied.smooth != style.textSmooth) {
            applied.smooth = style.textSmooth
            tv.paint.isAntiAlias = style.textSmooth
        }
        if (applied.justify != style.textJustify) {
            applied.justify = style.textJustify
            tv.justificationMode = if (style.textJustify) 1 else 0 // ponytail: literal is API26-safe on compileSdk37
        }
        if (applied.hyphenation != style.textHyphenation) {
            applied.hyphenation = style.textHyphenation
            tv.hyphenationFrequency = if (style.textHyphenation) {
                Layout.HYPHENATION_FREQUENCY_FULL
            } else {
                Layout.HYPHENATION_FREQUENCY_NONE
            }
        }
        if (applied.lineHeight != style.lineHeight) {
            applied.lineHeight = style.lineHeight
            tv.setLineSpacing(0f, style.lineHeight)
        }
        if (applied.letterSpacing != style.letterSpacing) {
            applied.letterSpacing = style.letterSpacing
            tv.letterSpacing = style.letterSpacing
        }
        if (!applied.colorInitialized || applied.textColorInt != style.textColorInt) {
            applied.colorInitialized = true
            applied.textColorInt = style.textColorInt
            applyTextColor(tv, style.textColorInt)
        }
        if (applied.padLeft != style.padLeftPx ||
            applied.padTop != style.padTopPx ||
            applied.padRight != style.padRightPx ||
            applied.padBottom != style.padBottomPx
        ) {
            applied.padLeft = style.padLeftPx
            applied.padTop = style.padTopPx
            applied.padRight = style.padRightPx
            applied.padBottom = style.padBottomPx
            tv.setPadding(style.padLeftPx, style.padTopPx, style.padRightPx, style.padBottomPx)
        }

        val selectabilityChanged = tv.updateTextSelectability(style.textSelectable)
        val firstLetterBold = style.paragraphFirstLetterBold
        if (selectabilityChanged ||
            applied.rawText !== rawText ||
            applied.indentPx != indentPx ||
            applied.firstLetterBold != firstLetterBold
        ) {
            applied.rawText = rawText
            applied.indentPx = indentPx
            applied.firstLetterBold = firstLetterBold
            val formatted = buildFormattedBodyText(
                rawText = rawText,
                indentPx = indentPx,
                firstLetterBold = firstLetterBold,
            )
            if (style.textSelectable) {
                tv.setText(formatted, TextView.BufferType.SPANNABLE)
            } else {
                tv.text = formatted
            }
        }
    }

    private fun buildFormattedBodyText(
        rawText: String,
        indentPx: Int,
        firstLetterBold: Boolean,
    ): CharSequence {
        val applyIndent = indentPx > 0
        val firstLetterIndex = if (firstLetterBold) rawText.indexOfFirst { it.isLetter() } else -1
        val applyBoldFirst = firstLetterIndex >= 0
        if (!applyIndent && !applyBoldFirst) return rawText

        return SpannableString(rawText).apply {
            if (applyIndent) {
                setSpan(
                    LeadingMarginSpan.Standard(indentPx, 0),
                    0,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            if (applyBoldFirst) {
                setSpan(
                    StyleSpan(Typeface.BOLD),
                    firstLetterIndex,
                    firstLetterIndex + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                setSpan(
                    RelativeSizeSpan(1.15f),
                    firstLetterIndex,
                    firstLetterIndex + 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
    }

    private fun bindSimpleStyledText(
        tv: TextView,
        rawText: String,
        typeface: Typeface?,
        textSelectable: Boolean,
        textColorInt: Int?,
    ) {
        val applied = (tv.getTag(R.id.reader_tv_style_state) as? AppliedTextViewStyle)
            ?: AppliedTextViewStyle().also { tv.setTag(R.id.reader_tv_style_state, it) }

        if (typeface != null && applied.typeface !== typeface) {
            applied.typeface = typeface
            tv.typeface = typeface
        }
        if (!applied.colorInitialized || applied.textColorInt != textColorInt) {
            applied.colorInitialized = true
            applied.textColorInt = textColorInt
            applyTextColor(tv, textColorInt)
        }
        val selectabilityChanged = tv.updateTextSelectability(textSelectable)
        if (selectabilityChanged || applied.rawText !== rawText) {
            applied.rawText = rawText
            if (textSelectable) {
                tv.setText(rawText, TextView.BufferType.SPANNABLE)
            } else {
                tv.text = rawText
            }
        }
    }

    /** Returns true if selectability changed on this TextView instance. */
    private fun TextView.updateTextSelectability(selectableText: Boolean): Boolean {
        val previous = getTag(R.id.reader_orig_selectability) as? Boolean
        if (previous == selectableText) return false

        setTag(R.id.reader_orig_selectability, selectableText)
        if (isTextSelectable != selectableText) {
            setTextIsSelectable(selectableText)
        }
        if (selectableText) {
            // Добавляем пункт "Поиск в браузере" в меню выделения текста
            if (customSelectionActionModeCallback == null) {
                customSelectionActionModeCallback = object : android.view.ActionMode.Callback {
                    override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
                        menu.add(0, MENU_ID_SEARCH_WEB, 0, ctx.getString(StringsR.string.search_web))
                            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_NEVER)
                        return true
                    }
                    override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false
                    override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
                        if (item.itemId == MENU_ID_SEARCH_WEB) {
                            val start = selectionStart.coerceAtLeast(0)
                            val end = selectionEnd.coerceAtLeast(0)
                            val selected = text.substring(minOf(start, end), maxOf(start, end))
                            if (selected.isNotBlank()) {
                                val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
                                    putExtra(android.app.SearchManager.QUERY, selected)
                                }
                                ctx.startActivity(intent)
                            }
                            mode.finish()
                            return true
                        }
                        return false
                    }
                    override fun onDestroyActionMode(mode: android.view.ActionMode) {}
                }
            }
            setTextSelectionAwareClick { onClick() }
        } else {
            customSelectionActionModeCallback = null
            setOnClickListener { onClick() }
            setOnTouchListener(null)
        }
        return true
    }

    private fun TextView.clearSelectionIfActive() {
        if (isTextSelectable && hasSelection()) {
            (text as? Spannable)?.let(Selection::removeSelection)
        }
        if (hasFocus()) clearFocus()
    }

    private fun parseTextColor(hex: String): Int? {
        if (cachedTextColorHex == hex) return cachedTextColorInt
        val parsed = if (hex.isNotEmpty()) runCatching { android.graphics.Color.parseColor("#$hex") }.getOrNull() else null
        cachedTextColorHex = hex
        cachedTextColorInt = parsed
        return parsed
    }

    private fun applyTextColor(tv: TextView, customColorInt: Int?) {
        if (tv.getTag(R.id.reader_orig_color) == null) {
            tv.setTag(R.id.reader_orig_color, tv.textColors)
        }
        if (customColorInt != null) {
            tv.setTextColor(customColorInt)
        } else {
            (tv.getTag(R.id.reader_orig_color) as? ColorStateList)?.let { tv.setTextColor(it) }
        }
    }

    private fun getItemReadingStateBackground(item: ReaderItem): Drawable? {
        val manualHighlight = activeManualHighlight ?: return null
        if (item is ReaderItem.Position &&
            item.chapterIndex == manualHighlight.chapterIndex &&
            item.chapterItemPosition == manualHighlight.chapterItemPosition
        ) {
            return currentReadingAloudDrawable
        }
        return null
    }

    private fun View.setTextSelectionAwareClick(action: () -> Unit) {
        setOnClickListener { action() }
        setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP && !this.isFocused) {
                performClick()
            }
            false
        }
    }

    companion object {
        private const val MENU_ID_SEARCH_WEB = 9999

        private const val VIEW_TYPE_BODY = 0
        private const val VIEW_TYPE_IMAGE = 1
        private const val VIEW_TYPE_BOOK_END = 2
        private const val VIEW_TYPE_BOOK_START = 3
        private const val VIEW_TYPE_DIVIDER = 4
        private const val VIEW_TYPE_ERROR = 5
        private const val VIEW_TYPE_PADDING = 6
        private const val VIEW_TYPE_PROGRESSBAR = 7
        private const val VIEW_TYPE_TITLE = 8
        private const val VIEW_TYPE_TRANSLATING = 9
        private const val VIEW_TYPE_GOOGLE_ATTRIBUTION = 10
        private const val VIEW_TYPE_TRANSLATE_ATTRIBUTION = 11

        private val PAYLOAD_STYLE = Any()
        private val PAYLOAD_HIGHLIGHT = Any()
    }
}
