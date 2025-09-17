package com.bitchat.android.mesh

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.util.Log
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.model.RoutedPacket
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * BluetoothPacketBroadcaster — улучшенная версия:
 * - уменьшена задержка между фрагментами (FRAGMENT_DELAY_MS)
 * - добавлена параллельная отправка с ограничением (sendSemaphore)
 * - добавлен jitter при ретрансляции
 * - использован WRITE_TYPE_NO_RESPONSE для ускорения client->server write
 *
 * ВАЖНО: для kotlinx.coroutines.sync.Semaphore нужна версия kotlinx-coroutines-core >= 1.6.x.
 */

class BluetoothPacketBroadcaster(
    private val connectionScope: CoroutineScope,
    private val connectionTracker: BluetoothConnectionTracker,
    private val fragmentManager: FragmentManager?
) {

    companion object {
        private const val TAG = "BluetoothPacketBroadcaster"

        // Задержка перед очисткой «мертвых» соединений (мс)
        private const val CLEANUP_DELAY = 0L

        // Изменение: задержка между фрагментами (мс).
        // Было 200 — уменьшили до 20 для снижения лагов в голосе.
        private const val FRAGMENT_DELAY_MS = 0L

        // Новое: ограничение параллельных операций write/notify.
        // Помогает не перегружать BLE стек при множественных клиентских соединениях.
        private const val MAX_PARALLEL_WRITES = 10 //строго по череди

        // Новый: предел времени на одну операцию записи/notify (мс).
        private const val WRITE_TIMEOUT_MS = 200L
    }

    // Корутинный (неблокирующий) семафор — prefer this for coroutines.
    // Если у тебя старыe корутины — см. ниже примечание про java.util.concurrent.Semaphore.
    private val sendSemaphore = Semaphore(MAX_PARALLEL_WRITES)

    private data class BroadcastRequest(
        val routed: RoutedPacket,
        val gattServer: BluetoothGattServer?,
        val characteristic: BluetoothGattCharacteristic?
    )

    private val broadcasterScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @OptIn(kotlinx.coroutines.ObsoleteCoroutinesApi::class)
    private val broadcasterActor = broadcasterScope.actor<BroadcastRequest>(capacity = Channel.UNLIMITED) {
        Log.d(TAG, "🎭 Created packet broadcaster actor")
        try {
            for (request in channel) {
                broadcastSinglePacketInternal(request.routed, request.gattServer, request.characteristic)
            }
        } finally {
            Log.d(TAG, "🎭 Packet broadcaster actor terminated")
        }
    }

    /**
     * Основная точка входа — публикуем пакет.
     * Если пакет фрагментируется — отправляем фрагменты с небольшой задержкой между ними.
     */
    fun broadcastPacket(
        routed: RoutedPacket,
        gattServer: BluetoothGattServer?,
        characteristic: BluetoothGattCharacteristic?
    ) {
        val packet = routed.packet
        if (fragmentManager != null) {
            val fragments = fragmentManager.createFragments(packet)
            if (fragments.size > 1) {
                Log.d(TAG, "Fragmenting packet into ${fragments.size} fragments")
                connectionScope.launch {
                    fragments.forEach { fragment ->
                        broadcastSinglePacket(RoutedPacket(fragment), gattServer, characteristic)
                        // ⬇️ изменение: задержка между фрагментами уменьшена (мс)
                        delay(FRAGMENT_DELAY_MS)
                    }
                }
                return
            }
        }
        broadcastSinglePacket(routed, gattServer, characteristic)
    }

    /**
     * Отправляем запрос на обработку (сериализация входящих broadcast-запросов).
     */
    fun broadcastSinglePacket(
        routed: RoutedPacket,
        gattServer: BluetoothGattServer?,
        characteristic: BluetoothGattCharacteristic?
    ) {
        broadcasterScope.launch {
            try {
                broadcasterActor.send(BroadcastRequest(routed, gattServer, characteristic))
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send broadcast request to actor: ${e.message}")
                // fallback — если упал, обрабатываем напрямую
                broadcastSinglePacketInternal(routed, gattServer, characteristic)
            }
        }
    }

    /**
     * Внутренняя логика отправки: целенаправленная доставка (recipient) или broadcast.
     * Добавлен jitter для ретрансляций и параллельная отправка с семафором.
     */
    private suspend fun broadcastSinglePacketInternal(
        routed: RoutedPacket,
        gattServer: BluetoothGattServer?,
        characteristic: BluetoothGattCharacteristic?
    ) {
        val packet = routed.packet
        val data = packet.toBinaryData() ?: return

        // ⬇️ Новое: jitter при ретрансляции — предотвращает одновременные пересылки всеми узлами
        if (!routed.relayAddress.isNullOrEmpty()) {
            val jitter = Random.nextLong(5, 30)
            delay(jitter)
        }

        // Если пакет адресован конкретному получателю — попытаться доставить напрямую
        if (packet.recipientID != SpecialRecipients.BROADCAST) {
            val recipientID = packet.recipientID?.let { String(it).replace("\u0000", "").trim() } ?: ""

            val targetDevice = connectionTracker.getSubscribedDevices()
                .firstOrNull { connectionTracker.addressPeerMap[it.address] == recipientID }

            if (targetDevice != null) {
                Log.d(TAG, "Direct send to subscribed device ${targetDevice.address}")
                if (notifyDevice(targetDevice, data, gattServer, characteristic)) return
            }

            val targetDeviceConn = connectionTracker.getConnectedDevices().values
                .firstOrNull { connectionTracker.addressPeerMap[it.device.address] == recipientID }

            if (targetDeviceConn != null) {
                Log.d(TAG, "Direct send to connected device ${targetDeviceConn.device.address}")
                if (writeToDeviceConn(targetDeviceConn, data)) return
            }
        }

        // Иначе — broadcast всем связанным devices
        val subscribedDevices = connectionTracker.getSubscribedDevices()
        val connectedDevices = connectionTracker.getConnectedDevices()
        val senderID = String(packet.senderID).replace("\u0000", "")

        // ⬇️ Изменение: отправляем параллельно, но контролируем параллельность семафором
        coroutineScope {
            val jobs = mutableListOf<Deferred<Unit>>()

            // server -> client (notify)
            subscribedDevices.forEach { device ->
                if (device.address == routed.relayAddress) return@forEach
                if (connectionTracker.addressPeerMap[device.address] == senderID) return@forEach
                jobs += async { safeNotify(device, data, gattServer, characteristic) }
            }

            // client -> server (writeCharacteristic)
            connectedDevices.values.forEach { deviceConn ->
                if (deviceConn.isClient && deviceConn.gatt != null && deviceConn.characteristic != null) {
                    if (deviceConn.device.address == routed.relayAddress) return@forEach
                    if (connectionTracker.addressPeerMap[deviceConn.device.address] == senderID) return@forEach
                    jobs += async { safeWrite(deviceConn, data) }
                }
            }

            // ждём завершения всех задач (каждая задача ограничена своим таймаутом)
            jobs.awaitAll()
        }
    }

    /**
     * safeNotify — обёртка для notify (server->client).
     * Ограничивает параллельность и не даёт одной зависшей отправке блокировать всю очередь.
     */
    private suspend fun safeNotify(
        device: BluetoothDevice,
        data: ByteArray,
        gattServer: BluetoothGattServer?,
        characteristic: BluetoothGattCharacteristic?
    ) {
        // suspend-acquire (не блокирует поток)
        sendSemaphore.acquire()
        try {
            // выполняем notify с таймаутом - если зависание, выйдем
            withTimeoutOrNull(WRITE_TIMEOUT_MS) {
                notifyDevice(device, data, gattServer, characteristic)
            }
        } finally {
            sendSemaphore.release()
        }
    }

    /**
     * safeWrite — обёртка для записи в characteristic (client->server).
     * Также ограничение параллельности и таймаут.
     */
    private suspend fun safeWrite(
        conn: BluetoothConnectionTracker.DeviceConnection,
        data: ByteArray
    ) {
        sendSemaphore.acquire()
        try {
            withTimeoutOrNull(WRITE_TIMEOUT_MS) {
                writeToDeviceConn(conn, data)
            }
        } finally {
            sendSemaphore.release()
        }
    }

    /** server -> client notify */
    private fun notifyDevice(
        device: BluetoothDevice,
        data: ByteArray,
        gattServer: BluetoothGattServer?,
        characteristic: BluetoothGattCharacteristic?
    ): Boolean {
        return try {
            characteristic?.let { char ->
                char.value = data
                gattServer?.notifyCharacteristicChanged(device, char, false) ?: false
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "Error sending to server connection ${device.address}: ${e.message}")
            connectionScope.launch {
                delay(CLEANUP_DELAY)
                connectionTracker.removeSubscribedDevice(device)
                connectionTracker.addressPeerMap.remove(device.address)
            }
            false
        }
    }

    /** client -> server write */
    private fun writeToDeviceConn(
        deviceConn: BluetoothConnectionTracker.DeviceConnection,
        data: ByteArray
    ): Boolean {
        return try {
            deviceConn.characteristic?.let { char ->
                // ⬇️ Изменение: используем NO_RESPONSE для ускорения записи (нет ack)
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                char.value = data
                deviceConn.gatt?.writeCharacteristic(char) ?: false
            } ?: false
        } catch (e: Exception) {
            Log.w(TAG, "Error sending to client connection ${deviceConn.device.address}: ${e.message}")
            connectionScope.launch {
                delay(CLEANUP_DELAY)
                connectionTracker.cleanupDeviceConnection(deviceConn.device.address)
            }
            false
        }
    }

    fun getDebugInfo(): String {
        return buildString {
            appendLine("=== Packet Broadcaster Debug Info ===")
            appendLine("Broadcaster Scope Active: ${broadcasterScope.isActive}")
            appendLine("Actor Channel Closed: ${broadcasterActor.isClosedForSend}")
            appendLine("Connection Scope Active: ${connectionScope.isActive}")
        }
    }

    fun shutdown() {
        Log.d(TAG, "Shutting down BluetoothPacketBroadcaster actor")
        broadcasterActor.close()
        broadcasterScope.cancel()
        Log.d(TAG, "BluetoothPacketBroadcaster shutdown complete")
    }
}
