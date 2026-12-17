package com.stegpony.android.pgpony

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PgponySignatureTest {
    @Test
    fun anUnsignedMessageHasNoSignature() {
        assertNull(PgponySignature.of(-1, null, 0L))
    }

    @Test
    fun codesBecomeStatuses() {
        val who = "Ana Example <ana@example.invalid>"
        assertEquals(SignatureStatus.Verified, PgponySignature.of(1, who, 1L)?.status)
        assertEquals(SignatureStatus.Unverified, PgponySignature.of(3, who, 1L)?.status)
        assertEquals(SignatureStatus.KeyMissing, PgponySignature.of(2, null, 1L)?.status)
        assertEquals(SignatureStatus.Invalid, PgponySignature.of(0, null, 0L)?.status)
        assertEquals(SignatureStatus.Revoked, PgponySignature.of(4, who, 1L)?.status)
        assertEquals(SignatureStatus.Expired, PgponySignature.of(5, who, 1L)?.status)
        assertEquals(SignatureStatus.NotAccepted, PgponySignature.of(6, who, 1L)?.status)
        assertEquals(SignatureStatus.NotAccepted, PgponySignature.of(7, who, 1L)?.status)
    }

    @Test
    fun aCodeFromALaterApiIsNeverGood() {
        assertEquals(SignatureStatus.NotAccepted, PgponySignature.of(99, "x", 1L)?.status)
    }

    @Test
    fun theSignerIsTheNameOrTheKeyId() {
        assertEquals("Ana Example", PgponySignature.of(1, "Ana Example <ana@example.invalid>", 1L)?.signer)
        assertEquals("ana@example.invalid", PgponySignature.of(1, "ana@example.invalid", 1L)?.signer)
        assertEquals("00000000DEADBEEF", PgponySignature.of(2, null, 0xDEADBEEFL)?.signer)
        assertEquals("", PgponySignature.of(0, "  ", 0L)?.signer)
    }
}
