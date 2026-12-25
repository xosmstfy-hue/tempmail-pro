package com.bhnsoftech.tempmailpro.provider

/** Addresses on a domain the operator owns and routes to the inbound webhook. */
object CustomDomainProvider : MailProvider {
    override val id = "custom"
    override val displayName = "Custom domains"
    override val baseUrl = ""
    override val domains = emptyList<String>()
}
