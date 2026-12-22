package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TerminalSize
import com.googlecode.lanterna.gui2.*
import com.googlecode.lanterna.gui2.table.TableModel
import com.googlecode.lanterna.input.KeyType
import tpm2.app.ComputerSettingsModel
import tpm2.app.FormKey
import tpm2.app.ListColumns
import tpm2.app.GeneratorSettingsModel
import tpm2.app.SettingsPage
import tpm2.app.SyncPlaces
import tpm2.app.SyncPlacesModel
import tpm2.app.VaultSettingsModel
import tpm2.sync.SyncTargets
import tpm2.vault.GeneratorSettings
import tpm2.vault.Settings
import tpm2.vault.SyncTarget

/*
 * The settings windows: each draws its model (see SettingsModels.kt in :app) and sends it what's
 * typed and pressed.
 */

/** A value that may be `null`, as a dialog's result (which must not be). */
internal class Optional<T>(val value: T?)

/** [keys] as a key bar's, each pressing [press]. */
internal fun <A> keysOf(keys: List<FormKey<A>>, press: (A) -> Unit): Array<Key> =
    keys.map { key -> Key(KeyType.entries[KeyType.F1.ordinal + key.fKey - 1], key.label) { press(key.action) }.apply { if (key.danger) danger() } }.toTypedArray()

/** A section's heading, with what it applies to (e.g. "this computer"). */
private fun scopeHeading(title: String, scope: String?) = Panel(LinearLayout(Direction.HORIZONTAL)).apply {
    addComponent(heading(title))
    if (scope != null) addComponent(hint("($scope)"))
}

/** A help window for a settings page: a heading and what each thing does. */
private fun settingsHelp(gui: WindowBasedTextGUI, page: SettingsPage, title: String, vararg rows: Pair<String, String>) {
    val body = Panel(LinearLayout(Direction.VERTICAL)).apply {
        addComponent(heading(title))
        addComponent(Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0)).apply {
            for ((name, what) in rows) {
                addComponent(Label(name).addStyle(SGR.BOLD))
                addComponent(Label(what))
            }
        })
    }
    TextDialog("Help: ${page.title}", body).showDialog(gui)
}

/** Vault › Vault settings (see [VaultSettingsModel]). */
internal class VaultSettingsDialog(private val model: VaultSettingsModel, paths: SettingsPaths?) :
    ResultDialog<Unit>(SettingsPage.VAULT.title) {
    override val confirmDiscard = true
    override val widthPercent = 70
    private val error = ErrorLabel()

    init {
        val s = model.state.value
        val page = Panel(LinearLayout(Direction.VERTICAL)).apply {
            if (s.open) {
                val label = field(s.label).apply { setTextChangeListener { _, _ -> model.setLabel(text); showError() } }
                val protect = CheckBox("").setChecked(s.protectNew).also { box -> box.addListener { model.setProtectNew(it) } }
                val sync = CheckBox("").setChecked(s.syncOn).also { box -> box.addListener { model.setSyncOn(it) } }
                addComponent(heading("Vault"))
                addComponent(Form().apply {
                    row("Name", Colors.title, label)
                    row("Protect new entries", null, protect)
                    row("Sync", null, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                        addComponent(sync)
                        addComponent(hint(if (!s.places) "no places yet: Tools › Sync places" else "to every place in Tools › Sync places"))
                    })
                    paths?.vaults?.let { row("Folder", null, PathField(it)) }
                    row("Trezors", null, trezors(s.trezors))
                }, FILL)
            } else {
                addComponent(hint("No vault open: Vault › Open or change vault (Alt+V, O) opens one."))
                paths?.vaults?.let { addComponent(Form().apply { row("Vaults", null, PathField(it)) }, FILL) }
            }
        }
        layout(Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(page, FILL_GROW)
            addComponent(error)
        }, *keysOf(model.keys, ::press))
    }

    private fun showError() {
        error.text = model.state.value.error.orEmpty()
    }

    /** The vault's Trezors, each with whether it's here: armed (unlocked), locked, or missing. */
    private fun trezors(rows: List<VaultSettingsModel.TrezorRow>): Component {
        if (rows.isEmpty()) return Label("-")
        return Panel(GridLayout(2).setHorizontalSpacing(2).setVerticalSpacing(0).setLeftMarginSize(0).setRightMarginSize(0)).apply {
            for (r in rows) {
                addComponent(Label(r.name))
                addComponent(when (r.state) {
                    VaultSettingsModel.TrezorState.MISSING -> Label(r.state.text).setForegroundColor(Colors.date)
                    VaultSettingsModel.TrezorState.UNREADABLE -> Label(r.state.text).setForegroundColor(Colors.unavailable)
                    VaultSettingsModel.TrezorState.LOCKED -> Label(r.state.text).setForegroundColor(Colors.date).addStyle(SGR.BOLD)
                    VaultSettingsModel.TrezorState.ARMED -> Label(r.state.text).setForegroundColor(Colors.available).addStyle(SGR.BOLD)
                })
            }
        }
    }

    private fun press(action: VaultSettingsModel.Action) {
        when (action) {
            VaultSettingsModel.Action.HELP -> settingsHelp(
                textGUI as WindowBasedTextGUI, SettingsPage.VAULT,
                "Vault: kept in the vault, the same on every computer",
                "Name" to "shown in the vault list and the title; not secret",
                "Protect new" to "on: new entries' secrets are sealed to their own key;\n" +
                    "revealing one asks the Trezor. Off: for passwords that\n" +
                    "matter less: shown without asking. Each entry can be\n" +
                    "changed in its form (Protect)",
                "Sync" to "this computer syncs it to every place in Tools ›\nSync places; " +
                    "off: it stays here only (kept on this computer)",
                "Folder" to "where the vault is on this computer",
                "Trezors" to "the ones that opened it; any with the same seed\nand passphrase does. Armed: connected and unlocked;\nlocked: connected, PIN not entered; missing: not\nconnected",
                "F5 Import" to "from Bitwarden, Firefox or Chrome into this vault;\nsaves the settings first",
                "F6 Change vault" to "another vault, folder or Trezor (also Vault ›\nOpen or change vault); saves the settings first",
            )
            VaultSettingsModel.Action.SAVE -> model.save()
            VaultSettingsModel.Action.IMPORT -> model.save(VaultSettingsModel.Next.IMPORT)
            VaultSettingsModel.Action.CHANGE_VAULT -> model.save(VaultSettingsModel.Next.CHANGE_VAULT)
            VaultSettingsModel.Action.CANCEL -> return cancel()
        }
        showError()
        if (model.state.value.done) finish(Unit)
    }
}

/** Tools › This computer (see [ComputerSettingsModel]); the check boxes lined up with the seconds field. */
internal class ComputerSettingsDialog(private val model: ComputerSettingsModel, paths: SettingsPaths?) :
    ResultDialog<Unit>(SettingsPage.COMPUTER.title) {
    override val confirmDiscard = true
    override val widthPercent = 70
    private val error = ErrorLabel()

    init {
        val s = model.state.value
        fun box(switch: ComputerSettingsModel.Switch) = CheckBox("").setChecked(s.on(switch)).also { b -> b.addListener { model.set(switch, it) } }
        val seconds = EditField(TerminalSize(4, 1), s.clipboardSeconds).apply {
            setValidationPattern(Regex("[0-9]{0,3}").toPattern())
            setTextChangeListener { _, _ -> model.setClipboardSeconds(text); error.text = "" }
        }
        val page = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(heading("This computer"))
            addComponent(Form().apply {
                row("Privacy mode", null, box(ComputerSettingsModel.Switch.PRIVACY))
                row("Ask for the passphrase", null, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(box(ComputerSettingsModel.Switch.ASK_PASSPHRASE))
                    addComponent(hint("off: the standard wallet, not asked"))
                })
                row("Show the time in the list", null, box(ComputerSettingsModel.Switch.SHOW_TIME))
                // As wide as the longest choice (in a panel: a form's row would stretch it).
                row("Date to show", null, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(ComboBox(model.dates.map(ListColumns::dateLabel)).apply {
                        selectedIndex = model.dates.indexOf(s.listDate)
                        addListener { index, _, _ -> model.setListDate(model.dates[index]) }
                    })
                })
                row("Show details under the list", null, box(ComputerSettingsModel.Switch.SHOW_DETAILS))
                row("Search whole words only", null, box(ComputerSettingsModel.Switch.SEARCH_WHOLE_WORDS))
                row("Search previous versions too", null, box(ComputerSettingsModel.Switch.SEARCH_HISTORY))
                row("Clear copied passwords after", null, Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(1)).apply {
                    addComponent(seconds)
                    addComponent(Label("s"))
                })
                row("Debug detail in the log", null, box(ComputerSettingsModel.Switch.DEBUG_LOG))
                row("Browser extensions", null, Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                    addComponent(box(ComputerSettingsModel.Switch.BROWSER))
                    addComponent(hint("may pair, then fill in logins (tpm2 browser install)"))
                })
            }, FILL)
            // The paired browsers, each with Remove (at once: it can't ask any more).
            if (model.browsers.value.isNotEmpty()) {
                addComponent(EmptySpace())
                val paired = Form()
                fun fill() {
                    paired.removeAllComponents()
                    for (b in model.browsers.value) {
                        paired.row(b.name, null, Panel(LinearLayout(Direction.HORIZONTAL).setSpacing(2)).apply {
                            addComponent(hint(model.pairedText(b)))
                            addComponent(KeyButton("Remove") { model.unpair(b.id); fill() })
                        })
                    }
                    if (model.browsers.value.isEmpty()) paired.note(hint("No browser paired."))
                }
                fill()
                addComponent(heading("Paired browsers"))
                addComponent(paired, FILL)
            }
            // The files, in a narrower label column: the paths get the room.
            if (paths != null) {
                addComponent(EmptySpace())
                addComponent(Form().apply {
                    row("Settings", null, PathField(paths.config))
                    row("Log", null, PathField(paths.log))
                }, FILL)
            }
        }
        layout(Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(page, FILL_GROW)
            addComponent(error)
        }, *keysOf(model.keys, ::press))
    }

    private fun press(action: ComputerSettingsModel.Action) {
        when (action) {
            ComputerSettingsModel.Action.HELP -> settingsHelp(
                textGUI as WindowBasedTextGUI, SettingsPage.COMPUTER,
                "This computer: these settings stay here",
                "Privacy mode" to "on: passwords masked, typed twice, shown on request\noff: typed once, shown when revealed",
                "Ask passphrase" to "opening a vault asks for the Trezor's passphrase;\noff: none is asked, the standard wallet (a vault of\na hidden wallet then doesn't open)",
                "Show the time" to "the list's date column to the minute",
                "Date to show" to "the list's date, and its order (newest first): when\nlast modified; last used (revealed, copied, filled\nin or changed: the ones used often come on top);\nor created",
                "Show details" to "the selected item under the list; off: the list\ntakes the room",
                "Whole words" to "git doesn't find github; off: parts of words match too",
                "Prev. versions" to "an item shows if an older version matches (title,\nusername, URLs, public note): a renamed login, an old address",
                "Clear copied" to "seconds a copied password stays in the clipboard\n(${Settings.MIN_CLIPBOARD_SECONDS}–${Settings.MAX_CLIPBOARD_SECONDS})",
                "Debug detail" to "more in the log, to find a problem; never secrets",
                "Browser ext." to "a browser extension may pair (you allow it here), then\nask for the logins of the page shown; a password goes\nonly to its own site, through the Trezor if protected.\nThe paired ones show when they were paired; Remove\nunpairs one at once",
                "Settings, Log" to "the files: select and Ctrl+C to copy a path",
            )
            ComputerSettingsModel.Action.SAVE -> model.save()
            ComputerSettingsModel.Action.CANCEL -> return cancel()
        }
        error.text = model.state.value.error.orEmpty()
        if (model.state.value.done) finish(Unit)
    }
}

/** Tools › Password generator (see [GeneratorSettingsModel]). */
internal class GeneratorSettingsDialog(private val model: GeneratorSettingsModel) : ResultDialog<Unit>(SettingsPage.GENERATOR.title) {
    override val confirmDiscard = true
    override val widthPercent = 70
    private val error = ErrorLabel()

    init {
        val s = model.state.value
        val length = EditField(TerminalSize(5, 1), s.length).apply {
            setValidationPattern(Regex("[0-9]{0,3}").toPattern())
            setTextChangeListener { _, _ -> model.setLength(text); error.text = "" }
        }
        fun kind(kind: GeneratorSettingsModel.Kind, text: String) =
            CheckBox(text).setChecked(kind in s.kinds).also { b -> b.addListener { model.set(kind, it); error.text = "" } }
        val page = Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(scopeHeading("Password generator", "this computer"))
            addComponent(Panel(LinearLayout(Direction.HORIZONTAL)).apply {
                addComponent(Label("Length"))
                addComponent(length)
                addComponent(hint("${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH}"))
            })
            addComponent(kind(GeneratorSettingsModel.Kind.LOWERCASE, "Lowercase letters  a-z"))
            addComponent(kind(GeneratorSettingsModel.Kind.UPPERCASE, "Uppercase letters  A-Z"))
            addComponent(kind(GeneratorSettingsModel.Kind.DIGITS, "Digits             0-9"))
            addComponent(kind(GeneratorSettingsModel.Kind.SYMBOLS, "Symbols            ${GeneratorSettings.SYMBOLS}"))
            addComponent(kind(GeneratorSettingsModel.Kind.AVOID_AMBIGUOUS, "Avoid look-alikes  ${GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}"))
        }
        layout(Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(page, FILL_GROW)
            addComponent(error)
        }, *keysOf(model.keys, ::press))
    }

    private fun press(action: GeneratorSettingsModel.Action) {
        when (action) {
            GeneratorSettingsModel.Action.HELP -> settingsHelp(
                textGUI as WindowBasedTextGUI, SettingsPage.GENERATOR,
                "Password generator: F3 in the entry dialog",
                "Length" to "${GeneratorSettings.MIN_LENGTH}–${GeneratorSettings.MAX_LENGTH} characters",
                "Kinds" to "at least one of each kind chosen is used",
                "Look-alikes" to "leaves out ${GeneratorSettings.AMBIGUOUS.toList().joinToString(" ")}",
            )
            GeneratorSettingsModel.Action.SAVE -> model.save()
            GeneratorSettingsModel.Action.CANCEL -> return cancel()
        }
        error.text = model.state.value.error.orEmpty()
        if (model.state.value.done) finish(Unit)
    }
}

/** The places as [SyncSetup] reaches them on the desktop (its steps replaceable, for the tests). */
internal fun SetupPlaces(setup: SyncSetup): SyncPlaces = tpm2.app.DesktopSyncPlaces(
    signedIn = setup::signedIn, googleClient = setup.hasGoogleClient, settleFn = setup.settle, adoptFn = setup.adopt, forgetFn = setup.forget,
)

/**
 * Tools › Sync places (see [SyncPlacesModel]): the places and their state. Signing in to Google (in
 * the browser, [SignInDialog]), choosing a folder and browsing a place go through [setup]; a vault
 * chosen while browsing is [open], to open once the settings are saved.
 */
internal class SyncPlacesDialog(private val model: SyncPlacesModel, private val setup: SyncSetup) :
    ResultDialog<Unit>(SettingsPage.SYNC.title) {
    override val confirmDiscard = true
    override val widthPercent = 70

    /** A vault chosen while browsing a place: it opens next. */
    var open: VaultChoice.Open? = null
        private set

    private var width = 0
    private val table = object : ClickableTable("Place", "Status", onMove = { moved() }) {
        // The columns fit the width the dialog gives (known once drawn).
        override fun onBeforeDrawing() {
            super.onBeforeDrawing()
            if (size.columns > 0 && size.columns != width) draw()
        }
    }.apply {
        setVisibleRows(ROWS)
        preferredSize = TerminalSize(60, ROWS + 1)
    }
    private val hintLabel = hint("")
    private val error = ErrorLabel()

    init {
        table.setSelectAction { press(SyncPlacesModel.Action.BROWSE) }
        layout(Panel(LinearLayout(Direction.VERTICAL)).apply {
            addComponent(scopeHeading("Where vaults are synced", "this computer"))
            addComponent(table, FILL)
            addComponent(hintLabel)
            addComponent(error)
        })
        draw()
    }

    private fun moved() {
        if (table.selectedRow != model.state.value.selected) {
            model.select(table.selectedRow)
            setKeys(*keysOf(model.keys, ::press))
            error.text = ""
        }
    }

    /** Fills the table: the places and their state; the keys for the one highlighted. */
    private fun draw() {
        val s = model.state.value
        width = table.size.columns.takeIf { it > 0 } ?: table.preferredSize.columns
        // Every cell padded to its column's width; room for the gap and a scroll bar.
        val rest = (width - 2).coerceAtLeast(30)
        val placeWidth = rest * 65 / 100
        val widths = listOf(placeWidth, rest - placeWidth)
        fun fit(text: String, w: Int) = if (text.length <= w) text.padEnd(w) else text.take(w - 1) + "…"
        val rows = TableModel<String>(fit("Place", widths[0]), fit("Status", widths[1]))
        for (r in s.rows) rows.addRow(fit(r.place.title, widths[0]), fit(r.status.text, widths[1]))
        if (s.rows.isEmpty()) rows.addRow(fit("Nothing yet: F5 adds Google Drive, F6 a folder.", widths[0]), fit("", widths[1]))
        table.tableModel = rows
        table.selectedRow = s.selected
        hintLabel.text = model.hint
        error.text = s.error.orEmpty()
        setKeys(*keysOf(model.keys, ::press))
    }

    override fun otherChanges(): Boolean = model.changed

    override fun close() {
        model.cancel() // without saving: what was signed in to here is signed out of
        super.close()
    }

    private fun gui() = textGUI as WindowBasedTextGUI

    private fun press(action: SyncPlacesModel.Action) {
        when (action) {
            SyncPlacesModel.Action.HELP -> settingsHelp(
                gui(), SettingsPage.SYNC,
                "Sync: where vaults are copied",
                "Places" to "every vault whose sync is on (Vault › Vault settings)\ngoes to every place, right after a change is saved and every minute;\ncopies merge without conflicts",
                "F3 Browse" to "the vaults in a place: check out, open, remove",
                "F5, F6" to "add a Google Drive account, or a folder another app\nsyncs (Dropbox, Proton Drive, a USB stick)",
                "F7 Sign in" to "sign in to Google again (the same account)",
                "F8 Remove" to "stop syncing there; what's there is kept",
            )
            SyncPlacesModel.Action.SAVE -> model.save()
            SyncPlacesModel.Action.BROWSE -> {
                val browse = setup.browse ?: return
                val place = model.browsable() ?: return draw()
                open = browse(gui(), place) ?: return
                model.save()
            }
            SyncPlacesModel.Action.ADD_GOOGLE -> {
                val fresh = model.newGoogle() ?: return draw()
                val auth = try {
                    setup.auth(fresh)
                } catch (e: Exception) {
                    return showError(gui(), e)
                }
                val account = SignInDialog(auth, setup.openBrowser) { Optional(setup.account(auth)) }.showDialog(gui()) ?: return
                model.googleSignedIn(fresh, account.value)
                table.takeFocus()
            }
            SyncPlacesModel.Action.ADD_FOLDER -> {
                val dir = setup.chooseFolder(gui())?.toAbsolutePath()?.normalize()?.toString() ?: return
                model.addFolder(dir)
                table.takeFocus()
            }
            SyncPlacesModel.Action.SIGN_IN -> {
                val (place, scratch) = model.signInAgain() ?: return draw()
                val auth = try {
                    setup.auth(scratch)
                } catch (e: Exception) {
                    return showError(gui(), e)
                }
                val account = SignInDialog(auth, setup.openBrowser, after = { Optional(setup.account(auth)) }, loginHint = place.account).showDialog(gui())
                model.signedInAgain(place, scratch, account != null, account?.value)
            }
            SyncPlacesModel.Action.REMOVE -> {
                val place = model.state.value.place ?: return
                if (!confirm(gui(), "Remove", "Stop syncing with ${place.title}?\nWhat's there is kept.")) return
                model.remove()
            }
            SyncPlacesModel.Action.CANCEL -> return cancel()
        }
        if (model.state.value.done) return finish(Unit)
        draw()
    }

    private companion object {
        const val ROWS = 6
    }
}
