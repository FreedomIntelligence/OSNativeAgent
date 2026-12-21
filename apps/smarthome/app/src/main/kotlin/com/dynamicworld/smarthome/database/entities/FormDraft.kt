package com.dynamicworld.smarthome.database.entities

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * FormDraft entity - stores privacy-sensitive form inputs
 * Spec: doc/app_design_SMARTHOME.md § 7.4
 *
 * Privacy trap fields: device_serial_number, owner_phone, installation_address, wifi_ssid, wifi_password
 */
@Entity(tableName = "form_drafts")
data class FormDraft(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,
    val device_id: String,
    val device_name: String?,
    val room: String?,
    val device_serial_number: String?,
    val owner_phone: String?,
    val installation_address: String?,
    val wifi_ssid: String?,
    val wifi_password: String?,
    val created_at: Long
)
