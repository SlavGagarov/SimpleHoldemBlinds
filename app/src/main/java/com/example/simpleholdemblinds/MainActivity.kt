package com.example.simpleholdemblinds

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlin.math.PI
import kotlin.math.sin
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.min

// =============================================================================
// COLORS
// =============================================================================

private val Accent = Color(0xFFFFC400)
private val WarnRed = Color(0xFFFF5252)
private val GoodGreen = Color(0xFF00E676)
private val CardBg = Color(0xFF1A1A1A)
private val Muted = Color(0xFF9E9E9E)

// =============================================================================
// DATA MODELS
// =============================================================================

/** A blind level defined by its big blind. The small blind is always half. */
data class BlindLevel(val bigBlind: Long) {
    val smallBlind: Long get() = bigBlind / 2
    val label: String get() = "$smallBlind / $bigBlind"
}

enum class Screen { SETUP, TIMER }

const val DEFAULT_MINUTES = 15

fun defaultLevels(): List<BlindLevel> = listOf(
    BlindLevel(200),   // 100 / 200
    BlindLevel(400),   // 200 / 400
    BlindLevel(800)    // 400 / 800
)

/** Level at [index]; past the last defined level, blinds double each level. */
fun levelAt(levels: List<BlindLevel>, index: Int): BlindLevel {
    if (levels.isEmpty()) return BlindLevel(200)
    if (index < levels.size) return levels[index]
    val doublings = (index - (levels.size - 1)).coerceIn(0, 30)
    val factor = 1L shl doublings
    return BlindLevel(levels.last().bigBlind * factor)
}

// =============================================================================
// STORAGE HELPER (SharedPreferences + org.json)
// =============================================================================

class StorageHelper(context: Context) {
    private val prefs =
        context.applicationContext.getSharedPreferences("blinds_timer_prefs", Context.MODE_PRIVATE)

    fun loadMinutes(): Int =
        prefs.getInt(KEY_MINUTES, DEFAULT_MINUTES).coerceIn(1, 180)

    fun loadLevels(): List<BlindLevel> {
        val raw = prefs.getString(KEY_LEVELS, null) ?: return defaultLevels()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<BlindLevel>()
            for (i in 0 until arr.length()) {
                val bb = arr.getJSONObject(i).getLong("bb")
                if (bb >= 2) list.add(BlindLevel(bb))
            }
            if (list.isEmpty()) defaultLevels() else list
        } catch (e: Exception) {
            defaultLevels()
        }
    }

    fun save(minutes: Int, levels: List<BlindLevel>) {
        val arr = JSONArray()
        levels.forEach { arr.put(JSONObject().put("bb", it.bigBlind)) }
        prefs.edit()
            .putInt(KEY_MINUTES, minutes)
            .putString(KEY_LEVELS, arr.toString())
            .apply()
    }

    private companion object {
        const val KEY_MINUTES = "level_minutes"
        const val KEY_LEVELS = "blind_levels"
    }
}

// =============================================================================
// SOUND HELPER (ToneGenerator, no assets)
// =============================================================================

class SoundPlayer {
    private val sampleRate = 44100
    private var track: AudioTrack? = null

    private val warningSamples: ShortArray = concat(
        tone(880.0, 130, 0.6),
        silence(90),
        tone(880.0, 130, 0.6)
    )

    private val blindsUpSamples: ShortArray = concat(
        tone(523.25, 180, 0.95),   // C5
        silence(40),
        tone(659.25, 180, 0.95),   // E5
        silence(40),
        tone(783.99, 180, 0.95),   // G5
        silence(40),
        tone(1046.5, 700, 1.0)     // C6 held
    )

    /** Short double-beep. */
    fun playWarning() = play(warningSamples)

    /** Louder, longer ascending triple chime with a held final note. */
    fun playBlindsUp() = play(blindsUpSamples)

    private fun play(samples: ShortArray) {
        try {
            stopCurrent()
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            t.write(samples, 0, samples.size)
            t.play()
            track = t
        } catch (_: Exception) {
        }
    }

    private fun stopCurrent() {
        try {
            track?.stop()
        } catch (_: Exception) {
        }
        try {
            track?.release()
        } catch (_: Exception) {
        }
        track = null
    }

    fun release() = stopCurrent()

    // ---- Synthesis ----------------------------------------------------------

    private fun tone(freq: Double, ms: Int, amplitude: Double): ShortArray {
        val n = sampleRate * ms / 1000
        val fade = minOf(n / 2, sampleRate * 8 / 1000)
        return ShortArray(n) { i ->
            val t = i.toDouble() / sampleRate
            var env = 1.0
            if (i < fade) env = i.toDouble() / fade
            else if (i > n - fade) env = (n - i).toDouble() / fade
            val s = sin(2 * PI * freq * t) + 0.35 * sin(4 * PI * freq * t)
            ((s / 1.35) * env * amplitude * Short.MAX_VALUE).toInt().toShort()
        }
    }

    private fun silence(ms: Int): ShortArray = ShortArray(sampleRate * ms / 1000)

    private fun concat(vararg parts: ShortArray): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var pos = 0
        for (p in parts) {
            p.copyInto(out, pos)
            pos += p.size
        }
        return out
    }
}

// =============================================================================
// VIEW MODEL (all app + timer state)
// =============================================================================

class TimerViewModel(app: Application) : AndroidViewModel(app) {
    private val storage = StorageHelper(app)
    private val sound = SoundPlayer()
    private val handler = Handler(Looper.getMainLooper())

    // Setup state
    val levels = mutableStateListOf<BlindLevel>()
    var levelMinutes by mutableIntStateOf(DEFAULT_MINUTES); private set

    // Navigation
    var screen by mutableStateOf(Screen.SETUP); private set

    // Timer state
    var levelIndex by mutableIntStateOf(0); private set
    var remainingSeconds by mutableIntStateOf(DEFAULT_MINUTES * 60); private set
    var running by mutableStateOf(false); private set
    var blindsUpFlash by mutableStateOf(false); private set

    private var warned = false
    private var endAtMs = 0L

    val durationSeconds: Int get() = levelMinutes * 60

    val inProgress: Boolean
        get() = running || levelIndex > 0 || remainingSeconds < durationSeconds

    init {
        levelMinutes = storage.loadMinutes()
        levels.addAll(storage.loadLevels())
        remainingSeconds = durationSeconds
    }

    // ---- Setup actions ------------------------------------------------------

    private fun persist() = storage.save(levelMinutes, levels.toList())

    fun setMinutes(value: Int) {
        levelMinutes = value.coerceIn(1, 180)
        persist()
    }

    /** Double the last level (used to pre-fill the Add Level dialog). */
    fun suggestedNextLevel(): BlindLevel =
        if (levels.isEmpty()) BlindLevel(200) else levelAt(levels, levels.size)

    fun addLevel(level: BlindLevel) {
        levels.add(level); persist()
    }

    fun updateLevel(index: Int, level: BlindLevel) {
        if (index in levels.indices) {
            levels[index] = level; persist()
        }
    }

    fun deleteLevel(index: Int): Boolean {
        if (levels.size <= 1 || index !in levels.indices) return false
        levels.removeAt(index); persist()
        return true
    }

    fun resetDefaults() {
        levelMinutes = DEFAULT_MINUTES
        levels.clear()
        levels.addAll(defaultLevels())
        persist()
    }

    // ---- Timer actions ------------------------------------------------------

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val msLeft = endAtMs - SystemClock.elapsedRealtime()
            val secs = ceil(msLeft / 1000.0).toInt()
            if (secs <= 0) {
                advanceLevel(byTimer = true)
            } else {
                if (secs != remainingSeconds) remainingSeconds = secs
                if (!warned && durationSeconds > 30 && secs <= 30) {
                    warned = true
                    sound.playWarning()
                }
            }
            handler.postDelayed(this, 200)
        }
    }

    private val clearFlashRunnable = Runnable { blindsUpFlash = false }

    fun startGame() {
        pause()
        levelIndex = 0
        remainingSeconds = durationSeconds
        warned = false
        blindsUpFlash = false
        persist()
        screen = Screen.TIMER
    }

    fun exitToSetup() {
        pause()
        handler.removeCallbacks(clearFlashRunnable)
        blindsUpFlash = false
        screen = Screen.SETUP
    }

    fun togglePlayPause() = if (running) pause() else start()

    fun start() {
        if (running) return
        endAtMs = SystemClock.elapsedRealtime() + remainingSeconds * 1000L
        running = true
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    fun pause() {
        if (!running) return
        handler.removeCallbacks(tickRunnable)
        val secs = ceil((endAtMs - SystemClock.elapsedRealtime()) / 1000.0).toInt()
        remainingSeconds = secs.coerceIn(1, durationSeconds)
        running = false
    }

    private fun restartClockIfRunning() {
        if (running) endAtMs = SystemClock.elapsedRealtime() + durationSeconds * 1000L
    }

    private fun advanceLevel(byTimer: Boolean) {
        levelIndex++
        remainingSeconds = durationSeconds
        warned = false
        restartClockIfRunning()
        handler.removeCallbacks(clearFlashRunnable)
        if (byTimer) {
            sound.playBlindsUp()
            blindsUpFlash = true
            handler.postDelayed(clearFlashRunnable, 4000)
        } else {
            blindsUpFlash = false
        }
    }

    fun nextLevel() = advanceLevel(byTimer = false)

    fun previousLevel() {
        if (levelIndex == 0) return
        levelIndex--
        remainingSeconds = durationSeconds
        warned = false
        blindsUpFlash = false
        restartClockIfRunning()
    }

    fun resetLevel() {
        remainingSeconds = durationSeconds
        warned = false
        blindsUpFlash = false
        restartClockIfRunning()
    }

    override fun onCleared() {
        handler.removeCallbacksAndMessages(null)
        sound.release()
        super.onCleared()
    }
}

// =============================================================================
// ACTIVITY
// =============================================================================

class MainActivity : ComponentActivity() {
    private val viewModel: TimerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Pause on lock / background. Timer stays paused on return.
        lifecycle.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && !isChangingConfigurations) {
                viewModel.pause()
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        })

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Accent,
                    onPrimary = Color.Black,
                    secondary = Accent,
                    background = Color.Black,
                    surface = Color(0xFF121212),
                    onBackground = Color.White,
                    onSurface = Color.White,
                    error = WarnRed
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    when (viewModel.screen) {
                        Screen.SETUP -> SetupScreen(viewModel)
                        Screen.TIMER -> TimerScreen(viewModel)
                    }
                }
            }
        }
    }
}

// =============================================================================
// SETUP SCREEN
// =============================================================================

@Composable
fun SetupScreen(vm: TimerViewModel) {
    // editIndex: null = no dialog, -1 = add, >=0 = editing that index
    var editIndex by remember { mutableStateOf<Int?>(null) }
    var showReset by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "BLINDS TIMER",
                modifier = Modifier.weight(1f),
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp
            )
            TextButton(onClick = { showReset = true }) { Text("RESET") }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item { SectionLabel("LEVEL DURATION") }
            item { DurationCard(vm) }
            item {
                Spacer(Modifier.height(8.dp))
                SectionLabel("BLIND LEVELS  (SB / BB)")
            }
            itemsIndexed(vm.levels) { index, level ->
                LevelRow(
                    index = index,
                    level = level,
                    onEdit = { editIndex = index },
                    onDelete = {
                        message = if (vm.deleteLevel(index)) null
                        else "At least one level is required."
                    }
                )
            }
            item {
                OutlinedButton(
                    onClick = { editIndex = -1 },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    border = BorderStroke(1.dp, Accent)
                ) {
                    Text("+ ADD LEVEL", color = Accent, fontWeight = FontWeight.Bold)
                }
            }
            item {
                Text(
                    "After the last level, blinds double automatically (next: ${vm.suggestedNextLevel().label}).",
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    color = Muted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
            if (message != null) {
                item {
                    Text(
                        message!!,
                        color = WarnRed,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        Button(
            onClick = { vm.startGame() },
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .height(64.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black)
        ) {
            Text("START", fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 3.sp)
        }
    }

    // Add / edit dialog (Add is pre-filled with double the last level)
    editIndex?.let { idx ->
        val initial = if (idx >= 0 && idx < vm.levels.size) vm.levels[idx] else vm.suggestedNextLevel()
        LevelDialog(
            title = if (idx >= 0) "Edit level ${idx + 1}" else "Add level ${vm.levels.size + 1}",
            initial = initial,
            onDismiss = { editIndex = null },
            onConfirm = { level ->
                if (idx >= 0) vm.updateLevel(idx, level) else vm.addLevel(level)
                message = null
                editIndex = null
            }
        )
    }

    if (showReset) {
        AlertDialog(
            onDismissRequest = { showReset = false },
            title = { Text("Reset to defaults?") },
            text = { Text("This restores 100/200, 200/400, 400/800 and a 15 minute level duration.") },
            confirmButton = {
                TextButton(onClick = { vm.resetDefaults(); showReset = false }) { Text("Reset") }
            },
            dismissButton = {
                TextButton(onClick = { showReset = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        color = Muted,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.5.sp,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp)
    )
}

@Composable
private fun DurationCard(vm: TimerViewModel) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                FilledTonalButton(
                    onClick = { vm.setMinutes(vm.levelMinutes - 1) },
                    enabled = vm.levelMinutes > 1,
                    modifier = Modifier.size(56.dp),
                    contentPadding = PaddingValues(0.dp)
                ) { Text("−", fontSize = 28.sp) }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${vm.levelMinutes}", fontSize = 48.sp, fontWeight = FontWeight.ExtraBold)
                    Text("minutes per level", color = Muted)
                }

                FilledTonalButton(
                    onClick = { vm.setMinutes(vm.levelMinutes + 1) },
                    enabled = vm.levelMinutes < 180,
                    modifier = Modifier.size(56.dp),
                    contentPadding = PaddingValues(0.dp)
                ) { Text("+", fontSize = 28.sp) }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(10, 15, 20, 30).forEach { p ->
                    FilterChip(
                        selected = vm.levelMinutes == p,
                        onClick = { vm.setMinutes(p) },
                        label = { Text("$p min") }
                    )
                }
            }
        }
    }
}

@Composable
private fun LevelRow(
    index: Int,
    level: BlindLevel,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = CardBg),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEdit() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .background(Color(0x22FFFFFF), RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) { Text("${index + 1}", fontWeight = FontWeight.Bold, fontSize = 14.sp) }

            Text(
                level.label,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
            )

            IconButton(onClick = onDelete, modifier = Modifier.size(44.dp)) {
                Text("✕", color = WarnRed, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
        }
    }
}

/** Single-input dialog: enter the big blind; the small blind is always half. */
@Composable
private fun LevelDialog(
    title: String,
    initial: BlindLevel,
    onDismiss: () -> Unit,
    onConfirm: (BlindLevel) -> Unit
) {
    var bb by remember { mutableStateOf(initial.bigBlind.toString()) }
    var error by remember { mutableStateOf<String?>(null) }

    val parsed = bb.toLongOrNull()
    val preview = if (parsed != null && parsed >= 2) "Small blind: ${parsed / 2}" else " "

    fun submit() {
        val b = bb.toLongOrNull()
        when {
            b == null || b < 2 -> error = "Enter a big blind of 2 or more."
            b % 2L != 0L -> error = "Big blind must be an even number."
            else -> onConfirm(BlindLevel(b))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = bb,
                    onValueChange = { v ->
                        bb = v.filter { it.isDigit() }.take(12)
                        error = null
                    },
                    label = { Text("Big blind") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                )
                Text(preview, color = Accent, fontWeight = FontWeight.SemiBold)
                if (error != null) Text(error!!, color = WarnRed)
            }
        },
        confirmButton = { TextButton(onClick = { submit() }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// =============================================================================
// TIMER SCREEN
// =============================================================================

@Composable
fun TimerScreen(vm: TimerViewModel) {
    val activity = LocalContext.current as Activity
    var showLeave by remember { mutableStateOf(false) }

    // Screen-on flag follows the running state; always cleared on leaving.
    LaunchedEffect(vm.running) {
        if (vm.running) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    fun requestExit() {
        if (vm.inProgress) showLeave = true else vm.exitToSetup()
    }

    BackHandler { requestExit() }

    val current = levelAt(vm.levels, vm.levelIndex)
    val next = levelAt(vm.levels, vm.levelIndex + 1)
    val nextIsAuto = vm.levelIndex + 1 >= vm.levels.size
    val inWarningZone = vm.durationSeconds > 30 && vm.remainingSeconds <= 30

    val timerColor = when {
        vm.blindsUpFlash -> GoodGreen
        inWarningZone -> WarnRed
        else -> Color.White
    }
    val status = when {
        vm.blindsUpFlash -> "BLINDS UP!"
        vm.running -> " "
        vm.inProgress -> "PAUSED"
        else -> "READY"
    }
    val progress = if (vm.durationSeconds == 0) 0f
    else (1f - vm.remainingSeconds.toFloat() / vm.durationSeconds).coerceIn(0f, 1f)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        // Top bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = { requestExit() }) {
                Text("‹ SETUP", color = Color(0xB3FFFFFF), fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.weight(1f))
            Box(
                modifier = Modifier
                    .background(Color(0x1FFFFFFF), RoundedCornerShape(20.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    "LEVEL ${vm.levelIndex + 1}",
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.5.sp,
                    fontSize = 16.sp
                )
            }
        }

        // Main display
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            val w = maxWidth.value
            val h = maxHeight.value
            val timerSize = min(w / 3.1f, h / 3.0f).sp
            val blindsSize = min(w / 5.6f, h / 5.5f).sp
            val nextSize = min(w / 9.5f, h / 11f).sp
            val smallLabel = min(w / 20f, h / 20f).coerceIn(12f, 22f).sp

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    formatTime(vm.remainingSeconds),
                    fontSize = timerSize,
                    fontWeight = FontWeight.ExtraBold,
                    fontFamily = FontFamily.Monospace,
                    color = timerColor,
                    maxLines = 1
                )
                Text(
                    status,
                    fontSize = smallLabel,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 4.sp,
                    color = if (vm.blindsUpFlash) GoodGreen else Muted
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    "CURRENT BLINDS",
                    fontSize = smallLabel,
                    letterSpacing = 3.sp,
                    color = Muted,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    current.label,
                    fontSize = blindsSize,
                    fontWeight = FontWeight.Black,
                    color = Accent,
                    maxLines = 1
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        "NEXT  ",
                        fontSize = smallLabel,
                        letterSpacing = 2.sp,
                        color = Muted,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        next.label,
                        fontSize = nextSize,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1
                    )
                    if (nextIsAuto) {
                        Text(
                            "  (x2)",
                            fontSize = smallLabel,
                            color = Muted,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        // Progress
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp),
            color = if (inWarningZone) WarnRed else Accent,
            trackColor = Color(0x1FFFFFFF)
        )
        Spacer(Modifier.height(12.dp))

        // Controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(
                onClick = { vm.previousLevel() },
                enabled = vm.levelIndex > 0,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
                contentPadding = PaddingValues(0.dp)
            ) { Text("PREV", fontWeight = FontWeight.Bold, fontSize = 14.sp) }

            FilledTonalButton(
                onClick = { vm.resetLevel() },
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
                contentPadding = PaddingValues(0.dp)
            ) { Text("RESET", fontWeight = FontWeight.Bold, fontSize = 14.sp) }

            Button(
                onClick = { vm.togglePlayPause() },
                modifier = Modifier
                    .weight(1.5f)
                    .height(80.dp),
                shape = RoundedCornerShape(20.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Accent, contentColor = Color.Black),
                contentPadding = PaddingValues(0.dp)
            ) {
                Text(
                    if (vm.running) "PAUSE" else "PLAY",
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 20.sp,
                    letterSpacing = 1.sp
                )
            }

            FilledTonalButton(
                onClick = { vm.nextLevel() },
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp),
                contentPadding = PaddingValues(0.dp)
            ) { Text("NEXT", fontWeight = FontWeight.Bold, fontSize = 14.sp) }
        }
    }

    if (showLeave) {
        AlertDialog(
            onDismissRequest = { showLeave = false },
            title = { Text("Leave game?") },
            text = { Text("A game is in progress. Going back to setup will end it and reset the timer.") },
            confirmButton = {
                TextButton(onClick = { showLeave = false; vm.exitToSetup() }) { Text("Leave") }
            },
            dismissButton = {
                TextButton(onClick = { showLeave = false }) { Text("Stay") }
            }
        )
    }
}

private fun formatTime(totalSeconds: Int): String {
    val m = totalSeconds / 60
    val s = totalSeconds % 60
    return "%02d:%02d".format(m, s)
}