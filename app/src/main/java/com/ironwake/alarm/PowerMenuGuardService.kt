package com.ironwake.alarm

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * IRONWAKE Anti-Power-Off & Anti-Force-Stop Shield.
 *
 * Monitors window transitions ONLY while an IRONWAKE alarm is actively ringing.
 * If the user holds the hardware Power button to open the Android Power-Off menu,
 * or attempts to open Settings to Force-Stop / Uninstall the app, it immediately
 * dismisses the dialog and snaps AlarmLockActivity back to the foreground.
 */
class PowerMenuGuardService : AccessibilityService() {

    private val blockedKeywords = listOf(
        "globalactions",
        "powermenu",
        "shutdown",
        "poweroff",
        "restart",
        "reboot",
        "installedappdetails",
        "applicationdetails",
        "packageinstaller"
    )

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Stay completely dormant when no alarm is ringing
        if (!AlarmState.isRinging || event == null) return

        val pkg = event.packageName?.toString()?.lowercase() ?: ""
        val cls = event.className?.toString()?.lowercase() ?: ""
        val textJoined = event.text?.joinToString(" ")?.lowercase() ?: ""

        // Allow our own lock screen freely
        if (pkg == packageName) return

        val isSystemPowerDialog = (pkg == "android" || pkg.contains("systemui")) &&
            (blockedKeywords.any { cls.contains(it) || textJoined.contains(it) })

        val isSettingsTamper = pkg.contains("settings") &&
            (cls.contains("app") || textJoined.contains("ironwake") || textJoined.contains("force stop"))

        val isLeavingLockScreen = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            (pkg.contains("launcher") || pkg.contains("trebuchet") || pkg.contains("nexuslauncher"))

        if (isSystemPowerDialog || isSettingsTamper || isLeavingLockScreen) {
            // 1. Collapse the Power-Off menu or Settings page
            performGlobalAction(GLOBAL_ACTION_BACK)

            // 2. Escalate the alarm siren volume/intensity
            val resumeIntent = Intent(this, AlarmForegroundService::class.java).apply {
                action = AlarmForegroundService.ACTION_RESUME_ESCALATED
            }
            startService(resumeIntent)

            // 3. Snap the Mission Lock screen straight back over everything
            val lockIntent = Intent(this, AlarmLockActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            }
            startActivity(lockIntent)
        }
    }

    override fun onInterrupt() {
        // Required override
    }
}
