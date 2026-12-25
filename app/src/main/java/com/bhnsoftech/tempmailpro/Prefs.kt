package com.bhnsoftech.tempmailpro

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit

class Prefs(
    context: Context,
) {
    private val sp = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var address: String?
        get() = secret(KEY_ADDRESS)
        set(value) {
            putSecret(KEY_ADDRESS, value)
        }

    var password: String?
        get() = secret(KEY_PASSWORD)
        set(value) {
            putSecret(KEY_PASSWORD, value)
        }

    var accountId: String?
        get() = secret(KEY_ACCOUNT_ID)
        set(value) {
            putSecret(KEY_ACCOUNT_ID, value)
        }

    var token: String?
        get() = secret(KEY_TOKEN)
        set(value) {
            putSecret(KEY_TOKEN, value)
        }

    var domain: String?
        get() = secret(KEY_DOMAIN)
        set(value) {
            putSecret(KEY_DOMAIN, value)
        }

    /** The provider that owns the active address. */
    var provider: String
        get() = secret(KEY_PROVIDER) ?: ""
        set(value) {
            putSecret(KEY_PROVIDER, value)
        }

    var domainCacheJson: String?
        get() = sp.getString(KEY_DOMAIN_CACHE, null)
        set(value) {
            sp.edit { putString(KEY_DOMAIN_CACHE, value) }
        }

    var domainCacheAt: Long
        get() = sp.getLong(KEY_DOMAIN_CACHE_AT, 0L)
        set(value) {
            sp.edit { putLong(KEY_DOMAIN_CACHE_AT, value) }
        }

    /** Every address the app remembers, newest first; the active one is mirrored in the single keys above. */
    var accounts: List<SavedAccount>
        get() = SavedAccounts.parse(accountsJson)
        set(value) {
            accountsJson = SavedAccounts.encode(value)
        }

    var accountsJson: String?
        get() = secret(KEY_ACCOUNTS)
        set(value) {
            putSecret(KEY_ACCOUNTS, value)
        }

    var autoRefresh: Boolean
        get() = sp.getBoolean(KEY_AUTO_REFRESH, true)
        set(value) {
            sp.edit { putBoolean(KEY_AUTO_REFRESH, value) }
        }

    var autoDeleteHours: Int
        get() = sp.getInt(KEY_AUTO_DELETE, AutoDelete.OFF)
        set(value) {
            sp.edit { putInt(KEY_AUTO_DELETE, value) }
        }

    var categories: Boolean
        get() = sp.getBoolean(KEY_CATEGORIES, true)
        set(value) {
            sp.edit { putBoolean(KEY_CATEGORIES, value) }
        }

    var appLock: Boolean
        get() = sp.getBoolean(KEY_APP_LOCK, false)
        set(value) {
            sp.edit { putBoolean(KEY_APP_LOCK, value) }
        }

    /** The welcome screen is an introduction, not a gate: it is offered once and then never again. */
    var welcomeSeen: Boolean
        get() = sp.getBoolean(KEY_WELCOME_SEEN, false)
        set(value) {
            sp.edit { putBoolean(KEY_WELCOME_SEEN, value) }
        }

    var notifyMail: Boolean
        get() = sp.getBoolean(KEY_NOTIFY, false)
        set(value) {
            sp.edit { putBoolean(KEY_NOTIFY, value) }
        }

    var autoCopyCode: Boolean
        get() = sp.getBoolean(KEY_AUTO_COPY, true)
        set(value) {
            sp.edit { putBoolean(KEY_AUTO_COPY, value) }
        }

    var language: String
        get() = sp.getString(KEY_LANGUAGE, "") ?: ""
        set(value) {
            sp.edit { putString(KEY_LANGUAGE, value) }
        }

    var translateTarget: String
        get() = sp.getString(KEY_TRANSLATE_TARGET, null) ?: defaultTranslateTarget()
        set(value) {
            sp.edit { putString(KEY_TRANSLATE_TARGET, value) }
        }

    /** When the release feed was last read, and the ETag that makes the next read a cheap 304. */
    var updateCheckedAt: Long
        get() = sp.getLong(KEY_UPDATE_CHECKED_AT, 0L)
        set(value) {
            sp.edit { putLong(KEY_UPDATE_CHECKED_AT, value) }
        }

    var updateEtag: String?
        get() = sp.getString(KEY_UPDATE_ETAG, null)
        set(value) {
            sp.edit { putString(KEY_UPDATE_ETAG, value) }
        }

    /** The version the user postponed, and when; the prompt stays away for a day. */
    var updateSnoozedVersion: String?
        get() = sp.getString(KEY_UPDATE_SNOOZED_VERSION, null)
        set(value) {
            sp.edit { putString(KEY_UPDATE_SNOOZED_VERSION, value) }
        }

    var updateSnoozedAt: Long
        get() = sp.getLong(KEY_UPDATE_SNOOZED_AT, 0L)
        set(value) {
            sp.edit { putLong(KEY_UPDATE_SNOOZED_AT, value) }
        }

    fun snooze(version: String) {
        sp.edit {
            putString(KEY_UPDATE_SNOOZED_VERSION, version)
            putLong(KEY_UPDATE_SNOOZED_AT, System.currentTimeMillis())
        }
    }

    var nightMode: Int
        get() = sp.getInt(KEY_NIGHT_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        set(value) {
            sp.edit { putInt(KEY_NIGHT_MODE, value) }
        }

    /** App language first, then the device language, then Arabic. */
    private fun defaultTranslateTarget(): String {
        val app = language
        if (app.isNotBlank() && app in MessageInsights.TRANSLATION_TARGETS) return app
        val device =
            java.util.Locale
                .getDefault()
                .language
        return if (device in MessageInsights.TRANSLATION_TARGETS) device else MessageInsights.TRANSLATION_TARGETS.first()
    }

    val hasAccount: Boolean
        get() = !address.isNullOrBlank() && !password.isNullOrBlank()

    fun saveAccount(
        address: String,
        password: String,
        accountId: String,
        token: String,
        domain: String,
        provider: String = "",
    ) {
        val known = SavedAccounts.find(accounts, address)
        // Keep the provider already bound to this address if the caller did not pass one.
        val boundProvider = provider.ifBlank { known?.provider.orEmpty() }
        this.address = address
        this.password = password
        this.accountId = accountId
        this.token = token
        this.domain = domain
        this.provider = boundProvider
        accounts =
            SavedAccounts.upsert(
                accounts,
                SavedAccount(
                    address = address,
                    password = password,
                    accountId = accountId,
                    token = token,
                    domain = domain,
                    unread = known?.unread ?: 0,
                    addedAt = known?.addedAt ?: System.currentTimeMillis(),
                    provider = boundProvider,
                ),
            )
    }

    fun forgetAccount(address: String) {
        accounts = SavedAccounts.remove(accounts, address)
    }

    fun clearAccount() {
        val address = this.address
        sp.edit {
            remove(KEY_ADDRESS)
            remove(KEY_PASSWORD)
            remove(KEY_ACCOUNT_ID)
            remove(KEY_TOKEN)
            remove(KEY_DOMAIN)
            remove(KEY_PROVIDER)
        }
        if (address != null) forgetAccount(address)
    }

    /**
     * Values written by older releases were plain text. They are re-encrypted on first read;
     * a value that looks like ciphertext but cannot be opened is discarded rather than leaked.
     */
    private fun secret(key: String): String? {
        val stored = sp.getString(key, null) ?: return null
        val raw = if (stored.startsWith(PREFIX)) stored.removePrefix(PREFIX) else stored
        Crypto.decrypt(raw)?.let { return it }
        if (stored.startsWith(PREFIX) || Crypto.looksLikeCiphertext(raw)) {
            sp.edit { remove(key) }
            return null
        }
        putSecret(key, stored)
        return stored
    }

    private fun putSecret(
        key: String,
        value: String?,
    ) {
        val encrypted = value?.let { Crypto.encrypt(it) }
        sp.edit {
            if (encrypted == null) remove(key) else putString(key, PREFIX + encrypted)
        }
    }

    private companion object {
        const val NAME = "tempmail_pro"
        const val PREFIX = "v1:"
        const val KEY_ADDRESS = "address"
        const val KEY_PASSWORD = "password"
        const val KEY_ACCOUNT_ID = "account_id"
        const val KEY_TOKEN = "token"
        const val KEY_DOMAIN = "domain"
        const val KEY_PROVIDER = "provider"
        const val KEY_ACCOUNTS = "accounts"
        const val KEY_AUTO_REFRESH = "auto_refresh"
        const val KEY_AUTO_COPY = "auto_copy_code"
        const val KEY_NOTIFY = "notify_mail"
        const val KEY_APP_LOCK = "app_lock"
        const val KEY_WELCOME_SEEN = "welcome_seen"
        const val KEY_AUTO_DELETE = "auto_delete_hours"
        const val KEY_CATEGORIES = "categories"
        const val KEY_LANGUAGE = "language"
        const val KEY_NIGHT_MODE = "night_mode"
        const val KEY_TRANSLATE_TARGET = "translate_target"
        const val KEY_UPDATE_CHECKED_AT = "update_checked_at"
        const val KEY_UPDATE_ETAG = "update_etag"
        const val KEY_UPDATE_SNOOZED_VERSION = "update_snoozed_version"
        const val KEY_UPDATE_SNOOZED_AT = "update_snoozed_at"
        const val KEY_DOMAIN_CACHE = "domain_cache"
        const val KEY_DOMAIN_CACHE_AT = "domain_cache_at"
    }
}
