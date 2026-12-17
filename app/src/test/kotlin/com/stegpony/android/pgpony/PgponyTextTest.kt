package com.stegpony.android.pgpony

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PgponyTextTest {
    @Test
    fun textComesBackAsText() {
        assertEquals("hello", PgponyText.strictUtf8("hello".toByteArray()))
        assertEquals("ünïcode 北", PgponyText.strictUtf8("ünïcode 北".toByteArray()))
        assertEquals("two\nlines", PgponyText.strictUtf8("two\nlines".toByteArray()))
    }

    @Test
    fun bytesThatAreNotTextAreNotText() {
        assertNull(PgponyText.strictUtf8(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertNull(PgponyText.strictUtf8(byteArrayOf(0xC3.toByte())))
        assertNull(PgponyText.strictUtf8(byteArrayOf(0x50, 0x4B, 0x00, 0x00)))
    }

    @Test
    fun armoredMessagesAreRecognised() {
        assertTrue(PgponyText.isArmoredMessage("-----BEGIN PGP MESSAGE-----\n\nwcDM"))
        assertTrue(PgponyText.isArmoredMessage("\n  -----BEGIN PGP MESSAGE-----\nVersion: x"))
        assertFalse(PgponyText.isArmoredMessage("-----BEGIN PGP PUBLIC KEY BLOCK-----"))
        assertFalse(PgponyText.isArmoredMessage("see -----BEGIN PGP MESSAGE-----"))
        assertFalse(PgponyText.isArmoredMessage("meet at noon"))
    }
}
