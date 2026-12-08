
package com.ironwake.alarm

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.accessibility.AccessibilityEvent

/**
 * IRONWAKE Hardware Shield preferences.
 *
 * The user can enable or disable optional accessibility monitoring
 * from the dashboard without revoking Accessibility permission.
 */
object HardwareShieldPreferences {

    private const val PREF_NAME = "ironwake_native_prefs"
    private const val KEY_ENABLED = "hardware_shield_enabled"

    fun isEnabled(context: Context): Boolean {
        return context.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        ).getBoolean(KEY_ENABLED, false)
    }

    fun setEnabled(
        context: Context,
        enabled: Boolean
    ) {
        context.getSharedPreferences(
            PREF_NAME,
            Context.MODE_PRIVATE
        ).edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}

/**
 * Optional accessibility observer.
 *
 * Keyboard packages are explicitly allow-listed.
 * Android system navigation and emergency controls are never blocked.
 */
class PowerMenuGuardService : AccessibilityService() {

    private val keyboardPackages = setOf(
        "com.google.android.inputmethod.latin",
        "com.samsung.android.honeyboard",
        "com.touchtype.swiftkey",
        "com.microsoft.swiftkey"
    )

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {

        if (event == null) return

        // Respect the dashboard ON/OFF preference.
        if (!HardwareShieldPreferences.isEnabled(this)) {
            return
        }

        val packageName = event.packageName
            ?.toString()
            ?.lowercase()
            ?: return

        // Never interfere with soft keyboards.
        if (isKeyboardPackage(packageName)) {
            return
        }

        // Deliberately do not intercept system navigation,
        // shutdown dialogs, Settings, or force-stop controls.
    }

    private fun isKeyboardPackage(packageName: String): Boolean {

        if (packageName in keyboardPackages) {
            return true
        }

        return packageName.contains("inputmethod") ||
            packageName.contains("keyboard") ||
            packageName.contains("ime")
    }

    override fun onInterrupt() {
        // Required AccessibilityService override.
    }
}
