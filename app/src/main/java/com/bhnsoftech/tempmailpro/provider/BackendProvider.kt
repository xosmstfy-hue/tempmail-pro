package com.bhnsoftech.tempmailpro.provider

/**
 * Fallback for an address saved before providers were recorded. It carries no domain of its own, so
 * it never captures a new address; it only names an existing one.
 */
object BackendProvider : MailProvider {
    override val id = ""
    override val displayName = "TempMail Pro"
    override val baseUrl = ""
    override val domains = emptyList<String>()
}
