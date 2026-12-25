package com.bhnsoftech.tempmailpro.provider

object TempFastMailProvider : MailProvider {
    override val id = "tempfastmail"
    override val displayName = "Temp Fast Mail"
    override val baseUrl = "https://tempfastmail.com"
    override val domains = emptyList<String>()
}
