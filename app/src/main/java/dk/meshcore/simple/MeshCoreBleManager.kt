package dk.meshcore.simple

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentLinkedQueue

data class ScannedDevice(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice
)

enum class ConnectionState {
    DISCONNECTED, SCANNING, CONNECTING, CONNECTED
}

@SuppressLint("MissingPermission")
class MeshCoreBleManager(private val context: Context) {

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var gatt: BluetoothGatt? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private var txChar: BluetoothGattCharacteristic? = null

    private val writeQueue = ConcurrentLinkedQueue<ByteArray>()
    @Volatile private var isWriting = false
    private val incomingFrames = Channel<MeshFrame>(Channel.UNLIMITED)

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _scannedDevices = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val scannedDevices: StateFlow<List<ScannedDevice>> = _scannedDevices.asStateFlow()

    private val _nodeName = MutableStateFlow("Ikke forbundet")
    val nodeName: StateFlow<String> = _nodeName.asStateFlow()

    private val _statusText = MutableStateFlow("Klar til at søge efter T1000-E")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _contacts = MutableStateFlow<List<MeshContact>>(emptyList())
    val contacts: StateFlow<List<MeshContact>> = _contacts.asStateFlow()

    private val _channels = MutableStateFlow<List<MeshChannel>>(listOf(MeshChannel(0, "Public")))
    val channels: StateFlow<List<MeshChannel>> = _channels.asStateFlow()

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val tempContacts = mutableListOf<MeshContact>()
    private var maxChannels = 8

    init {
        scope.launch {
            for (frame in incomingFrames) {
                handleFrame(frame)
            }
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val dev = result.device ?: return
            val name = result.scanRecord?.deviceName ?: dev.name ?: return
            val hasMeshUuid = result.scanRecord?.serviceUuids?.any { it.uuid == MeshCoreUuid.SERVICE_UUID } == true
            val looksLikeMeshCore = name.contains("MeshCore", ignoreCase = true) ||
                    name.contains("T1000", ignoreCase = true) ||
                    name.contains("Whisper", ignoreCase = true) ||
                    hasMeshUuid

            if (!looksLikeMeshCore) return

            _scannedDevices.update { current ->
                val filtered = current.filterNot { it.address == dev.address }
                (filtered + ScannedDevice(name, dev.address, result.rssi, dev)).sortedByDescending { it.rssi }
            }
        }
    }

    fun startScan() {
        val scanner = bluetoothAdapter?.bluetoothLeScanner
        if (scanner == null) {
            _statusText.value = "Bluetooth er slukket"
            return
        }
        _scannedDevices.value = emptyList()
        _connectionState.value = ConnectionState.SCANNING
        _statusText.value = "Søger efter MeshCore-enheder..."
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        scanner.startScan(null, settings, scanCallback)
    }

    fun stopScan() {
        bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        if (_connectionState.value == ConnectionState.SCANNING) {
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }

    fun connect(device: BluetoothDevice) {
        stopScan()
        disconnect()
        _connectionState.value = ConnectionState.CONNECTING
        _statusText.value = "Forbinder til ${device.name ?: device.address}..."
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    fun disconnect() {
        writeQueue.clear()
        isWriting = false
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        rxChar = null
        txChar = null
        _connectionState.value = ConnectionState.DISCONNECTED
        _statusText.value = "Afbrudt"
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                _statusText.value = "Forbundet – klargør BLE..."
                g.requestMtu(185)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                _connectionState.value = ConnectionState.DISCONNECTED
                _statusText.value = "Forbindelse mistet"
                writeQueue.clear()
                isWriting = false
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(MeshCoreUuid.SERVICE_UUID)
            if (service == null) {
                _statusText.value = "Ikke en MeshCore Companion-enhed"
                disconnect()
                return
            }
            rxChar = service.getCharacteristic(MeshCoreUuid.RX_CHAR_UUID)
            txChar = service.getCharacteristic(MeshCoreUuid.TX_CHAR_UUID)

            val tx = txChar ?: return
            g.setCharacteristicNotification(tx, true)
            val descriptor = tx.getDescriptor(MeshCoreUuid.CCCD_UUID)
            if (descriptor != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION")
                    descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    g.writeDescriptor(descriptor)
                }
            } else {
                onReadyToInit()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == MeshCoreUuid.CCCD_UUID) {
                onReadyToInit()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            isWriting = false
            drainWriteQueue()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == MeshCoreUuid.TX_CHAR_UUID) {
                @Suppress("DEPRECATION")
                val bytes = characteristic.value ?: return
                incomingFrames.trySend(MeshCoreCodec.parseFrame(bytes))
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == MeshCoreUuid.TX_CHAR_UUID) {
                incomingFrames.trySend(MeshCoreCodec.parseFrame(value))
            }
        }
    }

    private fun onReadyToInit() {
        _connectionState.value = ConnectionState.CONNECTED
        _statusText.value = "Synkroniserer med T1000-E..."
        scope.launch {
            enqueueCommand(MeshCoreCodec.buildDeviceQuery())
            delay(150)
            enqueueCommand(MeshCoreCodec.buildAppStart())
            delay(150)
            enqueueCommand(MeshCoreCodec.buildSetDeviceTime())
            delay(150)
            enqueueCommand(MeshCoreCodec.buildGetContacts())
            delay(250)
            for (i in 0 until 4) {
                enqueueCommand(MeshCoreCodec.buildGetChannel(i))
                delay(120)
            }
            enqueueCommand(MeshCoreCodec.buildSyncNextMessage())
        }
    }

    private fun enqueueCommand(bytes: ByteArray) {
        writeQueue.add(bytes)
        drainWriteQueue()
    }

    @Synchronized
    private fun drainWriteQueue() {
        if (isWriting) return
        val g = gatt ?: return
        val rx = rxChar ?: return
        val next = writeQueue.poll() ?: return
        isWriting = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(rx, next, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            @Suppress("DEPRECATION")
            rx.value = next
            @Suppress("DEPRECATION")
            rx.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            @Suppress("DEPRECATION")
            g.writeCharacteristic(rx)
        }
    }

    private fun handleFrame(frame: MeshFrame) {
        when (frame) {
            is MeshFrame.DeviceInfo -> {
                maxChannels = frame.maxChannels
            }
            is MeshFrame.SelfInfo -> {
                _nodeName.value = frame.nodeName
                _statusText.value = "Online (${frame.nodeName})"
            }
            is MeshFrame.ContactsStart -> {
                tempContacts.clear()
            }
            is MeshFrame.Contact -> {
                if (frame.contact.type == 1) { // Type 1 = Chat/Companion node
                    tempContacts.add(frame.contact)
                }
            }
            is MeshFrame.ContactsEnd -> {
                _contacts.value = tempContacts.toList()
            }
            is MeshFrame.ChannelInfo -> {
                if (frame.name.isNotBlank() || frame.index == 0) {
                    val label = frame.name.ifBlank { "Public" }
                    _channels.update { list ->
                        (list.filterNot { it.index == frame.index } + MeshChannel(frame.index, label))
                            .sortedBy { it.index }
                    }
                }
            }
            is MeshFrame.ChannelMsg -> {
                val parts = frame.text.split(": ", limit = 2)
                val sender = if (parts.size == 2) parts[0] else "Ukendt"
                val body = if (parts.size == 2) parts[1] else frame.text
                addIncomingMessage(
                    ChatMessage(
                        threadId = "ch_${frame.channelIndex}",
                        senderName = sender,
                        text = body,
                        timestampSec = frame.timestampSec,
                        isOutgoing = false,
                        snr = frame.snr
                    )
                )
                enqueueCommand(MeshCoreCodec.buildSyncNextMessage())
            }
            is MeshFrame.ContactMsg -> {
                val contact = _contacts.value.find { it.matchesPrefix(frame.senderPrefix) }
                val senderName = contact?.name ?: frame.senderPrefix.joinToString("") { "%02X".format(it) }
                val prefixHex = contact?.prefixHex ?: frame.senderPrefix.joinToString("") { "%02x".format(it) }
                addIncomingMessage(
                    ChatMessage(
                        threadId = "dm_$prefixHex",
                        senderName = senderName,
                        text = frame.text,
                        timestampSec = frame.timestampSec,
                        isOutgoing = false,
                        snr = frame.snr
                    )
                )
                enqueueCommand(MeshCoreCodec.buildSyncNextMessage())
            }
            is MeshFrame.PushMsgWaiting -> {
                enqueueCommand(MeshCoreCodec.buildSyncNextMessage())
            }
            is MeshFrame.PushAdvert -> {
                enqueueCommand(MeshCoreCodec.buildGetContacts())
            }
            is MeshFrame.NoMoreMessages -> {
                // Køen er tømt
            }
            else -> Unit
        }
    }

    private fun addIncomingMessage(msg: ChatMessage) {
        _messages.update { it + msg }
    }

    fun sendChannelMessage(channelIndex: Int, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        enqueueCommand(MeshCoreCodec.buildSendChannelText(channelIndex, clean))
        _messages.update {
            it + ChatMessage(
                threadId = "ch_$channelIndex",
                senderName = _nodeName.value,
                text = clean,
                timestampSec = System.currentTimeMillis() / 1000L,
                isOutgoing = true
            )
        }
    }

    fun sendDirectMessage(contact: MeshContact, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        enqueueCommand(MeshCoreCodec.buildSendDirectText(contact.pubKey, clean))
        _messages.update {
            it + ChatMessage(
                threadId = "dm_${contact.prefixHex}",
                senderName = _nodeName.value,
                text = clean,
                timestampSec = System.currentTimeMillis() / 1000L,
                isOutgoing = true
            )
        }
    }

    fun sendFloodAdvert() {
        enqueueCommand(MeshCoreCodec.buildSendSelfAdvert(flood = true))
        _statusText.value = "Sendte Advert til netværket"
    }

    fun refreshAll() {
        enqueueCommand(MeshCoreCodec.buildGetContacts())
        enqueueCommand(MeshCoreCodec.buildSyncNextMessage())
    }
}
