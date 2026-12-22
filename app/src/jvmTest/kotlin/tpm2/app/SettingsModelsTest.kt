package tpm2.app

import tpm2.vault.Settings
import tpm2.vault.SyncTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsModelsTest {
    private class FakeConfig(var placesNow: List<SyncTarget> = emptyList()) : ComputerConfig {
        override var settings = Settings()
        override fun saveSettings(settings: Settings) { this.settings = settings }
        override val places get() = placesNow
        override fun savePlaces(places: List<SyncTarget>) { placesNow = places }
        override fun syncOn(vaultId: String) = false
        override fun setSync(vaultId: String, on: Boolean) {}
    }

    private class FakePlaces(private val signedIn: Set<String> = emptySet()) : SyncPlaces {
        val forgotten = mutableListOf<String>()
        override fun status(place: SyncTarget) = when (place.type) {
            SyncTarget.GOOGLE_DRIVE -> if (place.id in signedIn) SyncPlaces.Status.SIGNED_IN else SyncPlaces.Status.SIGN_IN_NEEDED
            else -> SyncPlaces.Status.OK
        }
        override fun newId(type: String, taken: Collection<String>) = generateSequence(1) { it + 1 }.map { if (it == 1) type else "$type$it" }.first { it !in taken }
        override fun hasGoogleClient() = true
        override fun settle(signedIn: SyncTarget, account: String?, existing: List<SyncTarget>) =
            existing.firstOrNull { it.account == account } ?: signedIn.copy(account = account, name = "Google Drive ($account)")
        override fun adopt(from: SyncTarget, to: SyncTarget) {}
        override fun forget(place: SyncTarget) { forgotten += place.id }
    }

    @Test
    fun thisComputersSettingsAreCheckedThenSaved() {
        val config = FakeConfig()
        val model = ComputerSettingsModel(config)
        model.set(ComputerSettingsModel.Switch.SHOW_TIME, true)
        assertTrue(model.state.value.on(ComputerSettingsModel.Switch.ASK_PASSPHRASE), "asked, unless turned off")
        model.set(ComputerSettingsModel.Switch.ASK_PASSPHRASE, false)
        model.setListDate(tpm2.vault.ListDate.USED)
        model.setClipboardSeconds("2")
        assertFalse(model.save())
        assertTrue(model.state.value.error!!.contains("5 to 600 seconds"))
        model.setClipboardSeconds("45")
        assertTrue(model.save())
        assertEquals(Settings(showTime = true, askPassphrase = false, listDate = tpm2.vault.ListDate.USED, clipboardSeconds = 45), config.settings)

        val generator = GeneratorSettingsModel(config)
        GeneratorSettingsModel.Kind.entries.forEach { generator.set(it, false) }
        assertFalse(generator.save())
        generator.set(GeneratorSettingsModel.Kind.DIGITS, true)
        generator.setLength("12")
        assertTrue(generator.save())
        assertEquals(12, config.settings.generator.length)
        assertTrue(config.settings.showTime, "the rest kept")
    }

    @Test
    fun thePassphraseIsAskedOnlyWhenSetSo() {
        var asked = 0
        val prompts = object : DevicePrompts {
            override fun pin(kind: PinKind): String? = null
            override fun passphrase(): PassphraseAnswer? = PassphraseAnswer.Typed("hidden").also { asked++ }
        }
        var ask = true
        val device = prompts.askingPassphrase { ask }
        assertEquals("hidden", (device.passphrase() as PassphraseAnswer.Typed).passphrase)
        ask = false // the setting turned off later counts too
        assertEquals("", (device.passphrase() as PassphraseAnswer.Typed).passphrase, "the standard wallet")
        assertEquals(1, asked)
    }

    @Test
    fun aPairedBrowserShowsWhenItWasPaired() {
        val link = tpm2.vault.BrowserLink("b1", "Firefox", "00", 0L)
        val model = ComputerSettingsModel(object : ComputerConfig by FakeConfig() {
            override val browsers = listOf(link)
        })
        assertEquals(listOf(link), model.browsers.value)
        assertEquals("paired " + formatDate(0L), model.pairedText(link))
    }

    @Test
    fun placesAreAddedRemovedAndSavedOrCancelled() {
        val existing = SyncTarget("gdrive", SyncTarget.GOOGLE_DRIVE, "Google Drive (b@example.com)", account = "b@example.com")
        val config = FakeConfig(listOf(existing))
        val places = FakePlaces()
        val model = SyncPlacesModel(config, places)
        assertEquals(listOf(SyncPlaces.Status.SIGN_IN_NEEDED), model.state.value.rows.map { it.status })
        assertNull(model.browsable(), "not signed in: no browsing")
        assertEquals("Sign in first (F7).", model.state.value.error)

        val fresh = model.newGoogle()!!
        assertEquals("gdrive2", fresh.id)
        model.googleSignedIn(fresh, "a@example.com")
        model.addFolder("/cloud")
        model.addFolder("/cloud") // set up already: just selected
        assertEquals(listOf("gdrive", "gdrive2", "folder"), model.state.value.rows.map { it.place.id })
        assertEquals("folder", model.state.value.place!!.id)

        // The same account again: signed in to it again, not a second place.
        model.googleSignedIn(model.newGoogle()!!, "b@example.com")
        assertEquals(3, model.state.value.rows.size)
        assertTrue(model.state.value.error!!.endsWith("signed in to it again."))

        model.select(0)
        model.remove()
        assertTrue(model.save())
        assertEquals(listOf("gdrive2", "folder"), config.placesNow.map { it.id })
        assertEquals(listOf("gdrive2", "folder"), model.addedPlaces.map { it.id })
        assertEquals(listOf("gdrive"), places.forgotten, "the removed one signed out of")

        val cancelled = SyncPlacesModel(config, places)
        cancelled.googleSignedIn(cancelled.newGoogle()!!, "c@example.com")
        cancelled.cancel()
        assertEquals("gdrive", places.forgotten.last(), "signed in here, then cancelled: signed out again")
        assertEquals(listOf("gdrive2", "folder"), config.placesNow.map { it.id }, "nothing saved")
    }
}
