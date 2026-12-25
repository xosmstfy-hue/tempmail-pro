package com.bhnsoftech.tempmailpro.provider

object TempmEmailProvider : MailProvider {
    override val id = "tempm.email"
    override val displayName = "tempm.email"
    override val baseUrl = "https://api.tempm.email/v1"
    override val domains = listOf("tempm.email")
}
