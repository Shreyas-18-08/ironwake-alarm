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
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.sin

// ================================================================
// DATA MODEL
// ================================================================

data class AlarmItem(
    val id: Int,
    val hour: Int,
    val minute: Int,
    val label: String,
    val enabled: Boolean = true,
    val missions: List<String> = listOf("typing", "shake"),
    val timeoutSec: Int = 40,
    val difficulty: String = "normal",

    // v2.0 fields
    val oneTime: Boolean = false,
    val repeatDays: List<Int> = (1..7).toList(),
    val audioFilePath: String? = null,
    val speakLabel: Boolean = false
)

// ================================================================
// GLOBAL ALARM STATE
// ================================================================

object AlarmState {
    @Volatile var isRinging: Boolean = false
    @Volatile var isSirenPausedForMission: Boolean = false
    @Volatile var intensityLevel: Int = 1
    @Volatile var activeAlarm: AlarmItem? = null
}

// ================================================================
// ALARM STORAGE
// Backwards-compatible JSON loading for v1.0
// ================================================================

object AlarmStorage {

    private const val PREF_NAME = "ironwake_native_prefs"
    private const val KEY_ALARMS = "alarms_json"

    fun loadAlarms(context: Context): List<AlarmItem> {

        val prefs = context.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        )

        val raw = prefs.getString(KEY_ALARMS, null)

        if (raw.isNullOrBlank()) {

            val defaults = listOf(
                AlarmItem(
                    1001,
                    6,
                    30,
                    "Morning Grind",
                    true,
                    listOf("typing", "shake"),
                    40,
                    "normal"
                ),
                AlarmItem(
                    1002,
                    7,
                    15,
                    "Nuclear Failsafe",
                    true,
                    listOf("math", "shake"),
                    35,
                    "insane"
                )
            )

            saveAlarms(context, defaults)
            return defaults
        }

        return try {

            val array = JSONArray(raw)

            (0 until array.length()).mapNotNull { index ->

                val obj = array.optJSONObject(index)
                    ?: return@mapNotNull null

                val id = obj.optInt("id", -1)

                if (id < 0) return@mapNotNull null

                // Missions
                val missionArray = obj.optJSONArray("missions")
                val missions = mutableListOf<String>()

                if (missionArray != null) {
                    for (i in 0 until missionArray.length()) {
                        missionArray.optString(i)
                            .takeIf { it.isNotBlank() }
                            ?.let { missions.add(it) }
                    }
                }

                if (missions.isEmpty()) {
                    missions.add("typing")
                }

                // Repeat days
                val daysArray = obj.optJSONArray("repeatDays")

                val repeatDays = if (daysArray == null) {
                    // v1.0 alarms behaved as daily alarms.
                    (1..7).toList()
                } else {
                    (0 until daysArray.length())
                        .map { daysArray.optInt(it) }
                        .filter { it in 1..7 }
                        .distinct()
                }

                val oneTime = obj.optBoolean("oneTime", false)

                AlarmItem(
                    id = id,
                    hour = obj.optInt("hour", 7).coerceIn(0, 23),
                    minute = obj.optInt("minute", 0).coerceIn(0, 59),
                    label = obj.optString(
                        "label",
                        "Unstoppable Alarm"
                    ),
                    enabled = obj.optBoolean("enabled", true),
                    missions = missions,
                    timeoutSec = obj.optInt(
                        "timeoutSec",
                        40
                    ).coerceIn(5, 3600),
                    difficulty = obj.optString(
                        "difficulty",
                        "normal"
                    ).lowercase().let {
                        if (it in listOf("easy", "normal", "insane")) {
                            it
                        } else {
                            "normal"
                        }
                    },
                    oneTime = oneTime,
                    repeatDays = repeatDays,
                    audioFilePath = obj.optString(
                        "audioFilePath",
                        ""
                    ).takeIf { it.isNotBlank() && it != "null" },
                    speakLabel = obj.optBoolean(
                        "speakLabel",
                        false
                    )
                )
            }

        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveAlarms(
        context: Context,
        list: List<AlarmItem>
    ) {
        val array = JSONArray()

        list.forEach { alarm ->
            val obj = JSONObject().apply {
                put("id", alarm.id)
                put("hour", alarm.hour)
                put("minute", alarm.minute)
                put("label", alarm.label)
                put("enabled", alarm.enabled)
                put("timeoutSec", alarm.timeoutSec)
                put("difficulty", alarm.difficulty)
                put("missions", JSONArray(alarm.missions))
                put("oneTime", alarm.oneTime)
                put("repeatDays", JSONArray(alarm.repeatDays))
                put("audioFilePath", alarm.audioFilePath ?: "")
                put("speakLabel", alarm.speakLabel)
            }
            array.put(obj)
        }

        context.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        ).edit()
            .putString(KEY_ALARMS, array.toString())
            .apply()
    }

    fun createUniqueId(context: Context): Int {
        val usedIds = loadAlarms(context)
            .map { it.id }
            .toHashSet()

        var candidate = (usedIds.maxOrNull()?.toLong() ?: 1000L) + 1L

        if (candidate > Int.MAX_VALUE || candidate <= 0L) {
            candidate = 1L
        }

        while (candidate.toInt() in usedIds) {
            candidate++
            if (candidate > Int.MAX_VALUE) {
                candidate = 1L
            }
        }

        return candidate.toInt()
    }
}

// ================================================================
// CUSTOM TYPING SENTENCES
// ================================================================

object TypingPhraseStorage {

    private const val PREF_NAME = "ironwake_native_prefs"
    private const val KEY_CUSTOM_PHRASES = "custom_typing_phrases"

    val defaultPhrases = listOf(
        "I am awake and in full control of my day.",
        "Discipline beats comfort every single morning.",
        "No snooze no excuses I am getting up right now.",
        "Wake up stand up and dominate today.",
        "Success starts the exact second the alarm rings."
    )

    fun loadCustomPhrases(context: Context): List<String> {

        val raw = context.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        ).getString(KEY_CUSTOM_PHRASES, null)
            ?: return emptyList()

        return try {

            val array = JSONArray(raw)

            (0 until array.length())
                .map { array.optString(it) }
                .filter { it.isNotBlank() }

        } catch (_: Exception) {
            emptyList()
        }
    }

    fun loadPhrases(context: Context): List<String> {
        return (defaultPhrases + loadCustomPhrases(context))
            .distinct()
    }

    fun addPhrase(
        context: Context,
        phrase: String
    ): Boolean {

        val clean = phrase.trim()

        if (clean.length !in 3..240) return false

        val custom = loadCustomPhrases(context)

        if (custom.any { it.equals(clean, true) }) {
            return false
        }

        if (defaultPhrases.any { it.equals(clean, true) }) {
            return false
        }

        saveCustomPhrases(context, custom + clean)

        return true
    }

    fun removePhrase(
        context: Context,
        phrase: String
    ): Boolean {

        val custom = loadCustomPhrases(context)

        val updated = custom.filterNot {
            it == phrase
        }

        if (updated.size == custom.size) return false

        saveCustomPhrases(context, updated)

        return true
    }

    private fun saveCustomPhrases(
        context: Context,
        phrases: List<String>
    ) {

        val array = JSONArray()

        phrases.forEach {
            array.put(it)
        }

        context.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        ).edit()
            .putString(KEY_CUSTOM_PHRASES, array.toString())
            .apply()
    }
}

// ================================================================
// EXACT ALARM SCHEDULER
// ================================================================

object AlarmScheduler {

    private fun nextTriggerTime(alarm: AlarmItem): Long? {

        val now = System.currentTimeMillis()

        val allowedDays = alarm.repeatDays
            .filter { it in 1..7 }
            .ifEmpty { (1..7).toList() }

        for (offset in 0..7) {

            val candidate = Calendar.getInstance()

            candidate.add(Calendar.DAY_OF_YEAR, offset)

            candidate.set(Calendar.HOUR_OF_DAY, alarm.hour)
            candidate.set(Calendar.MINUTE, alarm.minute)
            candidate.set(Calendar.SECOND, 0)
            candidate.set(Calendar.MILLISECOND, 0)

            if (candidate.timeInMillis <= now) continue

            if (
                alarm.oneTime ||
                candidate.get(Calendar.DAY_OF_WEEK) in allowedDays
            ) {
                return candidate.timeInMillis
            }
        }

        return null
    }

    fun schedule(
        context: Context,
        alarm: AlarmItem
    ) {

        cancel(context, alarm.id)

        if (!alarm.enabled) return

        val alarmManager = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !alarmManager.canScheduleExactAlarms()
        ) {
            return
        }

        val triggerAt = nextTriggerTime(alarm) ?: return

        val receiverIntent = Intent(
            context,
            AlarmReceiver::class.java
        ).apply {
            putExtra("ALARM_ID", alarm.id)
        }

        val receiverPendingIntent = PendingIntent.getBroadcast(
            context,
            alarm.id,
            receiverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val dashboardIntent = Intent(
            context,
            MainActivity::class.java
        )

        val dashboardPendingIntent = PendingIntent.getActivity(
            context,
            alarm.id,
            dashboardIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val alarmClockInfo = AlarmManager.AlarmClockInfo(
            triggerAt,
            dashboardPendingIntent
        )

        try {
            alarmManager.setAlarmClock(
                alarmClockInfo,
                receiverPendingIntent
            )
        } catch (_: SecurityException) {
            // Exact alarm permission may have been revoked.
        }
    }

    /**
     * Schedules a one-off snooze without modifying the saved alarm.
     * A separate PendingIntent identity prevents it from replacing the
     * alarm's normal repeating/one-time schedule.
     */
    fun scheduleSnooze(
        context: Context,
        alarm: AlarmItem
    ) {
        val alarmManager = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager

        val snoozeIntent = Intent(
            context,
            AlarmReceiver::class.java
        ).apply {
            action = "com.ironwake.ACTION_SNOOZE"
            putExtra("ALARM_ID", alarm.id)
        }

        val snoozeRequestCode = alarm.id xor 0x5A5A5A5A

        val snoozePendingIntent = PendingIntent.getBroadcast(
            context,
            snoozeRequestCode,
            snoozeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val triggerAt = System.currentTimeMillis() + 5 * 60 * 1000L

        try {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !alarmManager.canScheduleExactAlarms()
            ) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    snoozePendingIntent
                )
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    snoozePendingIntent
                )
            }
        } catch (_: SecurityException) {
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    snoozePendingIntent
                )
            } catch (_: Exception) {
                // OS restrictions may prevent even the fallback.
            }
        }
    }

    fun cancel(
        context: Context,
        alarmId: Int
    ) {

        val alarmManager = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager

        val intent = Intent(
            context,
            AlarmReceiver::class.java
        )

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            alarmId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    fun scheduleAllEnabled(context: Context) {

        AlarmStorage.loadAlarms(context)
            .filter { it.enabled }
            .forEach {
                schedule(context, it)
            }
    }

    fun triggerImmediately(
        context: Context,
        alarm: AlarmItem
    ) {

        val intent = Intent(
            context,
            AlarmForegroundService::class.java
        ).apply {

            action = AlarmForegroundService.ACTION_START_ALARM

            putExtra("ALARM_ID", alarm.id)
            putExtra("ALARM_LABEL", alarm.label)
            putExtra("ALARM_TIMEOUT", alarm.timeoutSec)
            putExtra("ALARM_DIFFICULTY", alarm.difficulty)

            putStringArrayListExtra(
                "ALARM_MISSIONS",
                ArrayList(alarm.missions)
            )
        }

        context.startForegroundService(intent)
    }
}

// ================================================================
// ALARM RECEIVER
// ================================================================

class AlarmReceiver : BroadcastReceiver() {

    override fun onReceive(
        context: Context,
        intent: Intent
    ) {

        val id = intent.getIntExtra("ALARM_ID", -1)

        if (id < 0) return

        val alarms = AlarmStorage.loadAlarms(context)

        val alarm = alarms.find {
            it.id == id
        } ?: return

        val isSnooze = intent.action == "com.ironwake.ACTION_SNOOZE"

        // A snooze is allowed even if a one-time alarm was disabled
        // after its original firing.
        if (!isSnooze && !alarm.enabled) return

        if (isSnooze) {
            AlarmScheduler.triggerImmediately(context, alarm)
            return
        }

        if (alarm.oneTime) {

            val updated = alarms.map {
                if (it.id == id) {
                    it.copy(enabled = false)
                } else {
                    it
                }
            }

            AlarmStorage.saveAlarms(context, updated)

        } else {

            // Calculate the next matching weekday.
            AlarmScheduler.schedule(context, alarm)
        }

        AlarmScheduler.triggerImmediately(context, alarm)
    }
}

// ================================================================
// BOOT RECEIVER
// ================================================================

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(
        context: Context,
        intent: Intent
    ) {

        if (
            intent.action == Intent.ACTION_BOOT_COMPLETED ||
            intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            intent.action == "android.intent.action.QUICKBOOT_POWERON"
        ) {
            AlarmScheduler.scheduleAllEnabled(context)
        }
    }
}

// ================================================================
// 45-SECOND WAKE-UP RECHECK SCHEDULER
// ================================================================

object WakeCheckScheduler {

    const val ACTION_MARK_AWAKE =
        "com.ironwake.ACTION_MARK_AWAKE"

    private const val ACTION_RECHECK =
        "com.ironwake.ACTION_WAKE_RECHECK"

    private const val REQUEST_CODE = 4501

    private const val NOTIFICATION_ID = 9045

    fun schedule(context: Context) {

        cancel(context)

        val alarmManager = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager

        val triggerAt = System.currentTimeMillis() + 45_000L

        val receiverIntent = Intent(
            context,
            WakeCheckReceiver::class.java
        ).apply {
            action = ACTION_RECHECK
        }

        val receiverPI = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            receiverIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val dashboardPI = PendingIntent.getActivity(
            context,
            REQUEST_CODE,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        try {

            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                !alarmManager.canScheduleExactAlarms()
            ) {

                // Best-effort fallback when exact alarms are unavailable.
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    receiverPI
                )

            } else {

                val clockInfo = AlarmManager.AlarmClockInfo(
                    triggerAt,
                    dashboardPI
                )

                alarmManager.setAlarmClock(
                    clockInfo,
                    receiverPI
                )
            }

        } catch (_: SecurityException) {

            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    receiverPI
                )
            } catch (_: Exception) {
                // Device or OS restrictions may prevent scheduling.
            }
        }
    }

    fun markAwake(context: Context) {

        val intent = Intent(
            context,
            WakeCheckReceiver::class.java
        ).apply {
            action = ACTION_MARK_AWAKE
        }

        context.sendBroadcast(intent)
    }

    fun cancel(context: Context) {

        val alarmManager = context.getSystemService(
            Context.ALARM_SERVICE
        ) as AlarmManager

        val intent = Intent(
            context,
            WakeCheckReceiver::class.java
        ).apply {
            action = ACTION_RECHECK
        }

        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
    }

    fun notificationId(): Int = NOTIFICATION_ID
}

// ================================================================
// WAKE CHECK NOTIFICATION RECEIVER
// ================================================================

class WakeCheckReceiver : BroadcastReceiver() {

    override fun onReceive(
        context: Context,
        intent: Intent
    ) {

        val notificationManager = context.getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

        if (intent.action == WakeCheckScheduler.ACTION_MARK_AWAKE) {

            WakeCheckScheduler.cancel(context)

            notificationManager.cancel(
                WakeCheckScheduler.notificationId()
            )

            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            val channel = NotificationChannel(
                "ironwake_wake_check",
                "Wake-Up Recheck",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Post-dismissal wake-up confirmation"
            }

            notificationManager.createNotificationChannel(channel)
        }

        val awakeIntent = Intent(
            context,
            WakeCheckReceiver::class.java
        ).apply {
            action = WakeCheckScheduler.ACTION_MARK_AWAKE
        }

        val awakePI = PendingIntent.getBroadcast(
            context,
            4502,
            awakeIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val openDashboardPI = PendingIntent.getActivity(
            context,
            4503,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(
            context,
            "ironwake_wake_check"
        )
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("IRONWAKE — WAKE CHECK")
            .setContentText("Are you actually awake? Confirm your status.")
            .setContentIntent(openDashboardPI)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(false)
            .addAction(
                NotificationCompat.Action.Builder(
                    android.R.drawable.ic_menu_view,
                    "I'M AWAKE",
                    awakePI
                ).build()
            )
            .build()

        try {
            notificationManager.notify(
                WakeCheckScheduler.notificationId(),
                notification
            )
        } catch (_: SecurityException) {
            // Notification permission may be disabled.
        }
    }
}

// ================================================================
// FOREGROUND ALARM SERVICE
// ================================================================

class AlarmForegroundService : Service() {

    companion object {

        const val CHANNEL_ID = "ironwake_critical_alarm_channel"

        const val NOTIF_ID = 9001

        const val ACTION_START_ALARM =
            "com.ironwake.START_ALARM"

        const val ACTION_PAUSE_FOR_MISSION =
            "com.ironwake.PAUSE_MISSION"

        const val ACTION_RESUME_ESCALATED =
            "com.ironwake.RESUME_ESCALATED"

        const val ACTION_DISMISS_COMPLETE =
            "com.ironwake.DISMISS_COMPLETE"

        const val ACTION_SNOOZE =
            "com.ironwake.SNOOZE"
    }

    private var wakeLock: PowerManager.WakeLock? = null

    private var audioThread: Thread? = null

    private var mediaPlayer: MediaPlayer? = null

    private var vibrator: Vibrator? = null

    private var tts: TextToSpeech? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    private var audioStartRequested = false

    private var ttsPending = false

    private var speechSession = 0

    private var speechTimeoutRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        when (intent?.action) {

            ACTION_PAUSE_FOR_MISSION -> {

                AlarmState.isSirenPausedForMission = true

                stopVibration()

                try {
                    mediaPlayer?.pause()
                } catch (_: Exception) {
                }

                invalidateSpeech()

                return START_STICKY
            }

            ACTION_RESUME_ESCALATED -> {

                if (!AlarmState.isRinging) {
                    return START_NOT_STICKY
                }

                invalidateSpeech()

                AlarmState.isSirenPausedForMission = false

                AlarmState.intensityLevel =
                    (AlarmState.intensityLevel + 1).coerceAtMost(5)

                // Escalation switches to the synthesized alarm.
                releaseCustomPlayer()

                audioStartRequested = true

                startSynthesizedSiren()

                startVibrationLoop()

                launchLockScreen()

                return START_STICKY
            }

            ACTION_SNOOZE -> {

                // Snoozing stops the current ring without creating
                // the post-dismissal wake-up confirmation.
                stopAlarmAndSelf(scheduleWakeCheck = false)

                return START_NOT_STICKY
            }

            ACTION_DISMISS_COMPLETE -> {

                stopAlarmAndSelf()

                return START_NOT_STICKY
            }

            else -> {

                if (intent == null) {
                    return START_NOT_STICKY
                }

                val id = intent.getIntExtra("ALARM_ID", 1001)

                val storedAlarm = AlarmStorage.loadAlarms(this)
                    .find { it.id == id }

                val label = intent.getStringExtra("ALARM_LABEL")
                    ?: storedAlarm?.label
                    ?: "WAKE UP"

                val missions = intent.getStringArrayListExtra(
                    "ALARM_MISSIONS"
                ) ?: arrayListOf("typing", "shake")

                val timeout = intent.getIntExtra(
                    "ALARM_TIMEOUT",
                    40
                )

                val difficulty = intent.getStringExtra(
                    "ALARM_DIFFICULTY"
                ) ?: "normal"

                AlarmState.activeAlarm = storedAlarm ?: AlarmItem(
                    id = id,
                    hour = 0,
                    minute = 0,
                    label = label,
                    missions = missions,
                    timeoutSec = timeout,
                    difficulty = difficulty
                )

                AlarmState.isRinging = true
                AlarmState.isSirenPausedForMission = false
                AlarmState.intensityLevel = 1

                audioStartRequested = false

                invalidateSpeech()
                releaseCustomPlayer()

                createNotificationChannel()

                val notification = buildFullScreenNotification(label)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {

                    startForeground(
                        NOTIF_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    )

                } else {

                    startForeground(
                        NOTIF_ID,
                        notification
                    )
                }

                acquireWakeLock()

                startVibrationLoop()

                launchLockScreen()

                startLabelSpeechOrAudio(label)

                return START_STICKY
            }
        }
    }

    // ============================================================
    // OPTIONAL SPOKEN ALARM LABEL
    // ============================================================

    private fun startLabelSpeechOrAudio(label: String) {

        val alarm = AlarmState.activeAlarm

        if (alarm?.speakLabel != true) {
            startAlarmAudio()
            return
        }

        val session = ++speechSession

        ttsPending = true

        tts = TextToSpeech(this) { status ->

            if (
                session != speechSession ||
                !AlarmState.isRinging ||
                AlarmState.isSirenPausedForMission
            ) {
                ttsPending = false

            } else if (status != TextToSpeech.SUCCESS) {

                ttsPending = false
                startAlarmAudio()

            } else {

                val engine = tts

                if (engine == null) {

                    ttsPending = false
                    startAlarmAudio()

                } else {

                    engine.language = Locale.getDefault()

                    engine.setOnUtteranceProgressListener(
                        object : UtteranceProgressListener() {

                            override fun onStart(utteranceId: String?) {
                            }

                            override fun onDone(utteranceId: String?) {
                                completeSpeech(session)
                            }

                            override fun onError(utteranceId: String?) {
                                completeSpeech(session)
                            }
                        }
                    )

                    val result = engine.speak(
                        label,
                        TextToSpeech.QUEUE_FLUSH,
                        null,
                        "IRONWAKE_LABEL"
                    )

                    if (result == TextToSpeech.ERROR) {
                        completeSpeech(session)
                    }
                }
            }
        }

        // Prevent a broken or unavailable TTS engine from delaying
        // the actual alarm indefinitely.
        val timeout = Runnable {

            if (
                ttsPending &&
                session == speechSession &&
                AlarmState.isRinging &&
                !AlarmState.isSirenPausedForMission
            ) {

                ttsPending = false

                try {
                    tts?.stop()
                } catch (_: Exception) {
                }

                startAlarmAudio()
            }
        }

        speechTimeoutRunnable = timeout

        mainHandler.postDelayed(timeout, 12000L)
    }

    private fun completeSpeech(session: Int) {

        mainHandler.post {

            if (
                session == speechSession &&
                ttsPending
            ) {

                ttsPending = false

                speechTimeoutRunnable?.let {
                    mainHandler.removeCallbacks(it)
                }

                if (
                    AlarmState.isRinging &&
                    !AlarmState.isSirenPausedForMission
                ) {
                    startAlarmAudio()
                }
            }
        }
    }

    private fun invalidateSpeech() {

        speechSession++

        ttsPending = false

        speechTimeoutRunnable?.let {
            mainHandler.removeCallbacks(it)
        }

        speechTimeoutRunnable = null

        try {
            tts?.stop()
        } catch (_: Exception) {
        }
    }

    // ============================================================
    // CUSTOM AUDIO WITH SYNTHESIZED FALLBACK
    // ============================================================

    private fun startAlarmAudio() {

        if (
            audioStartRequested ||
            !AlarmState.isRinging ||
            AlarmState.isSirenPausedForMission
        ) {
            return
        }

        audioStartRequested = true

        val audioPath = AlarmState.activeAlarm?.audioFilePath

        if (!audioPath.isNullOrBlank()) {

            val file = File(audioPath)

            if (file.isFile && file.canRead()) {
                startCustomAudio(file)
                return
            }
        }

        startSynthesizedSiren()
    }

    private fun startCustomAudio(file: File) {

        val player = MediaPlayer()

        mediaPlayer = player

        try {

            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )

            player.isLooping = true

            player.setOnPreparedListener { prepared ->

                if (
                    AlarmState.isRinging &&
                    !AlarmState.isSirenPausedForMission
                ) {

                    try {
                        prepared.start()
                    } catch (_: Exception) {
                        releaseCustomPlayer(prepared)
                        startSynthesizedSiren()
                    }

                } else {

                    releaseCustomPlayer(prepared)
                }
            }

            player.setOnErrorListener { failedPlayer, _, _ ->

                releaseCustomPlayer(failedPlayer)

                if (
                    AlarmState.isRinging &&
                    !AlarmState.isSirenPausedForMission
                ) {
                    startSynthesizedSiren()
                }

                true
            }

            player.setDataSource(file.absolutePath)

            player.prepareAsync()

        } catch (_: Exception) {

            releaseCustomPlayer(player)

            startSynthesizedSiren()
        }
    }

    private fun releaseCustomPlayer(
        playerToRelease: MediaPlayer? = mediaPlayer
    ) {

        if (playerToRelease == null) return

        if (mediaPlayer === playerToRelease) {
            mediaPlayer = null
        }

        try {
            playerToRelease.reset()
        } catch (_: Exception) {
        }

        try {
            playerToRelease.release()
        } catch (_: Exception) {
        }
    }

    // ============================================================
    // SYNTHESIZED DUAL-TONE ALARM
    // ============================================================

    private fun startSynthesizedSiren() {

        if (audioThread?.isAlive == true) return

        audioThread = thread(
            isDaemon = true,
            name = "IronWakeSirenThread"
        ) {

            val sampleRate = 22050

            val minBuffer = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            if (minBuffer < 0) return@thread

            val bufferSize = maxOf(minBuffer, 4096)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(
                            AudioAttributes.CONTENT_TYPE_SONIFICATION
                        )
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(
                            AudioFormat.ENCODING_PCM_16BIT
                        )
                        .setSampleRate(sampleRate)
                        .setChannelMask(
                            AudioFormat.CHANNEL_OUT_MONO
                        )
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            val chunk = ShortArray(2048)

            var phase = 0.0
            var stepCounter = 0

            try {

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    return@thread
                }

                // Respects the user's system alarm-volume setting.
                track.play()

                while (AlarmState.isRinging) {

                    if (AlarmState.isSirenPausedForMission) {

                        chunk.fill(0)

                        track.write(
                            chunk,
                            0,
                            chunk.size
                        )

                        Thread.sleep(60L)

                        continue
                    }

                    val level = AlarmState.intensityLevel

                    val frequency = if ((stepCounter / 4) % 2 == 0) {
                        880.0 + level * 45.0
                    } else {
                        660.0 + level * 30.0
                    }

                    val phaseIncrement =
                        2.0 * PI * frequency / sampleRate

                    for (i in chunk.indices) {

                        val raw =
                            sin(phase) +
                            0.30 * sin(phase * 3.0)

                        val clipped = raw.coerceIn(-1.0, 1.0)

                        chunk[i] = (
                            clipped * Short.MAX_VALUE * 0.55
                        ).toInt().toShort()

                        phase += phaseIncrement

                        if (phase > 2.0 * PI) {
                            phase -= 2.0 * PI
                        }
                    }

                    track.write(
                        chunk,
                        0,
                        chunk.size
                    )

                    stepCounter++
                }

            } catch (_: Exception) {

            } finally {

                try {
                    track.stop()
                } catch (_: Exception) {
                }

                try {
                    track.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    // ============================================================
    // VIBRATION
    // ============================================================

    private fun startVibrationLoop() {

        try {

            vibrator = if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ) {

                val vm = getSystemService(
                    Context.VIBRATOR_MANAGER_SERVICE
                ) as VibratorManager

                vm.defaultVibrator

            } else {

                @Suppress("DEPRECATION")
                getSystemService(
                    Context.VIBRATOR_SERVICE
                ) as Vibrator
            }

            val pattern = longArrayOf(
                0,
                500,
                200,
                500,
                300
            )

            vibrator?.vibrate(
                VibrationEffect.createWaveform(pattern, 0)
            )

        } catch (_: Exception) {
        }
    }

    private fun stopVibration() {

        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
    }

    // ============================================================
    // WAKE LOCK
    // ============================================================

    private fun acquireWakeLock() {

        try {

            val pm = getSystemService(
                Context.POWER_SERVICE
            ) as PowerManager

            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "IRONWAKE::AlarmWakeLock"
            )

            wakeLock?.acquire(10 * 60 * 1000L)

        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {

        try {

            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }

        } catch (_: Exception) {
        }

        wakeLock = null
    }

    // ============================================================
    // LOCK SCREEN LAUNCH
    // ============================================================

    private fun launchLockScreen() {

        val intent = Intent(
            this,
            AlarmLockActivity::class.java
        ).apply {

            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }

        startActivity(intent)
    }

    // ============================================================
    // NOTIFICATION
    // ============================================================

    private fun createNotificationChannel() {

        val manager = getSystemService(
            Context.NOTIFICATION_SERVICE
        ) as NotificationManager

        val channel = NotificationChannel(
            CHANNEL_ID,
            "IRONWAKE Alarm",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {

            description = "IRONWAKE alarm notifications"

            lockscreenVisibility = Notification.VISIBILITY_PUBLIC

            // Audio is played by the foreground service.
            setSound(null, null)
        }

        manager.createNotificationChannel(channel)
    }

    private fun buildFullScreenNotification(
        label: String
    ): Notification {

        val lockIntent = Intent(
            this,
            AlarmLockActivity::class.java
        ).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }

        val fullScreenPI = PendingIntent.getActivity(
            this,
            0,
            lockIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(
            this,
            CHANNEL_ID
        )
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("IRONWAKE ALARM")
            .setContentText("$label — Complete your missions.")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .setFullScreenIntent(fullScreenPI, true)
            .build()
    }

    // ============================================================
    // DISMISSAL AND CLEANUP
    // ============================================================

    private fun stopAlarmAndSelf(
        scheduleWakeCheck: Boolean = true
    ) {

        AlarmState.isRinging = false

        AlarmState.isSirenPausedForMission = false

        // Normal dismissal schedules the wake-up confirmation.
        if (scheduleWakeCheck) {
            WakeCheckScheduler.schedule(this)
        } else {
            WakeCheckScheduler.cancel(this)
        }

        mainHandler.removeCallbacksAndMessages(null)

        invalidateSpeech()

        releaseCustomPlayer()

        stopVibration()

        releaseWakeLock()

        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }

        tts = null

        stopForeground(STOP_FOREGROUND_REMOVE)

        stopSelf()
    }

    override fun onDestroy() {

        AlarmState.isRinging = false

        AlarmState.isSirenPausedForMission = false

        mainHandler.removeCallbacksAndMessages(null)

        invalidateSpeech()

        releaseCustomPlayer()

        stopVibration()

        releaseWakeLock()

        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }

        tts = null

        super.onDestroy()
    }
}
