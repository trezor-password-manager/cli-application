package tpm2.app

import kotlin.io.path.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText

/** Files on this computer. */
class DesktopFiles : LocalFiles {
    override fun readText(path: String) = Path(path).readText()
    override fun delete(path: String) = Path(path).deleteExisting()
}
