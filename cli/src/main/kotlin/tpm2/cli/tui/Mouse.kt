package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.gui2.MultiWindowTextGUI
import com.googlecode.lanterna.gui2.Window
import com.googlecode.lanterna.input.CharacterPattern
import com.googlecode.lanterna.input.KeyDecodingProfile
import com.googlecode.lanterna.input.KeyStroke
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.screen.Screen
import com.googlecode.lanterna.terminal.Terminal
import com.googlecode.lanterna.terminal.ansi.StreamBasedTerminal

/*
 * Lanterna only reads the original (X10) mouse reports, which put each coordinate in one byte:
 * past column 95 they no longer fit an ASCII byte and clicks there come out garbled, so in a wide
 * terminal the right part of the screen didn't take clicks. Terminals also speak the SGR encoding
 * (mode 1006, `ESC [ < button ; column ; row M|m`), which has no limit; it's turned on here and
 * decoded by [SgrMousePattern].
 */

private const val SGR_MOUSE_ON = "\u001b[?1006h"
private const val SGR_MOUSE_OFF = "\u001b[?1006l"

/** Asks [terminal] for SGR mouse reports and teaches its input decoder to read them. */
internal fun enableSgrMouse(terminal: Terminal): Boolean {
    if (terminal !is StreamBasedTerminal) return false
    terminal.inputDecoder.addProfile(KeyDecodingProfile { listOf(SgrMousePattern()) })
    // Lanterna's Unix terminals write to System.out; there's no public way to send a raw sequence.
    print(SGR_MOUSE_ON)
    System.out.flush()
    return true
}

internal fun disableSgrMouse() {
    print(SGR_MOUSE_OFF)
    System.out.flush()
}

/** Decodes `ESC [ < button ; column ; row M` (pressed) or `… m` (released); coordinates start at 1. */
internal class SgrMousePattern : CharacterPattern {
    private var down = false

    override fun match(seq: List<Char>): CharacterPattern.Matching? {
        val prefix = "\u001b[<"
        for (i in prefix.indices) {
            if (i >= seq.size) return CharacterPattern.Matching.NOT_YET
            if (seq[i] != prefix[i]) return null
        }
        val last = seq.last()
        if (seq.size > prefix.length && (last == 'M' || last == 'm')) {
            val parts = seq.subList(prefix.length, seq.size - 1).joinToString("").split(';')
            if (parts.size != 3) return null
            val (code, column, row) = parts.map { it.toIntOrNull() ?: return null }
            val button = (code and 3) + 1
            val type = when {
                code and 64 != 0 -> if (code and 1 == 0) MouseActionType.SCROLL_UP else MouseActionType.SCROLL_DOWN
                code and 32 != 0 -> if (down) MouseActionType.DRAG else MouseActionType.MOVE
                last == 'M' -> MouseActionType.CLICK_DOWN.also { down = true }
                else -> MouseActionType.CLICK_RELEASE.also { down = false }
            }
            val reported = when (type) {
                MouseActionType.SCROLL_UP -> 4
                MouseActionType.SCROLL_DOWN -> 5
                MouseActionType.CLICK_RELEASE -> 0
                else -> button
            }
            return CharacterPattern.Matching(MouseAction(type, reported, TerminalPosition(column - 1, row - 1)))
        }
        // Still reading the numbers?
        val body = seq.subList(prefix.length, seq.size)
        return if (body.size <= 16 && body.all { it.isDigit() || it == ';' }) CharacterPattern.Matching.NOT_YET else null
    }
}

/**
 * A window GUI where a click goes to the topmost window under the mouse, and never to one below an
 * open modal dialog. (Lanterna activates, and raises, every window under the mouse from the bottom
 * up: the full-screen main window always, so a click on a dropdown's list where it hangs out of
 * its dialog raised the main window over the dialog, which then blocked everything unseen.)
 */
internal class TuiGui(screen: Screen, background: com.googlecode.lanterna.TextColor) : MultiWindowTextGUI(screen, background) {
    override fun ifMouseDownPossiblyChangeActiveWindow(keyStroke: KeyStroke) {
        if (keyStroke !is MouseAction || !keyStroke.isMouseDown) return
        val prior = activeWindow
        val stack = windows.toList() // bottom to top
        // Nothing below the topmost modal dialog takes a click; what's above it (its dropdown list) does.
        // A menu (MENU_POPUP) isn't such a floor: a click beside it closes it and goes where it lands.
        val floor = stack.indexOfLast { Window.Hint.MODAL in it.hints && Window.Hint.MENU_POPUP !in it.hints }.coerceAtLeast(0)
        val target = stack.withIndex().lastOrNull { (i, w) ->
            i >= floor && Window.Hint.NO_FOCUS !in w.hints && w.bounds.contains(keyStroke.position)
        }?.value
        if (target != null && target != prior) activeWindow = target
        // A dropdown's list (or a menu) closes on a click elsewhere.
        if (prior != null && Window.Hint.MENU_POPUP in prior.hints && target != prior) {
            prior.close()
            target?.let { activeWindow = it }
        }
    }

    override fun handleInput(keyStroke: KeyStroke): Boolean {
        val active = activeWindow
        // Swallow the click (and its release) outside a modal dialog, rather than give it to the dialog;
        // not beside a menu: that click closes it and goes on (see above).
        if (keyStroke is MouseAction && active != null && Window.Hint.MODAL in active.hints && Window.Hint.MENU_POPUP !in active.hints &&
            !active.bounds.contains(keyStroke.position) &&
            keyStroke.actionType in setOf(MouseActionType.CLICK_DOWN, MouseActionType.CLICK_RELEASE)
        ) return true
        return super.handleInput(keyStroke)
    }
}

private fun com.googlecode.lanterna.TerminalRectangle.contains(p: TerminalPosition) =
    p.column >= x && p.column < x + width && p.row >= y && p.row < y + height
