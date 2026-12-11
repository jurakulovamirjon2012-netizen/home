package com.amirjon.smarthome

/** Reads every configured SinricPro device once and describes what was found, in plain lines (used by Settings). */
class SetupTester(private val prefs: Prefs, private val sinric: SinricClient) {

    suspend fun run(): List<String> {
        val lines = ArrayList<String>()
        suspend fun check(label: String, id: String, describe: (SensorParser.Reading) -> String) {
            if (id.isBlank()) { lines += "$label: no ID entered"; return }
            val r = sinric.readDevice(id)
            lines += if (r == null) "$label: could not be read (check the ID, the API key and that the device exists)"
            else "$label: found - ${describe(r)}"
        }
        fun pw(r: SensorParser.Reading) = "power ${r.power?.let { p -> if (p) "on" else "off" } ?: "unknown"}"
        check("Light", prefs.lightId, ::pw)
        check("Ventilation", prefs.ventId, ::pw)
        check("DHT11", prefs.tempId) { r -> "temperature ${r.temperature?.toInt() ?: "no value yet"}, humidity ${r.humidity?.toInt() ?: "no value yet"}" }
        if (prefs.gasId.isBlank()) {
            lines += "Gas sensor: no ID entered"
        } else {
            val gr = sinric.readGasDevice(prefs.gasId)
            val gasNow = gr?.gas
            when {
                gr == null -> lines += "Gas sensor: could not be read (check the ID, the API key and the device)"
                gasNow != null -> lines += "Gas sensor: found - ${gasNow.toInt()} (${SensorLevels.gasLabel(SensorLevels.gas(gasNow, prefs.gasWarn, prefs.gasDanger)).lowercase()})"
                else -> lines += "Gas sensor: found, but no gas number yet. It will update from live events."
            }
            lines += "Gas sensor fields: " + (sinric.describeDevice(prefs.gasId)?.ifBlank { "none stored yet" } ?: "unreadable")
            if (prefs.gasField.isBlank() && gasNow == null) lines += "Tip: type the name of the value your sensor reports (for example ppm or pm2_5) in \"Gas value name\"."
        }
        return lines
    }
}
