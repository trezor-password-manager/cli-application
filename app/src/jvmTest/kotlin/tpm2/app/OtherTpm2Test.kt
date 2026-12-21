package tpm2.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OtherTpm2Test {
    @Test
    fun tpm2IsRecognizedByItsCommandLine() {
        val gui = OtherTpm2.running(1, "/usr/lib/jvm/java-25/bin/java", listOf("--enable-native-access=ALL-UNNAMED", "-jar", "gui/build/compose/jars/tpm2-gui-linux-x64-1.0.0.jar"))
        assertEquals(OtherTpm2.Running(1, gui = true), gui)
        assertEquals("the tpm2 window", gui!!.what)
        val tui = OtherTpm2.running(2, "/usr/bin/java", listOf("-jar", "/home/me/tpm2/cli/build/libs/tpm2.jar"))
        assertEquals(OtherTpm2.Running(2, gui = false), tui)
        assertEquals(OtherTpm2.Running(3, gui = true), OtherTpm2.running(3, "/opt/tpm2-gui/bin/tpm2-gui", emptyList()))
        assertEquals(OtherTpm2.Running(4, gui = false), OtherTpm2.running(4, "java", listOf("-cp", "a.jar:b.jar", "tpm2.cli.MainKt")))
        // Not tpm2, or not holding the Trezor (the browser's host).
        assertNull(OtherTpm2.running(5, "/usr/bin/java", listOf("-jar", "/home/me/tpm2/cli/build/libs/tpm2.jar", "browser-host", "chrome-extension://x/")))
        assertNull(OtherTpm2.running(6, "/usr/bin/java", listOf("-cp", "gradle-launcher.jar", "org.gradle.launcher.daemon.bootstrap.GradleDaemon")))
        assertNull(OtherTpm2.running(7, "/usr/bin/bash", listOf("-c", "java -jar tpm2.jar")))
        assertTrue(OtherTpm2.find().none { it.pid == ProcessHandle.current().pid() }, "not this one")
    }
}
