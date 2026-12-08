
package com.ironwake.alarm

import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONArray
import java.util.Locale
import kotlin.math.sqrt
import kotlin.random.Random

private val IRON_GREEN = Color(0xFF10B981)
private val IRON_RED = Color(0xFFF43F5E)
private val IRON_BLUE = Color(0xFF38BDF8)
private val IRON_BG = Color(0xFF020617)
private val IRON_CARD = Color(0xFF0F172A)

// ================================================================
// MAIN ACTIVITY
// ================================================================

class AlarmLockActivity :
    ComponentActivity(),
    SensorEventListener {

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null

    private var shakeCountState = mutableIntStateOf(0)
    private var gForceState = mutableFloatStateOf(1.0f)

    private var lastShakeTs = 0L
    private var isShakeMissionActive = false

    private var previousX: Float? = null
    private var previousY: Float? = null
    private var previousZ: Float? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        window.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )

        sensorManager = getSystemService(
            Context.SENSOR_SERVICE
        ) as SensorManager

        accelerometer = sensorManager?.getDefaultSensor(
            Sensor.TYPE_ACCELEROMETER
        )

        val alarm = AlarmState.activeAlarm ?: AlarmItem(
            id = 1001,
            hour = 7,
            minute = 0,
            label = "IRONWAKE",
            missions = listOf("typing", "shake"),
            difficulty = "normal"
        )

        setContent {

            MaterialTheme {

                IronWakeLockScreenUI(
                    alarm = alarm,

                    shakeCount = shakeCountState.intValue,
                    gForce = gForceState.floatValue,

                    onShakeActiveChanged = { active ->

                        isShakeMissionActive = active

                        if (active) {
                            shakeCountState.intValue = 0
                            previousX = null
                            previousY = null
                            previousZ = null
                        }
                    },

                    onManualShakeTap = {
                        shakeCountState.intValue++
                    },

                    onStartMissions = {
                        sendServiceAction(
                            AlarmForegroundService.ACTION_PAUSE_FOR_MISSION
                        )
                    },

                    onTypingInactivity = {
                        sendServiceAction(
                            AlarmForegroundService.ACTION_RESUME_ESCALATED
                        )
                    },

                    onTypingResumed = {
                        sendServiceAction(
                            AlarmForegroundService.ACTION_PAUSE_FOR_MISSION
                        )
                    },

                    onMissionTimeoutReRing = {
                        sendServiceAction(
                            AlarmForegroundService.ACTION_RESUME_ESCALATED
                        )
                    },

                    onAllMissionsSolved = {
                        dismissAlarm()
                    },

                    onStopAlarm = {
                        dismissAlarm()
                    }
                )
            }
        }
    }

    // ============================================================
    // SENSOR
    // ============================================================

    override fun onResume() {
        super.onResume()

        accelerometer?.let {
            sensorManager?.registerListener(
                this,
                it,
                SensorManager.SENSOR_DELAY_GAME
            )
        }
    }

    override fun onPause() {
        super.onPause()

        sensorManager?.unregisterListener(this)
    }

    override fun onDestroy() {
        sensorManager?.unregisterListener(this)
        super.onDestroy()
    }

    override fun onSensorChanged(event: SensorEvent?) {

        if (!isShakeMissionActive || event == null) {
            return
        }

        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]

        val magnitude = sqrt(x * x + y * y + z * z)

        gForceState.floatValue =
            magnitude / SensorManager.GRAVITY_EARTH

        val oldX = previousX
        val oldY = previousY
        val oldZ = previousZ

        previousX = x
        previousY = y
        previousZ = z

        if (oldX == null || oldY == null || oldZ == null) {
            return
        }

        // Detect gentle phone movement instead of demanding
        // vigorous shaking.

        val deltaX = x - oldX
        val deltaY = y - oldY
        val deltaZ = z - oldZ

        val movement = sqrt(
            deltaX * deltaX +
                deltaY * deltaY +
                deltaZ * deltaZ
        ) / SensorManager.GRAVITY_EARTH

        val now = System.currentTimeMillis()

        if (
            movement > 0.20f &&
            now - lastShakeTs > 650L
        ) {
            lastShakeTs = now
            shakeCountState.intValue++
        }
    }

    override fun onAccuracyChanged(
        sensor: Sensor?,
        accuracy: Int
    ) {
    }

    // ============================================================
    // SERVICE CONTROL
    // ============================================================

    private fun sendServiceAction(action: String) {

        val intent = Intent(
            this,
            AlarmForegroundService::class.java
        ).apply {
            this.action = action
        }

        startService(intent)
    }

    private fun dismissAlarm() {

        // Clear synchronously before finishing the Activity.
        AlarmState.isRinging = false

        AlarmState.isSirenPausedForMission = false

        sendServiceAction(
            AlarmForegroundService.ACTION_DISMISS_COMPLETE
        )

        finish()
    }
}

// ================================================================
// CUSTOM TYPING PHRASES
// Uses the same storage key as TypingPhraseStorage in AlarmCore.
// ================================================================

private val DEFAULT_TYPING_SENTENCES = listOf(
    "I am awake and in full control of my day.",
    "Discipline beats comfort every single morning.",
    "No snooze no excuses I am getting up right now.",
    "Wake up stand up and dominate today.",
    "Success starts the exact second the alarm rings."
)

private fun loadTypingSentences(
    context: Context
): List<String> {

    val preferences = context.getSharedPreferences(
        "ironwake_native_prefs",
        Context.MODE_PRIVATE
    )

    val raw = preferences.getString(
        "custom_typing_phrases",
        null
    )

    val custom = try {

        val array = JSONArray(raw ?: "[]")

        (0 until array.length())
            .map { array.optString(it).trim() }
            .filter { it.isNotBlank() }

    } catch (_: Exception) {
        emptyList()
    }

    return (
        DEFAULT_TYPING_SENTENCES + custom
    ).distinct()
}

// ================================================================
// MAIN MISSION UI
// ================================================================

@Composable
private fun IronWakeLockScreenUI(
    alarm: AlarmItem,
    shakeCount: Int,
    gForce: Float,

    onShakeActiveChanged: (Boolean) -> Unit,
    onManualShakeTap: () -> Unit,

    onStartMissions: () -> Unit,

    onTypingInactivity: () -> Unit,
    onTypingResumed: () -> Unit,

    onMissionTimeoutReRing: () -> Unit,
    onAllMissionsSolved: () -> Unit,
    onStopAlarm: () -> Unit
) {

    var phase by remember {
        mutableStateOf("ringing")
    }

    var missionIdx by remember {
        mutableIntStateOf(0)
    }

    var timeLeft by remember {
        mutableIntStateOf(alarm.timeoutSec)
    }

    var failedOnce by remember {
        mutableStateOf(false)
    }

    var showStopConfirmation by remember {
        mutableStateOf(false)
    }

    val missions = remember(alarm) {
        alarm.missions
            .map { it.lowercase() }
            .filter {
                it in listOf("typing", "shake", "math")
            }
            .ifEmpty {
                listOf("typing")
            }
    }

    val currentMission = missions.getOrElse(missionIdx) {
        "typing"
    }

    val isTypingMission = currentMission == "typing"

    val targetShakes = when (alarm.difficulty.lowercase()) {
        "easy" -> 4
        "insane" -> 8
        else -> 6
    }

    val targetSentences = when (alarm.difficulty.lowercase()) {
        "easy" -> 1
        "insane" -> 3
        else -> 2
    }

    val mathQuestions = when (alarm.difficulty.lowercase()) {
        "easy" -> 2
        "insane" -> 5
        else -> 3
    }

    // Activate the motion sensor only during its mission.
    LaunchedEffect(phase, currentMission) {
        onShakeActiveChanged(
            phase == "mission" && currentMission == "shake"
        )
    }

    // Typing has no overall countdown.
    // Other missions retain their configured timeout.
    LaunchedEffect(phase, missionIdx, currentMission) {

        if (
            phase == "mission" &&
            !isTypingMission
        ) {

            timeLeft = alarm.timeoutSec.coerceAtLeast(5)

            while (
                timeLeft > 0 &&
                phase == "mission"
            ) {
                delay(1000L)
                timeLeft--
            }

            if (
                timeLeft <= 0 &&
                phase == "mission"
            ) {

                failedOnce = true
                phase = "ringing"

                onMissionTimeoutReRing()
            }
        }
    }

    fun advanceMission() {

        if (missionIdx + 1 < missions.size) {
            missionIdx++
        } else {
            onAllMissionsSolved()
        }
    }

    val backgroundColor = if (
        phase == "ringing"
    ) {
        Color(0xFF7F1D1D)
    } else {
        IRON_BG
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(backgroundColor)
            .systemBarsPadding()
            .imePadding()
            .padding(16.dp)
    ) {

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {

            if (phase == "ringing") {

                // =================================================
                // RINGING SCREEN
                // =================================================

                Surface(
                    color = IRON_BG,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {

                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {

                        Text(
                            "IRONWAKE",
                            color = Color(0xFFFDA4AF),
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 18.sp
                        )

                        Spacer(Modifier.height(18.dp))

                        Text(
                            alarm.label,
                            color = Color.White,
                            fontSize = 27.sp,
                            fontWeight = FontWeight.Black,
                            textAlign = TextAlign.Center
                        )

                        Spacer(Modifier.height(12.dp))

                        Text(
                            "Required Missions",
                            color = Color(0xFFFECDD3),
                            fontSize = 13.sp
                        )

                        Text(
                            missions.joinToString(" → ").uppercase(),
                            color = IRON_BLUE,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace
                        )

                        if (failedOnce) {

                            Spacer(Modifier.height(18.dp))

                            Text(
                                "MISSION TIME EXPIRED",
                                color = Color(0xFFFBBF24),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Button(
                    onClick = {

                        missionIdx = 0
                        failedOnce = false
                        phase = "mission"

                        onStartMissions()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color.Black
                    ),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(62.dp)
                ) {

                    Text(
                        "START MISSIONS",
                        fontWeight = FontWeight.Black,
                        fontSize = 16.sp
                    )
                }

            } else {

                // =================================================
                // MISSION HEADER
                // =================================================

                Surface(
                    color = IRON_CARD,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            1.dp,
                            Color(0xFF334155),
                            RoundedCornerShape(18.dp)
                        )
                ) {

                    Column(
                        modifier = Modifier.padding(16.dp)
                    ) {

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {

                            Text(
                                "MISSION ${missionIdx + 1} / ${missions.size}",
                                color = Color(0xFFFBBF24),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold
                            )

                            TextButton(
                                onClick = {
                                    showStopConfirmation = true
                                }
                            ) {
                                Text(
                                    "STOP ALARM",
                                    color = Color(0xFFFDA4AF),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }

                        Text(
                            when (currentMission) {
                                "typing" -> "Typing challenge"
                                "shake" -> "Motion challenge"
                                else -> "Math challenge"
                            },
                            color = Color.White,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold
                        )

                        if (!isTypingMission) {

                            Spacer(Modifier.height(10.dp))

                            Text(
                                "TIME REMAINING: ${timeLeft}s",
                                color = if (timeLeft <= 8) IRON_RED
                                else Color(0xFFFBBF24),
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace
                            )

                            LinearProgressIndicator(
                                progress = {
                                    (
                                        timeLeft.toFloat() /
                                            alarm.timeoutSec.coerceAtLeast(5)
                                        ).coerceIn(0f, 1f)
                                },
                                color = if (timeLeft <= 8) IRON_RED
                                else IRON_GREEN,
                                trackColor = Color(0xFF1E293B),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                            )
                        }
                    }
                }

                // =================================================
                // CURRENT MISSION
                // =================================================

                Surface(
                    color = IRON_CARD,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            1.dp,
                            Color(0xFF334155),
                            RoundedCornerShape(24.dp)
                        )
                ) {

                    Box(
                        modifier = Modifier.padding(18.dp),
                        contentAlignment = Alignment.Center
                    ) {

                        when (currentMission) {

                            "typing" -> TypingMissionView(
                                sentenceCount = targetSentences,
                                difficulty = alarm.difficulty,

                                onTypingInactivity = onTypingInactivity,
                                onTypingResumed = onTypingResumed,

                                onComplete = {
                                    advanceMission()
                                }
                            )

                            "shake" -> ShakeMissionView(
                                currentShakes = shakeCount,
                                targetShakes = targetShakes,
                                gForce = gForce,
                                onFallbackTap = onManualShakeTap,
                                onComplete = {
                                    advanceMission()
                                }
                            )

                            else -> MathMissionView(
                                questionCount = mathQuestions,
                                onComplete = {
                                    advanceMission()
                                }
                            )
                        }
                    }
                }
            }

            // Stop control is also visible on the initial ringing screen.
            if (phase == "ringing") {

                TextButton(
                    onClick = {
                        showStopConfirmation = true
                    }
                ) {

                    Text(
                        "STOP ALARM",
                        color = Color.White,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // =========================================================
        // STOP CONFIRMATION
        // =========================================================

        if (showStopConfirmation) {

            AlertDialog(
                onDismissRequest = {
                    showStopConfirmation = false
                },

                title = {
                    Text("Stop this alarm?")
                },

                text = {
                    Text(
                        "This will stop the current alarm and schedule " +
                            "the 45-second wake-up confirmation."
                    )
                },

                confirmButton = {

                    TextButton(
                        onClick = {
                            showStopConfirmation = false
                            onStopAlarm()
                        }
                    ) {
                        Text(
                            "STOP ALARM",
                            color = IRON_RED
                        )
                    }
                },

                dismissButton = {

                    TextButton(
                        onClick = {
                            showStopConfirmation = false
                        }
                    ) {
                        Text("CONTINUE")
                    }
                }
            )
        }
    }
}

// ================================================================
// TYPING MISSION
// 5-SECOND INACTIVITY TIMER, NO TOTAL COUNTDOWN
// ================================================================

@Composable
private fun TypingMissionView(
    sentenceCount: Int,
    difficulty: String,

    onTypingInactivity: () -> Unit,
    onTypingResumed: () -> Unit,

    onComplete: () -> Unit
) {

    val context = androidx.compose.ui.platform.LocalContext.current

    val phrases = remember(context) {
        loadTypingSentences(context).shuffled()
    }

    val actualCount = sentenceCount.coerceAtLeast(1)

    var sentenceIndex by remember {
        mutableIntStateOf(0)
    }

    var typed by remember {
        mutableStateOf("")
    }

    var pasteWarning by remember {
        mutableStateOf(false)
    }

    var hasTimedOut by remember {
        mutableStateOf(false)
    }

    var lastKeystrokeAt by remember {
        mutableLongStateOf(0L)
    }

    var inactivityRemaining by remember {
        mutableLongStateOf(5000L)
    }

    val target = phrases.getOrElse(sentenceIndex) {
        phrases.first()
    }

    // ------------------------------------------------------------
    // LIVE INACTIVITY TIMER
    // ------------------------------------------------------------

    LaunchedEffect(lastKeystrokeAt, hasTimedOut) {

        if (
            lastKeystrokeAt == 0L ||
            hasTimedOut
        ) {

            inactivityRemaining = 5000L

            return@LaunchedEffect
        }

        while (true) {

            val elapsed =
                System.currentTimeMillis() - lastKeystrokeAt

            val remaining = (
                5000L - elapsed
                ).coerceAtLeast(0L)

            inactivityRemaining = remaining

            if (remaining <= 0L) {

                hasTimedOut = true

                // Siren resumes without leaving the typing screen.
                onTypingInactivity()

                if (difficulty.equals("insane", true)) {

                    // Insane difficulty clears the current input.
                    typed = ""
                }

                break
            }

            delay(50L)
        }
    }

    // ------------------------------------------------------------
    // CHARACTER HIGHLIGHTING
    // ------------------------------------------------------------

    val highlightedTarget = buildAnnotatedString {

        target.forEachIndexed { index, character ->

            val characterColor = when {

                index >= typed.length -> IRON_BLUE

                typed[index] == character -> IRON_GREEN

                else -> IRON_RED
            }

            pushStyle(
                SpanStyle(color = characterColor)
            )

            append(character.toString())

            pop()
        }
    }

    val remainingSeconds =
        inactivityRemaining / 1000f

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {

        Text(
            "⌨ TYPE THE SENTENCE",
            color = Color.White,
            fontWeight = FontWeight.Black,
            fontSize = 17.sp
        )

        Text(
            "SENTENCE ${sentenceIndex + 1} / $actualCount",
            color = Color(0xFFFBBF24),
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp
        )

        Surface(
            color = IRON_BG,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {

            Text(
                text = highlightedTarget,
                fontFamily = FontFamily.Monospace,
                fontSize = 16.sp,
                lineHeight = 26.sp,
                modifier = Modifier.padding(16.dp)
            )
        }

        // --------------------------------------------------------
        // 5-SECOND INACTIVITY BAR
        // --------------------------------------------------------

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {

            Text(
                "INACTIVITY TIMER",
                color = Color(0xFF94A3B8),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )

            Text(
                if (lastKeystrokeAt == 0L) {
                    "WAITING FOR INPUT"
                } else {
                    "${String.format(Locale.US, "%.1f", remainingSeconds)}s"
                },
                color = if (
                    hasTimedOut ||
                    inactivityRemaining <= 1500L
                ) IRON_RED else IRON_GREEN,
                fontWeight = FontWeight.Black,
                fontFamily = FontFamily.Monospace
            )
        }

        LinearProgressIndicator(
            progress = {
                (inactivityRemaining / 5000f).coerceIn(0f, 1f)
            },
            color = if (
                hasTimedOut ||
                inactivityRemaining <= 1500L
            ) IRON_RED else IRON_GREEN,
            trackColor = Color(0xFF334155),
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
        )

        if (hasTimedOut) {

            Text(
                "INACTIVITY DETECTED. ALARM AUDIO RESUMED. " +
                    "TYPE AGAIN TO PAUSE IT.",
                color = IRON_RED,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        } else {

            Text(
                "Keep typing to maintain the 5-second timer.",
                color = Color(0xFF94A3B8),
                fontSize = 11.sp
            )
        }

        // --------------------------------------------------------
        // INPUT FIELD
        // --------------------------------------------------------

        OutlinedTextField(
            value = typed,

            onValueChange = { incoming ->

                // Reject multi-character insertions.
                // This blocks ordinary multi-character pastes.
                val addedCharacters =
                    incoming.length - typed.length

                if (
                    addedCharacters > 1 ||
                    incoming.length > target.length
                ) {

                    pasteWarning = true
                    return@OutlinedTextField
                }

                if (incoming == typed) {
                    return@OutlinedTextField
                }

                pasteWarning = false

                // Resume mission audio pause as soon as typing resumes.
                if (hasTimedOut) {

                    hasTimedOut = false

                    onTypingResumed()
                }

                typed = incoming

                lastKeystrokeAt = System.currentTimeMillis()

                // Sentence completed.
                if (incoming == target) {

                    if (sentenceIndex + 1 >= actualCount) {

                        onComplete()

                    } else {

                        sentenceIndex++

                        typed = ""

                        lastKeystrokeAt = 0L

                        inactivityRemaining = 5000L
                    }
                }
            },

            placeholder = {
                Text(
                    "Type manually...",
                    color = Color(0xFF64748B)
                )
            },

            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrect = false,
                keyboardType = KeyboardType.Ascii
            ),

            singleLine = true,

            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = IRON_RED,
                unfocusedBorderColor = Color(0xFF475569),
                cursorColor = IRON_GREEN
            ),

            modifier = Modifier.fillMaxWidth()
        )

        if (pasteWarning) {

            Text(
                "MULTI-CHARACTER PASTE BLOCKED. TYPE MANUALLY.",
                color = IRON_RED,
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp
            )
        }

        if (difficulty.equals("insane", true)) {

            Text(
                "INSANE MODE: INACTIVITY CLEARS YOUR CURRENT INPUT.",
                color = Color(0xFFFBBF24),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

// ================================================================
// MOTION MISSION
// ================================================================

@Composable
private fun ShakeMissionView(
    currentShakes: Int,
    targetShakes: Int,
    gForce: Float,
    onFallbackTap: () -> Unit,
    onComplete: () -> Unit
) {

    LaunchedEffect(currentShakes) {

        if (currentShakes >= targetShakes) {
            onComplete()
        }
    }

    val progress = (
        currentShakes.toFloat() /
            targetShakes.coerceAtLeast(1)
        ).coerceIn(0f, 1f)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {

        Text(
            "📱 MOVE YOUR PHONE GENTLY",
            color = Color.White,
            fontWeight = FontWeight.Black,
            fontSize = 17.sp,
            textAlign = TextAlign.Center
        )

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(155.dp)
                .border(
                    6.dp,
                    IRON_RED,
                    CircleShape
                )
                .background(
                    IRON_BG,
                    CircleShape
                )
        ) {

            Column(
                horizontalAlignment = Alignment.CenterHorizontally
            ) {

                Text(
                    "${(progress * 100).toInt()}%",
                    color = Color.White,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )

                Text(
                    "$currentShakes / $targetShakes",
                    color = Color(0xFF94A3B8),
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )

                Text(
                    "${String.format(Locale.US, "%.1f", gForce)} G",
                    color = Color(0xFFFBBF24),
                    fontSize = 12.sp
                )
            }
        }

        LinearProgressIndicator(
            progress = { progress },
            color = IRON_GREEN,
            trackColor = Color(0xFF1E293B),
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
        )

        OutlinedButton(
            onClick = onFallbackTap,
            modifier = Modifier.fillMaxWidth()
        ) {

            Text(
                "MANUAL MOTION CHECK",
                color = Color(0xFF94A3B8),
                fontSize = 12.sp
            )
        }
    }
}

// ================================================================
// MATH MISSION
// ================================================================

@Composable
private fun MathMissionView(
    questionCount: Int,
    onComplete: () -> Unit
) {

    fun nextProblem(): Pair<String, Int> {

        val a = Random.nextInt(12, 55)
        val b = Random.nextInt(9, 40)

        return "$a + $b = ?" to (a + b)
    }

    var solved by remember {
        mutableIntStateOf(0)
    }

    var problem by remember {
        mutableStateOf(nextProblem())
    }

    var input by remember {
        mutableStateOf("")
    }

    var wrong by remember {
        mutableStateOf(false)
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {

        Text(
            "🧮 MATH CHALLENGE",
            color = IRON_GREEN,
            fontWeight = FontWeight.Black
        )

        Text(
            "$solved / $questionCount COMPLETED",
            color = Color(0xFF94A3B8),
            fontFamily = FontFamily.Monospace
        )

        Text(
            problem.first,
            color = Color.White,
            fontSize = 34.sp,
            fontWeight = FontWeight.Black,
            fontFamily = FontFamily.Monospace
        )

        Surface(
            color = IRON_BG,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    2.dp,
                    if (wrong) IRON_RED else Color(0xFF334155),
                    RoundedCornerShape(14.dp)
                )
        ) {

            Text(
                input.ifEmpty { "_" },
                color = Color(0xFFFBBF24),
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(14.dp)
            )
        }

        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("⌫", "0", "OK")
        )

        rows.forEach { row ->

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {

                row.forEach { key ->

                    Button(
                        onClick = {

                            wrong = false

                            when (key) {

                                "⌫" -> {

                                    if (input.isNotEmpty()) {
                                        input = input.dropLast(1)
                                    }
                                }

                                "OK" -> {

                                    if (
                                        input.toIntOrNull() == problem.second
                                    ) {

                                        solved++

                                        if (solved >= questionCount) {

                                            onComplete()

                                        } else {

                                            problem = nextProblem()
                                            input = ""
                                        }

                                    } else {

                                        wrong = true
                                        input = ""
                                    }
                                }

                                else -> {

                                    if (input.length < 4) {
                                        input += key
                                    }
                                }
                            }
                        },

                        colors = ButtonDefaults.buttonColors(
                            containerColor = when (key) {
                                "OK" -> Color(0xFF059669)
                                "⌫" -> Color(0xFF7F1D1D)
                                else -> Color(0xFF1E293B)
                            }
                        ),

                        shape = RoundedCornerShape(12.dp),

                        modifier = Modifier
                            .weight(1f)
                            .height(52.dp)
                    ) {

                        Text(
                            key,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                }
            }
        }
    }
}
