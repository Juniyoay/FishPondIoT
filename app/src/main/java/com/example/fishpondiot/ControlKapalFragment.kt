package com.example.fishpondiot

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.fishpondiot.databinding.FragmentControlKapalBinding
import java.util.UUID

private val SERVICE_UUID  = UUID.fromString("12345678-1234-1234-1234-123456789abc")
private val CHAR_UUID     = UUID.fromString("abcd1234-ab12-ab12-ab12-abcdef123456")
private const val DEVICE_NAME      = "Kapal-RC"
private const val SCAN_TIMEOUT_MS  = 8_000L
private const val STOP_DELAY_MS    = 80L   // delay sebelum kirim stop, beri waktu BLE write selesai

class ControlKapalFragment : Fragment() {

    private var _binding: FragmentControlKapalBinding? = null
    private val binding get() = _binding!!

    private var bluetoothGatt: BluetoothGatt? = null
    private var motorChar: BluetoothGattCharacteristic? = null
    private var leScanner: BluetoothLeScanner? = null
    private var isConnected = false

    private var stateKiri  = 0
    private var stateKanan = 0

    // Handler untuk stop motor (delay kecil agar BLE write maju selesai dulu)
    private val mainHandler   = Handler(Looper.getMainLooper())
    private val stopRunnable  = Runnable { kirimStop() }

    // Pelindung ganda: tulis write satu per satu (BLE tidak support concurrent write)
    private var isWriting = false
    private val writeQueue = ArrayDeque<String>()

    // ============================================================
    // Permission launcher
    // ============================================================
    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.all { it.value }) startBleScan()
        else Toast.makeText(requireContext(), "Izin Bluetooth diperlukan", Toast.LENGTH_SHORT).show()
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentControlKapalBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupTombol()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mainHandler.removeCallbacksAndMessages(null)
        disconnect()
        _binding = null
    }

    // ============================================================
    // Setup tombol — touch listener dengan stop berdelay
    // ============================================================
    @SuppressLint("ClickableViewAccessibility")
    private fun setupTombol() {

        fun touchListener(onPress: () -> Unit): View.OnTouchListener {
            return View.OnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        mainHandler.removeCallbacks(stopRunnable)  // batalkan stop yang pending
                        onPress()
                        v.isPressed = true
                    }
                    MotionEvent.ACTION_UP,
                    MotionEvent.ACTION_CANCEL,
                    MotionEvent.ACTION_OUTSIDE -> {
                        v.isPressed = false
                        // Jadwalkan stop setelah delay kecil
                        // agar perintah gerak sempat dikirim dulu
                        mainHandler.postDelayed(stopRunnable, STOP_DELAY_MS)
                    }
                }
                true
            }
        }

        binding.btnKiriMaju.setOnTouchListener(touchListener {
            stateKiri = 1
            kirimDanUpdateUi()
        })
        binding.btnKiriMundur.setOnTouchListener(touchListener {
            stateKiri = -1
            kirimDanUpdateUi()
        })
        binding.btnKananMaju.setOnTouchListener(touchListener {
            stateKanan = 1
            kirimDanUpdateUi()
        })
        binding.btnKananMundur.setOnTouchListener(touchListener {
            stateKanan = -1
            kirimDanUpdateUi()
        })

        binding.btnKoneksi.setOnClickListener {
            if (isConnected) disconnect() else requestPermissionsAndScan()
        }

        setUiStatus(connected = false)
    }

    // ============================================================
    // Kirim state motor saat ini
    // ============================================================
    private fun kirimDanUpdateUi() {
        if (!isConnected) return
        val cmd = "MK:$stateKanan,ML:$stateKiri"
        enqueueWrite(cmd)
        updateUiMotor()
    }

    private fun kirimStop() {
        stateKiri  = 0
        stateKanan = 0
        if (!isConnected) return
        enqueueWrite("MK:0,ML:0")
        updateUiMotor()
    }

    private fun updateUiMotor() {
        if (_binding == null) return
        binding.tvPerintah.text = "MK:$stateKanan,ML:$stateKiri"
        binding.tvMotorKiri.text = when (stateKiri) {
            1    -> "▲ Maju"
            -1   -> "▼ Mundur"
            else -> "Idle"
        }
        binding.tvMotorKanan.text = when (stateKanan) {
            1    -> "▲ Maju"
            -1   -> "▼ Mundur"
            else -> "Idle"
        }
    }

    // ============================================================
    // Write queue — BLE hanya boleh satu write aktif sekaligus
    // ============================================================
    private fun enqueueWrite(data: String) {
        // Kalau ada perintah gerak yang belum terkirim, timpa saja
        // Kalau perintah stop, selalu masuk antrian
        if (data == "MK:0,ML:0") {
            writeQueue.clear()
            writeQueue.addLast(data)
        } else {
            // Hapus perintah gerak sebelumnya, ganti yang baru
            writeQueue.removeAll { it != "MK:0,ML:0" }
            writeQueue.addLast(data)
        }
        if (!isWriting) processQueue()
    }

    private fun processQueue() {
        if (writeQueue.isEmpty()) { isWriting = false; return }
        isWriting = true
        val data = writeQueue.removeFirst()
        kirimBle(data)
    }

    // ============================================================
    // Kirim string ke BLE characteristic
    // ============================================================
    @SuppressLint("MissingPermission")
    private fun kirimBle(data: String) {
        val char = motorChar ?: run { isWriting = false; processQueue(); return }
        val bytes = data.toByteArray(Charsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            bluetoothGatt?.writeCharacteristic(
                char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            )
        } else {
            @Suppress("DEPRECATION")
            char.value = bytes
            char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            bluetoothGatt?.writeCharacteristic(char)
        }
    }

    // ============================================================
    // BLE Scan
    // ============================================================
    private fun requestPermissionsAndScan() {
        val perlu = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN))
                perlu += Manifest.permission.BLUETOOTH_SCAN
            if (!hasPermission(Manifest.permission.BLUETOOTH_CONNECT))
                perlu += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION))
                perlu += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (perlu.isEmpty()) startBleScan() else permLauncher.launch(perlu.toTypedArray())
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(requireContext(), p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        val bm = requireContext().getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        leScanner = bm.adapter.bluetoothLeScanner
        setUiStatus(scanning = true)
        Toast.makeText(requireContext(), "Mencari $DEVICE_NAME…", Toast.LENGTH_SHORT).show()
        leScanner?.startScan(scanCallback)
        mainHandler.postDelayed({
            leScanner?.stopScan(scanCallback)
            if (!isConnected) {
                setUiStatus(scanning = false)
                Toast.makeText(requireContext(), "Kapal tidak ditemukan", Toast.LENGTH_SHORT).show()
            }
        }, SCAN_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val nama = result.device.name ?: return
            if (nama == DEVICE_NAME) {
                leScanner?.stopScan(this)
                mainHandler.removeCallbacksAndMessages(null)
                connectToDevice(result.device)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            Toast.makeText(requireContext(), "Scan gagal: $errorCode", Toast.LENGTH_SHORT).show()
            setUiStatus(scanning = false)
        }
    }

    // ============================================================
    // GATT Connect
    // ============================================================
    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        bluetoothGatt = device.connectGatt(requireContext(), false, gattCallback)
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    isConnected = true
                    gatt.discoverServices()
                    requireActivity().runOnUiThread { setUiStatus(connected = true) }
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    isConnected = false
                    motorChar = null
                    writeQueue.clear()
                    isWriting = false
                    requireActivity().runOnUiThread {
                        setUiStatus(connected = false)
                        stateKiri = 0; stateKanan = 0
                        updateUiMotor()
                        Toast.makeText(requireContext(), "Koneksi terputus", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            motorChar = gatt.getService(SERVICE_UUID)?.getCharacteristic(CHAR_UUID)
            requireActivity().runOnUiThread {
                if (motorChar != null)
                    Toast.makeText(requireContext(), "Kapal siap dikontrol ✔", Toast.LENGTH_SHORT).show()
                else
                    Toast.makeText(requireContext(), "Characteristic tidak ditemukan", Toast.LENGTH_SHORT).show()
            }
        }

        // Dipanggil setelah setiap write selesai — baru proses antrian berikutnya
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            isWriting = false
            processQueue()
        }
    }

    // ============================================================
    // Disconnect
    // ============================================================
    @SuppressLint("MissingPermission")
    private fun disconnect() {
        mainHandler.removeCallbacks(stopRunnable)
        if (isConnected) kirimBle("MK:0,ML:0")
        bluetoothGatt?.disconnect()
        bluetoothGatt?.close()
        bluetoothGatt = null
        motorChar = null
        isConnected = false
        writeQueue.clear()
        isWriting = false
        stateKiri = 0; stateKanan = 0
        setUiStatus(connected = false)
        updateUiMotor()
    }

    // ============================================================
    // Update UI status
    // ============================================================
    private fun setUiStatus(connected: Boolean = false, scanning: Boolean = false) {
        if (_binding == null) return
        with(binding) {
            when {
                connected -> {
                    tvStatusBle.text = "● Connected"
                    tvStatusBle.setTextColor(Color.parseColor("#2E7D32"))
                    btnKoneksi.text = "Disconnect"
                    btnKiriMaju.isEnabled    = true
                    btnKiriMundur.isEnabled  = true
                    btnKananMaju.isEnabled   = true
                    btnKananMundur.isEnabled = true
                }
                scanning -> {
                    tvStatusBle.text = "● Scanning…"
                    tvStatusBle.setTextColor(Color.parseColor("#E65100"))
                    btnKoneksi.text = "Scanning…"
                    btnKoneksi.isEnabled = false
                }
                else -> {
                    tvStatusBle.text = "● Disconnected"
                    tvStatusBle.setTextColor(Color.GRAY)
                    btnKoneksi.text = "Scan & Connect BLE"
                    btnKoneksi.isEnabled     = true
                    btnKiriMaju.isEnabled    = false
                    btnKiriMundur.isEnabled  = false
                    btnKananMaju.isEnabled   = false
                    btnKananMundur.isEnabled = false
                    tvPerintah.text = "—"
                }
            }
        }
    }
}