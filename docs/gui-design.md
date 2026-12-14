# One core, several front ends (design)

Goal: the full-screen terminal interface (TUI) today, a desktop GUI next, maybe Android or iOS
later; all working alike, a feature written once. The app's logic moves out of the Lanterna classes
into a core without any UI first, with the TUI as its first user: every step leaves the TUI working
on the core and the tests green, so nothing is built that isn't used. Then a GUI is mostly drawing.

## Modules

```
:trezor   the device protocol (Kotlin Multiplatform); the transport per platform: USB on the desktop,
          later Android's USB or Bluetooth
:vault    the format, crypto, merging, sync (Kotlin Multiplatform)
:app      the app's logic without any UI (commonMain only: no Lanterna, no Compose, no java.*)
:cli      the commands and the TUI (Lanterna): draws :app's state, sends it actions
:gui      Compose Multiplatform: draws the same state (desktop first; Android, iOS later)
```

## Inside `:app`

- **State**: immutable data in `StateFlow`s: the open vault, the list as shown (search, type filter,
  selection), sync status, what's busy and how far, messages, the dialog open. Front ends draw it
  and never keep a copy of their own.
- **Actions**: functions the front ends call: `search(text)`, `select(id)`, `reveal(id)`,
  `save(form)`… Long ones are `suspend` (kotlinx.coroutines): unlocking, revealing, syncing.
- **Commands** (done): every action in the menus, the F-key bar and the shortcuts, once:
  `tpm2.app.Commands`. A front end runs them with an exhaustive `when (id)`, so a new command doesn't
  compile until each front end does it.
- **Dialogs as models**: a sealed `Dialog` (Entry, Card, Seed, File, Reveal, each settings window,
  VaultChoice, SyncBrowse, Pin, Passphrase…), each with its fields, validation, error texts and what
  saving does. A front end draws them with an exhaustive `when (dialog)`: a new dialog doesn't
  compile until each front end draws it. This is what keeps them alike.
- **Ports**: what the platform does, as interfaces the front end provides: the Trezor's prompts (PIN,
  passphrase, "confirm on the device"), the clipboard, choosing a file or folder, opening a web page,
  timers. The desktop's implementations serve the TUI and the GUI alike.

Rules, so nothing needs redoing later:
- Front ends decide nothing: what's enabled, valid or said comes from the core (as with commands).
- `:app` stays in commonMain: files and time through ports or `expect`/`actual`.
- Nothing assumes USB: a phone, or a Trezor over Bluetooth, is a different transport.
- No Android or desktop framework in the core: plain classes with `StateFlow`, not Android
  ViewModels.

## Order

Each step a commit; the TUI keeps working on the core and the tests stay green.

1. **The list**: kotlinx.coroutines; the core's session holds the open vault and the list as shown
   (entries and files, newest first; search, type filter, counts, the selection) as a `StateFlow`.
   The TUI's list draws it.
2. **Ports**: the Trezor's prompts, the clipboard, choosing files, messages; the TUI provides them.
3. **Flows into the core**: opening and locking, reveal, copy, delete, saving, attaching, importing
   and exporting, sync.
4. **Dialog models**, one a step: the entry form first (the biggest), then card, seed, file, reveal,
   the settings windows, choosing a vault, browsing a sync place.
5. Most of `TuiTest` becomes fast tests of the core; a few screen tests stay.

Then `:gui` (Compose for desktop, `tpm2 gui`), drawing the core's state and dialogs.

## Progress

- **Commands** (done): `tpm2.app.Commands` holds each command's ID, menu and group, label,
  shortcuts, F-key bar label, when it's enabled or ticked, and why it's refused. The TUI builds its
  menu bar (Vault, New, Item, View, Tools, Help), the F-key bar and its
  shortcuts from it; the GUI will with Compose's `MenuBar`.
- **Step 1, the list** (done): `tpm2.app.AppSession` holds the open vault and `list:
  StateFlow<ListState>`: the items shown (entries and files, newest first), the search and why it
  can't be read, the type shown, the counts, the selection, and what to say when nothing is
  selected; the rules are `ItemList`'s, tested without any UI. The TUI's table draws it and tells
  it when the selection moves.
- **Step 2, ports** (done): `tpm2.app` `Ports.kt`: `DevicePrompts` (PIN, passphrase), `Progress`,
  `Clipboard`, `FilePicker`, `Notices`, and `SessionDevice`. The desktop's implementations are in
  `:app`'s jvmMain, for the TUI and the GUI alike: `UsbDevice` (the Trezor over USB: connecting,
  reconnecting, choosing among several, waiting for one) and `SystemClipboard`. The TUI provides
  the rest (`TuiPorts.kt`: its PIN and passphrase dialogs, the busy window, the file selectors, the
  fading messages) and chooses files and shows messages through them.
- **Step 3, flows** (done): `AppSession`'s actions, each logging, refreshing the list and
  reporting what fails itself (`Notices.problem`; a cancel isn't reported). Long ones are `suspend`
  and run their blocking work through the `Tasks` port (the TUI's busy window; a GUI's background
  coroutine). Items: `copySecret`, `reveal`, `delete`, `add` (`NewItem`), `edit` (`ItemChanges`),
  `openLogin`. Vaults: `unlock` (which Trezor; "try again?"), `create`, `lock`, `syncNow`,
  `restartSync`; after each sync it takes in what came, squashes now and then and keeps the status
  in `opened: StateFlow<VaultState>`. Files: `addFile`, `exportFile`, `reimportFile`,
  `restoreFile`, `editFile`, `fileStatus`, with the progress of encrypting. Importing:
  `previewImport`, `applyImport`. New ports: `VaultSource`/`VaultMaker`/`VaultSyncer` (on the
  desktop `FolderVault`, `FolderSync` over `SyncService`), `ItemFiles` (`FolderFiles`),
  `LocalFiles`, `Questions`, `UiThread`; `CancelledException`. Tested in `:app` with a vault in a
  folder, a fake Trezor and fake ports.
  Still in the TUI, to move with their dialogs (step 4): browsing a sync place and checking a vault
  out, saving the settings, and this computer's settings file (`Workspace`).
- **Step 4, dialogs as models** (done). The template, from the first one,
  `EntryFormModel` (a password's form): the model holds the form's whole state as one immutable
  `State` in a `StateFlow` (the values, the rows open, masking, hints, the error, its keys as
  `FormKey`s: F-key, label, danger) and takes what's typed (`set(field, text)`) and pressed
  (`open`, `generate`, `reveal`, `toggleMask`, `copyCode`, `attach`, `save`, `delete`); long ones
  are `suspend` and go through the session; `start()` gets it ready, `close()` wipes what it
  revealed, `State.done` says the front end may close it. The TUI's `EntryDialog` only draws the
  state (its layout, colours, the live 2FA code) and asks what only a front end can: confirming a
  delete, choosing a file. Tested in `EntryFormModelTest` without any UI.
  Done: the password's form; the card's and the seed's (`CardFormModel`, `SeedFormModel`, a
  sealed `ItemFormModel`: the checks as typed, the brand, "expired", whether the words check out,
  what's saved). Typing aids stay the front end's: grouping the number as it's typed, completing
  seed words (with `:vault`'s word lists). The file's window (`FileFormModel`: how the file
  where it came from compares, the keys that follow from it, the item it belongs to). The reveal
  window (`RevealModel`; `ItemText` moved to the core). The settings windows
  (`VaultSettingsModel`, `ComputerSettingsModel`, `GeneratorSettingsModel`, `SyncPlacesModel`;
  ports `ComputerConfig`, `SyncPlaces`). Choosing a vault (`VaultChoiceModel`, port
  `VaultLocations`: `FolderLocations` on the desktop), browsing a sync place (`BrowseModel`), the
  new-vault form (`NewVaultModel`).
  Left to each front end, by design: the Trezor's PIN and passphrase prompts (the
  `DevicePrompts` port), yes/no questions (`Questions`), choosing files and folders
  (`FilePicker`), signing in to Google in the browser, the busy window (`Tasks`, `Progress`), help
  and About texts, and typing aids (grouping a card number, completing seed words).
- **Step 5, tests** (done): the rules are tested in `:app` without a screen (about 40 tests, under
  a second): the list, every dialog model, the session's flows (unlock, sync at unlock, copy,
  reveal, unprotected entries, files, import, the vault's settings). The screen tests
  (`TuiTest`, `SettingsDialogTest`, ~45 s) keep what only the TUI does: typing, focus, the arrow
  keys, the mouse, colors, layout at 80×24, and the TUI's own wiring (its config, its sync
  places). A screen test's wait that runs out fails (it used to pass by waiting 10 s).
- **GUI, step 1** (done): `:gui` (Compose Desktop 1.13, Material 3). `tpm2.gui.Gui` runs the
  session on one thread of its own (the app thread), so the core's blocking questions and Trezor
  prompts block it, not the window, which shows them (`Ask`) and answers. The window: the menu bar
  from the command table (with its accelerators; the list's own keys and F6 handled by the window),
  the search, the types (chips), the list (`ListColumns`), the details (`ItemDetails`: both moved
  from the TUI to the core), the messages, the F-key bar; the PIN matrix, the passphrase, yes/no,
  errors, the busy window. It opens the vault used last; copying works; the other commands say
  they're not in the GUI yet. Tests: headless (`runComposeUiTest`), with their own few fonts
  (`fonts.conf`: Skia otherwise loads every font on the system, minutes on some), and a picture of
  the window (`gui/build/screenshots/main.png`). On Linux the GUI gives fontconfig a cache of its
  own (`Fonts.kt`, ~/.cache/tpm2): Skia's bundled fontconfig hung on a user's own font cache
  (~/.cache/fontconfig, stale files), so the window never opened. The vault is opened once the
  window shows, so the Trezor never asks with no window to answer in.
- **GUI, step 2** (done): the vault window (`VaultChoiceModel`: the Trezors, the folder with the
  recent ones and another chosen, its vaults; it shows at the start, as the TUI's, the vault used
  last highlighted) and the reveal window (`RevealModel`: paging through versions, Show/Hide, the
  copy keys, the live 2FA code, Delete asking first, All versions). Dialogs take the keys
  themselves (focused at the start), with their own width. Get from sync, New vault, Edit and the
  file window still say they're not in the GUI yet.
- **GUI, step 3** (done): the forms, drawn from `EntryFormModel`, `CardFormModel` and
  `SeedFormModel`: new (F7: the type shown, or the New menu) and editing (F4, also from the reveal
  window, the secrets already revealed); the secrets' rows closed until Change or Add, Generate,
  Reveal, Show/Hide, the live 2FA code, attaching a file (a new password's on Save), Delete asking
  first, Cancel asking if something changed. As typing aids of its own (as the TUI has its own): the
  card's number grouped and the expiry's slash as they're typed, and a seed word's candidates under
  the words, Tab completing. F8 in the list deletes too. Each window is keyed by its model, so
  nothing of one carries over to the next.
- **GUI, step 4** (done): the file window (`FileFormModel`): title and note, where it came from,
  its checksum and how the file there compares, Belongs to (the item's reveal window over it, unless
  opened from there), export, re-import, restore, update, delete. New › File encrypts one; Enter on
  a file decrypts a copy to a place chosen; an attached file's button (in the password's form and
  reveal window) opens its window, which tells that window what changed. Editing a card or seed:
  its public fields without revealing (a core change, on `main`).
- **GUI, step 5** (done): the settings windows Vault settings (`VaultSettingsModel`; F6 Change
  vault), This computer (`ComputerSettingsModel`, applied once saved) and Password generator
  (`GeneratorSettingsModel`); Cancel asks if something changed.
- **GUI, step 6** (done): New vault (the vault window's F7; `NewVaultModel`: its name, the
  Trezor if several; Cancel goes back to the vault window) and importing from Bitwarden (Vault ›
  Import, or F5 in Vault settings: the plan shown first, F2 imports).
- **GUI, polish** (done): one menu look everywhere (the menu bar's, a row's right-click menu with
  the Item commands, also Shift+F10, and the text fields' Cut/Copy/Paste/Select all, with their
  keys); the window opens where it was, as big (`window.properties` next to the settings; a place
  no screen shows any more isn't used); the file choosers in FlatLaf, dark or light as the system
  is; the forms wide enough for all their keys in one line. F7 New is off the key bar (core: the
  bar is about the selected item; F7 and the New menu stay).
- **GUI, step 7** (done): Sync places (`SyncPlacesModel`): the places and how each is; F5 adds
  Google Drive (a sign-in window: the browser opens Google's page, the address shown and copied
  to open elsewhere, or the last page's address pasted back), F6 a folder, F7 signs in again, F8
  removes; saved, syncing restarts. The desktop's places (`DesktopSyncPlaces`) and opening the
  browser moved from the CLI to `:app` first (on `main`). Every command is in the GUI now.
- **GUI, step 8** (done): getting a vault from a sync place: the vault window's F5 (the place
  chosen, if several; none set up: Sync places offered), F3 Browse in Sync places, and a newly
  added place's vaults this computer lacks offered once it's saved. The browse window
  (`BrowseModel`): check out (a folder chosen; how far it is, Cancel), open, remove. The steps
  (`PlaceVaults`: listing, checking out, removing, a local copy) moved from the TUI to `:app` first
  (on `main`). The GUI now does all the TUI does.
- **Key bar, Help, "or"** (done): the key bar shows only what acts on the selected item (and F10
  Quit; F1 and F9 still work); Help sits beside the other menus; the GUI's search has "or": a
  second field whose matches are added (`ListState.orSearch`, `AppSession.searchOr`; core, on
  `main`), ✕ drops it.
- **Sorting** (done): a click on a column's heading sorts by it, another the other way round (▲ ▼
  on the heading); empty cells last. `ListSort` in the core (on `main`); the TUI too.
- **Secret note in privacy mode** (done): hidden as the password is, until Show: the reveal window
  says so (core, on `main`), the forms mask it (each character a dot, its lines kept); a second
  note isn't secret and stays shown.
- **Scroll bars** (done): the list has one at the right, and so do the dialogs that scroll (forms,
  reveal, browse), in the theme's colors.
- **Marking several items** (done): Ins (then the next row), Ctrl+click, Ctrl+A (all shown; again:
  none); marked rows tinted, ▶ before the title; with items marked the item menu and key bar offer
  only deleting them all at once. Marks live in the core (`ListState.marked`, on `main`), only on
  what's shown. Ins no longer opens the New menu.
- **The trash** (done): deleting moves an item to the trash (no question); View › Show trash
  lists it ("Trash ✕" before F6), F5 restores, F8 deletes for good (asking first), Item › Delete all
  in the trash. A trash mark on entries and files in the vault (it syncs; the latest move wins),
  never emptied on its own; a password's attached files stay. Vault, core and TUI on `main`.
- **Browser extensions** (done, the app's side): Tools › This computer › Browser extensions starts
  the socket (`BrowserSocket`, protocol in docs/browser-protocol.md); pairing asks; paired browsers
  listed there with Remove; `tpm2 browser-host` and `tpm2 browser install` in the CLI. The TUI
  serves it too. Next: the extension itself.
- **Copy username** (done): in the Item menu and a row's right-click menu, Ctrl+B (core command, on
  `main`; the TUI has it too).
- **Context menus** (done): a right-click on a row (or Shift+F10) shows the Item menu from the same
  table; text fields have Cut, Copy, Paste, Select all (TUI only: a GUI toolkit's fields have
  their own).

## Not chosen

- One declarative UI drawn twice (Mosaic for the terminal + Compose Desktop, or a widget language
  of our own): it means rewriting a working TUI; Mosaic lacks editable fields, dialogs and good
  mouse support; character cells and pixel layouts differ too much to share well.
- The TUI's character grid in a window (Lanterna's Swing terminal, which `javaw` already gets):
  never drifts, but isn't a GUI. Fine as the stopgap it is now.

## Both open at once (runtime)

- The vault format already allows it: records are written once and merge without conflicts.
- Missing: picking up the other process's changes quickly (today: the one-minute sync tick). A file
  watcher on `changes/` and `snapshots/` that merges new records as they appear.
- The real limit: only one process can hold the Trezor's USB connection. Either release it after
  each operation and reconnect when needed (latency; maybe a PIN or passphrase per process), or say
  "the Trezor is in use by another tpm2 window".

## Practical details

- Compose Desktop bundles Skia's native libraries per platform: one fat JAR for all platforms gets
  much bigger; or a JAR or `jpackage` installer per OS.
- Entry point `tpm2 gui`; started without a console (a desktop shortcut), the GUI instead of
  Lanterna's window. The browser extension's helper would start it too.
