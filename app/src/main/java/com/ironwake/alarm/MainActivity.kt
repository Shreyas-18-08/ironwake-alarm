package com.ironwake.alarm

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.Calendar

class MainActivity : ComponentActivity() {

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Request Android 13+ notification permission for full-screen alarm alerts
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        // Ensure enabled alarms are scheduled with AlarmManager
        AlarmScheduler.scheduleAllEnabled(this)

        setContent {
            IronWakeDashboard()
        }
    }
}

private fun isAccessibilityGuardEnabled(context: Context): Boolean {
    return try {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        enabled.contains("${context.packageName}/${PowerMenuGuardService::class.java.name}") ||
            enabled.contains("${context.packageName}/.PowerMenuGuardService")
    } catch (_: Exception) {
        false
    }
}

@Composable
private fun IronWakeDashboard() {
    val context = LocalContext.current
    var alarms by remember { mutableStateOf(AlarmStorage.loadAlarms(context)) }
    var showCreateDialog by remember { mutableStateOf(false) }

    fun saveAndRefresh(updated: List<AlarmItem>) {
        alarms = updated
        AlarmStorage.saveAlarms(context, updated)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF020617))
            .systemBarsPadding()
            .padding(16.dp)
    ) {
        // Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "IRONWAKE",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "Native Unstoppable Alarm APK",
                    color = Color(0xFFF43F5E),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Button(
                onClick = { showCreateDialog = true },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48)),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text("+ NEW", fontWeight = FontWeight.ExtraBold, color = Color.White)
            }
        }

        Spacer(Modifier.height(14.dp))

        // Hardware Shield Setup Panel (auto-refreshes when returning from Android Settings)
        ShieldPermissionsCard(context)

        Spacer(Modifier.height(14.dp))

        // Instant Trigger Test Button
        Button(
            onClick = {
                val target = alarms.firstOrNull { it.enabled } ?: alarms.firstOrNull()
                    ?: AlarmItem(999, 7, 0, "Instant Test Siren", true, listOf("typing", "shake"), 40, "normal")
                AlarmScheduler.triggerImmediately(context, target)
            },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text("🚨 TEST UNSTOPPABLE SIREN NOW", fontWeight = FontWeight.Black, color = Color.White)
        }

        Spacer(Modifier.height(16.dp))

        Text(
            text = "ARMED ALARMS",
            color = Color(0xFF94A3B8),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        Spacer(Modifier.height(8.dp))

        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            items(alarms, key = { it.id }) { alarm ->
                AlarmCard(
                    alarm = alarm,
                    onToggle = { enabled ->
                        val updated = alarms.map { if (it.id == alarm.id) it.copy(enabled = enabled) else it }
                        saveAndRefresh(updated)
                        if (enabled) AlarmScheduler.schedule(context, alarm.copy(enabled = true))
                        else AlarmScheduler.cancel(context, alarm.id)
                    },
                    onTest = { AlarmScheduler.triggerImmediately(context, alarm) },
                    onDelete = {
                        AlarmScheduler.cancel(context, alarm.id)
                        saveAndRefresh(alarms.filterNot { it.id == alarm.id })
                    }
                )
            }
        }
    }

    if (showCreateDialog) {
        CreateAlarmDialog(
            context = context,
            onDismiss = { showCreateDialog = false },
            onSave = { newAlarm ->
                val updated = alarms + newAlarm
                saveAndRefresh(updated)
                AlarmScheduler.schedule(context, newAlarm)
                showCreateDialog = false
            }
        )
    }
}

@Composable
private fun ShieldPermissionsCard(context: Context) {
    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    var dndGranted by remember { mutableStateOf(nm.isNotificationPolicyAccessGranted) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var exactGranted by remember {
        mutableStateOf(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true)
    }
    var guardGranted by remember { mutableStateOf(isAccessibilityGuardEnabled(context)) }

    // Re-check every permission automatically whenever user returns from Settings
    DisposableEffect(context) {
        val activity = context as? ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                dndGranted = nm.isNotificationPolicyAccessGranted
                overlayGranted = Settings.canDrawOverlays(context)
                exactGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
                guardGranted = isAccessibilityGuardEnabled(context)
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose {
            activity?.lifecycle?.removeObserver(observer)
        }
    }

    Surface(
        color = Color(0xFF0F172A),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF1E293B), RoundedCornerShape(18.dp))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "🛡️ HARDWARE SHIELD PERMISSIONS (TAP TO ENABLE)",
                color = Color(0xFF94A3B8),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ShieldButton(
                    text = if (dndGranted) "DND: ON ✓" else "Enable DND Bypass",
                    active = dndGranted,
                    modifier = Modifier.weight(1f)
                ) {
                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                }
                ShieldButton(
                    text = if (overlayGranted) "Overlay: ON ✓" else "Enable Lock Overlay",
                    active = overlayGranted,
                    modifier = Modifier.weight(1f)
                ) {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                ShieldButton(
                    text = if (exactGranted) "Exact: ON ✓" else "Allow Exact Alarm",
                    active = exactGranted,
                    modifier = Modifier.weight(1f)
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        context.startActivity(
                            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}"))
                        )
                    }
                }
                ShieldButton(
                    text = if (guardGranted) "Power Guard: ON ✓" else "Power-Off Guard",
                    active = guardGranted,
                    modifier = Modifier.weight(1f)
                ) {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        }
    }
}

@Composable
private fun ShieldButton(text: String, active: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (active) Color(0xFF065F46) else Color(0xFF1E293B),
            contentColor = if (active) Color(0xFF6EE7B7) else Color(0xFFFBBF24)
        ),
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
        modifier = modifier.height(38.dp)
    ) {
        Text(text, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun AlarmCard(
    alarm: AlarmItem,
    onToggle: (Boolean) -> Unit,
    onTest: () -> Unit,
    onDelete: () -> Unit
) {
    val timeText = "%02d:%02d".format(alarm.hour, alarm.minute)

    Surface(
        color = Color(0xFF0F172A),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, if (alarm.enabled) Color(0xFF334155) else Color(0xFF1E293B), RoundedCornerShape(18.dp))
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = timeText,
                        color = if (alarm.enabled) Color.White else Color(0xFF64748B),
                        fontSize = 32.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(alarm.label, color = Color(0xFFCBD5E1), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
                Switch(
                    checked = alarm.enabled,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFFE11D48))
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Missions: ${alarm.missions.joinToString(", ").uppercase()} • ${alarm.difficulty.uppercase()} • ${alarm.timeoutSec}s limit",
                color = Color(0xFF94A3B8),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = onTest) {
                    Text("▶ TRIGGER NOW", color = Color(0xFFFB7185), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                TextButton(onClick = onDelete) {
                    Text("DELETE", color = Color(0xFF64748B), fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun CreateAlarmDialog(
    context: Context,
    onDismiss: () -> Unit,
    onSave: (AlarmItem) -> Unit
) {
    val now = Calendar.getInstance()
    var hour by remember { mutableIntStateOf(now.get(Calendar.HOUR_OF_DAY)) }
    var minute by remember { mutableIntStateOf((now.get(Calendar.MINUTE) + 2) % 60) }
    var label by remember { mutableStateOf("Wake Up — No Excuses") }
    var useTyping by remember { mutableStateOf(true) }
    var useShake by remember { mutableStateOf(true) }
    var useMath by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0F172A),
        titleContentColor = Color.White,
        title = { Text("New Unstoppable Alarm", fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        TimePickerDialog(context, { _, h, m -> hour = h; minute = m }, hour, minute, true).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E293B)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "Time: %02d:%02d (Tap to Change)".format(hour, minute),
                        fontSize = 18.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color.White
                    )
                }

                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Alarm Label") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    )
                )

                Text("Mandatory Missions:", color = Color(0xFFCBD5E1), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = useTyping, onCheckedChange = { useTyping = it })
                    Text("⌨️ Typing Lock", color = Color.White)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = useShake, onCheckedChange = { useShake = it })
                    Text("📱 Shake Force (Accelerometer)", color = Color.White)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = useMath, onCheckedChange = { useMath = it })
                    Text("🧮 Math Blitz", color = Color.White)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val selected = buildList {
                        if (useTyping) add("typing")
                        if (useShake) add("shake")
                        if (useMath) add("math")
                    }.ifEmpty { listOf("typing") }

                    onSave(
                        AlarmItem(
                            id = (System.currentTimeMillis() % 100000).toInt(),
                            hour = hour,
                            minute = minute,
                            label = label.ifBlank { "Unstoppable Alarm" },
                            enabled = true,
                            missions = selected,
                            timeoutSec = 40,
                            difficulty = "normal"
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE11D48))
            ) {
                Text("ARM ALARM", fontWeight = FontWeight.Bold, color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = Color(0xFF94A3B8)) }
        }
    )
}
