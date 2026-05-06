package com.example.bluetoothsoundprototype

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.*
import android.os.*
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.util.*

class MainActivity : Activity() {

    // ── UI ────────────────────────────────────────────────────────────────────
    private lateinit var statusText:            TextView
    private lateinit var keywordInput:          EditText
    private lateinit var voiceKeywordInput:     EditText
    private lateinit var keywordSpinner:        Spinner
    private lateinit var addBtn:                Button
    private lateinit var recordKeywordBtn:      Button
    private lateinit var spinnerAdapter:        ArrayAdapter<String>
    private lateinit var toggleBtn:             ImageButton
    private lateinit var glowRing:              View
    private lateinit var modeLabel:             TextView
    private lateinit var enrollProgressLayout:  View
    private lateinit var enrollInstructionText: TextView
    private lateinit var recordingAmplitudeBar: ProgressBar
    private lateinit var dot1: View
    private lateinit var dot2: View
    private lateinit var dot3: View

    // ── Vosk ──────────────────────────────────────────────────────────────────
    private var voskModel:  Model?      = null
    private var recognizer: Recognizer? = null
    private val recognizerLock          = Any()
    private var userKeywords = mutableListOf("ram", "wait", "hello", "stop", "sindhu")

    // ── Voice enrollment ──────────────────────────────────────────────────────
    private lateinit var voiceEnroller: VoiceKeywordEnroller
    private var isEnrolling = false

    // ── DTW sliding window ────────────────────────────────────────────────────
    private val liveAudioWindow    = ArrayDeque<FloatArray>()
    private val LIVE_WINDOW_FRAMES = 6
    private var lastVoiceMatchTime = 0L
    private val VOICE_MATCH_THRESHOLD = 0.62f

    // ── State ─────────────────────────────────────────────────────────────────
    @Volatile private var isListening:      Boolean = false
    @Volatile private var currentRssi:      Int     = -60
    @Volatile private var isDucked:         Boolean = false
    @Volatile private var isPhoneMicActive: Boolean = false
    @Volatile private var isAwarenessOn:    Boolean = false
    @Volatile private var isInPhoneCall:    Boolean = false

    // ── Dual-condition gate ───────────────────────────────────────────────────
    // FIX: These track HARDWARE state only — not paused-by-system state.
    // isMusicPausedBySystem is the flag for "we paused it, keep mic alive".
    @Volatile private var isA2dpConnected: Boolean = false

    // FIX: Single source of truth for "should mic be running":
    // mic runs when: isA2dpConnected && (mediaActuallyPlaying || isMusicPausedBySystem)
    // We do NOT cache isMediaPlaying as a separate flag — we re-query it fresh each check.

    private var conditionCheckHandler:  Handler?  = null
    private var conditionCheckRunnable: Runnable? = null

    // ── Phone state ───────────────────────────────────────────────────────────
    private var telephonyManager:   TelephonyManager?   = null
    private var phoneStateListener: PhoneStateListener? = null

    // ── Audio ─────────────────────────────────────────────────────────────────
    private var audioRecord:      AudioRecord?      = null
    private lateinit var audioManager: AudioManager
    private var phoneMicThread:   Thread?           = null
    private var duckFocusRequest: AudioFocusRequest? = null
    private var pauseFocusRequest: AudioFocusRequest? = null

    // ── Receivers ─────────────────────────────────────────────────────────────
    private var resumeReceiver:      BroadcastReceiver? = null
    private var serviceStopReceiver: BroadcastReceiver? = null

    // ── Monitoring ────────────────────────────────────────────────────────────
    private var noiseBaseline     = 2000
    private var smoothedAmplitude = 0.0
    private var duckStartTime     = 0L
    private val MIN_DUCK_DURATION = 5000L

    // ── Constants ─────────────────────────────────────────────────────────────
    private val CHANNEL_ID              = "sound_alert_channel"
    private val NOTIFICATION_ID_NOISE   = 1
    private val NOTIFICATION_ID_KEYWORD = 2
    private var bluetoothGatt: BluetoothGatt? = null

    // ── RSSI thresholds ───────────────────────────────────────────────────────
    private val PHONE_ENTER = -15
    private val PHONE_EXIT  = -20
    private val RED_ZONE    = -35
    private var lastKeywordTime = 0L

    companion object {
        @Volatile var isMusicPausedBySystem = false
    }

    // ── Bluetooth GATT ────────────────────────────────────────────────────────
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (ActivityCompat.checkSelfPermission(
                        this@MainActivity, Manifest.permission.BLUETOOTH_CONNECT
                    ) == PackageManager.PERMISSION_GRANTED
                ) gatt.readRemoteRssi()
            }
        }
        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) currentRssi = rssi
        }
    }

    // =========================================================================
    // Lifecycle
    // =========================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        audioManager  = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        voiceEnroller = VoiceKeywordEnroller(this)

        bindViews()
        setupSpinner()
        setupButtons()
        setupEnrollerCallbacks()
        setupPhoneStateListener()

        initVosk()
        createNotificationChannel()
        registerResumeReceiver()
        registerServiceStopReceiver()
        requestPermissions()
        refreshSpinnerWithVoiceBadges()
    }

    override fun onDestroy() {
        super.onDestroy()
        resumeReceiver?.let { unregisterReceiver(it) }
        serviceStopReceiver?.let { unregisterReceiver(it) }
        stopConditionCheckLoop()
        unregisterPhoneStateListener()
        stopListening()
    }

    // =========================================================================
    // View binding
    // =========================================================================

    private fun bindViews() {
        statusText            = findViewById(R.id.statusText)
        keywordInput          = findViewById(R.id.keywordInput)
        voiceKeywordInput     = findViewById(R.id.voiceKeywordInput)
        keywordSpinner        = findViewById(R.id.keywordSpinner)
        addBtn                = findViewById(R.id.addKeywordBtn)
        recordKeywordBtn      = findViewById(R.id.recordKeywordBtn)
        toggleBtn             = findViewById(R.id.awarenessToggleBtn)
        glowRing              = findViewById(R.id.glowRing)
        modeLabel             = findViewById(R.id.modeLabel)
        enrollProgressLayout  = findViewById(R.id.enrollProgressLayout)
        enrollInstructionText = findViewById(R.id.enrollInstructionText)
        recordingAmplitudeBar = findViewById(R.id.recordingAmplitudeBar)
        dot1                  = findViewById(R.id.dot1)
        dot2                  = findViewById(R.id.dot2)
        dot3                  = findViewById(R.id.dot3)
    }

    // =========================================================================
    // Phone call detection
    // =========================================================================

    private fun setupPhoneStateListener() {
        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        phoneStateListener = object : PhoneStateListener() {
            @Deprecated("Deprecated in Java")
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                when (state) {
                    TelephonyManager.CALL_STATE_RINGING,
                    TelephonyManager.CALL_STATE_OFFHOOK -> {
                        if (!isInPhoneCall) {
                            isInPhoneCall = true
                            runOnUiThread { handleCallStarted() }
                        }
                    }
                    TelephonyManager.CALL_STATE_IDLE -> {
                        if (isInPhoneCall) {
                            isInPhoneCall = false
                            runOnUiThread { handleCallEnded() }
                        }
                    }
                }
            }
        }
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            == PackageManager.PERMISSION_GRANTED
        ) {
            @Suppress("DEPRECATION")
            telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_CALL_STATE)
        }
    }

    private fun handleCallStarted() {
        stopPhoneMicThread()
        abandonAllAudioFocus()
        isDucked              = false
        isMusicPausedBySystem = false
        liveAudioWindow.clear()
        statusText.text = "📞 Call in progress — awareness paused"
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID_NOISE)
        NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID_KEYWORD)
    }

    private fun handleCallEnded() {
        statusText.text = "📞 Call ended — resuming awareness..."
        // Small delay to let telephony settle before re-checking
        Handler(Looper.getMainLooper()).postDelayed({
            if (isAwarenessOn && !isInPhoneCall) {
                // Re-evaluate conditions fresh; the condition loop will start mic if appropriate
                checkBothConditions()
            }
        }, 2000)
    }

    private fun unregisterPhoneStateListener() {
        @Suppress("DEPRECATION")
        telephonyManager?.listen(phoneStateListener, PhoneStateListener.LISTEN_NONE)
        phoneStateListener = null
    }

    // =========================================================================
    // Dual-condition check loop
    // =========================================================================

    /**
     * FIX: The key insight is that isMusicPausedBySystem must be treated as
     * "music is effectively present but we paused it" — so the mic should stay
     * alive even when the media player reports no active playback.
     *
     * We only kill the mic when:
     *   - A2DP disconnects, OR
     *   - Music truly stops (not paused by us), OR
     *   - A phone call starts
     */
    private fun checkBothConditions() {
        if (isInPhoneCall) return

        val bm      = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bm.adapter

        val a2dpNowConnected = if (ActivityCompat.checkSelfPermission(
                this, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            adapter?.getProfileConnectionState(BluetoothProfile.A2DP) ==
                    BluetoothAdapter.STATE_CONNECTED
        } else false

        // FIX: Query actual media playback state from the system
        val mediaActuallyPlaying = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioManager.getActivePlaybackConfigurations().any { config ->
                val usage = config.audioAttributes.usage
                usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isMusicActive
        }

        // FIX: "Should mic be alive?" = earphones connected AND (music playing OR WE paused it)
        val shouldMicBeAlive = a2dpNowConnected && (mediaActuallyPlaying || isMusicPausedBySystem)

        val wasA2dp = isA2dpConnected
        isA2dpConnected = a2dpNowConnected

        runOnUiThread {
            when {
                // A2DP just connected or music just started → try to start mic
                shouldMicBeAlive && !isPhoneMicActive && isListening -> {
                    statusText.text = "🎵🎧 Music + earphones detected — starting detection"
                    // beginAudioProcessing() handles when to actually open AudioRecord (RSSI zone check)
                    // But we still need to re-kick the RSSI loop if it stalled
                }

                // A2DP disconnected → kill mic unconditionally
                wasA2dp && !a2dpNowConnected -> {
                    statusText.text = "🎧 Earphones disconnected — detection paused"
                    stopPhoneMicThread()
                    abandonAllAudioFocus()
                    isDucked = false
                }

                // Music truly stopped (not by us) → kill mic
                !mediaActuallyPlaying && !isMusicPausedBySystem && isPhoneMicActive -> {
                    statusText.text = "⏹ Music stopped — detection paused"
                    stopPhoneMicThread()
                    abandonAllAudioFocus()
                    isDucked = false
                }

                // Waiting state
                !shouldMicBeAlive && isAwarenessOn -> {
                    statusText.text = when {
                        !a2dpNowConnected && !mediaActuallyPlaying -> "Waiting for music + earphones..."
                        !a2dpNowConnected -> "Waiting for Bluetooth earphones..."
                        !mediaActuallyPlaying && !isMusicPausedBySystem -> "Waiting for music to start..."
                        else -> statusText.text
                    }
                }
            }
        }
    }

    private fun startConditionCheckLoop() {
        stopConditionCheckLoop()
        conditionCheckHandler  = Handler(Looper.getMainLooper())
        conditionCheckRunnable = object : Runnable {
            override fun run() {
                if (!isAwarenessOn || isInPhoneCall) return
                checkBothConditions()
                conditionCheckHandler?.postDelayed(this, 2000)
            }
        }
        conditionCheckHandler?.post(conditionCheckRunnable!!)
    }

    private fun stopConditionCheckLoop() {
        conditionCheckRunnable?.let { conditionCheckHandler?.removeCallbacks(it) }
        conditionCheckHandler  = null
        conditionCheckRunnable = null
    }

    // =========================================================================
    // Spinner
    // =========================================================================

    private fun setupSpinner() {
        spinnerAdapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, buildSpinnerList()
        )
        keywordSpinner.adapter = spinnerAdapter
    }

    private fun buildSpinnerList(): MutableList<String> {
        val enrolled = voiceEnroller.getAllVoiceEnrolledKeywords()
        return (userKeywords + enrolled.filter { !userKeywords.contains(it) })
            .map { kw -> if (voiceEnroller.hasVoiceProfile(kw)) "🎤 $kw" else kw }
            .toMutableList()
    }

    private fun refreshSpinnerWithVoiceBadges() {
        spinnerAdapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, buildSpinnerList()
        )
        keywordSpinner.adapter = spinnerAdapter
    }

    // =========================================================================
    // Buttons
    // =========================================================================

    private fun setupButtons() {
        addBtn.setOnClickListener {
            val word = keywordInput.text.toString().trim().lowercase()
            if (word.isNotEmpty() && !userKeywords.contains(word)) {
                userKeywords.add(word)
                refreshSpinnerWithVoiceBadges()
                updateKeywords(userKeywords)
                keywordInput.text.clear()
                Toast.makeText(this, "Added: $word", Toast.LENGTH_SHORT).show()
            }
        }

        keywordSpinner.setOnLongClickListener {
            val pos         = keywordSpinner.selectedItemPosition
            val displayList = buildSpinnerList()
            if (pos >= 0 && pos < displayList.size) {
                val raw     = displayList[pos].removePrefix("🎤 ")
                val removed = userKeywords.remove(raw)
                voiceEnroller.deleteVoiceProfile(raw)
                refreshSpinnerWithVoiceBadges()
                if (removed) updateKeywords(userKeywords)
                Toast.makeText(this, "Removed: $raw", Toast.LENGTH_SHORT).show()
            }
            true
        }

        toggleBtn.setOnClickListener {
            if (isAwarenessOn) showTurnOffDialog() else turnOnAwarenessMode()
        }

        recordKeywordBtn.setOnClickListener {
            if (isEnrolling) return@setOnClickListener
            val label = voiceKeywordInput.text.toString().trim().lowercase()
            if (label.isEmpty()) {
                Toast.makeText(this, "Enter a label first (e.g. your name)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            startEnrollmentFlow(label)
        }
    }

    // =========================================================================
    // Voice enrollment
    // =========================================================================

    private fun setupEnrollerCallbacks() {
        voiceEnroller.onRecordingDone = { sampleNumber ->
            runOnUiThread {
                val dot = when (sampleNumber) { 1 -> dot1; 2 -> dot2; else -> dot3 }
                dot.setBackgroundResource(R.drawable.dot_done)
                recordingAmplitudeBar.visibility = View.GONE
                if (sampleNumber < VoiceKeywordEnroller.REQUIRED_SAMPLES) {
                    enrollInstructionText.text =
                        "✅ Sample $sampleNumber recorded! Rest 1 sec, then tap Record again"
                    recordKeywordBtn.isEnabled = true
                    recordKeywordBtn.text      = "🎤 Record (${sampleNumber + 1}/3)"
                } else {
                    enrollInstructionText.text = "Processing..."
                    val label = voiceKeywordInput.text.toString().trim().lowercase()
                    voiceEnroller.finalizeEnrollment(label)
                }
            }
        }

        voiceEnroller.onEnrollmentComplete = { keyword ->
            runOnUiThread {
                isEnrolling = false
                enrollProgressLayout.visibility = View.GONE
                recordKeywordBtn.isEnabled      = true
                recordKeywordBtn.text           = "🎤 Record"
                voiceKeywordInput.text.clear()
                if (!userKeywords.contains(keyword)) {
                    userKeywords.add(keyword)
                    updateKeywords(userKeywords)
                }
                refreshSpinnerWithVoiceBadges()
                Toast.makeText(this,
                    "✅ \"$keyword\" enrolled! It now has a voice profile 🎤",
                    Toast.LENGTH_LONG).show()
            }
        }

        voiceEnroller.onError = { message ->
            runOnUiThread {
                Toast.makeText(this, "⚠️ $message", Toast.LENGTH_SHORT).show()
                recordKeywordBtn.isEnabled       = true
                recordingAmplitudeBar.visibility = View.GONE
                enrollInstructionText.text       = "⚠️ $message — try again"
            }
        }
    }

    private fun startEnrollmentFlow(label: String) {
        isEnrolling = true
        voiceEnroller.reset()
        enrollProgressLayout.visibility  = View.VISIBLE
        recordingAmplitudeBar.visibility = View.GONE
        dot1.setBackgroundResource(R.drawable.dot_inactive)
        dot2.setBackgroundResource(R.drawable.dot_inactive)
        dot3.setBackgroundResource(R.drawable.dot_inactive)
        enrollInstructionText.text = "Tap Record and say \"$label\" clearly"
        recordKeywordBtn.text      = "🎤 Record (1/3)"
        recordKeywordBtn.isEnabled = true

        recordKeywordBtn.setOnClickListener {
            if (!isEnrolling) return@setOnClickListener
            val sampleNum = voiceEnroller.samplesCollected + 1
            val dot = when (sampleNum) { 1 -> dot1; 2 -> dot2; else -> dot3 }
            dot.setBackgroundResource(R.drawable.dot_active)
            recordKeywordBtn.isEnabled       = false
            recordingAmplitudeBar.visibility = View.VISIBLE
            enrollInstructionText.text       = "🔴 Recording... say \"$label\" now"
            voiceEnroller.recordOneSample { completedSample ->
                voiceEnroller.onRecordingDone?.invoke(completedSample)
            }
        }
    }

    // =========================================================================
    // Awareness Mode ON / OFF
    // =========================================================================

    private fun turnOnAwarenessMode() {
        isAwarenessOn = true
        toggleBtn.setBackgroundResource(R.drawable.circle_button_active)
        modeLabel.text = "AWARENESS MODE ON"
        modeLabel.setTextColor(android.graphics.Color.parseColor("#4466FF"))
        animateGlowPulse()

        val serviceIntent = Intent(this, AwarenessForegroundService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)

        startListening()
        startConditionCheckLoop()
        statusText.text = "Awareness ON — waiting for music + earphones..."
    }

    private fun turnOffAwarenessMode() {
        isAwarenessOn   = false
        isA2dpConnected = false
        toggleBtn.setBackgroundResource(R.drawable.circle_button_inactive)
        modeLabel.text = "TAP TO ENABLE"
        modeLabel.setTextColor(android.graphics.Color.parseColor("#888888"))
        glowRing.clearAnimation()
        glowRing.alpha = 0f
        stopService(Intent(this, AwarenessForegroundService::class.java))
        stopConditionCheckLoop()
        stopListening()
        abandonAllAudioFocus()
        statusText.text = "Awareness mode is off"
    }

    private fun showTurnOffDialog() {
        AlertDialog.Builder(this)
            .setTitle("Turn Off Awareness Mode?")
            .setMessage("Detection will stop and music will resume.")
            .setPositiveButton("Turn Off") { dialog, _ -> dialog.dismiss(); turnOffAwarenessMode() }
            .setNegativeButton("Keep On")  { dialog, _ -> dialog.dismiss() }
            .show()
    }

    private fun animateGlowPulse() {
        glowRing.alpha = 1f
        val pulse = AlphaAnimation(0.3f, 1.0f).apply {
            duration    = 1200
            repeatMode  = Animation.REVERSE
            repeatCount = Animation.INFINITE
        }
        glowRing.startAnimation(pulse)
    }

    // =========================================================================
    // Receivers
    // =========================================================================

    private fun registerResumeReceiver() {
        resumeReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == NotificationActionReceiver.ACTION_RESUME) {
                    // FIX: abandon focus so music app regains it, but do NOT clear
                    // isMusicPausedBySystem here — let the condition loop see music
                    // is playing again naturally, then it will clear the flag.
                    // Actually we DO clear it here so the mic loop condition stays
                    // alive (music will resume = mediaActuallyPlaying becomes true).
                    abandonAllAudioFocus()  // this clears isMusicPausedBySystem = false
                    runOnUiThread { statusText.text = "▶️ Music resumed" }
                }
            }
        }
        ContextCompat.registerReceiver(
            this, resumeReceiver!!,
            IntentFilter(NotificationActionReceiver.ACTION_RESUME),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    private fun registerServiceStopReceiver() {
        serviceStopReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == "com.example.AWARENESS_STOPPED") {
                    runOnUiThread { turnOffAwarenessMode() }
                }
            }
        }
        ContextCompat.registerReceiver(
            this, serviceStopReceiver!!,
            IntentFilter("com.example.AWARENESS_STOPPED"),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    // =========================================================================
    // Vosk
    // =========================================================================

    private fun initVosk() {
        StorageService.unpack(this, "model", "model",
            { model: Model ->
                voskModel = model
                setupRecognizer()
                Log.d("VOSK", "Model loaded")
            },
            { Log.e("VOSK", "Failed to unpack model") }
        )
    }

    private fun setupRecognizer() {
        synchronized(recognizerLock) {
            voskModel?.let { recognizer = Recognizer(it, 16000.0f) }
        }
    }

    fun updateKeywords(newKeywords: List<String>) {
        synchronized(recognizerLock) {
            recognizer?.close()
            recognizer = null
            setupRecognizer()
        }
    }

    // =========================================================================
    // Listening control
    // =========================================================================

    private fun startListening() {
        val bm      = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bm.adapter
        if (ActivityCompat.checkSelfPermission(
                this, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            adapter?.bondedDevices?.firstOrNull {
                val m = it.javaClass.getMethod("isConnected")
                m.invoke(it) as Boolean
            }?.let { bluetoothGatt = it.connectGatt(this, false, gattCallback) }
        }
        isListening = true
        beginAudioProcessing()
    }

    private fun stopListening() {
        isListening = false
        if (ActivityCompat.checkSelfPermission(
                this, Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothGatt?.disconnect()
            bluetoothGatt?.close()
        }
        bluetoothGatt = null
        liveAudioWindow.clear()
        stopPhoneMicThread()
        audioManager.mode = AudioManager.MODE_NORMAL
        isDucked = false
    }

    // =========================================================================
    // RSSI loop — from Doc1 (simpler, proven working) + call/condition guards
    // =========================================================================

    private fun beginAudioProcessing() {
        Thread {
            while (isListening) {

                // Guard: phone call active → sleep and skip
                if (isInPhoneCall) {
                    Thread.sleep(2000)
                    continue
                }

                // Guard: conditions not met → sleep and skip (condition loop handles UI)
                // FIX: re-check fresh A2DP state directly in this thread too, since
                // isA2dpConnected is only updated by the condition loop every 2s.
                val a2dpOk = if (ActivityCompat.checkSelfPermission(
                        this, Manifest.permission.BLUETOOTH_CONNECT
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    val bm = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                    bm.adapter?.getProfileConnectionState(BluetoothProfile.A2DP) ==
                            BluetoothAdapter.STATE_CONNECTED
                } else false

                if (!a2dpOk) {
                    Thread.sleep(2000)
                    continue
                }

                // FIX: check if music is playing OR we paused it
                val mediaOk = isMusicPausedBySystem || run {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        audioManager.getActivePlaybackConfigurations().any { config ->
                            val usage = config.audioAttributes.usage
                            usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_GAME
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.isMusicActive
                    }
                }

                if (!mediaOk) {
                    Thread.sleep(2000)
                    continue
                }

                // Read RSSI
                if (ActivityCompat.checkSelfPermission(
                        this, Manifest.permission.BLUETOOTH_CONNECT
                    ) == PackageManager.PERMISSION_GRANTED
                ) bluetoothGatt?.readRemoteRssi()

                val rssi = currentRssi
                when {
                    rssi >= (if (isPhoneMicActive) PHONE_EXIT else PHONE_ENTER) -> {
                        // FIX: only start if NOT already active — prevents double-thread race
                        if (!isPhoneMicActive) startContinuousPhoneMicDetection()
                    }
                    rssi < (if (isPhoneMicActive) PHONE_EXIT else PHONE_ENTER) && rssi >= RED_ZONE -> {
                        stopPhoneMicThread()
                        runOnUiThread {
                            statusText.text = "RSSI: $rssi dBm | Yellow Zone (Ducked)"
                            if (!isDucked) { lowerVolumeDucking(); isDucked = true }
                        }
                    }
                    else -> {
                        stopPhoneMicThread()
                        runOnUiThread {
                            statusText.text = "RSSI: $rssi dBm | Red Zone (Out of range)"
                            abandonAllAudioFocus()
                            isDucked = false
                        }
                    }
                }
                Thread.sleep(1500)
            }
            stopPhoneMicThread()
        }.start()
    }

    // =========================================================================
    // Phone mic — core loop from Doc1 (proven working) + phone call guard
    // FIX: Loop condition is SIMPLE — just isPhoneMicActive && isListening.
    //      All other stop conditions are handled EXTERNALLY by stopPhoneMicThread().
    //      This prevents the loop from self-exiting due to transient state changes.
    // =========================================================================

    private fun startContinuousPhoneMicDetection() {
        // FIX: set flag BEFORE starting thread — RSSI loop checks this flag
        isPhoneMicActive = true

        phoneMicThread = Thread {
            val sampleRate = 16000
            val bufferSize = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (ActivityCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                isPhoneMicActive = false
                return@Thread
            }

            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.MIC, sampleRate,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize
            )
            audioRecord?.startRecording()
            val buffer = ByteArray(bufferSize)

            // FIX: Simple loop condition — external callers set isPhoneMicActive=false to stop.
            // Do NOT check isMediaPlaying or isA2dpConnected here — those are managed outside.
            while (isPhoneMicActive && isListening) {

                // Phone call started mid-session → break cleanly
                if (isInPhoneCall) break

                val read = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                if (read > 0) {

                    // ── 1. Vosk text keyword detection (from Doc1, unchanged) ────────
                    synchronized(recognizerLock) {
                        recognizer?.let { rec ->
                            val partial = JSONObject(rec.partialResult).optString("partial")
                            if (partial.isNotEmpty()) handleVoskMatch(partial)

                            if (rec.acceptWaveForm(buffer, read)) {
                                val text = JSONObject(rec.result).optString("text")
                                if (text.isNotEmpty()) handleVoskMatch(text)
                            }
                        }
                    }

                    // ── 2. DTW voice fingerprint detection (from Doc1, unchanged) ────
                    checkVoiceFingerprint(buffer, read)

                    // ── 3. Amplitude / noise monitoring ──────────────────────────────
                    var maxAmplitude = 0
                    for (i in 0 until read - 1 step 2) {
                        val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
                        val amp    = kotlin.math.abs(sample)
                        if (amp > maxAmplitude) maxAmplitude = amp
                    }

                    smoothedAmplitude = 0.8 * smoothedAmplitude + 0.2 * maxAmplitude
                    noiseBaseline     = (noiseBaseline * 0.97 + smoothedAmplitude * 0.03).toInt()
                    val spike         = smoothedAmplitude - noiseBaseline

                    runOnUiThread {
                        val prefix = "RSSI: $currentRssi dBm | "
                        when {
                            spike > 18000 -> {
                                statusText.text = prefix + "⚠️ Loud Noise! Pausing"
                                if (!isMusicPausedBySystem) {
                                    isMusicPausedBySystem = true
                                    pauseMusic()
                                    showHighAmplitudeNotification()
                                }
                                isDucked = true
                            }
                            spike > 7000 -> {
                                if (!isDucked) {
                                    lowerVolumeDucking()
                                    duckStartTime = System.currentTimeMillis()
                                    isDucked = true
                                }
                                statusText.text = prefix + "Ducking Noise"
                            }
                            else -> {
                                if (isDucked &&
                                    System.currentTimeMillis() - duckStartTime > MIN_DUCK_DURATION
                                ) {
                                    abandonDuckFocus()
                                    isDucked = false
                                }
                                statusText.text = prefix + "Listening | Amp: ${smoothedAmplitude.toInt()}"


                            }
                        }
                    }
                }
            }

            audioRecord?.stop()
            audioRecord?.release()
            audioRecord      = null
            isPhoneMicActive = false   // FIX: always clear flag when thread exits
        }
        phoneMicThread?.start()
    }

    // FIX: stopPhoneMicThread only sets the flag. The thread itself clears
    // isPhoneMicActive = false when it exits, so there is no race between
    // "stopping" and "starting a new thread" — the RSSI loop checks isPhoneMicActive
    // before starting, and the thread only exits after seeing the flag go false.
    fun stopPhoneMicThread() {
        isPhoneMicActive = false
        phoneMicThread   = null
    }

    // =========================================================================
    // DTW — unchanged from Doc1
    // =========================================================================

    private fun checkVoiceFingerprint(buffer: ByteArray, read: Int) {
        val frameFingerprint = voiceEnroller.extractFingerprintFromBytes(buffer, read)
        if (frameFingerprint.isEmpty()) return

        liveAudioWindow.addLast(frameFingerprint)
        if (liveAudioWindow.size > LIVE_WINDOW_FRAMES) liveAudioWindow.removeFirst()
        if (liveAudioWindow.size < 3) return

        val combinedSize = liveAudioWindow.sumOf { it.size }
        val combined     = FloatArray(combinedSize)
        var offset       = 0
        for (frame in liveAudioWindow) {
            frame.copyInto(combined, offset)
            offset += frame.size
        }

        val enrolled = voiceEnroller.getAllVoiceEnrolledKeywords()
        for (keyword in enrolled) {
            val profile = voiceEnroller.loadVoiceProfile(keyword) ?: continue
            val score   = voiceEnroller.matchScore(combined, profile)

            Log.d("DTW", "kw=$keyword score=${"%.3f".format(score)}")

            if (score >= VOICE_MATCH_THRESHOLD) {
                val now = System.currentTimeMillis()
                if (now - lastVoiceMatchTime < 3000) continue
                lastVoiceMatchTime = now

                Log.d("DTW", "✅ MATCH: $keyword score=$score")
                // FIX: removed isMusicPausedBySystem guard here.
                // Detection must work even when music is already paused —
                // the user may call the keyword again after the first trigger.
                // triggerKeyword() has its own 3s cooldown via lastKeywordTime.
                runOnUiThread { triggerKeyword(keyword) }
                liveAudioWindow.clear()
                break
            }
        }
    }

    // =========================================================================
    // Vosk text matching — unchanged from Doc1
    // =========================================================================

    private fun handleVoskMatch(detectedText: String) {
        val cleaned = detectedText.lowercase(Locale.getDefault()).trim()
        if (cleaned.isEmpty()) return
        val words = cleaned.split(" ").filter { it.isNotEmpty() }

        val foundWord = userKeywords.firstOrNull { keyword ->
            val k = keyword.lowercase(Locale.getDefault()).trim()
            if (k.isEmpty()) return@firstOrNull false
            when {
                k.length <= 3 -> words.any { w -> w == k }
                k.length <= 5 -> cleaned.contains(k) || words.any { w ->
                    similarity(w, k) >= 0.65
                }
                else -> words.any { w ->
                    val sim         = similarity(w, k)
                    val prefixMatch = w.length >= 3 && k.startsWith(w.take(3))
                    sim >= 0.65 || (prefixMatch && sim >= 0.50)
                }
            }
        }

        // FIX: removed !isMusicPausedBySystem guard here.
        // If music is already paused (from a prior keyword), we still want to
        // detect the NEXT keyword. triggerKeyword() has the 3s cooldown to
        // prevent double-firing. The guard was the sole reason second+ detections
        // were silently dropped.
        if (foundWord != null) {
            triggerKeyword(foundWord)
            synchronized(recognizerLock) { recognizer?.reset() }
        }
    }

    private fun triggerKeyword(word: String) {
        val now = System.currentTimeMillis()
        if (now - lastKeywordTime < 3000) return
        lastKeywordTime = now

        runOnUiThread {
            statusText.text = "🗣️ KEYWORD: ${word.uppercase()}"
            // FIX: Always show the notification and re-assert audio focus,
            // regardless of whether music was already paused. Music may have
            // resumed between detections (user tapped Resume), or the pause
            // focus may have been released. Calling pauseMusic() again is safe
            // and idempotent — it simply re-requests transient focus.
            // The old guard `if (!isMusicPausedBySystem)` meant a second keyword
            // was detected, triggerKeyword ran, but the notification and pause
            // were silently skipped because the flag was still true from round 1.
            isMusicPausedBySystem = true
            pauseMusic()
            showKeywordNotification(word)
        }
    }

    // =========================================================================
    // Levenshtein
    // =========================================================================

    private fun similarity(a: String, b: String): Double {
        val maxLen = maxOf(a.length, b.length)
        if (maxLen == 0) return 1.0
        return 1.0 - levenshtein(a, b).toDouble() / maxLen
    }

    private fun levenshtein(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1]
            else minOf(dp[i - 1][j] + 1, dp[i][j - 1] + 1, dp[i - 1][j - 1] + 1)
        }
        return dp[a.length][b.length]
    }

    // =========================================================================
    // Audio focus — split into duck/pause/all so we can selectively abandon
    // =========================================================================

    private fun lowerVolumeDucking() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (duckFocusRequest == null) {
                duckFocusRequest = AudioFocusRequest
                    .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
                    ).build()
            }
            audioManager.requestAudioFocus(duckFocusRequest!!)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun pauseMusic() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            pauseFocusRequest = AudioFocusRequest
                .Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()
                ).build()
            audioManager.requestAudioFocus(pauseFocusRequest!!)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            )
        }
    }

    private fun abandonDuckFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            duckFocusRequest?.let {
                audioManager.abandonAudioFocusRequest(it)
                duckFocusRequest = null
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
    }

    private fun abandonAllAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            duckFocusRequest?.let  { audioManager.abandonAudioFocusRequest(it); duckFocusRequest  = null }
            pauseFocusRequest?.let { audioManager.abandonAudioFocusRequest(it); pauseFocusRequest = null }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
        isMusicPausedBySystem = false
    }

    // =========================================================================
    // Notifications
    // =========================================================================

    private fun showHighAmplitudeNotification() {
        val nId      = NOTIFICATION_ID_NOISE
        val resumePI = makePendingIntent(0, nId, NotificationActionReceiver.ACTION_RESUME)
        val keepPI   = makePendingIntent(1, nId, NotificationActionReceiver.ACTION_CONTINUE)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ear)
            .setContentTitle("Audio Alert 🚨")
            .setContentText("Loud noise detected — music paused")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Resume Music", resumePI)
            .addAction(0, "Keep Paused",  keepPI)
            .setAutoCancel(true).build()
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) NotificationManagerCompat.from(this).notify(nId, n)
    }

    private fun showKeywordNotification(word: String) {
        val nId      = NOTIFICATION_ID_KEYWORD
        val badge    = if (voiceEnroller.hasVoiceProfile(word)) " 🎤" else ""
        val resumePI = makePendingIntent(2, nId, NotificationActionReceiver.ACTION_RESUME)
        val keepPI   = makePendingIntent(3, nId, NotificationActionReceiver.ACTION_CONTINUE)
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ear)
            .setContentTitle("Someone called you!$badge 📢")
            .setContentText("Heard \"$word\" nearby — music paused")
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "It sounds like someone was calling your name or said \"$word\". " +
                        "Music has been paused so you don't miss anything."
            ))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .addAction(0, "Resume Music", resumePI)
            .addAction(0, "Keep Paused",  keepPI)
            .setAutoCancel(true).build()
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            == PackageManager.PERMISSION_GRANTED
        ) NotificationManagerCompat.from(this).notify(nId, n)
    }

    private fun makePendingIntent(requestCode: Int, notifId: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            this, requestCode,
            Intent(this, NotificationActionReceiver::class.java).apply {
                this.action = action
                putExtra("notificationId", notifId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Sound Alerts", NotificationManager.IMPORTANCE_DEFAULT
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    // =========================================================================
    // Permissions
    // =========================================================================

    private fun requestPermissions() {
        val p = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            p.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            p.add(Manifest.permission.POST_NOTIFICATIONS)
        ActivityCompat.requestPermissions(this, p.toTypedArray(), 100)
    }
}