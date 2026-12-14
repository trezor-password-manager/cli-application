package tpm2.app

import tpm2.sync.GoogleDriveProvider
import tpm2.sync.SyncTargets
import tpm2.vault.SyncTarget
import java.nio.file.Files
import java.nio.file.Path

/**
 * The sync places as the desktop reaches them: a Google Drive place's sign-in (kept in tpm2's
 * config folder), a folder on this computer. Each step can be replaced (the tests do).
 */
class DesktopSyncPlaces(
    private val signedIn: (SyncTarget) -> Boolean = { runCatching { SyncTargets.googleAuth(it).signedIn }.getOrDefault(false) },
    private val googleClient: () -> Boolean = { SyncTargets.hasGoogleClient() },
    private val settleFn: (SyncTarget, String?, List<SyncTarget>) -> SyncTarget = { t, a, e -> SyncTargets.settleGoogleTarget(t, a, e) },
    private val adoptFn: (from: SyncTarget, to: SyncTarget) -> Unit = { from, to ->
        Files.move(SyncTargets.tokenFile(from), SyncTargets.tokenFile(to), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    },
    private val forgetFn: (SyncTarget) -> Unit = { runCatching { Files.deleteIfExists(SyncTargets.tokenFile(it)) } },
) : SyncPlaces {
    override fun status(place: SyncTarget) = when (place.type) {
        SyncTarget.GOOGLE_DRIVE -> if (signedIn(place)) SyncPlaces.Status.SIGNED_IN else SyncPlaces.Status.SIGN_IN_NEEDED
        SyncTarget.FOLDER -> if (place.path != null && Files.isDirectory(Path.of(place.path))) SyncPlaces.Status.OK else SyncPlaces.Status.FOLDER_MISSING
        else -> SyncPlaces.Status.UNKNOWN
    }

    override fun newId(type: String, taken: Collection<String>) = SyncTargets.newId(type, taken)
    override fun hasGoogleClient() = googleClient()
    override fun settle(signedIn: SyncTarget, account: String?, existing: List<SyncTarget>) = settleFn(signedIn, account, existing)
    override fun adopt(from: SyncTarget, to: SyncTarget) = adoptFn(from, to)
    override fun forget(place: SyncTarget) = forgetFn(place)

    companion object {
        /** The Google account [place] is signed in to (asking Google); `null` if it can't tell. */
        fun account(place: SyncTarget): String? = runCatching { GoogleDriveProvider(SyncTargets.googleAuth(place)).account() }.getOrNull()
    }
}
