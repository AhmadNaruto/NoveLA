package my.noveldokusha.features.reader.domain

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import coil3.load
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import my.noveldokusha.core.AppFileResolver
import my.noveldokusha.core.utils.inflater
import my.noveldokusha.core.utils.refererFor
import my.noveldokusha.reader.R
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
    list: List<ReaderItem>,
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
) : ArrayAdapter<ReaderItem>(ctx, 0, list) {
    private val appFileResolver = AppFileResolver(ctx)
    private val displayMetrics = ctx.resources.displayMetrics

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

    override fun notifyDataSetChanged() {
        styleDirty = true
        super.notifyDataSetChanged()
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

        val snapshot = ReaderStyleSnapshot(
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
        cachedStyle = snapshot
        styleDirty = false
        return snapshot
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

    override fun getCount() = super.getCount() + 2
    override fun getItem(position: Int): ReaderItem = when (position) {
        0 -> topPadding
        count - 1 -> bottomPadding
        else -> super.getItem(position - 1)!!
    }

    fun getFirstVisibleItemIndexGivenPosition(firstVisiblePosition: Int): Int =
        when (firstVisiblePosition) {
            in 1 until (count - 1) -> firstVisiblePosition - 1
            0 -> 0
            count - 1 -> count - 1
            else -> -1
        }

    fun fromPositionToIndex(position: Int): Int = when (position) {
        in 1 until (count - 1) -> position - 1
        else -> -1
    }

    fun fromIndexToPosition(index: ItemIndex): Int = when (index) {
        in 0 until super.getCount() -> index + 1
        else -> -1
    }

    private val topPadding = ReaderItem.Padding(chapterIndex = Int.MIN_VALUE)
    private val bottomPadding = ReaderItem.Padding(chapterIndex = Int.MAX_VALUE)

    override fun hasStableIds(): Boolean = true

    override fun getItemId(position: Int): Long {
        if (position == 0) return Long.MIN_VALUE
        if (position == count - 1) return Long.MAX_VALUE
        val item = super.getItem(position - 1)!!
        return when (item) {
            is ReaderItem.Position -> (item.chapterIndex.toLong() shl 32) or (item.chapterItemPosition.toLong() and 0xFFFFFFFFL)
            is ReaderItem.BookStart -> (item.chapterIndex.toLong() shl 32) or 1L
            is ReaderItem.BookEnd -> (item.chapterIndex.toLong() shl 32) or 2L
            is ReaderItem.Divider -> (item.chapterIndex.toLong() shl 32) or 3L
            is ReaderItem.Progressbar -> (item.chapterIndex.toLong() shl 32) or 4L
            is ReaderItem.Translating -> (item.chapterIndex.toLong() shl 32) or 5L
            is ReaderItem.Error -> (item.chapterIndex.toLong() shl 32) or 6L
            is ReaderItem.GoogleTranslateAttribution -> (item.chapterIndex.toLong() shl 32) or 7L
            is ReaderItem.TranslateAttribution -> (item.chapterIndex.toLong() shl 32) or 8L
            else -> item.chapterIndex.toLong()
        }
    }

    override fun getViewTypeCount(): Int = 12
    override fun getItemViewType(position: Int) = when (getItem(position)) {
        is ReaderItem.Body -> 0
        is ReaderItem.Image -> 1
        is ReaderItem.BookEnd -> 2
        is ReaderItem.BookStart -> 3
        is ReaderItem.Divider -> 4
        is ReaderItem.Error -> 5
        is ReaderItem.Padding -> 6
        is ReaderItem.Progressbar -> 7
        is ReaderItem.Title -> 8
        is ReaderItem.Translating -> 9
        is ReaderItem.GoogleTranslateAttribution -> 10
        is ReaderItem.TranslateAttribution -> 11
    }

    private inline fun <reified T> View?.reuseOrBind(bindFallback: (View) -> T, inflate: () -> T): T {
        val existing = this?.tag as? T
        if (existing != null) return existing
        return if (this != null) bindFallback(this).also { tag = it } else inflate()
    }

    private fun viewTranslateAttribution(convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemGoogleTranslateAttributionBinding.bind(it) },
            inflate = {
                ActivityReaderListItemGoogleTranslateAttributionBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        return bind.root
    }

    private fun viewTranslateAttributionNew(item: ReaderItem.TranslateAttribution, convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemTranslateAttributionBinding.bind(it) },
            inflate = {
                ActivityReaderListItemTranslateAttributionBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        val expected = when (item.provider) {
            "gemini" -> "Powered by Gemini"
            else -> "Powered by Google Translate"
        }
        if (bind.attributionText.text != expected) {
            bind.attributionText.text = expected
        }
        return bind.root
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

    private fun viewBody(item: ReaderItem.Body, convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemBodyBinding.bind(it) },
            inflate = {
                ActivityReaderListItemBodyBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )

        val style = currentStyle()
        val parallelEnabled = style.parallelEnabled && item.textTranslated != null

        if (parallelEnabled) {
            val primaryText = if (style.parallelTranslationFirst) item.textTranslated else item.text
            val secondaryText = if (style.parallelTranslationFirst) item.text else item.textTranslated

            bindBodyTextView(
                tv = bind.bodyTranslated,
                rawText = primaryText,
                fontSizeSp = style.fontSizeSp,
                indentPx = style.bodyIndentPx,
                style = style,
            )
            bindBodyTextView(
                tv = bind.bodyOriginal,
                rawText = secondaryText,
                fontSizeSp = style.originalFontSizeSp,
                indentPx = style.originalIndentPx,
                style = style,
            )
            if (bind.bodyOriginal.visibility != View.VISIBLE) {
                bind.bodyOriginal.visibility = View.VISIBLE
            }
        } else {
            bindBodyTextView(
                tv = bind.bodyTranslated,
                rawText = item.textToDisplay,
                fontSizeSp = style.fontSizeSp,
                indentPx = style.bodyIndentPx,
                style = style,
            )
            if (bind.bodyOriginal.visibility != View.GONE) {
                bind.bodyOriginal.visibility = View.GONE
            }
        }

        val bg = getItemReadingStateBackground(item)
        if (bind.root.background !== bg) {
            bind.root.background = bg
        }

        when (item.location) {
            ReaderItem.Location.FIRST -> onChapterStartVisible(item.chapterUrl)
            ReaderItem.Location.LAST -> onChapterEndVisible(item.chapterUrl)
            else -> run {}
        }
        return bind.root
    }

    private fun viewImage(item: ReaderItem.Image, convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemImageBinding.bind(it) },
            inflate = {
                ActivityReaderListItemImageBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )

        if (bind.image.heightToWidthRatio != item.image.yrel) {
            bind.image.heightToWidthRatio = item.image.yrel
        }

        val imageModel = appFileResolver.resolvedBookImagePath(
            bookUrl = bookUrl,
            imagePath = item.image.path,
            isCover = false
        )
        val previousModel = bind.image.getTag(R.id.reader_image_model)
        val previousFailed = bind.image.getTag(R.id.reader_image_failed) as? Boolean ?: false

        if (previousModel != imageModel || previousFailed) {
            bind.image.setTag(R.id.reader_image_model, imageModel)
            bind.image.setTag(R.id.reader_image_proxy_tried, false)
            bind.image.setTag(R.id.reader_image_failed, false)

            // ponytail: Referer для прямых URL — чтобы серверы-источники не блокировали загрузку
            val referer = (imageModel as? String)
                ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                ?.let(::refererFor)

            bind.image.load(imageModel) {
                scale(coil3.size.Scale.FIT)
                size(1024)
                if (!referer.isNullOrEmpty()) httpHeaders(NetworkHeaders.Builder().set("Referer", referer).build())
                listener(onError = { _, _ ->
                    Timber.d("viewImage: load error for path=%s", item.image.path)
                    val proxyTried = bind.image.getTag(R.id.reader_image_proxy_tried) as? Boolean ?: false
                    if (!proxyTried && item.image.path.startsWith("http")) {
                        bind.image.setTag(R.id.reader_image_proxy_tried, true)
                        val proxyUrl = "https://images.weserv.nl/?url=${android.net.Uri.encode(item.image.path)}"
                        Timber.d("viewImage: trying proxy url=%s", proxyUrl)
                        bind.image.load(proxyUrl) {
                            scale(coil3.size.Scale.FIT)
                            size(1024)
                            error(R.drawable.ic_baseline_error_outline_24)
                            listener(onError = { _, _ ->
                                bind.image.setTag(R.id.reader_image_failed, true)
                            })
                        }
                    } else {
                        bind.image.setTag(R.id.reader_image_failed, true)
                    }
                })
            }
        }

        when (item.location) {
            ReaderItem.Location.FIRST -> onChapterStartVisible(item.chapterUrl)
            ReaderItem.Location.LAST -> onChapterEndVisible(item.chapterUrl)
            else -> run {}
        }
        return bind.root
    }

    private fun viewBookEnd(convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemSpecialTitleBinding.bind(it) },
            inflate = {
                ActivityReaderListItemSpecialTitleBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        val style = currentStyle()
        bindSimpleStyledText(
            tv = bind.specialTitle,
            rawText = ctx.getString(R.string.reader_no_more_chapters),
            typeface = style.typefaceBold,
            textSelectable = style.textSelectable,
            textColorInt = style.textColorInt,
        )
        return bind.root
    }

    private fun viewBookStart(convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemSpecialTitleBinding.bind(it) },
            inflate = {
                ActivityReaderListItemSpecialTitleBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        val style = currentStyle()
        bindSimpleStyledText(
            tv = bind.specialTitle,
            rawText = ctx.getString(R.string.reader_first_chapter),
            typeface = style.typefaceBold,
            textSelectable = style.textSelectable,
            textColorInt = style.textColorInt,
        )
        return bind.root
    }

    private fun viewProgressbar(convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemProgressBarBinding.bind(it) },
            inflate = {
                ActivityReaderListItemProgressBarBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        return bind.root
    }

    private fun viewTranslating(item: ReaderItem.Translating, convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemTranslatingBinding.bind(it) },
            inflate = {
                ActivityReaderListItemTranslatingBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        bind.text.text = context.getString(R.string.translating_from_lang_a_to_lang_b, item.sourceLang, item.targetLang)
        return bind.root
    }

    private fun viewDivider(convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemDividerBinding.bind(it) },
            inflate = {
                ActivityReaderListItemDividerBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        return bind.root
    }

    private fun viewError(item: ReaderItem.Error, convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemErrorBinding.bind(it) },
            inflate = {
                ActivityReaderListItemErrorBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        val style = currentStyle()
        bindSimpleStyledText(
            tv = bind.error,
            rawText = item.text,
            typeface = null,
            textSelectable = style.textSelectable,
            textColorInt = style.textColorInt,
        )
        bind.reloadButton.setOnClickListener { onRetryChapter(item.chapterIndex) }
        if (item.chapterUrl.isNotBlank() || item.authUrl != null) {
            if (bind.openInBrowserButton.visibility != View.VISIBLE) {
                bind.openInBrowserButton.visibility = View.VISIBLE
            }
            bind.openInBrowserButton.setOnClickListener { onOpenChapterInBrowser(item.authUrl ?: item.chapterUrl) }
        } else {
            if (bind.openInBrowserButton.visibility != View.GONE) {
                bind.openInBrowserButton.visibility = View.GONE
            }
        }
        return bind.root
    }

    private fun viewPadding(convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemPaddingBinding.bind(it) },
            inflate = {
                ActivityReaderListItemPaddingBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        return bind.root
    }

    private fun viewTitle(item: ReaderItem.Title, convertView: View?, parent: ViewGroup): View {
        val bind = convertView.reuseOrBind(
            bindFallback = { ActivityReaderListItemTitleBinding.bind(it) },
            inflate = {
                ActivityReaderListItemTitleBinding.inflate(parent.inflater, parent, false)
                    .also { it.root.tag = it }
            }
        )
        val style = currentStyle()
        bindSimpleStyledText(
            tv = bind.titleTranslated,
            rawText = item.textToDisplay,
            typeface = style.typefaceBold,
            textSelectable = style.textSelectable,
            textColorInt = style.textColorInt,
        )
        val bg = getItemReadingStateBackground(item)
        if (bind.root.background !== bg) {
            bind.root.background = bg
        }
        if (bind.titleOriginal.visibility != View.GONE) {
            bind.titleOriginal.visibility = View.GONE
        }
        return bind.root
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

    private val currentReadingAloudDrawable by lazy {
        AppCompatResources.getDrawable(context, R.drawable.translucent_current_reading_text_background)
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
                        menu.add(0, MENU_ID_SEARCH_WEB, 0, ctx.getString(R.string.search_web))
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
        val manualHighlight = currentManualHighlight()
        if (manualHighlight != null &&
            item is ReaderItem.Position &&
            item.chapterIndex == manualHighlight.chapterIndex &&
            item.chapterItemPosition == manualHighlight.chapterItemPosition
        ) {
            return currentReadingAloudDrawable
        }

        return null
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
        when (val item = getItem(position)) {
            is ReaderItem.GoogleTranslateAttribution -> viewTranslateAttribution(convertView, parent)
            is ReaderItem.TranslateAttribution -> viewTranslateAttributionNew(item, convertView, parent)
            is ReaderItem.Body -> viewBody(item, convertView, parent)
            is ReaderItem.Image -> viewImage(item, convertView, parent)
            is ReaderItem.BookEnd -> viewBookEnd(convertView, parent)
            is ReaderItem.BookStart -> viewBookStart(convertView, parent)
            is ReaderItem.Divider -> viewDivider(convertView, parent)
            is ReaderItem.Error -> viewError(item, convertView, parent)
            is ReaderItem.Padding -> viewPadding(convertView, parent)
            is ReaderItem.Progressbar -> viewProgressbar(convertView, parent)
            is ReaderItem.Translating -> viewTranslating(item, convertView, parent)
            is ReaderItem.Title -> viewTitle(item, convertView, parent)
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
    }
}