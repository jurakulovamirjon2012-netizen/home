package com.amirjon.smarthome

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shapes SinricPro documents and live events can have, and how the gas reading is found in them. */
class SensorParserTest {

    private fun gas(json: String, field: String = "") = SensorParser.readGas(JSONObject(json), field)

    @Test fun plainGasKeys() {
        assertEquals(530.0, gas("""{"gas": 530}""")!!, 0.001)
        assertEquals(412.0, gas("""{"data":{"value":{"ppm": 412}}}""")!!, 0.001)
        assertEquals(87.0, gas("""{"mq2": "87"}""")!!, 0.001)
    }

    @Test fun gasRegisteredAsAirQualitySensor() {
        val event = """{"type":"deviceMessageArrived","data":{"deviceId":"abc","action":"airQuality","value":{"pm1":10,"pm2_5":25,"pm10":30}}}"""
        assertEquals(25.0, gas(event)!!, 0.001)
    }

    @Test fun gasRegisteredAsTemperatureSensor() {
        val event = """{"data":{"deviceId":"abc","action":"currentTemperature","value":{"temperature":640.0,"humidity":0}}}"""
        assertEquals(640.0, gas(event)!!, 0.001)
    }

    @Test fun valueGivenAsJsonString() {
        assertEquals(77.0, gas("""{"action":"setRangeValue","value":"{\"rangeValue\":77}"}""")!!, 0.001)
    }

    @Test fun explicitFieldWins() {
        val doc = """{"device":{"pm1":1,"pm2_5":2,"pm10":3,"gas":4}}"""
        assertEquals(3.0, gas(doc, "pm10")!!, 0.001)
        assertEquals(4.0, gas(doc)!!, 0.001)
    }

    @Test fun idsAndTimestampsAreNeverTakenAsReadings() {
        assertNull(gas("""{"device":{"id":"6a74b2ee29c6be33428a287b","createdAt":1700000000,"roomId":"123456","name":"Gas"}}"""))
        assertNull(gas("""{"success":true,"device":{"name":"Gas","powerState":"On"}}"""))
    }

    @Test fun temperatureAndHumidityFromDht11() {
        val r = SensorParser.readSensors(JSONObject("""{"data":{"deviceId":"x","action":"currentTemperature","value":{"temperature":23.5,"humidity":48}}}"""))
        assertEquals(23.5, r.temperature!!, 0.001)
        assertEquals(48.0, r.humidity!!, 0.001)
        assertNull(r.gas)    // a DHT11 reading is not a gas reading
    }

    @Test fun powerState() {
        assertEquals(true, SensorParser.powerOn(JSONObject("""{"device":{"powerState":"On"}}""")))
        assertEquals(false, SensorParser.powerOn(JSONObject("""{"data":{"value":{"state":"Off"}}}""")))
        assertNull(SensorParser.powerOn(JSONObject("""{"device":{"name":"x"}}""")))
    }

    @Test fun describeNumbersForTheSetupTest() {
        val d = SensorParser.describeNumbers(JSONObject("""{"device":{"id":"1","pm2_5":120,"pm10":140.5}}"""))
        assertTrue(d.contains("pm2_5=120") && d.contains("pm10=140.5"))
    }

    @Test fun deviceListShapes() {
        val a = SensorParser.parseDevices("""{"success":true,"devices":[{"id":"1","name":"Light","deviceType":{"code":"light"}}]}""")
        assertEquals("Light", a[0].name)
        val b = SensorParser.parseDevices("""[{"id":"2","name":"Fan"}]""")
        assertEquals("2", b[0].id)
        assertTrue(SensorParser.parseDevices("garbage").isEmpty())
    }

    @Test fun findDeviceIdInEvent() {
        assertEquals("abc", SensorParser.find(JSONObject("""{"type":"x","data":{"deviceId":"abc"}}"""), "deviceId"))
    }
}
