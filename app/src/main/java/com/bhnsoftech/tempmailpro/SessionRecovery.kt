package com.bhnsoftech.tempmailpro

import com.bhnsoftech.tempmailpro.provider.Providers
import java.util.Random

/**
 * mail.tm deletes accounts that go unused and retires domains, so a stored token can become permanently
 * invalid: re-login fails and every request answers 401. Rather than leaving the user on a dead address, the
 * app registers a replacement on a domain that is still live.
 */
internal object SessionRecovery {
    private val NAME_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
    private val PASSWORD_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#%"

    fun isDeadSession(t: Throwable): Boolean = t is ApiException && t.status == 401

    /** Only the address the app is showing can be replaced without surprising the user. */
    fun isActive(
        address: String?,
        account: SavedAccount,
    ): Boolean = address != null && address == account.address

    /** The dead address lived on a domain the server may have retired, so prefer any other live domain. */
    fun pickDomain(
        domains: List<String>,
        deadDomain: String?,
    ): String? = domains.firstOrNull { it != deadDomain } ?: domains.firstOrNull()

    fun candidate(
        domains: List<String>,
        deadDomain: String?,
        name: String,
    ): String? = pickDomain(domains, deadDomain)?.let { "$name@$it" }

    /**
     * Registers a replacement for the dead address and stores it. Blocking: call it off the main thread.
     * The domain list is refreshed first, because the dead address usually died with its domain.
     */
    fun recover(prefs: Prefs): String {
        RateGate.acquire()
        val domains = DomainStore.refresh(prefs)
        val deadDomain = prefs.address?.substringAfter('@', "")
        val address = candidate(domains, deadDomain, randomName()) ?: throw ApiException(404, "no domain")
        val password = randomPassword()
        val accountId = Api.createAccount(address, password)
        val token = Api.login(address, password)
        if (token.isBlank()) throw ApiException(401, "empty token")
        val domain = address.substringAfter('@')
        prefs.saveAccount(address, password, accountId, token, domain, Providers.forDomain(domain)?.id.orEmpty())
        return address
    }

    fun randomName(random: Random = Random()): String =
        buildString {
            append("user")
            repeat(6) { append(NAME_CHARS[random.nextInt(NAME_CHARS.length)]) }
        }

    fun randomPassword(random: Random = Random()): String =
        buildString {
            repeat(14) { append(PASSWORD_CHARS[random.nextInt(PASSWORD_CHARS.length)]) }
        }
}
