package top.jast.miracastreceiver.mtp

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException

internal fun UsbDevice.mtpPort(): UsbInterface? = (0 until interfaceCount).map { getInterface(it) }
    .firstOrNull { isMtpInterface(it.interfaceClass, it.interfaceSubclass, it.interfaceProtocol, it.name) }

internal class UsbBusy : IOException()

private class UsbPipe(
    private val connection: UsbDeviceConnection,
    private val port: UsbInterface,
    private val input: UsbEndpoint,
    private val output: UsbEndpoint
) : BulkPipe {
    override val packetSize = input.maxPacketSize

    override fun write(command: ByteArray) {
        val n = connection.bulkTransfer(output, command, command.size, 5000)
        if (n != command.size) throw UsbIssue("USB command sent $n/${command.size}")
    }

    override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
        val max = if (Build.VERSION.SDK_INT < 28) 16384 else 1024 * 1024
        return connection.bulkTransfer(input, bytes, offset, minOf(max, count), 10000)
    }

    override fun close() {
        try {
            connection.releaseInterface(port)
        } finally {
            connection.close()
        }
    }
}

internal fun openDrive(manager: UsbManager, device: UsbDevice, used: Set<String>): MtpDrive {
    val port = device.mtpPort() ?: throw UsbIssue("No MTP interface")
    val endpoints = (0 until port.endpointCount).map { port.getEndpoint(it) }
    fun bulk(direction: Int) = endpoints.firstOrNull {
        it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction && it.maxPacketSize >= 32
    } ?: throw UsbIssue("No USB bulk endpoint")
    val input = bulk(UsbConstants.USB_DIR_IN)
    val output = bulk(UsbConstants.USB_DIR_OUT)
    val serial = runCatching { device.serialNumber }.getOrNull()
    val key = driveName(device.vendorId, device.productId, serial, device.deviceName)
    val name = if (key in used) driveName(device.vendorId, device.productId, null, device.deviceName) else key
    val connection = manager.openDevice(device) ?: throw UsbBusy()
    val protocol = MtpProtocol(UsbPipe(connection, port, input, output))
    try {
        if (!connection.claimInterface(port, false)) throw UsbBusy()
        return MtpDrive(name, protocol)
    } catch (e: Exception) {
        protocol.close()
        throw e
    }
}
