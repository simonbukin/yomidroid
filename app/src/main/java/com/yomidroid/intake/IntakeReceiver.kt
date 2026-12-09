package com.yomidroid.intake

import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import com.yomidroid.service.YomidroidAccessibilityService
import com.yomidroid.MainActivity

/**
 * Broadcast flavour of [TextIntake.ACTION_ANALYZE], used by Hookerino's "auto" mode.
 *
 * Unlike starting MainActivity for every line, a broadcast doesn't relaunch anything: if Yomidroid
 * is already on screen the analyzer just updates in place (no focus change, so the game on the
 * other screen keeps input). Only when Yomidroid isn't visible do we bring MainActivity up, on
 * [TextIntake.EXTRA_DISPLAY_ID] if the sender gave one. Background activity starts are allowed
 * for Yomidroid while its accessibility service is enabled; if the start is refused the text is
 * still logged and waiting in the analyzer the next time Yomidroid opens.
 */
class IntakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TextIntake.ACTION_ANALYZE) return
        val incoming = TextIntake.parse(
            action = intent.action,
            text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT),
            source = intent.getStringExtra(TextIntake.EXTRA_SOURCE),
            speaker = intent.getStringExtra(TextIntake.EXTRA_SPEAKER),
            sourcePackage = intent.getStringExtra(TextIntake.EXTRA_SENDER_PACKAGE),
        ) ?: return
        IntakeRepository.receive(context.applicationContext, incoming)
        if (MainActivity.isVisible) return

        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MainActivity.EXTRA_PASSIVE, true)
        val displayId = intent.getIntExtra(TextIntake.EXTRA_DISPLAY_ID, -1)
        val options = if (displayId >= 0 && isValidDisplay(context, displayId)) {
            ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()
        } else null
        // Starting an activity makes its display the "top focused" one even though the analyzer's
        // window won't take keys. Remember the game in front on the main screen so MainActivity can
        // bring it straight back to the front, which hands the gamepad back to it.
        if (options != null && displayId != Display.DEFAULT_DISPLAY) {
            val front = YomidroidAccessibilityService.instance?.appPackageOnDisplay(Display.DEFAULT_DISPLAY)
            Log.i(TAG, "Analyzer to display $displayId; will hand focus back to $front")
            front?.let {
                launch.putExtra(MainActivity.EXTRA_REFOCUS_PACKAGE, it)
                    .putExtra(MainActivity.EXTRA_REFOCUS_DISPLAY, Display.DEFAULT_DISPLAY)
            }
        }
        try {
            context.startActivity(launch, options)
        } catch (e: Exception) {
            Log.w(TAG, "Could not bring up the analyzer (text is logged and pending)", e)
        }
    }

    private fun isValidDisplay(context: Context, id: Int): Boolean =
        context.getSystemService(DisplayManager::class.java)?.getDisplay(id)?.isValid == true

    companion object {
        private const val TAG = "IntakeReceiver"
    }
}
