# StegPony Android 1.4.0

Status: release in progress (17 December 2026). Two test builds went to the
tester who asked for the feature, and the second was reported good. 1.4.0 is
versionCode 13 and needs StegPonyCore 1.1.0. 1.3.2 was never tagged: its one
change, the 32-bit ARM build (armeabi-v7a), ships in 1.4.0.

## What is in it

One feature, asked for in a user's email (15 December 2026): hide a message
that PGPony has encrypted, and open one again, without leaving StegPony and
without a passphrase to share. Today that is two apps and a copy and paste
each way.

The user's example was a key StegPony cannot use by itself: a v6 key with an
ML-KEM-1024 subkey. StegPony's own public-key mode takes Curve25519 keys only,
and 1.2.0's reveal through PGPony is X25519 key agreement, so neither reaches
a post-quantum key.

## Decided: key mode (15 December 2026)

The first draft of this plan kept the format as it was: the PGPony message
went inside one of StegPony's existing modes, which meant a passphrase still
had to be shared whenever the recipient's key had no Curve25519 subkey. That
defeats the point for the key in the email, so it was dropped.

Instead the format gains a fourth envelope, "OpenPGP key" (FORMAT.md section
3.4), and a third payload kind, an OpenPGP message (kind 3):

- Where the hidden elements sit, and the key that wraps the body, both come
  from the recipient's primary key fingerprint (20 bytes for v4, 32 for v5
  and v6). Any OpenPGP key works, whatever its algorithms, because StegPony
  never does any public-key work with it.
- The only payload this mode carries is an OpenPGP message. The writer
  refuses anything else and the reader treats anything else as not found.
  All secrecy comes from PGPony's encryption.
- One recipient key per image. The OpenPGP message inside can still be
  encrypted to more keys, but only the holder of the key the image was made
  for (or anyone who knows its fingerprint) can find it.

### What this mode does not hide

A fingerprint is public. Anyone who has the recipient's public key can tell
with certainty that an image holds a message for that key, and can pull the
OpenPGP message out. They cannot read it. This is weaker than passphrase mode,
where nothing can be found without the passphrase, and it is the same kind of
weakness 1.3.1 recorded for public-key mode, stated more strongly. Help, the
review screen and SECURITY.md say this in plain words. Someone who needs the
existence of the message hidden from people who know their key uses a
passphrase.

## Core (StegPonyCore, done, not yet released)

- `Payload::OpenPgp`, `HideKey::PgpKey`, `RevealKey::PgpKey`,
  `PgpFingerprint`, `pgp::primary_fingerprint` (reads the first packet of a
  key, armored or binary, v4, v5 or v6, and does not need to understand the
  algorithm).
- Bindings: `Payload.OpenPgp`, `HideSecret.PgpKey`, `RevealSecret.PgpKey`,
  `openpgpPayloadLen`, `pgpPrimaryFingerprint`.
- New frozen vectors (`pgp_key_vectors.json`), checked by the independent
  Python checker as well. Existing vectors are unchanged, so images made by
  1.0.0 to 1.3.x read as before.
- This needs a core release (1.1.0) and the submodule moved to it before the
  app can be tagged. The format version stays v1: old readers simply do not
  find a key mode message.

## How PGPony does the work

On the binding 1.2.0 and 1.3.0 already use (`PgponyClient`). Nothing new is
needed from PGPony; these are the standard OpenPGP API actions.

Hide:

1. `GET_KEY_IDS` with no user ids opens PGPony's public key picker (PGPony
   4.8.1 and newer). One key.
2. `GET_KEY` for the picked id returns the public key. The core reads its
   primary fingerprint.
3. `ENCRYPT` with `EXTRA_KEY_IDS` set to the picked id and armor off. The
   plaintext goes in through an input pipe and the OpenPGP message comes back
   through the output pipe.
4. The core hides the message as kind 3 under the fingerprint.

Reveal:

1. The core tries the fingerprints of the user's own PGPony keys, saved in
   StegPony's keyring (see below), along with every other saved key and
   passphrase as today.
2. When an OpenPGP message comes out, `DECRYPT_VERIFY` with it on the input
   pipe. PGPony finds the key and asks for the passphrase or the security key
   on its own screens (a `USER_INTERACTION_REQUIRED` answer, which
   `PgponyClient` already handles), and writes the plaintext to the output
   pipe.

`PgponyClient.fetch` only has an output pipe today. It gets a second form
that also writes an input pipe, on its own thread so a full pipe cannot block
the call. `MAX_KEY_BYTES` is a limit for keys; messages get their own, sized
from the largest bucket.

### Knowing which keys are the user's

Reveal needs the fingerprints of the user's own keys, and the provider API
has no "list my secret keys" action. So the keyring gains a "PGPony key"
entry: the user adds one through PGPony's picker once, and StegPony stores
the fingerprint and the name PGPony shows for it. No key material is stored.
The first time someone reveals with PGPony installed and no such entry, the
reveal screen offers to add one. A new PGPony action that lists secret key
fingerprints would remove this step; that is for a later PGPony release and
is not needed here.

## In the app

Hide:

- The key step gains "A PGPony key" beside passphrase and public key, shown
  only when PGPony is installed. Choosing it opens PGPony's picker.
- With that choice, the message is always encrypted by PGPony for the picked
  key; there is no separate tick box. Text and files both go through
  `ENCRYPT`.
- The size shown before hiding is the OpenPGP message's, so the encrypt call
  happens when the user leaves the message step, not at the end.
- Review names the key and says, in one sentence, that anyone with that
  public key can tell the image holds a message for it.
- The decoy stays a passphrase message. A decoy is meant to look ordinary to
  whoever is shown it.

Reveal:

- When what comes out is a kind 3 payload, StegPony goes straight to PGPony
  and shows the plaintext the way a revealed text or file is shown. If PGPony
  is not installed, or decryption is cancelled or fails, the OpenPGP message
  can be saved as `message.pgp`.
- An image made the old way (armored text hidden as ordinary text) is
  recognised by its first line and gets "Decrypt with PGPony" beside Copy.
- PGPony's signature result, when the message was signed, is shown as PGPony
  reports it. Signing from StegPony is not in 1.4.0 (see Later).

## First build (16 December 2026)

Written, compiled and run on a device (16 December 2026). Hiding for a v6
ML-KEM-1024 key into a PNG and a JPEG, revealing both with the passphrase
field empty, a file as the message, and a cover that is too small all passed:

- Hide: "A key in PGPony" on the key step, PGPony's picker, encryption when
  the key step is left, the fit check on the encrypted size, Review.
- Reveal: saved PGPony keys are tried with your own keys; an OpenPGP message
  goes straight to PGPony; on any failure it is offered as `message.pgp`.
  Armored text hidden the old way gets "Decrypt with PGPony".
- Keys: a "Keys in PGPony" section to add and remove entries.
- The core gained `pgp_user_ids`, so a picked key of any kind has a name.

Added after the first device checks (16 December 2026), decided the same day:

- Reveal: when nothing is found, PGPony is installed and no PGPony key is
  saved, the page offers "Add a key from PGPony" and looks again once one is
  added.
- PGPony's signature result is shown above a decrypted message: good from a
  verified key, good from an unverified key, signer's key missing, not valid,
  revoked, expired. A result code this build does not know is never shown as
  good.
- Help has a section on messages PGPony encrypts, with the limit in plain
  words. StegPonyCore's SECURITY.md says the same.

Not in this build:

- No decoy beside a PGPony message. The decoy section is left out for that
  choice. A decoy has to fill the same size class as a 2 KB OpenPGP message,
  which the short-decoy rules were not written for.
- Strings are English only.

The tester's build is a signed APK sent directly. No release candidate goes
to GitHub: F-Droid would pick the tag up.

Test build 1 went out on 16 December 2026 as 1.4.0-test1, versionCode 12
(1.3.2 was never tagged, so 12 is above the released 1.3.1 and below what
1.4.0 will take). It was built on the Mac with `assembleRelease` against the
sibling core checkout, signed with the release key, and linked from the rc
folder on stegpony.app. Nothing was pushed or tagged for it.

## Tester report on the first build (17 December 2026)

Passed for the tester: hiding text in an image for a key from PGPony and
revealing it, hiding a file, and no crashes.

One gap, reported as a possible quirk. On Reveal the tester got PGPony's
"Allow key agreement?" screen, allowed it, and was told nothing was found.
Pressing Reveal straight after found the message.

Read in the code (17 December 2026, second look): that screen is PGPony's
confirmation for `X25519_AGREE`, and StegPony only reaches it from "Use a key
in PGPony" on the Reveal page, the 1.2.0 route (`openPgpony`,
`revealWithPgpony`). The key picker that `addPgponyKey()` opens never shows
it. So the tester went through "Use a key in PGPony", and that route looks
only for a public-key envelope opened by key agreement. It never tries the
OpenPGP key envelope (FORMAT.md 3.4), so a key mode message is not found
there. The Reveal button tries the saved PGPony fingerprints, which is why
the second press worked. The earlier note here put this on `addPgponyKey()`
not looking again after a key is added. Nothing in the report points there,
and that path was green on the device checks of 16 December.

The tester was asked whether it happens only when the key is first added or
also on later images. That question came from the earlier reading. The answer
(17 December 2026): it happens in every case, with a key already added and
with a key chosen during the reveal, and Reveal always has to be pressed
afterwards. That fits this reading, where the result does not depend on
whether the key is saved, only on which button is pressed first. It does not
prove it: the report does not say which button was pressed first each time.
Test build 2 settles it. If Reveal still has to be pressed twice there, the
cause is somewhere else.

Fix, written 17 December 2026 for test build 2 (1.4.0-test2, versionCode 12
still), built and green on the device the same evening: "Use a key in PGPony"
also covers key mode.
The key list already carries each key's primary fingerprint
(`PgponyKey.primaryFingerprint`), so `revealWithPgpony` first tries
`RevealSecret.PgpKey` for the picked key and for the saved PGPony keys, which
needs no confirmation from PGPony. If an OpenPGP message comes out it goes to
`DECRYPT_VERIFY` as on the Reveal button. Only when none does, the key
agreement goes ahead as today. To check on a device: a key mode image through
"Use a key in PGPony" with the key saved and with no key saved, and an image
hidden for the same key the 1.3.0 way, which must still ask for the
agreement.

Still open: whether the list behind "Use a key in PGPony" should name keys
that have no Curve25519 subkey. Today it lists Curve25519 keys only, so a
key mode message for an ML-KEM-only or RSA key cannot be reached from that
button at all, only from Reveal with the key saved.

## Release (17 December 2026)

Done for the release: the 28 new strings and the store changelog in German,
Spanish, French, Brazilian Portuguese, Russian and Simplified Chinese (one
translator and one independent reviewer per language, by machine, with the
names of PGPony's trust levels taken from PGPony's own translations),
`changelogs/13.txt` in all seven store languages, the README, the version.

Still open after 1.4.0, each for a later release: a decoy beside a PGPony
message; signing from StegPony; whether "Use a key in PGPony" should list
keys with no Curve25519 subkey; a PGPony action that lists the user's own
key fingerprints.

## A user on a 32-bit phone (18 December 2026)

A new user could not install 1.3.1 from F-Droid: the client says
"Incompatible with armeabi-v7a". 1.3.1 was built for arm64-v8a and x86_64
only. The 32-bit ARM build was added after it (commit 3ad8596) and ships
in 1.4.0, so nothing new is needed. He was told 1.4.0 will install from
F-Droid. Worth a look after release: that F-Droid's build of 1.4.0 does
carry armeabi-v7a.

## Size

Each ML-KEM-1024 recipient adds about 1.7 KB before any text. Measured on
15 December 2026 (PGPonyApiTest test 10, PGPony 4.8.5): 40 bytes of text to
one v6 ML-KEM-1024 key came back as 1832 bytes, unarmored, which is the 2048
byte size class. Small covers will refuse it. The text for "this image is too
small" names the PGPony message as the reason and suggests a larger image.

## What can go wrong, and what the user is told

| Case | Shown |
|---|---|
| PGPony not installed | The key choice is not offered; a revealed OpenPGP message can be saved. |
| PGPony older than 4.8.1 (no picker) | Update PGPony. |
| First use: Connected apps consent | PGPony's screen; on yes the step repeats. |
| Picker closed, consent refused | Nothing: the user changed their mind. |
| PGPony can't encrypt to the picked key (revoked, expired, no encryption subkey) | PGPony's reason, in StegPony's words, naming the key. |
| The message does not fit the cover | Too large for this image, and why. |
| Reveal: no saved PGPony key matches | Nothing found, as for any other key, with the offer to add a PGPony key. |
| Reveal: PGPony has no secret key for the message | PGPony has no key that opens this. Save is still offered. |
| Reveal: passphrase or security key cancelled | Nothing; the result stays on screen to try again or save. |
| PGPony turns StegPony away | Remove StegPony under PGPony's Connected apps and try again. |
| PGPony stopped answering | PGPony didn't answer. |

## Tests

- Core: done with the core change (round trips for both fingerprint lengths,
  the payload restriction both ways, domain separation, fingerprint parsing
  against a GnuPG key and a v6 key, frozen vectors, the Python checker).
- Unit, app: the input pipe (a message larger than one pipe buffer, PGPony
  closing early, an error reply mid-write); keyring entries for PGPony keys;
  recognising an armored message made the old way and not mistaking ordinary
  text for one.
- With PGPonyApiTest: `ENCRYPT` and `DECRYPT_VERIFY` through the provider
  with a v6 ML-KEM-1024 key. DONE, 15 December 2026, on PGPony 4.8.5 (test
  10): one v6 session key packet of algorithm 36 (ML-KEM-1024 with X448),
  decrypted to the same bytes. Still to run with a v4 key that has an
  ML-KEM-768 subkey, a key with a passphrase and a key on a security key.
- Device: hide for a v6 ML-KEM-1024 key and reveal on the same phone, PNG and
  JPEG; a file as the message; a v4 RSA key; a key on a security key; reveal
  with no PGPony key saved; an image made the old way; a cover that is too
  small; PGPony 4.8.0 installed; PGPony not installed.

## Later

- Sign and encrypt (`SIGN_AND_ENCRYPT`), with PGPony's signing key picker.
- A PGPony action listing the user's own key fingerprints, so reveal needs no
  saved entry.
- iOS: there is no provider API there, so this plan does not carry over.

## Strings

New strings in every language the app has, in one pass at the end.
