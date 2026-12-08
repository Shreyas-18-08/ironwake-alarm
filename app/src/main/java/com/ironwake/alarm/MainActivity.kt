
package com.ironwake.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.TimePickerDialog
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.delay
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings

import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll

import androidx.compose.material3.*
import androidx.compose.runtime.*

import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

// ================================================================
// IRONWAKE THEME
// ================================================================

private val IW_BACKGROUND = Color(0xFF020617)
private val IW_CARD = Color(0xFF0F172A)
private val IW_BORDER = Color(0xFF334155)
private val IW_RED = Color(0xFFF43F5E)
private val IW_GREEN = Color(0xFF10B981)
private val IW_BLUE = Color(0xFF38BDF8)
private val IW_TEXT = Color(0xFFCBD5E1)
private val IW_MUTED = Color(0xFF94A3B8)

// ================================================================
// MAIN ACTIVITY
// ================================================================

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(
                Manifest.permission.POST_NOTIFICATIONS
            )
        }

        AlarmScheduler.scheduleAllEnabled(this)

        setContent {
            MaterialTheme {
                IronWakeDashboard()
            }
        }
    }
}

// ================================================================
// GENERAL HELPERS
// ================================================================

private fun isAccessibilityServiceEnabled(
    context: Context
): Boolean {

    return try {

        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val expected = ComponentName(
            context,
            PowerMenuGuardService::class.java
        ).flattenToString()

        enabledServices.split(':').any {
            it.equals(expected, ignoreCase = true)
        }

    } catch (_: Exception) {
        false
    }
}

private fun copyAudioToPrivateStorage(
    context: Context,
    uri: Uri,
    alarmId: Int
): File? {

    return try {

        val displayName = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->

            if (cursor.moveToFirst()) {
                cursor.getString(0)
            } else {
                null
            }

        } ?: "custom_audio"

        val extension = displayName
            .substringAfterLast('.', "audio")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(8)
            .ifBlank { "audio" }

        val directory = File(
            context.filesDir,
            "alarm_audio"
        )

        if (!directory.exists() && !directory.mkdirs()) {
            return null
        }

        val destination = File(
            directory,
            "alarm_${alarmId}_${System.currentTimeMillis()}.$extension"
        )

        val input = context.contentResolver.openInputStream(uri)
            ?: return null

        input.use { source ->

            destination.outputStream().use { output ->
                source.copyTo(output)
            }
        }

        destination.takeIf {
            it.exists() && it.length() > 0
        }

    } catch (_: Exception) {
        null
    }
}

// ================================================================
// NEXT ALARM CALCULATION
// Uses Calendar weekday numbering:
// Sunday = 1, Monday = 2 ... Saturday = 7
// ================================================================

private fun nextAlarmTime(
    alarm: AlarmItem,
    currentTime: Long
): Long? {

    val days = alarm.repeatDays
        .filter { it in 1..7 }
        .ifEmpty { (1..7).toList() }

    for (offset in 0..7) {

        val candidate = Calendar.getInstance()

        candidate.timeInMillis = currentTime

        candidate.add(
            Calendar.DAY_OF_YEAR,
            offset
        )

        candidate.set(Calendar.HOUR_OF_DAY, alarm.hour)
        candidate.set(Calendar.MINUTE, alarm.minute)
        candidate.set(Calendar.SECOND, 0)
        candidate.set(Calendar.MILLISECOND, 0)

        if (candidate.timeInMillis <= currentTime) {
            continue
        }

        if (
            alarm.oneTime ||
            candidate.get(Calendar.DAY_OF_WEEK) in days
        ) {
            return candidate.timeInMillis
        }
    }

    return null
}

private fun formatDuration(seconds: Long): String {

    val safe = seconds.coerceAtLeast(0)

    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val secs = safe % 60

    return String.format(
        Locale.US,
        "%02d:%02d:%02d",
        hours,
        minutes,
        secs
    )
}

private fun repeatDaysText(alarm: AlarmItem): String {

    if (alarm.oneTime) return "ONE-TIME"

    val labels = listOf(
        "S", "M", "T", "W", "T", "F", "S"
    )

    val selected = alarm.repeatDays

    return labels.mapIndexedNotNull { index, label ->
        if (index + 1 in selected) label else null
    }.joinToString(" ")
        .ifBlank { "NO REPEAT DAYS" }
}

// ================================================================
// DASHBOARD
// ================================================================

@Composable
private fun IronWakeDashboard() {

    val context = LocalContext.current

    var alarms by remember {
        mutableStateOf(AlarmStorage.loadAlarms(context))
    }

    var currentTime by remember {
        mutableLongStateOf(System.currentTimeMillis())
    }

    var editorVisible by remember {
        mutableStateOf(false)
    }

    var editingAlarm by remember {
        mutableStateOf<AlarmItem?>(null)
    }

    var phraseManagerVisible by remember {
        mutableStateOf(false)
    }

    var testConfirmationVisible by remember {
        mutableStateOf(false)
    }

    // Live clock
    LaunchedEffect(Unit) {

        while (true) {

            currentTime = System.currentTimeMillis()

            delay(1000L)
        }
    }

    // Save alarms and update the Android scheduler.
    fun saveAndSchedule(updated: List<AlarmItem>) {

        alarms = updated

        AlarmStorage.saveAlarms(
            context,
            updated
        )

        updated.forEach { alarm ->

            if (alarm.enabled) {
                AlarmScheduler.schedule(context, alarm)
            } else {
                AlarmScheduler.cancel(context, alarm.id)
            }
        }
    }

    val upcomingAlarm = alarms
        .filter { it.enabled }
        .mapNotNull { alarm ->

            nextAlarmTime(alarm, currentTime)?.let {
                alarm to it
            }
        }
        .minByOrNull { it.second }

    val clockFormat = remember {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    }

    val dateFormat = remember {
        SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(IW_BACKGROUND)
            .systemBarsPadding()
            .padding(horizontal = 16.dp)
    ) {

        Spacer(Modifier.height(12.dp))

        // --------------------------------------------------------
        // HEADER
        // --------------------------------------------------------

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {

                ShieldLogo()

                Column {

                    Text(
                        "IRONWAKE",
                        color = Color.White,
                        fontSize = 25.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )

                    Text(
                        "DISCIPLINE STARTS HERE",
                        color = IW_RED,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.4.sp
                    )
                }
            }

            Button(
                onClick = {
                    editingAlarm = null
                    editorVisible = true
                },
                shape = RoundedCornerShape(13.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = IW_RED
                )
            ) {

                Text(
                    "+ NEW",
                    fontWeight = FontWeight.Black
                )
            }
        }

        Spacer(Modifier.height(18.dp))

        // --------------------------------------------------------
        // LIVE CLOCK
        // --------------------------------------------------------

        Surface(
            color = IW_CARD,
            shape = RoundedCornerShape(20.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    IW_BORDER,
                    RoundedCornerShape(20.dp)
                )
        ) {

            Column(
                modifier = Modifier.padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {

                Text(
                    "LOCAL TIME",
                    color = IW_MUTED,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.sp
                )

                Spacer(Modifier.height(4.dp))

                Text(
                    clockFormat.format(Date(currentTime)),
                    color = Color.White,
                    fontSize = 42.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )

                Text(
                    dateFormat.format(Date(currentTime)),
                    color = IW_MUTED,
                    fontSize = 12.sp
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // --------------------------------------------------------
        // NEXT ALARM COUNTDOWN
        // --------------------------------------------------------

        Surface(
            color = Color(0xFF172033),
            shape = RoundedCornerShape(15.dp),
            modifier = Modifier.fillMaxWidth()
        ) {

            Row(
                modifier = Modifier.padding(14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {

                Column {

                    Text(
                        "NEXT ALARM",
                        color = IW_MUTED,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        upcomingAlarm?.first?.label
                            ?: "NO ENABLED ALARMS",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )

                    upcomingAlarm?.let {

                        Text(
                            SimpleDateFormat(
                                "EEE • HH:mm",
                                Locale.getDefault()
                            ).format(Date(it.second)),
                            color = IW_BLUE,
                            fontSize = 11.sp
                        )
                    }
                }

                Text(
                    upcomingAlarm?.let {
                        formatDuration(
                            (it.second - currentTime) / 1000L
                        )
                    } ?: "--:--:--",

                    color = IW_GREEN,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        // --------------------------------------------------------
        // WAKE CHECK
        // --------------------------------------------------------

        OutlinedButton(
            onClick = {
                WakeCheckScheduler.markAwake(context)
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(43.dp),
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = IW_GREEN
            ),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                IW_GREEN
            ),
            shape = RoundedCornerShape(13.dp)
        ) {

            Text(
                "✓ I'M AWAKE — CLEAR WAKE CHECK",
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp
            )
        }

        Spacer(Modifier.height(12.dp))

        // --------------------------------------------------------
        // HARDWARE SHIELD
        // --------------------------------------------------------

        ShieldPermissionsCard(context)

        Spacer(Modifier.height(12.dp))

        // --------------------------------------------------------
        // ADDITIONAL CONTROLS
        // --------------------------------------------------------

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {

            OutlinedButton(
                onClick = {
                    phraseManagerVisible = true
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {

                Text(
                    "⌨ PHRASES",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            OutlinedButton(
                onClick = {

                    context.startActivity(
                        Intent(
                            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                        )
                    )
                },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {

                Text(
                    "BATTERY STATUS",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // --------------------------------------------------------
        // TEST ALARM
        // --------------------------------------------------------

        Button(
            onClick = {
                testConfirmationVisible = true
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF991B1B)
            ),
            shape = RoundedCornerShape(14.dp)
        ) {

            Text(
                "TEST ALARM",
                fontWeight = FontWeight.Black,
                color = Color.White
            )
        }

        Spacer(Modifier.height(16.dp))

        // --------------------------------------------------------
        // ALARM LIST
        // --------------------------------------------------------

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {

            Text(
                "YOUR ALARMS",
                color = IW_MUTED,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.5.sp
            )

            Text(
                "${alarms.count { it.enabled }} ACTIVE",
                color = IW_GREEN,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(Modifier.height(8.dp))

        if (alarms.isEmpty()) {

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {

                Text(
                    "No alarms configured.\nCreate your first alarm.",
                    color = IW_MUTED,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
            }

        } else {

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 18.dp)
            ) {

                items(
                    alarms,
                    key = { it.id }
                ) { alarm ->

                    AlarmCard(
                        alarm = alarm,

                        onToggle = { enabled ->

                            val updated = alarms.map {

                                if (it.id == alarm.id) {
                                    it.copy(enabled = enabled)
                                } else {
                                    it
                                }
                            }

                            saveAndSchedule(updated)
                        },

                        onEdit = {
                            editingAlarm = alarm
                            editorVisible = true
                        },

                        onTest = {
                            AlarmScheduler.triggerImmediately(
                                context,
                                alarm
                            )
                        },

                        onDelete = {

                            AlarmScheduler.cancel(
                                context,
                                alarm.id
                            )

                            saveAndSchedule(
                                alarms.filterNot {
                                    it.id == alarm.id
                                }
                            )
                        }
                    )
                }
            }
        }
    }

    // ------------------------------------------------------------
    // ALARM EDITOR
    // ------------------------------------------------------------

    if (editorVisible) {

        AlarmEditorDialog(
            alarm = editingAlarm,

            onDismiss = {
                editorVisible = false
                editingAlarm = null
            },

            onSave = { savedAlarm ->

                val existing = alarms.any {
                    it.id == savedAlarm.id
                }

                val updated = if (existing) {

                    alarms.map {
                        if (it.id == savedAlarm.id) {
                            savedAlarm
                        } else {
                            it
                        }
                    }

                } else {

                    alarms + savedAlarm
                }

                saveAndSchedule(updated)

                editorVisible = false
                editingAlarm = null
            }
        )
    }

    // ------------------------------------------------------------
    // PHRASE MANAGER
    // ------------------------------------------------------------

    if (phraseManagerVisible) {

        TypingPhraseManagerDialog(
            onDismiss = {
                phraseManagerVisible = false
            }
        )
    }

    // ------------------------------------------------------------
    // TEST CONFIRMATION
    // ------------------------------------------------------------

    if (testConfirmationVisible) {

        AlertDialog(
            onDismissRequest = {
                testConfirmationVisible = false
            },

            title = {
                Text("Test IRONWAKE?")
            },

            text = {
                Text(
                    "The test starts the alarm sound at the current " +
                        "system alarm volume. Make sure the volume is comfortable."
                )
            },

            confirmButton = {

                TextButton(
                    onClick = {

                        testConfirmationVisible = false

                        val target = alarms.firstOrNull {
                            it.enabled
                        }

                        if (target != null) {

                            AlarmScheduler.triggerImmediately(
                                context,
                                target
                            )
                        }
                    }
                ) {
                    Text(
                        "START TEST",
                        color = IW_RED
                    )
                }
            },

            dismissButton = {

                TextButton(
                    onClick = {
                        testConfirmationVisible = false
                    }
                ) {
                    Text("CANCEL")
                }
            }
        )
    }
}

// ================================================================
// CUSTOM ADAPTIVE SHIELD LOGO
// ================================================================

@Composable
private fun ShieldLogo() {

    Canvas(
        modifier = Modifier.size(36.dp)
    ) {

        val shield = Path().apply {

            moveTo(size.width * 0.5f, size.height * 0.03f)

            lineTo(size.width * 0.93f, size.height * 0.19f)

            lineTo(size.width * 0.87f, size.height * 0.63f)

            quadraticTo(
                size.width * 0.80f,
                size.height * 0.83f,
                size.width * 0.5f,
                size.height * 0.98f
            )

            quadraticTo(
                size.width * 0.20f,
                size.height * 0.83f,
                size.width * 0.13f,
                size.height * 0.63f
            )

            lineTo(size.width * 0.07f, size.height * 0.19f)

            close()
        }

        drawPath(
            path = shield,
            color = IW_RED
        )
    }
}

// ================================================================
// HARDWARE SHIELD PERMISSIONS CARD
// ================================================================

@Composable
private fun ShieldPermissionsCard(
    context: Context
) {

    val alarmManager = context.getSystemService(
        Context.ALARM_SERVICE
    ) as AlarmManager

    val powerManager = context.getSystemService(
        Context.POWER_SERVICE
    ) as PowerManager

    var exactGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                alarmManager.canScheduleExactAlarms()
        )
    }

    var notificationGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
        )
    }

    var batteryOptimized by remember {
        mutableStateOf(
            !powerManager.isIgnoringBatteryOptimizations(
                context.packageName
            )
        )
    }

    var accessibilityGranted by remember {
        mutableStateOf(
            isAccessibilityServiceEnabled(context)
        )
    }

    var shieldEnabled by remember {
        mutableStateOf(
            HardwareShieldPreferences.isEnabled(context)
        )
    }

    // Refresh permission status whenever dashboard resumes.
    DisposableEffect(context) {

        val activity = context as? ComponentActivity

        val observer = androidx.lifecycle.LifecycleEventObserver {
                _, event ->

            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {

                exactGranted =
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                        alarmManager.canScheduleExactAlarms()

                notificationGranted =
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                        context.checkSelfPermission(
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED

                batteryOptimized =
                    !powerManager.isIgnoringBatteryOptimizations(
                        context.packageName
                    )

                accessibilityGranted =
                    isAccessibilityServiceEnabled(context)

                shieldEnabled =
                    HardwareShieldPreferences.isEnabled(context)
            }
        }

        activity?.lifecycle?.addObserver(observer)

        onDispose {
            activity?.lifecycle?.removeObserver(observer)
        }
    }

    Surface(
        color = IW_CARD,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                IW_BORDER,
                RoundedCornerShape(18.dp)
            )
    ) {

        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {

            Text(
                "HARDWARE SHIELD",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Black,
                letterSpacing = 1.sp
            )

            Text(
                "Alarm reliability and device permissions",
                color = IW_MUTED,
                fontSize = 10.sp
            )

            HorizontalDivider(
                color = IW_BORDER
            )

            // Accessibility service switch
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {

                Column(
                    modifier = Modifier.weight(1f)
                ) {

                    Text(
                        "Optional Accessibility Monitor",
                        color = IW_TEXT,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Text(
                        when {
                            !accessibilityGranted ->
                                "Android permission not enabled"
                            shieldEnabled ->
                                "Monitoring preference ON"
                            else ->
                                "Monitoring preference OFF"
                        },
                        color = if (
                            accessibilityGranted && shieldEnabled
                        ) IW_GREEN else IW_MUTED,
                        fontSize = 10.sp
                    )
                }

                Switch(
                    checked = shieldEnabled,

                    onCheckedChange = { enabled ->

                        HardwareShieldPreferences.setEnabled(
                            context,
                            enabled
                        )

                        shieldEnabled = enabled

                        if (
                            enabled &&
                            !accessibilityGranted
                        ) {

                            context.startActivity(
                                Intent(
                                    Settings.ACTION_ACCESSIBILITY_SETTINGS
                                )
                            )
                        }
                    }
                )
            }

            if (!accessibilityGranted) {

                OutlinedButton(
                    onClick = {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_ACCESSIBILITY_SETTINGS
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {

                    Text(
                        "OPEN ACCESSIBILITY SETTINGS",
                        fontSize = 10.sp
                    )
                }
            }

            HorizontalDivider(
                color = IW_BORDER
            )

            PermissionStatusRow(
                title = "Exact Alarms",
                active = exactGranted,
                buttonText = if (exactGranted) "GRANTED" else "ENABLE"
            ) {

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {

                    context.startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            }

            PermissionStatusRow(
                title = "Notifications",
                active = notificationGranted,
                buttonText = if (notificationGranted) "GRANTED" else "ENABLE"
            ) {

                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(
                            Settings.EXTRA_APP_PACKAGE,
                            context.packageName
                        )
                    }
                )
            }

            PermissionStatusRow(
                title = "Battery Optimisation",
                active = batteryOptimized,
                buttonText = if (batteryOptimized) "OPTIMISED" else "EXEMPT"
            ) {

                context.startActivity(
                    Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                    )
                )
            }

            Text(
                "Battery exemption is optional. Android may still apply " +
                    "device-specific background restrictions.",
                color = IW_MUTED,
                fontSize = 9.sp
            )
        }
    }
}

// ================================================================
// PERMISSION STATUS ROW
// ================================================================

@Composable
private fun PermissionStatusRow(
    title: String,
    active: Boolean,
    buttonText: String,
    onClick: () -> Unit
) {

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {

            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        if (active) IW_GREEN else IW_RED,
                        CircleShape
                    )
            )

            Text(
                title,
                color = IW_TEXT,
                fontSize = 11.sp
            )
        }

        TextButton(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 5.dp)
        ) {

            Text(
                buttonText,
                color = if (active) IW_GREEN else Color(0xFFFBBF24),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

// ================================================================
// ALARM CARD
// ================================================================

@Composable
private fun AlarmCard(
    alarm: AlarmItem,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onTest: () -> Unit,
    onDelete: () -> Unit
) {

    Surface(
        color = IW_CARD,
        shape = RoundedCornerShape(17.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                1.dp,
                if (alarm.enabled) IW_BORDER else Color(0xFF1E293B),
                RoundedCornerShape(17.dp)
            )
    ) {

        Column(
            modifier = Modifier.padding(15.dp)
        ) {

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {

                Column(
                    modifier = Modifier.weight(1f)
                ) {

                    Text(
                        String.format(
                            Locale.US,
                            "%02d:%02d",
                            alarm.hour,
                            alarm.minute
                        ),
                        color = if (alarm.enabled) Color.White else IW_MUTED,
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )

                    Text(
                        alarm.label,
                        color = IW_TEXT,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Switch(
                    checked = alarm.enabled,
                    onCheckedChange = onToggle
                )
            }

            Spacer(Modifier.height(8.dp))

            Text(
                repeatDaysText(alarm),
                color = IW_BLUE,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )

            Spacer(Modifier.height(5.dp))

            Text(
                "MISSIONS: ${alarm.missions.joinToString(", ").uppercase()}",
                color = IW_MUTED,
                fontSize = 10.sp
            )

            Text(
                "DIFFICULTY: ${alarm.difficulty.uppercase()} • " +
                    "MISSION TIMER: ${alarm.timeoutSec}s",
                color = IW_MUTED,
                fontSize = 10.sp
            )

            Text(
                "AUDIO: ${
                    alarm.audioFilePath?.let {
                        File(it).name
                    } ?: "BUILT-IN SIREN"
                }",
                color = IW_MUTED,
                fontSize = 10.sp,
                maxLines = 1
            )

            if (alarm.speakLabel) {

                Text(
                    "SPOKEN LABEL: ON",
                    color = IW_GREEN,
                    fontSize = 10.sp
                )
            }

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {

                TextButton(onClick = onEdit) {
                    Text(
                        "EDIT",
                        color = IW_BLUE,
                        fontWeight = FontWeight.Bold
                    )
                }

                TextButton(onClick = onTest) {
                    Text(
                        "TEST",
                        color = IW_GREEN,
                        fontWeight = FontWeight.Bold
                    )
                }

                TextButton(onClick = onDelete) {
                    Text(
                        "DELETE",
                        color = IW_RED,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

// ================================================================
// CREATE / EDIT ALARM DIALOG
// ================================================================

@Composable
private fun AlarmEditorDialog(
    alarm: AlarmItem?,
    onDismiss: () -> Unit,
    onSave: (AlarmItem) -> Unit
) {

    val context = LocalContext.current

    val initialAlarm = remember(alarm?.id) {

        alarm ?: run {

            val now = Calendar.getInstance()

            AlarmItem(
                id = (
                    System.currentTimeMillis() % Int.MAX_VALUE
                ).toInt(),
                hour = now.get(Calendar.HOUR_OF_DAY),
                minute = (now.get(Calendar.MINUTE) + 2) % 60,
                label = "Wake Up",
                enabled = true,
                missions = listOf("typing", "shake"),
                timeoutSec = 40,
                difficulty = "normal",
                oneTime = false,
                repeatDays = (1..7).toList(),
                audioFilePath = null,
                speakLabel = false
            )
        }
    }

    var hour by remember(initialAlarm.id) {
        mutableIntStateOf(initialAlarm.hour)
    }

    var minute by remember(initialAlarm.id) {
        mutableIntStateOf(initialAlarm.minute)
    }

    var label by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.label)
    }

    var enabled by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.enabled)
    }

    var missions by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.missions.toSet())
    }

    var difficulty by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.difficulty)
    }

    var timeoutText by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.timeoutSec.toString())
    }

    var oneTime by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.oneTime)
    }

    var repeatDays by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.repeatDays)
    }

    var audioFilePath by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.audioFilePath)
    }

    var speakLabel by remember(initialAlarm.id) {
        mutableStateOf(initialAlarm.speakLabel)
    }

    var audioError by remember {
        mutableStateOf<String?>(null)
    }

    var previewMessage by remember {
        mutableStateOf<String?>(null)
    }

    var previewPlayer by remember {
        mutableStateOf<MediaPlayer?>(null)
    }

    var previewing by remember {
        mutableStateOf(false)
    }

    // ------------------------------------------------------------
    // AUDIO PICKER
    // ------------------------------------------------------------

    val audioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->

        if (uri != null) {

            val file = copyAudioToPrivateStorage(
                context,
                uri,
                initialAlarm.id
            )

            if (file != null) {

                audioFilePath = file.absolutePath

                audioError = null
                previewMessage = "Audio imported successfully."

            } else {

                audioError = "Unable to import this audio file."
            }
        }
    }

    // ------------------------------------------------------------
    // AUDIO PREVIEW
    // ------------------------------------------------------------

    fun stopPreview() {

        val player = previewPlayer

        previewPlayer = null
        previewing = false

        try {
            player?.stop()
        } catch (_: Exception) {
        }

        try {
            player?.release()
        } catch (_: Exception) {
        }
    }

    fun startPreview() {

        val path = audioFilePath

        if (path.isNullOrBlank()) {
            previewMessage = "Select an audio file first."
            return
        }

        val file = File(path)

        if (!file.exists()) {
            audioError = "The selected audio file is unavailable."
            return
        }

        stopPreview()

        try {

            val player = MediaPlayer()

            previewPlayer = player

            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(
                        AudioAttributes.CONTENT_TYPE_MUSIC
                    )
                    .build()
            )

            player.setOnPreparedListener { prepared ->

                try {
                    prepared.start()
                    previewing = true
                    previewMessage = "Preview playing."
                } catch (_: Exception) {
                    audioError = "Unable to play this audio."
                    stopPreview()
                }
            }

            player.setOnCompletionListener {

                stopPreview()

                previewMessage = "Preview finished."
            }

            player.setOnErrorListener { _, _, _ ->

                audioError = "Audio preview failed."

                stopPreview()

                true
            }

            player.setDataSource(file.absolutePath)

            player.prepareAsync()

        } catch (_: Exception) {

            audioError = "Audio preview failed."

            stopPreview()
        }
    }

    DisposableEffect(Unit) {

        onDispose {
            try {
                previewPlayer?.release()
            } catch (_: Exception) {
            }
        }
    }

    // ------------------------------------------------------------
    // EDITOR UI
    // ------------------------------------------------------------

    AlertDialog(

        onDismissRequest = onDismiss,

        containerColor = IW_CARD,

        title = {

            Text(
                if (alarm == null) "CREATE ALARM" else "EDIT ALARM",
                color = Color.White,
                fontWeight = FontWeight.Black
            )
        },

        text = {

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 570.dp)
                    .verticalScroll(rememberScrollState()),

                verticalArrangement = Arrangement.spacedBy(11.dp)
            ) {

                // Alarm enable
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    Text(
                        "Alarm Enabled",
                        color = IW_TEXT,
                        fontWeight = FontWeight.Bold
                    )

                    Switch(
                        checked = enabled,
                        onCheckedChange = {
                            enabled = it
                        }
                    )
                }

                // Time picker
                Button(
                    onClick = {

                        TimePickerDialog(
                            context,
                            { _, selectedHour, selectedMinute ->

                                hour = selectedHour
                                minute = selectedMinute
                            },
                            hour,
                            minute,
                            true
                        ).show()
                    },

                    modifier = Modifier.fillMaxWidth(),

                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF1E293B)
                    )
                ) {

                    Text(
                        String.format(
                            Locale.US,
                            "%02d:%02d",
                            hour,
                            minute
                        ),
                        fontSize = 25.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Label
                OutlinedTextField(
                    value = label,
                    onValueChange = {
                        label = it
                    },
                    label = {
                        Text("Alarm Label")
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                HorizontalDivider(color = IW_BORDER)

                // One-time alarm
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {

                    Checkbox(
                        checked = oneTime,
                        onCheckedChange = {
                            oneTime = it
                        }
                    )

                    Text(
                        "One-Time Alarm",
                        color = IW_TEXT,
                        fontWeight = FontWeight.Bold
                    )
                }

                // Repeat days
                if (!oneTime) {

                    Text(
                        "REPEAT DAYS",
                        color = IW_MUTED,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )

                    val days = listOf(
                        "S" to Calendar.SUNDAY,
                        "M" to Calendar.MONDAY,
                        "T" to Calendar.TUESDAY,
                        "W" to Calendar.WEDNESDAY,
                        "T" to Calendar.THURSDAY,
                        "F" to Calendar.FRIDAY,
                        "S" to Calendar.SATURDAY
                    )

                    Row(
                        modifier = Modifier.horizontalScroll(
                            rememberScrollState()
                        ),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {

                        days.forEach { (name, day) ->

                            FilterChip(
                                selected = day in repeatDays,

                                onClick = {

                                    repeatDays = if (day in repeatDays) {
                                        repeatDays - day
                                    } else {
                                        repeatDays + day
                                    }.distinct()
                                },

                                label = {
                                    Text(name)
                                }
                            )
                        }
                    }

                    if (repeatDays.isEmpty()) {

                        Text(
                            "Select at least one repeat day.",
                            color = IW_RED,
                            fontSize = 10.sp
                        )
                    }
                }

                HorizontalDivider(color = IW_BORDER)

                // Missions
                Text(
                    "MISSIONS",
                    color = IW_MUTED,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )

                val missionOptions = listOf(
                    "typing" to "⌨ Typing",
                    "shake" to "📱 Motion",
                    "math" to "🧮 Math"
                )

                Column {

                    missionOptions.forEach { (id, name) ->

                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {

                            Checkbox(
                                checked = id in missions,

                                onCheckedChange = { selected ->

                                    missions = if (selected) {

                                        missions + id

                                    } else if (missions.size > 1) {

                                        missions - id

                                    } else {

                                        missions
                                    }
                                }
                            )

                            Text(
                                name,
                                color = IW_TEXT,
                                fontSize = 13.sp
                            )
                        }
                    }
                }

                // Difficulty
                Text(
                    "DIFFICULTY",
                    color = IW_MUTED,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )

                Row(
                    modifier = Modifier.horizontalScroll(
                        rememberScrollState()
                    ),
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {

                    listOf(
                        "easy",
                        "normal",
                        "insane"
                    ).forEach { option ->

                        FilterChip(
                            selected = difficulty == option,
                            onClick = {
                                difficulty = option
                            },
                            label = {
                                Text(option.uppercase())
                            }
                        )
                    }
                }

                // Non-typing mission timeout
                OutlinedTextField(
                    value = timeoutText,
                    onValueChange = {
                        timeoutText = it.filter { char ->
                            char.isDigit()
                        }.take(4)
                    },
                    label = {
                        Text("Other mission timeout (seconds)")
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Number
                    ),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    "Typing Lock uses its own inactivity timer and " +
                        "does not use this overall timeout.",
                    color = IW_MUTED,
                    fontSize = 10.sp
                )

                HorizontalDivider(color = IW_BORDER)

                // Custom audio
                Text(
                    "CUSTOM ALARM AUDIO",
                    color = IW_MUTED,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )

                Text(
                    audioFilePath?.let {
                        File(it).name
                    } ?: "Using built-in synthesized siren",
                    color = IW_BLUE,
                    fontSize = 11.sp,
                    maxLines = 2
                )

                Button(
                    onClick = {
                        audioPicker.launch(arrayOf("audio/*"))
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {

                    Text("CHOOSE AUDIO FILE")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {

                    OutlinedButton(
                        onClick = {
                            startPreview()
                        },
                        enabled = !audioFilePath.isNullOrBlank(),
                        modifier = Modifier.weight(1f)
                    ) {

                        Text(
                            if (previewing) "PREVIEWING" else "PREVIEW",
                            fontSize = 10.sp
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            stopPreview()
                            audioFilePath = null
                            audioError = null
                            previewMessage = "Using built-in siren."
                        },
                        enabled = !audioFilePath.isNullOrBlank(),
                        modifier = Modifier.weight(1f)
                    ) {

                        Text(
                            "RESET",
                            fontSize = 10.sp
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            stopPreview()
                        },
                        enabled = previewing,
                        modifier = Modifier.weight(1f)
                    ) {

                        Text(
                            "STOP",
                            fontSize = 10.sp
                        )
                    }
                }

                audioError?.let {

                    Text(
                        it,
                        color = IW_RED,
                        fontSize = 10.sp
                    )
                }

                previewMessage?.let {

                    Text(
                        it,
                        color = IW_GREEN,
                        fontSize = 10.sp
                    )
                }

                HorizontalDivider(color = IW_BORDER)

                // Spoken alarm label
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {

                    Column(
                        modifier = Modifier.weight(1f)
                    ) {

                        Text(
                            "Spoken Alarm Label",
                            color = IW_TEXT,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )

                        Text(
                            "Announce the alarm label before missions.",
                            color = IW_MUTED,
                            fontSize = 10.sp
                        )
                    }

                    Switch(
                        checked = speakLabel,
                        onCheckedChange = {
                            speakLabel = it
                        }
                    )
                }
            }
        },

        confirmButton = {

            Button(
                onClick = {

                    if (
                        label.isBlank() ||
                        (!oneTime && repeatDays.isEmpty()) ||
                        missions.isEmpty()
                    ) {
                        return@Button
                    }

                    stopPreview()

                    val saved = AlarmItem(
                        id = initialAlarm.id,
                        hour = hour,
                        minute = minute,
                        label = label.trim(),
                        enabled = enabled,
                        missions = missionOptionsForSave(missions),
                        timeoutSec = timeoutText
                            .toIntOrNull()
                            ?.coerceIn(5, 3600)
                            ?: 40,
                        difficulty = difficulty,
                        oneTime = oneTime,
                        repeatDays = repeatDays,
                        audioFilePath = audioFilePath,
                        speakLabel = speakLabel
                    )

                    onSave(saved)
                },

                colors = ButtonDefaults.buttonColors(
                    containerColor = IW_RED
                )
            ) {

                Text(
                    "SAVE ALARM",
                    fontWeight = FontWeight.Bold
                )
            }
        },

        dismissButton = {

            TextButton(
                onClick = {
                    stopPreview()
                    onDismiss()
                }
            ) {

                Text(
                    "CANCEL",
                    color = IW_MUTED
                )
            }
        }
    )
}

private fun missionOptionsForSave(
    missions: Set<String>
): List<String> {

    return listOf("typing", "shake", "math")
        .filter { it in missions }
        .ifEmpty { listOf("typing") }
}

// ================================================================
// CUSTOM TYPING SENTENCE MANAGER
// ================================================================

@Composable
private fun TypingPhraseManagerDialog(
    onDismiss: () -> Unit
) {

    val context = LocalContext.current

    var customPhrases by remember {
        mutableStateOf(
            TypingPhraseStorage.loadCustomPhrases(context)
        )
    }

    var newPhrase by remember {
        mutableStateOf("")
    }

    var error by remember {
        mutableStateOf<String?>(null)
    }

    AlertDialog(

        onDismissRequest = onDismiss,

        containerColor = IW_CARD,

        title = {
            Text(
                "TYPING SENTENCES",
                color = Color.White,
                fontWeight = FontWeight.Black
            )
        },

        text = {

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),

                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {

                Text(
                    "Built-in default sentences are always included.",
                    color = IW_MUTED,
                    fontSize = 11.sp
                )

                Text(
                    "YOUR CUSTOM PHRASES",
                    color = IW_BLUE,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp
                )

                if (customPhrases.isEmpty()) {

                    Text(
                        "No custom phrases added yet.",
                        color = IW_MUTED,
                        fontSize = 11.sp
                    )
                }

                customPhrases.forEach { phrase ->

                    Surface(
                        color = Color(0xFF1E293B),
                        shape = RoundedCornerShape(10.dp)
                    ) {

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {

                            Text(
                                phrase,
                                color = IW_TEXT,
                                fontSize = 11.sp,
                                modifier = Modifier.weight(1f)
                            )

                            TextButton(
                                onClick = {

                                    TypingPhraseStorage.removePhrase(
                                        context,
                                        phrase
                                    )

                                    customPhrases =
                                        TypingPhraseStorage.loadCustomPhrases(
                                            context
                                        )
                                }
                            ) {

                                Text(
                                    "REMOVE",
                                    color = IW_RED,
                                    fontSize = 9.sp
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = IW_BORDER)

                OutlinedTextField(
                    value = newPhrase,
                    onValueChange = {
                        newPhrase = it
                        error = null
                    },
                    label = {
                        Text("Add your sentence")
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                error?.let {

                    Text(
                        it,
                        color = IW_RED,
                        fontSize = 10.sp
                    )
                }

                Button(
                    onClick = {

                        val added = TypingPhraseStorage.addPhrase(
                            context,
                            newPhrase
                        )

                        if (added) {

                            customPhrases =
                                TypingPhraseStorage.loadCustomPhrases(
                                    context
                                )

                            newPhrase = ""
                            error = null

                        } else {

                            error =
                                "Phrase must be 3–240 characters and not a duplicate."
                        }
                    },

                    modifier = Modifier.fillMaxWidth(),

                    colors = ButtonDefaults.buttonColors(
                        containerColor = IW_GREEN,
                        contentColor = Color.Black
                    )
                ) {

                    Text(
                        "ADD SENTENCE",
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        },

        confirmButton = {

            TextButton(
                onClick = onDismiss
            ) {

                Text(
                    "DONE",
                    color = IW_GREEN
                )
            }
        }
    )
}
