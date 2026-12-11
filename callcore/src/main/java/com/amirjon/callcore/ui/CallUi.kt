package com.amirjon.callcore.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.amirjon.callcore.CallCommand
import com.amirjon.callcore.CallController
import com.amirjon.callcore.FirebaseGate
import com.amirjon.callcore.IncomingCallNotifier

/** Starting calls from any screen, and the runtime permissions calls need on each Android version. */
object CallUi {

    /** Permissions to ask for before calling or receiving: microphone always, notifications on 13+. */
    fun neededPermissions(): Array<String> {
        val list = arrayListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) list += Manifest.permission.POST_NOTIFICATIONS
        return list.toTypedArray()
    }

    fun missingPermissions(ctx: Context): Array<String> =
        neededPermissions().filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()

    fun hasMic(ctx: Context) = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /**
     * Places a call and opens the call screen. Returns a sentence describing why it could not start,
     * or null on success. The caller must have obtained RECORD_AUDIO first.
     */
    fun startCall(ctx: Context, toId: String, name: String, initial: List<CallCommand> = emptyList()): String? {
        if (!FirebaseGate.isConfigured(ctx)) return "Internet calling is not set up in this build (google-services.json missing)."
        if (!hasMic(ctx)) return "Allow the microphone to make calls."
        if (CallController.busy) {
            ctx.startActivity(Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return "A call is already in progress."
        }
        if (!CallController.startOutgoing(toId, name, initial)) return "A call is already in progress."
        ctx.startActivity(Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return null
    }

    /** Registers a launcher that asks for all [neededPermissions] at once. Call before onStart. */
    fun registerPermissionLauncher(activity: ComponentActivity, onResult: (allGranted: Boolean) -> Unit): ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r -> onResult(r.values.all { it }) }

    /** Android 14+: the user may have switched off full-screen call screens for this app. */
    fun fullScreenSettingsIntent(ctx: Context): Intent? =
        if (Build.VERSION.SDK_INT >= 34 && !IncomingCallNotifier.canUseFullScreen(ctx))
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + ctx.packageName))
        else null

    /** Battery optimisation delays the Firebase socket on many phones; unrestricted keeps calls arriving. */
    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean =
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

    @SuppressLint("BatteryLife")
    fun batteryOptimizationIntent(ctx: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))
}
