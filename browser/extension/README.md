# tpm2 browser extension

Fills in logins from the running tpm2 (the GUI or the full-screen interface), as
KeePassXC-Browser does from KeePassXC. The protocol: `docs/browser-protocol.md`.

## Trying it

1. In tpm2: Tools › This computer › **Browser extensions** on (and a vault open).
2. Register the native host (once, from the JAR you keep): `tpm2 browser install`
   (Chrome, Chromium, Brave, Edge: after step 3, `tpm2 browser install --chrome-id <the ID>`).
   On Windows it registers them in the registry (your user's, no administrator needed); in the
   downloaded folder: `tpm2.cmd browser install`.
3. Install it from the web page (Extension; Firefox: signed, one click; Chrome, Edge: their stores, once
   it's published; see deploy/README.md), or load this folder:
   - **Firefox** (130 or newer): `about:debugging` › This Firefox › *Load Temporary Add-on…* ›
     `manifest.json`. It stays until Firefox restarts (for good: signed, or Firefox Developer
     Edition with `xpinstall.signatures.required` off).
   - **Chrome** (133 or newer), Chromium, Brave: `chrome://extensions` › Developer mode ›
     *Load unpacked* › this folder; note its ID for step 2.
4. Click the tpm2 button: *Pair with tpm2*, allow it in tpm2. On a login page the button lists
   the logins for the site, the one used last first; a click fills one in (a protected one asks
   the Trezor). A page asking only for the username (the password comes on the next page, as on
   Google) gets just the username, without the Trezor; click tpm2 again on the password page.
   The search field above the list searches the whole vault, as tpm2's search does (`github`,
   `user:pavel`, `url:google`); Enter fills the first. A login for another site is filled in only
   after tpm2 asks you to add this site to its URLs.
   Each login also has *User* and *Pass*: tpm2 copies the username or password to the clipboard
   itself (the password never comes to the browser, and tpm2 clears it after a while). The popup
   stays open after filling or copying (the browser closes it on a click elsewhere).
5. To keep it open: tick *Open in the sidebar* at the bottom. The button then opens tpm2 in the
   browser's sidebar (Firefox) or side panel (Chrome), which follows the tab you look at. For that
   it asks once to see the tabs' addresses and fill in on any site (*Allow* in the sidebar);
   untick it to go back to the popup.

## What it may do

`nativeMessaging` (to reach tpm2), `activeTab` and `scripting` (the tab you clicked it on, only
then), `storage` (its pairing, and whether to open in the sidebar), `sidePanel` (Chrome's side
panel). Only for the sidebar, and only once you allow them: `tabs` and every site (to follow the
tab you look at and fill in there). It fills only the tab's top page, and only if
it's still on the site tpm2 gave the login for. It never stores a password.
