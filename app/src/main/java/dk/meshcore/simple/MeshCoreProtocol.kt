package dk.meshcore.simple

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object MeshCoreUuid {
    val SERVICE_UUID: UUID = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E")
    val RX_CHAR_UUID: UUID = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E") // App -> Radio
    val TX_CHAR_UUID: UUID = UUID.fromString("6E400003-B5A3-F393-E0A9-E50E24DCCA9E") // Radio -> App
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

data class MeshContact(
    val pubKey: ByteArray,
    val type: Int,
    val name: String
) {
    val prefixHex: String
        get() = pubKey.take(6).joinToString("") { "%02x".format(it) }

    fun matchesPrefix(prefix6: ByteArray): Boolean {
        if (pubKey.size < 6 || prefix6.size < 6) return false
        for (i in 0 until 6) {
            if (pubKey[i] != prefix6[i]) return false
        }
        return true
    }
}

data class MeshChannel(
    val index: Int,
    val name: String
)

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val threadId: String, // "ch_0" eller "dm_<prefixHex>"
    val senderName: String,
    val text: String,
    val timestampSec: Long,
    val isOutgoing: Boolean,
    val snr: Float? = null
)

sealed class MeshFrame {
    data object Ok : MeshFrame()
    data class Error(val code: Int) : MeshFrame()
    data object ContactsStart : MeshFrame()
    data class Contact(val contact: MeshContact) : MeshFrame()
    data object ContactsEnd : MeshFrame()
    data class SelfInfo(val nodeName: String) : MeshFrame()
    data class Sent(val expectedAck: Int, val estTimeoutMs: Int) : MeshFrame()
    data class ContactMsg(
        val senderPrefix: ByteArray,
        val textType: Int,
        val timestampSec: Long,
        val text: String,
        val snr: Float? = null
    ) : MeshFrame()
    data class ChannelMsg(
        val channelIndex: Int,
        val textType: Int,
        val timestampSec: Long,
        val text: String,
        val snr: Float? = null
    ) : MeshFrame()
    data object NoMoreMessages : MeshFrame()
    data class DeviceInfo(val fwVer: Int, val maxChannels: Int) : MeshFrame()
    data class ChannelInfo(val index: Int, val name: String) : MeshFrame()
    data object PushAdvert : MeshFrame()
    data object PushMsgWaiting : MeshFrame()
    data class Unknown(val code: Int) : MeshFrame()
}

object MeshCoreCodec {
    // Commands (App -> Firmware)
    const val CMD_APP_START: Byte = 0x01
    const val CMD_SEND_TXT_MSG: Byte = 0x02
    const val CMD_SEND_CHANNEL_TXT_MSG: Byte = 0x03
    const val CMD_GET_CONTACTS: Byte = 0x04
    const val CMD_SET_DEVICE_TIME: Byte = 0x06
    const val CMD_SEND_SELF_ADVERT: Byte = 0x07
    const val CMD_SYNC_NEXT_MESSAGE: Byte = 0x0A
    const val CMD_DEVICE_QUERY: Byte = 0x16
    const val CMD_GET_CHANNEL: Byte = 0x1F

    // Responses & Push (Firmware -> App)
    const val RESP_OK = 0x00
    const val RESP_ERR = 0x01
    const val RESP_CONTACTS_START = 0x02
    const val RESP_CONTACT = 0x03
    const val RESP_END_OF_CONTACTS = 0x04
    const val RESP_SELF_INFO = 0x05
    const val RESP_SENT = 0x06
    const val RESP_CONTACT_MSG_RECV = 0x07
    const val RESP_CHANNEL_MSG_RECV = 0x08
    const val RESP_NO_MORE_MESSAGES = 0x0A
    const val RESP_DEVICE_INFO = 0x0D
    const val RESP_CONTACT_MSG_RECV_V3 = 0x10
    const val RESP_CHANNEL_MSG_RECV_V3 = 0x11
    const val RESP_CHANNEL_INFO = 0x12

    const val PUSH_ADVERT = 0x80
    const val PUSH_PATH_UPDATED = 0x81
    const val PUSH_MSG_WAITING = 0x83
    const val PUSH_NEW_ADVERT = 0x8A

    fun buildDeviceQuery(): ByteArray = byteArrayOf(CMD_DEVICE_QUERY, 0x03)

    fun buildAppStart(appName: String = "MeshCoreDK"): ByteArray {
        val nameBytes = appName.toByteArray(Charsets.UTF_8)
        val buf = ByteBuffer.allocate(8 + nameBytes.size)
        buf.put(CMD_APP_START)
        buf.put(ByteArray(7)) // 1 byte version + 6 reserved
        buf.put(nameBytes)
        return buf.array()
    }

    fun buildSetDeviceTime(unixSeconds: Long = System.currentTimeMillis() / 1000L): ByteArray {
        val buf = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(CMD_SET_DEVICE_TIME)
        buf.putInt(unixSeconds.toInt())
        return buf.array()
    }

    fun buildGetContacts(): ByteArray = byteArrayOf(CMD_GET_CONTACTS)

    fun buildGetChannel(index: Int): ByteArray = byteArrayOf(CMD_GET_CHANNEL, index.toByte())

    fun buildSyncNextMessage(): ByteArray = byteArrayOf(CMD_SYNC_NEXT_MESSAGE)

    fun buildSendSelfAdvert(flood: Boolean = true): ByteArray =
        byteArrayOf(CMD_SEND_SELF_ADVERT, if (flood) 0x01 else 0x00)

    fun buildSendChannelText(channelIndex: Int, text: String): ByteArray {
        val textBytes = text.take(133).toByteArray(Charsets.UTF_8)
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        val buf = ByteBuffer.allocate(7 + textBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(CMD_SEND_CHANNEL_TXT_MSG)
        buf.put(0x00) // txt_type = plain
        buf.put(channelIndex.toByte())
        buf.putInt(nowSec)
        buf.put(textBytes)
        return buf.array()
    }

    fun buildSendDirectText(recipientPubKey: ByteArray, text: String, attempt: Int = 0): ByteArray {
        val textBytes = text.take(133).toByteArray(Charsets.UTF_8)
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        val buf = ByteBuffer.allocate(13 + textBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(CMD_SEND_TXT_MSG)
        buf.put(0x00) // txt_type = plain
        buf.put(attempt.toByte())
        buf.putInt(nowSec)
        buf.put(recipientPubKey.copyOfRange(0, 6))
        buf.put(textBytes)
        return buf.array()
    }

    fun parseFrame(data: ByteArray): MeshFrame {
        if (data.isEmpty()) return MeshFrame.Unknown(-1)
        val code = data[0].toInt() and 0xFF
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        return when (code) {
            RESP_OK -> MeshFrame.Ok
            RESP_ERR -> MeshFrame.Error(if (data.size > 1) data[1].toInt() and 0xFF else -1)
            RESP_CONTACTS_START -> MeshFrame.ContactsStart
            RESP_END_OF_CONTACTS -> MeshFrame.ContactsEnd

            RESP_CONTACT -> {
                // [0]=0x03, [1..32]=pubKey(32), [33]=type, [34]=flags, [35]=pathLen, [36..99]=path(64), [100..131]=name(32)
                if (data.size >= 132) {
                    val pubKey = data.copyOfRange(1, 33)
                    val type = data[33].toInt() and 0xFF
                    val nameBytes = data.copyOfRange(100, 132)
                    val nullIdx = nameBytes.indexOf(0.toByte()).let { if (it == -1) nameBytes.size else it }
                    val name = String(nameBytes, 0, nullIdx, Charsets.UTF_8).trim().ifEmpty {
                        "Node-${pubKey.take(3).joinToString("") { "%02X".format(it) }}"
                    }
                    MeshFrame.Contact(MeshContact(pubKey, type, name))
                } else {
                    MeshFrame.Unknown(code)
                }
            }

            RESP_SELF_INFO -> {
                // [0]=0x05, [1]=type, [2]=txPower, [3]=maxTxPower, [4..35]=pubKey(32), [36..39]=lat, [40..43]=lon, [44..47]=reserved, [48..51]=freq, [52..55]=bw, [56]=sf, [57]=cr, [58+]=name
                val name = if (data.size > 58) {
                    readNullTermString(data, 58)
                } else {
                    "Min T1000-E"
                }
                MeshFrame.SelfInfo(name.ifEmpty { "Min T1000-E" })
            }

            RESP_DEVICE_INFO -> {
                val fwVer = if (data.size > 1) data[1].toInt() and 0xFF else 1
                val maxCh = if (data.size > 3) (data[3].toInt() and 0xFF).coerceIn(1, 16) else 8
                MeshFrame.DeviceInfo(fwVer, maxCh)
            }

            RESP_CHANNEL_INFO -> {
                // [0]=0x12, [1]=idx, [2..33]=name(32), [34..49]=secret(16)
                if (data.size >= 34) {
                    val idx = data[1].toInt() and 0xFF
                    val name = readNullTermString(data.copyOfRange(2, 34), 0)
                    MeshFrame.ChannelInfo(idx, name)
                } else {
                    MeshFrame.Unknown(code)
                }
            }

            RESP_SENT -> {
                val ack = if (data.size >= 5) buf.getInt(1) else 0
                val timeout = if (data.size >= 9) buf.getInt(5) else 5000
                MeshFrame.Sent(ack, timeout)
            }

            RESP_CONTACT_MSG_RECV -> {
                // [0]=0x07, [1..6]=prefix(6), [7]=pathLen, [8]=txtType, [9..12]=ts(4), [13+]=text
                if (data.size >= 13) {
                    val prefix = data.copyOfRange(1, 7)
                    val txtType = data[8].toInt() and 0xFF
                    val ts = buf.getInt(9).toLong() and 0xFFFFFFFFL
                    val textOffset = if (txtType == 2 && data.size >= 17) 17 else 13
                    val text = String(data, textOffset, data.size - textOffset, Charsets.UTF_8).trimEnd('\u0000')
                    MeshFrame.ContactMsg(prefix, txtType, ts, text)
                } else MeshFrame.Unknown(code)
            }

            RESP_CONTACT_MSG_RECV_V3 -> {
                // [0]=0x10, [1]=snr*4, [2..3]=res, [4..9]=prefix(6), [10]=pathLen, [11]=txtType, [12..15]=ts(4), [16+]=text
                if (data.size >= 16) {
                    val snr = data[1].toInt() / 4.0f
                    val prefix = data.copyOfRange(4, 10)
                    val txtType = data[11].toInt() and 0xFF
                    val ts = buf.getInt(12).toLong() and 0xFFFFFFFFL
                    val textOffset = if (txtType == 2 && data.size >= 20) 20 else 16
                    val text = String(data, textOffset, data.size - textOffset, Charsets.UTF_8).trimEnd('\u0000')
                    MeshFrame.ContactMsg(prefix, txtType, ts, text, snr)
                } else MeshFrame.Unknown(code)
            }

            RESP_CHANNEL_MSG_RECV -> {
                // [0]=0x08, [1]=chIdx, [2]=pathLen, [3]=txtType, [4..7]=ts(4), [8+]=text
                if (data.size >= 8) {
                    val chIdx = data[1].toInt() and 0xFF
                    val txtType = data[3].toInt() and 0xFF
                    val ts = buf.getInt(4).toLong() and 0xFFFFFFFFL
                    val textOffset = if (txtType == 2 && data.size >= 12) 12 else 8
                    val text = String(data, textOffset, data.size - textOffset, Charsets.UTF_8).trimEnd('\u0000')
                    MeshFrame.ChannelMsg(chIdx, txtType, ts, text)
                } else MeshFrame.Unknown(code)
            }

            RESP_CHANNEL_MSG_RECV_V3 -> {
                // [0]=0x11, [1]=snr*4, [2..3]=res, [4]=chIdx, [5]=pathLen, [6]=txtType, [7..10]=ts(4), [11+]=text
                if (data.size >= 11) {
                    val snr = data[1].toInt() / 4.0f
                    val chIdx = data[4].toInt() and 0xFF
                    val txtType = data[6].toInt() and 0xFF
                    val ts = buf.getInt(7).toLong() and 0xFFFFFFFFL
                    val textOffset = if (txtType == 2 && data.size >= 15) 15 else 11
                    val text = String(data, textOffset, data.size - textOffset, Charsets.UTF_8).trimEnd('\u0000')
                    MeshFrame.ChannelMsg(chIdx, txtType, ts, text, snr)
                } else MeshFrame.Unknown(code)
            }

            RESP_NO_MORE_MESSAGES -> MeshFrame.NoMoreMessages
            PUSH_ADVERT, PUSH_PATH_UPDATED, PUSH_NEW_ADVERT -> MeshFrame.PushAdvert
            PUSH_MSG_WAITING -> MeshFrame.PushMsgWaiting
            else -> MeshFrame.Unknown(code)
        }
    }

    private fun readNullTermString(bytes: ByteArray, offset: Int): String {
        if (offset >= bytes.size) return ""
        var end = offset
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        return String(bytes, offset, end - offset, Charsets.UTF_8).trim()
    }
}
