package com.amirjon.smarthome

import org.json.JSONObject

/**
 * Human-readable activity lines shown under the conversation while the assistant uses a tool:
 * "Searching the web: ..." while it runs, then "Found it" / "Could not ..." when it ends.
 * Pure text logic, no Android classes.
 */
object ToolLabels {

    fun running(name: String, args: JSONObject): String = when (name) {
        "search_web" -> "Searching the web" + quoted(args.optString("query"))
        "control_music" -> when (args.optString("action", "play")) {
            "play", "" -> "Opening " + sourceName(args.optString("source")) + quoted(args.optString("query"))
            "pause" -> "Pausing"
            "resume" -> "Resuming"
            "stop" -> "Stopping"
            "next" -> "Skipping to the next one"
            "previous" -> "Going back"
            "volume_up", "volume_down" -> "Changing the music volume"
            else -> "Checking what is playing"
        }
        "control_sinric_device" -> {
            val d = args.optString("device").ifBlank { "device" }
            when (args.optString("action")) {
                "on" -> "Turning on $d"
                "off" -> "Turning off $d"
                "get_state" -> "Checking $d"
                else -> "Adjusting $d"
            }
        }
        "get_status" -> "Reading the home sensors"
        "get_phone_status" -> "Checking the phone"
        "set_volume" -> "Adjusting the volume"
        "control_device_setting" -> "Phone setting: " + args.optString("setting").ifBlank { "settings" }.replace('_', ' ') +
            args.optString("page").takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        "set_timer" -> "Starting a timer"
        "set_alarm" -> "Setting an alarm"
        "make_call" -> "Calling " + args.optString("target") + if (args.optString("message").isNotBlank()) " with your message" else ""
        "send_sms" -> "Preparing a message to " + args.optString("target")
        "run_scene" -> "Running scene: " + args.optString("scene")
        "remember" -> "Saving to memory"
        "forget" -> "Updating memory"
        else -> "Working on it"
    } + "..."

    fun finished(name: String, r: ToolResult): String {
        val detail = r.message.trim().replace(Regex("\\s+"), " ")
            .replace(Regex("(?i)\\s*(do not|don't|say you|ask the user|call this tool|unverified text).*$"), "").trim().take(120)
        return if (r.ok) {
            when (name) {
                "search_web" -> "Web search finished"
                "control_music" -> "Playback ready"
                "remember" -> "Saved to memory"
                else -> detail.ifBlank { "Done" }
            }
        } else {
            when {
                r.needsConfirmation -> "Waiting for your confirmation"
                r.needsUserAction -> detail.ifBlank { "Needs one step from you" }
                else -> (if (name == "search_web") "Could not search right now" else "Could not finish that") +
                    (if (name != "search_web" && detail.isNotBlank() && !looksTechnical(detail)) ": $detail" else "")
            }
        }
    }

    private fun sourceName(src: String) = when (src) {
        "radio" -> "radio"
        "youtube_music" -> "YouTube Music"
        else -> "YouTube"
    }

    private fun quoted(q: String) = q.trim().takeIf { it.isNotEmpty() }?.let { ": \"${it.take(60)}\"" }.orEmpty()

    private fun looksTechnical(s: String): Boolean =
        Regex("(?i)exception|http\\s*\\d{3}|java\\.|kotlin\\.|stack|null").containsMatchIn(s)
}
