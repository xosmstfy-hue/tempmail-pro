package com.bhnsoftech.tempmailpro.provider

import com.bhnsoftech.tempmailpro.SavedAccount

/**
 * One temporary-mail backend the app can use.
 *
 * The platform proxy in front of these services normalises every reply to the mail.tm shape, so the
 * app only needs a provider's identity, the domains it owns and the session bound to an address.
 * A request for an address always carries that address's own provider-scoped token; it is never
 * replayed against another provider.
 */
interface MailProvider {
    /** Stable id, matching the platform's provider id and the token prefix. */
    val id: String
    val displayName: String

    /** The provider's own API base. The app talks through the proxy, which holds any API keys. */
    val baseUrl: String

    /** Domains this provider hands out, lower-case. Empty means "whatever the server allocates". */
    val domains: List<String>

    /** True for providers whose domains are widely rejected by sign-up forms. */
    val blocklisted: Boolean get() = false

    fun sessionToken(account: SavedAccount?): String? = account?.token?.takeIf { it.isNotBlank() }
}
