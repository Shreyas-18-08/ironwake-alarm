package com.ironwake.alarm

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.sqrt
import kotlin.random.Random

class AlarmLockActivity : ComponentActivity(), SensorEventListener {

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null

    private var shakeCountState = mutableIntStateOf(0)
    private var gForceState = mutableFloatStateOf(1.0f)
    private var lastShakeTs = 0L
    private var isShakeMissionActive = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Wake screen and display directly over the lock screen
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            km.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                    WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Block hardware Back button & Back gesture while alarm is ringing
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!AlarmState.isRinging) finish()
            }
        })

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val alarm = AlarmState.activeAlarm
            ?: AlarmItem(1001, 7, 0, "UNSTOPPABLE ALARM", true, listOf("typing", "shake"), 40, "normal")

        setContent {
            IronWakeLockScreenUI(
                alarm = alarm,
                shakeCount = shakeCountState.intValue,
                gForce = gForceState.floatValue,
                onShakeActiveChanged = { active ->
                    isShakeMissionActive = active
                    if (active) shakeCountState.intValue = 0
                },
                onManualShakeTap = {
                    shakeCountState.intValue += 1
                    gForceState.floatValue = 2.6f
                },
                onStartMissions = {
                    sendServiceAction(AlarmForegroundService.ACTION_PAUSE_FOR_MISSION)
                },
                onMissionTimeoutReRing = {
                    sendServiceAction(AlarmForegroundService.ACTION_RESUME_ESCALATED)
                },
                onAllMissionsSolved = {
                    sendServiceAction(AlarmForegroundService.ACTION_DISMISS_COMPLETE)
                    finish()
                }
            )
        }
    }

    override fun onResume() {
        super.onResume()
        accelerometer?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    // Intercept Volume Down / Volume Up keys so user cannot silence the alarm
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (AlarmState.isRinging && (
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
                    keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                    keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                )
        ) {
            sendServiceAction(AlarmForegroundService.ACTION_RESUME_ESCALATED)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    // If user hits Home / Recents while alarm is active, immediately re-ring louder!
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (AlarmState.isRinging) {
            sendServiceAction(AlarmForegroundService.ACTION_RESUME_ESCALATED)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!isShakeMissionActive || event == null) return
        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]
        val mag = sqrt(x * x + y * y + z * z)
        val g = mag / SensorManager.GRAVITY_EARTH
        gForceState.floatValue = g

        val now = System.currentTimeMillis()
        if (g > 1.85f && now - lastShakeTs > 130L) {
            lastShakeTs = now
            shakeCountState.intValue += 1
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun sendServiceAction(action: String) {
        val i = Intent(this, AlarmForegroundService::class.java).apply { this.action = action }
        startService(i)
    }
}

private val TYPING_SENTENCES = listOf(
    "I am awake and in full control of my day.",
    "Discipline beats comfort every single morning.",
    "No snooze no excuses I am getting up right now.",
    "Wake up stand up and dominate today.",
    "Success starts the exact second the alarm rings."
)

@Composable
private fun IronWakeLockScreenUI(
    alarm: AlarmItem,
    shakeCount: Int,
    gForce: Float,
    onShakeActiveChanged: (Boolean) -> Unit,
    onManualShakeTap: () -> Unit,
    onStartMissions: () -> Unit,
    onMissionTimeoutReRing: () -> Unit,
    onAllMissionsSolved: () -> Unit
) {
    var phase by remember { mutableStateOf("ringing") }
    var missionIdx by remember { mutableIntStateOf(0) }
    var timeLeft by remember { mutableIntStateOf(alarm.timeoutSec) }
    var failedOnce by remember { mutableStateOf(false) }

    val missions = remember(alarm) { alarm.missions.ifEmpty { listOf("typing") } }
    val currentMission = missions.getOrElse(missionIdx) { "typing" }

    val targetShakes = when (alarm.difficulty) {
        "easy" -> 12
        "insane" -> 30
        else -> 20
    }
    val targetSentences = when (alarm.difficulty) {
        "easy" -> 1
        "insane" -> 3
        else -> 2
    }

    LaunchedEffect(phase, currentMission) {
        onShakeActiveChanged(phase == "mission" && currentMission == "shake")
    }

    LaunchedEffect(phase, missionIdx) {
        if (phase == "mission") {
            timeLeft = alarm.timeoutSec
            while (timeLeft > 0 && phase == "mission") {
                delay(1000L)
                timeLeft -= 1
            }
            if (timeLeft <= 0 && phase == "mission") {
                failedOnce = true
                phase = "ringing"
                onMissionTimeoutReRing()
            }
        }
    }

    fun advanceMission() {
        if (missionIdx + 1 < missions.size) {
            missionIdx += 1
        } else {
            onAllMissionsSolved()
        }
    }

    val bgColor = if (phase == "ringing") Color(0xFF7F1D1D) else Color(0xFF020617)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgColor)
            .systemBarsPadding()
            .imePadding()
            .padding(20.dp)
    ) {
        if (phase == "ringing") {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Surface(
                    color = Color(0xCC020617),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "🛡️ DND & VOLUME LOCKED • POWER SHIELD ARMED",
                        color = Color(0xFFFCA5A5),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(12.dp)
                    )
                }

                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "IRONWAKE",
                        color = Color(0xFFFDA4AF),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold,
                        fontFamily = FontFamily.Monospace
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = alarm.label,
                        color = Color.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Black,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "Required Missions: ${missions.joinToString(" → ").uppercase()}",
                        color = Color(0xFFFECDD3),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    if (failedOnce) {
                        Spacer(Modifier.height(14.dp))
                        Surface(color = Color(0xFFF59E0B), shape = RoundedCornerShape(12.dp)) {
                            Text(
                                text = "⚠️ TIME EXPIRED! SIREN ESCALATED!",
                                color = Color.Black,
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                            )
                        }
                    }
                }

                Button(
                    onClick = {
                        missionIdx = 0
                        phase = "mission"
                        onStartMissions()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(60.dp)
                ) {
                    Text("START MISSIONS TO DISMISS", fontWeight = FontWeight.Black, fontSize = 16.sp)
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(20.dp))
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "MISSION ${missionIdx + 1} OF ${missions.size}",
                                color = Color(0xFFFBBF24),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp
                            )
                            Text(
                                text = "RE-RING IN ${timeLeft}s",
                                color = if (timeLeft <= 8) Color(0xFFF43F5E) else Color(0xFFFBBF24),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Black,
                                fontSize = 18.sp
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { (timeLeft.toFloat() / alarm.timeoutSec.coerceAtLeast(1)).coerceIn(0f, 1f) },
                            color = if (timeLeft <= 8) Color(0xFFF43F5E) else Color(0xFF10B981),
                            trackColor = Color(0xFF1E293B),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                        )
                    }
                }

                Surface(
                    color = Color(0xFF0F172A),
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(24.dp))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        when (currentMission) {
                            "typing" -> TypingMissionView(
                                sentenceCount = targetSentences,
                                onComplete = { advanceMission() }
                            )
                            "shake" -> ShakeMissionView(
                                currentShakes = shakeCount,
                                targetShakes = targetShakes,
                                gForce = gForce,
                                onFallbackTap = onManualShakeTap,
                                onComplete = { advanceMission() }
                            )
                            else -> MathMissionView(
                                questionCount = if (alarm.difficulty == "insane") 4 else 3,
                                onComplete = { advanceMission() }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TypingMissionView(sentenceCount: Int, onComplete: () -> Unit) {
    val phrases = remember { TYPING_SENTENCES.shuffled().take(sentenceCount) }
    var idx by remember { mutableIntStateOf(0) }
    var typed by remember { mutableStateOf("") }
    var pasteWarning by remember { mutableStateOf(false) }

    val target = phrases.getOrElse(idx) { phrases.first() }

    Column(verticalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "⌨️ TYPE EXACT SENTENCE (${idx + 1} / $sentenceCount)",
            color = Color.White,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 15.sp
        )
        Surface(color = Color(0xFF020617), shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
            Text(
                text = target,
                color = Color(0xFF38BDF8),
                fontFamily = FontFamily.Monospace,
                fontSize = 16.sp,
                modifier = Modifier.padding(14.dp)
            )
        }
        OutlinedTextField(
            value = typed,
            onValueChange = { incoming ->
                if (incoming.length - typed.length > 2) {
                    pasteWarning = true
                    return@OutlinedTextField
                }
                pasteWarning = false
                typed = incoming
                if (incoming == target) {
                    if (idx + 1 >= phrases.size) {
                        onComplete()
                    } else {
                        idx += 1
                        typed = ""
                    }
                }
            },
            placeholder = { Text("Type manually (paste blocked)...", color = Color(0xFF64748B)) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White,
                unfocusedTextColor = Color.White,
                focusedBorderColor = Color(0xFFF43F5E),
                unfocusedBorderColor = Color(0xFF475569)
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (pasteWarning) {
            Text("🚫 PASTE BLOCKED! Type every letter manually.", color = Color(0xFFF43F5E), fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ShakeMissionView(
    currentShakes: Int,
    targetShakes: Int,
    gForce: Float,
    onFallbackTap: () -> Unit,
    onComplete: () -> Unit
) {
    LaunchedEffect(currentShakes) {
        if (currentShakes >= targetShakes) onComplete()
    }

    val pct = ((currentShakes.toFloat() / targetShakes) * 100).toInt().coerceIn(0, 100)

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("📱 SHAKE PHONE VIGOROUSLY!", color = Color.White, fontWeight = FontWeight.Black, fontSize = 18.sp)

        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(160.dp)
                .border(6.dp, Color(0xFFF43F5E), CircleShape)
                .background(Color(0xFF020617), CircleShape)
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("$pct%", color = Color.White, fontSize = 36.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
                Text("$currentShakes / $targetShakes", color = Color(0xFF94A3B8), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                Text("${"%.1f".format(gForce)} G", color = Color(0xFFFBBF24), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }
        }

        LinearProgressIndicator(
            progress = { pct / 100f },
            color = Color(0xFF10B981),
            trackColor = Color(0xFF1E293B),
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
        )

        OutlinedButton(
            onClick = onFallbackTap,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Emulator / Broken Sensor Fallback Tap", color = Color(0xFF94A3B8), fontSize = 12.sp)
        }
    }
}

@Composable
private fun MathMissionView(questionCount: Int, onComplete: () -> Unit) {
    fun nextProblem(): Pair<String, Int> {
        val a = Random.nextInt(12, 55)
        val b = Random.nextInt(9, 40)
        return "$a + $b = ?" to (a + b)
    }

    var solved by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf(nextProblem()) }
    var input by remember { mutableStateOf("") }
    var wrong by remember { mutableStateOf(false) }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text("🧮 SOLVE MATH ($solved / $questionCount)", color = Color(0xFF10B981), fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
        Text(problem.first, color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Black, fontFamily = FontFamily.Monospace)
        Surface(
            color = Color(0xFF020617),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(2.dp, if (wrong) Color(0xFFF43F5E) else Color(0xFF334155), RoundedCornerShape(14.dp))
        ) {
            Text(
                text = input.ifEmpty { "_" },
                color = Color(0xFFFBBF24),
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(12.dp)
            )
        }

        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "OK"))
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                row.forEach { key ->
                    Button(
                        onClick = {
                            wrong = false
                            when (key) {
                                "⌫" -> if (input.isNotEmpty()) input = input.dropLast(1)
                                "OK" -> {
                                    if (input.toIntOrNull() == problem.second) {
                                        solved += 1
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
                                else -> if (input.length < 4) input += key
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
                        Text(key, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
            }
        }
    }
}
