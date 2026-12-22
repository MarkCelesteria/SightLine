package dev.sightline

import android.os.SystemClock
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import dev.sightline.game.*
import dev.sightline.vision.PlayerFrame

@Composable
fun ModePicker(current: ScanMode, dismiss: () -> Unit, select: (ScanMode) -> Unit) {
    Dialog(onDismissRequest = dismiss) {
        Column(Modifier.background(ink,RoundedCornerShape(18.dp)).verticalScroll(rememberScrollState())
            .padding(16.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Label("Recognition mode",20,lime)
            for (mode in listOf(ScanMode.COMPETITIVE,ScanMode.STANDARD,ScanMode.CASUAL,ScanMode.MARKERS)) {
                Column(Modifier.fillMaxWidth().background(if (mode == current) lime else Color(0xff253134),
                    RoundedCornerShape(12.dp)).clickable { select(mode) }.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Label(mode.title,16,if (mode == current) ink else Color.White)
                    Label(when (mode) {
                        ScanMode.COMPETITIVE -> "Headband + optional matching wristbands"
                        ScanMode.STANDARD -> "Headband only"
                        ScanMode.CASUAL -> "Experimental outfit scan. Four views per player."
                        ScanMode.MARKERS -> "Printed markers, distance and PDF"
                    },12,if (mode == current) ink else Color(0xffc2d2d5))
                }
            }
            Label("One color per player",13)
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.SpaceEvenly) {
                for (band in Band.entries)
                    Box(Modifier.size(21.dp).background(Color(band.rgb or 0xff000000.toInt()),RoundedCornerShape(5.dp)))
            }
            Label("Red, orange, yellow, green, cyan, blue, purple or pink",11)
            Action("Close") { dismiss() }
        }
    }
}

@Composable
fun ScanPanel(mode: ScanMode, frame: PlayerFrame, gallery: Gallery, change: (Gallery) -> Unit) {
    Column(Modifier.background(ink.copy(alpha=.91f),RoundedCornerShape(12.dp)).padding(10.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        if (frame.error) {
            Label("Pose engine unavailable. Try Markers.",12)
            return@Column
        }
        if (mode == ScanMode.CASUAL) {
            Label("Local outfits  ${gallery.players.size}/8  /  cleared on restart",11,lime)
            if (gallery.players.size < 8) {
                val step = "P${gallery.players.size+1} / ${gallery.nextView}"
                if (frame.outfit == null) Label("$step - Show one person, head to knees",11)
                else Action("Save $step",true) {
                    if (SystemClock.elapsedRealtime()-frame.completed < 500) change(gallery.add(frame.outfit))
                }
            }
            if (gallery.players.isNotEmpty() || gallery.pending.isNotEmpty())
                Action(if (gallery.pending.isEmpty()) "Clear outfits" else "Cancel scan") {
                    change(if (gallery.pending.isEmpty()) Gallery() else gallery.copy(pending=emptyList()))
                }
        } else {
            Label(if (mode == ScanMode.COMPETITIVE) "Head + matching wrists" else "Headband only",13,lime)
            if (frame.people.isEmpty()) Label("Keep the upper body in view",11)
        }
        if (frame.completed == 0L) Label(frame.status,11)
        else {
            val locked = frame.people.count { it.confirmed }
            Label("$locked ID  /  %.1f fps  /  %d ms  /  %.2f ms match".format(
                frame.fps,frame.elapsedMs,frame.sampleUs/1000f),11)
        }
    }
}

@Composable
fun PlayerOverlay(mode: ScanMode, frame: PlayerFrame) {
    val paint = remember { android.graphics.Paint(1).apply {
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        textAlign = android.graphics.Paint.Align.CENTER
    } }
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(lime,3.dp.toPx())
        paint.textSize = 13.sp.toPx()
        val canvas = drawContext.canvas.nativeCanvas
        for (observation in frame.people) {
            val person = observation.candidate
            for (sample in person.samples) {
                val center = Offset(sample.center.x,sample.center.y)
                val radius = maxOf(7.dp.toPx(),sample.radius)
                drawCircle(Color.Black,radius,center,style=Stroke(4.dp.toPx()))
                drawCircle(Color(sample.color.rgb or 0xff000000.toInt()),radius,center,style=Stroke(2.dp.toPx()))
            }
            val id = person.id
            val label = if (observation.confirmed && id != null) {
                val name = if (mode == ScanMode.CASUAL) "P${id+1}" else Band.entries[id].name
                "$name / ${observation.status}"
            } else observation.status
            val half = paint.measureText(label)/2 + 8.dp.toPx()
            if (person.center.x !in 0f..size.width || person.center.y !in 0f..size.height) continue
            val x = person.center.x.coerceIn(half,maxOf(half,size.width-half))
            val y = (person.center.y + 22.dp.toPx()).coerceAtMost(size.height-10.dp.toPx())
            paint.color = 0xdd101618.toInt()
            canvas.drawRoundRect(x-half,y-paint.textSize-5f,x+half,y+12f,10f,10f,paint)
            paint.color = if (observation.confirmed) 0xffcaff54.toInt() else android.graphics.Color.WHITE
            canvas.drawText(label,x,y,paint)
        }
    }
}
