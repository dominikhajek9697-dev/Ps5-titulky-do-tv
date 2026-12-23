package com.prekladactv

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var subtitleView: TextView
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lastText = ""
    private var isProcessing = false
    private var screenWidth = 1280
    private var screenHeight = 720
    private var screenDensity = 160

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        setupOverlay()

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: return START_NOT_STICKY
        val data = intent.getParcelableExtra<Intent>("DATA") ?: return START_NOT_STICKY

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = pm.getMediaProjection(resultCode, data)
        startScreenCapture()

        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "prekladac_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Prekladac TV", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("Překladač titulků běží")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .build()
        startForeground(1, notification)
    }

    private fun setupOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        subtitleView = TextView(this).apply {
            text = "Překladač aktivní..."
            textSize = 24f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC000000"))
            setPadding(30, 15, 30, 15)
            gravity = Gravity.CENTER
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 40
        }

        windowManager.addView(subtitleView, params)
    }

    private fun startScreenCapture() {
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "SubtitleCapture",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )

        val captureRunnable = object : Runnable {
            override fun run() {
                captureAndTranslate()
                mainHandler.postDelayed(this, 700)
            }
        }
        mainHandler.post(captureRunnable)
    }

    private fun captureAndTranslate() {
        if (isProcessing) return
        val image = imageReader?.acquireLatestImage() ?: return
        isProcessing = true

        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            val fullBitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride, screenHeight, Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)
            image.close()

            // Ořízne jen spodní 25 % obrazovky, kde bývají titulky
            val cropY = (screenHeight * 0.75).toInt()
            val cropH = screenHeight - cropY
            val cropped = Bitmap.createBitmap(fullBitmap, 0, cropY, screenWidth, cropH)
            fullBitmap.recycle()

            val inputImage = InputImage.fromBitmap(cropped, 0)
            recognizer.process(inputImage)
                .addOnSuccessListener { visionText ->
                    val detected = visionText.text.replace("\n", " ").trim()
                    if (detected.length > 2 && detected != lastText) {
                        lastText = detected
                        translateText(detected)
                    } else {
                        isProcessing = false
                    }
                    cropped.recycle()
                }
                .addOnFailureListener {
                    cropped.recycle()
                    isProcessing = false
                }
        } catch (e: Exception) {
            image.close()
            isProcessing = false
        }
    }

    private fun translateText(text: String) {
        scope.launch {
            try {
                val encoded = URLEncoder.encode(text, "UTF-8")
                val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=cs&dt=t&q=$encoded")
                val conn = url.openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                val response = conn.inputStream.bufferedReader().readText()
                val jsonArray = JSONArray(response).getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until jsonArray.length()) {
                    sb.append(jsonArray.getJSONArray(i).getString(0))
                }
                val translated = sb.toString()
                withContext(Dispatchers.Main) {
                    subtitleView.text = translated
                }
            } catch (_: Exception) {
            } finally {
                isProcessing = false
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        virtualDisplay?.release()
        mediaProjection?.stop()
        if (::subtitleView.isInitialized) {
            windowManager.removeView(subtitleView)
        }
    }
}
