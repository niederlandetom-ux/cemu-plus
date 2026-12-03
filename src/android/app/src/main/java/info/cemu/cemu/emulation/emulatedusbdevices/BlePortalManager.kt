package info.cemu.cemu.emulation.emulatedusbdevices

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

class BlePortalManager(
    private val context: Context,
    private val onFigurePresent: () -> Unit,
    private val onFigureAbsent: () -> Unit,
    private val onStatusChanged: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "BlePortalManager"
        val PORTAL_SERVICE_UUID: UUID = UUID.fromString("533e1530-3abe-f33f-cd00-594e8b0a8ea3")
        val NOTIFY_CHAR_UUID: UUID = UUID.fromString("533e1542-3abe-f33f-cd00-594e8b0a8ea3")
        val WRITE_CHAR_UUID: UUID = UUID.fromString("533e1543-3abe-f33f-cd00-594e8b0a8ea3")
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private const val OCCUPANCY_BYTE_INDEX = 2
        private const val PRESENT_VALUE: Byte = 0x04
        private const val ABSENT_VALUE: Byte = 0x00
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val mainHandler = Handler(Looper.getMainLooper())

    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var isScanning = false
    private var lastPresentState: Boolean? = null

    private val scanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device ?: return
            val name = device.name ?: result.scanRecord?.deviceName.orEmpty()
            val hasService = result.scanRecord?.serviceUuids?.any { it.uuid == PORTAL_SERVICE_UUID } == true

            if (name.startsWith("SKYLAN") && name.contains("PORTAL") || hasService) {
                stopScan()
                onStatusChanged("Connecting to ${name.ifEmpty { device.address }}...")
                gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            onStatusChanged("BLE scan failed ($errorCode)")
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                mainHandler.post { onStatusChanged("Connected — discovering services...") }
                gatt.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                writeCharacteristic = null
                lastPresentState = null
                mainHandler.post { onStatusChanged("Portal disconnected") }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val service = gatt.getService(PORTAL_SERVICE_UUID) ?: return
            val notifyChar = service.getCharacteristic(NOTIFY_CHAR_UUID)
            writeCharacteristic = service.getCharacteristic(WRITE_CHAR_UUID)

            if (notifyChar != null) {
                gatt.setCharacteristicNotification(notifyChar, true)
                val descriptor = notifyChar.getDescriptor(CCCD_UUID)
                if (descriptor != null) {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(descriptor)
                }
            }
            mainHandler.post { onStatusChanged("Portal ready") }
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == NOTIFY_CHAR_UUID) {
                handlePortalPacket(characteristic.value)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == NOTIFY_CHAR_UUID) {
                handlePortalPacket(value)
            }
        }
    }

    private fun handlePortalPacket(data: ByteArray?) {
        if (data == null || data.size <= OCCUPANCY_BYTE_INDEX) return
        val occupancyByte = data[OCCUPANCY_BYTE_INDEX]
        Log.d(TAG, "Portal notify packet len=${data.size}, byte2=${occupancyByte.toInt() and 0xFF}")

        when (occupancyByte) {
            PRESENT_VALUE -> {
                if (lastPresentState != true) {
                    lastPresentState = true
                    mainHandler.post {
                        onStatusChanged("Figure detected on Portal")
                        onFigurePresent()
                    }
                }
            }
            ABSENT_VALUE -> {
                if (lastPresentState != false) {
                    lastPresentState = false
                    mainHandler.post {
                        onStatusChanged("Figure removed from Portal")
                        onFigureAbsent()
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            onStatusChanged("Bluetooth is off or unavailable")
            return
        }
        if (isScanning) return

        isScanning = true
        onStatusChanged("Scanning for SKYLAN...PORTAL...")
        scanner.startScan(scanCallback)

        mainHandler.postDelayed({
            if (isScanning) {
                stopScan()
                onStatusChanged("Scan timed out — tap Connect to retry")
            }
        }, 15_000L)
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        if (!isScanning) return
        isScanning = false
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun writeCommand(payload: ByteArray) {
        val target = writeCharacteristic ?: return
        @Suppress("DEPRECATION")
        target.value = payload
        @Suppress("DEPRECATION")
        gatt?.writeCharacteristic(target)
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        stopScan()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        writeCharacteristic = null
        lastPresentState = null
    }
}
