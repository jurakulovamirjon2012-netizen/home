package com.amirjon.callcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class IdFormatTest {
    @Test fun generatesValidNumbersOfEveryLength() {
        val r = Random(42)
        for (len in 6..8) repeat(500) {
            val id = IdFormat.generate(r, len)
            assertEquals(len, id.length)
            assertTrue(id, IdFormat.isValid(id))
        }
    }

    @Test fun lengthIsClamped() {
        assertEquals(6, IdFormat.generate(Random(1), 2).length)
        assertEquals(8, IdFormat.generate(Random(1), 20).length)
    }

    @Test fun neverStartsWithZero() {
        val r = Random(7)
        repeat(2000) { assertTrue(IdFormat.generate(r, 7)[0] != '0') }
    }

    @Test fun validation() {
        assertTrue(IdFormat.isValid("739104"))
        assertFalse(IdFormat.isValid("039104"))
        assertFalse(IdFormat.isValid("73910"))
        assertFalse(IdFormat.isValid("739104123"))
        assertFalse(IdFormat.isValid("73a104"))
        assertFalse(IdFormat.isValid(null))
    }

    @Test fun normalizeAndPretty() {
        assertEquals("739104", IdFormat.normalize(" 739-104 "))
        assertEquals("739 104", IdFormat.pretty("739104"))
        assertEquals("739 1042", IdFormat.pretty("7391042"))
        assertEquals("7391 0425", IdFormat.pretty("73910425"))
    }

    @Test fun drawsAreSpreadOut() {
        val r = Random(3)
        val set = HashSet<String>()
        repeat(5000) { set += IdFormat.generate(r, 7) }
        assertTrue("too many repeats: ${5000 - set.size}", set.size > 4980)
    }
}

class IceConfigTest {
    @Test fun splitsAndFilters() {
        val l = IceConfig.splitUrls("stun:a.com:19302, stun:b.com:3478\n bogus  turn:t.com:3478?transport=udp")
        assertEquals(listOf("stun:a.com:19302", "stun:b.com:3478", "turn:t.com:3478?transport=udp"), l)
    }

    @Test fun validation() {
        assertTrue(IceConfig.validate("stun:a.com:19302", "", "", "", false).isEmpty())
        assertTrue(IceConfig.validate("stun:a.com", "turn:t.com:3478", "", "", false).any { it.contains("username") })
        assertTrue(IceConfig.validate("stun:a.com", "", "", "", true).any { it.contains("Relay only") })
        assertTrue(IceConfig.validate("http://x", "", "", "", false).any { it.contains("STUN") })
        assertTrue(IceConfig.validate("", "turns:t.com:5349", "u", "p", true).isEmpty())
    }
}

class CallCommandTest {
    @Test fun roundTrip() {
        val c = CallCommand.cmd("turn on the light")
        val p = CallCommand.parse(c.toJson())!!
        assertEquals(CallCommand.CMD, p.type)
        assertEquals(c.id, p.id)
        assertEquals("turn on the light", p.text)
        assertNull(p.ok)
    }

    @Test fun ackKeepsOk() {
        val p = CallCommand.parse(CallCommand.ack("abc", false, "nope").toJson())!!
        assertEquals(false, p.ok)
        assertEquals("abc", p.id)
    }

    @Test fun alertKeepsKind() {
        val p = CallCommand.parse(CallCommand.alert("gas", "Danger").toJson())!!
        assertEquals("gas", p.kind)
    }

    @Test fun rejectsGarbage() {
        assertNull(CallCommand.parse("hello"))
        assertNull(CallCommand.parse("{\"t\":\"exec\",\"text\":\"rm\"}"))
        assertNotNull(CallCommand.parse("{\"t\":\"say\",\"text\":\"hi\"}"))
    }
}
