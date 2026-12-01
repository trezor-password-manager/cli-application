package tpm2.vault

import kotlin.test.*

class PasswordGeneratorTest {
    @Test
    fun hasTheLengthAndEveryClass() {
        val settings = GeneratorSettings(length = 4)
        repeat(200) {
            val password = PasswordGenerator.generate(settings)
            assertEquals(4, password.length)
            for (set in settings.classes) assertTrue(password.any { it in set }, "$password lacks one of $set")
        }
    }

    @Test
    fun usesOnlyEnabledClasses() {
        val password = PasswordGenerator.generate(GeneratorSettings(length = 64, uppercase = false, symbols = false))
        assertTrue(password.all { it in GeneratorSettings.LOWERCASE || it in GeneratorSettings.DIGITS }, password)
    }

    @Test
    fun avoidsAmbiguousCharacters() {
        val settings = GeneratorSettings(length = GeneratorSettings.MAX_LENGTH, avoidAmbiguous = true)
        repeat(20) {
            val password = PasswordGenerator.generate(settings)
            assertTrue(password.none { it in GeneratorSettings.AMBIGUOUS }, password)
        }
    }

    @Test
    fun rejectsInvalidSettings() {
        assertFailsWith<IllegalArgumentException> { PasswordGenerator.generate(GeneratorSettings(length = 3)) }
        assertFailsWith<IllegalArgumentException> {
            PasswordGenerator.generate(GeneratorSettings(lowercase = false, uppercase = false, digits = false, symbols = false))
        }
    }

    @Test
    fun randomIntStaysInBounds() {
        repeat(1000) { assertTrue(secureRandomInt(7) in 0 until 7) }
        assertEquals(0, secureRandomInt(1))
    }

    @Test
    fun settingsRoundTripAndTolerateMissingOrUnknownKeys() {
        val settings = Settings(privacyMode = false, generator = GeneratorSettings(length = 32, symbols = false))
        assertEquals(settings, Settings.decode(settings.encode()))
        assertEquals(Settings(), Settings.decode("{}"))
        assertEquals(Settings(privacyMode = false), Settings.decode("""{"privacyMode": false, "future": 1}"""))
        assertFailsWith<SettingsException> { Settings.decode("""{"generator": {"length": 1}}""") }
        assertFailsWith<SettingsException> { Settings.decode("not json") }
    }
}
