package com.bhnsoftech.tempmailpro.provider

object TempMailPlusProvider : MailProvider {
    override val id = "temp-mail.plus"
    override val displayName = "Temp-Mail.plus"
    override val baseUrl = "https://tempmail.plus"
    override val domains =
        listOf(
            "tempmail.plus",
            "rover.info",
            "fexpost.com",
            "fexbox.org",
            "fexbox.ru",
            "chitthi.in",
            "any.pink",
            "mere.post",
            "mefor.ru",
            "spicysoda.com",
            "tinkmail.com",
        )
}
