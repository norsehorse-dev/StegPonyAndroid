package com.stegpony.android.pgpony

/** A Curve25519 encryption subkey PGPony holds, as X25519_KEYS lists it. */
class PgponyKey(
    /** Upper-case hex: 40 digits for a v4 key, 64 for v5 and v6. */
    val subkeyFingerprint: String,
    val primaryFingerprint: String,
    /** The key's primary User ID. May be empty. */
    val label: String,
    /** True when the subkey's secret is on a security key. */
    val onCard: Boolean,
    /** The 32-byte public u-coordinate. */
    val point: ByteArray,
)

object PgponyKeys {
    private val FINGERPRINT = Regex("^(?:[0-9A-Fa-f]{40}|[0-9A-Fa-f]{64})$")

    /**
     * The primary fingerprints to try for a message hidden for an OpenPGP key
     * (FORMAT.md 3.4) when the user reveals with [picked] from PGPony's list:
     * that key first, then the PGPony keys saved in the keyring. Anything
     * that is not a v4 or a v5/v6 fingerprint is left out, and so is a
     * fingerprint already in the list, whatever its case.
     */
    fun keyModeFingerprints(picked: String, saved: List<String>): List<String> =
        (listOf(picked) + saved)
            .map { it.filterNot(Char::isWhitespace) }
            .filter { FINGERPRINT.matches(it) }
            .distinctBy { it.uppercase() }

    /**
     * The parallel arrays of an X25519_KEYS reply as a list. The fingerprints
     * and the points decide how many keys there are and must agree; a reply
     * where they don't is refused whole. The other arrays only describe a key,
     * so a missing entry there is left empty.
     */
    fun parse(
        subkeyFingerprints: Array<String>?,
        primaryFingerprints: Array<String>?,
        points: ByteArray?,
        labels: Array<String>?,
        onCard: BooleanArray?,
    ): List<PgponyKey> {
        val fingerprints = subkeyFingerprints ?: emptyArray()
        val all = points ?: ByteArray(0)
        if (all.size != fingerprints.size * PgponyContract.POINT_LEN) throw PgponyException.BadReply()
        return fingerprints.mapIndexed { i, fingerprint ->
            if (fingerprint.isBlank()) throw PgponyException.BadReply()
            PgponyKey(
                subkeyFingerprint = fingerprint,
                primaryFingerprint = primaryFingerprints?.getOrNull(i).orEmpty(),
                label = labels?.getOrNull(i).orEmpty(),
                onCard = onCard?.getOrNull(i) ?: false,
                point = all.copyOfRange(i * PgponyContract.POINT_LEN, (i + 1) * PgponyContract.POINT_LEN),
            )
        }
    }
}
