package com.example.visiondetection

import android.Manifest
import android.content.pm.PackageManager
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.provider.Settings
import android.graphics.*
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.navigation.DestinationCandidate as NavigationDestinationCandidate
import com.example.navigation.LatLng as NavigationLatLng
import com.example.navigation.NavigationController
import com.visionassist.audio.AndroidTtsEngine
import com.visionassist.audio.AudioPriorityManager
import com.visionassist.audio.HapticFallbackController
import com.visionassist.audio.ObstacleAlert
import com.visionassist.audio.ObstacleKey
import com.visionassist.audio.SpatialZone
import com.visionassist.voice.AndroidSttEngine
import com.visionassist.voice.DestinationResolver
import com.visionassist.voice.MicPermissionProvider
import com.visionassist.voice.ResolvedDestination
import com.visionassist.voice.VoiceController
import com.visionassist.voice.VoiceControllerEvent
import com.visionassist.voice.VoiceLocaleConfig
import com.visionassist.voice.VoiceState
import com.visionassist.voice.VoskWakeWordEngine
import com.visionassist.voice.WakeWordListeningMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.example.visiondetection.vision.ObstacleData
import com.example.visiondetection.vision.DepthDistanceEstimator
import com.google.ar.core.*
import com.google.ar.core.exceptions.NotYetAvailableException
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(),
    GLSurfaceView.Renderer {

    companion object {

        init {
            System.loadLibrary("vision_native")
        }

        private const val INPUT_SIZE = 640
        private const val PERMISSION_PREFS = "visionassist_permission_setup"
        private const val KEY_PERMISSION_REQUESTED = "runtime_permissions_requested"

        private val CLASS_NAMES = (
                "person,bicycle,car,motorcycle,airplane," +
                        "bus,train,truck,boat,traffic light," +
                        "fire hydrant,stop sign,parking meter,bench," +
                        "bird,cat,dog,horse,sheep,cow,elephant," +
                        "bear,zebra,giraffe,backpack,umbrella," +
                        "handbag,tie,suitcase,frisbee,skis," +
                        "snowboard,sports ball,kite,baseball bat," +
                        "baseball glove,skateboard,surfboard," +
                        "tennis racket,bottle,wine glass,cup," +
                        "fork,knife,spoon,bowl,banana,apple," +
                        "sandwich,orange,broccoli,carrot,hot dog," +
                        "pizza,donut,cake,chair,couch,potted plant," +
                        "bed,dining table,toilet,tv,laptop,mouse," +
                        "remote,keyboard,cell phone,microwave," +
                        "oven,toaster,sink,refrigerator,book," +
                        "clock,vase,scissors,teddy bear," +
                        "hair drier,toothbrush"
                ).split(",")
    }

    private external fun loadYoloModel(
        assetManager: android.content.res.AssetManager
    ): Boolean

    private external fun detectFrame(
        cameraInput: FloatArray
    ): FloatArray?

    private var session: Session? = null

    private lateinit var glView: GLSurfaceView
    private lateinit var preview: ImageView
    private lateinit var rootContainer: FrameLayout
    private var permissionSetupView: View? = null

    private val runtimePermissions = arrayOf(
        Manifest.permission.CAMERA,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    private var textureId = 0
    private var surfaceWidth = 1
    private var surfaceHeight = 1

    private var installRequested = false
    private var depthSupported = false
    private var isModelLoaded = false

    @Volatile
    private var running = false

    @Volatile
    private var displayRotation = Surface.ROTATION_0

    private var lastTimestamp = 0L

    // Integration callback for Member 4
    var onObstaclesDetected:
            ((List<ObstacleData>) -> Unit)? = null

    // Shared Voice + Audio + Navigation runtime. The camera JNI entry points remain
    // attached to this exact Activity class/package so the existing native library works.
    private lateinit var localeConfig: VoiceLocaleConfig
    private lateinit var ttsEngine: AndroidTtsEngine
    private lateinit var hapticController: HapticFallbackController
    private lateinit var audioPriorityManager: AudioPriorityManager
    private lateinit var wakeWordEngine: VoskWakeWordEngine
    private lateinit var sttEngine: AndroidSttEngine
    private lateinit var voiceController: VoiceController
    private lateinit var navigationController: NavigationController

    private var voiceStartInProgress = false
    private var voiceEngineRunning = false
    private var pendingNavigationDestination: NavigationDestinationCandidate? = null
    private var obstacleAlertJob: Job? = null

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (hasAllRequiredPermissions()) {
            hidePermissionSetupScreen()
            startApplicationRuntime()
        } else {
            showPermissionSetupScreen()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {

        super.onCreate(savedInstanceState)

        rootContainer = FrameLayout(this)

        glView = GLSurfaceView(this).apply {

            setEGLContextClientVersion(2)

            preserveEGLContextOnPause = true

            setRenderer(this@MainActivity)

            renderMode =
                GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }

        preview = ImageView(this).apply {

            scaleType = ImageView.ScaleType.FIT_CENTER

            setBackgroundColor(Color.BLACK)
        }

        rootContainer.addView(
            glView,
            FrameLayout.LayoutParams(-1, -1)
        )

        rootContainer.addView(
            preview,
            FrameLayout.LayoutParams(-1, -1)
        )

        setContentView(rootContainer)

        initializeVoiceAndNavigation()
        installObstacleAlertBridge()

        isModelLoaded = loadYoloModel(assets)

        if (!isModelLoaded) {

            showMessage("YOLO model loading failed")

            return
        }

        Log.i("VisionNative", "YOLO26n loaded")
    }

    override fun onResume() {
        super.onResume()

        // Android is the source of truth for permission state. Granted permissions
        // remain granted across normal app restarts, so no prompt is shown again.
        if (hasAllRequiredPermissions()) {
            hidePermissionSetupScreen()
            startApplicationRuntime()
        } else {
            stopRuntimeForMissingPermissions()
            showPermissionSetupScreen()
        }
    }

    private fun hasAllRequiredPermissions(): Boolean {
        val required = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        return required.all { permission ->
            ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun startApplicationRuntime() {
        if (!hasAllRequiredPermissions()) return
        if (isModelLoaded) startARCore()
        startVoiceEngine()
        startPendingNavigation()
    }

    private fun stopRuntimeForMissingPermissions() {
        running = false
        try {
            session?.pause()
        } catch (error: Exception) {
            Log.w("VisionAssistPermissions", "Could not pause AR session", error)
        }
        if (::glView.isInitialized) glView.onPause()
        if (::voiceController.isInitialized && voiceEngineRunning) {
            lifecycleScope.launch {
                voiceController.stop()
                voiceEngineRunning = false
            }
        }
    }

    private fun showPermissionSetupScreen() {
        if (!::rootContainer.isInitialized || isFinishing) return
        permissionSetupView?.let { rootContainer.removeView(it) }

        val missingPermissions = runtimePermissions.filter { permission ->
            ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED
        }
        val wasRequestedBefore = getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
            .getBoolean(KEY_PERMISSION_REQUESTED, false)
        val permanentlyDenied = wasRequestedBefore && missingPermissions.any { permission ->
            !shouldShowRequestPermissionRationale(permission)
        }

        val scrollView = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.rgb(245, 248, 252))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
        }

        val title = TextView(this).apply {
            text = "Welcome to VisionAssist"
            textSize = 28f
            setTextColor(Color.rgb(20, 39, 66))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            contentDescription = "Welcome to VisionAssist. Initial permission setup."
            isAccessibilityHeading = true
        }
        content.addView(title, matchWrap())

        val subtitle = TextView(this).apply {
            text = "Before you begin, allow access to the camera, microphone, and precise location. These permissions enable obstacle detection, voice commands, and walking navigation."
            textSize = 17f
            setTextColor(Color.rgb(55, 68, 86))
            gravity = Gravity.CENTER
            setLineSpacing(dp(4).toFloat(), 1.0f)
            setPadding(0, dp(16), 0, dp(20))
        }
        content.addView(subtitle, matchWrap())

        addPermissionRow(
            content,
            "Camera",
            "Uses the live camera to recognize obstacles around you.",
            Manifest.permission.CAMERA
        )
        addPermissionRow(
            content,
            "Microphone",
            "Listens for Hey Vision and your spoken commands.",
            Manifest.permission.RECORD_AUDIO
        )
        addPermissionRow(
            content,
            "Precise location",
            "Provides your current position for walking navigation.",
            Manifest.permission.ACCESS_FINE_LOCATION
        )

        val privacyNote = TextView(this).apply {
            text = "Android remembers permissions you allow. You normally will not need to approve them again when reopening the app. You may be asked again if you revoke access, choose ‘Only this time’, or Android resets an unused app’s permissions."
            textSize = 14f
            setTextColor(Color.rgb(76, 88, 105))
            setPadding(0, dp(18), 0, dp(18))
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }
        content.addView(privacyNote, matchWrap())

        val actionButton = Button(this).apply {
            text = if (permanentlyDenied) "Open app settings" else "Grant permissions"
            isAllCaps = false
            textSize = 18f
            minHeight = dp(56)
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(Color.rgb(25, 96, 170))
            contentDescription = if (permanentlyDenied) {
                "Open VisionAssist app settings to enable missing permissions"
            } else {
                "Grant camera, microphone, and precise location permissions"
            }
            setOnClickListener {
                if (permanentlyDenied) {
                    openApplicationSettings()
                } else {
                    getSharedPreferences(PERMISSION_PREFS, MODE_PRIVATE)
                        .edit()
                        .putBoolean(KEY_PERMISSION_REQUESTED, true)
                        .apply()
                    runtimePermissionsLauncher.launch(runtimePermissions)
                }
            }
        }
        content.addView(actionButton, LinearLayout.LayoutParams(-1, dp(58)).apply {
            topMargin = dp(8)
        })

        val statusText = TextView(this).apply {
            text = if (permanentlyDenied) {
                "Some permissions are blocked. Enable them in Android settings, then return to VisionAssist."
            } else {
                "Please allow all three permissions to start VisionAssist."
            }
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(76, 88, 105))
            setPadding(0, dp(14), 0, 0)
        }
        content.addView(statusText, matchWrap())

        scrollView.addView(content)
        permissionSetupView = scrollView
        rootContainer.addView(scrollView, FrameLayout.LayoutParams(-1, -1))
        scrollView.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
    }

    private fun addPermissionRow(
        parent: LinearLayout,
        title: String,
        description: String,
        permission: String
    ) {
        val granted = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.rgb(220, 228, 238))
            }
            contentDescription = "$title permission: ${if (granted) "granted" else "required"}. $description"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val heading = TextView(this).apply {
            text = "$title  •  ${if (granted) "Allowed" else "Required"}"
            textSize = 18f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(if (granted) Color.rgb(24, 120, 75) else Color.rgb(25, 48, 78))
        }
        val detail = TextView(this).apply {
            text = description
            textSize = 15f
            setTextColor(Color.rgb(70, 82, 99))
            setPadding(0, dp(5), 0, 0)
        }
        row.addView(heading, matchWrap())
        row.addView(detail, matchWrap())
        parent.addView(row, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        })
    }

    private fun hidePermissionSetupScreen() {
        permissionSetupView?.let { view ->
            rootContainer.removeView(view)
            permissionSetupView = null
        }
    }

    private fun openApplicationSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        startActivity(intent)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun matchWrap() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    )

    private fun startARCore() {

        if (running) return

        try {

            if (session == null) {

                val availability =
                    ArCoreApk.getInstance()
                        .checkAvailability(this)

                if (availability.isUnsupported) {

                    showMessage("ARCore not supported")

                    return
                }

                when (
                    ArCoreApk.getInstance()
                        .requestInstall(
                            this,
                            !installRequested
                        )
                ) {

                    ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {

                        installRequested = true

                        return
                    }

                    ArCoreApk.InstallStatus.INSTALLED -> {
                        // Continue
                    }
                }

                session = Session(this)

                val arSession = session ?: return

                val config = Config(arSession)

                depthSupported =
                    arSession.isDepthModeSupported(
                        Config.DepthMode.AUTOMATIC
                    )

                if (depthSupported) {

                    config.depthMode =
                        Config.DepthMode.AUTOMATIC

                } else {

                    config.depthMode =
                        Config.DepthMode.DISABLED

                    showMessage(
                        "Depth not supported on this device"
                    )
                }

                config.focusMode =
                    Config.FocusMode.AUTO

                arSession.configure(config)

                Log.i(
                    "VisionNative",
                    "Depth supported: $depthSupported"
                )
            }

            displayRotation =
                windowManager.defaultDisplay.rotation

            session?.resume()

            lastTimestamp = 0L

            running = true

            glView.onResume()

        } catch (e: Exception) {

            running = false

            Log.e(
                "VisionNative",
                "ARCore initialization failed",
                e
            )

            showMessage("ARCore unavailable")
        }
    }

    override fun onSurfaceCreated(
        gl: GL10?,
        config: EGLConfig?
    ) {

        val textures = IntArray(1)

        GLES20.glGenTextures(
            1,
            textures,
            0
        )

        textureId = textures[0]

        GLES20.glBindTexture(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            textureId
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )

        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
    }

    override fun onSurfaceChanged(
        gl: GL10?,
        width: Int,
        height: Int
    ) {

        surfaceWidth = width
        surfaceHeight = height

        GLES20.glViewport(
            0, 0, width, height
        )
    }

    override fun onDrawFrame(gl: GL10?) {

        GLES20.glClear(
            GLES20.GL_COLOR_BUFFER_BIT
        )

        if (!running || textureId == 0) return

        val arSession = session ?: return

        try {

            arSession.setCameraTextureName(
                textureId
            )

            arSession.setDisplayGeometry(
                displayRotation,
                surfaceWidth,
                surfaceHeight
            )

            val frame = arSession.update()

            if (frame.timestamp == 0L ||
                frame.timestamp == lastTimestamp
            ) return

            lastTimestamp = frame.timestamp

            frame.acquireCameraImage().use { image ->

                val bitmap = imageToBitmap(image)

                val rotation =
                    getImageRotation(frame)

                val rotatedBitmap =
                    rotateBitmap(bitmap, rotation)

                val depthImage =
                    if (
                        depthSupported &&
                        frame.camera.trackingState ==
                        TrackingState.TRACKING
                    ) {

                        try {

                            frame.acquireDepthImage16Bits()

                        } catch (
                            e: NotYetAvailableException
                        ) {
                            null
                        }

                    } else {
                        null
                    }

                try {

                    analyzeFrame(
                        frame,
                        rotatedBitmap,
                        depthImage,
                        image.width,
                        image.height,
                        rotation
                    )

                } finally {

                    depthImage?.close()
                }
            }

        } catch (e: NotYetAvailableException) {

            // Wait for the next frame

        } catch (e: Exception) {

            Log.e(
                "VisionNative",
                "Frame processing failed",
                e
            )

            runOnUiThread {
                preview.setImageDrawable(null)
                onObstaclesDetected?.invoke(emptyList())
            }
        }
    }

    private fun getImageRotation(
        frame: Frame
    ): Int {

        val input = ByteBuffer
            .allocateDirect(16)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        val output = ByteBuffer
            .allocateDirect(16)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        input.put(
            floatArrayOf(
                0.25f, 0.5f,
                0.75f, 0.5f
            )
        )

        input.rewind()

        frame.transformCoordinates2d(
            Coordinates2d.IMAGE_NORMALIZED,
            input,
            Coordinates2d.VIEW_NORMALIZED,
            output
        )

        val dx = output.get(2) - output.get(0)
        val dy = output.get(3) - output.get(1)

        return if (abs(dx) >= abs(dy)) {

            if (dx >= 0f) 0 else 180

        } else {

            if (dy >= 0f) 90 else 270
        }
    }

    private fun rotateBitmap(
        bitmap: Bitmap,
        rotation: Int
    ): Bitmap {

        if (rotation == 0) return bitmap

        val matrix = Matrix().apply {

            postRotate(rotation.toFloat())
        }

        return Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true
        )
    }

    private fun originalBox(
        box: RectF,
        rotation: Int
    ): RectF {

        return when (rotation) {

            90 -> RectF(
                box.top,
                1f - box.right,
                box.bottom,
                1f - box.left
            )

            180 -> RectF(
                1f - box.right,
                1f - box.bottom,
                1f - box.left,
                1f - box.top
            )

            270 -> RectF(
                1f - box.bottom,
                box.left,
                1f - box.top,
                box.right
            )

            else -> RectF(box)
        }
    }

    private fun analyzeFrame(
        frame: Frame,
        bitmap: Bitmap,
        depthImage: Image?,
        originalWidth: Int,
        originalHeight: Int,
        rotation: Int
    ) {

        val scale = minOf(
            INPUT_SIZE.toFloat() / bitmap.width,
            INPUT_SIZE.toFloat() / bitmap.height
        )

        val newWidth =
            (bitmap.width * scale).roundToInt()

        val newHeight =
            (bitmap.height * scale).roundToInt()

        val paddingX =
            (INPUT_SIZE - newWidth) / 2f

        val paddingY =
            (INPUT_SIZE - newHeight) / 2f

        val resizedBitmap =
            Bitmap.createScaledBitmap(
                bitmap,
                newWidth,
                newHeight,
                true
            )

        val inputBitmap = Bitmap.createBitmap(
            INPUT_SIZE,
            INPUT_SIZE,
            Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(inputBitmap)

        canvas.drawColor(
            Color.rgb(114, 114, 114)
        )

        canvas.drawBitmap(
            resizedBitmap,
            paddingX,
            paddingY,
            Paint(Paint.FILTER_BITMAP_FLAG)
        )

        val pixelCount =
            INPUT_SIZE * INPUT_SIZE

        val pixels = IntArray(pixelCount)

        inputBitmap.getPixels(
            pixels,
            0,
            INPUT_SIZE,
            0,
            0,
            INPUT_SIZE,
            INPUT_SIZE
        )

        val cameraInput =
            FloatArray(pixelCount * 3)

        for (i in pixels.indices) {

            cameraInput[i] =
                Color.red(pixels[i]) / 255f

            cameraInput[i + pixelCount] =
                Color.green(pixels[i]) / 255f

            cameraInput[i + pixelCount * 2] =
                Color.blue(pixels[i]) / 255f
        }

        val startTime =
            SystemClock.elapsedRealtime()

        val results = detectFrame(cameraInput)

        val inferenceTime =
            SystemClock.elapsedRealtime() -
                    startTime

        Log.i(
            "VisionNative",
            "Inference time: $inferenceTime ms"
        )

        if (results == null) {

            Log.e(
                "VisionNative",
                "Detection failed"
            )

            runOnUiThread {

                preview.setImageBitmap(bitmap)

                onObstaclesDetected?.invoke(emptyList())
            }

            return
        }

        val obstacles =
            mutableListOf<ObstacleData>()

        for (i in results.indices step 6) {

            if (i + 5 >= results.size) break

            val classId = results[i].toInt()

            val confidence = results[i + 1]

            if (!confidence.isFinite() ||
                confidence < 0.60f
            ) continue

            val x1 =
                ((results[i + 2] - paddingX) /
                        newWidth).coerceIn(0f, 1f)

            val y1 =
                ((results[i + 3] - paddingY) /
                        newHeight).coerceIn(0f, 1f)

            val x2 =
                ((results[i + 4] - paddingX) /
                        newWidth).coerceIn(0f, 1f)

            val y2 =
                ((results[i + 5] - paddingY) /
                        newHeight).coerceIn(0f, 1f)

            if (!listOf(x1, y1, x2, y2)
                    .all { it.isFinite() }
            ) continue

            if (x2 <= x1 || y2 <= y1) continue

            val centerX = (x1 + x2) / 2f

            val zone = when {

                centerX < 0.25f -> "LEFT"

                centerX > 0.75f -> "RIGHT"

                else -> "CENTER"
            }

            val box = RectF(x1, y1, x2, y2)

            val areaRatio =
                box.width() * box.height()

            val proximity =
                if (depthImage != null) {

                    DepthDistanceEstimator.estimate(
                        frame,
                        depthImage,
                        originalBox(box, rotation),
                        originalWidth,
                        originalHeight
                    )

                } else {

                    null
                }

            obstacles.add(
                ObstacleData(
                    objectClass =
                        CLASS_NAMES.getOrElse(classId) {
                            "unknown"
                        },

                    confidence = confidence,

                    zone = zone,

                    proximity = proximity,

                    areaRatio = areaRatio,

                    box = box
                )
            )
        }

        val sortedObstacles =
            obstacles.sortedWith(
                compareByDescending<ObstacleData> {
                    it.zone == "CENTER"
                }.thenBy {
                    it.proximity ?: Float.MAX_VALUE
                }.thenByDescending {
                    it.confidence
                }
            )

        publishObstacles(sortedObstacles)

        val displayedBitmap =
            drawDetections(
                bitmap,
                sortedObstacles
            )

        runOnUiThread {

            preview.setImageBitmap(
                displayedBitmap
            )
        }
    }

    private fun publishObstacles(
        obstacles: List<ObstacleData>
    ) {

        val jsonArray = JSONArray()

        for (obstacle in obstacles) {

            val json = JSONObject().apply {

                put(
                    "objectClass",
                    obstacle.objectClass
                )

                put(
                    "confidence",
                    obstacle.confidence.toDouble()
                )

                put(
                    "zone",
                    obstacle.zone
                )

                put(
                    "proximity",
                    obstacle.proximity?.toDouble()
                        ?: JSONObject.NULL
                )
            }

            jsonArray.put(json)
        }

        Log.i(
            "VisionNative",
            "Obstacles: $jsonArray"
        )

        runOnUiThread {

            onObstaclesDetected?.invoke(
                obstacles
            )
        }
    }

    private fun drawDetections(
        bitmap: Bitmap,
        obstacles: List<ObstacleData>
    ): Bitmap {

        val result = bitmap.copy(
            Bitmap.Config.ARGB_8888,
            true
        )

        val canvas = Canvas(result)

        val centerPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {

                color = Color.GREEN

                style = Paint.Style.STROKE

                strokeWidth = 5f
            }

        val boxPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {

                color = Color.RED

                style = Paint.Style.STROKE

                strokeWidth = 5f
            }

        val textPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {

                color = Color.GREEN

                textSize = 30f

                isFakeBoldText = true
            }

        canvas.drawRect(
            result.width * 0.25f,
            4f,
            result.width * 0.75f,
            result.height - 4f,
            centerPaint
        )

        canvas.drawText(
            "CENTER",
            result.width * 0.25f + 10f,
            35f,
            textPaint
        )

        for (obstacle in obstacles) {

            if (obstacle.zone != "CENTER")
                continue

            val rect = RectF(

                obstacle.box.left * result.width,

                obstacle.box.top * result.height,

                obstacle.box.right * result.width,

                obstacle.box.bottom * result.height
            )

            canvas.drawRect(
                rect,
                boxPaint
            )

            val confidence =
                (obstacle.confidence * 100)
                    .roundToInt()

            val distance =
                obstacle.proximity?.let {

                    String.format(
                        Locale.US,
                        "%.2f m",
                        it
                    )

                } ?: "Unknown"

            canvas.drawText(
                "${obstacle.objectClass} $confidence%",
                rect.left,
                maxOf(rect.top - 40f, 35f),
                textPaint
            )

            canvas.drawText(
                "${obstacle.zone} - $distance",
                rect.left,
                maxOf(rect.top - 8f, 67f),
                textPaint
            )
        }

        return result
    }

    private fun imageToBitmap(
        image: Image
    ): Bitmap {

        val width = image.width

        val height = image.height

        val nv21 = ByteArray(
            width * height * 3 / 2
        )

        val yPlane = image.planes[0]

        val uPlane = image.planes[1]

        val vPlane = image.planes[2]

        val yBuffer = yPlane.buffer

        val uBuffer = uPlane.buffer

        val vBuffer = vPlane.buffer

        var index = 0

        for (row in 0 until height) {

            for (col in 0 until width) {

                nv21[index++] = yBuffer.get(
                    row * yPlane.rowStride +
                            col * yPlane.pixelStride
                )
            }
        }

        for (row in 0 until height / 2) {

            for (col in 0 until width / 2) {

                nv21[index++] = vBuffer.get(
                    row * vPlane.rowStride +
                            col * vPlane.pixelStride
                )

                nv21[index++] = uBuffer.get(
                    row * uPlane.rowStride +
                            col * uPlane.pixelStride
                )
            }
        }

        // Fixed ImageFormat.NV21 conflict
        val yuvImage = android.graphics.YuvImage(
            nv21,
            android.graphics.ImageFormat.NV21,
            width,
            height,
            null
        )

        val stream = ByteArrayOutputStream()

        yuvImage.compressToJpeg(
            Rect(0, 0, width, height),
            95,
            stream
        )

        val bytes = stream.toByteArray()

        return BitmapFactory.decodeByteArray(
            bytes,
            0,
            bytes.size
        ) ?: error("Camera image conversion failed")
    }

    private fun showMessage(
        message: String
    ) {

        Toast.makeText(
            this,
            message,
            Toast.LENGTH_LONG
        ).show()
    }

    override fun onPause() {

        running = false

        glView.onPause()

        session?.pause()

        super.onPause()
    }

    override fun onDestroy() {
        obstacleAlertJob?.cancel()
        if (::navigationController.isInitialized) navigationController.release()
        if (::audioPriorityManager.isInitialized) audioPriorityManager.stopAll()
        if (::voiceController.isInitialized) voiceController.release()

        session?.close()
        session = null

        super.onDestroy()
    }

    /** Builds the single runtime graph: Voice -> Navigation and Vision -> Audio priority. */
    private fun initializeVoiceAndNavigation() {
        localeConfig = VoiceLocaleConfig.fromResources(this, Locale.US)
        ttsEngine = AndroidTtsEngine(this)
        hapticController = HapticFallbackController(this)
        audioPriorityManager = AudioPriorityManager(
            ttsEngine = ttsEngine,
            hapticFallbackController = hapticController
        )
        wakeWordEngine = VoskWakeWordEngine(this, localeConfig)
        sttEngine = AndroidSttEngine(this)

        navigationController = NavigationController(
            context = this,
            onSpeak = { message, isUrgent ->
                lifecycleScope.launch {
                    speakNavigationCue(message, isUrgent)
                }
            },
            onStateChanged = { isNavigating, status ->
                Log.i("VisionAssistNavigation", "isNavigating=$isNavigating; $status")
            }
        )

        val micPermissionProvider = MicPermissionProvider {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        }

        voiceController = VoiceController(
            wakeWordEngine = wakeWordEngine,
            sttEngine = sttEngine,
            ttsEngine = ttsEngine,
            audioPriorityManager = audioPriorityManager,
            intentClassifier = com.visionassist.voice.IntentClassifier(localeConfig),
            localeConfig = localeConfig,
            micPermissionProvider = micPermissionProvider,
            destinationResolver = DestinationResolver { query ->
                val candidate = navigationController.resolveDestination(query)
                candidate?.let {
                    ResolvedDestination(
                        displayName = it.name,
                        latitude = it.point.lat,
                        longitude = it.point.lng
                    )
                }
            }
        )

        lifecycleScope.launch {
            voiceController.events.collect { event ->
                when (event) {
                    is VoiceControllerEvent.DestinationConfirmed -> handleConfirmedDestination(event.destination)
                    is VoiceControllerEvent.NavigationStopped -> navigationController.stopNavigation(silent = true)
                    VoiceControllerEvent.RepeatRequested -> navigationController.repeatLastInstruction()
                    VoiceControllerEvent.RetryRequested -> navigationController.retryNavigation()
                    is VoiceControllerEvent.Error -> Log.e("VisionAssistVoice", event.reason)
                    else -> Unit
                }
            }
        }
    }

    private fun startVoiceEngine() {
        if (voiceStartInProgress || voiceEngineRunning || !::voiceController.isInitialized) return
        voiceStartInProgress = true
        lifecycleScope.launch {
            try {
                voiceEngineRunning = voiceController.start(lifecycleScope)
            } catch (error: Exception) {
                Log.e("VisionAssistVoice", "Voice engine failed to start", error)
                voiceEngineRunning = false
            } finally {
                voiceStartInProgress = false
            }
        }
    }

    private fun handleConfirmedDestination(destination: ResolvedDestination) {
        val latitude = destination.latitude
        val longitude = destination.longitude
        if (latitude == null || longitude == null) {
            lifecycleScope.launch {
                speakExternalPrompt("I could not resolve that destination. Please try again.")
            }
            return
        }

        pendingNavigationDestination = NavigationDestinationCandidate(
            name = destination.displayName,
            point = NavigationLatLng(latitude, longitude)
        )

        if (hasAllRequiredPermissions()) {
            startPendingNavigation()
        } else {
            showPermissionSetupScreen()
        }
    }

    private fun startPendingNavigation() {
        val destination = pendingNavigationDestination ?: return
        pendingNavigationDestination = null
        navigationController.startNavigation(destination)
    }

    private fun installObstacleAlertBridge() {
        onObstaclesDetected = obstacleCallback@{ detections ->
            if (!::audioPriorityManager.isInitialized) return@obstacleCallback

            val visibleKeys = detections.mapNotNull { obstacle ->
                val zone = obstacle.toSpatialZone() ?: return@mapNotNull null
                ObstacleKey(obstacle.objectClass, zone)
            }.toSet()
            audioPriorityManager.onObstacleFrameObserved(visibleKeys)

            if (!navigationController.isNavigating || detections.isEmpty()) return@obstacleCallback
            if (obstacleAlertJob?.isActive == true) return@obstacleCallback

            // Keep every YOLO class eligible for an alert. Speak unique class/zone pairs
            // sequentially in safety-priority order instead of selecting only one detection
            // from the frame (which could otherwise hide other classes behind a persistent object).
            val prioritizedDetections = detections
                .filter { it.toSpatialZone() != null }
                .sortedWith(
                    compareBy<ObstacleData> { if (it.zone.equals("CENTER", true)) 0 else 1 }
                        .thenBy { it.proximity ?: Float.MAX_VALUE }
                        .thenByDescending { it.confidence }
                )
                .distinctBy { obstacle ->
                    ObstacleKey(
                        obstacle.objectClass,
                        obstacle.toSpatialZone()!!
                    ).normalized()
                }

            if (prioritizedDetections.isEmpty()) return@obstacleCallback

            obstacleAlertJob = lifecycleScope.launch {
                for (obstacle in prioritizedDetections) {
                    if (!navigationController.isNavigating) break
                    val zone = obstacle.toSpatialZone() ?: continue
                    val spokenText = "${obstacle.objectClass} ahead ${zone.name.lowercase(Locale.US)}"
                    speakObstacleAlert(
                        ObstacleAlert(
                            obstacleClass = obstacle.objectClass,
                            zone = zone,
                            spokenText = spokenText
                        )
                    )
                }
            }
        }
    }

    private fun ObstacleData.toSpatialZone(): SpatialZone? = when (zone.uppercase(Locale.US)) {
        "LEFT" -> SpatialZone.LEFT
        "CENTER" -> SpatialZone.CENTER
        "RIGHT" -> SpatialZone.RIGHT
        else -> null
    }

    private suspend fun speakNavigationCue(message: String, isUrgent: Boolean) {
        // During the voice state machine's STT/confirmation turns, its own prompts own the mic.
        if (voiceController.state.value !is VoiceState.ActiveNavigation) return
        dispatchExternalAudio(cancelActiveStt = false) {
            audioPriorityManager.speakNormal(message, triggerHapticOnFailure = isUrgent)
        }
        if (message.contains("arrived", ignoreCase = true)) {
            voiceController.onNavigationCompleted()
        }
    }

    private suspend fun speakObstacleAlert(alert: ObstacleAlert) {
        dispatchExternalAudio(cancelActiveStt = true) {
            audioPriorityManager.speakObstacleAlert(alert)
        }
    }

    private suspend fun speakExternalPrompt(message: String) {
        dispatchExternalAudio(cancelActiveStt = false) {
            audioPriorityManager.speakSystemPrompt(message)
        }
    }

    /**
     * Coordinates externally-triggered audio with the voice microphone pipeline. Obstacle
     * announcements may cancel a current STT attempt; the state machine then applies its
     * existing bounded retry behavior. Transient voice-dialog states keep ownership of mic resume.
     */
    private suspend fun dispatchExternalAudio(
        cancelActiveStt: Boolean,
        dispatch: suspend () -> Unit
    ) {
        val wasWakeWordListening = wakeWordEngine.isListening.value
        if (wasWakeWordListening) wakeWordEngine.pauseListening()
        if (cancelActiveStt) sttEngine.cancel()

        try {
            dispatch()
        } finally {
            val stateAfterSpeech = voiceController.state.value
            val resumeMode = when (stateAfterSpeech) {
                is VoiceState.ActiveNavigation -> WakeWordListeningMode.ACTIVE_SESSION
                is VoiceState.ListeningForWakeWord -> WakeWordListeningMode.WAKE_WORD
                else -> null
            }
            if (wasWakeWordListening && resumeMode != null && !wakeWordEngine.isListening.value && !isFinishing && !isDestroyed) {
                delay(150L)
                wakeWordEngine.startListening(resumeMode)
            }
        }
    }
}