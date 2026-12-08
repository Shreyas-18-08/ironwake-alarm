package com.ironwake.alarm

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

/* =========================================================================
 * DATA MODELS & GLOBAL RUNTIME STATE
 * ========================================================================= */
data class AlarmItem(
    val id: Int,
    val hour: Int,
    val minute: Int,
    val label: String,
    val enabled: Boolean = true,
    val missions: List<String> = listOf("typing", "shake"),
    val timeoutSec: Int = 40,
    val difficulty: String = "normal" // "easy" | "normal" | "insane"
)

object AlarmState {
    @Volatile var isRinging: Boolean = false
    @Volatile var isSirenPausedForMission: Boolean = false
    @Volatile var intensityLevel: Int = 1
    @Volatile var activeAlarm: AlarmItem? = null
}

/* =========================================================================
 * LOCAL STORAGE (SharedPreferences JSON)
 * ========================================================================= */
object AlarmStorage {
    private const val PREF_NAME = "ironwake_native_prefs"
    private const val KEY_ALARMS = "alarms_json"

    fun loadAlarms(context: Context): List<AlarmItem> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ALARMS, null)
        if (raw.isNullOrEmpty()) {
            val defaults = listOf(
                AlarmItem(1001, 6, 30, "Morning Grind — Unstoppable", true, listOf("typing", "shake"), 40, "normal"),
                AlarmItem(1002, 7, 15, "Nuclear Failsafe", true, listOf("math", "shake"), 35, "insane")
            )
            saveAlarms(context, defaults)
            return defaults
        }
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val mArr = o.optJSONArray("missions")
                val missions = mutableListOf<String>()
                if (mArr != null) {
                    for (j in 0 until mArr.length()) missions.add(mArr.getString(j))
                }
                if (missions.isEmpty()) missions.add("typing")
                AlarmItem(
                    id = o.getInt("id"),
                    hour = o.getInt("hour"),
                    minute = o.getInt("minute"),
                    label = o.optString("label", "Unstoppable Alarm"),
                    enabled = o.optBoolean("enabled", true),
                    missions = missions,
                    timeoutSec = o.optInt("timeoutSec", 40),
                    difficulty = o.optString("difficulty", "normal")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveAlarms(context: Context, list: List<AlarmItem>) {
        val arr = JSONArray()
        list.forEach { a ->
            val o = JSONObject().apply {
                put("id", a.id)
                put("hour", a.hour)
                put("minute", a.minute)
                put("label", a.label)
                put("enabled", a.enabled)
                put("timeoutSec", a.timeoutSec)
                put("difficulty", a.difficulty)
                put("missions", JSONArray(a.missions))
            }
            arr.put(o)
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ALARMS, arr.toString())
            .apply()
    }
}

/* =========================================================================
 * EXACT ALARM SCHEDULER (Survives Doze Mode via AlarmClock API)
 * ========================================================================= */
object AlarmScheduler {
    fun schedule(context: Context, alarm: AlarmItem) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !alarmManager.canScheduleExactAlarms()) {
            return
        }

        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, alarm.hour)
            set(Calendar.MINUTE, alarm.minute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }

        val intent = Intent(context, AlarmReceiver::class.java).apply {
            putExtra("ALARM_ID", alarm.id)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            alarm.id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val showIntent = PendingIntent.getActivity(
            context,
            alarm.id,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val clockInfo = AlarmManager.AlarmClockInfo(cal.timeInMillis, showIntent)
        alarmManager.setAlarmClock(clockInfo, pi)
    }

    fun cancel(context: Context, alarmId: Int) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, AlarmReceiver::class.java)
        val pi = PendingIntent.getBroadcast(
            context,
            alarmId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager.cancel(pi)
    }

    fun scheduleAllEnabled(context: Context) {
        AlarmStorage.loadAlarms(context).filter { it.enabled }.forEach { schedule(context, it) }
    }

    fun triggerImmediately(context: Context, alarm: AlarmItem) {
        val serviceIntent = Intent(context, AlarmForegroundService::class.java).apply {
            action = AlarmForegroundService.ACTION_START_ALARM
            putExtra("ALARM_ID", alarm.id)
            putExtra("ALARM_LABEL", alarm.label)
            putExtra("ALARM_TIMEOUT", alarm.timeoutSec)
            putExtra("ALARM_DIFFICULTY", alarm.difficulty)
            putStringArrayListExtra("ALARM_MISSIONS", ArrayList(alarm.missions))
        }
        context.startForegroundService(serviceIntent)
    }
}

/* =========================================================================
 * BROADCAST RECEIVERS (Alarm Fire + Reboot Recovery)
 * ========================================================================= */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra("ALARM_ID", -1)
        val alarm = AlarmStorage.loadAlarms(context).find { it.id == id }
            ?: AlarmItem(id, 7, 0, "Unstoppable Alarm", true, listOf("typing", "shake"), 40, "normal")

        if (alarm.enabled) {
            AlarmScheduler.schedule(context, alarm)
        }
        AlarmScheduler.triggerImmediately(context, alarm)
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            intent.action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            AlarmScheduler.scheduleAllEnabled(context)
        }
    }
}

/* =========================================================================
 * UNSTOPPABLE FOREGROUND SIREN SERVICE
 * ========================================================================= */
class AlarmForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "ironwake_critical_alarm_channel"
        const val NOTIF_ID = 9001
        const val ACTION_START_ALARM = "com.ironwake.START_ALARM"
        const val ACTION_PAUSE_FOR_MISSION = "com.ironwake.PAUSE_MISSION"
        const val ACTION_RESUME_ESCALATED = "com.ironwake.RESUME_ESCALATED"
        const val ACTION_DISMISS_COMPLETE = "com.ironwake.DISMISS_COMPLETE"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var audioThread: Thread? = null
    private var vibrator: Vibrator? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val volumeEnforcerRunnable = object : Runnable {
        override fun run() {
            if (!AlarmState.isRinging) return
            enforceMaximumAlarmVolume()
            mainHandler.postDelayed(this, 400L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE_FOR_MISSION -> {
                AlarmState.isSirenPausedForMission = true
                stopVibration()
                return START_STICKY
            }

            ACTION_RESUME_ESCALATED -> {
                AlarmState.isSirenPausedForMission = false
                AlarmState.intensityLevel = (AlarmState.intensityLevel + 1).coerceAtMost(5)
                enforceMaximumAlarmVolume()
                startVibrationLoop()
                launchLockScreen()
                return START_STICKY
            }

            ACTION_DISMISS_COMPLETE -> {
                stopAlarmAndSelf()
                return START_NOT_STICKY
            }

            else -> {
                val id = intent?.getIntExtra("ALARM_ID", 1001) ?: 1001
                val label = intent?.getStringExtra("ALARM_LABEL") ?: "WAKE UP — NO EXCUSES"
                val timeout = intent?.getIntExtra("ALARM_TIMEOUT", 40) ?: 40
                val diff = intent?.getStringExtra("ALARM_DIFFICULTY") ?: "normal"
                val missions = intent?.getStringArrayListExtra("ALARM_MISSIONS") ?: arrayListOf("typing", "shake")

                AlarmState.activeAlarm = AlarmItem(id, 0, 0, label, true, missions, timeout, diff)
                AlarmState.isRinging = true
                AlarmState.isSirenPausedForMission = false
                AlarmState.intensityLevel = 1

                createNotificationChannel()
                val notification = buildFullScreenNotification(label)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                } else {
                    startForeground(NOTIF_ID, notification)
                }

                acquireWakeLock()
                enforceMaximumAlarmVolume()
                mainHandler.removeCallbacks(volumeEnforcerRunnable)
                mainHandler.post(volumeEnforcerRunnable)
                startSynthesizedSiren()
                startVibrationLoop()
                launchLockScreen()

                return START_STICKY
            }
        }
    }

    private fun enforceMaximumAlarmVolume() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted &&
                nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
            ) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
            }

            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
        } catch (_: Exception) {}
    }

    private fun startSynthesizedSiren() {
        if (audioThread?.isAlive == true) return
        audioThread = thread(isDaemon = true, name = "IronWakeSirenThread") {
            val sampleRate = 22050
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf, sampleRate / 4)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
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
                .setBufferSizeInBytes(bufferSize * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            val chunk = ShortArray(2048)
            var phase = 0.0
            var stepCounter = 0

            try {
                track.play()
                while (AlarmState.isRinging) {
                    if (AlarmState.isSirenPausedForMission) {
                        chunk.fill(0)
                        track.write(chunk, 0, chunk.size)
                        Thread.sleep(60)
                        continue
                    }

                    val level = AlarmState.intensityLevel
                    val freq = if ((stepCounter / 4) % 2 == 0) {
                        880.0 + (level * 45.0)
                    } else {
                        660.0 + (level * 30.0)
                    }
                    val phaseInc = 2.0 * PI * freq / sampleRate

                    for (i in chunk.indices) {
                        val raw = sin(phase) + 0.35 * sin(phase * 3.0)
                        val clipped = raw.coerceIn(-1.0, 1.0)
                        chunk[i] = (clipped * Short.MAX_VALUE * 0.92).toInt().toShort()
                        phase += phaseInc
                        if (phase > 2.0 * PI) phase -= 2.0 * PI
                    }
                    track.write(chunk, 0, chunk.size)
                    stepCounter++
                }
            } catch (_: Exception) {
            } finally {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {}
            }
        }
    }

    private fun startVibrationLoop() {
        try {
            vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                vm.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            val pattern = longArrayOf(0, 500, 200, 500, 300)
            vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
        } catch (_: Exception) {}
    }

    private fun stopVibration() {
        try {
            vibrator?.cancel()
        } catch (_: Exception) {}
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IRONWAKE::UnstoppableAlarmWakeLock")
            wakeLock?.acquire(15 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun launchLockScreen() {
        val intent = Intent(this, AlarmLockActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        startActivity(intent)
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "IRONWAKE Critical Alarms",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Unstoppable Mission Alarm Alerts"
            setBypassDnd(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setSound(null, null)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildFullScreenNotification(label: String): Notification {
        val lockIntent = Intent(this, AlarmLockActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val fullScreenPi = PendingIntent.getActivity(
            this,
            0,
            lockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("IRONWAKE ALARM ACTIVE")
            .setContentText("$label — Complete missions to dismiss!")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullScreenPi, true)
            .build()
    }

    private fun stopAlarmAndSelf() {
        AlarmState.isRinging = false
        AlarmState.isSirenPausedForMission = false
        mainHandler.removeCallbacks(volumeEnforcerRunnable)
        stopVibration()
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        AlarmState.isRinging = false
        mainHandler.removeCallbacks(volumeEnforcerRunnable)
        stopVibration()
        super.onDestroy()
    }
}
