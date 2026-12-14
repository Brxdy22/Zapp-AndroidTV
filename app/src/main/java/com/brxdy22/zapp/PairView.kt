package com.brxdy22.zapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** Pairing screen: big code on the left, QR on the right. Pure display. */
class PairView(ctx: Context) : LinearLayout(ctx) {
    private val title = text(34f, Color.WHITE, bold = true)
    private val code = text(110f, Color.parseColor("#FFB300"), bold = true)
    private val help = text(24f, Color.parseColor("#B0B8C4"))
    private val status = text(22f, Color.parseColor("#7FB3FF"))
    private val qr = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.parseColor("#111418"))
        val left = LinearLayout(ctx).apply {
            orientation = VERTICAL; gravity = Gravity.CENTER_VERTICAL
            addView(title); addView(code); addView(help); addView(status)
        }
        addView(left, LayoutParams(0, -2, 1f).apply { setMargins(96, 0, 48, 0) })
        addView(qr, LayoutParams(420, 420).apply { setMargins(0, 0, 96, 0) })
        title.text = "Pair this TV"
        help.text = "Scan the QR with your phone,\nor open Zapp > Settings > Devices\nand enter this code.\n\nHold Back for server settings."
        status.text = "Starting..."
    }

    private fun text(sp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = sp; setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, 12, 0, 12)
    }

    fun show(codeText: String, approveUrl: String) {
        code.text = codeText.chunked(3).joinToString(" ")
        qr.setImageDrawable(android.graphics.drawable.BitmapDrawable(resources, qrBitmap(approveUrl)).apply { setFilterBitmap(false) })
        setStatus("Waiting for approval...")
    }

    fun setStatus(s: String) { status.text = s }
    fun clearCode() { code.text = "- - -"; qr.setImageDrawable(null) }

    private fun qrBitmap(data: String): Bitmap {
        val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2))
        val w = m.width; val h = m.height
        val px = IntArray(w * h) { if (m[it % w, it / w]) Color.BLACK else Color.WHITE }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}
