package com.bhnsoftech.tempmailpro.provider

object LinshiProvider : MailProvider {
    override val id = "linshi"
    override val displayName = "Linshi"
    override val baseUrl = "https://linshi.xyz"
    override val domains = listOf("linshi.xyz")
}
