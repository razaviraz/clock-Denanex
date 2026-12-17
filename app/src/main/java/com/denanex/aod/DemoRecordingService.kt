package com.denanex.aod

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.view.WindowManager
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Records a silent MP4 after Android grants screen-capture consent. */
@Suppress("DEPRECATION")
class DemoRecordingService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var recorder: MediaRecorder? = null
    private var output: Uri? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var recording = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            finishRecording(save = true)
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY

        val consent = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_CONSENT, Intent::class.java)
        } else {
            intent?.getParcelableExtra<Intent>(EXTRA_CONSENT)
        }
        if (Build.VERSION.SDK_INT < 29 || consent == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            startRecording(consent)
            active = true
        } catch (_: Exception) {
            finishRecording(save = false)
            message("ضبط دمو شروع نشد")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ضبط دمو", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, DemoRecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("ضبط دموی ساعت دِنا نِکس")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "توقف و ذخیره", stop).build())
            .build()
    }

    private fun startRecording(consent: Intent) {
        val windowManager = getSystemService(WindowManager::class.java)
        val metrics = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(metrics)
        val scale = minOf(1.0, 1920.0 / maxOf(metrics.widthPixels, metrics.heightPixels))
        val width = (metrics.widthPixels * scale / 2).roundToInt() * 2
        val height = (metrics.heightPixels * scale / 2).roundToInt() * 2

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "DenaNex-$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/DenaNex")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values))
        output = uri
        val videoFile = checkNotNull(contentResolver.openFileDescriptor(uri, "rw"))
        descriptor = videoFile

        val encoder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
        recorder = encoder
        encoder.apply {
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(videoFile.fileDescriptor)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setVideoSize(width, height)
            setVideoFrameRate(30)
            setVideoEncodingBitRate(6_000_000)
            setOnErrorListener { _, _, _ ->
                finishRecording(save = false)
                message("ضبط دمو با خطا متوقف شد")
                stopSelf()
            }
            prepare()
        }

        val capture = checkNotNull(getSystemService(MediaProjectionManager::class.java)
            .getMediaProjection(Activity.RESULT_OK, consent))
        projection = capture
        capture.registerCallback(projectionCallback, handler)
        display = checkNotNull(capture.createVirtualDisplay(
            "DenaNex Demo", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.surface, null, handler
        ))
        encoder.start()
        recording = true
        handler.postDelayed({ stopSelf() }, MAX_RECORDING_MS)
    }

    private fun finishRecording(save: Boolean) {
        handler.removeCallbacksAndMessages(null)
        active = false
        val saved = recording && runCatching { checkNotNull(recorder).stop() }.isSuccess && save
        recording = false
        runCatching { display?.release() }
        display = null
        runCatching { recorder?.release() }
        recorder = null
        projection?.let { capture ->
            runCatching { capture.unregisterCallback(projectionCallback) }
            runCatching { capture.stop() }
        }
        projection = null
        runCatching { descriptor?.close() }
        descriptor = null
        output?.let { uri ->
            val published = saved && runCatching {
                val values = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(uri, values, null, null) > 0
            }.getOrDefault(false)
            if (published) {
                message("ویدیو در گالری، پوشهٔ DenaNex ذخیره شد")
            } else {
                runCatching { contentResolver.delete(uri, null, null) }
                if (save) message("ویدیو ذخیره نشد")
            }
        }
        output = null
    }

    override fun onDestroy() {
        finishRecording(save = true)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun message(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    companion object {
        const val EXTRA_CONSENT = "demo_recording_consent"
        private const val ACTION_STOP = "com.denanex.aod.STOP_DEMO_RECORDING"
        private const val CHANNEL_ID = "demo_recording"
        private const val NOTIFICATION_ID = 207
        private const val MAX_RECORDING_MS = 5 * 60 * 1000L

        var active = false
            private set
    }
}
