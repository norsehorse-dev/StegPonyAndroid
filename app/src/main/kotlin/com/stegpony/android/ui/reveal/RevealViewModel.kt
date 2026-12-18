package com.stegpony.android.ui.reveal

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.stegpony.android.i18n.LanguageManager
import com.stegpony.android.card.HardwareKey
import com.stegpony.android.card.OpenPgpCardSession
import com.stegpony.android.io.Files
import com.stegpony.android.io.PickedFile
import com.stegpony.android.keys.DuplicateKeyException
import com.stegpony.android.keys.Keyring
import com.stegpony.android.R
import com.stegpony.android.pgpony.AgreedKeyDevice
import com.stegpony.android.pgpony.PgponyBatch
import com.stegpony.android.pgpony.PgponyClient
import com.stegpony.android.pgpony.PgponyContract
import com.stegpony.android.pgpony.KeyPick
import com.stegpony.android.pgpony.PgponyDeclined
import com.stegpony.android.pgpony.PgponyException
import com.stegpony.android.pgpony.PgponyKey
import com.stegpony.android.pgpony.PgponyKeys
import com.stegpony.android.pgpony.PgponyOpenPgp
import com.stegpony.android.pgpony.PgponySignature
import com.stegpony.android.pgpony.PgponyText
import com.stegpony.android.pgpony.PgponyReply
import com.stegpony.android.pgpony.pgponyErrorMessage
import com.stegpony.android.pgpony.RecordingKeyDevice
import com.stegpony.android.ui.common.errorMessage
import com.stegpony.android.ui.keys.KeysViewModel
import androidx.compose.ui.graphics.ImageBitmap
import com.stegpony.android.ui.common.Previews
import android.webkit.MimeTypeMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.stegpony_ffi.KeyDevice
import uniffi.stegpony_ffi.Payload
import uniffi.stegpony_ffi.RevealSecret
import uniffi.stegpony_ffi.StegException
import uniffi.stegpony_ffi.identityKeyPair
import uniffi.stegpony_ffi.recipientFromX25519
import uniffi.stegpony_ffi.revealText
import uniffi.stegpony_ffi.reveal as revealImage

/** Where to look: an image, or pasted text. */
enum class RevealSource { Image, Text }

sealed interface RevealOutcome {
    data class Found(val payload: Payload) : RevealOutcome
    data object NothingFound : RevealOutcome
}

/** Where a reveal through PGPony stands. */
sealed interface PgponyStep {
    /** Asking PGPony which keys it has. */
    data object Connecting : PgponyStep

    /** The user picks one of PGPony's keys. */
    data class Choosing(val keys: List<PgponyKey>) : PgponyStep

    /** Reading the image or text, before or after PGPony's part. */
    data object Looking : PgponyStep

    /** One of PGPony's own screens is up: its consent, or its confirmation. */
    data object Waiting : PgponyStep
}

class RevealViewModel(app: Application) : AndroidViewModel(app) {
    var source by mutableStateOf(RevealSource.Image)
        private set
    /** Pasted or shared-in text to look in. */
    var pastedText by mutableStateOf("")

    var image by mutableStateOf<PickedFile?>(null)
        private set
    // State, not a plain field: canReveal reads it first, and a read Compose
    // can't track would leave the Reveal button stuck until something else
    // recomposed the screen.
    private var imageBytes by mutableStateOf<ByteArray?>(null)
    /** A small picture of the chosen image, for the screen only. */
    var preview by mutableStateOf<ImageBitmap?>(null)
        private set
    var loading by mutableStateOf(false)
        private set

    var passphrase by mutableStateOf("")

    var busy by mutableStateOf(false)
        private set
    var outcome by mutableStateOf<RevealOutcome?>(null)
        private set
    var errorText by mutableStateOf<String?>(null)

    // Localized, so messages follow the in-app language before Android 13 too.
    private val context get() = LanguageManager.localized(getApplication<Application>())

    fun selectSource(s: RevealSource) {
        if (blocked || s == source) return
        source = s
        outcome = null
        errorText = null
    }

    /** Text shared in from another app. Returns false when a reveal is running and it wasn't taken. */
    fun openText(text: String): Boolean {
        if (blocked) return false
        source = RevealSource.Text
        pastedText = text
        outcome = null
        errorText = null
        return true
    }

    /** Returns false when a reveal is running and the image wasn't taken. */
    fun open(uri: Uri): Boolean {
        if (blocked) return false
        source = RevealSource.Image
        errorText = null
        outcome = null
        loading = true
        viewModelScope.launch {
            try {
                val (picked, bytes) = withContext(Dispatchers.IO) {
                    Files.describe(context, uri) to Files.readBytes(context, uri, Files.MAX_IMAGE_BYTES)
                }
                val small = withContext(Dispatchers.Default) { Previews.decode(bytes) }
                image = picked
                imageBytes = bytes
                preview = small
            } catch (e: Throwable) {
                image = null
                imageBytes = null
                preview = null
                errorText = errorMessage(context, e)
            } finally {
                loading = false
            }
        }
        return true
    }

    /** Ready once there is an image and something to try: a passphrase or at least one of your keys. */
    fun canReveal(haveKeys: Boolean): Boolean =
        hasInput && (passphrase.isNotEmpty() || haveKeys) && !blocked && !loading

    fun reveal() {
        val bytes = imageBytes
        val text = pastedText
        val fromText = source == RevealSource.Text
        if (!fromText && bytes == null) return
        val mine = Keyring.current.softwareKeys
        // Keys that live in PGPony: a message hidden for one is found from its
        // fingerprint, and PGPony decrypts what comes out.
        val inPgpony = Keyring.current.pgpony
        if (!canReveal(mine.isNotEmpty() || inPgpony.isNotEmpty())) return
        errorText = null
        outcome = null
        busy = true
        // A typed passphrase is tried alone. Trying your keys as well would
        // defeat a decoy: someone made to open an image hidden for their own
        // key types the decoy passphrase, and the key would open the real one.
        // A pasted AGE-SECRET-KEY-1… is a key, used once and not saved.
        val typed = passphrase
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.Default) {
                    val secrets: List<RevealSecret> = when {
                        isSecretKey(typed) -> listOf(RevealSecret.Identity(identityKeyPair(typed.trim()).identity))
                        typed.isNotEmpty() -> listOf(RevealSecret.Passphrase(typed))
                        else -> mine.map { RevealSecret.Identity(it.identity) } +
                            inPgpony.map { RevealSecret.PgpKey(it.fingerprint) }
                    }
                    if (fromText) {
                        revealText(text, secrets, emptyList()).payload
                    } else {
                        revealImage(bytes!!, secrets, emptyList())
                    }
                }
                // Before the found message goes on to PGPony, which checks [blocked].
                busy = false
                finish(found)
            } catch (e: Throwable) {
                errorText = errorMessage(context, e)
            } finally {
                busy = false
            }
        }
    }

    /**
     * What a reveal came to. An OpenPGP message (FORMAT.md, payload kind 3) is
     * not shown as it is: PGPony decrypts it first.
     */
    private fun finish(found: Payload?) {
        passphrase = ""
        signature = null
        when (found) {
            null -> outcome = RevealOutcome.NothingFound
            is Payload.OpenPgp -> decryptWithPgpony(
                found.data,
                Payload.File(OPENPGP_FILE_NAME, OPENPGP_MIME, found.data),
            )
            else -> outcome = RevealOutcome.Found(found)
        }
    }

    // ── A message PGPony encrypted ───────────────────────────────────────

    /** What is shown if PGPony doesn't decrypt: the message as it was found. */
    private var undecrypted: Payload? = null

    /** What PGPony reported about the signature on the message now shown; null when it was not signed. */
    var signature by mutableStateOf<PgponySignature?>(null)
        private set

    /** A PGPony screen the decrypt is waiting on. */
    private var pgponyAnswer: CompletableDeferred<Intent?>? = null

    /** Whether revealed text is an armored OpenPGP message that PGPony could decrypt. */
    fun canDecryptFound(context: Context): Boolean {
        val text = ((outcome as? RevealOutcome.Found)?.payload as? Payload.Text)?.text ?: return false
        return PgponyText.isArmoredMessage(text) && PgponyClient.isInstalled(context)
    }

    /** Decrypts revealed text that is an armored OpenPGP message, as hidden by hand before 1.4.0. */
    fun decryptFound() {
        val found = (outcome as? RevealOutcome.Found)?.payload as? Payload.Text ?: return
        if (blocked) return
        errorText = null
        // Back to the Reveal page, which is where PGPony's screens are started from.
        outcome = null
        decryptWithPgpony(found.text.toByteArray(Charsets.UTF_8), found)
    }

    private fun decryptWithPgpony(message: ByteArray, otherwise: Payload) {
        val app = getApplication<Application>()
        if (!PgponyClient.isInstalled(app)) {
            outcome = RevealOutcome.Found(otherwise)
            errorText = context.getString(R.string.openpgp_needs_pgpony)
            return
        }
        undecrypted = otherwise
        signature = null
        pgponyStep = PgponyStep.Looking
        pgponyJob = viewModelScope.launch {
            // Whatever goes wrong, the message that was found is not lost: it
            // is shown as it is, to save or to try again.
            fun giveUp(why: String?) {
                undecrypted = null
                endPgpony()
                outcome = RevealOutcome.Found(otherwise)
                errorText = why
            }
            try {
                val plain = PgponyOpenPgp.decrypt(app, message, ::showPgpony)
                undecrypted = null
                endPgpony()
                signature = plain.signature
                outcome = RevealOutcome.Found(decrypted(plain.data, plain.filename))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: PgponyDeclined) {
                giveUp(context.getString(R.string.openpgp_not_decrypted))
            } catch (e: PgponyException) {
                giveUp(pgponyErrorMessage(context, e))
            } catch (e: Throwable) {
                giveUp(errorMessage(context, e))
            }
        }
    }

    /**
     * Adds one of the user's keys from PGPony's key list and looks again.
     * Offered when nothing was found and no PGPony key is saved: a message
     * hidden for an OpenPGP key is only found once its fingerprint is known.
     */
    fun addPgponyKey() {
        if (blocked) return
        errorText = null
        pgponyStep = PgponyStep.Connecting
        pgponyJob = viewModelScope.launch {
            try {
                when (val pick = PgponyOpenPgp.pickKey(getApplication<Application>(), ::showPgpony)) {
                    is KeyPick.Picked -> {
                        val name = pick.key.userId.takeIf { it.isNotBlank() }?.let { KeysViewModel.displayName(it) }
                            ?: context.getString(R.string.pgp_key_label)
                        try {
                            Keyring.addPgpony(context, name, pick.key.fingerprint)
                        } catch (e: DuplicateKeyException) {
                            // Already saved: looking again is still what was asked for.
                        }
                        endPgpony()
                        outcome = null
                        reveal()
                    }
                    KeyPick.None -> endPgpony(context.getString(R.string.pgpony_pick_none))
                    KeyPick.Several -> endPgpony(context.getString(R.string.pgpony_pick_one))
                    KeyPick.TooOld -> endPgpony(context.getString(R.string.pgpony_too_old_pick))
                    KeyPick.NotGiven -> endPgpony(context.getString(R.string.pgpony_key_not_given))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: PgponyDeclined) {
                // PGPony's screen was closed: the user changed their mind.
                endPgpony()
            } catch (e: PgponyException) {
                endPgpony(pgponyErrorMessage(context, e))
            } catch (e: Throwable) {
                endPgpony(errorMessage(context, e))
            }
        }
    }

    /** Hands a PGPony screen to the page and waits for its answer. */
    private suspend fun showPgpony(pending: PendingIntent): Intent? {
        val answer = CompletableDeferred<Intent?>()
        pgponyAnswer = answer
        pgponyStep = PgponyStep.Waiting
        pgponyLaunch = pending
        try {
            return answer.await()
        } finally {
            pgponyAnswer = null
            if (pgponyStep == PgponyStep.Waiting) pgponyStep = PgponyStep.Looking
        }
    }

    /** What PGPony decrypted, as a message or a file. A file name in the message makes it a file. */
    private fun decrypted(data: ByteArray, filename: String?): Payload {
        if (filename != null) {
            val extension = filename.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: OCTET_STREAM
            return Payload.File(filename, mime, data)
        }
        val text = PgponyText.strictUtf8(data)
        return if (text != null) Payload.Text(text) else Payload.File(DECRYPTED_FILE_NAME, OCTET_STREAM, data)
    }

    /** Saves a revealed file to a document the user chose. */
    fun saveFile(uri: Uri) {
        val p = (outcome as? RevealOutcome.Found)?.payload as? Payload.File ?: return
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { Files.write(context, uri, p.data) }
            } catch (e: Throwable) {
                errorText = errorMessage(context, e)
            }
        }
    }

    /**
     * The hardware-key operation for the current image, run on the card
     * thread, while the card dialog is open. The image is fixed when the
     * dialog opens: an image shared in meanwhile waits (see [blocked]).
     */
    var cardOperation by mutableStateOf<((OpenPgpCardSession, ByteArray) -> Payload?)?>(null)
        private set

    /** A reveal, a hardware-key dialog or a reveal through PGPony is under way; a new image waits. */
    val blocked: Boolean get() = busy || cardOperation != null || pgponyStep != null

    fun openCard() {
        if (blocked || !hasInput) return
        if (source == RevealSource.Image) {
            val bytes = imageBytes ?: return
            cardOperation = { session: OpenPgpCardSession, pin: ByteArray -> HardwareKey.reveal(session, pin, bytes) }
            return
        }
        // Check that it is StegPony text before asking for the key's PIN; with
        // no keys this only reads the text.
        val text = pastedText
        errorText = null
        outcome = null
        busy = true
        viewModelScope.launch {
            try {
                withContext(Dispatchers.Default) { revealText(text, emptyList(), emptyList()) }
                cardOperation = { session: OpenPgpCardSession, pin: ByteArray -> HardwareKey.revealText(session, pin, text) }
            } catch (e: Throwable) {
                errorText = errorMessage(context, e)
            } finally {
                busy = false
            }
        }
    }

    fun closeCard() {
        cardOperation = null
    }

    fun cardResult(found: Payload?) {
        cardOperation = null
        errorText = null
        finish(found)
    }

    // ── Reveal through PGPony ────────────────────────────────────────────
    //
    // A key that lives in PGPony Android, on the phone or on a security key,
    // opens the image without being imported here. PGPony does the X25519
    // agreements and asks the user each time; StegPony collects the points
    // first so there is one confirmation per reveal (pgpony/PgponyReveal.kt).

    /** Where the PGPony reveal stands; null when none is under way. */
    var pgponyStep by mutableStateOf<PgponyStep?>(null)
        private set

    /** A PGPony screen for the Reveal page to start. Cleared by [pgponyLaunched]. */
    var pgponyLaunch by mutableStateOf<PendingIntent?>(null)
        private set

    /** What to do when the PGPony screen now showing returns OK; null when none is expected. */
    private var afterPgpony: (suspend (Intent?) -> Unit)? = null
    /** Said when that screen is closed without an OK. */
    private var pgponyDeclined: Int = R.string.pgpony_cancelled
    private var pgponyJob: Job? = null
    private var pgponyMaxPoints = PgponyContract.DEFAULT_MAX_POINTS
    /** Shared secrets PGPony has returned so far in this reveal; wiped when it ends, however it ends. */
    private var pgponySecrets: MutableList<ByteArray>? = null

    /** The image bytes or the text this PGPony reveal is for, fixed when it starts. */
    private var pgponyImage: ByteArray? = null
    private var pgponyText: String? = null

    fun pgponyInstalled(context: Context): Boolean = PgponyClient.isInstalled(context)

    fun openPgpony() {
        if (blocked || !hasInput) return
        if (source == RevealSource.Image) {
            pgponyImage = imageBytes ?: return
            pgponyText = null
        } else {
            pgponyImage = null
            pgponyText = pastedText
        }
        errorText = null
        outcome = null
        runPgpony { loadPgponyKeys() }
    }

    /** One step of the PGPony reveal. Any failure ends the whole reveal with a message. */
    private fun runPgpony(step: suspend () -> Unit) {
        pgponyJob = viewModelScope.launch {
            try {
                step()
            } catch (e: PgponyException) {
                endPgpony(pgponyErrorMessage(context, e))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                endPgpony(errorMessage(context, e))
            }
        }
    }

    private fun endPgpony(message: String? = null) {
        pgponyStep = null
        pgponyLaunch = null
        afterPgpony = null
        pgponyImage = null
        pgponyText = null
        pgponySecrets?.forEach { it.fill(0) }
        pgponySecrets = null
        if (message != null) errorText = message
    }

    /** Hands a PGPony screen to the page and notes what follows it. */
    private fun askInPgpony(pending: PendingIntent, declined: Int, then: suspend (Intent?) -> Unit) {
        afterPgpony = then
        pgponyDeclined = declined
        pgponyStep = PgponyStep.Waiting
        pgponyLaunch = pending
    }

    private suspend fun loadPgponyKeys() {
        pgponyStep = PgponyStep.Connecting
        val app = getApplication<Application>()
        when (val caps = PgponyClient.call(app, PgponyClient.request(PgponyContract.ACTION_GET_CAPABILITIES))) {
            // First use: PGPony asks whether StegPony may connect at all.
            is PgponyReply.NeedsUser -> return askInPgpony(caps.pending, R.string.pgpony_not_allowed) { loadPgponyKeys() }
            is PgponyReply.Error -> {
                val tooOld = PgponyClient.meansTooOld(PgponyContract.ACTION_GET_CAPABILITIES, caps.reason, caps.errorId, caps.message)
                throw if (tooOld) PgponyException.TooOld() else PgponyException.Refused(caps.reason)
            }
            is PgponyReply.Success -> {
                val actions = caps.data.getStringArrayExtra(PgponyContract.EXTRA_CAPABILITIES).orEmpty()
                if (PgponyContract.ACTION_X25519_KEYS !in actions || PgponyContract.ACTION_X25519_AGREE !in actions) {
                    throw PgponyException.TooOld()
                }
                pgponyMaxPoints = caps.data
                    .getIntExtra(PgponyContract.EXTRA_X25519_MAX_POINTS, PgponyContract.DEFAULT_MAX_POINTS)
                    .coerceIn(1, PgponyContract.DEFAULT_MAX_POINTS)
            }
        }
        when (val listed = PgponyClient.call(app, PgponyClient.request(PgponyContract.ACTION_X25519_KEYS))) {
            is PgponyReply.NeedsUser -> return askInPgpony(listed.pending, R.string.pgpony_not_allowed) { loadPgponyKeys() }
            is PgponyReply.Error -> throw PgponyException.Refused(listed.reason)
            is PgponyReply.Success -> {
                val data = listed.data
                val keys = PgponyKeys.parse(
                    data.getStringArrayExtra(PgponyContract.EXTRA_X25519_SUBKEY_FINGERPRINTS),
                    data.getStringArrayExtra(PgponyContract.EXTRA_X25519_PRIMARY_FINGERPRINTS),
                    data.getByteArrayExtra(PgponyContract.EXTRA_X25519_PUBLIC_POINTS),
                    data.getStringArrayExtra(PgponyContract.EXTRA_X25519_LABELS),
                    data.getBooleanArrayExtra(PgponyContract.EXTRA_X25519_ON_CARD),
                )
                if (keys.isEmpty()) return endPgpony(context.getString(R.string.pgpony_no_keys))
                pgponyStep = PgponyStep.Choosing(keys)
            }
        }
    }

    /** The user chose [key] from PGPony's list. */
    fun pickPgponyKey(key: PgponyKey) {
        if (pgponyStep !is PgponyStep.Choosing) return
        runPgpony { revealWithPgpony(key) }
    }

    private fun lookWith(device: KeyDevice): Payload? {
        val image = pgponyImage
        return if (image != null) {
            revealImage(image, emptyList(), listOf(device))
        } else {
            revealText(pgponyText.orEmpty(), emptyList(), listOf(device)).payload
        }
    }

    /**
     * Looks for a message hidden for an OpenPGP key (FORMAT.md 3.4) under
     * [fingerprints]. Nothing here needs PGPony: the place comes from the
     * fingerprint alone. What comes out is still encrypted.
     */
    private fun lookForKeyMode(fingerprints: List<String>): Payload.OpenPgp? {
        if (fingerprints.isEmpty()) return null
        val secrets = fingerprints.map { RevealSecret.PgpKey(it) }
        val image = pgponyImage
        val found = try {
            if (image != null) {
                revealImage(image, secrets, emptyList())
            } else {
                revealText(pgponyText.orEmpty(), secrets, emptyList()).payload
            }
        } catch (e: StegException) {
            // Not an image or text this can be read from: the key agreement
            // pass below reports it the way it always has.
            null
        }
        return found as? Payload.OpenPgp
    }

    private suspend fun revealWithPgpony(key: PgponyKey) {
        pgponyStep = PgponyStep.Looking
        // A message PGPony encrypted for this key, or for a saved PGPony key,
        // sits where the key's fingerprint says and needs no key agreement.
        // Tried first, so "Use a key in PGPony" opens those too (1.4.0).
        val fingerprints = PgponyKeys.keyModeFingerprints(
            key.primaryFingerprint,
            Keyring.current.pgpony.map { it.fingerprint },
        )
        val message = withContext(Dispatchers.Default) { lookForKeyMode(fingerprints) }
        if (message != null) {
            endPgpony()
            finish(message)
            return
        }
        val recipient = recipientFromX25519(key.point)
        // First pass: which points would the core ask this key about?
        val points = withContext(Dispatchers.Default) {
            RecordingKeyDevice(recipient).also { lookWith(it) }.points
        }
        if (points.isEmpty()) {
            // Too small to hold anything for a key: nothing to ask PGPony.
            endPgpony()
            outcome = RevealOutcome.NothingFound
            return
        }
        val secrets = mutableListOf<ByteArray>()
        pgponySecrets = secrets
        agreeInPgpony(key, recipient, points, PgponyBatch.chunks(points, pgponyMaxPoints), secrets)
    }

    /** Sends the next chunk of points; when every chunk is answered, opens the image. */
    private suspend fun agreeInPgpony(
        key: PgponyKey,
        recipient: String,
        points: List<ByteArray>,
        chunks: List<ByteArray>,
        secrets: MutableList<ByteArray>,
    ) {
        val done = secrets.size
        if (done == points.size) return openWithSecrets(recipient, points, secrets)
        // Chunks are full except the last, so the chunk in turn follows from how many secrets are in.
        val chunk = chunks[done / pgponyMaxPoints]
        val count = chunk.size / PgponyContract.POINT_LEN
        val request = PgponyClient.request(PgponyContract.ACTION_X25519_AGREE)
            .putExtra(PgponyContract.EXTRA_X25519_SUBKEY_FINGERPRINT, key.subkeyFingerprint)
            .putExtra(PgponyContract.EXTRA_X25519_POINTS, chunk)
        val app = getApplication<Application>()
        suspend fun take(reply: PgponyReply.Success) {
            val returned = reply.data.getByteArrayExtra(PgponyContract.EXTRA_X25519_SECRETS)
            try {
                secrets += PgponyBatch.split(returned, count)
            } finally {
                returned?.fill(0)
            }
            agreeInPgpony(key, recipient, points, chunks, secrets)
        }
        when (val reply = PgponyClient.call(app, request)) {
            is PgponyReply.NeedsUser -> askInPgpony(reply.pending, R.string.pgpony_cancelled) { returned ->
                pgponyStep = PgponyStep.Looking
                // PGPony keeps the result for one collection: the re-call with the intent its screen returned.
                if (returned == null) throw PgponyException.BadReply()
                when (val again = PgponyClient.call(app, returned)) {
                    is PgponyReply.Success -> take(again)
                    is PgponyReply.Error -> throw PgponyException.Refused(again.reason)
                    // It asked, the user said yes, and it asks again: don't loop.
                    is PgponyReply.NeedsUser -> throw PgponyException.BadReply()
                }
            }
            is PgponyReply.Error -> throw PgponyException.Refused(reply.reason)
            is PgponyReply.Success -> take(reply)
        }
    }

    private suspend fun openWithSecrets(recipient: String, points: List<ByteArray>, secrets: List<ByteArray>) {
        pgponyStep = PgponyStep.Looking
        val device = AgreedKeyDevice(recipient, points, secrets)
        val found = try {
            withContext(Dispatchers.Default) { lookWith(device) }
        } catch (e: StegException.KeyDevice) {
            // The core asked about a point the first pass never saw.
            throw PgponyException.BadReply()
        } finally {
            device.wipe()
        }
        endPgpony()
        finish(found)
    }

    /** The page has started the screen in [pgponyLaunch]. */
    fun pgponyLaunched() {
        pgponyLaunch = null
    }

    /** The screen could not be started at all. */
    fun pgponyLaunchFailed() {
        pgponyAnswer?.let {
            it.completeExceptionally(PgponyException.Unreachable())
            return
        }
        endPgpony(context.getString(R.string.pgpony_unreachable))
    }

    /**
     * A PGPony screen closed. Anything but OK ends the reveal. PGPony's
     * consent screen answers OK with no intent; its confirmation answers with
     * the intent to call again, which the agree step checks for itself.
     */
    fun pgponyResult(resultCode: Int, data: Intent?) {
        pgponyAnswer?.let {
            if (resultCode == Activity.RESULT_OK) it.complete(data) else it.completeExceptionally(PgponyDeclined())
            return
        }
        val then = afterPgpony ?: return
        afterPgpony = null
        if (resultCode != Activity.RESULT_OK) {
            endPgpony(context.getString(pgponyDeclined))
            return
        }
        runPgpony { then(data) }
    }

    /** The user backs out: closes the key list, or stops waiting for PGPony. */
    fun cancelPgpony() {
        pgponyJob?.cancel()
        endPgpony()
        // Stopped while PGPony was decrypting: show the message as it was found.
        undecrypted?.let { outcome = RevealOutcome.Found(it) }
        undecrypted = null
    }

    val hasImage: Boolean get() = imageBytes != null && !loading

    /** Something to look in, for the current source. */
    val hasInput: Boolean
        get() = when (source) {
            RevealSource.Image -> hasImage
            RevealSource.Text -> pastedText.isNotBlank()
        }

    companion object {
        fun isSecretKey(text: String): Boolean = text.trim().startsWith("AGE-SECRET-KEY-1", ignoreCase = true)

        /** The name an OpenPGP message is saved under when PGPony didn't decrypt it. */
        const val OPENPGP_FILE_NAME = "message.pgp"
        const val OPENPGP_MIME = "application/pgp-encrypted"
        private const val DECRYPTED_FILE_NAME = "message"
        private const val OCTET_STREAM = "application/octet-stream"
    }

    /** Forgets what was revealed. */
    fun close() {
        outcome = null
        errorText = null
        signature = null
        if (source == RevealSource.Text) pastedText = ""
        Files.clearShared(context, Files.AREA_REVEAL)
    }
}
