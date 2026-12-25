package com.bhnsoftech.tempmailpro.provider

object MailTmProvider : MailProvider {
    override val id = "mail.tm"
    override val displayName = "Mail.tm"
    override val baseUrl = "https://api.mail.tm"
    override val domains = emptyList<String>()
}
