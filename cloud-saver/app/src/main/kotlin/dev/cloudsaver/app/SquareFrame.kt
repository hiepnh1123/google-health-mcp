package dev.cloudsaver.app

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/** As high as it is wide, for the photo grid. */
class SquareFrame(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    override fun onMeasure(width: Int, height: Int) =
        super.onMeasure(width, MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(width), MeasureSpec.EXACTLY))
}
