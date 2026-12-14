package tpm2.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.option
import tpm2.app.BrowserSocket

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** The native messaging host's name, in the browsers' manifests (and the extension's connectNative). */
internal const val BROWSER_HOST_NAME = "tpm2"

/** The Firefox extension's ID (its manifest's browser_specific_settings.gecko.id). */
internal const val FIREFOX_EXTENSION_ID = "browser@tpm2"

internal class BrowserCommand : CliktCommand("browser") {
    override fun help(context: Context) = "The browser extension: install the native host for the browsers (tpm2 browser install)."
    override fun run() {}
}

/**
 * The native messaging host: the browser starts it for the extension and talks to it over stdin
 * and stdout (each message its length first, 4 bytes in this computer's byte order, then JSON).
 * It passes every message on to the running tpm2 over its socket, and the answer back, as they
 * are: the encryption is between the extension and tpm2 (see docs/browser-protocol.md). Nothing
 * else may go to stdout.
 */
internal class BrowserHostCommand : CliktCommand("browser-host") {
    /** What the browser passes (Firefox: the manifest and the extension's ID; Chrome: its origin): not used. */
    private val browserArgs by argument().multiple()

    override fun help(context: Context) = "The native messaging host for the browser extension (the browser starts it)."
    override val hiddenFromHelp = true

    override fun run() {
        appLog.info { "browser host started for ${browserArgs.lastOrNull { it.startsWith("chrome-extension://") || "@" in it } ?: "a browser"}" }
        relay(System.`in`.buffered(), System.out, BrowserSocket.defaultPath())
        appLog.info { "browser host ended" }
    }

    companion object {
        /**
         * Passes each message from [input] (the browser) to tpm2 on [socket], and its answer to
         * [output], until the browser closes it. Nobody listening: one message says so.
         */
        fun relay(input: InputStream, output: OutputStream, socket: Path) {
            val channel = try {
                SocketChannel.open(UnixDomainSocketAddress.of(socket))
            } catch (e: Exception) {
                appLog.info { "browser host: tpm2 isn't listening on $socket" }
                writeMessage(output, """{"ok":false,"code":"not-running","error":"Start tpm2 and turn on Tools › This computer › Browser extensions"}""")
                return
            }
            channel.use {
                while (true) {
                    val message = try {
                        readMessage(input)
                    } catch (e: EOFException) {
                        break // the browser closed it
                    }
                    BrowserSocket.writeFrame(channel, message)
                    val answer = BrowserSocket.readFrame(channel) ?: break
                    writeMessage(output, answer)
                }
            }
        }

        /** Native messaging: the length in this computer's byte order (little-endian on x86 and ARM). */
        private val ORDER = ByteOrder.nativeOrder()

        fun readMessage(input: InputStream): String {
            val header = ByteArray(4)
            DataInputStream(input).readFully(header)
            val length = ByteBuffer.wrap(header).order(ORDER).int
            if (length < 0 || length > tpm2.app.BrowserProtocol.MAX_MESSAGE) throw EOFException("A message of $length bytes")
            val body = ByteArray(length)
            DataInputStream(input).readFully(body)
            return String(body, Charsets.UTF_8)
        }

        fun writeMessage(output: OutputStream, message: String) {
            val body = message.toByteArray(Charsets.UTF_8)
            output.write(ByteBuffer.allocate(4).order(ORDER).putInt(body.size).array())
            output.write(body)
            output.flush()
        }
    }
}

/**
 * Registers the native host with the browsers on this computer: a launcher script (the browsers
 * start a program without arguments of our choosing), and each browser's manifest naming it and
 * the extension allowed to use it. Linux and macOS; Windows keeps them in the registry (later).
 */
internal class BrowserInstallCommand : CliktCommand("install") {
    private val chromeId by option("--chrome-id", help = "The Chrome extension's ID (chrome://extensions shows it); without it, only Firefox")

    override fun help(context: Context) = "Lets the browsers' tpm2 extension reach tpm2: writes the native host's manifests."

    override fun run() {
        val written = install(Path.of(System.getProperty("user.home")), chromeId, launcherCommand())
        for (path in written) echo("Wrote $path")
        echo("Then turn on Tools › This computer › Browser extensions in tpm2, and pair the extension.")
    }

    companion object {
        /** How this tpm2 runs: this Java with this JAR (or the classes, from the sources). */
        fun launcherCommand(): List<String> {
            val java = ProcessHandle.current().info().command().orElse("java")
            val jar = Path.of(BrowserInstallCommand::class.java.protectionDomain.codeSource.location.toURI()).toAbsolutePath()
            return if (jar.toString().endsWith(".jar")) listOf(java, "--enable-native-access=ALL-UNNAMED", "-jar", jar.toString())
            else listOf(java, "-cp", System.getProperty("java.class.path"), "tpm2.cli.MainKt")
        }

        /** Writes the launcher and the manifests under [home]; what was written. */
        fun install(home: Path, chromeId: String?, command: List<String>): List<Path> {
            val mac = System.getProperty("os.name").lowercase().contains("mac")
            val written = mutableListOf<Path>()
            val launcher = (if (mac) home.resolve("Library/Application Support/tpm2") else home.resolve(".local/share/tpm2")).resolve("tpm2-browser-host")
            Files.createDirectories(launcher.parent)
            val quoted = command.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
            Files.writeString(launcher, "#!/bin/sh\n# Started by the browser for the tpm2 extension (tpm2 browser install wrote it).\nexec $quoted browser-host \"$@\"\n")
            Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"))
            written.add(launcher)
            fun manifest(dir: Path, allowed: String) {
                Files.createDirectories(dir)
                val file = dir.resolve("$BROWSER_HOST_NAME.json")
                Files.writeString(file, """
                    {
                      "name": "$BROWSER_HOST_NAME",
                      "description": "tpm2: Trezor Password Manager",
                      "path": "${launcher.toString().replace("\\", "\\\\").replace("\"", "\\\"")}",
                      "type": "stdio",
                      $allowed
                    }
                """.trimIndent() + "\n")
                written.add(file)
            }
            val firefox = if (mac) home.resolve("Library/Application Support/Mozilla/NativeMessagingHosts") else home.resolve(".mozilla/native-messaging-hosts")
            manifest(firefox, "\"allowed_extensions\": [\"$FIREFOX_EXTENSION_ID\"]")
            if (chromeId != null) {
                val chromes = if (mac) listOf("Google/Chrome", "Chromium", "BraveSoftware/Brave-Browser").map { home.resolve("Library/Application Support/$it/NativeMessagingHosts") }
                else listOf("google-chrome", "chromium", "BraveSoftware/Brave-Browser").map { home.resolve(".config/$it/NativeMessagingHosts") }
                for (dir in chromes) manifest(dir, "\"allowed_origins\": [\"chrome-extension://$chromeId/\"]")
            }
            return written
        }
    }
}
