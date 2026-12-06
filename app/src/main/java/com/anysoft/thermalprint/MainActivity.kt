package com.anysoft.thermalprint

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.anysoft.thermalprint.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Setup UI for the thermal print service:
 *
 *  - Requests the runtime Bluetooth permissions (Android 12+:
 *    BLUETOOTH_CONNECT + BLUETOOTH_SCAN; older versions grant BLUETOOTH /
 *    BLUETOOTH_ADMIN at install time, so nothing is requested there).
 *  - Lists paired Bluetooth devices; tapping one saves it as the printer
 *    the print service will send jobs to (MAC persisted in SharedPreferences).
 *  - Lets the user pick the default paper size (58mm / 80mm).
 *  - Sends a small test receipt to the saved printer.
 *  - Opens the Android system Print Settings so the user can enable the
 *    "Anysoft Thermal Print" service.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var printerManager: BluetoothPrinterManager

    private var pairedDevices: List<BluetoothDevice> = emptyList()
    private var spinnerInitialised = false

    /** Last print-job result already shown in the status log (avoid repeats). */
    private var lastJobResultShown: String? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            setStatus("Bluetooth permission granted.")
            refreshDevices()
        } else {
            setStatus(
                "Bluetooth permission denied — the printer list stays empty. " +
                    "Grant it in Settings > Apps > Anysoft Thermal Print > Permissions to continue."
            )
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            setStatus("Bluetooth turned on.")
            refreshDevices()
        } else {
            setStatus("Bluetooth is still off. Turn it on to use a Bluetooth printer.")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        printerManager = BluetoothPrinterManager(this)

        setupPaperSizeSpinner()
        updateSavedPrinterText()

        binding.btnRefresh.setOnClickListener { checkPermissionsAndRefresh() }
        binding.btnTestPrint.setOnClickListener { testPrint() }
        binding.btnPrintSettings.setOnClickListener { openPrintSettings() }

        checkPermissionsAndRefresh()
        setStatus("Ready. Pick your paired thermal printer below.")
    }

    /** Runtime permissions needed on this Android version, if any. */
    private fun requiredPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN
            )
        } else {
            emptyList()
        }

    private fun checkPermissionsAndRefresh() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            refreshDevices()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun refreshDevices() {
        val adapter = printerManager.adapter()
        if (adapter == null) {
            setStatus("This device has no Bluetooth hardware.")
            return
        }
        if (!adapter.isEnabled) {
            setStatus("Bluetooth is off — asking to turn it on…")
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return
        }
        pairedDevices = try {
            printerManager.pairedDevices()
        } catch (e: SecurityException) {
            setStatus("Bluetooth permission is missing. Please grant it and try again.")
            emptyList()
        }
        // One clickable row per device, inside the page's ScrollView — the
        // whole page scrolls together, so every printer stays reachable.
        binding.llDevices.removeAllViews()
        if (pairedDevices.isEmpty()) {
            binding.llDevices.addView(
                TextView(this).apply {
                    text = "No paired Bluetooth devices found."
                    textSize = 16f
                    setPadding(32, 24, 32, 24)
                }
            )
        } else {
            pairedDevices.forEachIndexed { index, device ->
                binding.llDevices.addView(deviceRow(device))
                if (index < pairedDevices.lastIndex) {
                    binding.llDevices.addView(divider())
                }
            }
        }
        setStatus(
            if (pairedDevices.isEmpty()) {
                "No paired Bluetooth devices found. Pair your thermal printer " +
                    "in Android Settings > Bluetooth first, then tap Refresh."
            } else {
                "Found ${pairedDevices.size} paired device(s). Tap one to save it as your printer."
            }
        )
    }

    private fun setupPaperSizeSpinner() {
        val options = listOf("58mm Thermal (384 dots)", "80mm Thermal (576 dots)")
        binding.spPaperSize.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_item, options).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        binding.spPaperSize.setSelection(
            if (printerManager.paperSizeMm() == 80) 1 else 0, false
        )
        binding.spPaperSize.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>, view: View?, position: Int, id: Long
                ) {
                    // The first callback fires during setup — ignore it.
                    if (!spinnerInitialised) {
                        spinnerInitialised = true
                        return
                    }
                    val mm = if (position == 1) 80 else 58
                    printerManager.savePaperSizeMm(mm)
                    setStatus("Default paper size set to ${mm}mm.")
                }

                override fun onNothingSelected(parent: AdapterView<*>) {}
            }
    }

    override fun onResume() {
        super.onResume()
        // Show the result of the most recent system print job, so a failed
        // browser print is visible here instead of failing silently.
        val result = printerManager.lastJobResult()
        if (result != null && result != lastJobResultShown) {
            lastJobResultShown = result
            setStatus("Last print job: $result")
        }
        // Show the step-by-step log of the most recent print job, so a
        // browser print that never reaches the printer can be diagnosed.
        val log = printerManager.jobLog()
        binding.tvJobLog.text = if (log.isEmpty()) {
            "No print job yet."
        } else {
            log
        }
    }

    /** One tappable printer row: name + MAC, with press feedback. */
    private fun deviceRow(device: BluetoothDevice): TextView {
        return TextView(this).apply {
            text = "${device.name ?: "Unknown device"}\n${device.address}"
            textSize = 16f
            setPadding(32, 24, 32, 24)
            isClickable = true
            isFocusable = true
            val outValue = TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
            setBackgroundResource(outValue.resourceId)
            setOnClickListener {
                printerManager.savePrinter(device)
                updateSavedPrinterText()
                setStatus("Saved printer: ${device.name ?: device.address} (${device.address})")
                // The services the printer advertises tell us whether it
                // speaks Classic Bluetooth (SPP UUID 00001101-...) or is a
                // BLE-only printer, which needs a different connection.
                val uuids = device.uuids?.joinToString(", ") { it.toString() }
                setStatus("Printer services: ${uuids ?: "unknown (not fetched yet)"}")
            }
        }
    }

    /** Thin divider line between printer rows. */
    private fun divider(): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 2
            )
            setBackgroundColor(Color.parseColor("#DDDDDD"))
        }
    }

    private fun updateSavedPrinterText() {
        val mac = printerManager.savedMac()
        binding.tvSavedPrinter.text = if (mac == null) {
            "None selected yet"
        } else {
            "${printerManager.savedName() ?: mac}\n$mac"
        }
    }

    private fun testPrint() {
        val mac = printerManager.savedMac()
        if (mac == null) {
            setStatus("No printer saved yet — tap a paired device in the list first.")
            return
        }
        if (!printerManager.isBluetoothEnabled()) {
            setStatus("Bluetooth is off. Turn it on and try again.")
            return
        }
        val widthDots = if (printerManager.paperSizeMm() == 80) {
            EscPosHelper.WIDTH_80MM
        } else {
            EscPosHelper.WIDTH_58MM
        }
        setStatus("Sending test print to ${printerManager.savedName() ?: mac} ($widthDots dots)…")
        printerManager.clearJobLog()
        printerManager.logJobEvent("Test print started (v${BuildConfig.VERSION_NAME}).")
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val out = ByteArrayOutputStream()
                out.write(EscPosHelper.init())
                out.write(EscPosHelper.alignCenter())
                out.write(EscPosHelper.boldOn())
                out.write(EscPosHelper.textLine("ANYSOFT THERMAL PRINT"))
                out.write(EscPosHelper.boldOff())
                out.write(EscPosHelper.textLine("Test print OK"))
                out.write(EscPosHelper.alignLeft())
                out.write(EscPosHelper.textLine("Paper: ${printerManager.paperSizeMm()}mm ($widthDots dots)"))
                out.write(EscPosHelper.textLine("Printer: ${printerManager.savedName() ?: mac}"))
                out.write(EscPosHelper.feed())
                printerManager.printBytes(mac, out.toByteArray())
                withContext(Dispatchers.Main) {
                    setStatus("Test print sent successfully.")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    setStatus(
                        "Test print failed: ${e.message ?: "connection error"}. " +
                            "Check the printer is on, in range, and paired."
                    )
                }
            }
        }
    }

    private fun openPrintSettings() {
        try {
            startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
        } catch (e: ActivityNotFoundException) {
            setStatus(
                "System Print Settings could not be opened on this device. " +
                    "Open Settings > Connected devices > Connection preferences > Printing."
            )
        }
    }

    /** Appends a line to the on-screen status log (kept short). */
    private fun setStatus(message: String) {
        val current = binding.tvStatus.text.toString()
        val updated = if (current.isEmpty()) message else "$current\n$message"
        binding.tvStatus.text = updated.takeLast(2000)
    }
}
