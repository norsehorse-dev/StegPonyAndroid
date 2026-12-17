package com.stegpony.android.pgpony

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.content.IntentCompat
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openintents.openpgp.OpenPgpMetadata
import uniffi.stegpony_ffi.StegException
import uniffi.stegpony_ffi.pgpPrimaryFingerprint
import uniffi.stegpony_ffi.pgpUserIds

/** One of PGPony's screens was closed without an OK: the user changed their mind. */
class PgponyDeclined : Exception("declined in PGPony")

/**
 * Shows one of PGPony's screens and returns what it answered with on OK: the
 * request to send again, or null for its Connected apps consent, which is
 * followed by the same request. Throws [PgponyDeclined] for anything but OK.
 */
typealias PgponyScreen = suspend (PendingIntent) -> Intent?

/**
 * A public key picked in PGPony, of any algorithm. StegPony keeps its primary
 * fingerprint, which is where a message for it is hidden (FORMAT.md 3.4), and
 * never the key.
 */
class PgponyPublicKey(
    /** The 64-bit key id PGPony's picker answered with. */
    val keyId: Long,
    /** Primary fingerprint, upper-case hex: 40 digits for a v4 key, 64 for v5 and v6. */
    val fingerprint: String,
    /** The first User ID as the key has it. May be empty. */
    val userId: String,
)

sealed interface KeyPick {
    class Picked(val key: PgponyPublicKey) : KeyPick

    /** The picker was shown and nothing was ticked. */
    data object None : KeyPick

    /** More than one key was ticked. */
    data object Several : KeyPick

    /** A PGPony from before 4.8.1: no picker. */
    data object TooOld : KeyPick

    /** PGPony would not hand the picked key over. */
    data object NotGiven : KeyPick
}

/** What PGPony decrypted, and the file name the message carried, when it carried one. */
class PgponyPlaintext(val data: ByteArray, val filename: String?)

/**
 * Whole OpenPGP operations done by PGPony over its provider: pick a public
 * key, encrypt for it, decrypt. StegPony holds no key for any of them.
 */
object PgponyOpenPgp {
    /** PGPony's screens before one request is answered: its consent, then one of its own. */
    private const val MAX_ROUNDS = 3

    /** The name OpenPGP gives a message with no file name. */
    private const val CONSOLE = "_CONSOLE"

    /** Opens PGPony's public key picker and reads the picked key. */
    suspend fun pickKey(context: Context, show: PgponyScreen): KeyPick {
        var request = PgponyClient.request(PgponyContract.ACTION_GET_KEY_IDS)
        var pickerShown = false
        repeat(MAX_ROUNDS) {
            when (val reply = PgponyClient.call(context, request)) {
                is PgponyReply.NeedsUser -> {
                    val returned = show(reply.pending)
                    if (returned != null) {
                        request = returned
                        pickerShown = true
                    }
                }
                is PgponyReply.Error -> {
                    // A PGPony that doesn't take our API version is an old one.
                    if (reply.reason == null && reply.errorId == PgponyContract.ERROR_INCOMPATIBLE_API_VERSIONS) {
                        return KeyPick.TooOld
                    }
                    throw PgponyException.Refused(reply.reason)
                }
                is PgponyReply.Success -> {
                    val ids = reply.data.getLongArrayExtra(PgponyContract.RESULT_KEY_IDS)
                    return when (val answer = PgponyPick.read(ids, pickerShown)) {
                        PickAnswer.TooOld -> KeyPick.TooOld
                        PickAnswer.None -> KeyPick.None
                        PickAnswer.Several -> KeyPick.Several
                        is PickAnswer.One -> fetchKey(context, answer.keyId)
                    }
                }
            }
        }
        // Still asking after its consent and its picker: not in the contract.
        throw PgponyException.BadReply()
    }

    private suspend fun fetchKey(context: Context, keyId: Long): KeyPick {
        val request = PgponyClient.request(PgponyContract.ACTION_GET_KEY).putExtra(PgponyContract.EXTRA_KEY_ID, keyId)
        val (reply, bytes) = PgponyClient.fetch(context, request)
        return when (reply) {
            is PgponyReply.Error -> KeyPick.NotGiven
            // The picker was just answered; asking again here is not in the contract.
            is PgponyReply.NeedsUser -> throw PgponyException.BadReply()
            is PgponyReply.Success -> try {
                withContext(Dispatchers.Default) {
                    KeyPick.Picked(
                        PgponyPublicKey(
                            keyId = keyId,
                            fingerprint = pgpPrimaryFingerprint(bytes),
                            userId = pgpUserIds(bytes).firstOrNull().orEmpty(),
                        ),
                    )
                }
            } catch (e: StegException) {
                // What came back is not a public key.
                throw PgponyException.BadReply()
            }
        }
    }

    /**
     * Has PGPony encrypt [plaintext] for the key with [keyId] and returns the
     * OpenPGP message, binary. [filename] travels inside the message and comes
     * back from [decrypt]; null for a typed message.
     */
    suspend fun encrypt(
        context: Context,
        keyId: Long,
        plaintext: ByteArray,
        filename: String?,
        show: PgponyScreen,
    ): ByteArray {
        var request = PgponyClient.request(PgponyContract.ACTION_ENCRYPT)
            .putExtra(PgponyContract.EXTRA_KEY_IDS, longArrayOf(keyId))
            .putExtra(PgponyContract.EXTRA_REQUEST_ASCII_ARMOR, false)
        if (filename != null) request.putExtra(PgponyContract.EXTRA_ORIGINAL_FILENAME, filename)
        repeat(MAX_ROUNDS) {
            val (reply, message) = PgponyClient.exchange(context, request, plaintext)
            when (reply) {
                is PgponyReply.Success -> {
                    if (message.isEmpty()) throw PgponyException.BadReply()
                    return message
                }
                is PgponyReply.NeedsUser -> show(reply.pending)?.let { request = it }
                is PgponyReply.Error -> throw PgponyException.EncryptFailed()
            }
        }
        throw PgponyException.BadReply()
    }

    /**
     * Has PGPony decrypt [message], binary or armored. PGPony finds the key
     * and asks for its passphrase or its security key on its own screens.
     */
    suspend fun decrypt(context: Context, message: ByteArray, show: PgponyScreen): PgponyPlaintext {
        var request = PgponyClient.request(PgponyContract.ACTION_DECRYPT_VERIFY)
        repeat(MAX_ROUNDS) {
            val (reply, plaintext) = PgponyClient.exchange(context, request, message)
            when (reply) {
                is PgponyReply.Success -> return PgponyPlaintext(plaintext, filenameOf(reply.data))
                is PgponyReply.NeedsUser -> show(reply.pending)?.let { request = it }
                is PgponyReply.Error -> throw PgponyException.DecryptFailed()
            }
        }
        throw PgponyException.BadReply()
    }

    private fun filenameOf(reply: Intent): String? = try {
        IntentCompat.getParcelableExtra(reply, PgponyContract.RESULT_METADATA, OpenPgpMetadata::class.java)
            ?.filename
            ?.takeIf { it.isNotBlank() && it != CONSOLE }
    } catch (e: RuntimeException) {
        // Metadata that can't be read costs the file name, not the message.
        null
    }
}

object PgponyText {
    /** The first line of an armored OpenPGP message. */
    private const val ARMOR_HEAD = "-----BEGIN PGP MESSAGE-----"

    /** [data] as text when it is well-formed UTF-8 with nothing a text field can't show; null otherwise. */
    fun strictUtf8(data: ByteArray): String? {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString()
        } catch (e: CharacterCodingException) {
            return null
        }
        return text.takeIf { t -> t.none { it == '\u0000' } }
    }

    /** Whether revealed text is an armored OpenPGP message, as hidden by hand before 1.4.0. */
    fun isArmoredMessage(text: String): Boolean = text.trimStart().startsWith(ARMOR_HEAD)
}
