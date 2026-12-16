# tpm2 — Trezor Password Manager

A password manager whose secrets can only be unlocked with a [Trezor](https://trezor.io) hardware
wallet. The encryption keys never exist on disk: they are derived on the device from its seed, and
every password reveal has to be confirmed on the device's screen. Besides passwords it keeps
payment cards, recovery seeds and encrypted files: one list of *items*.

Written in Kotlin Multiplatform. It talks to the Trezor directly over USB, so it needs no Trezor
Suite or Trezor Bridge. Everything it needs runs inside the JVM and ships in a single runnable JAR.

> **Status:** early development. The command-line and full-screen terminal interfaces and a local
> vault file work.
> Sync (Google Drive or a synced folder) works too.
> The GUI, the newer Trezor Host Protocol (THP) and Android support are still to come
> (see [Roadmap](#roadmap)).

## How it works: two layers of encryption

```
records ───(vault key, 1 confirmation on device)──▶ list of entries, each with its versions
                                                        title, username, URL, public note  (readable once unlocked)
                                                        sealed password + note ──(entry private key,
                                                          1 confirmation per reveal)──▶ every version's secrets
```

1. **Vault layer.** The vault's content is encrypted with a random *vault key*, which is stored
   only wrapped by the Trezor (in a *key slot* in the header). Unlocking it shows the
   list of entries (title, username, URL, public note) but none of the passwords. You confirm
   **once** on the device per session.
2. **Entry layer.** Each entry has its own X25519 key pair. Every version's password, secret note
   and 2FA key are sealed to the entry's *public* key. The *private* key is stored only wrapped by the Trezor, so
   revealing asks the device for confirmation and shows `Unlock <title> for <username>?` on its
   screen. Malware that has opened the vault still cannot read any password without you approving
   each entry on the device.

**Versions.** A change never overwrites anything: it adds a version. Since sealing only needs the
public key, adding entries and versions (editing, importing) needs **no confirmation**, and one
reveal decrypts the entry's whole history.

**Unprotected entries.** For passwords that matter less, an entry can skip the entry layer: its
password, secret note and 2FA key (a card's number, CVC and PIN, a seed's words) are then kept in
the clear *inside* the vault layer (in the
records encrypted with the vault key), so once the vault is open they're shown and copied without
asking the Trezor, and the note is searchable (the forms call it *Second note* then, as it isn't
secret). Malware that has opened the vault can read them. *Protect* (under the title in every form) (`--protect` / `--no-protect` on the command line) chooses, per
entry; new entries start as the vault's setting says (Vault › Vault settings › *Protect new entries*,
on by default; kept in the vault, the same on every computer, and followed by imports). Protecting
an entry later needs no confirmation (sealing needs only the public key); unprotecting a protected
one needs its secrets, so it reveals it first (one confirmation). Either way, the versions made
before stay as they were stored: protecting doesn't hide an older unprotected version in the
history, and an unprotected entry's older, protected versions still need a confirmation to be shown.

All keys are random and stored only *wrapped* by the Trezor's
[`CipherKeyValue`](https://github.com/satoshilabs/slips/blob/master/slip-0011.md) operation:
wrapped with `CipherKeyValue(encrypt, key)`, recovered with `CipherKeyValue(decrypt, wrapped)`.
`CipherKeyValue` AES-encrypts a value with a key derived from the device seed, the BIP-32 path, a
label string and the "ask" flags. It's deterministic, so the same device (same seed and passphrase)
always unwraps the same keys.

| | Vault key | Entry private key | File key | Fingerprint key | Seed ID |
|---|---|---|---|---|---|
| What | AES-256 | X25519 | AES-256 | HMAC-SHA256 | identifier, 128 bits |
| Where it's stored | key slot in the header | entry | file record | key slot in the header | key slot in the header |
| Label (shown on device) | `Unlock password vault?` | `Unlock <title> for <username>?` | `Decrypt <name>?` | `tpm2 fingerprints` (never shown) | `tpm2 seed id` (never shown) |
| Device asks | to unwrap | to unwrap | to unwrap | never | never |

All use the path `m/10016'/0`. Every wrapped key records its wrapping method (`type`:
`trezor-ckv`, or `trezor-ckv-silent` for the fingerprint key) and its label, so other methods (e.g.
for vaults shared between several Trezors) can be added without changing the format.

Each sealed value is ECIES: an ephemeral X25519 key agreement with the entry's public key,
HKDF-SHA256, then **AES-256-GCM** (random 96-bit IV, 128-bit tag). The vault's records are
AES-256-GCM with the vault key.
- Each record is bound to the vault ID and its own name (associated data), so records can't be moved
  between vaults or renamed. The header holds a keyed check value of the vault key, so a tampered key
  slot or a wrong key is detected.
- Each sealed value is bound to its entry ID and field (`password` / `note`), so values can't be
  swapped between entries or fields. After unwrapping, the private key is checked against the stored
  public key.

**Which Trezor opens a vault.** Every key slot records the *seed ID* of the Trezors that open it:
`SHA-256(CipherKeyValue(encrypt, 32 zero bytes))`, cut to 128 bits, with the label `tpm2 seed id`
and no confirmation. Every Trezor with the same seed and passphrase gives the same ID; any other
gives a different one. It reveals nothing about the keys (CipherKeyValue derives a separate key for
each label), and it can't be computed without the device. With it, a wrong Trezor or a wrong
passphrase is told **before** asking for a confirmation. The slot also lists the Trezors that opened
it (device ID and label, as hints). A second Trezor restored from the same seed, with its own label,
opens the vault too and is added to that list. Vaults made before seed IDs learn theirs the next
time they're opened. The seed ID does tell that two vaults belong to the same seed.

**Fingerprints.** To tell whether an imported password differs from the stored one without revealing
it, each version stores a keyed fingerprint (HMAC-SHA256, truncated to 128 bits) of its password and
of its note. The key is unwrapped by the Trezor without confirmation, once per session. The trade-off:
someone who has both the unlocked vault *and* your connected, unlocked Trezor could test password
guesses against the fingerprints without confirming on the device. Long random passwords (like the
generator's) aren't affected in practice.

**Renaming.** The label the Trezor shows is fixed when the private key is wrapped. Editing an entry
never needs a confirmation: the secrets you don't change stay sealed as they are. A new title or
username is re-wrapped into the label right away if the entry was just revealed (F4 in the edit
form); otherwise the next reveal, which unwraps the key anyway, shows the old name once and
re-wraps it under the new one, with no extra confirmation. The same goes for entries an import
renamed.

### Vault format (version 4)

A vault is a folder of files that are written once and never changed (only the header is), so that
copies of a vault on several computers and in the cloud can be synced just by copying the files the
other side lacks:

```
vault.tpm2              the header: which Trezors open the vault (JSON, not encrypted)
changes/<id>.tpm2c      one encrypted change record per save
snapshots/<id>.tpm2s    encrypted snapshots, each replacing the records before it
files/<file id>.tpm2f   encrypted files
```

The **header**:

```json
{
  "format": "tpm2-vault",
  "version": 4,
  "id": "<32 hex chars: random, permanent vault ID>",
  "label": "Personal",
  "labelAt": 1764500000000,
  "slots": [
    {
      "key": { "type": "trezor-ckv", "label": "Unlock password vault?", "value": "<hex: wrapped vault key>" },
      "fingerprintKey": { "type": "trezor-ckv-silent", "label": "tpm2 fingerprints", "value": "<hex>" },
      "seed": "<32 hex chars: seed ID of the Trezors that open this slot>",
      "devices": [ { "id": "<Trezor device ID>", "label": "My Trezor" }, { "id": "…", "label": "Backup" } ]
    }
  ],
  "check": "<hex: HMAC-SHA256(vault key, vault ID), 16 bytes>"
}
```

- **`id`** names the vault's folder (`vaults/<id>/`) and its folder wherever it's synced.
- **`label`** is a copy of the vault's name (which is kept, authenticated, in the records), so it can
  be shown in the vault list without unlocking.
- **`slots`**: one way of opening the vault each, per seed. Today there's one. A vault shared by
  Trezors with different seeds would get one slot per seed, each holding the same vault key.
- **`seed`** tells without a confirmation whether a Trezor opens the slot (see above).
- **`devices`** are hints, not secrets: the Trezors that opened the slot, the most recent last. With
  several Trezors connected, tpm2 uses one of these; if none is connected, it checks the connected
  ones' seed IDs. They're named in the error message when the wrong Trezor is used.

When copies of the header meet (syncing), their slots and Trezors are combined and the newer label
kept.

A **record** (change or snapshot) is `t2r\x01`, a 12-byte IV and the AES-256-GCM encryption of a JSON
document, with `tpm2-vault:4:<vault id>:<record name>` as associated data. Record names start with
the time in hex, so they sort by when they were written. A change record holds just what changed; a
snapshot holds everything. Both have the same shape:

```json
{
  "entries": [
    {
      "id": "6f1c0e5e…",
      "created": 1764500000000,
      "key": { "type": "trezor-ckv", "label": "Unlock GitHub for pavel?", "value": "<hex: wrapped X25519 private key>" },
      "keyAt": 1764500000000,
      "publicKey": "<hex, 32 bytes>",
      "importId": "bitwarden:<item id>",
      "versions": [
        {
          "id": "<16 hex chars, random>",
          "title": "GitHub",
          "username": "pavel",
          "url": "https://github.com",
          "publicNote": "work account",
          "modified": 1764500000000,
          "password": { "epk": "<base64 ephemeral public key>", "iv": "<base64>", "data": "<base64>" },
          "note": { "epk": "…", "iv": "…", "data": "…" },
          "passwordFingerprint": "<hex, 16 bytes>",
          "noteFingerprint": "<hex, 16 bytes>",
          "author": "<device ID of the Trezor that made this version>"
        },
        {
          "id": "…", "title": "GitHub", "modified": 1764600000000, "passwordFingerprint": "…", "noteFingerprint": "…",
          "open": { "password": "…", "note": "…", "totp": "…" }
        }
      ],
      "removed": [ "<IDs of versions a removal saw>" ],
      "readAt": 1764700000000
    }
  ],
  "files": [
    { "id": "…", "name": "passport.pdf", "size": 182044, "publicNote": "", "added": 1764500000000,
      "key": { "type": "trezor-ckv", "label": "Decrypt passport.pdf?", "value": "<hex>" }, "author": "…",
      "at": 1764500000000, "removed": false }
  ],
  "label": "Personal",
  "labelAt": 1764500000000,
  "protectNew": true,
  "protectNewAt": 1764500000000
}
```

A version is protected (`password`, `note` and `totp` sealed to the entry's key) or unprotected
(`open`: the same three in the clear, encrypted only with the record); the entry is as its latest
version is. `protectNew` is the vault's setting for new entries.

**Cards and seeds** are entries too. Their `kind` is `card` or `seed` (none: a password); it's set
when the entry is made. Each version keeps the public fields in `fields` (a card's `brand`, `last4`,
`expiry`, `holder`; a seed's `scheme` — `bip39` or `slip39` —, `words`, `shares`, `wallet`) and the
secret ones as JSON in `secretFields`, sealed like the password and bound to the entry and the field
name `fields` (a card's `number`, `cvv`, `pin`; a seed's `mnemonic`, one share per line, and
`passphrase`), with a fingerprint in `secretFieldsFingerprint`; unprotected, they're in
`open.fields`. Files stay in `files` (below), shown in the same list.

**Read time.** `readAt` is when the entry was last revealed (shown or copied, in either interface,
protected or not) on any computer, so entries not used for a long time can be found. A reveal writes
it as a small change record, at most once every 10 minutes per entry (copying a password again and
again doesn't write a record each time). Entries not revealed since tpm2 started recording it have
none: *not recorded*.

**Merging.** The vault is all its records merged. Merging gives the same result in any order and
never conflicts, which is what makes syncing safe:

- An entry's versions are a set, ordered by time. Two computers editing the same entry at the same
  time both add a version; the later one is current, and the other stays in the history.
- A removal names the versions it saw. They're gone; a version added meanwhile on another computer
  brings the entry back (with just that version), so no edit is lost.
- The device label (wrapped key), the import ID, a file's name and note, the vault's name and
  whether new entries are protected: the latest wins. So does when an entry was last read.
- A file removal is final.

The times come from a hybrid clock: a change is stamped "now", but always later than every change
the vault has seen, so a computer whose clock is behind still orders its changes after what it
synced.

**Squashing.** Every save adds a record. Now and then (after 32 records, or with more than one
snapshot) the vault writes one snapshot with everything and deletes the records it replaces. The
snapshot leaves out removed entries' history (only the entry's keys and the removed versions' IDs
remain). Squashing needs the vault
open (the Trezor), so it happens when a vault is opened or synced in the full-screen interface, or
after a command changed it. Records written meanwhile elsewhere are kept and merged as usual.

A record that can't be decrypted (damaged, or not of this vault) is skipped.

**Older formats.** Vaults made by development versions before format 4 can't be opened; tpm2 says
so. Create a new vault (and import, e.g. from a Bitwarden export).

Writes are atomic: the app writes a temporary file, then renames it.

### Data folders

A data folder holds vaults; there can be several folders (e.g. one in a synced folder), each with
several vaults:

```
vaults/<vault id>/
    vault.tpm2            the header
    changes/, snapshots/  the encrypted records
    files/<file id>.tpm2f encrypted files
    .sync/<place>.json    what was synced where (not synced itself)
```

In the full-screen interface, the vault dialog at the start chooses the folder (recent ones, or
another one) and the vault in it (or creates one). On the command line, `--dir` chooses the folder and
`--vault <label or ID prefix>` the vault (or `TPM2_DIR` / `TPM2_VAULT`); without them, the ones used
last are used. `tpm2 vaults` lists a folder's vaults.

### Configuration

This computer's configuration is kept apart from the data, in `config.json` in the platform's config
folder: `$XDG_CONFIG_HOME/tpm2` (`~/.config/tpm2`) on Linux, `~/Library/Application Support/tpm2`
on macOS, `%APPDATA%\tpm2` on Windows. It holds the settings and the recently used folders, each
with the vault opened last there. Nothing in it is secret:

```json
{
  "settings": {
    "privacyMode": true,
    "generator": { "length": 20, "lowercase": true, "uppercase": true, "digits": true, "symbols": true, "avoidAmbiguous": false }
  },
  "recent": [ { "path": "/home/pavel/.local/share/tpm2", "vault": "<vault id>" } ]
}
```

Earlier versions kept the settings in `settings.json` in the data folder. They're taken over the
first time, and the old file can be deleted.

Vault › *Vault settings* shows which settings belong to the vault (its name, kept in the vault and the
same on every computer) and which to this computer (the rest, in `config.json`), and where the
vaults, the settings and the log are.

### Log

tpm2 writes what it does to `logs/tpm2.log` in the config folder (only you can read the folder),
rolled over at 5 MB, keeping the last five. Never on the terminal, never secrets (passwords,
notes, keys, PINs, passphrases, sign-in tokens):

- starts and ends, the Trezor connecting, PIN and passphrase requests (not what was typed),
  confirmations cancelled;
- vaults unlocked, opened, created and locked;
- every change written, and every record merged from elsewhere, with what it brought: entries added,
  new versions, versions and entries marked removed, files added or removed, a rename, an entry read. Squashes
  (which records went into which snapshot, and which were deleted);
- syncs: each file downloaded, uploaded, or deleted on one side because it was deleted on the other,
  header merges, retries, sign-ins and failures;
- reveals and copies of a password, files decrypted, imports, settings saved, errors shown.

Entries and files are named by the start of their ID. Titles, file names and paths, encrypted in the
vault, are only written at the debug level: Tools › This computer › *Debug detail in the log*, or
`TPM2_LOG=debug tpm2` (also `trace`, `warn`, `error`; it overrides the setting).

```
2026-12-06 14:02:11.481 INFO  [tpm2-sync] tpm2.sync - sync 3f9a1c22 ⇄ gdrive: downloaded changes/0194f2a1c3b0-8e1f….tpm2c
2026-12-06 14:02:11.503 INFO  [main] tpm2.vault - vault 3f9a1c22: merged changes/0194f2a1c3b0-8e1f….tpm2c: entry changed 7c41d0e2: +1 version [a90b33f1]
2026-12-06 14:05:40.118 INFO  [main] tpm2.vault - vault 3f9a1c22: squashed 32 changes and 1 snapshots into snapshots/0194f2b9….tpm2s (120 entries, 3 files); deleted: …
```

### Encrypted files

Besides passwords, the vault keeps encrypted files (documents, scans, keys…). Each file gets its own
random AES-256 key, stored only wrapped by the Trezor under the label `Decrypt <name>?`. Adding a file
needs no confirmation; exporting (decrypting) it needs one. The name, size and note are kept in the
vault's encrypted entry list (see `files` above), so the `files/` folder shows only random IDs.

The content is encrypted in 64 KiB chunks with AES-256-GCM (the STREAM construction), so files of
any size are encrypted without loading them whole into memory: `"TPM2F001"`, a 7-byte random nonce
prefix, then each chunk's ciphertext and tag. Each chunk's nonce is the prefix, the chunk number and
a "last chunk" flag, so reordered, dropped or cut-off chunks are detected; the file ID is associated
data, so contents can't be swapped between files. Exports go to a temporary file first and replace the
target only when decryption succeeded.

Adding a file leaves the original where it was: delete it yourself if you no longer need it (on SSDs
and journaling file systems, deleting doesn't reliably wipe the data).

A file can be attached to a password: F7 in the password's form encrypts it into the vault right
away when editing, and when you save a new password (till then it shows as *on Save*, and Cancel drops
it). The form lists the attached files under *Attached files*.

A file remembers where it was imported from and the SHA-256 of its content. Its edit window (F4, or
a click on an attached file) shows both, and whether the file there is the same, changed or missing:
F3 exports it, F4 imports it again from a file you choose, F5 restores it to where it came from
(asking first if the file there changed), F6 (when it changed) imports it again from there, F8
deletes it. Importing again stores the new content under a new ID and removes the old one, as
encrypted contents are never rewritten (a synced copy would keep the old one). A file attached to a
password shows it under *Belongs to*: a button that reveals it.

### Sync

A vault can be synced to Google Drive or to a folder (e.g. one the Dropbox, Proton Drive or
Syncthing app keeps in sync, a network drive, a USB stick), and several computers can sync to the
same place. Syncing copies only encrypted records, so it needs neither the Trezor nor the vault key,
and the place learns nothing but the vault's header, how many records there are and when they were
written.

- Every change is synced **right after it's saved**: in the full-screen interface in the background,
  after a command when it's done. The full-screen interface also syncs every minute while a vault is
  open, to pick up changes made elsewhere (shown in the title: `⇅ 14:02`). Commands sync before
  opening the vault too.
- Since records are never changed and merging never conflicts (see *Merging* above), two computers
  can change the vault at the same time, even offline, and sync later.
- **Which vaults:** sync is turned on per vault, on each computer: Vault › Vault settings › *Sync* (or
  `tpm2 sync on` / `off`). A new vault isn't synced until then; one got from a place (check out,
  `sync clone`) is, and so is the vault `tpm2 sync add` runs in. A vault synced before this choice
  existed stays synced.
- A place keeps one folder per vault, named by its ID, laid out as on disk. A vault whose sync is on
  goes to every place (they're all your own); each is synced in turn and a failing one doesn't stop
  the others.
- Which files were deleted on purpose (squashed records, removed files) and which are just new is
  told by the list of files both sides had after the last sync, kept in `.sync/<place>.json`. A
  deletion is followed only after the snapshot that replaces the records is copied. If a place is
  emptied, everything is copied there again.

**Setting it up** in the full-screen interface: Tools › *Sync places* lists the places. F5 adds a Google Drive account, F6 a folder; F7 signs in again (Google), F8 removes a
place. F2 saves. Several places, of either kind, are fine.

**Browsing a place** (a **second computer**, or a vault not here yet): F3 *Browse* (or Enter), shown
for a place that's signed in (or whose folder is there), opens a window with the vaults in it: by
name, with their size there, the Trezors that open them and where they are on this computer.
- F2 *Check out* (for a vault not here yet) asks for the folder to keep it in: the folder whose
  content is shown, and F7 there makes a new one. It's copied there, showing how far it is (F10
  stops it, and what was copied is removed again), then it offers to open the vault (with any Trezor
  that has its seed and passphrase); it's synced from then on.
- F4 opens one that's checked out already.
- F8 deletes a vault's copy in the place, for good, after asking (not the open vault's: its sync
  would put it back right away). A computer that has the vault puts it back there when it opens it.

The vault dialog's F5 *Get from sync* (at the start, or Vault › *Open or change vault*) opens the same window, and adding a
place that holds vaults this computer doesn't have offers it.

Or with commands:

```sh
tpm2 sync add gdrive        # sign in to Google; vaults sync to Google Drive from now on
tpm2 sync add gdrive        # again: another Google account (the same one is recognized)
tpm2 sync add folder ~/Dropbox/tpm2
tpm2 sync                   # sync now
tpm2 sync list              # where vaults are synced
tpm2 sync remove gdrive     # stop syncing there, and sign out (what's there is kept)
tpm2 sync vaults gdrive     # the vaults there, by name
tpm2 sync clone gdrive Family                 # get one of them into the data folder
tpm2 --dir ~/vaults sync clone gdrive Family  # … into another folder
tpm2 sync clone gdrive      # every vault there that isn't here yet
```

**Signing in to Google** opens the browser and also puts the address in the clipboard (and shows
it), for when no browser opens. If the browser runs on another computer (e.g. tpm2 over SSH), the
last page after signing in won't load, since it's an address on the computer where tpm2 runs; copy
that page's address from the browser and paste it into tpm2 (into the dialog, or into the terminal
for `sync add`).

**Google Drive.** tpm2 keeps the vaults in a folder `tpm2` in My Drive and asks only for the
`drive.file` permission: it sees the files it made, nothing else in your Drive. Signing in uses
OAuth 2.0 for installed apps (the browser, a redirect to a local port, PKCE). The tokens are kept in
`tokens/<place>.json` in the config folder, readable only by you; they give access to tpm2's
encrypted files, not to the vault.

Because of `drive.file`, a `tpm2` folder that another Google account *shares* with you isn't
visible to tpm2 (it didn't make those files).

tpm2 signs in with its own Google OAuth client, built in (see [docs/google-oauth.md](docs/google-oauth.md)
for how it's registered). A build without one, or anyone who prefers their own client, can give one:
`tpm2 sync add gdrive --client-id <ID> --client-secret <SECRET>`, or `TPM2_GOOGLE_CLIENT_ID` and
`TPM2_GOOGLE_CLIENT_SECRET`. Every computer must use the same client: `drive.file` only shows a
client the files that client made.

Places are kept in `config.json`:

```json
"sync": [
  { "id": "gdrive", "type": "gdrive", "name": "Google Drive (you@gmail.com)", "account": "you@gmail.com" },
  { "id": "folder", "type": "folder", "name": "Folder /home/you/Dropbox/tpm2", "path": "/home/you/Dropbox/tpm2" }
]
```

(A `vaults` list there, from older versions, is ignored.) `syncVaults` holds the choice per vault
(`{ "<vault id>": true }`).

Other services (Dropbox's and Proton Drive's APIs, WebDAV, S3, IPFS) only need to list, copy and
delete files (`RemoteStore` in `vault/src/jvmMain/kotlin/tpm2/sync/`).

### Browser extensions

As KeePassXC-Browser with KeePassXC: an extension asks the running tpm2 for the logins of the page
shown and fills one in when you choose. Off by default: Tools › *This computer* › *Browser
extensions*. Then `tpm2 browser install` registers the native host with the browsers (Firefox;
with `--chrome-id ID`, Chrome, Chromium, Brave and Edge too; on Windows through the registry, HKCU,
no administrator needed), and the extension pairs
with tpm2: tpm2 asks you to allow it, by the name it gives. Paired browsers are listed in *This
computer*, each with *Remove*.

```
extension ⇄ tpm2 browser-host (the browser starts it) ⇄ Unix socket ⇄ tpm2 (running, a vault open)
```

The socket (`$XDG_RUNTIME_DIR/tpm2/browser.sock`) is for this user only. Each connection agrees on
a new key (X25519) and encrypts every message (AES-256-GCM, numbered: none can be replayed); a
paired extension proves itself with a token whose hash only is kept here. It gets the titles and
usernames of the logins for the page's site, never their secrets; a password (and 2FA code) only
for a login of that site, when it asks to fill one, through the Trezor if it's protected; tpm2
says so each time. Details: [docs/browser-protocol.md](docs/browser-protocol.md). The extension
(Firefox 130+, Chrome 133+) is in `browser/extension`; how to load it: its README.

### Recovery and caveats

- The vault is tied to the Trezor's **seed and passphrase**. If you restore the same seed on another
  Trezor, the vault opens. A different passphrase acts like a different device.
- **Back up the whole folder** (`vaults/` with each vault's folder). The Trezor holds the keys but not
  the data. Syncing (below) keeps a copy elsewhere too, but a removal is synced like everything else.
- While a session is open, the vault key and the fingerprint key stay in the process memory. Revealed passwords are kept in
  memory only as long as they're needed.

## Usage

### Full-screen interface

Run `tpm2` without a command (or `tpm2 tui`) for a Midnight Commander–style interface. It starts
with the vault dialog (the one used last highlighted: Enter), connects to the Trezor and unlocks the
vault once (PIN, passphrase and one confirmation), then keeps the session open: browsing and
searching need nothing more, and each reveal is one confirmation on the device (none for an
unprotected entry). If there's no vault
yet, F7 in the dialog creates one.

```
 Vault  New  Item  View  Tools                                                  Help
┌Trezor Password Manager · Personal · Trezor “Black belt” · ⇅ 14:02───────────┐
│Search:                                                               4 of 4 │
├ F6 type: all | passwords | cards | seeds | files ────────────────────────────┤
│Modified   Type Title       Ver P Username   URL, details         Note        │
│2026-12-01 Pass GitHub        2 ✓ pavel      https://github.com   work acco…  │
│2026-11-30 Card Visa Fio      1 ✓ P NOVAK    Visa •••• 1111 · 08/29           │
│2026-11-29 Seed Black belt    1 ✓ Safe 5     BIP39 · 24 words                 │
│2026-11-28 File passport.pdf               178 KB                 scan        │
├Password──────────────────────────────────────────────────────────────────────┤
│Title     GitHub                              Modified   2026-12-01 21:35     │
│Username  pavel                               Versions   2 (F2 shows them)    │
│URL       https://github.com/login            Protected  yes                  │
└──────────────────────────────────────────────────────────────── ⇅ Syncing… ──┘
F2 Reveal F3 Copy password F4 Edit F8 Delete                               F10 Quit
```

**Menus**, as in KeePassXC: *Vault* (open or change, import, sync now, lock, the vault's settings,
quit), *New* (a password, card, seed or file; F7 opens it, or adds the type the list shows), *Item*
(what acts on the selected item: reveal, copy, edit, delete), *View* (which type the list shows,
details, the time, the F-key bar, privacy mode), *Tools* (this computer's settings, the password
generator, sync places: a window each) and *Help* (keys and search, about). Alt and
the underlined letter opens one (Alt+V, N, I, W, T, H), or a click (a click elsewhere closes it); in it, ↑/↓ and Enter, a letter runs the command starting with it, ←/→ go to the
next menu, Esc closes. A **right-click on a row** (or Shift+F10 in the list) opens the Item menu
there, as a context menu. Each command shows its keys; the F-key bar at the bottom shows those for
the selected item (and F10 Quit); F1 Help, F7 New, F9 Settings work without being shown there.
View › *Show the F-key bar* hides it: the keys still work.

The top line names the vault, its Trezor and the last sync (`⇅ 14:02`); while a sync runs, the bottom
line says so.

`Ver` is the number of versions (1 + the changes). Colors mean one thing each: blue fields take
input, light blue (cyan) is the focus: the focused field and the selected row of the focused list
(gray without the focus); the selected row keeps its colors, as their background (a yellow
username, a green vault name). The function keys are on white. Red warns: a dialog showing revealed
secrets has a red frame, and deleting asks in red (F8 or y deletes; Enter doesn't).

The **mouse** works too: click a menu or a key in the bar at the bottom, a row to select it (double-click to
reveal), fields and buttons in dialogs; the wheel
scrolls lists. While tpm2 has the mouse, most terminals select text with **Shift** held down.

In text fields, **Shift+arrows** (and Shift+Home/End) select, **Ctrl+A** selects everything,
**Ctrl+C** copies, **Ctrl+X** cuts and **Ctrl+V** pastes; typing replaces the selection. With
the mouse, drag to select and double-click to select a word; a **right-click** (or Shift+F10)
opens *Cut, Copy, Paste, Select all*. A hidden
password can't be copied; a shown password or secret note is cleared from the clipboard after a
while, like F3's copy (30 s; Tools › This computer).

| Key | Action |
|---|---|
| Enter, F2 | reveal the item and its history (confirm on the Trezor, unless it's unprotected): a password with its 2FA key and live code, a card, a seed; the secret note. There F4 edits it without another confirmation, F5 copies the 2FA code (or a card's CVC), PgUp/PgDn page through versions, F8 deletes it, F9 shows an unprotected entry's older, protected versions too (confirm). A file: export it (decrypt it to a chosen place; confirm) |
| F3, Ctrl+C | copy the password or card number to the clipboard (confirm on the Trezor, unless unprotected); seeds aren't copied |
| Ctrl+B | copy a password's username (not secret: no Trezor); also Item › *Copy username* and the row's right-click menu |
| F4 / F7 / F8, Del | edit / new item (the New menu: password, card, seed or file) / to the trash (no question: it can be restored) |
| Ins, Ctrl+A | mark the item (▶ before its title; then the next row), or every item shown (again: none); with items marked, F8 moves them all to the trash and the other item commands wait. Marks stay only on what's shown. In the GUI, Ctrl+click marks too |
| View › Show trash | the trash instead of the items: F5 restores (the marked ones, or the one at the cursor), F8 deletes for good (asking first), Item › *Delete all in the trash* empties it. View › Show trash again: the items |
| F6 | show one type of item: all, passwords, cards, seeds, files, then all again (or click one on the line under the search) |
| `/` or just start typing | search (same syntax as `list`, below); Esc clears it |
| F9 | Tools › *This computer* (privacy mode, the list's time and details, the clipboard, the log); Tools also has the *Password generator* and *Sync places*, Vault the *Vault settings* (the vault, whether it's synced; F5 imports into it) |
| Alt+V, I, W, T, H | the menus: Vault, Item, View, Tools, Help; Vault › *Open or change vault* is the vault dialog (another vault, folder or Trezor) |
| F1 | help |
| F10, Ctrl+Q | quit |

The list shows every item, the most recently changed first: *Type* says what it is (Pass, Card,
Seed, File), *Username* who (a card's holder, a seed's wallet) and *URL, details* what (a card's
brand, last digits and expiry, a seed's kind and length, a file's size); *P* ticks the protected
ones. F6 (or `type:card` in the search) shows one type; F7 then adds that type right away. A click
on a column's heading sorts by it (▲: A to Z, the oldest or fewest first; the date, versions and P
start the other way, ▼), another click the other way round; empty cells stay last.

A password can have several URLs, one per line in its *URLs* field: the same login on several
sites (Google and YouTube, say). The list shows the first, with "+2" for the others; search and
the browser extension find it by any of them.

**Folders and vaults.** The vault dialog opens at the start (and with Vault › *Open or change
vault* or Vault settings › *Change vault…*). On top, the connected Trezors, numbered: green when unlocked (PIN entered), gray when
locked (F3 looks again after plugging one in); then the *Folder* (a recent one, or *Open another
folder…*); then the folder's vaults, the one used last highlighted, their names in green when a
connected Trezor is known to open them.
Enter or F2 unlocks the vault (one confirmation); if that fails or is cancelled, the dialog asks
again and the open vault stays open. Any Trezor with the vault's seed and passphrase opens it, and is
remembered from then on; with several connected, tpm2 uses one known to open the vault, or else
finds one by its seed (each may ask for its PIN). F1 explains this. F7 creates a vault (a name and,
with several Trezors, which one it belongs to), F5 gets one from a sync place. F10 quits at the
start, and cancels later. `tpm2 --vault NAME` skips the dialog. The open vault, its Trezor and the
sync state are shown in the frame's title.

*Open another folder…* shows a folder selector. The field at the top holds the folder that F2
chooses: the folder shown, or the one highlighted in the list. Type or paste a path there and press
Enter to go to it (or F2 to choose it right away; a folder that doesn't exist is created if you
agree). The list shows everything in the folder by name, ignoring case, with the time and size first;
folders end in `/`, and `(vaults)` marks the ones that hold vaults. Enter opens a folder, Backspace
goes up, F3 shows hidden files, F7 creates a folder.

**The trash.** Deleting an item (F8, in the list, its window or its form) moves it to the trash:
kept whole, with its history, and hidden from the list and search until it's restored (F5 in the
trash) or deleted for good there (asking first). The trash is never emptied on its own. A
password's attached files stay where they are when it goes (mark them too to move them along). It
syncs like the rest: an item moved to the trash on one computer is there on the others; the latest
move (into the trash or out of it) wins. An older tpm2 ignores the trash and shows those items.

**Cards.** Any payment card: the number, expiry, holder, security code (CVC) and PIN. The number
is grouped by four and the expiry written MM/YY as they're typed. Its brand shows next to it (Visa,
Mastercard, American Express, Discover, JCB, Diners Club, UnionPay, Maestro, told by the prefix),
with ✓ if it looks right, or a warning if the length doesn't fit the brand, the brand is unknown or
the check digit (Luhn) doesn't match, so a mistyped digit shows and the number needs no typing
twice; any number of 8 to 19 digits is saved all the same. The title defaults to the brand and last
four digits. The brand, last four digits, expiry and holder are readable once the vault is open (in
the list, searchable); the number, CVC and PIN are sealed like a password. F3 copies the number; in
the revealed card F5 copies the CVC. Bitwarden imports bring cards along as cards.

**Editing a card or a seed** (F4) changes its public fields right away, without the Trezor: the
title, *Protect*, the public note, a card's expiry and holder, a seed's wallet. The secrets (a
card's number, CVC, PIN, a seed's words and passphrase, the secret note) stay hidden until F4
*Reveal* (one confirmation; none for an unprotected one, which opens revealed), as a password's
do until Change or Reveal. Saving keeps hidden secrets as they are.

**Seeds.** A Trezor's recovery seed: BIP39 (12, 18 or 24 words; Trezor Model One, Model T, Safe and
others) or SLIP39 Shamir shares (20 or 33 words each, one after another, as many as you keep), with
an optional passphrase and which wallet it's of. As you type a word, the words it may be show under
the field (from the wordlist the words before it belong to): **Tab** completes it, as far as they
agree, then cycles through them (Shift+Tab back), never leaving the field while a word is typed
(after a space, Tab moves to the next field as usual); **Space** expands it when only one word fits; a full line goes on on the next one, so all
the words stay in sight. Every word is checked against its wordlist (the first four letters are
enough, as on the Trezor) and so is the checksum (BIP39's SHA-256 checksum,
SLIP39's RS1024 checksum, and that shares belong together), as you type: a typo shows before
saving. A seed that doesn't check out can be saved all the same (to keep what you have, e.g. while
copying it from paper): the problem shows in yellow, and the seed is marked *not valid* in the list,
the details and the revealed seed. Seeds start protected; they're never copied to the clipboard: the revealed seed shows the
words numbered, to write down.

The best backup is **two or more Trezors, each keeping the other's seed** in its vault: Trezor A's
seed in a vault Trezor B opens, and the other way round. Lose one, and the other still opens its
vault, which holds the seed to restore the first. The seed form and the revealed seed say so, with
a link to get another Trezor.

**Files** (encrypted into the vault folder): New › *File* encrypts one (no confirmation); Enter or
F2 exports it, decrypting it to a chosen place (confirm on the Trezor); F4 changes its title or its
note (renaming confirms once: the Trezor shows the name); F8 deletes it.

Files are chosen in a file selector: Enter opens a folder or picks a file, Backspace goes up, F3
shows hidden files, and you can also type a name or path (`~` is your home folder). It starts in
`~/Downloads` if there is one and remembers the last folder.

Every dialog has its own key bar in the same style (the main one is hidden while a dialog is open):
F2 saves or confirms, F10 or Esc cancels or closes. Feedback such as "Password copied" appears on the
frame's bottom line and fades after a few seconds (it's in the log too); errors still open a dialog to be
dismissed. In the entry form F1 explains the fields, F3 generates a password, F8 deletes the entry
(when editing, after asking), and
when editing, F4 reveals the current password, secret note and 2FA key (one confirmation on the
Trezor) so you can see and change them; renaming the entry afterwards needs no second confirmation.
*Protect*, under the title, says whether the entry is protected (see *Unprotected
entries* above); an unprotected entry's secrets are open in the form right away. The details under
the list say whether the selected entry is protected and when it was last read (revealed or copied,
on any computer; see *Read time* above).
When revealing an entry, F2 shows or hides the password, F3 copies it, F4 copies the 2FA code, F6
copies the username, F8 deletes the entry (after asking, as in the list), and PgUp / PgDn (or ← / →) page through older versions; the header says which
fields changed.

**2-step codes (TOTP).** An entry can hold the key for the 6-digit codes of an authenticator app:
in the entry form, *2FA key* takes the `otpauth://totp/…` address (what the site's QR code holds;
most sites also offer it as text) or the secret shown for typing in (`JBSW Y3DP …`). The live code
shows next to it (F5 copies it), and in the revealed entry (F4 copies it), with the seconds it has left. The key is kept like the
password, so seeing a code asks the Trezor if the entry is protected. Bitwarden imports bring their TOTP keys along. Keep
a second factor elsewhere too if you want the password and the code not to depend on the same
device.

**Settings**, a window each (F1 in each explains it):
- Vault › *Vault settings*: the open vault's name, *Protect new entries* (see *Unprotected entries* above), *Sync*
  (whether this computer syncs it; see *Sync*), its folder, and the Trezors known to open it, each
  *armed* (connected and unlocked), *locked* or *missing*; F5 imports into it (see *Importing*), F6
  changes the vault.
- Tools › *This computer* (F9):
  - *Privacy mode* (on by default): passwords are masked, typed twice in the entry form while
    hidden (once after a reveal shows them) and shown only after pressing Show; so is a secret note
    (a second note, not secret, stays shown). Turn it off to type a password once in plain sight and
    see it as soon as it's revealed.
  - *Show the time in the list*: the Modified column to the minute.
  - *Show details under the list*: the selected item's details, under a line naming its type
    (Password, Card, Seed, File); off, the list takes their room.
  - *Clear copied passwords after* 30 s (5–600); a note on the bottom line says when it's done.
  - *Debug detail in the log*: more detail, to find a problem (never secrets).
  - where the settings file and the log are.
- Tools › *Password generator*: length and which characters to use (lowercase, uppercase, digits, symbols, avoiding
  look-alikes such as `l`, `1`, `O`, `0`). F3 (Generate) in the entry form fills in a new password
  following these rules and saves it right away, so a password already given to a site isn't lost if the form is
  cancelled: editing, as a new version (the old password stays in the history); new, as the entry (titled after its
  site if it has no title yet), which F2 then saves the rest to.
- Tools › *Sync places*: where vaults are synced (see Sync above).

Copied passwords are removed from the clipboard after 30 seconds (or as set) and when you quit (if the clipboard
still holds them). Clipboard managers may keep their own copy. The clipboard needs a graphical
session; over SSH, use reveal instead. If the Trezor is unplugged, the next action reconnects to it.

### Commands

```
tpm2 [--dir FOLDER] [--vault ID] [<command>]

  tui                    full-screen interface (the default without a command)

  device                 show the connected Trezors (no confirmation needed)
  init [--another] [--label NAME] [--trezor ID]
                         create a new, empty vault (--another: one more next to the existing one;
                         --trezor: which Trezor, if several are connected)
  vaults                 list the folder's vaults and the Trezors that open them (no Trezor needed)
  label [NAME]           show or change the vault's name
  list  [QUERY...]       unlock the vault and list entries, optionally only matching ones
  show  <entry> [--history]
                         reveal an entry's password, 2FA code and note (confirm on device,
                         unless it's unprotected); --history shows every version
  add   --title T [--username U] [--url URL]... [--public-note TEXT] [--generate] [--totp]
        [--protect | --no-protect]
                         add an entry; asks for (or generates) the password,
                         then asks for the secret note (and the 2FA key);
                         protected or not as the vault's setting says, unless given
  edit  <entry> [--title T] [--username U] [--url URL]... [--public-note TEXT]
                [--password | --generate] [--note] [--totp] [--protect | --no-protect]
                         change an entry (--totp: a new 2FA key; empty removes it;
                         --no-protect on a protected entry confirms once)
  remove <entry>         delete an entry
  import FILE [--format F] [--dry-run]
                         import entries from another password manager

  sync                   sync the vault now (no Trezor needed)
  sync add gdrive [--client-id ID --client-secret S] | add folder PATH  [--id NAME]
                         sync there from now on; turns sync on for this vault
  sync on | off          whether this vault is synced (Vault › Vault settings › Sync)
  sync list              where vaults are synced
  sync remove PLACE      stop syncing there, and sign out
  sync vaults PLACE      the vaults a place holds, by name
  sync clone PLACE [VAULT]  get a vault from there (by name or ID start), or every one not here yet
```

### Importing

Importing needs one confirmation on the Trezor in total (to open the vault), not one per entry:
secrets are sealed without confirmation, only revealing asks. In the full-screen interface open
Vault › *Vault settings* and press **F5** (or Vault › *Import from Bitwarden*), then pick the export in the file selector: it shows what will happen (new / changed / unchanged entries) before doing it, and offers to
delete the export afterwards. The vault is written once at the end, so an interrupted import changes
nothing.

Entries the vault already has (the same Bitwarden item, or else the same title, ignoring case, and
username when that's unambiguous) are updated: if anything changed, including the password (see
fingerprints above), they get a new version and the old one stays in the history. Running the same
import again changes nothing.

```
tpm2 import --dry-run bitwarden_export.json   # see what would be imported, no Trezor needed
tpm2 import bitwarden_export.json
```

Supported: **Bitwarden** — the unencrypted `.json` export (all item types) and the `.csv` export
(logins and secure notes only). The name becomes the title, the URIs the URLs, the folder the public
note; from the `.json`, the item's creation and last change dates come along (the list sorts by them). Cards become cards (holder, number, expiry, CVC). Notes, TOTP seed, custom
fields and the details of identities and SSH keys go into the secret note. Delete the export file afterwards: it holds all passwords unencrypted.

The commands follow the settings in the data folder: with privacy mode on, a password is typed
twice without being shown; with it off, it's typed once in plain sight. `--generate` creates the
password with the generator settings. It's printed only when privacy mode is off; otherwise reveal
it with `show`.

The **public note** is plain text that isn't secret (what the account is for, which phone has the
2FA app, …). Like the title, username and URL, it's encrypted only by the vault layer, so it can be
read and searched once the vault is unlocked, without confirming each entry on the device.

**Search** (`list QUERY…`, and the full-screen interface's search): every term must match, and terms match whole words, case-insensitively.
Text is split into words at anything that isn't a letter or digit, so `github` matches
`https://github.com/login` but `git` doesn't.

```
tpm2 list github pavel                  # both words, each in any field
tpm2 list username:pavel url:github     # each word in the given field
tpm2 list url:github.com                # consecutive words
tpm2 list 'note:"work account"'         # a phrase
tpm2 list unused:100                    # not used for 100 days
```

Fields: `title`, `username` (or `user`), `url`, `note` (the public note, and the secret note of
unprotected entries; plain words search those too).

`type:card` shows one type of item: `password` (or `login`), `card`, `seed` or `file`. Plain words
also match a card's or seed's public details: its holder, brand, last four digits, wallet.

`unused:N` finds entries not used for N days: neither read (see *Read time*) nor changed in that
time, e.g. passwords to clean up. Entries not read since tpm2 started recording read times count
from their last change. It combines with other terms (`unused:100 url:shop`), and works in the
full-screen interface's search too.

`<entry>` is a prefix of an entry's ID (as printed by `list`) or its exact title (case-insensitive).

Data folder: the one used last, at first `$XDG_DATA_HOME/tpm2` on Linux,
`~/Library/Application Support/tpm2` on macOS, `%APPDATA%\tpm2` on Windows. Override it with `--dir`
or the `TPM2_DIR` environment variable. With several Trezors connected, tpm2 uses one known to open
the vault (by device ID, which is also its USB serial number, so no need to open it to tell), or else
the first whose seed ID matches.

PIN entry: on the Trezor Model T and the Safe family you enter the PIN on the device. On the
Trezor One, the CLI shows the layout and you type the positions of the digits shown scrambled on the
device's screen.

## Building and running

Requirements: **JDK 22 or newer** at runtime, because USB access uses the Foreign Function & Memory
API. The build downloads a suitable JDK automatically through Gradle toolchains.

```sh
./gradlew :cli:fatJar                      # → cli/build/libs/tpm2.jar
java -jar cli/build/libs/tpm2.jar list
./gradlew check                            # unit tests (no device needed)
```

**The desktop GUI** (new, in progress; Compose): it starts with the vault window (the vault used
last highlighted), shows the items, the search, the types and the details, reveals an item (Enter
or a double click) and copies, adds and edits passwords, cards, seeds and files (F7, F4; a file's
window: export, import again, restore, update), deletes (F8), and has the settings windows (Vault
settings, This computer, Password generator, Sync places with Google's sign-in in the browser),
makes a new vault, gets one from a sync place (F5 in the vault window, F3 in Sync places) and
imports from Bitwarden: everything the full-screen interface does. The JAR holds the native
graphics library of the
system it's built on:

```sh
./gradlew :gui:packageUberJarForCurrentOS  # → gui/build/compose/jars/tpm2-gui-<os>-<arch>-1.0.0.jar
java --enable-native-access=ALL-UNNAMED -jar gui/build/compose/jars/tpm2-gui-linux-x64-1.0.0.jar
./gradlew :gui:run                         # or straight from the sources
```

On **Windows**, run it in a console: `java -jar tpm2.jar` in Windows Terminal (best: the mouse
works there too), PowerShell or cmd, on Windows 10 or newer. Started without a console (`javaw`,
a shortcut), it opens a window of its own instead.

On **Linux**, a regular user needs a udev rule to access the Trezor. If Trezor Suite was ever
installed, the rule is probably there already. Otherwise:

```sh
sudo curl -o /etc/udev/rules.d/51-trezor.rules https://data.trezor.io/udev/51-trezor.rules
sudo udevadm control --reload-rules && sudo udevadm trigger
```

## Project layout

```
trezor/   Trezor communication (KMP)
  commonMain   protobuf messages (generated by Wire from trezor-firmware's .proto files),
               Codec v1 framing, TrezorClient (PIN / passphrase / button flow, CipherKeyValue)
  jvmMain      USB link via java-does-usb
vault/    Vault format and operations (KMP)
  commonMain   model, two-layer sealing, records and merging, Vault (list / reveal / add / edit / remove),
               configuration and settings, password generator
  jvmMain      AES-GCM and random numbers (JCA), file storage, data folder layout, config file,
               sync (three-way vault sync, folder and Google Drive places)
app/      The app without its UI (KMP): the session, the command table, the dialogs as models,
          the ports a front end implements; jvmMain: the desktop's (USB Trezor, clipboard, files,
          this computer's configuration, the log)
cli/      Command-line application (JVM), builds the runnable JAR
  tui/         full-screen interface (Lanterna), drawing :app
gui/      Desktop GUI (Compose), drawing :app
```

`commonMain` code is written to be shared later with the Android and GUI targets. Only the USB
link and the crypto primitives are platform-specific.

## Supported devices

Trezor One (firmware ≥ 1.7 with WebUSB), Model T, Safe 3, Safe 5. All of these speak the
Codec v1 protocol. Devices that only speak THP (such as the Safe 7) need the THP transport, which is
on the roadmap.

## Roadmap

1. ~~CLI with a local vault: list, show, add, edit, remove~~
2. ~~Full-screen terminal interface~~
3. THP transport (Noise XX handshake, code-entry pairing, stored pairing credentials)
4. Desktop GUI (Compose Multiplatform)
5. Android target (USB via `UsbManager`)
6. ~~Sync: Google Drive, any synced folder~~; more places (Dropbox and Proton Drive APIs, WebDAV, S3, IPFS)
7. Auto-lock after inactivity

## License

tpm2 is free software: you can redistribute it and/or modify it under the terms of the GNU General
Public License as published by the Free Software Foundation, either version 2 of the License, or (at
your option) any later version. See [LICENSE](LICENSE).

The protobuf definitions in `trezor/src/commonMain/proto` come from
[trezor-firmware](https://github.com/trezor/trezor-firmware/tree/main/common/protob) and are
licensed under LGPL-3.0.
