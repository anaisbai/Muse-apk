package com.kaua.replay30

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Replay buffer: encodes continuously with the hardware encoder and keeps only
 * the last ~36 seconds of *encoded* samples in RAM (about 15 MB at 4 Mbps).
 * Saving copies the last 30 seconds into an MP4 without re-encoding, so it is
 * fast and light on weak phones such as the Moto G20.
 */
class ReplayService : Service() {

    private data class Sample(
        val ptsUs: Long,
        val data: ByteArray,
        val flags: Int
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cleanedUp = AtomicBoolean(false)
    private val saving = AtomicBoolean(false)

    @Volatile private var running = false
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var internalRecord: AudioRecord? = null
    private var micRecord: AudioRecord? = null
    private var bubble: TextView? = null
    private var windowManager: WindowManager? = null

    private var sessionStartNs = 0L
    private var videoPtsOffsetUs: Long? = null

    private val bufferLock = Any()
    private val videoSamples = ArrayDeque<Sample>()
    private val audioSamples = ArrayDeque<Sample>()
    @Volatile private var videoFormat: MediaFormat? = null
    @Volatile private var audioFormat: MediaFormat? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                cleanup()
                return START_NOT_STICKY
            }
            ACTION_SAVE -> {
                if (running) saveClip()
                return START_STICKY
            }
        }

        if (running) return START_STICKY

        val audioMode = intent?.getIntExtra("audioMode", 0) ?: 0
        startForegroundWithType(audioMode)

        try {
            val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
            val resultData: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent?.getParcelableExtra(EXTRA_RESULT_DATA)
            }
            require(resultData != null) { "Dados da captura ausentes" }

            val resolution = intent?.getIntExtra("resolution", 720) ?: 720
            val bitrateMbps = intent?.getIntExtra("bitrate", 4) ?: 4

            val manager = getSystemService(MediaProjectionManager::class.java)
            val proj = manager.getMediaProjection(resultCode, resultData)
            projection = proj
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (running) mainHandler.post { cleanup() }
                }
            }, mainHandler)

            sessionStartNs = System.nanoTime()
            running = true
            isRunning = true
            cleanedUp.set(false)

            val surface = startVideoEncoder(resolution, bitrateMbps)
            startAudioEncoder()
            startAudioCapture(proj, audioMode)

            val metrics = resources.displayMetrics
            val (width, height) = targetSize(resolution)
            virtualDisplay = proj.createVirtualDisplay(
                "Replay30",
                width,
                height,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )

            showBubble()
            toast("Buffer de 30s ativo. Toque na bolinha para salvar.")
        } catch (e: Exception) {
            toast("Não consegui iniciar: ${e.message ?: e.javaClass.simpleName}")
            cleanup()
        }
        return START_STICKY
    }

    private fun startForegroundWithType(audioMode: Int) {
        val channelId = "replay30"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Replay 30s", NotificationManager.IMPORTANCE_LOW)
        )

        fun actionIntent(action: String, requestCode: Int): PendingIntent {
            val intent = Intent(this, ReplayService::class.java).setAction(action)
            return PendingIntent.getService(
                this, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = Notification.Builder(this, channelId)
            .setContentTitle("Replay 30s ativo")
            .setContentText("Guardando os últimos 30 segundos. Toque na bolinha para salvar.")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_save, "Salvar 30s", actionIntent(ACTION_SAVE, 1))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Parar", actionIntent(ACTION_STOP, 2))
            .build()

        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (audioMode != 0 && Build.VERSION.SDK_INT >= 30) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        startForeground(NOTIFICATION_ID, notification, type)
    }

    private fun targetSize(resolution: Int): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val shortSide = minOf(screenW, screenH)
        // Never upscale: 1080p on a 720p screen would only waste CPU/battery.
        val scale = minOf(1f, resolution.toFloat() / shortSide.toFloat())
        fun even(value: Float): Int {
            val v = value.toInt()
            return if (v % 2 == 0) v else v - 1
        }
        return even(screenW * scale).coerceAtLeast(160) to even(screenH * scale).coerceAtLeast(160)
    }

    private fun startVideoEncoder(resolution: Int, bitrateMbps: Int): android.view.Surface {
        val (width, height) = targetSize(resolution)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateMbps * 1_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        videoCodec = codec
        Thread({ drainVideo(codec) }, "replay-video").apply { isDaemon = true; start() }
        return surface
    }

    private fun drainVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            try {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        videoFormat = codec.outputFormat
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 &&
                            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val bytes = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(bytes)
                            val pts = normalizeVideoPts(info.presentationTimeUs)
                            synchronized(bufferLock) {
                                videoSamples.addLast(Sample(pts, bytes, info.flags))
                                trimLocked(videoSamples, pts)
                            }
                        }
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            } catch (e: Exception) {
                if (running) Thread.sleep(20)
            }
        }
    }

    private fun normalizeVideoPts(rawPtsUs: Long): Long {
        val offset = videoPtsOffsetUs ?: run {
            val sessionStartUs = sessionStartNs / 1_000
            val computed = if (kotlin.math.abs(rawPtsUs - sessionStartUs) < 120_000_000L) {
                sessionStartUs
            } else {
                0L
            }
            videoPtsOffsetUs = computed
            computed
        }
        return (rawPtsUs - offset).coerceAtLeast(0)
    }

    private fun startAudioEncoder() {
        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 2
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        audioCodec = codec
    }

    private fun startAudioCapture(proj: MediaProjection, audioMode: Int) {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(8192)
        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        if (audioMode == 0 || audioMode == 2) {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(proj)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                internalRecord = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(minBuffer * 2)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
                    .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (e: Exception) {
                internalRecord = null
            }
        }
        if (audioMode == 1 || audioMode == 2) {
            try {
                micRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuffer * 2
                ).takeIf { it.state == AudioRecord.STATE_INITIALIZED }
            } catch (e: Exception) {
                micRecord = null
            }
        }

        try { internalRecord?.startRecording() } catch (e: Exception) { internalRecord = null }
        try { micRecord?.startRecording() } catch (e: Exception) { micRecord = null }

        Thread({ audioLoop() }, "replay-audio").apply { isDaemon = true; start() }
    }

    private fun audioLoop() {
        val codec = audioCodec ?: return
        val chunkShorts = 2048 // 1024 stereo frames, about 23 ms
        val internalBuf = ShortArray(chunkShorts)
        val micBuf = ShortArray(chunkShorts)
        val mixed = ShortArray(chunkShorts)
        val startOffsetUs = (System.nanoTime() - sessionStartNs) / 1_000
        var framesWritten = 0L
        val info = MediaCodec.BufferInfo()

        while (running) {
            try {
                var gotAudio = false
                if (internalRecord != null) {
                    val read = internalRecord!!.read(internalBuf, 0, chunkShorts)
                    if (read > 0) gotAudio = true else internalBuf.fill(0)
                } else {
                    internalBuf.fill(0)
                }
                if (micRecord != null) {
                    val read = micRecord!!.read(micBuf, 0, chunkShorts)
                    if (read > 0) gotAudio = true else micBuf.fill(0)
                } else {
                    micBuf.fill(0)
                }
                if (!gotAudio) Thread.sleep(23)

                for (i in 0 until chunkShorts) {
                    val sum = internalBuf[i].toInt() + micBuf[i].toInt()
                    mixed[i] = sum.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }

                val ptsUs = startOffsetUs + framesWritten * 1_000_000L / SAMPLE_RATE
                framesWritten += chunkShorts / 2

                val inputIndex = codec.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val input = codec.getInputBuffer(inputIndex)
                    if (input != null) {
                        input.clear()
                        input.order(ByteOrder.LITTLE_ENDIAN)
                        input.asShortBuffer().put(mixed)
                        codec.queueInputBuffer(inputIndex, 0, chunkShorts * 2, ptsUs, 0)
                    }
                }

                // Drain whatever the AAC encoder has ready, without blocking.
                while (running) {
                    val outIndex = codec.dequeueOutputBuffer(info, 0)
                    when {
                        outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            audioFormat = codec.outputFormat
                        }
                        outIndex >= 0 -> {
                            val out = codec.getOutputBuffer(outIndex)
                            if (out != null && info.size > 0 &&
                                info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                val bytes = ByteArray(info.size)
                                out.position(info.offset)
                                out.limit(info.offset + info.size)
                                out.get(bytes)
                                synchronized(bufferLock) {
                                    audioSamples.addLast(
                                        Sample(info.presentationTimeUs, bytes, info.flags)
                                    )
                                    trimLocked(audioSamples, info.presentationTimeUs)
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                        }
                        else -> break
                    }
                }
            } catch (e: Exception) {
                if (running) Thread.sleep(20)
            }
        }
    }

    private fun trimLocked(samples: ArrayDeque<Sample>, latestPtsUs: Long) {
        val cutoff = latestPtsUs - KEEP_US
        while (samples.isNotEmpty() && samples.first.ptsUs < cutoff) {
            samples.removeFirst()
        }
    }

    private fun saveClip() {
        if (!saving.compareAndSet(false, true)) {
            toast("Já estou salvando o clipe anterior…")
            return
        }
        Thread({
            try {
                doSaveClip()
            } catch (e: Exception) {
                toast("Erro ao salvar: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                saving.set(false)
            }
        }, "replay-save").apply { isDaemon = true; start() }
    }

    private fun doSaveClip() {
        val video: List<Sample>
        val audio: List<Sample>
        synchronized(bufferLock) {
            video = ArrayList(videoSamples)
            audio = ArrayList(audioSamples)
        }
        val vFormat = videoFormat
        val aFormat = audioFormat
        if (video.isEmpty() || vFormat == null) {
            toast("Ainda não há vídeo no buffer. Espere alguns segundos.")
            return
        }

        val endPts = video.last().ptsUs
        val targetStart = endPts - CLIP_US
        // Start on a keyframe at (or just before) 30 seconds ago.
        var startSample = video.firstOrNull {
            it.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        } ?: video.first()
        for (sample in video) {
            if (sample.ptsUs > targetStart) break
            if (sample.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) {
                startSample = sample
            }
        }
        val startPts = startSample.ptsUs
        if (endPts - startPts < 1_500_000L) {
            toast("Espere pelo menos alguns segundos de gravação.")
            return
        }

        val videoToWrite = video.filter { it.ptsUs >= startPts }
        val audioToWrite = if (aFormat != null) audio.filter { it.ptsUs >= startPts } else emptyList()

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "Replay30_$stamp.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Replay30")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
        ) ?: throw IllegalStateException("Não consegui criar o arquivo na galeria")

        var success = false
        try {
            contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                try {
                    val videoTrack = muxer.addTrack(vFormat)
                    val audioTrack = if (aFormat != null && audioToWrite.isNotEmpty()) {
                        muxer.addTrack(aFormat)
                    } else {
                        -1
                    }
                    muxer.start()
                    val info = MediaCodec.BufferInfo()
                    var vi = 0
                    var ai = 0
                    while (vi < videoToWrite.size || ai < audioToWrite.size) {
                        val nextVideo = videoToWrite.getOrNull(vi)
                        val nextAudio = audioToWrite.getOrNull(ai)
                        val writeVideo = when {
                            nextVideo == null -> false
                            nextAudio == null -> true
                            else -> nextVideo.ptsUs <= nextAudio.ptsUs
                        }
                        if (writeVideo && nextVideo != null) {
                            info.set(0, nextVideo.data.size, nextVideo.ptsUs - startPts, nextVideo.flags)
                            muxer.writeSampleData(videoTrack, ByteBuffer.wrap(nextVideo.data), info)
                            vi++
                        } else if (nextAudio != null && audioTrack >= 0) {
                            info.set(0, nextAudio.data.size, nextAudio.ptsUs - startPts, 0)
                            muxer.writeSampleData(audioTrack, ByteBuffer.wrap(nextAudio.data), info)
                            ai++
                        } else {
                            break
                        }
                    }
                    muxer.stop()
                } finally {
                    muxer.release()
                }
            } ?: throw IllegalStateException("Não consegui abrir o arquivo na galeria")
            success = true
        } finally {
            if (success) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)
            } else {
                contentResolver.delete(uri, null, null)
            }
        }

        val seconds = (endPts - startPts) / 1_000_000
        toast("Salvo na galeria: últimos ${seconds}s em Filmes/Replay30")
        mainHandler.post {
            bubble?.text = "✓"
            mainHandler.postDelayed({ bubble?.text = "30s" }, 1_200)
        }
    }

    private fun showBubble() {
        val wm = getSystemService(WindowManager::class.java)
        windowManager = wm
        val size = (56 * resources.displayMetrics.density).toInt()
        val view = TextView(this).apply {
            text = "30s"
            setTextColor(Color.WHITE)
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#D32F2F"))
                setStroke(3, Color.WHITE)
            }
        }
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 240
        }

        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downAt = 0L
        val longPress = Runnable {
            if (!moved) {
                toast("Replay 30s parado.")
                cleanup()
            }
        }

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    downAt = System.currentTimeMillis()
                    mainHandler.postDelayed(longPress, 650)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (kotlin.math.abs(dx) > 12 || kotlin.math.abs(dy) > 12) {
                        moved = true
                        mainHandler.removeCallbacks(longPress)
                    }
                    params.x = startX + dx
                    params.y = startY + dy
                    try { wm.updateViewLayout(view, params) } catch (e: Exception) { }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPress)
                    if (!moved && System.currentTimeMillis() - downAt < 650) {
                        saveClip()
                    }
                    true
                }
                else -> false
            }
        }

        bubble = view
        wm.addView(view, params)
    }

    private fun cleanup() {
        if (!cleanedUp.compareAndSet(false, true) && !running) {
            stopSelf()
            return
        }
        running = false
        isRunning = false

        bubble?.let { view ->
            try { windowManager?.removeView(view) } catch (e: Exception) { }
        }
        bubble = null

        try { virtualDisplay?.release() } catch (e: Exception) { }
        virtualDisplay = null
        try { projection?.stop() } catch (e: Exception) { }
        projection = null

        try { internalRecord?.stop() } catch (e: Exception) { }
        try { internalRecord?.release() } catch (e: Exception) { }
        internalRecord = null
        try { micRecord?.stop() } catch (e: Exception) { }
        try { micRecord?.release() } catch (e: Exception) { }
        micRecord = null

        try { videoCodec?.stop() } catch (e: Exception) { }
        try { videoCodec?.release() } catch (e: Exception) { }
        videoCodec = null
        try { audioCodec?.stop() } catch (e: Exception) { }
        try { audioCodec?.release() } catch (e: Exception) { }
        audioCodec = null

        synchronized(bufferLock) {
            videoSamples.clear()
            audioSamples.clear()
        }
        videoFormat = null
        audioFormat = null
        videoPtsOffsetUs = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) cleanup()
        super.onDestroy()
    }

    private fun toast(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        const val ACTION_START = "com.kaua.replay30.START"
        const val ACTION_SAVE = "com.kaua.replay30.SAVE"
        const val ACTION_STOP = "com.kaua.replay30.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"

        private const val NOTIFICATION_ID = 30
        private const val SAMPLE_RATE = 44_100
        private const val CLIP_US = 30_000_000L
        private const val KEEP_US = 36_000_000L

        @Volatile
        var isRunning: Boolean = false
    }
}
