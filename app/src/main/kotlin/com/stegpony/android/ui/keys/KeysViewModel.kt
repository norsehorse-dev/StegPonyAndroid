package com.stegpony.android.ui.keys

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
import com.stegpony.android.R
import com.stegpony.android.card.CardKey
import com.stegpony.android.io.Files
import com.stegpony.android.qr.QrChunking
import com.stegpony.android.ui.scan.ScanVerdict
import com.stegpony.android.keys.Contact
import com.stegpony.android.keys.DuplicateKeyException
import com.stegpony.android.keys.KeySource
import com.stegpony.android.keys.Keyring
import com.stegpony.android.keys.MyKey
import com.stegpony.android.keys.PgponyKeyEntry
import com.stegpony.android.pgpony.KeyPick
import com.stegpony.android.pgpony.PgponyClient
import com.stegpony.android.pgpony.PgponyDeclined
import com.stegpony.android.pgpony.PgponyException
import com.stegpony.android.pgpony.PgponyOpenPgp
import com.stegpony.android.pgpony.pgponyErrorMessage
import com.stegpony.android.ui.common.errorMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.stegpony_ffi.StegException
import uniffi.stegpony_ffi.generateIdentity
import uniffi.stegpony_ffi.parseIdentityFile
import uniffi.stegpony_ffi.parseRecipient
import uniffi.stegpony_ffi.pgpPublicKey
import uniffi.stegpony_ffi.pgpSecretKey

/** A public key read from text or a file, before it is saved as a contact. */
data class LoadedKey(val recipient: String, val fingerprint: String?, val suggestedName: String?)

/** The add-contact dialog's contents. */
data class ContactDraft(
    val name: String = "",
    val keyText: String = "",
    val loaded: LoadedKey? = null,
    val error: String? = null,
)

/** An OpenPGP secret key waiting for its passphrase. */
class PendingPgp(val bytes: ByteArray, val error: String? = null)

/** Something the user asked to delete, waiting for confirmation. */
sealed interface PendingDelete {
    data class Mine(val key: MyKey) : PendingDelete
    data class Other(val contact: Contact) : PendingDelete
    data class InPgpony(val key: PgponyKeyEntry) : PendingDelete
}

class KeysViewModel(app: Application) : AndroidViewModel(app) {
    // Localized, so messages follow the in-app language before Android 13 too.
    private val context get() = LanguageManager.localized(getApplication<Application>())

    var busy by mutableStateOf(false)
        private set
    var errorText by mutableStateOf<String?>(null)
    var notice by mutableStateOf<String?>(null)

    /** Non-null while the create-key dialog is open: the label being typed. */
    var newKeyLabel by mutableStateOf<String?>(null)
    var pendingPgp by mutableStateOf<PendingPgp?>(null)
        private set
    var contactDraft by mutableStateOf<ContactDraft?>(null)
    var pendingDelete by mutableStateOf<PendingDelete?>(null)

    private fun launchTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        errorText = null
        notice = null
        viewModelScope.launch {
            try {
                block()
            } catch (e: DuplicateKeyException) {
                errorText = context.getString(R.string.key_duplicate, e.existingName)
            } catch (e: Throwable) {
                errorText = errorMessage(context, e)
            } finally {
                busy = false
            }
        }
    }

    fun startCreate() {
        newKeyLabel = context.getString(R.string.default_key_label)
    }

    fun create() {
        if (busy) return
        val label = newKeyLabel?.trim().orEmpty().ifEmpty { context.getString(R.string.default_key_label) }
        newKeyLabel = null
        launchTask {
            val pair = withContext(Dispatchers.Default) { generateIdentity() }
            Keyring.addMine(context, label, pair.identity, pair.recipient, KeySource.Generated)
            notice = context.getString(R.string.key_created)
        }
    }

    /** An age identity file, or an OpenPGP secret key (asks for its passphrase if it has one). */
    fun importMine(uri: Uri) = launchTask {
        importMineBytes(withContext(Dispatchers.IO) { Files.readBytes(context, uri, MAX_KEY_FILE) })
    }

    private suspend fun importMineBytes(bytes: ByteArray) {
        val text = bytes.toString(Charsets.UTF_8)
        if (text.startsWith("age-encryption.org/") || text.contains("-----BEGIN AGE ENCRYPTED FILE-----")) {
            errorText = context.getString(R.string.error_age_passphrase_identity)
            return
        }
        if (text.contains("AGE-SECRET-KEY-1", ignoreCase = true)) {
            val pairs = withContext(Dispatchers.Default) { parseIdentityFile(text) }
            pairs.forEachIndexed { i, p ->
                val label = context.getString(R.string.imported_key_label) + if (pairs.size > 1) " ${i + 1}" else ""
                Keyring.addMine(context, label, p.identity, p.recipient, KeySource.AgeImport)
            }
            notice = context.getString(R.string.key_imported)
            return
        }
        try {
            savePgpSecret(bytes, "")
        } catch (e: StegException.WrongPassphrase) {
            pendingPgp = PendingPgp(bytes)
        }
    }

    fun unlockPgp(passphrase: String) {
        val pending = pendingPgp ?: return
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                savePgpSecret(pending.bytes, passphrase)
                pendingPgp = null
            } catch (e: StegException.WrongPassphrase) {
                pendingPgp = PendingPgp(pending.bytes, context.getString(R.string.error_wrong_key_passphrase))
            } catch (e: DuplicateKeyException) {
                pendingPgp = PendingPgp(pending.bytes, context.getString(R.string.key_duplicate, e.existingName))
            } catch (e: Throwable) {
                // Shown in the dialog, which would otherwise hide it.
                pendingPgp = PendingPgp(pending.bytes, errorMessage(context, e))
            } finally {
                busy = false
            }
        }
    }

    fun cancelPgp() {
        pendingPgp = null
    }

    private suspend fun savePgpSecret(bytes: ByteArray, passphrase: String) {
        val key = withContext(Dispatchers.Default) { pgpSecretKey(bytes, passphrase) }
        val label = key.info.userIds.firstOrNull()?.let { displayName(it) } ?: context.getString(R.string.pgp_key_label)
        Keyring.addMine(context, label, key.identity, key.info.recipient, KeySource.Pgp, key.info.subkeyFingerprint)
        notice = context.getString(R.string.key_imported)
    }

    fun startContact() {
        contactDraft = ContactDraft()
    }

    /** Reads a contact's public key from a file: an OpenPGP key, or a text file with an age1… line. */
    fun loadContactFile(uri: Uri) {
        val draft = contactDraft ?: return
        viewModelScope.launch {
            val updated = try {
                val bytes = withContext(Dispatchers.IO) { Files.readBytes(context, uri, MAX_KEY_FILE) }
                val loaded = withContext(Dispatchers.Default) { resolve(bytes) }
                draft.copy(
                    loaded = loaded,
                    keyText = "",
                    name = draft.name.ifBlank { loaded.suggestedName.orEmpty() },
                    error = null,
                )
            } catch (e: Throwable) {
                draft.copy(error = errorMessage(context, e))
            }
            // The dialog may have been closed while the file was read.
            if (contactDraft != null) contactDraft = updated
        }
    }

    fun saveContact() {
        val draft = contactDraft ?: return
        if (busy) return
        busy = true
        viewModelScope.launch {
            try {
                val loaded = draft.loaded ?: withContext(Dispatchers.Default) {
                    resolve(draft.keyText.toByteArray(Charsets.UTF_8))
                }
                val name = draft.name.trim().ifEmpty { loaded.suggestedName ?: context.getString(R.string.default_contact_name) }
                Keyring.addContact(context, name, loaded.recipient, loaded.fingerprint)
                contactDraft = null
                notice = context.getString(R.string.contact_added, name)
            } catch (e: DuplicateKeyException) {
                contactDraft = draft.copy(error = context.getString(R.string.key_duplicate, e.existingName))
            } catch (e: Throwable) {
                contactDraft = draft.copy(error = errorMessage(context, e))
            } finally {
                busy = false
            }
        }
    }

    fun confirmDelete() {
        if (busy) return
        val target = pendingDelete ?: return
        pendingDelete = null
        launchTask {
            when (target) {
                is PendingDelete.Mine -> Keyring.removeMine(context, target.key.id)
                is PendingDelete.Other -> Keyring.removeContact(context, target.contact.id)
                is PendingDelete.InPgpony -> Keyring.removePgpony(context, target.key.id)
            }
        }
    }

    // ── Keys that live in PGPony ─────────────────────────────────────────
    //
    // A message hidden for an OpenPGP key is found from the key's fingerprint
    // (FORMAT.md 3.4). PGPony's provider has no way to list your own keys, so
    // you pick yours once in its key list and the fingerprint is kept here.

    /** A PGPony screen for the page to start. Cleared by [pgponyLaunched]. */
    var pgponyLaunch by mutableStateOf<PendingIntent?>(null)
        private set

    /** PGPony is being asked, or one of its screens is up. */
    var pgponyWaiting by mutableStateOf(false)
        private set
    private var pgponyAnswer: CompletableDeferred<Intent?>? = null
    private var pgponyJob: Job? = null

    fun pgponyInstalled(context: Context): Boolean = PgponyClient.isInstalled(context)

    private suspend fun showPgpony(pending: PendingIntent): Intent? {
        val answer = CompletableDeferred<Intent?>()
        pgponyAnswer = answer
        pgponyLaunch = pending
        try {
            return answer.await()
        } finally {
            pgponyAnswer = null
        }
    }

    /** Opens PGPony's key list and keeps the picked key's fingerprint. */
    fun addFromPgpony() {
        if (busy || pgponyWaiting) return
        errorText = null
        notice = null
        pgponyWaiting = true
        pgponyJob = viewModelScope.launch {
            try {
                when (val pick = PgponyOpenPgp.pickKey(getApplication<Application>(), ::showPgpony)) {
                    is KeyPick.Picked -> {
                        val name = pick.key.userId.takeIf { it.isNotBlank() }?.let { displayName(it) }
                            ?: context.getString(R.string.pgp_key_label)
                        Keyring.addPgpony(context, name, pick.key.fingerprint)
                        notice = context.getString(R.string.pgpony_key_added)
                    }
                    KeyPick.None -> errorText = context.getString(R.string.pgpony_pick_none)
                    KeyPick.Several -> errorText = context.getString(R.string.pgpony_pick_one)
                    KeyPick.TooOld -> errorText = context.getString(R.string.pgpony_too_old_pick)
                    KeyPick.NotGiven -> errorText = context.getString(R.string.pgpony_key_not_given)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: PgponyDeclined) {
                // A PGPony screen was closed: the user changed their mind.
            } catch (e: DuplicateKeyException) {
                errorText = context.getString(R.string.key_duplicate, e.existingName)
            } catch (e: PgponyException) {
                errorText = pgponyErrorMessage(context, e)
            } catch (e: Throwable) {
                errorText = errorMessage(context, e)
            } finally {
                pgponyWaiting = false
                pgponyLaunch = null
            }
        }
    }

    /** The page has started the screen in [pgponyLaunch]. */
    fun pgponyLaunched() {
        pgponyLaunch = null
    }

    fun pgponyLaunchFailed() {
        pgponyAnswer?.completeExceptionally(PgponyException.Unreachable())
    }

    fun pgponyResult(resultCode: Int, data: Intent?) {
        val answer = pgponyAnswer ?: return
        if (resultCode == Activity.RESULT_OK) answer.complete(data) else answer.completeExceptionally(PgponyDeclined())
    }

    /** Stops waiting for PGPony. */
    fun cancelPgpony() {
        pgponyJob?.cancel()
    }

    var confirmReset by mutableStateOf(false)

    /** The key whose public half is shown as a QR code, or null. */
    var qrFor by mutableStateOf<MyKey?>(null)

    /** True while the QR scanner is open over the add-contact dialog. */
    var scanning by mutableStateOf(false)
    private val frames = QrChunking.Collector()

    fun startScan() {
        frames.reset()
        scanning = true
    }

    fun stopScan() {
        scanning = false
        frames.reset()
    }

    /**
     * Judges one scanned code for the add-contact dialog: an age1… recipient
     * (StegPony, AgePony), an armored OpenPGP public key (PGPony), or one part
     * of PGPony's multi-code export. Secret keys are refused.
     */
    fun onScanned(raw: String): ScanVerdict {
        val text = if (QrChunking.isFrame(raw)) {
            when (val outcome = frames.offer(raw)) {
                is QrChunking.Outcome.Complete -> outcome.text
                is QrChunking.Outcome.Progress ->
                    return ScanVerdict.Note(context.getString(R.string.scan_part, outcome.have, outcome.total), false)
                is QrChunking.Outcome.Duplicate ->
                    return ScanVerdict.Note(context.getString(R.string.scan_part, outcome.have, outcome.total), false)
                is QrChunking.Outcome.Restarted ->
                    return ScanVerdict.Note(context.getString(R.string.scan_part, outcome.have, outcome.total), false)
                else -> return ScanVerdict.Note(context.getString(R.string.scan_not_a_key), true)
            }
        } else {
            raw
        }
        if (isSecret(text)) return ScanVerdict.Note(context.getString(R.string.scan_secret_key), true)
        return try {
            val loaded = resolve(text.toByteArray(Charsets.UTF_8))
            val draft = contactDraft ?: ContactDraft()
            contactDraft = draft.copy(
                loaded = loaded,
                keyText = "",
                name = draft.name.ifBlank { loaded.suggestedName.orEmpty() },
                error = null,
            )
            stopScan()
            ScanVerdict.Accept
        } catch (e: Exception) {
            ScanVerdict.Note(context.getString(R.string.scan_not_a_key), true)
        }
    }

    /**
     * A key shared in from another app (PGPony, AgePony, a file manager). A
     * public key opens the add-contact dialog; a secret key goes through the
     * same import as Keys → Import.
     */
    fun receiveFile(uri: Uri) {
        viewModelScope.launch {
            try {
                receiveShared(withContext(Dispatchers.IO) { Files.readBytes(context, uri, MAX_KEY_FILE) })
            } catch (e: Throwable) {
                errorText = errorMessage(context, e)
            }
        }
    }

    fun receiveShared(bytes: ByteArray) {
        if (isSecret(bytes.toString(Charsets.UTF_8))) {
            launchTask { importMineBytes(bytes) }
            return
        }
        viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.Default) { resolve(bytes) }
                contactDraft = ContactDraft(name = loaded.suggestedName.orEmpty(), loaded = loaded)
            } catch (e: Throwable) {
                errorText = context.getString(R.string.shared_not_a_key)
            }
        }
    }

    /** True while the add-hardware-key dialog is open. */
    var addingCard by mutableStateOf(false)

    /** Saves the public half of a card's decryption key, read without a PIN. */
    fun addHardware(key: CardKey) {
        addingCard = false
        launchTask {
            Keyring.addMine(context, key.label, "", key.recipient, KeySource.Hardware, key.fingerprint)
            notice = context.getString(R.string.card_added, key.label)
        }
    }

    fun retryLoad() = launchTask { Keyring.retry(context) }

    fun reset() {
        confirmReset = false
        launchTask { Keyring.reset(context) }
    }

    companion object {
        /** Secret key material, which never becomes a contact. */
        fun isSecret(text: String): Boolean =
            text.contains("AGE-SECRET-KEY-1", ignoreCase = true) ||
                text.contains("-----BEGIN PGP PRIVATE KEY BLOCK-----") ||
                text.startsWith("age-encryption.org/") ||
                text.contains("-----BEGIN AGE ENCRYPTED FILE-----")

        const val MAX_KEY_FILE = 1L * 1024 * 1024

        /** "Ana Example <ana@example.org>" shows as "Ana Example". */
        fun displayName(userId: String): String =
            userId.substringBefore(" <").trim().ifEmpty { userId.trim() }

        /** An age1… recipient anywhere in the text (one per line), or an OpenPGP public key. */
        fun resolve(bytes: ByteArray): LoadedKey {
            val text = bytes.toString(Charsets.UTF_8)
            val armored = text.contains("-----BEGIN PGP")
            val ageLine = if (armored) {
                null
            } else {
                text.lineSequence()
                    .map { it.trim().substringBefore(' ') }
                    .firstOrNull { it.startsWith("age1", ignoreCase = true) }
            }
            if (ageLine != null) {
                return LoadedKey(parseRecipient(ageLine), null, null)
            }
            val info = pgpPublicKey(bytes)
            return LoadedKey(info.recipient, info.subkeyFingerprint, info.userIds.firstOrNull()?.let { displayName(it) })
        }
    }
}
