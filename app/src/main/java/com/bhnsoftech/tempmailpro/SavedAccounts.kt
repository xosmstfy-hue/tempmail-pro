package com.bhnsoftech.tempmailpro

import org.json.JSONArray
import org.json.JSONObject

data class SavedAccount(
    val address: String,
    val password: String,
    val accountId: String,
    val token: String,
    val domain: String,
    val unread: Int,
    val addedAt: Long,
    val notifiedAt: Long = 0L,
    val dead: Boolean = false,
    /** The provider that owns this address; a request for it never goes to another one. */
    val provider: String = "",
)

/**
 * The addresses the app remembers, newest first, capped at [LIMIT]. Kept as plain data so the ordering,
 * de-duplication and unread bookkeeping can be tested without Android.
 */
object SavedAccounts {
    const val LIMIT = 5

    fun parse(json: String?): List<SavedAccount> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until array.length())
            .mapNotNull { index -> runCatching { read(array.getJSONObject(index)) }.getOrNull() }
            .filter { it.address.isNotBlank() }
            .distinctBy { it.address }
            .take(LIMIT)
    }

    fun encode(accounts: List<SavedAccount>): String {
        val array = JSONArray()
        accounts.take(LIMIT).forEach { account ->
            array.put(
                JSONObject()
                    .put("address", account.address)
                    .put("password", account.password)
                    .put("accountId", account.accountId)
                    .put("token", account.token)
                    .put("domain", account.domain)
                    .put("unread", account.unread)
                    .put("addedAt", account.addedAt)
                    .put("notifiedAt", account.notifiedAt)
                    .put("dead", account.dead)
                    .put("provider", account.provider),
            )
        }
        return array.toString()
    }

    /** A new address goes to the front; an address already known keeps its place but takes the new details. */
    fun upsert(
        accounts: List<SavedAccount>,
        account: SavedAccount,
    ): List<SavedAccount> {
        val existing = accounts.firstOrNull { it.address == account.address }
        if (existing == null) return (listOf(account) + accounts).take(LIMIT)
        return accounts
            .map {
                if (it.address == account.address) {
                    account.copy(
                        unread = if (account.unread >= 0) account.unread else it.unread,
                        addedAt = it.addedAt,
                        // Never drop a known provider when a caller saves the address again without one.
                        provider = account.provider.ifBlank { it.provider },
                    )
                } else {
                    it
                }
            }.take(LIMIT)
    }

    fun remove(
        accounts: List<SavedAccount>,
        address: String,
    ): List<SavedAccount> = accounts.filterNot { it.address == address }

    fun withUnread(
        accounts: List<SavedAccount>,
        address: String,
        unread: Int,
    ): List<SavedAccount> = accounts.map { if (it.address == address) it.copy(unread = unread) else it }

    fun withDead(
        accounts: List<SavedAccount>,
        address: String,
        dead: Boolean,
    ): List<SavedAccount> = accounts.map { if (it.address == address) it.copy(dead = dead) else it }

    fun withNotifiedAt(
        accounts: List<SavedAccount>,
        address: String,
        at: Long,
    ): List<SavedAccount> = accounts.map { if (it.address == address) it.copy(notifiedAt = at) else it }

    fun withToken(
        accounts: List<SavedAccount>,
        address: String,
        token: String,
    ): List<SavedAccount> = accounts.map { if (it.address == address) it.copy(token = token) else it }

    fun withProvider(
        accounts: List<SavedAccount>,
        address: String,
        provider: String,
    ): List<SavedAccount> = accounts.map { if (it.address == address) it.copy(provider = provider) else it }

    fun find(
        accounts: List<SavedAccount>,
        address: String?,
    ): SavedAccount? = accounts.firstOrNull { it.address == address }

    fun totalUnread(accounts: List<SavedAccount>): Int = accounts.sumOf { it.unread }

    private fun read(json: JSONObject): SavedAccount =
        SavedAccount(
            address = json.optString("address"),
            password = json.optString("password"),
            accountId = json.optString("accountId"),
            token = json.optString("token"),
            domain = json.optString("domain"),
            unread = json.optInt("unread", 0).coerceAtLeast(0),
            addedAt = json.optLong("addedAt", 0L),
            notifiedAt = json.optLong("notifiedAt", 0L),
            dead = json.optBoolean("dead", false),
            provider = json.optString("provider"),
        )
}
