package com.canakkale.next.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface

/**
 * MapLibre GPU sprite atlasına eklenmek üzere temiz ve keskin daire içi hat kodlu
 * otobüs ikonları üretir. Altında plaka/etiket yazısı yoktur; sadece daire içinde hat kodu bulunur.
 */
class MarkerFactory(context: Context) {

    private val density = context.resources.displayMetrics.density

    private fun dp(v: Float): Float = v * density

    /**
     * Renkli daire + beyaz kenarlık + daire içinde otomatik kontrastlı hat kodu (ör. "960", "Ç1", "ÇT3", "11K-E").
     */
    fun createRouteCircleBitmap(lineCode: String, colorInt: Int, highlighted: Boolean): Bitmap {
        val circleRadius = dp(if (highlighted) 16.5f else 14.5f)
        val haloRadius = dp(22f)
        val size = ((if (highlighted) haloRadius else circleRadius) * 2f + dp(6f)).toInt()

        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        // Aranan veya takip edilen araç için belirgin mavi halka
        if (highlighted) {
            val haloFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(60, 37, 99, 235)
                style = Paint.Style.FILL
            }
            val haloStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#2563EB")
                style = Paint.Style.STROKE
                strokeWidth = dp(2.2f)
            }
            canvas.drawCircle(cx, cy, haloRadius, haloFill)
            canvas.drawCircle(cx, cy, haloRadius, haloStroke)
        }

        // Hafif gölge
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 15, 23, 42)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy + dp(1.4f), circleRadius + dp(0.6f), shadowPaint)

        // Ana hat rengi dairesi + beyaz çerçeve
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colorInt
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dp(2.2f)
        }
        canvas.drawCircle(cx, cy, circleRadius, fillPaint)
        canvas.drawCircle(cx, cy, circleRadius, borderPaint)

        // Parlak renklerde (sarı / açık yeşil) koyu yazı, koyu renklerde beyaz yazı
        val r = Color.red(colorInt)
        val g = Color.green(colorInt)
        val b = Color.blue(colorInt)
        val luminance = (0.299 * r + 0.587 * g + 0.114 * b)
        val textColor = if (luminance > 175) Color.parseColor("#0F172A") else Color.WHITE

        val label = lineCode.trim()
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            textSize = dp(
                when {
                    label.length <= 2 -> 11.5f
                    label.length == 3 -> 10.2f
                    label.length == 4 -> 8.8f
                    else -> 7.6f
                }
            )
        }

        // Dairenin içine taşmayacak şekilde hassas genişlik ayarı
        val maxTextWidth = circleRadius * 1.68f
        while (textPaint.measureText(label) > maxTextWidth && textPaint.textSize > dp(6.2f)) {
            textPaint.textSize -= dp(0.4f)
        }

        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, cx, baseline, textPaint)

        return bmp
    }

    /**
     * Otobüs dairesinin kenarında bearing yönüne göre GPU'da dönen temiz yön oku.
     */
    fun createDirectionArrowBitmap(): Bitmap {
        val size = dp(46f).toInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        val arrowTipY = cy - dp(21.5f)
        val arrowBaseY = cy - dp(14.5f)
        val halfW = dp(5f)

        val path = Path().apply {
            moveTo(cx, arrowTipY)
            lineTo(cx - halfW, arrowBaseY)
            lineTo(cx + halfW, arrowBaseY)
            close()
        }

        val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeJoin = Paint.Join.ROUND
        }
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A")
            style = Paint.Style.FILL
        }

        canvas.drawPath(path, outline)
        canvas.drawPath(path, fill)
        return bmp
    }
}
