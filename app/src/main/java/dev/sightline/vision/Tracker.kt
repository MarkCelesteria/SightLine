package dev.sightline.vision

import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics.*
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.*
import dev.sightline.game.*
import org.opencv.core.*
import org.opencv.objdetect.*
import kotlin.math.hypot

data class Target(val id: Int, val points: FloatArray, val meters: Float?)

@ExperimentalCamera2Interop
fun focalLength(info: CameraInfo): Float? {
    val camera = Camera2CameraInfo.from(info)
    camera.getCameraCharacteristic(LENS_INTRINSIC_CALIBRATION)?.firstOrNull()?.takeIf { it > 0 }?.let { return it }
    val focal = camera.getCameraCharacteristic(LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
    val physical = camera.getCameraCharacteristic(SENSOR_INFO_PHYSICAL_SIZE) ?: return null
    val pixels = camera.getCameraCharacteristic(SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return null
    return (focal * pixels.width / physical.width).takeIf { it.isFinite() && it > 0 }
}

class Tracker(val publish: (List<Target>) -> Unit) : ImageAnalysis.Analyzer {
    @Volatile var cm = 16
    @Volatile var focal: Float? = null
    @Volatile private var view: Matrix? = null
    private val detector = ArucoDetector(Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50))
    private val ids = Mat()
    private val confirmation = Confirmation()
    private var frame = 0
    private var peripheral = emptyMap<Int,Target>()

    override fun getTargetCoordinateSystem() = ImageAnalysis.COORDINATE_SYSTEM_VIEW_REFERENCED
    override fun updateTransform(matrix: Matrix?) { view = matrix?.let { Matrix(it) } }

    override fun analyze(image: ImageProxy) {
        try {
            val screen = view ?: return
            val sensor = Matrix()
            if (!image.imageInfo.sensorToBufferTransformMatrix.invert(sensor)) return
            val plane = image.planes[0]
            val gray = Mat(image.height,image.width,CvType.CV_8UC1,plane.buffer,plane.rowStride.toLong())
            try {
                val full = ++frame % 5 == 0
                val x = if (full) 0 else image.width / 4
                val y = if (full) 0 else image.height / 4
                val crop = gray.submat(y,image.height-y,x,image.width-x)
                val corners = arrayListOf<Mat>()
                val outside = mutableSetOf<Int>()
                val found = mutableMapOf<Int,Target>()
                try {
                    detector.detectMarkers(crop,corners,ids)
                    for ((i,corner) in corners.withIndex()) {
                        val id = ids.get(i,0)[0].toInt()
                        if (id !in 0..15) continue
                        val p = FloatArray(8)
                        corner.get(0,0,p)
                        for (j in 0..7 step 2) { p[j] += x.toFloat(); p[j+1] += y.toFloat() }
                        if (full && p.indices.any { j ->
                            val size = if (j%2 == 0) image.width else image.height
                            p[j] < size*.25f || p[j] > size*.75f
                        }) outside.add(id)
                        sensor.mapPoints(p)
                        var edge = 0f
                        for (j in 0..7 step 2) {
                            val next = (j+2)%8
                            edge += hypot(p[j]-p[next],p[j+1]-p[next+1])/4
                        }
                        if (edge <= 0f) continue
                        screen.mapPoints(p)
                        found[id] = Target(id,p,focal?.let { rangeMeters(it,cm,edge) })
                    }
                } finally {
                    corners.forEach { it.release() }
                    crop.release()
                }
                val confirmed = confirmation.accept(found.keys)
                val active = found.filterKeys { it in confirmed }
                if (full) {
                    val outer = found.filterKeys { it in outside }
                    val previous = peripheral
                    peripheral = outer
                    visibleOuter = outer.filterKeys { it in previous }
                }
                publish((visibleOuter + active).values.toList())
            } finally { gray.release() }
        } finally { image.close() }
    }
    private var visibleOuter = emptyMap<Int,Target>()
    fun release() { ids.release(); detector.clear() }
}

