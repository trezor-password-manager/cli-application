package tpm2.cli.tui

import com.googlecode.lanterna.TerminalPosition
import com.googlecode.lanterna.input.InputDecoder
import com.googlecode.lanterna.input.KeyDecodingProfile
import com.googlecode.lanterna.input.KeyType
import com.googlecode.lanterna.input.MouseAction
import com.googlecode.lanterna.input.MouseActionType
import com.googlecode.lanterna.input.DefaultKeyDecodingProfile
import java.io.StringReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class MouseTest {
    /** Decodes [input] the way Lanterna's Unix terminal does, with the SGR pattern added. */
    private fun decode(input: String) = InputDecoder(StringReader(input)).run {
        addProfile(DefaultKeyDecodingProfile())
        addProfile(KeyDecodingProfile { listOf(SgrMousePattern()) })
        generateSequence { getNextCharacter(false)?.takeIf { it.keyType != KeyType.EOF } }.toList()
    }

    @Test
    fun readsSgrClicksAnywhereInAWideTerminal() {
        val keys = decode("\u001b[<0;250;1M\u001b[<0;250;1m")
        val (down, up) = keys.map { assertIs<MouseAction>(it) }
        assertEquals(MouseActionType.CLICK_DOWN, down.actionType)
        assertEquals(TerminalPosition(249, 0), down.position, "column 250, past where the old encoding works")
        assertEquals(1, down.button)
        assertEquals(MouseActionType.CLICK_RELEASE, up.actionType)
    }

    @Test
    fun readsTheWheelAndOtherButtons() {
        val (up, down, right) = decode("\u001b[<64;10;5M\u001b[<65;10;5M\u001b[<2;3;4M").map { assertIs<MouseAction>(it) }
        assertEquals(MouseActionType.SCROLL_UP, up.actionType)
        assertEquals(MouseActionType.SCROLL_DOWN, down.actionType)
        assertEquals(MouseActionType.CLICK_DOWN, right.actionType)
        assertEquals(3, right.button)
    }

    @Test
    fun otherKeysStillWork() {
        val keys = decode("a\u001b[A\u001b[21~b")
        assertEquals(listOf(KeyType.Character, KeyType.ArrowUp, KeyType.F10, KeyType.Character), keys.map { it.keyType })
    }
}
