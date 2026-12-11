package com.amirjon.smarthome

/** Turns raw sensor numbers into labels shown on the Home screen and spoken by the assistant. Pure Kotlin (unit-tested). */
object SensorLevels {

    enum class Gas { UNKNOWN, SAFE, ELEVATED, DANGER }

    fun gas(value: Double?, warn: Int, danger: Int): Gas = when {
        value == null || value.isNaN() -> Gas.UNKNOWN
        value >= danger -> Gas.DANGER
        value >= warn -> Gas.ELEVATED
        else -> Gas.SAFE
    }

    fun gasLabel(g: Gas) = when (g) {
        Gas.UNKNOWN -> "NO DATA"
        Gas.SAFE -> "SAFE"
        Gas.ELEVATED -> "ELEVATED"
        Gas.DANGER -> "DANGER"
    }

    /** DHT11 measures 0-50 C; a reading outside 0..60 is treated as a sensor fault. */
    fun temperatureLabel(c: Double?): String = when {
        c == null || c.isNaN() -> "NO DATA"
        c < 0 || c > 60 -> "SENSOR?"
        c < 18 -> "COOL"
        c <= 26 -> "COMFORTABLE"
        c <= 31 -> "WARM"
        else -> "HOT"
    }

    fun humidityLabel(h: Double?): String = when {
        h == null || h.isNaN() -> "NO DATA"
        h < 0 || h > 100 -> "SENSOR?"
        h < 30 -> "DRY"
        h <= 60 -> "COMFORTABLE"
        else -> "HUMID"
    }

    /** Share of a gauge to fill (0..1) for a value in [min, max]. */
    fun fraction(value: Double?, min: Double, max: Double): Float {
        if (value == null || value.isNaN() || max <= min) return 0f
        return ((value - min) / (max - min)).coerceIn(0.0, 1.0).toFloat()
    }
}
