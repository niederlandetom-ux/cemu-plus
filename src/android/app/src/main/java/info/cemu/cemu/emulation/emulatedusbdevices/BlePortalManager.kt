package info.cemu.cemu.portal

import android.Manifest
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
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import java.util.UUID

@SuppressLint("MissingPermission")
class BlePortalManager(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit = {},
    private val onOccupancyChanged: (slotIndex: Int, present: Boolean, rawPayload: ByteArray) -> Unit = { _, _, _ -> }
) {
    companion object {
        private const val TAG = "BlePortalManager"

        val PORTAL_SERVICE_UUID: UUID = UUID.fromString("533e1530-3abe-f33f-cd00-594e8b0a8ea3")
        val PORTAL_NOTIFY_UUID: UUID = UUID.fromString("533e1542-3abe-f33f-cd00-594e8b0a8ea3")
        val PORTAL_WRITE_UUID: UUID = UUID.fromString("533e1543-3abe-f33f-cd00-594e8b0a8ea3")
        val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val CONNECT_TIMEOUT_MS = 8_000L
        private const val MAX_CONNECT_RETRIES = 3
        private const val RETRY_DELAY_MS = 700L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager?.adapter
    private val scanner get() = bluetoothAdapter?.bluetoothLeScanner

    private var bluetoothGatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var targetDevice: BluetoothDevice? = null

    @Volatile
    private var isScanning = false
    private var isConnecting = false
    private var isConnected = false
    private var connectAttempts = 0
    private var lastKnownAddress: String? = null

    private val scanTimeoutRunnable = Runnable {
        if (isScanning && !isConnecting && !isConnected) {
            stopScanInternal()
            onStatusChanged("BLE scan timed out — tap scan to retry")
        }
    }

    private val connectTimeoutRunnable = Runnable {
        if (isConnecting && !isConnected) {
            Log.w(TAG, "Connection attempt timed out")
            scheduleRetry("Connection timed out on Android 15, retrying...")
        }
    }

    private val retryRunnable = Runnable {
        val device = targetDevice
        if (device != null && !isConnected && connectAttempts < MAX_CONNECT_RETRIES) {
            startGattConnect(device)
        } else if (!isConnected) {
            isConnecting = false
            onStatusChanged("Could not connect to BLE portal after retries")
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: List<ScanResult>) {
            for (result in results) {
                if (handleScanResult(result)) break
            }
        }

        override fun onScanFailed(errorCode: Int) {
            mainHandler.post {
                stopScanInternal()
                isConnecting = false
                onStatusChanged("BLE scan failed (code $errorCode)")
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.removeCallbacks(connectTimeoutRunnable)

            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                isConnecting = false
                isConnected = true
                connectAttempts = 0
                bluetoothGatt = gatt
                lastKnownAddress = gatt.device?.address

                mainHandler.post {
                    onStatusChanged("Connected to ${gatt.device?.name ?: gatt.device?.address} — discovering services...")
                    gatt.discoverServices()
                }
            } else {
                val wasConnected = isConnected
                isConnecting = false
                isConnected = false
                closeGattQuietly(gatt)

                mainHandler.post {
                    if (wasConnected) {
                        onStatusChanged("Portal disconnected — reconnecting...")
                        targetDevice?.let {
                            connectAttempts = 0
                            startGattConnect(it)
                        }
                    } else if (targetDevice != null) {
                        scheduleRetry("GATT state $status / $newState, retrying...")
                    } else {
                        onStatusChanged("Portal disconnected")
                    }
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                mainHandler.post {
                    scheduleRetry("Service discovery failed ($status), retrying...")
                }
                return
            }

            val service = gatt.getService(PORTAL_SERVICE_UUID)
            if (service == null) {
                Log.w(TAG, "Portal service $PORTAL_SERVICE_UUID not found")
                closeGattQuietly(gatt)
                isConnected = false
                mainHandler.post {
                    onStatusChanged("Connected device is missing Portal service")
                }
                return
            }

            writeCharacteristic = service.getCharacteristic(PORTAL_WRITE_UUID)
            val notifyCharacteristic = service.getCharacteristic(PORTAL_NOTIFY_UUID)

            if (notifyCharacteristic != null) {
                enableNotifications(gatt, notifyCharacteristic)
            } else {
                mainHandler.post {
                    onStatusChanged("Portal ready (notify characteristic missing)")
                }
            }
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) {
            if (descriptor.uuid == CCCD_UUID) {
                mainHandler.post {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        onStatusChanged("Skylanders BLE Portal ready")
                    } else {
                        onStatusChanged("Portal connected (notification setup status $status)")
                    }
                }
            }
        }

        @Deprecated("Deprecated in Android 13")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (characteristic.uuid == PORTAL_NOTIFY_UUID) {
                @Suppress("DEPRECATION")
                parsePortalPacket(characteristic.value ?: return)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (characteristic.uuid == PORTAL_NOTIFY_UUID) {
                parsePortalPacket(value)
            }
        }
    }

    fun hasRequiredPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val scanOk = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
            val connectOk = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
            return scanOk && connectOk
        }
        val fineLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarseLoc = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fineLoc || coarseLoc
    }

    fun startScan() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)

        if (!hasRequiredPermissions()) {
            onStatusChanged("Grant Nearby devices permission in Android settings")
            return
        }
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            onStatusChanged("Turn on Bluetooth first")
            return
        }

        val leScanner = scanner
        if (leScanner == null) {
            onStatusChanged("Bluetooth LE scanner unavailable")
            return
        }

        disconnect()
        connectAttempts = 0
        isConnecting = false
        isConnected = false
        targetDevice = null
        isScanning = true

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
            .setReportDelay(0L)
            .build()

        onStatusChanged("Scanning for Skylander BLE Portal...")
        try {
            leScanner.startScan(null, settings, scanCallback)
            mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS)
        } catch (ex: Exception) {
            isScanning = false
            onStatusChanged("Failed to start BLE scan: ${ex.message}")
        }
    }

    fun stopScan() {
        mainHandler.removeCallbacks(scanTimeoutRunnable)
        stopScanInternal()
    }

    fun disconnect() {
        stopScan()
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        targetDevice = null
        isConnecting = false
        isConnected = false
        writeCharacteristic = null
        bluetoothGatt?.let {
            closeGattQuietly(it)
            bluetoothGatt = null
        }
    }

    fun writePortalCommand(payload: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        val charac = writeCharacteristic ?: return false
        if (!isConnected) return false

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(
                    charac,
                    payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                ) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                charac.value = payload
                @Suppress("DEPRECATION")
                charac.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(charac)
            }
        } catch (ex: Exception) {
            Log.e(TAG, "Failed writing to portal", ex)
            false
        }
    }

    private fun handleScanResult(result: ScanResult): Boolean {
        if (!isScanning || isConnecting || isConnected) return false

        val device = result.device ?: return false
        val name = (device.name ?: result.scanRecord?.deviceName).orEmpty()
        val hasService = result.scanRecord?.serviceUuids?.any { it.uuid == PORTAL_SERVICE_UUID } == true
        val matchesName = name.contains("SKYLAN", ignoreCase = true) ||
            name.contains("PORTAL", ignoreCase = true)
        val matchesLastAddress = lastKnownAddress != null && device.address.equals(lastKnownAddress, ignoreCase = true)

        if (!hasService && !matchesName && !matchesLastAddress) {
            return false
        }

        mainHandler.post {
            if (!isScanning || isConnecting || isConnected) return@post
            stopScanInternal()
            mainHandler.removeCallbacks(scanTimeoutRunnable)
            targetDevice = device
            connectAttempts = 0
            startGattConnect(device)
        }
        return true
    }

    private fun startGattConnect(device: BluetoothDevice) {
        mainHandler.removeCallbacks(connectTimeoutRunnable)
        mainHandler.removeCallbacks(retryRunnable)

        connectAttempts += 1
        isConnecting = true
        isConnected = false

        val label = device.name?.takeIf { it.isNotBlank() } ?: device.address
        onStatusChanged("Connecting to $label (attempt $connectAttempts/$MAX_CONNECT_RETRIES)...")

        bluetoothGatt?.let {
            closeGattQuietly(it)
            bluetoothGatt = null
        }

        val gatt = device.connectGatt(
            context,
            false,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE
        )

        if (gatt == null) {
            scheduleRetry("connectGatt returned null, retrying...")
            return
        }

        bluetoothGatt = gatt
        mainHandler.postDelayed(connectTimeoutRunnable, CONNECT_TIMEOUT_MS)
    }

    private fun scheduleRetry(message: String) {
        mainHandler.removeCallbacks(retryRunnable)
        mainHandler.removeCallbacks(connectTimeoutRunnable)

        if (connectAttempts < MAX_CONNECT_RETRIES && targetDevice != null && !isConnected) {
            onStatusChanged(message)
            mainHandler.postDelayed(retryRunnable, RETRY_DELAY_MS)
        } else {
            isConnecting = false
            onStatusChanged("BLE connection failed after $connectAttempts attempts")
        }
    }

    private fun enableNotifications(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic
    ) {
        val localEnabled = gatt.setCharacteristicNotification(characteristic, true)
        if (!localEnabled) {
            Log.w(TAG, "setCharacteristicNotification returned false")
        }

        val descriptor = characteristic.getDescriptor(CCCD_UUID)
        if (descriptor == null) {
            mainHandler.post {
                onStatusChanged("Skylanders BLE Portal connected (no CCCD descriptor)")
            }
            return
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        } catch (ex: Exception) {
            Log.e(TAG, "Failed writing CCCD descriptor", ex)
            mainHandler.post {
                onStatusChanged("Portal connected (CCCD write error)")
            }
        }
    }

    private fun parsePortalPacket(payload: ByteArray) {
        if (payload.size < 3) return
        val occupancyByte = payload[2].toInt() and 0xFF
        val present = (occupancyByte and 0x04) != 0 || occupancyByte == 0x04
        val slotIndex = 0
        mainHandler.post {
            onOccupancyChanged(slotIndex, present, payload)
        }
    }

    private fun stopScanInternal() {
        if (!isScanning) return
        isScanning = false
        try {
            scanner?.stopScan(scanCallback)
        } catch (ex: Exception) {
            Log.w(TAG, "stopScan error", ex)
        }
    }

    private fun closeGattQuietly(gatt: BluetoothGatt) {
        try {
            gatt.disconnect()
        } catch (_: Exception) {
        }
        try {
            gatt.close()
        } catch (_: Exception) {
        }
    }
}
