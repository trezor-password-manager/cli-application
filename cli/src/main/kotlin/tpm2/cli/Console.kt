package tpm2.cli

import tpm2.trezor.TrezorCancelledException

/** Terminal input; falls back to plain stdin when there is no console (e.g. under an IDE). */
object Console {
    private val console = System.console()

    fun readLine(prompt: String): String {
        print(prompt)
        System.out.flush()
        return (console?.readLine() ?: kotlin.io.readLine()) ?: throw TrezorCancelledException("Input closed")
    }

    fun readSecret(prompt: String): String {
        if (console == null) return readLine(prompt)
        val chars = console.readPassword(prompt) ?: throw TrezorCancelledException("Input closed")
        return String(chars).also { chars.fill(' ') }
    }

    fun confirm(prompt: String): Boolean = readLine("$prompt [y/N] ").trim().lowercase() in setOf("y", "yes")
}
