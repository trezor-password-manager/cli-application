package tpm2.cli.tui

import com.googlecode.lanterna.SGR
import com.googlecode.lanterna.TextColor
import com.googlecode.lanterna.gui2.EmptySpace
import com.googlecode.lanterna.gui2.GridLayout
import com.googlecode.lanterna.gui2.Label
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.KeyType

/** What an older version's secret says until it's revealed. */
internal const val HIDDEN = "hidden · F4 Reveal"

/** PgUp: -1 (an older version), PgDn: +1 (a newer one); 0 for other keys. */
internal fun pageStep(key: KeyStroke): Int = when (key.keyType) {
    KeyType.PageUp -> -1
    KeyType.PageDown -> 1
    else -> 0
}

/** An older version's secret as shown: hidden until revealed, masked (privacy mode) until shown. */
internal fun olderSecret(revealed: Boolean, masked: Boolean, value: String, keepLines: Boolean = false): String = when {
    !revealed -> HIDDEN
    value.isEmpty() -> ""
    !masked -> value
    keepLines -> value.lines().joinToString("\n") { "*".repeat(it.length) }
    else -> "*".repeat(12)
}

/** The version line atop a form: "Version 2 of 5 · … · read-only   PgUp/PgDn", bold while an older one is shown. */
internal class VersionLabel : Label("") {
    fun show(line: String, older: Boolean) {
        text = "$line   PgUp/PgDn"
        setForegroundColor(if (older) Colors.heading else Colors.hint)
        if (older) addStyle(SGR.BOLD) else removeStyle(SGR.BOLD)
    }
}

/** The version line across both columns, and a blank line under it. */
internal fun Form.versionRow(label: VersionLabel) {
    addComponent(label, GridLayout.createLayoutData(GridLayout.Alignment.BEGINNING, GridLayout.Alignment.CENTER, true, false, 2, 1))
    addComponent(EmptySpace(), GridLayout.createLayoutData(GridLayout.Alignment.BEGINNING, GridLayout.Alignment.CENTER, true, false, 2, 1))
}

/** A read-only row: [value] as text in the row's [color]; "none" (dimmed) when empty. */
internal fun Form.olderRow(name: String, color: TextColor, value: String, bold: Boolean = false) {
    val plain = value.isEmpty() || value == HIDDEN
    val label = if (plain) hint(value.ifEmpty { "none" }) else Label(value).setForegroundColor(color).also { if (bold) it.addStyle(SGR.BOLD) }
    row(name, color, label)
}
