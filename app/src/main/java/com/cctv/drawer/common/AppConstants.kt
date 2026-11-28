package com.cctv.drawer.common

object AppConstants {
    const val PREFS_NAME = "drawer_cctv_prefs"
    const val KEY_DEVICE_ROLE = "device_role" // "camera" or "viewer"
    const val KEY_PAIRING_ID = "pairing_id"
    const val KEY_SENSITIVITY = "sensor_sensitivity"
    const val KEY_SECURITY_PIN = "security_pin"

    // Cloud Storage (Telegram Unlimited Cloud)
    const val KEY_TELEGRAM_BOT_TOKEN = "telegram_bot_token"
    const val KEY_TELEGRAM_CHAT_ID = "telegram_chat_id"
    const val KEY_AUTO_DELETE_LOCAL = "auto_delete_local"

    const val ROLE_CAMERA = "camera"
    const val ROLE_VIEWER = "viewer"

    // Default public low-latency MQTT broker for remote signaling across 4G/Wi-Fi
    const val DEFAULT_BROKER_URL = "tcp://broker.emqx.io:1883"
    const val DEFAULT_TOPIC_PREFIX = "drawer_cctv/"

    // Topic Suffixes
    const val TOPIC_STATUS = "/status"        // "opened", "closed", "heartbeat"
    const val TOPIC_COMMAND = "/command"      // "wake_live", "stop_live"
    const val TOPIC_STREAM = "/stream"        // signaling data for WebRTC / live frames

    // GitHub Releases Repository for Auto-Updates
    const val GITHUB_REPO_OWNER = "NEEl181004"
    const val GITHUB_REPO_NAME = "CCTV"
    const val GITHUB_API_URL = "https://api.github.com/repos/NEEl181004/CCTV/releases/latest"

    // Actions & Notifications
    const val ACTION_START_MONITOR = "com.cctv.drawer.ACTION_START_MONITOR"
    const val ACTION_STOP_MONITOR = "com.cctv.drawer.ACTION_STOP_MONITOR"
    const val NOTIFICATION_CHANNEL_MONITOR = "drawer_monitor_channel"
    const val NOTIFICATION_CHANNEL_ALERTS = "drawer_alerts_channel"
}
