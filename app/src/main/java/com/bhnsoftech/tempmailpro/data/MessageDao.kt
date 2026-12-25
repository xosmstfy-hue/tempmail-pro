package com.bhnsoftech.tempmailpro.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface MessageDao {
    @Query("SELECT * FROM cached_messages WHERE account = :account ORDER BY createdAt DESC")
    suspend fun forAccount(account: String): List<CachedMessage>

    @Upsert
    suspend fun upsertAll(messages: List<CachedMessage>)

    @Query("DELETE FROM cached_messages WHERE account = :account AND id NOT IN (:ids)")
    suspend fun keepOnly(
        account: String,
        ids: List<String>,
    )

    @Query("DELETE FROM cached_messages WHERE cachedAt < :cutoff")
    suspend fun pruneOlderThan(cutoff: Long)
}
