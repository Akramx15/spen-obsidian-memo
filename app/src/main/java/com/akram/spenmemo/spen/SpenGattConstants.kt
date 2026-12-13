package com.akram.spenmemo.spen

import java.util.UUID

/**
 * Samsung Galaxy S23 Ultra built-in S Pen BLE GATT protocol constants & IPC contract.
 */
object SpenGattConstants {

    // GATT Service & Characteristics (S23 Ultra built-in S Pen, 0xFD6C)
    val SERVICE_UUID: UUID = UUID.fromString("0000fd6c-0000-1000-8000-00805f9b34fb")
    val CHAR_BUTTON_EVENT: UUID = UUID.fromString("6c290d2e-1c03-aca1-ab48-a9b908bae79e")
    val CHAR_BATTERY_LEVEL: UUID = UUID.fromString("5a87b4ef-3bfa-76a8-e642-92933c31434f")
    val CHAR_BATTERY_LEVEL_RAW: UUID = UUID.fromString("5b87b4ef-3bfa-76a8-e642-92933c31435f")
    val CHAR_FIRMWARE_VERSION: UUID = UUID.fromString("a1a6932a-2f2e-1c03-2e1c-03ac2e1c03ac")
    val CHAR_MODE: UUID = UUID.fromString("aca1ab48-08ba-e79e-ab48-a9b9e6429293")
    val CHAR_CHARGE_STATUS: UUID = UUID.fromString("92933c31-41d8-bda6-3c31-434fab48a9b9")
    val DESC_CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // MODE characteristic command bytes (Samsung One UI low-power standby sequence)
    const val MODE_DEFAULT: Byte = 0x10
    const val MODE_SENSOR_ON: Byte = 0x04
    const val MODE_SENSOR_DEFAULT: Byte = 0x01
    const val MODE_STANDBY: Byte = 0x11
    const val MODE_CONNECTION_INTERVAL_AUTO: Byte = 0xFC.toByte()
    const val MODE_SENSOR_LOW_POWER_OFF: Byte = 0xF6.toByte()

    // App <-> KSU daemon IPC actions & extras
    const val ACTION_PEN_UNDOCKED = "com.akram.spenmemo.ACTION_PEN_UNDOCKED"
    const val ACTION_PEN_DOCKED = "com.akram.spenmemo.ACTION_PEN_DOCKED"
    const val ACTION_SCREEN_OFF = "com.akram.spenmemo.ACTION_SCREEN_OFF"
    const val ACTION_SCREEN_ON = "com.akram.spenmemo.ACTION_SCREEN_ON"
    const val ACTION_SYSTEM_KEY = "com.akram.spenmemo.ACTION_SYSTEM_KEY"
    const val ACTION_CONFIG_CHANGED = "com.akram.spenmemo.ACTION_SPEN_CONFIG_CHANGED"

    const val EXTRA_SPEN_MAC = "spen_mac"
    const val EXTRA_KEY_TOKEN = "key_token"

    // Structured log tags for QA verification & UID-authenticated KSU system-key bridge
    const val LOG_TAG_BLE = "SpenBle"
    const val LOG_TAG_ACTION = "SpenMemoAction"
}
