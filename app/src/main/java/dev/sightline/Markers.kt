package dev.sightline

import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.content.Intent
import androidx.core.content.FileProvider
import org.opencv.core.Mat
import org.opencv.objdetect.Objdetect
import java.io.File

fun markerPack(context: Context, cm: Int): Intent {
    val paper = if (cm == 16) "A4" else "A3"
    val width = if (cm == 16) 595 else 842
    val height = if (cm == 16) 842 else 1191
    val file = File(context.cacheDir, "markers/SightLine-$paper.pdf")
    file.parentFile!!.mkdirs()
    val dictionary = Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50)
    val cell = cm * 72f / 2.54f / 6
    val paint = Paint().apply { textAlign = Paint.Align.CENTER; textSize = 16f }
    val doc = PdfDocument()
    try {
        val bits = Mat()
        try {
            for (id in 0..15) {
                val page = doc.startPage(PdfDocument.PageInfo.Builder(width,height,id+1).create())
                Objdetect.generateImageMarker(dictionary,id,6,bits)
                with(page.canvas) {
                    translate(width/2f,height/2f)
                    drawText("SIGHTLINE    /    PLAYER $id",0f,-3*cell-46,paint)
                    drawText("$paper   /   Print at 100%   /   Black square $cm cm",0f,3*cell+60,paint)
                    for (y in 0..5) for (x in 0..5) {
                        if (bits.get(y,x)[0] == 0.0)
                            drawRect((x-3)*cell,(y-3)*cell,(x-2)*cell,(y-2)*cell,paint)
                    }
                }
                doc.finishPage(page)
            }
            file.outputStream().use { doc.writeTo(it) }
        } finally { bits.release() }
    } finally { doc.close() }
    return Intent(Intent.ACTION_SEND).apply {
        type = "application/pdf"
        putExtra(Intent.EXTRA_STREAM,FileProvider.getUriForFile(context,"dev.sightline.files",file))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

