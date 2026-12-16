# Store listing: Chrome Web Store (and Edge Add-ons)

What to fill in for the first upload (`tpm2-chrome-extension.zip` from the downloads, or
`deploy/package.sh`). Later versions only need the new zip.

## Package

Upload `tpm2-chrome-extension.zip`. Visibility: **Unlisted** (only people with the link find it;
the downloads page links it). Distribution: all regions.

## Store listing

**Name** (from the manifest): tpm2

**Summary** (from the manifest's description; at most 132 characters):
Fills in logins from tpm2, the Trezor Password Manager, running on this computer.

**Description**:

```
tpm2 is a free, open-source password manager whose secrets can only be unlocked with a Trezor
hardware wallet. This extension connects your browser to tpm2 running on your computer, so you
can fill in logins without copying and pasting.

• The logins for the site you're on, the one you used last first; a click fills in the username
  and password. Pages that ask for the username first (as Google does) get just the username, no
  Trezor needed for that step.
• Search your whole vault from the popup, as in tpm2.
• Copy a username or password: tpm2 copies it itself (and clears it after a while), so the
  password never reaches the browser.
• Two-step codes (TOTP): filled in, or shown to copy.
• Optionally in the side panel, so it stays open while you work.

Your passwords stay in tpm2: the extension gets a password only at the moment you fill it in,
after tpm2, and for a protected login your Trezor, allows it. It talks only to tpm2 on the same
computer (native messaging, encrypted between them), never over the network, and stores nothing
but its pairing with tpm2.

You need tpm2 (downloads for Windows, macOS and Linux: https://trezor-password-manager.com/downloads)
and a Trezor. In tpm2: Tools › This computer › Browser extensions on, then run
"tpm2 browser install --chrome-id <this extension's ID>" once, and pair.

tpm2 is an independent project, not affiliated with SatoshiLabs. Trezor is a trademark of
SatoshiLabs s.r.o.
```

**Category**: Tools (Productivity › Tools). **Language**: English.

**Graphics**:
- Store icon: `browser/extension/icons/icon-128.png` (also in the package).
- Small promo tile (440×280): `browser/store/promo-440x280.png`.
- Screenshots (1280×800 or 640×400, at least one): the popup on a login page, and the side panel.
  Take them in Chrome once it's installed (not made here).

**Official URL / homepage**: https://trezor-password-manager.com
**Support URL**: https://github.com/trezorpasswdmanager-max/cli-application/issues

## Privacy practices

**Single purpose**:
Fills in and copies logins from the tpm2 password manager running on the same computer.

**Permission justifications**:

| Permission | Justification |
|---|---|
| `nativeMessaging` | The extension's only connection: to the tpm2 app on the same computer (its native messaging host), which holds the logins. Nothing goes over the network. |
| `activeTab` | To read the address of the tab the user opened the extension on (to list that site's logins), and to fill in a login there when the user chooses one. |
| `scripting` | To type the chosen username, password or two-step code into the login form of that tab, at the user's click. No script runs on pages otherwise. |
| `storage` | To keep the pairing with tpm2 (an identifier and a random token) and whether the user chose the side panel. No login data is stored. |
| `sidePanel` | To show the extension in Chrome's side panel when the user chooses it, so it stays open. |
| Optional: `tabs`, all sites (host permission) | Asked only if the user turns on the side panel: it follows the tab shown, so it needs that tab's address and to fill in there. Not requested otherwise. |

**Remote code**: No, the extension uses no remote code (everything is in the package).

**Data usage**: the extension doesn't collect or transmit user data: logins come from tpm2 on the
same computer and go only into the page the user chose, nothing leaves the computer. So none of
the data types is ticked. Certify all three: not sold to third parties, not used for purposes
unrelated to the single purpose, not used for creditworthiness or lending.

**Privacy policy URL**: https://trezor-password-manager.com/privacy.html#browser-extension

## After it's published

The store gives the extension its ID and a public key (Developer Dashboard › Package › Public
key). Then:

- Build the web image with `--build-arg CHROME_STORE=<its store page>` (a CI/CD variable
  `CHROME_STORE` does it in GitLab CI): the downloads page links it.
- `tpm2 browser install --chrome-id <the ID>` sets up Chrome, Edge and Brave. (Once known, the ID
  can become tpm2's default, and the public key goes into the manifest as `key`, so a version
  loaded by hand has the same ID.)

## Edge Add-ons

Partner Center › Edge › New extension: the same zip, description, graphics, permissions and
privacy policy. Visibility: **Hidden** (unlisted). Free; its review takes up to a week. Link it with
`EDGE_STORE`.
