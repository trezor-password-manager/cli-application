package tpm2.trezor

import com.satoshilabs.trezor.lib.protobuf.Failure

open class TrezorException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The device answered with a Failure message. */
class TrezorFailureException(val code: Failure.FailureType?, message: String?) :
    TrezorException(message ?: code?.name ?: "Trezor reported a failure")

/** The action was cancelled, either on the device or by the host UI. */
class TrezorCancelledException(message: String = "Action cancelled") : TrezorException(message)
