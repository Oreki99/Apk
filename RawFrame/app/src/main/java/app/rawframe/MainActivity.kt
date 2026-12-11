package app.rawframe

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.Gravity
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.rawframe.camera.CameraEngine
import app.rawframe.camera.Lens
import app.rawframe.camera.PhotoSaver
import app.rawframe.camera.Readout
import app.rawframe.camera.Settings
import app.rawframe.pipeline.Meter
import app.rawframe.ui.AspectFrame
import app.rawframe.ui.Dial
import app.rawframe.ui.Overlay
import app.rawframe.ui.ShutterButton
import app.rawframe.ui.Theme
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraEngine.Listener, SurfaceHolder.Callback, SensorEventListener {
    private enum class Format(val label: String) { BOTH("RAW+JPG"), RAW("RAW"), JPEG("JPG") }
    private enum class Param(val label: String) { EV("EV"), ISO("ISO"), SHUTTER("S"), FOCUS("MF"), WB("WB") }

    private lateinit var engine: CameraEngine
    private var lenses: List<Lens> = emptyList()
    private var lensIndex = 0
    private var settings = Settings()
    private var format = Format.BOTH
    private var fixShading = false
    private var param: Param? = null
    private var surfaceReady = false
    private var timerSeconds = 0
    private val gravity = FloatArray(3)
    private val tick = Runnable { countDown() }
    private var resumed = false

    @Volatile private var deviceRotation = 0
    private var capturing = false
    private var developing = 0
    private val developer = Executors.newSingleThreadExecutor()
    private var lastPhoto: Uri? = null

    private lateinit var surface: SurfaceView
    private lateinit var frame: AspectFrame
    private lateinit var overlay: Overlay
    private lateinit var readout: TextView
    private lateinit var status: TextView
    private lateinit var dial: Dial
    private lateinit var shutter: ShutterButton
    private lateinit var thumbnail: ImageView
    private lateinit var lensButton: TextView
    private lateinit var formatButton: TextView
    private val paramButtons = mutableMapOf<Param, TextView>()
    private lateinit var rotationListener: OrientationEventListener

    private val lens get() = lenses.getOrNull(lensIndex)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = CameraEngine(this, this)
        lenses = try { Lens.list(this) } catch (e: Exception) { emptyList() }
        lensIndex = lenses.indexOfFirst { it.id == "0" }.coerceAtLeast(0)
        format = Format.values()[getPreferences(MODE_PRIVATE).getInt("format", 0)]
        fixShading = getPreferences(MODE_PRIVATE).getBoolean("shading", false)
        setContentView(buildUi())

        rotationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                // Only switch once clearly past the 45 degree line.
                val delta = abs((degrees - deviceRotation + 540) % 360 - 180)
                if (delta > 55) deviceRotation = ((degrees + 45) / 90 * 90) % 360
            }
        }

        if (lenses.isEmpty()) {
            status.text = "No back camera on this phone offers RAW to apps"
            shutter.isEnabled = false
        } else if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    // region UI

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun text(value: String, size: Float = 13f, colour: Int = Theme.WHITE) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(colour)
        typeface = Theme.MONO
        letterSpacing = 0.08f
        gravity = Gravity.CENTER
    }

    private fun button(value: String, onClick: (TextView) -> Unit) = text(value).apply {
        minWidth = dp(48f).toInt()
        minHeight = dp(44f).toInt()
        setPadding(dp(8f).toInt(), 0, dp(8f).toInt(), 0)
        setOnClickListener { onClick(this) }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Theme.BLACK)
            setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                v.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                WindowInsets.CONSUMED
            }
        }

        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        formatButton = button(format.label) {
            format = Format.values()[(format.ordinal + 1) % Format.values().size]
            it.text = format.label
            getPreferences(MODE_PRIVATE).edit().putInt("format", format.ordinal).apply()
        }
        status = text("", 11f, Theme.GREY)
        val timer = button("TIMER") {
            cancelTimer()
            timerSeconds = when (timerSeconds) { 0 -> 2; 2 -> 10; else -> 0 }
            it.text = if (timerSeconds == 0) "TIMER" else "${timerSeconds}s"
            it.setTextColor(if (timerSeconds == 0) Theme.GREY else Theme.ACCENT)
        }
        timer.setTextColor(Theme.GREY)
        val shading = button("LENS") {
            fixShading = !fixShading
            it.setTextColor(if (fixShading) Theme.ACCENT else Theme.GREY)
            toast(if (fixShading) "Vignette correction on (JPG only)" else "Lens left as is")
            getPreferences(MODE_PRIVATE).edit().putBoolean("shading", fixShading).apply()
        }
        shading.setTextColor(if (fixShading) Theme.ACCENT else Theme.GREY)
        val grid = button("GRID") {
            overlay.grid = !overlay.grid
            it.setTextColor(if (overlay.grid) Theme.ACCENT else Theme.GREY)
        }
        grid.setTextColor(Theme.GREY)
        top.addView(formatButton)
        top.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        top.addView(timer)
        top.addView(shading)
        top.addView(grid)
        root.addView(top, MATCH_PARENT, dp(52f).toInt())

        frame = AspectFrame(this)
        surface = SurfaceView(this)
        surface.holder.addCallback(this)
        overlay = Overlay(this).apply { onTap = { x, y -> engine.focusAt(x, y) } }
        frame.addView(surface, MATCH_PARENT, MATCH_PARENT)
        frame.addView(overlay, MATCH_PARENT, MATCH_PARENT)
        val finder = FrameLayout(this)
        finder.addView(frame, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
        root.addView(finder, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        readout = text("", 13f)
        root.addView(readout, MATCH_PARENT, dp(32f).toInt())

        val params = LinearLayout(this).apply { gravity = Gravity.CENTER }
        for (p in Param.values()) {
            val b = button(p.label) { select(if (param == p) null else p) }
            b.setTextColor(Theme.GREY)
            paramButtons[p] = b
            b.minWidth = 0
            b.setPadding(0, 0, 0, 0)
            params.addView(b, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
        val auto = button("AUTO") {
            settings = Settings()
            engine.reset()
            select(null)
        }
        auto.minWidth = 0
        auto.setPadding(0, 0, 0, 0)
        params.addView(auto, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        root.addView(params, MATCH_PARENT, dp(44f).toInt())

        dial = Dial(this)
        dial.visibility = View.INVISIBLE
        root.addView(dial, MATCH_PARENT, dp(54f).toInt())

        val bottom = FrameLayout(this)
        thumbnail = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "Last photo"
            clipToOutline = true
            background = GradientDrawable().apply {
                cornerRadius = dp(8f)
                setColor(0xFF141414.toInt())
            }
            setOnClickListener { openLast() }
        }
        shutter = ShutterButton(this).apply { setOnClickListener { takePhoto() } }
        lensButton = button("") { nextLens() }.apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(1f).toInt(), Theme.GREY)
            }
            setPadding(0, 0, 0, 0)
            letterSpacing = 0f
        }
        val side = dp(52f).toInt()
        bottom.addView(thumbnail, FrameLayout.LayoutParams(side, side, Gravity.CENTER_VERTICAL or Gravity.START).apply {
            marginStart = dp(32f).toInt()
        })
        bottom.addView(shutter, FrameLayout.LayoutParams(dp(76f).toInt(), dp(76f).toInt(), Gravity.CENTER))
        bottom.addView(lensButton, FrameLayout.LayoutParams(side, side, Gravity.CENTER_VERTICAL or Gravity.END).apply {
            marginEnd = dp(32f).toInt()
        })
        root.addView(bottom, MATCH_PARENT, dp(104f).toInt())
        showLens()
        return root
    }

    private fun showLens() {
        val l = lens ?: return
        lensButton.text = if (l.equivalentFocal > 0) "${l.equivalentFocal}mm" else "CAM ${l.id}"
    }

    private fun select(next: Param?) {
        val l = lens ?: return
        param = next
        for ((p, b) in paramButtons) b.setTextColor(if (p == next) Theme.ACCENT else Theme.GREY)
        dial.visibility = View.INVISIBLE
        if (next == null) return
        when (next) {
            Param.EV -> {
                val range = l.evRange
                if (range == null || l.evStep == 0f) return toast("This camera has no exposure compensation")
                if (settings.iso != null && settings.shutterNanos != null) return toast("EV has no effect in M")
                val values = (range.lower..range.upper).toList()
                setDial(values.map { "%+.1f EV".format(it * l.evStep) }, values.indexOf(settings.evSteps)) {
                    settings.copy(evSteps = values[it])
                }
            }
            Param.ISO -> {
                if (!l.manualExposure) return toast("This camera has no manual exposure")
                val range = l.isoRange!!
                val stops = listOf(25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000,
                    1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)
                    .filter { it in range.lower..range.upper }
                val values: List<Int?> = listOf(null) + stops
                val current = settings.iso
                val index = if (current == null) 0 else values.indexOf(current)
                setDial(values.map { if (it == null) "AUTO" else "ISO $it" }, index) {
                    settings.copy(iso = values[it])
                }
            }
            Param.SHUTTER -> {
                if (!l.manualExposure) return toast("This camera has no manual exposure")
                val range = l.exposureRange!!
                val stops = listOf(8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4, 2, 1)
                    .map { 1_000_000_000L / it }
                    .plus(listOf(2_000_000_000L, 4_000_000_000L, 8_000_000_000L))
                    .filter { it in range.lower..range.upper }
                val values: List<Long?> = listOf(null) + stops
                val current = settings.shutterNanos
                val index = if (current == null) 0 else values.indexOf(current)
                setDial(values.map { if (it == null) "AUTO" else shutterLabel(it) }, index) {
                    settings.copy(shutterNanos = values[it])
                }
            }
            Param.FOCUS -> {
                if (l.minFocusDiopters == 0f) return toast("This lens has fixed focus")
                val steps = 30
                val values: List<Float?> = listOf(null) + (0..steps).map { l.minFocusDiopters * it / steps }
                val labels = values.map {
                    when {
                        it == null -> "AF"
                        it == 0f -> "∞"
                        else -> "%.2f m".format(1f / it)
                    }
                }
                val current = settings.focusDiopters
                val index = if (current == null) 0 else values.indexOf(current)
                setDial(labels, index) { settings.copy(focusDiopters = values[it]) }
            }
            Param.WB -> {
                val presets = listOf(
                    CameraMetadata.CONTROL_AWB_MODE_AUTO to "AUTO WB",
                    CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "DAYLIGHT",
                    CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "CLOUDY",
                    CameraMetadata.CONTROL_AWB_MODE_SHADE to "SHADE",
                    CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "TUNGSTEN",
                    CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "FLUORESCENT",
                ).filter { l.whiteBalanceModes.contains(it.first) }
                if (presets.isEmpty()) return toast("This camera has no white balance presets")
                val index = presets.indexOfFirst { it.first == settings.whiteBalance }
                setDial(presets.map { it.second }, index) { settings.copy(whiteBalance = presets[it].first) }
            }
        }
    }

    private fun setDial(labels: List<String>, index: Int, change: (Int) -> Settings) {
        dial.onSelect = {
            settings = change(it)
            engine.update(settings)
        }
        dial.show(labels, index)
        dial.visibility = View.VISIBLE
    }

    private fun shutterLabel(nanos: Long): String =
        if (nanos >= 300_000_000L) "%.1fs".format(nanos / 1e9).replace(".0s", "s")
        else "1/${(1e9 / nanos).roundToInt()}"

    // endregion

    // region camera lifecycle

    private fun start() {
        val l = lens ?: return
        if (!resumed || !surfaceReady) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        engine.open(l, surface.holder.surface, settings)
    }

    private fun applySize(size: Size) {
        // The buffer is landscape; the activity is portrait.
        frame.ratio = size.height.toFloat() / size.width
        surface.holder.setFixedSize(size.width, size.height)
    }

    private fun nextLens() {
        if (lenses.size < 2) return toast("Only one RAW camera is exposed on this phone")
        if (capturing) return
        cancelTimer()
        engine.close()
        lensIndex = (lensIndex + 1) % lenses.size
        settings = Settings()
        select(null)
        showLens()
        val size = lens!!.previewSize
        val frameSize = surface.holder.surfaceFrame
        applySize(size)
        // If the size is unchanged there will be no surfaceChanged callback.
        if (frameSize.width() == size.width && frameSize.height() == size.height) start()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        lens?.let { applySize(it.previewSize) }
    }

    override fun surfaceChanged(holder: SurfaceHolder, f: Int, width: Int, height: Int) {
        val size = lens?.previewSize ?: return
        if (width == size.width && height == size.height) {
            surfaceReady = true
            start()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        engine.close()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        rotationListener.enable()
        val sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        start()
    }

    override fun onPause() {
        resumed = false
        rotationListener.disable()
        (getSystemService(SENSOR_SERVICE) as SensorManager).unregisterListener(this)
        cancelTimer()
        engine.close()
        capturing = false
        updateBusy()
        super.onPause()
    }

    override fun onDestroy() {
        engine.release()
        developer.shutdown() // queued photos still finish
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) start()
        else status.text = "Camera permission is needed"
    }

    override fun onSensorChanged(event: SensorEvent) {
        for (i in 0..2) gravity[i] += (event.values[i] - gravity[i]) * 0.2f
        val (x, y, z) = Triple(gravity[0], gravity[1], gravity[2])
        // Lying nearly flat there is no horizon to measure.
        overlay.tilt = if (abs(z) > 8.5f) {
            null
        } else {
            val roll = Math.toDegrees(atan2(x, y).toDouble()).toFloat()
            roll - (roll / 90f).roundToInt() * 90f
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    // endregion

    // region capture

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
            if (event.repeatCount == 0) takePhoto()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    /** Starts the self-timer if one is set; pressing again cancels it. */
    private fun takePhoto() {
        if (!shutter.isEnabled || lens == null) return
        if (overlay.countdown > 0) return cancelTimer()
        if (timerSeconds == 0) return release()
        overlay.countdown = timerSeconds
        overlay.postDelayed(tick, 1000)
    }

    private fun countDown() {
        overlay.countdown -= 1
        if (overlay.countdown > 0) overlay.postDelayed(tick, 1000) else release()
    }

    private fun cancelTimer() {
        overlay.removeCallbacks(tick)
        overlay.countdown = 0
    }

    private fun release() {
        if (!shutter.isEnabled) return
        capturing = true
        updateBusy()
        // Blink, as a mirrorless viewfinder does.
        overlay.setBackgroundColor(Theme.BLACK)
        overlay.postDelayed({ overlay.setBackgroundColor(0) }, 70)
        engine.capture {
            runOnUiThread {
                capturing = false
                updateBusy()
            }
        }
    }

    private fun updateBusy() {
        // At most two frames waiting to be developed, to keep memory bounded.
        shutter.isEnabled = lenses.isNotEmpty() && !capturing && developing < 2
        shutter.invalidate()
        // Leave "permission needed" and "no RAW camera" messages in place.
        if (developing > 0) status.text = "SAVING" else if (status.text.toString() == "SAVING") status.text = ""
    }

    override fun onRaw(image: Image, result: TotalCaptureResult, lens: Lens) {
        val degrees = (lens.sensorOrientation + deviceRotation) % 360
        val exifOrientation = when (degrees) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }
        val wanted = format
        val name = PhotoSaver.newName()
        try {
            val dng = if (wanted != Format.JPEG) {
                PhotoSaver.saveDng(this, name, image, result, lens, exifOrientation)
            } else {
                null
            }
            if (wanted == Format.RAW) {
                runOnUiThread { finished(dng!!, captureDone = true) }
                return
            }
            val shot = PhotoSaver.read(name, image, result, lens, exifOrientation, fixShading)
            runOnUiThread {
                capturing = false
                developing++
                updateBusy()
                developer.execute {
                    try {
                        val uri = shot.saveJpeg(applicationContext)
                        runOnUiThread {
                            developing--
                            finished(uri, captureDone = false)
                        }
                    } catch (e: Throwable) {
                        runOnUiThread {
                            developing--
                            updateBusy()
                            toast("JPG failed: ${e.message}")
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            onError("Save failed: ${e.message}")
            runOnUiThread {
                capturing = false
                updateBusy()
            }
        }
    }

    private fun finished(uri: Uri, captureDone: Boolean) {
        if (captureDone) capturing = false
        updateBusy()
        lastPhoto = uri
        try {
            thumbnail.setImageBitmap(contentResolver.loadThumbnail(uri, Size(192, 192), null))
        } catch (e: Exception) {
            thumbnail.setImageDrawable(null) // some phones cannot thumbnail DNG
        }
    }

    private fun openLast() {
        val uri = lastPhoto ?: return
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, contentResolver.getType(uri))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (e: Exception) {
            toast("No app can open this file")
        }
    }

    override fun onReadout(readout: Readout) = runOnUiThread {
        val f = if (readout.aperture > 0) "   f/%.1f".format(readout.aperture) else ""
        val off = readout.meterStops?.let { "   %+.1f".format(it) } ?: ""
        this.readout.text = "${readout.mode}   ${shutterLabel(readout.shutterNanos)}$f   ISO ${readout.iso}$off"
    }

    override fun onMeter(meter: Meter) = runOnUiThread { overlay.show(meter) }

    override fun onError(message: String) = runOnUiThread { toast(message) }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // endregion
}
