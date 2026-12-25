package com.bhnsoftech.tempmailpro.provider

import com.bhnsoftech.tempmailpro.SavedAccount

/**
 * The provider registry. A domain belongs to exactly one provider, so choosing a domain chooses the
 * provider, and an address keeps the provider it was created with.
 */
object Providers {
    val all: List<MailProvider> =
        listOf(
            TempmEmailProvider,
            TempMailPlusProvider,
            LinshiProvider,
            TempFastMailProvider,
            MailTmProvider,
            GuerrillaProvider,
            CustomDomainProvider,
            BackendProvider,
        )

    private val byId: Map<String, MailProvider> = all.associateBy { it.id }

    private val byDomain: Map<String, MailProvider> =
        all
            .filter { it.id.isNotBlank() }
            .flatMap { provider -> provider.domains.map { it.lowercase().trimEnd('.') to provider } }
            .toMap()

    fun byId(id: String?): MailProvider = byId[id.orEmpty()] ?: BackendProvider

    fun forDomain(domain: String?): MailProvider? =
        domain
            ?.trim()
            ?.lowercase()
            ?.trimEnd('.')
            ?.let(byDomain::get)

    fun forAddress(address: String?): MailProvider? = forDomain(address?.substringAfterLast('@', ""))

    /** The provider an address belongs to: its stored id wins, then its domain. */
    fun of(account: SavedAccount?): MailProvider {
        val stored = byId[account?.provider.orEmpty()]
        if (stored != null && stored.id.isNotBlank()) return stored
        return forAddress(account?.address) ?: BackendProvider
    }

    fun displayName(id: String?): String = byId(id).displayName

    /** Providers that can be offered for a new address, best first. */
    fun selectable(): List<MailProvider> = all.filter { it.id.isNotBlank() && it.id != CustomDomainProvider.id }
}
