package app.rawframe.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import app.rawframe.pipeline.ColorScience
import app.rawframe.pipeline.DevelopParams
import app.rawframe.pipeline.ExifData
import app.rawframe.pipeline.RawDeveloper
import app.rawframe.pipeline.ShadingMap
import java.io.OutputStream
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A frame copied off the sensor, ready to be developed on any thread. */
class Shot(
    private val pixels: ShortArray,
    private val width: Int,
    private val height: Int,
    private val params: DevelopParams,
    private val exif: ExifData,
    val name: String,
) {
    fun saveJpeg(context: Context): Uri = PhotoSaver.write(context, "$name.jpg", "image/jpeg") {
        RawDeveloper(pixels, width, height, params).writeJpeg(it, exif)
    }
}

object PhotoSaver {
    fun newName(): String = "RF_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    fun saveDng(
        context: Context, name: String, image: Image, result: TotalCaptureResult, lens: Lens, orientation: Int,
    ): Uri = write(context, "$name.dng", "image/x-adobe-dng") { out ->
        DngCreator(lens.characteristics, result).use {
            it.setOrientation(orientation)
            it.writeImage(out, image)
        }
    }

    /** Copy the RAW buffer and gather the calibration needed to develop it. */
    fun read(
        name: String, image: Image, result: TotalCaptureResult, lens: Lens, orientation: Int, fixShading: Boolean,
    ): Shot {
        val c = lens.characteristics
        // Drop any masked border pixels. Offsets stay even so the colour mosaic keeps its phase.
        val array: Rect? = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)
        val crop = if (array != null && image.width > array.width() && image.height >= array.height()) {
            val left = array.left and 1.inv()
            val top = array.top and 1.inv()
            Rect(left, top, left + (array.width() and 1.inv()), top + (array.height() and 1.inv()))
        } else {
            Rect(0, 0, image.width, image.height)
        }
        val width = crop.width()
        val height = crop.height()

        val plane = image.planes[0]
        val buffer = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        val pixels = ShortArray(width * height)
        for (y in 0 until height) {
            buffer.position((crop.top + y) * plane.rowStride + crop.left * 2)
            buffer.asShortBuffer().get(pixels, y * width, width)
        }

        val exif = ExifData(
            make = Build.MANUFACTURER,
            model = Build.MODEL,
            orientation = orientation,
            dateTime = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()),
            exposureNanos = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
            iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            aperture = result.get(CaptureResult.LENS_APERTURE) ?: 0f,
            focalLength = lens.focalLength,
        )
        return Shot(pixels, width, height, params(result, lens, fixShading), exif, name)
    }

    private fun params(result: TotalCaptureResult, lens: Lens, fixShading: Boolean): DevelopParams {
        val c = lens.characteristics
        val pattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)!!
        val black = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
            ?: FloatArray(4) { pattern.getOffsetForIndex(it % 2, it / 2).toFloat() }
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)!!

        val point = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val neutral = when {
            point != null -> FloatArray(3) { point[it].toFloat() }
            gains != null -> floatArrayOf(1f / gains.red, 1f / gains.greenEven, 1f / gains.blue)
            else -> floatArrayOf(1f, 1f, 1f)
        }
        val wb = FloatArray(3) { 1f / neutral[it].coerceAtLeast(0.01f) }

        val shading = if (fixShading && c.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) != true) {
            result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
                val values = FloatArray(map.gainFactorCount)
                map.copyGainFactors(values, 0)
                ShadingMap(map.columnCount, map.rowCount, values)
            }
        } else {
            null
        }

        return DevelopParams(
            cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)!!,
            black = black,
            white = white.toFloat(),
            wb = wb,
            matrix = colourMatrix(result, c, neutral),
            shading = shading,
        )
    }

    /** The maker's factory colour calibration, the same data a DNG editor uses. */
    private fun colourMatrix(result: TotalCaptureResult, c: CameraCharacteristics, neutral: FloatArray): FloatArray {
        fun matrix(t: android.hardware.camera2.params.ColorSpaceTransform) =
            FloatArray(9) { t.getElement(it % 3, it / 3).toFloat() }

        fun calibration(
            illuminant: Int?,
            colour: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>,
            forward: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>,
            unit: CameraCharacteristics.Key<android.hardware.camera2.params.ColorSpaceTransform>,
        ): ColorScience.Calibration? {
            val cm = c.get(colour) ?: return null
            val fm = c.get(forward) ?: return null
            val kelvin = when (illuminant) {
                3, 17 -> 2856f
                24 -> 3200f
                2, 14 -> 4200f
                23 -> 5003f
                1, 4, 9, 18, 20 -> 5500f
                22 -> 7504f
                else -> 6504f
            }
            val cc = c.get(unit)
            return if (cc == null) ColorScience.Calibration(kelvin, matrix(cm), matrix(fm))
            else ColorScience.Calibration(kelvin, matrix(cm), matrix(fm), matrix(cc))
        }

        val first = calibration(
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1),
            CameraCharacteristics.SENSOR_COLOR_TRANSFORM1,
            CameraCharacteristics.SENSOR_FORWARD_MATRIX1,
            CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1,
        )
        val second = calibration(
            c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt(),
            CameraCharacteristics.SENSOR_COLOR_TRANSFORM2,
            CameraCharacteristics.SENSOR_FORWARD_MATRIX2,
            CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2,
        )
        if (first != null) return ColorScience.cameraTo709(neutral, first, second)

        // No forward matrix: fall back to the ISP's own sensor-to-sRGB matrix.
        val isp = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        return if (isp != null) matrix(isp) else floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    }

    fun write(context: Context, fileName: String, mime: String, body: (OutputStream) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/RawFrame")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("could not create $fileName")
        try {
            resolver.openOutputStream(uri)!!.use(body)
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    }
}
