# The browser protocol (version 1)

How a browser extension talks to the running tpm2, as KeePassXC-Browser talks to KeePassXC:

```
extension ⇄ native host (tpm2 browser-host) ⇄ Unix socket ⇄ tpm2 (running, a vault open)
          stdin/stdout                        browser.sock
```

The code: `BrowserProtocol` and `BrowserSession` (`app/src/commonMain`), `BrowserSocket`
(`app/src/jvmMain`); the tests (`BrowserProtocolTest`) play the extension's side.

## Transport

The socket is `$XDG_RUNTIME_DIR/tpm2/browser.sock` on Linux, else `<config>/run/browser.sock`;
its folder is 0700 and the socket 0600: only this user can connect. Each message is a JSON object
in UTF-8, framed as the browser's native messaging frames it: a 4-byte **little-endian** length,
then the bytes (at most 64 KiB). So the native host passes frames on as they are. One connection
is one session; a new one starts with a new hello.

## Handshake

The extension makes a new X25519 key pair for each connection and sends its public key:

```json
{"type": "hello", "key": "<32 bytes, base64>"}
```

tpm2 answers with its own (also new each time):

```json
{"type": "hello", "key": "<32 bytes, base64>", "app": "tpm2", "protocol": 1}
```

Both derive the **session key**: HKDF-SHA256 over the X25519 shared secret, the salt being the
extension's public key followed by tpm2's (64 bytes), info `tpm2 browser channel v1`, 32 bytes.
WebCrypto has all of it (`X25519` deriveBits, `HKDF`, `AES-GCM`).

## Messages

Everything after the hello, both ways:

```json
{"type": "message", "iv": "<12 bytes, base64>", "data": "<ciphertext and tag, base64>"}
```

AES-256-GCM with the session key, a random IV each time. The AAD is
`tpm2-browser/1 request <n>` for the extension's n-th request and `tpm2-browser/1 response <n>`
for tpm2's n-th answer, counting from 0. A message that doesn't decrypt ends the session, so none
can be replayed, reordered or reflected.

Inside: a request `{"action": …, …}`; an answer `{"ok": true, …}` or
`{"ok": false, "code": …, "error": "<for people>"}`.

| action | asks | answers |
|---|---|---|
| `associate` | `name` (e.g. "Firefox on thinkpad") | `id`, `token` (base64): keep both. tpm2 asks the user first; it keeps only the token's SHA-256 |
| `authenticate` | `id`, `token` | ok: the rest may be asked on this connection |
| `status` | | `open` (a vault is open), `vault` (its name), `device` (the Trezor in use, e.g. Trezor “Black belt”) |
| `logins` | `url` (the page's) | `logins`: `id`, `title`, `username`, `url` (the first, "+2"), `urls` (all), `exact` (for exactly this site, not one above it), `protected` (filling or copying its password asks the Trezor), `used` (ms: last read, or else changed) of the passwords for that page: those for exactly its site first, then those for another part of its site (partial matches: the same registrable domain, by the Public Suffix List), each the one used last first; no secrets. A page asking only for the username can be filled from this, without the Trezor |
| `secret` | `id`, `url` | `username`, `password`, `code` (the 2FA code, if it has a key); only if the login is for that page; a protected one asks the Trezor first |
| `search` | `query` (as tpm2's search: `github`, `user:pavel`, `url:google`), `url` (the page's) | `logins` as for `logins`, plus `url` (the first, "+2") and `forPage`; those for the page first, then the one used last; at most 30 (`more`: there were more) |
| `link` | `id`, `url` | adds the page's site to the login's URLs, if the user says yes in tpm2 (`denied` if not); then `secret` works there |
| `copy` | `id`, `what` (`username` or `password`) | tpm2 copies it to the clipboard itself (a password is cleared after a while, a protected one asks the Trezor); nothing comes back, so any login, not only the page's |
| `used` | `id`, `url` | records that the page's login was used without its password (its username filled in, the first step of a two-step login), so it's first on the next page; `mismatch` if it isn't for the page |

Codes: `bad-request`, `unknown` (not paired, or not any more: pair again), `denied` (the user
didn't allow pairing), `unauthenticated`, `locked` (no vault open), `not-found`, `mismatch` (the
login isn't for that page), `cancelled` (not confirmed on the Trezor), `failed`.

## Which logins are for which page

By host: a login is for its host and the hosts under it (`github.com`'s for `login.github.com`),
`www.` aside; only `http` and `https` pages. `github.com.evil.net` isn't `github.com`. A login's
URL may be written without the scheme. (Later: the public suffix list, for `example.co.uk`.)

## The extension's rules

- Fill only into the top page, never into frames from other sites, and only what tpm2 returned
  for that page's URL.
- Keep the `id` and `token` in the extension's storage; nothing else, and never a password.
- Ask `secret` only when the user chose to fill.
