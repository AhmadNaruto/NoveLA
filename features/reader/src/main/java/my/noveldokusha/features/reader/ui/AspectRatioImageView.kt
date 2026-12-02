package my.noveldokusha.features.reader.ui

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView

/**
 * Lightweight ImageView that enforces a vertical height-to-width ratio
 * without wrapping in ConstraintLayout.
 */
internal class AspectRatioImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var heightToWidthRatio: Float = DEFAULT_RATIO
        set(value) {
            val safe = value.takeIf { it.isFinite() && it >= MIN_RATIO } ?: DEFAULT_RATIO
            if (field != safe) {
                field = safe
                requestLayout()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        val desiredHeight = (width * heightToWidthRatio).toInt().coerceAtLeast(0)
        super.onMeasure(
            widthMeasureSpec,
            MeasureSpec.makeMeasureSpec(desiredHeight, MeasureSpec.EXACTLY)
        )
    }

    private companion object {
        const val DEFAULT_RATIO = 1.45f
        const val MIN_RATIO = 0.01f
    }
}
