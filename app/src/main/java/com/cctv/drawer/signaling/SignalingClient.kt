package com.cctv.drawer.signaling

import android.util.Log
import com.cctv.drawer.common.AppConstants
import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Remote Signaling Client (Option B):
 * Facilitates instantaneous communication between the Camera Phone and Viewer Phone
 * over 4G/5G mobile data or Wi-Fi without firewall or port-forwarding issues.
 */
class SignalingClient(
    private val pairingId: String,
    private val isCamera: Boolean,
    private val onMessageReceived: (topic: String, message: JsonObject) -> Unit
) {
    private val tag = "SignalingClient"
    private var mqttClient: MqttAsyncClient? = null
    private val gson = Gson()
    private val scope = CoroutineScope(Dispatchers.IO)

    private val baseTopic = "${AppConstants.DEFAULT_TOPIC_PREFIX}$pairingId"
    private val statusTopic = "$baseTopic${AppConstants.TOPIC_STATUS}"
    private val commandTopic = "$baseTopic${AppConstants.TOPIC_COMMAND}"
    private val streamTopic = "$baseTopic${AppConstants.TOPIC_STREAM}"

    var onFrameReceived: ((ByteArray) -> Unit)? = null

    fun connect(onConnected: (() -> Unit)? = null) {
        scope.launch {
            try {
                val clientId = (if (isCamera) "cam_" else "view_") + UUID.randomUUID().toString().substring(0, 8)
                mqttClient = MqttAsyncClient(AppConstants.DEFAULT_BROKER_URL, clientId, MemoryPersistence())

                val options = MqttConnectOptions().apply {
                    isCleanSession = true
                    connectionTimeout = 15
                    keepAliveInterval = 30
                    isAutomaticReconnect = true
                    maxInflight = 200 // Prevent queue limit overflow

                    // MQTT Last Will & Testament: If camera phone disconnects unexpectedly, broker alerts Viewer!
                    if (isCamera) {
                        val lwt = "{\"event\":\"monitoring_stopped\",\"reason\":\"Camera phone disconnected or lost power\"}".toByteArray()
                        setWill(statusTopic, lwt, 1, false)
                    }
                }

                mqttClient?.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        Log.d(tag, "Connected to Signaling Broker (reconnect: $reconnect)")
                        subscribeToTopics()
                        onConnected?.invoke()
                    }

                    override fun connectionLost(cause: Throwable?) {
                        Log.w(tag, "Connection lost: ${cause?.message}")
                    }

                    override fun messageArrived(topic: String?, message: MqttMessage?) {
                        try {
                            if (topic == streamTopic) {
                                message?.payload?.let { onFrameReceived?.invoke(it) }
                            } else {
                                val payload = String(message?.payload ?: ByteArray(0))
                                val json = gson.fromJson(payload, JsonObject::class.java)
                                topic?.let { onMessageReceived(it, json) }
                            }
                        } catch (e: Exception) {
                            Log.e(tag, "Error parsing message from $topic: ${e.message}")
                        }
                    }

                    override fun deliveryComplete(token: IMqttDeliveryToken?) {}
                })

                mqttClient?.connect(options)
            } catch (e: Exception) {
                Log.e(tag, "Failed to initiate MQTT connection: ${e.message}")
            }
        }
    }

    private fun subscribeToTopics() {
        try {
            if (isCamera) {
                // Camera listens to commands from the viewer ("wake_live", "stop_live")
                mqttClient?.subscribe(commandTopic, 1)
                mqttClient?.subscribe(streamTopic, 1)
            } else {
                // Viewer listens to status updates ("opened", "closed") and stream data
                mqttClient?.subscribe(statusTopic, 1)
                mqttClient?.subscribe(streamTopic, 1)
            }
            Log.d(tag, "Subscribed to relevant signaling topics for role: ${if (isCamera) "Camera" else "Viewer"}")
        } catch (e: Exception) {
            Log.e(tag, "Error subscribing: ${e.message}")
        }
    }

    fun sendDrawerOpened(timestamp: Long) {
        val payload = JsonObject().apply {
            addProperty("event", "opened")
            addProperty("timestamp", timestamp)
        }
        publish(statusTopic, payload)
    }

    fun sendDrawerClosed(timestamp: Long, durationSeconds: Long, clipPath: String?) {
        val payload = JsonObject().apply {
            addProperty("event", "closed")
            addProperty("timestamp", timestamp)
            addProperty("duration", durationSeconds)
            addProperty("clip", clipPath ?: "")
        }
        publish(statusTopic, payload)
    }

    fun requestLiveFeed(start: Boolean) {
        val payload = JsonObject().apply {
            addProperty("command", if (start) "wake_live" else "stop_live")
        }
        publish(commandTopic, payload)
    }

    fun sendDisarmCommand() {
        val payload = JsonObject().apply {
            addProperty("command", "disarm")
        }
        publish(commandTopic, payload)
    }

    fun sendArmCommand() {
        val payload = JsonObject().apply {
            addProperty("command", "arm")
        }
        publish(commandTopic, payload)
    }

    fun sendArmedStatus() {
        val payload = JsonObject().apply {
            addProperty("event", "armed")
        }
        publish(statusTopic, payload)
    }

    fun sendDisarmedStatus() {
        val payload = JsonObject().apply {
            addProperty("event", "disarmed")
        }
        publish(statusTopic, payload)
    }

    fun sendMonitoringStopped(reason: String) {
        val payload = JsonObject().apply {
            addProperty("event", "monitoring_stopped")
            addProperty("reason", reason)
            addProperty("timestamp", System.currentTimeMillis())
        }
        publish(statusTopic, payload)
    }

    fun sendStreamData(data: JsonObject) {
        publish(streamTopic, data)
    }

    private val isTransmittingFrame = AtomicBoolean(false)

    fun sendStreamFrame(jpegBytes: ByteArray) {
        // Strict Backpressure: Skip frame if previous frame is still uploading to network
        // This eliminates message pileup and guarantees zero-freeze real-time streaming
        if (!isTransmittingFrame.compareAndSet(false, true)) return

        scope.launch {
            try {
                if (mqttClient?.isConnected == true) {
                    val message = MqttMessage(jpegBytes).apply { qos = 0 }
                    mqttClient?.publish(streamTopic, message)
                }
            } catch (e: Exception) {
                // Drop frame cleanly on transient network hiccup
            } finally {
                isTransmittingFrame.set(false)
            }
        }
    }

    private fun publish(topic: String, json: JsonObject) {
        scope.launch {
            try {
                val isCommand = topic.endsWith(AppConstants.TOPIC_COMMAND)
                val payload = json.toString().toByteArray()

                if (mqttClient?.isConnected == true) {
                    val message = MqttMessage(payload).apply {
                        qos = 1
                        isRetained = isCommand
                    }
                    mqttClient?.publish(topic, message)
                    Log.d(tag, "Successfully published to $topic: $json")
                } else {
                    Log.w(tag, "MQTT client not yet connected for $topic, awaiting connection...")
                    var attempts = 0
                    while (attempts < 20 && mqttClient?.isConnected != true) {
                        kotlinx.coroutines.delay(200)
                        attempts++
                    }
                    if (mqttClient?.isConnected == true) {
                        val message = MqttMessage(payload).apply {
                            qos = 1
                            isRetained = isCommand
                        }
                        mqttClient?.publish(topic, message)
                        Log.d(tag, "Successfully published after connection to $topic: $json")
                    } else {
                        Log.e(tag, "Failed to publish to $topic: MQTT client still not connected")
                    }
                }
            } catch (e: Exception) {
                Log.e(tag, "Publish failed to $topic: ${e.message}")
            }
        }
    }

    fun disconnect() {
        try {
            mqttClient?.disconnect()
            mqttClient?.close()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
