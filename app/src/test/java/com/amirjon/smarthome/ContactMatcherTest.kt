package com.amirjon.smarthome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactMatcherTest {
    private val friend = CallContact("1", "Friend", "739104")
    private val living = CallContact("2", "Living Room", "5512340")
    private val kitchen = CallContact("3", "Kitchen", "88123456")
    private val olga = CallContact("4", "Olga", "612345")
    private val all = listOf(friend, living, kitchen, olga)

    @Test fun exactNameAnyCase() {
        assertEquals(friend, ContactMatcher.resolve("call Friend", all)!!.contact)
        assertEquals(friend, ContactMatcher.resolve("CALL FRIEND", all)!!.contact)
        assertEquals(living, ContactMatcher.resolve("please call my living room", all)!!.contact)
    }

    @Test fun otherLanguages() {
        assertEquals(kitchen, ContactMatcher.resolve("позвони Kitchen", all)!!.contact)
        assertEquals(friend, ContactMatcher.resolve("Friendga qo'ng'iroq qil", all)!!.contact)
        assertEquals(olga, ContactMatcher.resolve("call Olga", all)!!.contact)   // "ga" ending is not stripped from real names
    }

    @Test fun byNumber() {
        assertEquals(friend, ContactMatcher.resolve("call 739 104", all)!!.contact)
        assertEquals(ContactMatcher.How.NUMBER, ContactMatcher.resolve("739104", all)!!.how)
    }

    @Test fun prefixAndContains() {
        assertEquals(living, ContactMatcher.resolve("call living", all)!!.contact)
        assertEquals(living, ContactMatcher.resolve("call room", all)!!.contact)
    }

    @Test fun speechTypos() {
        assertEquals(living, ContactMatcher.resolve("call leaving room", all)!!.contact)
        assertEquals(kitchen, ContactMatcher.resolve("call kitchn", all)!!.contact)
    }

    @Test fun unknownIsNull() {
        assertNull(ContactMatcher.resolve("call grandma", all))
        assertNull(ContactMatcher.resolve("call", all))
        assertNull(ContactMatcher.resolve("call friend", emptyList()))
    }

    @Test fun commandDetection() {
        assertTrue(ContactMatcher.isCallCommand("Call Friend"))
        assertTrue(ContactMatcher.isCallCommand("позвони другу"))
        assertTrue(ContactMatcher.isCallCommand("Friendga qo'ng'iroq qil"))
        assertFalse(ContactMatcher.isCallCommand("turn on the light"))
    }

    @Test fun distance() {
        assertEquals(0, ContactMatcher.distance("abc", "abc"))
        assertEquals(1, ContactMatcher.distance("kitchen", "kitchn"))
        assertEquals(3, ContactMatcher.distance("", "abc"))
    }
}
