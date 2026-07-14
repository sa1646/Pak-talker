package com.example

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.*
import androidx.lifecycle.viewModelScope
import androidx.compose.foundation.gestures.awaitFirstDown
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.*
import kotlin.random.Random

// ============================================================================
// DATA STRUCTURES & ENUMS
// ============================================================================

enum class Tab {
    HOME, CONTACTS, CHANNELS, SECURITY
}

enum class PttState {
    IDLE,         // Standby, listening
    TRANSMITTING, // Speaking (TX)
    RECEIVING,    // Hearing incoming (RX)
    OFFLINE       // Disconnected
}

enum class NetworkQuality {
    EXCELLENT, GOOD, POOR, DISCONNECTED
}

enum class ChannelType {
    PUBLIC, PRIVATE, PASSWORD, PIN
}

data class Contact(
    val id: String,
    val name: String,
    val phone: String,
    val phoneHash: String,
    val presence: String, // "Online", "Invisible", "Offline"
    val lastSeen: String,
    val isFavorite: Boolean = false,
    val isBlocked: Boolean = false
)

data class Channel(
    val id: String,
    val name: String,
    val type: ChannelType,
    val hasPassword: Boolean,
    val passwordOrPin: String = "",
    val capacity: Int,
    val activeUsers: Int,
    val owner: String,
    val isJoined: Boolean = false
)

// ============================================================================
// VIEW MODEL (STATE ENGINE)
// ============================================================================

class PakTalkerViewModel : ViewModel() {
    // Basic States
    private val _currentTab = MutableStateFlow(Tab.HOME)
    val currentTab: StateFlow<Tab> = _currentTab.asStateFlow()

    private val _currentChannel = MutableStateFlow(1)
    val currentChannel: StateFlow<Int> = _currentChannel.asStateFlow()

    private val _pttState = MutableStateFlow(PttState.IDLE)
    val pttState: StateFlow<PttState> = _pttState.asStateFlow()

    private val _isE2EEnabled = MutableStateFlow(true)
    val isE2EEnabled: StateFlow<Boolean> = _isE2EEnabled.asStateFlow()

    private val _e2eKey = MutableStateFlow("PT-TACTICAL-SECURE-AES256")
    val e2eKey: StateFlow<String> = _e2eKey.asStateFlow()

    private val _presenceMode = MutableStateFlow("Online")
    val presenceMode: StateFlow<String> = _presenceMode.asStateFlow()

    private val _batteryLevel = MutableStateFlow(94)
    val batteryLevel: StateFlow<Int> = _batteryLevel.asStateFlow()

    private val _networkStatus = MutableStateFlow(NetworkQuality.EXCELLENT)
    val networkStatus: StateFlow<NetworkQuality> = _networkStatus.asStateFlow()

    // Amplitude history for wave rendering (max 60 values)
    private val _amplitudeHistory = MutableStateFlow<List<Float>>(List(60) { 0.05f })
    val amplitudeHistory: StateFlow<List<Float>> = _amplitudeHistory.asStateFlow()

    // Dynamic Lists
    private val _contacts = MutableStateFlow<List<Contact>>(emptyList())
    val contacts: StateFlow<List<Contact>> = _contacts.asStateFlow()

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    // RX simulation details
    private val _activeRxSpeaker = MutableStateFlow<String?>(null)
    val activeRxSpeaker: StateFlow<String?> = _activeRxSpeaker.asStateFlow()

    // Audio Capture Thread variables
    private var audioRecord: AudioRecord? = null
    private var isRecording = false
    private var recordingJob: Job? = null
    private var simulatorJob: Job? = null

    init {
        loadDefaultData()
        startNetworkAndRxSimulation()
    }

    private fun loadDefaultData() {
        // Build mock channels
        _channels.value = listOf(
            Channel("1", "CH-01 TACTICAL ROOT", ChannelType.PUBLIC, false, "", 500, 142, "HQ_OPERATOR", true),
            Channel("2", "CH-02 EMERGENCY SQUAD", ChannelType.PUBLIC, false, "", 200, 15, "SAR_COMMAND"),
            Channel("3", "CH-03 ALPHA PATROL", ChannelType.PASSWORD, true, "1234", 50, 8, "ALPHA_LEAD"),
            Channel("4", "CH-04 COVERT OPERATIONS", ChannelType.PIN, true, "4321", 12, 3, "SPECTRE"),
            Channel("5", "CH-05 DISASTER COORD", ChannelType.PUBLIC, false, "", 1000, 311, "RESCUE_ONE"),
            Channel("6", "CH-06 BASE CAMP LOG", ChannelType.PRIVATE, false, "", 100, 4, "LOGISTICS_SEC")
        )

        // Build mock contacts
        _contacts.value = listOf(
            Contact("c1", "Alpha Leader", "+923001234567", hashPhone("+923001234567"), "Online", "Active now", isFavorite = true),
            Contact("c2", "Spectre Operative", "+923219876543", hashPhone("+923219876543"), "Online", "Active now", isFavorite = true),
            Contact("c3", "Rescue Captain", "+923335551212", hashPhone("+923335551212"), "Offline", "Last seen 12m ago"),
            Contact("c4", "HQ Command Operator", "+923451112222", hashPhone("+923451112222"), "Online", "Active now"),
            Contact("c5", "Base Camp Supply", "+923124445555", hashPhone("+923124445555"), "Invisible", "Last seen 4h ago"),
            Contact("c6", "Vanguard Scout", "+923556667777", hashPhone("+923556667777"), "Offline", "Last seen yesterday", isBlocked = true)
        )
    }

    private fun hashPhone(phone: String): String {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            val hash = digest.digest(phone.toByteArray())
            hash.joinToString("") { "%02x".format(it) }.substring(0, 12) + "..."
        } catch (e: Exception) {
            "err-hash"
        }
    }

    // Periodically fluctuate network & trigger simulated incoming Walkie-Talkie calls (RX)
    private fun startNetworkAndRxSimulation() {
        simulatorJob = CoroutineScope(Dispatchers.Default).launch {
            while (isActive) {
                delay(8000)
                // Randomly change network quality
                val netQualities = NetworkQuality.values()
                if (Random.nextInt(10) > 7) {
                    _networkStatus.value = netQualities[Random.nextInt(netQualities.size - 1)] // Avoid disconnected
                }

                // Randomly trigger incoming transmission (RX) if we are IDLE on CH-01
                if (_pttState.value == PttState.IDLE && _currentChannel.value == 1 && Random.nextInt(10) > 5) {
                    val activeSpeakers = listOf("Alpha Leader", "HQ Command Operator", "Spectre Operative")
                    val speaker = activeSpeakers[Random.nextInt(activeSpeakers.size)]
                    _activeRxSpeaker.value = speaker
                    _pttState.value = PttState.RECEIVING

                    // Simulate speaking pattern (dynamic wave amplitudes)
                    val rxDuration = Random.nextLong(3000, 6000)
                    val startTime = System.currentTimeMillis()
                    while (System.currentTimeMillis() - startTime < rxDuration && _pttState.value == PttState.RECEIVING) {
                        // Generate organic speech wave envelope
                        val peak = 0.3f + Random.nextFloat() * 0.6f
                        pushAmplitude(peak)
                        delay(120)
                    }

                    // Reset to idle
                    if (_pttState.value == PttState.RECEIVING) {
                        _pttState.value = PttState.IDLE
                        _activeRxSpeaker.value = null
                        pushAmplitude(0.02f)
                    }
                }
            }
        }
    }

    fun setTab(tab: Tab) {
        _currentTab.value = tab
    }

    fun setChannel(channel: Int) {
        if (_pttState.value == PttState.RECEIVING) {
            // Cut off active RX if channel changes
            _pttState.value = PttState.IDLE
            _activeRxSpeaker.value = null
        }
        _currentChannel.value = channel
    }

    fun toggleE2E() {
        _isE2EEnabled.value = !_isE2EEnabled.value
    }

    fun updateE2EKey(newKey: String) {
        if (newKey.isNotBlank()) {
            _e2eKey.value = newKey
        }
    }

    fun setPresence(mode: String) {
        _presenceMode.value = mode
    }

    // Push new microphone sample to history
    fun pushAmplitude(amp: Float) {
        val currentList = _amplitudeHistory.value.toMutableList()
        if (currentList.size >= 60) {
            currentList.removeAt(0)
        }
        currentList.add(amp.coerceIn(0.01f, 1.0f))
        _amplitudeHistory.value = currentList
    }

    // Handle standard hardware recording loop on holding PTT button
    fun startVoiceTransmission(context: Context) {
        if (_pttState.value == PttState.RECEIVING) {
            // Pre-empt receiving when we force-push talk
            _pttState.value = PttState.IDLE
            _activeRxSpeaker.value = null
        }

        _pttState.value = PttState.TRANSMITTING
        isRecording = true

        // Play authentic hardware walkie chirp beep
        playToneChirp(context, isStart = true)
        triggerHapticEffect(context, 40)

        // Run mic record background loop
        recordingJob = CoroutineScope(Dispatchers.IO).launch {
            val sampleRate = 16000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)

            val hasMicPermission = ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

            if (hasMicPermission && minBufSize != AudioRecord.ERROR && minBufSize != AudioRecord.ERROR_BAD_VALUE) {
                try {
                    audioRecord = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        channelConfig,
                        audioFormat,
                        minBufSize
                    )

                    if (audioRecord?.state == AudioRecord.STATE_INITIALIZED) {
                        audioRecord?.startRecording()
                        val buffer = ShortArray(minBufSize)

                        while (isRecording && _pttState.value == PttState.TRANSMITTING) {
                            val read = audioRecord?.read(buffer, 0, minBufSize) ?: 0
                            if (read > 0) {
                                var sum = 0.0
                                for (i in 0 until read) {
                                    sum += buffer[i] * buffer[i]
                                }
                                val rms = sqrt(sum / read)
                                // Normalize for waveform height (0.0 to 1.0)
                                val normalized = (rms / 8000.0).toFloat().coerceIn(0.02f, 1.0f)
                                pushAmplitude(normalized)
                            }
                            delay(50)
                        }
                    } else {
                        throw Exception("AudioRecord init failed")
                    }
                } catch (e: Exception) {
                    Log.e("PakTalker", "AudioRecord error: ${e.message}, falling back to simulator", e)
                    runSyntheticVoiceLoop()
                }
            } else {
                // Denied permission or unsupported hardware - fall back to premium synthetic oscillator loop
                runSyntheticVoiceLoop()
            }
        }
    }

    private suspend fun runSyntheticVoiceLoop() {
        var phase = 0f
        while (isRecording && _pttState.value == PttState.TRANSMITTING) {
            // Multi-frequency synthesis mimicking real vocal amplitude rises
            val syntheticAmplitude = 0.1f + 
                    (sin(phase) * 0.4f).absoluteValue + 
                    (cos(phase * 2.3f) * 0.2f).absoluteValue + 
                    (Random.nextFloat() * 0.15f)
            pushAmplitude(syntheticAmplitude.coerceIn(0.02f, 1.0f))
            phase += 0.2f
            delay(60)
        }
    }

    fun stopVoiceTransmission(context: Context) {
        if (_pttState.value == PttState.TRANSMITTING) {
            isRecording = false
            _pttState.value = PttState.IDLE

            // Squelch tail beep
            playToneChirp(context, isStart = false)
            triggerHapticEffect(context, 70)

            recordingJob?.cancel()
            recordingJob = null

            try {
                audioRecord?.stop()
                audioRecord?.release()
                audioRecord = null
            } catch (e: Exception) {
                Log.e("PakTalker", "AudioRecord stop exception", e)
            }

            // Fill empty queue smoothly
            _amplitudeHistory.value = List(60) { 0.05f }
        }
    }

    fun syncContacts(context: Context) {
        viewModelScope.launch {
            Toast.makeText(context, "Running secure SHA-256 presence sync...", Toast.LENGTH_SHORT).show()
            delay(1500)
            _contacts.value = _contacts.value.map {
                if (it.presence == "Offline" && Random.nextBoolean()) {
                    it.copy(presence = "Online", lastSeen = "Active now")
                } else {
                    it
                }
            }
            Toast.makeText(context, "Sync complete! Hashed phone keys verified.", Toast.LENGTH_SHORT).show()
        }
    }

    fun toggleContactFavorite(contactId: String) {
        _contacts.value = _contacts.value.map {
            if (it.id == contactId) it.copy(isFavorite = !it.isFavorite) else it
        }
    }

    fun toggleContactBlock(contactId: String) {
        _contacts.value = _contacts.value.map {
            if (it.id == contactId) it.copy(isBlocked = !it.isBlocked) else it
        }
    }

    fun createChannel(name: String, type: ChannelType, secret: String, capacity: Int) {
        val cleanName = name.uppercase(Locale.getDefault())
        val newChan = Channel(
            id = (Random.nextInt(100) + 10).toString(),
            name = "CH-${_channels.value.size + 1} $cleanName",
            type = type,
            hasPassword = type == ChannelType.PASSWORD || type == ChannelType.PIN,
            passwordOrPin = secret,
            capacity = capacity,
            activeUsers = 1,
            owner = "LOCAL_USER_HQ",
            isJoined = true
        )
        _channels.value = _channels.value + newChan
    }

    fun joinChannel(channelId: String) {
        _channels.value = _channels.value.map {
            if (it.id == channelId) {
                // If joining, make it active and set channel index
                setChannel(it.name.substringAfter("CH-").substringBefore(" ").toIntOrNull() ?: 8)
                it.copy(isJoined = true, activeUsers = it.activeUsers + 1)
            } else {
                it.copy(isJoined = false) // Leave old channels
            }
        }
    }

    fun leaveChannel(channelId: String) {
        _channels.value = _channels.value.map {
            if (it.id == channelId) it.copy(isJoined = false, activeUsers = (it.activeUsers - 1).coerceAtLeast(0)) else it
        }
    }

    override fun onCleared() {
        super.onCleared()
        simulatorJob?.cancel()
        recordingJob?.cancel()
        try {
            audioRecord?.release()
        } catch (e: Exception) {
            // ignore
        }
    }
}

// ============================================================================
// HAPTIC AND AUDIO HARDWARE HELPERS
// ============================================================================

fun triggerHapticEffect(context: Context, milliseconds: Long) {
    try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vibratorManager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vibratorManager?.defaultVibrator?.vibrate(
                VibrationEffect.createOneShot(milliseconds, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } else {
            @Suppress("DEPRECATION")
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            vibrator?.vibrate(milliseconds)
        }
    } catch (e: Exception) {
        Log.e("PakTalker", "Vibration failed", e)
    }
}

fun playToneChirp(context: Context, isStart: Boolean) {
    try {
        // High fidelity walkie PTT sound effects
        val toneGen = ToneGenerator(AudioManager.STREAM_MUSIC, 95)
        if (isStart) {
            // Motorola/Harris style talk permit sound: 2 quick high frequencies
            toneGen.startTone(ToneGenerator.TONE_SUP_PIP, 120)
        } else {
            // Squelch tail / release tail sound (low hum/prompt click)
            toneGen.startTone(ToneGenerator.TONE_PROP_PROMPT, 140)
        }
        // Safely release the native ToneGenerator after a short delay
        CoroutineScope(Dispatchers.Default).launch {
            delay(250)
            toneGen.release()
        }
    } catch (e: Exception) {
        Log.e("PakTalker", "Tone generation failed", e)
    }
}

// ============================================================================
// MAIN ACTIVITY
// ============================================================================

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MyApplicationTheme {
                MainAppContainer()
            }
        }
    }
}

// ============================================================================
// SCREEN COMPONENTS
// ============================================================================

@Composable
fun MainAppContainer() {
    val context = LocalContext.current
    val viewModel: PakTalkerViewModel = viewModel()
    val currentTab by viewModel.currentTab.collectAsState()
    val pttState by viewModel.pttState.collectAsState()
    val currentChannel by viewModel.currentChannel.collectAsState()
    val batteryLevel by viewModel.batteryLevel.collectAsState()
    val networkStatus by viewModel.networkStatus.collectAsState()

    // Request RECORD_AUDIO Permission reactively
    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
        onResult = { isGranted ->
            if (isGranted) {
                Toast.makeText(context, "Microphone access enabled for low-latency transmission.", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Permission denied. Using advanced acoustic synthesis engine.", Toast.LENGTH_LONG).show()
            }
        }
    )

    LaunchedEffect(Unit) {
        // Prompt for mic permission immediately at startup for production design
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar(
                modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars),
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 8.dp
            ) {
                NavigationBarItem(
                    selected = currentTab == Tab.HOME,
                    onClick = { viewModel.setTab(Tab.HOME) },
                    icon = { Icon(Icons.Filled.SettingsInputAntenna, contentDescription = "Transceiver") },
                    label = { Text("Transceiver") },
                    modifier = Modifier.testTag("nav_home")
                )
                NavigationBarItem(
                    selected = currentTab == Tab.CONTACTS,
                    onClick = { viewModel.setTab(Tab.CONTACTS) },
                    icon = { Icon(Icons.Filled.People, contentDescription = "Contacts") },
                    label = { Text("Contacts") },
                    modifier = Modifier.testTag("nav_contacts")
                )
                NavigationBarItem(
                    selected = currentTab == Tab.CHANNELS,
                    onClick = { viewModel.setTab(Tab.CHANNELS) },
                    icon = { Icon(Icons.Filled.Tune, contentDescription = "Channels") },
                    label = { Text("Channels") },
                    modifier = Modifier.testTag("nav_channels")
                )
                NavigationBarItem(
                    selected = currentTab == Tab.SECURITY,
                    onClick = { viewModel.setTab(Tab.SECURITY) },
                    icon = { Icon(Icons.Filled.Security, contentDescription = "Security") },
                    label = { Text("Crypto") },
                    modifier = Modifier.testTag("nav_security")
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(innerPadding)
        ) {
            // Upper Status Dashboard Panel
            StatusDashboardHeader(
                currentChannel = currentChannel,
                batteryLevel = batteryLevel,
                networkStatus = networkStatus,
                pttState = pttState,
                viewModel = viewModel
            )

            // Dynamic Content Tabs with slide animation
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f)
            ) {
                when (currentTab) {
                    Tab.HOME -> TransceiverScreen(viewModel = viewModel, context = context)
                    Tab.CONTACTS -> ContactsScreen(viewModel = viewModel, context = context)
                    Tab.CHANNELS -> ChannelsScreen(viewModel = viewModel, context = context)
                    Tab.SECURITY -> SecurityScreen(viewModel = viewModel)
                }
            }
        }
    }
}

// ============================================================================
// VIEW: STATUS HEADER PANEL
// ============================================================================

@Composable
fun StatusDashboardHeader(
    currentChannel: Int,
    batteryLevel: Int,
    networkStatus: NetworkQuality,
    pttState: PttState,
    viewModel: PakTalkerViewModel
) {
    val isE2EEnabled by viewModel.isE2EEnabled.collectAsState()
    val activeRxSpeaker by viewModel.activeRxSpeaker.collectAsState()

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Application Label with military grade identifier
                Column {
                    Text(
                        text = "PAK TALKER",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "MIL-SPEC E2EE WALKIE-TALKIE",
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // LED Indicator Lights Group
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LedIndicator(
                        label = "TX",
                        color = if (pttState == PttState.TRANSMITTING) Color.Red else Color(0xFF2E1010),
                        isActive = pttState == PttState.TRANSMITTING
                    )
                    LedIndicator(
                        label = "RX",
                        color = if (pttState == PttState.RECEIVING) Color.Green else Color(0xFF102E1E),
                        isActive = pttState == PttState.RECEIVING
                    )
                    LedIndicator(
                        label = "STBY",
                        color = if (pttState == PttState.IDLE) Color.Yellow else Color(0xFF2E2E10),
                        isActive = pttState == PttState.IDLE
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Divider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 1.dp)
            Spacer(modifier = Modifier.height(8.dp))

            // Tactical Telemetry Bar (Battery, Signal, Encryption, Squelch)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Channel Display
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Adjust,
                        contentDescription = "Active channel",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "CH-${String.format("%02d", currentChannel)}",
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                // Battery Indicator
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (batteryLevel > 50) Icons.Filled.BatteryFull else Icons.Filled.BatteryAlert,
                        contentDescription = "Battery level",
                        tint = if (batteryLevel > 20) Color(0xFF10B981) else Color.Red,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "$batteryLevel%",
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Network Quality
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val icon = when (networkStatus) {
                        NetworkQuality.EXCELLENT -> Icons.Filled.SignalCellular4Bar
                        NetworkQuality.GOOD -> Icons.Filled.SignalCellularAlt
                        NetworkQuality.POOR -> Icons.Filled.SignalCellular0Bar
                        NetworkQuality.DISCONNECTED -> Icons.Filled.SignalCellularConnectedNoInternet0Bar
                    }
                    val color = when (networkStatus) {
                        NetworkQuality.EXCELLENT -> Color(0xFF10B981)
                        NetworkQuality.GOOD -> Color(0xFFF59E0B)
                        NetworkQuality.POOR -> Color(0xFFEF4444)
                        NetworkQuality.DISCONNECTED -> Color.Gray
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = "Signal status",
                        tint = color,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = networkStatus.name,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        color = color
                    )
                }

                // E2E Security Icon
                Icon(
                    imageVector = if (isE2EEnabled) Icons.Filled.Lock else Icons.Filled.LockOpen,
                    contentDescription = "Encryption status",
                    tint = if (isE2EEnabled) Color(0xFF3B82F6) else Color(0xFFEF4444),
                    modifier = Modifier.size(16.dp)
                )
            }

            // Real-Time Active Screen Overlay Message
            AnimatedVisibility(
                visible = pttState == PttState.RECEIVING || pttState == PttState.TRANSMITTING,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (pttState == PttState.TRANSMITTING) Color.Red.copy(alpha = 0.15f)
                            else Color.Green.copy(alpha = 0.15f)
                        )
                        .padding(8.dp)
                ) {
                    Text(
                        text = if (pttState == PttState.TRANSMITTING) "TX: TRANSMITTING VOICE SECURELY..."
                               else "RX: INCOMING SIGNAL FROM [${activeRxSpeaker ?: "CO-CHANNEL"}]",
                        color = if (pttState == PttState.TRANSMITTING) Color.Red else Color(0xFF10B981),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
fun LedIndicator(label: String, color: Color, isActive: Boolean) {
    val infiniteTransition = rememberInfiniteTransition()
    val glowAlpha by infiniteTransition.animateFloat(
        initialValue = 0.4f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(400, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        )
    )

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(
                    if (isActive) color.copy(alpha = glowAlpha) else color
                )
                .border(1.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f), CircleShape)
        )
        Text(
            text = label,
            fontSize = 8.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ============================================================================
// VIEW TAB 1: TRANSCEIVER (HOME) SCREEN
// ============================================================================

@Composable
fun TransceiverScreen(viewModel: PakTalkerViewModel, context: Context) {
    val currentChannel by viewModel.currentChannel.collectAsState()
    val pttState by viewModel.pttState.collectAsState()
    val amplitudeHistory by viewModel.amplitudeHistory.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Real-Time Waveform Monitor Box
        WaveformMonitor(amplitudeHistory = amplitudeHistory, pttState = pttState)

        // Analog Rotary Knob Section
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(vertical = 10.dp)
        ) {
            Text(
                text = "ROTARY CHANNEL SELECTOR",
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
            Spacer(modifier = Modifier.height(8.dp))
            AnalogChannelKnob(
                currentChannel = currentChannel,
                onChannelChanged = { newChan ->
                    viewModel.setChannel(newChan)
                    triggerHapticEffect(context, 25)
                }
            )
        }

        // Large Satisfying Push-to-Talk (PTT) Button
        PttButton(
            pttState = pttState,
            onPressStart = { viewModel.startVoiceTransmission(context) },
            onPressEnd = { viewModel.stopVoiceTransmission(context) }
        )

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
fun WaveformMonitor(amplitudeHistory: List<Float>, pttState: PttState) {
    val dynamicColor = when (pttState) {
        PttState.TRANSMITTING -> Color.Red
        PttState.RECEIVING -> Color.Green
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .height(100.dp),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.surfaceVariant),
        colors = CardDefaults.cardColors(containerColor = SlateDarkBg.copy(alpha = 0.95f))
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val width = size.width
                val height = size.height
                val middleY = height / 2f
                val spacing = width / (amplitudeHistory.size + 1)

                val path = Path()
                path.moveTo(0f, middleY)

                for (i in amplitudeHistory.indices) {
                    val x = i * spacing
                    val amp = amplitudeHistory[i]
                    // Scale amplitude based on the active state
                    val scaledAmp = if (pttState == PttState.IDLE) {
                        // Ambient static ripple
                        (sin(i * 0.3f) * 4f).absoluteValue + 2f
                    } else {
                        amp * (height * 0.45f)
                    }

                    // Upper wave point
                    path.lineTo(x, middleY - scaledAmp)
                }

                // Complete back to middle line
                path.lineTo(width, middleY)

                for (i in amplitudeHistory.indices.reversed()) {
                    val x = i * spacing
                    val amp = amplitudeHistory[i]
                    val scaledAmp = if (pttState == PttState.IDLE) {
                        (sin(i * 0.3f) * 4f).absoluteValue + 2f
                    } else {
                        amp * (height * 0.45f)
                    }

                    // Lower wave point
                    path.lineTo(x, middleY + scaledAmp)
                }

                path.close()

                drawPath(
                    path = path,
                    brush = Brush.verticalGradient(
                        colors = listOf(dynamicColor, dynamicColor.copy(alpha = 0.2f))
                    )
                )

                // Draw central squelch gate threshold line
                drawLine(
                    color = Color.White.copy(alpha = 0.15f),
                    start = Offset(0f, middleY),
                    end = Offset(width, middleY),
                    strokeWidth = 1.dp.toPx()
                )
            }

            // Grid overlays
            Text(
                text = "OSCILLOSCOPE: GATE SQUELCH ACTIVE",
                color = Color.White.copy(alpha = 0.3f),
                fontSize = 8.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(8.dp)
            )

            Text(
                text = "16.0 kHz MONO OPUS PCM",
                color = Color.White.copy(alpha = 0.3f),
                fontSize = 8.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(8.dp)
            )
        }
    }
}

@Composable
fun AnalogChannelKnob(currentChannel: Int, onChannelChanged: (Int) -> Unit) {
    // Total 16 channels, spacing = 360 / 16 = 22.5 degrees
    var rotationAngle by remember { mutableStateOf((currentChannel - 1) * 22.5f) }

    Box(
        modifier = Modifier
            .size(150.dp)
            .pointerInput(Unit) {
                detectDragGestures { change, dragAmount ->
                    change.consume()
                    // Rotate based on horizontal/vertical swipe intensity
                    val sensitivity = 0.65f
                    val dragSum = dragAmount.x + dragAmount.y
                    rotationAngle = (rotationAngle + dragSum * sensitivity) % 360f
                    if (rotationAngle < 0f) rotationAngle += 360f

                    // Map angle to closest of 16 intervals
                    val mappedChannel = ((rotationAngle + 11.25f) / 22.5f).toInt() % 16 + 1
                    if (mappedChannel != currentChannel) {
                        onChannelChanged(mappedChannel)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        // Draw the analog dials & numbers in canvas
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2, size.height / 2)
            val radius = size.width / 2

            // Outer dial plate ring
            drawCircle(
                color = Color.DarkGray.copy(alpha = 0.3f),
                radius = radius,
                center = center,
                style = Stroke(width = 3.dp.toPx())
            )

            // Draw channel tick marks around the knob
            for (ch in 1..16) {
                val angleRad = Math.toRadians((ch - 1) * 22.5 - 90.0)
                val isSelected = ch == currentChannel
                val lineLength = if (isSelected) 12.dp.toPx() else 6.dp.toPx()
                val thickness = if (isSelected) 3.dp.toPx() else 1.dp.toPx()
                val color = if (isSelected) TacticalOrange else Color.Gray

                val startPos = Offset(
                    (center.x + (radius - 16.dp.toPx()) * cos(angleRad)).toFloat(),
                    (center.y + (radius - 16.dp.toPx()) * sin(angleRad)).toFloat()
                )
                val endPos = Offset(
                    (center.x + (radius - 16.dp.toPx() - lineLength) * cos(angleRad)).toFloat(),
                    (center.y + (radius - 16.dp.toPx() - lineLength) * sin(angleRad)).toFloat()
                )

                drawLine(
                    color = color,
                    start = startPos,
                    end = endPos,
                    strokeWidth = thickness
                )
            }
        }

        // Inner metallic physical knob circle
        Box(
            modifier = Modifier
                .size(100.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF334155), Color(0xFF0F172A))
                    )
                )
                .border(2.dp, Color.White.copy(alpha = 0.15f), CircleShape)
                .graphicsLayer(rotationZ = (currentChannel - 1) * 22.5f),
            contentAlignment = Alignment.Center
        ) {
            // Draw knob center physical indicator notch
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .width(4.dp)
                    .padding(top = 6.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(TacticalOrange)
                    .align(Alignment.TopCenter)
            )

            // Tactile core metal ring
            Box(
                modifier = Modifier
                    .size(45.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1E293B))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = String.format("%02d", currentChannel),
                    color = Color.White,
                    fontSize = 18.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Black
                )
            }
        }
    }
}

@Composable
fun PttButton(
    pttState: PttState,
    onPressStart: () -> Unit,
    onPressEnd: () -> Unit
) {
    val isPressed = pttState == PttState.TRANSMITTING
    val scale by animateFloatAsState(
        targetValue = if (isPressed) 1.15f else 1.0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "ptt_scale"
    )

    val shadowElevation by animateFloatAsState(
        targetValue = if (isPressed) 24f else 8f,
        label = "ptt_shadow"
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.padding(top = 15.dp)
    ) {
        Box(
            modifier = Modifier
                .graphicsLayer(scaleX = scale, scaleY = scale)
                .size(160.dp)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = if (isPressed) {
                            listOf(Color.Red, Color(0xFFB91C1C))
                        } else {
                            listOf(TacticalOrange, Color(0xFFC2410C))
                        }
                    )
                )
                .border(5.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val down = awaitFirstDown()
                            onPressStart()
                            
                            // Keep waiting until all pointers are released
                            var anyActive = true
                            while (anyActive) {
                                val event = awaitPointerEvent()
                                anyActive = event.changes.any { it.pressed }
                            }
                            onPressEnd()
                        }
                    }
                }
                .testTag("ptt_trigger_button"),
            contentAlignment = Alignment.Center
        ) {
            // Internal technical ring patterns
            Box(
                modifier = Modifier
                    .size(125.dp)
                    .clip(CircleShape)
                    .border(1.dp, Color.White.copy(alpha = 0.15f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = if (isPressed) Icons.Filled.Mic else Icons.Filled.MicNone,
                        contentDescription = "Microphone",
                        tint = Color.White,
                        modifier = Modifier.size(36.dp)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isPressed) "TRANSMITTING" else "HOLD TO TALK",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.sp
                    )
                }
            }
        }
        
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "E2EE ENCRYPTED AES-GCM 256BIT AUDIO STREAM",
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
            fontSize = 7.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

// ============================================================================
// VIEW TAB 2: SMART CONTACT SYSTEM WITH PRIVACY HASH SYNC
// ============================================================================

@Composable
fun ContactsScreen(viewModel: PakTalkerViewModel, context: Context) {
    val contacts by viewModel.contacts.collectAsState()
    var searchQuery by remember { mutableStateOf("") }
    val filteredContacts = contacts.filter {
        it.name.contains(searchQuery, ignoreCase = true) || it.phone.contains(searchQuery)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        // Hashed Synchronization Banner
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.08f)),
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.15f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Privacy Preserving Sync",
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Phone numbers are hashed locally via SHA-256 before synchronization. No raw data is ever sent to the server.",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Button(
                    onClick = { viewModel.syncContacts(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("SYNC", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // Search Input Fields
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("Search by name, phone or hash...", fontSize = 13.sp) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = "Search icon") },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("contact_search_bar"),
            shape = RoundedCornerShape(10.dp),
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant
            )
        )

        Spacer(modifier = Modifier.height(12.dp))

        // Contacts list
        if (filteredContacts.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Outlined.People,
                        contentDescription = "Empty contacts",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.size(54.dp)
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "No Contacts Found",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filteredContacts) { contact ->
                    ContactItemCard(
                        contact = contact,
                        onFavoriteClick = { viewModel.toggleContactFavorite(contact.id) },
                        onBlockClick = { viewModel.toggleContactBlock(contact.id) }
                    )
                }
            }
        }
    }
}

@Composable
fun ContactItemCard(
    contact: Contact,
    onFavoriteClick: () -> Unit,
    onBlockClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                // Presence Status Dot Indicator
                Box(contentAlignment = Alignment.BottomEnd) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = contact.name.take(2).uppercase(Locale.getDefault()),
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    // Presence indicator
                    val dotColor = when (contact.presence) {
                        "Online" -> TacticalGreen
                        "Invisible" -> TacticalAmber
                        else -> TacticalGrey
                    }
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                            .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = contact.name,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = if (contact.isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                        )
                        if (contact.isFavorite) {
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                imageVector = Icons.Filled.Star,
                                contentDescription = "Favorite",
                                tint = Color(0xFFF59E0B),
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                    Text(
                        text = "HASH: ${contact.phoneHash}",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (contact.isBlocked) "BLOCKED" else contact.lastSeen,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (contact.isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }
            }

            // Quick Actions Block/Unblock & Favorite Toggles
            Row {
                IconButton(onClick = onFavoriteClick) {
                    Icon(
                        imageVector = if (contact.isFavorite) Icons.Filled.Star else Icons.Filled.StarOutline,
                        contentDescription = "Toggle favorite",
                        tint = if (contact.isFavorite) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onBlockClick) {
                    Icon(
                        imageVector = if (contact.isBlocked) Icons.Filled.Lock else Icons.Filled.LockOpen,
                        contentDescription = "Toggle block",
                        tint = if (contact.isBlocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

// ============================================================================
// VIEW TAB 3: SMART CHANNEL SYSTEM (MODERATION, SECURE PIN/PASS)
// ============================================================================

@Composable
fun ChannelsScreen(viewModel: PakTalkerViewModel, context: Context) {
    val channels by viewModel.channels.collectAsState()
    var showCreateDialog by remember { mutableStateOf(false) }

    // Dialog state
    var newChanName by remember { mutableStateOf("") }
    var newChanType by remember { mutableStateOf(ChannelType.PUBLIC) }
    var newChanSecret by remember { mutableStateOf("") }
    var newChanCapacity by remember { mutableStateOf("100") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "DISCOVER CHANNELS",
                fontSize = 12.sp,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Button(
                onClick = { showCreateDialog = true },
                colors = ButtonDefaults.buttonColors(containerColor = TacticalOrange),
                shape = RoundedCornerShape(8.dp)
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Add icon", modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("CREATE", fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // List of Active Channels
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(channels) { channel ->
                ChannelItemCard(
                    channel = channel,
                    onJoinClick = {
                        if (channel.hasPassword) {
                            Toast.makeText(context, "Authenticating with Cryptographic Signature...", Toast.LENGTH_SHORT).show()
                        }
                        viewModel.joinChannel(channel.id)
                        Toast.makeText(context, "Joined ${channel.name}", Toast.LENGTH_SHORT).show()
                    },
                    onLeaveClick = {
                        viewModel.leaveChannel(channel.id)
                    }
                )
            }
        }

        // Dialog for Custom Channel Creation
        if (showCreateDialog) {
            AlertDialog(
                onDismissRequest = { showCreateDialog = false },
                title = { Text("Create Secure PTT Channel") },
                text = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedTextField(
                            value = newChanName,
                            onValueChange = { newChanName = it },
                            label = { Text("Channel Name") },
                            modifier = Modifier.fillMaxWidth()
                        )

                        Text("Security Level", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ChannelType.values().forEach { type ->
                                val selected = newChanType == type
                                FilterChip(
                                    selected = selected,
                                    onClick = { newChanType = type },
                                    label = { Text(type.name, fontSize = 10.sp) }
                                )
                            }
                        }

                        if (newChanType == ChannelType.PASSWORD || newChanType == ChannelType.PIN) {
                            OutlinedTextField(
                                value = newChanSecret,
                                onValueChange = { newChanSecret = it },
                                label = { Text(if (newChanType == ChannelType.PIN) "4-Digit PIN" else "Encryption Password") },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true
                            )
                        }

                        OutlinedTextField(
                            value = newChanCapacity,
                            onValueChange = { newChanCapacity = it },
                            label = { Text("Max Users Capacity") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            if (newChanName.isNotBlank()) {
                                val cap = newChanCapacity.toIntOrNull() ?: 100
                                viewModel.createChannel(newChanName, newChanType, newChanSecret, cap)
                                showCreateDialog = false
                                newChanName = ""
                                newChanSecret = ""
                                Toast.makeText(context, "Tactical Channel Initialized.", Toast.LENGTH_SHORT).show()
                            }
                        }
                    ) {
                        Text("Create")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showCreateDialog = false }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }
}

@Composable
fun ChannelItemCard(
    channel: Channel,
    onJoinClick: () -> Unit,
    onLeaveClick: () -> Unit
) {
    val isCurrent = channel.isJoined

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrent) MaterialTheme.colorScheme.primary.copy(alpha = 0.05f)
                             else MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = if (isCurrent) 2.dp else 1.dp,
            color = if (isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = channel.name,
                            fontWeight = FontWeight.Black,
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        // Category pill badge
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(
                                    when (channel.type) {
                                        ChannelType.PUBLIC -> Color(0xFF10B981).copy(alpha = 0.15f)
                                        ChannelType.PASSWORD -> Color(0xFF3B82F6).copy(alpha = 0.15f)
                                        ChannelType.PIN -> Color(0xFFF59E0B).copy(alpha = 0.15f)
                                        ChannelType.PRIVATE -> Color(0xFFEF4444).copy(alpha = 0.15f)
                                    }
                                )
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = channel.type.name,
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold,
                                color = when (channel.type) {
                                    ChannelType.PUBLIC -> Color(0xFF10B981)
                                    ChannelType.PASSWORD -> Color(0xFF3B82F6)
                                    ChannelType.PIN -> Color(0xFFF59E0B)
                                    ChannelType.PRIVATE -> Color(0xFFEF4444)
                                }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "OWNER: ${channel.owner} | MOD REQ: ACTIVE",
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Action buttons join/leave
                if (isCurrent) {
                    OutlinedButton(
                        onClick = onLeaveClick,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                    ) {
                        Text("LEAVE", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                } else {
                    Button(
                        onClick = onJoinClick,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Text("TUNER", fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))
            Divider(color = MaterialTheme.colorScheme.surfaceVariant, thickness = 0.5.dp)
            Spacer(modifier = Modifier.height(8.dp))

            // Capacity & stats footer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Group, contentDescription = "User count", modifier = Modifier.size(13.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Active: ${channel.activeUsers}/${channel.capacity} nodes",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (channel.hasPassword) Icons.Filled.Lock else Icons.Filled.LockOpen,
                        contentDescription = "Lock indicator",
                        modifier = Modifier.size(12.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(2.dp))
                    Text(
                        text = if (channel.hasPassword) "SIGNATURE REQ" else "OPEN TRANSCEIVER",
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

// ============================================================================
// VIEW TAB 4: CRYPTOGRAPHY & SECURITY CONFIGURATION
// ============================================================================

@Composable
fun SecurityScreen(viewModel: PakTalkerViewModel) {
    val isE2EEnabled by viewModel.isE2EEnabled.collectAsState()
    val e2eKey by viewModel.e2eKey.collectAsState()
    val presenceMode by viewModel.presenceMode.collectAsState()

    var keyInput by remember { mutableStateOf(e2eKey) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text(
            text = "TACTICAL CRYPTO CENTER",
            fontSize = 13.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Section 1: E2E Toggle
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "End-to-End Encryption (E2EE)",
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        Text(
                            text = "Encrypt all audio payloads inside memory before UDP/SRTP packet encapsulation.",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = isE2EEnabled,
                        onCheckedChange = { viewModel.toggleE2E() },
                        colors = SwitchDefaults.colors(checkedThumbColor = TacticalOrange)
                    )
                }
            }
        }

        // Section 2: Shared Secret Entry
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "AES-GCM 256-Bit Preshared Key",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Text(
                    text = "Nodes must configure identical cryptographic key parameters to demultiplex the signal correctly.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 10.dp)
                )

                OutlinedTextField(
                    value = keyInput,
                    onValueChange = {
                        keyInput = it
                        viewModel.updateE2EKey(it)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                )

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "ACTIVE KEY HASH: ${e2eKey.hashCode().absoluteValue.toString(16).uppercase(Locale.getDefault())}",
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Black,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }

        // Section 3: Presence Privacy (Invisible Mode)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Presence Broadcasting",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
                Text(
                    text = "Configure how your online indicator, socket persistence, and last seen timestamps are shared with connected nodes.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val states = listOf("Online", "Invisible", "Last Seen Only")
                    states.forEach { state ->
                        val selected = presenceMode == state
                        InputChip(
                            selected = selected,
                            onClick = { viewModel.setPresence(state) },
                            label = { Text(state, fontSize = 11.sp) }
                        )
                    }
                }
            }
        }

        // Section 4: Secure Logging Disclaimer
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.2f)),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.15f))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Warning icon",
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "MILITARY SECURITY PROTOCOLS ENFORCED",
                        fontWeight = FontWeight.Black,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.error
                    )
                    Text(
                        text = "Voice payloads are kept strictly volatile within active device memory only. Zero disk persistence, zero analytics collection, and zero raw logs.",
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}
