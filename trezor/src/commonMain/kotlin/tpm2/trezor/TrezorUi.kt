package tpm2.trezor

import com.satoshilabs.trezor.lib.protobuf.ButtonRequest
import com.satoshilabs.trezor.lib.protobuf.PinMatrixRequest

/**
 * Interaction the device asks the host for during a call.
 * Implementations may throw [TrezorCancelledException] to cancel the call.
 */
interface TrezorUi {
    /** The device waits for the user to confirm something on its screen. */
    fun onButtonRequest(code: ButtonRequest.ButtonRequestType?)

    /**
     * PIN entry on a Trezor One: the device shows a scrambled 3×3 matrix and the user enters the
     * positions of their digits, numbered like a numeric keypad (7 8 9 / 4 5 6 / 1 2 3).
     */
    fun requestPin(type: PinMatrixRequest.PinMatrixRequestType?): String

    /** Returns the passphrase, or `null` to enter it on the device (if the device supports that). */
    fun requestPassphrase(): String?
}
