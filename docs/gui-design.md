# A desktop GUI next to the TUI (design, not started)

Goal: a desktop GUI (Linux, macOS, Windows) that looks and works much like the full-screen
terminal interface, and stays in step with it: a feature added once shows up in both.

## The obstacle today

The app's logic lives in the Lanterna classes: `TuiApp` (`cli/.../tui/Tui.kt`) and the dialogs in
`Dialogs.kt` are Lanterna windows, with validation, actions and the F-key bars written inside the
widgets. A GUI written next to them would copy all of it, and the two would drift apart.

## Approach: one core, two thin front ends

Pull a UI-free `app` module out from under the TUI:

- **State**: the open vault, the list, selection, search, sync status and the current dialog, as
  `StateFlow`s.
- **Commands**: every action defined once (ID, label, key, `enabled(state)`, suspend `run`). Both
  front ends build their menus, key bars and shortcuts from this table, so a new command appears in
  both.
- **Dialogs as models**: a sealed `DialogModel` (Entry, Reveal, Settings, VaultChoice, Pin,
  Passphrase…), each with its fields, validation and result. The front ends only draw them, each
  with an exhaustive `when (dialog)`: a new dialog in the core doesn't compile until both draw it.
  This is what enforces parity.
- **Trezor prompts**: an interface (`suspend fun pin(): String?`, `passphrase()`,
  `awaitConfirm(label)`); `TuiDevice` and `Worker` are close to it already.
- **Coroutines instead of the Lanterna GUI thread**: the TUI adapter collects the flows and posts to
  Lanterna's GUI thread; Compose uses them directly.

**GUI toolkit: Compose Multiplatform for desktop.** Kotlin, fits the multiplatform setup, and the
same core would serve an Android front end (on the roadmap). Styled after Midnight Commander (dark
panels, an F-key bar, the same shortcuts) it feels like the TUI's sibling.

**Not chosen:**
- One declarative UI drawn twice (Mosaic for the terminal + Compose Desktop, or a widget language
  of our own): it means rewriting a working TUI; Mosaic lacks editable fields, dialogs and good
  mouse support; character cells and pixel layouts differ too much to share well.
- The TUI's character grid in a window (Lanterna's Swing terminal, which `javaw` already gets):
  never drifts, but isn't a GUI. Fine as the stopgap it is now.

**Migration**, step by step while the TUI is still the only front end: the vault dialog, then the
list with reveal and copy, then the entry form, then settings and sync. The TUI keeps working and
the tests stay green after each step; most of `TuiTest` becomes plain tests of the core. Then the
GUI is written against a core that has stopped moving.

## Progress

- **Commands** (done): the `:app` module (no UI) holds the command table, `tpm2.app.Commands`:
  each command's ID, menu and group, label, shortcuts, F-key bar label, when it's enabled or ticked,
  and why it's refused. The TUI builds its menu bar (Vault, New, Item, View, Tools; Help on the right,
  as in KeePassXC), the F-key bar and its shortcuts from it, and runs commands with an exhaustive
  `when (id)`; the GUI does the same with Compose's `MenuBar`.
- **Context menus** (done): a right-click on a row (or Shift+F10) shows the Item menu from the same
  table; text fields have Cut, Copy, Paste, Select all (TUI only: a GUI toolkit's fields have
  their own).
- Next: dialog buttons; then the dialogs as models.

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
  Lanterna's window.
