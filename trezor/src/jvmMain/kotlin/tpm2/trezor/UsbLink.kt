package tpm2.trezor

import net.codecrete.usb.Usb
import net.codecrete.usb.UsbDevice
import net.codecrete.usb.UsbException

/** A Trezor connected over WebUSB (interface 0, endpoint 1, 64-byte packets). */
class UsbLink private constructor(private val device: UsbDevice) : TrezorLink {
    override val packetSize = 64

    override fun write(packet: ByteArray) = device.transferOut(ENDPOINT, packet)

    override fun read(): ByteArray = device.transferIn(ENDPOINT)

    override fun close() {
        runCatching { device.releaseInterface(INTERFACE) }
        device.close()
    }

    companion object {
        private const val VENDOR_ID = 0x1209
        private const val PRODUCT_ID = 0x53c1
        private const val BOOTLOADER_PRODUCT_ID = 0x53c0
        private const val LEGACY_VENDOR_ID = 0x534c // Trezor One with HID firmware (< 1.7)
        private const val INTERFACE = 0
        private const val ENDPOINT = 1

        /** Connected Trezors in normal (firmware) mode. */
        fun devices(): List<UsbDevice> =
            Usb.getDevices().filter { it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID }

        /** The device IDs of the connected Trezors (their USB serial numbers), without opening them. */
        fun connectedIds(): List<String> = devices().mapNotNull { it.serialNumber }

        /**
         * Opens a connected Trezor: one whose device ID is in [preferred] if connected, else the
         * first one. (A Trezor's USB serial number is its device ID, so no need to open it to tell.)
         * @throws TrezorNotFoundException if no usable device is connected
         */
        fun open(preferred: Collection<String> = emptyList()): UsbLink {
            val connected = devices()
            val device = connected.firstOrNull { it.serialNumber in preferred }
                ?: connected.firstOrNull()
                ?: throw TrezorNotFoundException(notFoundReason())
            try {
                device.open()
                device.claimInterface(INTERFACE)
            } catch (e: UsbException) {
                runCatching { device.close() }
                throw TrezorException(
                    "Cannot open the Trezor: ${e.message}. Close Trezor Suite or Bridge if they are running" +
                        (if (isLinux()) ", and check the udev rules (see README)." else "."),
                    e,
                )
            }
            return UsbLink(device)
        }

        private fun notFoundReason(): String {
            val all = Usb.getDevices()
            return when {
                all.any { it.vendorId == VENDOR_ID && it.productId == BOOTLOADER_PRODUCT_ID } ->
                    "The Trezor is in bootloader mode. Reconnect it without touching the screen."
                all.any { it.vendorId == LEGACY_VENDOR_ID } ->
                    "This Trezor uses old HID firmware. Update it to firmware 1.7 or newer."
                else -> "No Trezor connected."
            }
        }

        private fun isLinux() = System.getProperty("os.name").lowercase().contains("linux")
    }
}

class TrezorNotFoundException(message: String) : TrezorException(message)
