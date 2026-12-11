package com.amirjon.smarthome.receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverCommandsTest {
    @Test fun say() {
        assertEquals(ReceiverCommands.Action.Say("dinner is ready"), ReceiverCommands.parse("say dinner is ready"))
        assertEquals(ReceiverCommands.Action.Say("ужин готов"), ReceiverCommands.parse("Скажи ужин готов"))
    }

    @Test fun simple() {
        assertEquals(ReceiverCommands.Action.Battery, ReceiverCommands.parse("battery?"))
        assertEquals(ReceiverCommands.Action.Status, ReceiverCommands.parse("Status"))
        assertEquals(ReceiverCommands.Action.Ring, ReceiverCommands.parse("find my phone"))
        assertEquals(ReceiverCommands.Action.Stop, ReceiverCommands.parse("stop"))
        assertEquals(ReceiverCommands.Action.Ping, ReceiverCommands.parse("ping"))
    }

    @Test fun volume() {
        assertEquals(ReceiverCommands.Action.Volume(0, 50), ReceiverCommands.parse("volume 50%"))
        assertEquals(ReceiverCommands.Action.Volume(1, null), ReceiverCommands.parse("volume up"))
        assertEquals(ReceiverCommands.Action.Volume(-1, null), ReceiverCommands.parse("тише"))
        assertEquals(ReceiverCommands.Action.Volume(0, 100), ReceiverCommands.parse("volume 300"))
    }

    @Test fun unknown() {
        assertNull(ReceiverCommands.parse("open the garage"))
        assertNull(ReceiverCommands.parse(""))
    }
}
