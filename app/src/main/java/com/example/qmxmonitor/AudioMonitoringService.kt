package com.example.qmxmonitor

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

class AudioMonitoringService : Service() {

    private val binder = LocalBinder()
    @Volatile private var isMonitoring = false
    @Volatile private var gainDb = 30f
    @Volatile private var currentPeakDb = -120f
    @Volatile var statusMessage = "Connect QMX via USB-C"

    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var nativeAvailable = false

    companion object {
        const val CHANNEL_ID = "qmx_monitor_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.example.qmxmonitor.ACTION_START"
        const val ACTION_STOP = "com.example.qmxmonitor.ACTION_STOP"

        init {
            try {
                System.loadLibrary("qmx_audio")
            } catch (_: Throwable) {}
        }
    }

    private external fun startNativeAAudio(usbDeviceId: Int, speakerDeviceId: Int, sampleRate: Int, gainDb: Float): Boolean
    private external fun stopNativeAAudio()
    private external fun setNativeGainDb(gainDb: Float)
    private external fun getNativePeakDb(): Float

    inner class LocalBinder : Binder() {
        fun getService(): AudioMonitoringService = this@AudioMonitoringService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        nativeAvailable = try {
            setNativeGainDb(gainDb)
            true
        } catch (_: Throwable) {
            false
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "QMXMonitor::AudioWakeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startMonitoringInternal()
            ACTION_STOP -> stopMonitoringInternal()
        }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startMonitoringInternal() {
        if (isMonitoring) return

        isMonitoring = true
        statusMessage = "Opening USB audio..."

        try {
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(10 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}

        startForegroundServiceNotification()

        worker = thread(name = "QMX-Audio-Service") {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)

            val audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
            val usbInput = audioManager
                .getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
                }

            val usbId = usbInput?.id ?: 0

            val speaker = audioManager
                .getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }

            val nativeSampleRateStr = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            val targetSampleRate = nativeSampleRateStr?.toIntOrNull() ?: 48000

            val framesPerBufferStr = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            val nativeFramesPerBuffer = framesPerBufferStr?.toIntOrNull() ?: 192
            val bufferFrames = if (nativeFramesPerBuffer in 64..512) nativeFramesPerBuffer else 192

            var usedNative = false
            if (nativeAvailable) {
                try {
                    val speakerId = speaker?.id ?: 0
                    usedNative = startNativeAAudio(usbId, speakerId, targetSampleRate, gainDb)
                } catch (_: Throwable) {
                    usedNative = false
                }
            }

            if (usedNative) {
                statusMessage = "Monitoring Active (Instant AAudio)"
                while (isMonitoring) {
                    try {
                        Thread.sleep(50)
                    } catch (_: InterruptedException) {
                        break
                    }
                    currentPeakDb = try { getNativePeakDb() } catch (_: Throwable) { -120f }
                }

                try { stopNativeAAudio() } catch (_: Throwable) {}
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@thread
            }

            // Fallback Kotlin audio engine
            statusMessage = "Monitoring Active (Low Latency Java Audio)"
            var recorder: AudioRecord? = null
            var player: AudioTrack? = null

            try {
                val inputFormat = AudioFormat.Builder()
                    .setSampleRate(targetSampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val minInputBufferSize = AudioRecord.getMinBufferSize(
                    targetSampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )

                val inputBufferSize = maxOf(bufferFrames * 4 * 2, minInputBufferSize / 2)

                recorder = try {
                    AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                        .setAudioFormat(inputFormat)
                        .setBufferSizeInBytes(inputBufferSize)
                        .build()
                } catch (_: Exception) {
                    AudioRecord.Builder()
                        .setAudioSource(MediaRecorder.AudioSource.MIC)
                        .setAudioFormat(inputFormat)
                        .setBufferSizeInBytes(inputBufferSize)
                        .build()
                }

                recorder?.preferredDevice = usbInput

                val outputFormat = AudioFormat.Builder()
                    .setSampleRate(targetSampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()

                val minOutputBufferSize = AudioTrack.getMinBufferSize(
                    targetSampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                )

                val outputBufferSize = maxOf(bufferFrames * 4 * 2 * 2, minOutputBufferSize / 2)

                player = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(outputFormat)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(outputBufferSize)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()

                if (speaker != null) {
                    player.preferredDevice = speaker
                }

                if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw Exception("AudioRecord initialization failed")
                }

                if (player == null || player.state != AudioTrack.STATE_INITIALIZED) {
                    throw Exception("AudioTrack initialization failed")
                }

                val targetBufferSizeInFrames = bufferFrames * 2
                try {
                    player.bufferSizeInFrames = targetBufferSizeInFrames
                } catch (_: Exception) {}

                recorder.startRecording()
                player.play()

                val input = ShortArray(bufferFrames)
                val output = ShortArray(bufferFrames * 2)
                val tempInput = ShortArray(bufferFrames)

                while (isMonitoring) {
                    var latestReadCount = 0
                    while (isMonitoring) {
                        val n = recorder.read(tempInput, 0, tempInput.size, AudioRecord.READ_NON_BLOCKING)
                        if (n <= 0) break
                        System.arraycopy(tempInput, 0, input, 0, n)
                        latestReadCount = n
                    }

                    if (latestReadCount <= 0) {
                        latestReadCount = recorder.read(input, 0, input.size, AudioRecord.READ_BLOCKING)
                    }

                    if (latestReadCount <= 0) continue

                    val multiplier = 10.0.pow(gainDb / 20.0).toFloat()
                    var peak = 0

                    for (i in 0 until latestReadCount) {
                        val sample = input[i].toInt()
                        peak = maxOf(peak, abs(sample))

                        val amplified = (sample * multiplier)
                            .coerceIn(-32768f, 32767f)
                            .toInt()

                        output[i * 2] = amplified.toShort()
                        output[i * 2 + 1] = amplified.toShort()
                    }

                    player.write(output, 0, latestReadCount * 2, AudioTrack.WRITE_NON_BLOCKING)

                    val peakVal = if (peak == 0) -120f else 20f * log10(peak / 32768f)
                    currentPeakDb = peakVal
                }

            } catch (e: Exception) {
                statusMessage = e.message ?: "Audio error"
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                recorder?.release()
                try { player?.stop() } catch (_: Exception) {}
                player?.release()

                isMonitoring = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startForegroundServiceNotification() {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, AudioMonitoringService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("QMX Monitor Active")
            .setContentText("Monitoring USB radio audio in background...")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "QUIT MONITORING", stopPendingIntent)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                startForeground(NOTIFICATION_ID, notification, type)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {}
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "QMX Audio Monitor Channel",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Background audio streaming for QMX Monitor"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    fun setGain(db: Float) {
        gainDb = db
        if (nativeAvailable) {
            try { setNativeGainDb(db) } catch (_: Throwable) {}
        }
    }

    fun getPeak(): Float = currentPeakDb

    fun isRunning(): Boolean = isMonitoring

    fun stopMonitoringInternal() {
        isMonitoring = false
        statusMessage = "Monitoring stopped"
        if (nativeAvailable) {
            try { stopNativeAAudio() } catch (_: Throwable) {}
        }
        if (wakeLock?.isHeld == true) {
            try { wakeLock?.release() } catch (_: Exception) {}
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isMonitoring = false
        if (nativeAvailable) {
            try { stopNativeAAudio() } catch (_: Throwable) {}
        }
        if (wakeLock?.isHeld == true) {
            try { wakeLock?.release() } catch (_: Exception) {}
        }
        super.onDestroy()
    }
}
