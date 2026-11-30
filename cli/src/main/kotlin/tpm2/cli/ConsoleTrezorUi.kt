package tpm2.cli

import com.satoshilabs.trezor.lib.protobuf.ButtonRequest
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest
import tpm2.trezor.TrezorCancelledException
import tpm2.trezor.TrezorUi

class ConsoleTrezorUi : TrezorUi {
    private var announcedButton = false

    override fun onButtonRequest(code: ButtonRequest.ButtonRequestType?) {
        if (!announcedButton) println("Confirm on your Trezor…")
        announcedButton = true
    }

    override fun requestPin(type: PinMatrixRequest.PinMatrixRequestType?): String {
        val what = when (type) {
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewFirst -> "new PIN"
            PinMatrixRequest.PinMatrixRequestType.PinMatrixRequestType_NewSecond -> "new PIN again"
            else -> "PIN"
        }
        println(
            """
            |Enter your $what using the layout shown on the Trezor.
            |Type the position of each digit on this grid (or the letters on the right):
            |   7 8 9      e r t
            |   4 5 6      d f g
            |   1 2 3      c v b
            """.trimMargin()
        )
        var pin = Console.readSecret("PIN: ").trim()
        if (pin.isNotEmpty() && pin.all { it in LETTERS }) pin = pin.map { DIGITS[LETTERS.indexOf(it)] }.joinToString("")
        if (pin.isEmpty() || pin.any { it !in DIGITS }) throw TrezorCancelledException("Invalid PIN input")
        return pin
    }

    override fun requestPassphrase(): String? {
        val input = Console.readSecret("Passphrase (empty for none, '!' to enter it on the Trezor): ")
        return if (input == "!") null else input
    }

    private companion object {
        const val LETTERS = "cvbdfgert"
        const val DIGITS = "123456789"
    }
}
