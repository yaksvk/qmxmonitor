package com.example.qmxmonitor

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var gainLabel: TextView
    private lateinit var meter: TextView
    private lateinit var gainSlider: SeekBar
    private lateinit var startButton: Button
    private lateinit var quitButton: Button

    private var monitoringService: AudioMonitoringService? = null
    private var isBound = false
    private var gainDb = 30f

    private val permissionCode = 100
    private val handler = Handler(Looper.getMainLooper())
    private var updateRunnable: Runnable? = null

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? AudioMonitoringService.LocalBinder
            monitoringService = localBinder?.getService()
            isBound = true
            updateUIState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            monitoringService = null
            isBound = false
            updateUIState()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUI()
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, AudioMonitoringService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        startMeterUpdates()
    }

    override fun onStop() {
        stopMeterUpdates()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onStop()
    }

    private fun buildUI() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(32, 48, 32, 32)
        }

        fun addText(text: String, size: Float): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = size
                gravity = Gravity.CENTER
                setPadding(8, 16, 8, 16)
                layout.addView(this)
            }
        }

        addText("QMX MONITOR", 26f)

        status = addText("Connect QMX via USB-C", 16f)

        gainLabel = addText("Input gain: +30 dB", 20f)

        gainSlider = SeekBar(this).apply {
            max = 50
            progress = 30
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        seekBar: SeekBar?, progress: Int, fromUser: Boolean
                    ) {
                        gainDb = progress.toFloat()
                        gainLabel.text = "Input gain: +$progress dB"
                        monitoringService?.setGain(gainDb)
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                }
            )
            layout.addView(this)
        }

        meter = addText("Input level: -- dBFS", 16f)

        startButton = Button(this).apply {
            text = "START MONITORING"
            setOnClickListener {
                val service = monitoringService
                if (service != null && service.isRunning()) {
                    stopMonitoringService()
                } else {
                    checkPermissionsAndStart()
                }
            }
            layout.addView(this)
        }

        quitButton = Button(this).apply {
            text = "QUIT APP"
            setOnClickListener {
                stopMonitoringService()
                finishAndRemoveTask()
            }
            layout.addView(this)
        }

        addText("USB input → Gain → Phone speaker\nRuns in background • Tap Quit to exit", 13f)

        setContentView(layout)
    }

    private fun checkPermissionsAndStart() {
        val permissionsToRequest = mutableListOf<String>()

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionsToRequest.add(Manifest.permission.RECORD_AUDIO)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissionsToRequest.isNotEmpty()) {
            requestPermissions(permissionsToRequest.toTypedArray(), permissionCode)
        } else {
            startMonitoringService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionCode) {
            var recordGranted = false
            for (i in permissions.indices) {
                if (permissions[i] == Manifest.permission.RECORD_AUDIO &&
                    grantResults[i] == PackageManager.PERMISSION_GRANTED
                ) {
                    recordGranted = true
                }
            }

            if (recordGranted) {
                startMonitoringService()
            } else {
                status.text = "Microphone permission required"
            }
        }
    }

    private fun startMonitoringService() {
        val intent = Intent(this, AudioMonitoringService::class.java).apply {
            action = AudioMonitoringService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        status.text = "Starting service..."
        handler.postDelayed({ updateUIState() }, 500)
    }

    private fun stopMonitoringService() {
        val intent = Intent(this, AudioMonitoringService::class.java).apply {
            action = AudioMonitoringService.ACTION_STOP
        }
        startService(intent)
        status.text = "Monitoring stopped"
        handler.postDelayed({ updateUIState() }, 300)
    }

    private fun updateUIState() {
        val service = monitoringService
        val isRunning = service?.isRunning() == true

        if (isRunning) {
            startButton.text = "STOP MONITORING"
            status.text = service?.statusMessage ?: "Monitoring Active (Background Enabled)"
        } else {
            startButton.text = "START MONITORING"
            status.text = service?.statusMessage ?: "Connect QMX via USB-C"
        }
    }

    private fun startMeterUpdates() {
        updateRunnable = object : Runnable {
            override fun run() {
                val service = monitoringService
                if (service != null) {
                    val isRunning = service.isRunning()
                    if (isRunning) {
                        val db = service.getPeak()
                        meter.text = "Input level: %.1f dBFS".format(db)
                        startButton.text = "STOP MONITORING"
                        status.text = service.statusMessage
                    } else {
                        if (startButton.text == "STOP MONITORING") {
                            startButton.text = "START MONITORING"
                        }
                        if (service.statusMessage.isNotEmpty()) {
                            status.text = service.statusMessage
                        }
                    }
                }
                handler.postDelayed(this, 100)
            }
        }
        handler.post(updateRunnable!!)
    }

    private fun stopMeterUpdates() {
        updateRunnable?.let { handler.removeCallbacks(it) }
        updateRunnable = null
    }
}
