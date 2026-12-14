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
    // Chrome on Windows adds --parent-window=<n>: taken as an argument, not refused as an option.
    override val treatUnknownOptionsAsArgs = true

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
 * Registers the native host with the browsers on this computer: a launcher (the browsers start a
 * program without arguments of our choosing), and each browser's manifest naming it and the
 * extension allowed to use it. Linux and macOS find the manifests in their folders; Windows, in
 * the registry (HKCU, the user's own: no administrator needed).
 */
internal class BrowserInstallCommand : CliktCommand("install") {
    private val chromeId by option("--chrome-id", help = "The Chrome extension's ID (chrome://extensions shows it); without it, only Firefox")

    override fun help(context: Context) = "Lets the browsers' tpm2 extension reach tpm2: writes the native host's manifests."

    override fun run() {
        val written = install(Path.of(System.getProperty("user.home")), chromeId, launcherCommand(), Os.current(), ::setRegistry)
        for (what in written) echo("Wrote $what")
        echo("Then turn on Tools › This computer › Browser extensions in tpm2, and pair the extension.")
    }

    enum class Os {
        LINUX, MAC, WINDOWS;

        companion object {
            fun current(): Os = System.getProperty("os.name").lowercase().let {
                when {
                    it.startsWith("windows") -> WINDOWS
                    "mac" in it -> MAC
                    else -> LINUX
                }
            }
        }
    }

    companion object {
        /** The registry keys (under HKCU) where Windows browsers look for a native host's manifest. */
        private val WINDOWS_FIREFOX_KEYS = listOf("""Software\Mozilla\NativeMessagingHosts""")
        private val WINDOWS_CHROME_KEYS = listOf(
            """Software\Google\Chrome\NativeMessagingHosts""",
            """Software\Chromium\NativeMessagingHosts""",
            """Software\BraveSoftware\Brave-Browser\NativeMessagingHosts""",
            """Software\Microsoft\Edge\NativeMessagingHosts""",
        )

        /** How this tpm2 runs: this Java with this JAR (or the classes, from the sources). */
        fun launcherCommand(): List<String> {
            val java = ProcessHandle.current().info().command().orElse("java")
            val jar = Path.of(BrowserInstallCommand::class.java.protectionDomain.codeSource.location.toURI()).toAbsolutePath()
            return if (jar.toString().endsWith(".jar")) listOf(java, "--enable-native-access=ALL-UNNAMED", "-jar", jar.toString())
            else listOf(java, "-cp", System.getProperty("java.class.path"), "tpm2.cli.MainKt")
        }

        /** Sets the default value of HKCU\[key] to [value] (Windows: `reg add`). */
        fun setRegistry(key: String, value: String) {
            val reg = ProcessBuilder("reg", "add", "HKCU\\$key", "/ve", "/t", "REG_SZ", "/d", value, "/f")
                .redirectErrorStream(true).start()
            val said = reg.inputStream.bufferedReader().readText()
            check(reg.waitFor() == 0) { "Couldn't write HKCU\\$key: ${said.trim()}" }
        }

        /**
         * Writes the launcher and the manifests under [home] (on Windows, [registry] gets each
         * browser's key and the manifest it points to); what was written.
         */
        fun install(home: Path, chromeId: String?, command: List<String>, os: Os = Os.current(), registry: (key: String, value: String) -> Unit = ::setRegistry): List<String> {
            val written = mutableListOf<String>()
            val folder = when (os) {
                Os.WINDOWS -> home.resolve("AppData/Local/tpm2/browser")
                Os.MAC -> home.resolve("Library/Application Support/tpm2")
                Os.LINUX -> home.resolve(".local/share/tpm2")
            }
            Files.createDirectories(folder)
            val launcher = if (os == Os.WINDOWS) {
                // A batch file: @ keeps cmd from echoing (only the messages may go to stdout); %% for a %.
                val quoted = command.joinToString(" ") { "\"" + it.replace("%", "%%") + "\"" }
                folder.resolve("tpm2-browser-host.cmd").also {
                    Files.writeString(it, "@REM Started by the browser for the tpm2 extension (tpm2 browser install wrote it).\r\n@$quoted browser-host %*\r\n")
                }
            } else {
                val quoted = command.joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
                folder.resolve("tpm2-browser-host").also {
                    Files.writeString(it, "#!/bin/sh\n# Started by the browser for the tpm2 extension (tpm2 browser install wrote it).\nexec $quoted browser-host \"$@\"\n")
                    Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
                }
            }
            written.add(launcher.toString())
            fun manifest(file: Path, allowed: String): Path {
                Files.createDirectories(file.parent)
                Files.writeString(file, """
                    {
                      "name": "$BROWSER_HOST_NAME",
                      "description": "tpm2: Trezor Password Manager",
                      "path": "${launcher.toString().replace("\\", "\\\\").replace("\"", "\\\"")}",
                      "type": "stdio",
                      $allowed
                    }
                """.trimIndent() + "\n")
                written.add(file.toString())
                return file
            }
            val firefoxAllowed = "\"allowed_extensions\": [\"$FIREFOX_EXTENSION_ID\"]"
            val chromeAllowed = "\"allowed_origins\": [\"chrome-extension://$chromeId/\"]"
            when (os) {
                Os.WINDOWS -> {
                    // One manifest per kind of browser, next to the launcher; the registry points to it.
                    val firefox = manifest(folder.resolve("$BROWSER_HOST_NAME-firefox.json"), firefoxAllowed)
                    for (key in WINDOWS_FIREFOX_KEYS) registry("$key\\$BROWSER_HOST_NAME", firefox.toString()).also { written.add("HKCU\\$key\\$BROWSER_HOST_NAME") }
                    if (chromeId != null) {
                        val chrome = manifest(folder.resolve("$BROWSER_HOST_NAME-chrome.json"), chromeAllowed)
                        for (key in WINDOWS_CHROME_KEYS) registry("$key\\$BROWSER_HOST_NAME", chrome.toString()).also { written.add("HKCU\\$key\\$BROWSER_HOST_NAME") }
                    }
                }
                Os.MAC -> {
                    manifest(home.resolve("Library/Application Support/Mozilla/NativeMessagingHosts/$BROWSER_HOST_NAME.json"), firefoxAllowed)
                    if (chromeId != null) for (it in listOf("Google/Chrome", "Chromium", "BraveSoftware/Brave-Browser", "Microsoft Edge")) {
                        manifest(home.resolve("Library/Application Support/$it/NativeMessagingHosts/$BROWSER_HOST_NAME.json"), chromeAllowed)
                    }
                }
                Os.LINUX -> {
                    manifest(home.resolve(".mozilla/native-messaging-hosts/$BROWSER_HOST_NAME.json"), firefoxAllowed)
                    if (chromeId != null) for (it in listOf("google-chrome", "chromium", "BraveSoftware/Brave-Browser", "microsoft-edge")) {
                        manifest(home.resolve(".config/$it/NativeMessagingHosts/$BROWSER_HOST_NAME.json"), chromeAllowed)
                    }
                }
            }
            return written
        }
    }
}
