package com.example.webvideocaster

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ScreenMirrorService : Service() {

    companion object {
        const val ACTION_START = "com.example.webvideocaster.ACTION_START_MIRROR"
        const val ACTION_STOP = "com.example.webvideocaster.ACTION_STOP_MIRROR"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val PORT = 8080

        private const val CHANNEL_ID = "screen_mirror_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_DIMENSION = 1280
        private const val JPEG_QUALITY = 70
        private const val MIN_FRAME_INTERVAL_MS = 50L

        @Volatile
        var isMirroring: Boolean = false
            private set
    }

    private val isRunning = AtomicBoolean(false)
    private val latestFrame = AtomicReference<ByteArray?>(null)
    private val frameVersion = AtomicLong(0L)
    private val frameLock = Object()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var clientExecutor: ExecutorService? = null

    private var reusableBitmap: Bitmap? = null
    private var lastEncodeTimeMs: Long = 0L

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopMirroring()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopMirroring()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopMirroring()
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundWithNotification()
        stopMirroring()
        startMirroring(resultCode, resultData)

        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Canli Ekran Yansitma",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "TV tarayicisina canli ekran yayini servisi"
            }
            manager.createNotificationChannel(channel)
        }

        val stopIntent = Intent(this, ScreenMirrorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle("Ekran Yansitma Aktif")
            .setContentText("Port $PORT uzerinden canli yayin yapiliyor")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Durdur",
                    stopPendingIntent
                ).build()
            )
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startMirroring(resultCode: Int, resultData: Intent) {
        isRunning.set(true)
        isMirroring = true

        startHttpServer()
        startScreenCapture(resultCode, resultData)
    }

    private fun startScreenCapture(resultCode: Int, resultData: Intent) {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            stopMirroring()
            stopSelf()
            return
        }
        mediaProjection = projection

        val thread = HandlerThread("ScreenCaptureThread").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        projection.registerCallback(projectionCallback, handler)

        val (screenWidth, screenHeight, densityDpi) = getScreenDimensions()
        val scale = minOf(
            1f,
            MAX_DIMENSION.toFloat() / maxOf(screenWidth, screenHeight).toFloat()
        )
        val captureWidth = ((screenWidth * scale).toInt() / 2) * 2
        val captureHeight = ((screenHeight * scale).toInt() / 2) * 2
        val safeWidth = maxOf(2, captureWidth)
        val safeHeight = maxOf(2, captureHeight)

        val reader = ImageReader.newInstance(safeWidth, safeHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        val jpegBuffer = ByteArrayOutputStream()

        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val now = System.currentTimeMillis()
                if (now - lastEncodeTimeMs < MIN_FRAME_INTERVAL_MS) {
                    return@setOnImageAvailableListener
                }
                lastEncodeTimeMs = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * safeWidth
                val paddedWidth = safeWidth + rowPadding / pixelStride

                var rawBitmap = reusableBitmap
                if (rawBitmap == null || rawBitmap.width != paddedWidth || rawBitmap.height != safeHeight) {
                    rawBitmap?.recycle()
                    rawBitmap = Bitmap.createBitmap(paddedWidth, safeHeight, Bitmap.Config.ARGB_8888)
                    reusableBitmap = rawBitmap
                }
                rawBitmap.copyPixelsFromBuffer(buffer)

                val frameBitmap = if (paddedWidth != safeWidth) {
                    Bitmap.createBitmap(rawBitmap, 0, 0, safeWidth, safeHeight)
                } else {
                    rawBitmap
                }

                jpegBuffer.reset()
                frameBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpegBuffer)
                if (frameBitmap !== rawBitmap) {
                    frameBitmap.recycle()
                }

                latestFrame.set(jpegBuffer.toByteArray())
                frameVersion.incrementAndGet()
                synchronized(frameLock) {
                    frameLock.notifyAll()
                }
            } catch (_: Exception) {
                // Kare yakalama sirasinda olusan gecici hatalari yoksay
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "WebVideoCasterMirror",
            safeWidth,
            safeHeight,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun getScreenDimensions(): Triple<Int, Int, Int> {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), resources.configuration.densityDpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    private fun startHttpServer() {
        val executor = Executors.newCachedThreadPool()
        clientExecutor = executor

        val thread = Thread({
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                serverSocket = server

                while (isRunning.get() && !server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    executor.execute { handleClient(client) }
                }
            } catch (_: Exception) {
                // Sunucu kapatilirken olusan soket hatasi
            }
        }, "MjpegHttpServerThread")

        acceptThread = thread
        thread.start()
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            try {
                client.soTimeout = 5000
                val reader = BufferedReader(
                    InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8)
                )
                val requestLine = reader.readLine() ?: return

                var headerLine = reader.readLine()
                while (!headerLine.isNullOrEmpty()) {
                    headerLine = reader.readLine()
                }

                val path = requestLine.split(" ").getOrNull(1)?.substringBefore("?") ?: "/"
                val output = client.getOutputStream()

                when (path) {
                    "/", "/index.html" -> sendHtmlPage(output)
                    "/stream" -> {
                        client.soTimeout = 0
                        sendMjpegStream(output)
                    }
                    else -> sendNotFound(output)
                }
            } catch (_: Exception) {
                // Istemci baglantisi kapandi
            }
        }
    }

    private fun sendHtmlPage(output: OutputStream) {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0">
            <title>Ekran Yansitma</title>
            <style>
            html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
            </style>
            </head>
            <body>
            <img src="/stream" style="width:100%;height:100%;object-fit:contain">
            </body>
            </html>
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${html.size}\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        output.write(headers)
        output.write(html)
        output.flush()
    }

    private fun sendMjpegStream(output: OutputStream) {
        val headers = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)

        output.write(headers)
        output.flush()

        var lastSentVersion = -1L

        while (isRunning.get()) {
            val currentVersion = frameVersion.get()
            if (currentVersion == lastSentVersion || latestFrame.get() == null) {
                synchronized(frameLock) {
                    if (isRunning.get() && frameVersion.get() == lastSentVersion) {
                        try {
                            frameLock.wait(1000L)
                        } catch (_: InterruptedException) {
                            return
                        }
                    }
                }
            }

            if (!isRunning.get()) break

            val frame = latestFrame.get() ?: continue
            lastSentVersion = frameVersion.get()

            val partHeader = (
                "--frame\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: ${frame.size}\r\n\r\n"
                ).toByteArray(StandardCharsets.UTF_8)

            output.write(partHeader)
            output.write(frame)
            output.write("\r\n".toByteArray(StandardCharsets.UTF_8))
            output.flush()
        }
    }

    private fun sendNotFound(output: OutputStream) {
        val response = (
            "HTTP/1.1 404 Not Found\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.UTF_8)
        output.write(response)
        output.flush()
    }

    private fun stopMirroring() {
        isRunning.set(false)
        isMirroring = false

        synchronized(frameLock) {
            frameLock.notifyAll()
        }

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null

        acceptThread?.interrupt()
        acceptThread = null

        clientExecutor?.shutdownNow()
        clientExecutor = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            mediaProjection?.unregisterCallback(projectionCallback)
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        reusableBitmap?.recycle()
        reusableBitmap = null
        latestFrame.set(null)
    }

    override fun onDestroy() {
        stopMirroring()
        super.onDestroy()
    }
}
