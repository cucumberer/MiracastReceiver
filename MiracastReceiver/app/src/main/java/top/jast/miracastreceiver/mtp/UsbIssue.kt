package top.jast.miracastreceiver.mtp

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException

/** Only fixed labels and numbers belong here. Never pass a path, a wire reply or Throwable.message. */
internal open class UsbIssue(val detail: String, cause: Throwable? = null) : IOException(detail, cause)

internal fun usbFailure(e: Exception): String = when (e) {
    is UsbIssue -> e.detail
    is SocketTimeoutException -> "Socket timeout"
    is ConnectException -> "Connection failed"
    is SocketException -> "Socket closed or reset"
    is EOFException -> "Unexpected end of stream"
    is SecurityException -> "Permission denied"
    else -> e.javaClass.simpleName.ifEmpty { "Unexpected error" }
}

internal fun hex(code: Int) = "0x" + code.toString(16).padStart(4, '0')

internal class MtpError(val code: Int, op: Int) :
    UsbIssue("MTP ${hex(op)} • response ${hex(code)}")
