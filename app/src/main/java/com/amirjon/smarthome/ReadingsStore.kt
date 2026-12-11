package com.amirjon.smarthome

import android.content.Context
import java.io.File

/** Keeps the [ReadingsLog] on disk (app-private file) so the Home chart survives restarts. */
object ReadingsStore {
    private val log = ReadingsLog()
    private var file: File? = null
    private var lastSave = 0L

    @Synchronized fun init(context: Context) {
        if (file != null) return
        val f = File(context.applicationContext.filesDir, "readings.json")
        file = f
        try { if (f.exists()) log.load(f.readText()) } catch (_: Exception) {}
    }

    /** Records whichever values are known. Cheap to call often: samples are throttled and saves are batched. */
    fun record(gas: Double?, temp: Double?, hum: Double?) {
        val now = System.currentTimeMillis()
        if (log.add(ReadingsLog.Sample(now, gas, temp, hum)) && now - lastSave > 5 * 60_000L) flush()
    }

    @Synchronized fun flush() {
        try { file?.writeText(log.toJson()); lastSave = System.currentTimeMillis() } catch (_: Exception) {}
    }

    fun last(hours: Int): List<ReadingsLog.Sample> = log.since(System.currentTimeMillis() - hours * 3_600_000L)

    fun downsample(list: List<ReadingsLog.Sample>, points: Int) = log.downsample(list, points)

    fun gasStats(list: List<ReadingsLog.Sample>) = log.gasStats(list)

    @Synchronized fun clear() { log.clear(); flush() }
}
