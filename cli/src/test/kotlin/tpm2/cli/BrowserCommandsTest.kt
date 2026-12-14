package tpm2.cli

import tpm2.app.BrowserLinks
import tpm2.app.BrowserSession
import tpm2.app.BrowserSocket
import tpm2.vault.BrowserLink
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BrowserCommandsTest {
    private val dir = Files.createTempDirectory("tpm2-browser-host")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    private fun framed(vararg messages: String): ByteArray {
        val out = ByteArrayOutputStream()
        messages.forEach { BrowserHostCommand.writeMessage(out, it) }
        return out.toByteArray()
    }

    private fun messages(bytes: ByteArray): List<String> {
        val input = ByteArrayInputStream(bytes)
        return buildList { while (input.available() > 0) add(BrowserHostCommand.readMessage(input)) }
    }

    @Test
    fun theHostPassesMessagesToTpm2AndTheAnswersBack() {
        val links = object : BrowserLinks {
            override val links = emptyList<BrowserLink>()
            override fun add(link: BrowserLink) {}
            override fun remove(id: String) {}
        }
        val path = dir.resolve("run").resolve("browser.sock")
        BrowserSocket(path) { BrowserSession(links, { error("not asked") }, { false }, { 0L }) }.use { socket ->
            assertTrue(socket.start())
            val key = java.util.Base64.getEncoder().encodeToString(tpm2.vault.SecureChannel.keyPair().publicKey)
            val out = ByteArrayOutputStream()
            BrowserHostCommand.relay(ByteArrayInputStream(framed("""{"type":"hello","key":"$key"}""", "not json")), out, path)
            val answers = messages(out.toByteArray())
            assertEquals(2, answers.size, answers.toString())
            assertTrue("\"app\":\"tpm2\"" in answers[0], answers[0])
            assertTrue("bad-request" in answers[1], answers[1])
        }
    }

    @Test
    fun startedAsTheBrowserStartsItItsStdoutCarriesOnlyTheMessages() {
        val runtime = dir.resolve("runtime")
        val links = object : BrowserLinks {
            override val links = emptyList<BrowserLink>()
            override fun add(link: BrowserLink) {}
            override fun remove(id: String) {}
        }
        BrowserSocket(runtime.resolve("tpm2").resolve("browser.sock")) { BrowserSession(links, { error("not asked") }, { false }, { 0L }) }.use { socket ->
            assertTrue(socket.start())
            val javaCommand = ProcessHandle.current().info().command().get()
            // As Firefox starts it: the manifest's path and the extension's ID after it.
            val process = ProcessBuilder(javaCommand, "-cp", System.getProperty("java.class.path"), "tpm2.cli.MainKt", "browser-host", "/home/x/.mozilla/native-messaging-hosts/tpm2.json", "browser@tpm2")
                .apply { environment()["XDG_RUNTIME_DIR"] = runtime.toString(); environment()["XDG_CONFIG_HOME"] = dir.resolve("config").toString() }
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            val key = java.util.Base64.getEncoder().encodeToString(tpm2.vault.SecureChannel.keyPair().publicKey)
            process.outputStream.use { it.write(framed("""{"type":"hello","key":"$key"}""")) }
            val out = process.inputStream.readAllBytes()
            assertEquals(0, process.waitFor())
            val answers = messages(out)
            assertEquals(1, answers.size, "only the answer on stdout: ${String(out)}")
            assertTrue("\"app\":\"tpm2\"" in answers.single(), answers.single())
        }
    }

    @Test
    fun nobodyListeningIsSaidOnce() {
        val out = ByteArrayOutputStream()
        BrowserHostCommand.relay(ByteArrayInputStream(framed("{}")), out, dir.resolve("none.sock"))
        val answers = messages(out.toByteArray())
        assertEquals(1, answers.size)
        assertTrue("not-running" in answers.single())
    }

    @Test
    fun installWritesTheLauncherAndTheManifests() {
        val home = dir.resolve("home")
        val written = BrowserInstallCommand.install(home, "abcdefghijklmnopabcdefghijklmnop", listOf("/usr/bin/java", "-jar", "/opt/tpm2's/tpm2.jar"))
        val launcher = written.first()
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(launcher)))
        val script = Files.readString(launcher)
        assertTrue("exec '/usr/bin/java' '-jar' '/opt/tpm2'\\''s/tpm2.jar' browser-host \"$@\"" in script, script)
        val firefox = Files.readString(home.resolve(".mozilla/native-messaging-hosts/tpm2.json"))
        assertTrue("\"allowed_extensions\": [\"browser@tpm2\"]" in firefox && "\"path\": \"$launcher\"" in firefox, firefox)
        val chrome = Files.readString(home.resolve(".config/google-chrome/NativeMessagingHosts/tpm2.json"))
        assertTrue("chrome-extension://abcdefghijklmnopabcdefghijklmnop/" in chrome, chrome)
        assertEquals(5, written.size, "the launcher, Firefox, Chrome, Chromium, Brave")
    }
}
