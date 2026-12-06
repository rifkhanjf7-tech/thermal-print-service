package com.anysoft.thermalprint

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic (SPP) access for the thermal printer, plus the saved
 * printer / paper-size preferences shared by MainActivity and the print service.
 *
 * Only paired devices are listed, so no location permission and no BLE scan
 * are needed. Connection is a plain RFCOMM socket to the standard SPP UUID.
 */
class BluetoothPrinterManager(private val context: Context) {

    companion object {
        const val PREFS_NAME = "thermal_print_prefs"
        const val KEY_PRINTER_MAC = "selected_printer_mac"
        const val KEY_PRINTER_NAME = "selected_printer_name"
        const val KEY_PAPER_SIZE_MM = "paper_size_mm"
        /** The result of the most recent system print job, shown in the app. */
        const val KEY_LAST_JOB_RESULT = "last_job_result"

        /** Standard Serial Port Profile UUID — what almost every thermal printer speaks. */
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34B")
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun adapter(): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    fun isBluetoothEnabled(): Boolean = adapter()?.isEnabled == true

    /**
     * Paired devices, sorted by name. Throws SecurityException on Android 12+
     * when BLUETOOTH_CONNECT has not been granted — callers handle that.
     */
    fun pairedDevices(): List<BluetoothDevice> {
        val adapter = adapter() ?: return emptyList()
        return adapter.bondedDevices.sortedBy { it.name ?: it.address }
    }

    fun savedMac(): String? = prefs.getString(KEY_PRINTER_MAC, null)

    fun savedName(): String? = prefs.getString(KEY_PRINTER_NAME, null)

    fun savePrinter(device: BluetoothDevice) {
        prefs.edit()
            .putString(KEY_PRINTER_MAC, device.address)
            .putString(KEY_PRINTER_NAME, device.name ?: device.address)
            .apply()
    }

    /** Saved default paper size in mm: 58 or 80. Defaults to 58mm. */
    fun paperSizeMm(): Int = prefs.getInt(KEY_PAPER_SIZE_MM, 58)

    fun savePaperSizeMm(mm: Int) {
        prefs.edit().putInt(KEY_PAPER_SIZE_MM, mm).apply()
    }

    /** The result of the most recent system print job, for display in the app. */
    fun saveLastJobResult(result: String) {
        prefs.edit().putString(KEY_LAST_JOB_RESULT, result).apply()
    }

    fun lastJobResult(): String? = prefs.getString(KEY_LAST_JOB_RESULT, null)

    /**
     * Opens an RFCOMM socket to the printer, writes all bytes, and closes.
     * Blocking call — always run it off the main thread.
     *
     * Connection is tried two ways: first the standard SPP socket, then a
     * direct RFCOMM channel 1 socket (reflection). Many cheap thermal and
     * label printers do not advertise SPP properly, so the standard socket
     * fails with "read failed, socket might closed" while channel 1 works.
     *
     * @throws IOException when Bluetooth is unavailable/off, the MAC is
     * invalid, the printer refuses the connection, or the write fails.
     */
    @Throws(IOException::class)
    fun printBytes(mac: String, data: ByteArray) {
        val adapter = adapter() ?: throw IOException("Bluetooth is not available on this device")
        if (!adapter.isEnabled) throw IOException("Bluetooth is off")
        val device = try {
            adapter.getRemoteDevice(mac)
        } catch (e: IllegalArgumentException) {
            throw IOException("Saved printer address is invalid: $mac", e)
        }
        adapter.cancelDiscovery()
        val firstError = try {
            connectAndWrite(device, data, useReflectionFallback = false)
            return
        } catch (e: IOException) {
            e
        }
        try {
            connectAndWrite(device, data, useReflectionFallback = true)
        } catch (e: IOException) {
            throw IOException(
                "Could not connect to the printer (${firstError.message}). " +
                    "Check the printer is on and awake (press its power button), " +
                    "paper is loaded, it is not connected to another phone or app, " +
                    "and it is in range — then try again.",
                e
            )
        }
    }

    /** One connect + write attempt, either via SPP or via RFCOMM channel 1. */
    @Throws(IOException::class)
    private fun connectAndWrite(
        device: BluetoothDevice,
        data: ByteArray,
        useReflectionFallback: Boolean
    ) {
        val socket: BluetoothSocket = if (useReflectionFallback) {
            try {
                @Suppress("DiscouragedPrivateApi")
                val method = device.javaClass.getMethod(
                    "createRfcommSocket", Int::class.javaPrimitiveType
                )
                method.invoke(device, 1) as BluetoothSocket
            } catch (e: Exception) {
                throw IOException("Channel 1 fallback socket failed", e)
            }
        } else {
            device.createRfcommSocketToServiceRecord(SPP_UUID)
        }
        try {
            socket.connect()
            socket.outputStream.write(data)
            socket.outputStream.flush()
            // Give cheap printers a moment to take the bytes in before we close.
            try {
                Thread.sleep(300)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
                // Closing is best-effort; the print result is already decided.
            }
        }
    }
}
