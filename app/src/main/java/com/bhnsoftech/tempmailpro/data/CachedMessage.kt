package com.bhnsoftech.tempmailpro.data

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * One inbox row kept on the device, so the last known mail is still visible when the provider or the
 * network is down. The pair (account, id) is unique: the same message is never stored twice.
 */
@Entity(tableName = "cached_messages", primaryKeys = ["account", "id"])
data class CachedMessage(
    @ColumnInfo(name = "account") val account: String,
    @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "senderName") val senderName: String,
    @ColumnInfo(name = "senderAddress") val senderAddress: String,
    @ColumnInfo(name = "subject") val subject: String,
    @ColumnInfo(name = "intro") val intro: String,
    @ColumnInfo(name = "seen") val seen: Boolean,
    @ColumnInfo(name = "hasAttachments") val hasAttachments: Boolean,
    @ColumnInfo(name = "createdAt") val createdAt: Long,
    @ColumnInfo(name = "cachedAt") val cachedAt: Long,
)
