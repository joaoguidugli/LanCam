package br.pontecam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout

/** Mantém a prévia em 16:9, como o vídeo enviado, com barras pretas no que sobrar da tela. */
class StageLayout(context: Context) : FrameLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        var width = MeasureSpec.getSize(widthMeasureSpec)
        var height = MeasureSpec.getSize(heightMeasureSpec)
        if (width * 9 > height * 16) width = height * 16 / 9 else height = width * 9 / 16
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
    }
}

/**
 * Grade e marca de foco, desenhadas só na tela do celular (nunca no vídeo).
 * Toques são devolvidos em frações da imagem, de 0 a 1.
 */
@SuppressLint("ViewConstructor")
class FramingOverlay(
    context: Context,
    private val onTap: (x: Float, y: Float) -> Unit,
    private val onLongPress: () -> Unit,
) : View(context) {

    private val line = Paint().apply {
        color = 0x80FFFFFF.toInt()
        strokeWidth = Ui.dp(context, 1).toFloat()
    }
    private val mark = Paint().apply {
        color = Ui.WARNING
        style = Paint.Style.STROKE
        strokeWidth = Ui.dp(context, 2).toFloat()
        isAntiAlias = true
    }

    var grid = false
        set(value) {
            field = value
            invalidate()
        }

    /** Ponto de foco travado, ou null no automático. */
    var focus: Pair<Float, Float>? = null
        set(value) {
            field = value
            invalidate()
        }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            onTap(e.x / width, e.y / height)
            return true
        }

        override fun onLongPress(e: MotionEvent) = onLongPress()
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = gestures.onTouchEvent(event)

    override fun onDraw(canvas: Canvas) {
        if (grid) {
            for (third in 1..2) {
                val x = width * third / 3f
                val y = height * third / 3f
                canvas.drawLine(x, 0f, x, height.toFloat(), line)
                canvas.drawLine(0f, y, width.toFloat(), y, line)
            }
        }
        focus?.let { (x, y) ->
            val half = Ui.dp(context, 28).toFloat()
            canvas.drawRect(x * width - half, y * height - half, x * width + half, y * height + half, mark)
        }
    }
}
