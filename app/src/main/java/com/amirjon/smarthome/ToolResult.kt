package com.amirjon.smarthome

import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Outcome of one tool call. This JSON goes back to Gemini, so [message] must state what really
 * happened. [needsUserAction] means Android requires the user to do something (grant a permission,
 * flip a switch in Settings); [needsConfirmation] means the user must agree first.
 */
data class ToolResult(
    val ok: Boolean,
    val message: String,
    val data: JSONObject? = null,
    val needsUserAction: Boolean = false,
    val needsConfirmation: Boolean = false
) {
    fun toJson(): JSONObject {
        val o = JSONObject().put("ok", ok).put("message", message)
        if (needsUserAction) o.put("needs_user_action", true)
        if (needsConfirmation) o.put("needs_confirmation", true)
        if (data != null) o.put("data", data)
        return o
    }

    companion object {
        fun ok(message: String, data: JSONObject? = null) = ToolResult(true, message, data)
        fun fail(message: String, data: JSONObject? = null) = ToolResult(false, message, data)
        fun action(message: String) = ToolResult(false, message, needsUserAction = true)
        fun confirm(message: String) = ToolResult(false, message, needsConfirmation = true)
    }
}

/** What the tools need from the screen that is currently showing (implemented by MainActivity). */
interface PhoneHost {
    val context: Context

    /** Shows the Android permission dialog and returns whether it was granted. */
    suspend fun requestPermission(permission: String): Boolean

    /** Starts an activity (settings screen, music app, ...). Returns false if nothing can handle it. */
    fun launch(intent: Intent): Boolean
}
