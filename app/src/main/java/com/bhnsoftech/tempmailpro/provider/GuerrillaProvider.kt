package com.bhnsoftech.tempmailpro.provider

object GuerrillaProvider : MailProvider {
    override val id = "guerrilla"
    override val displayName = "Guerrilla Mail"
    override val baseUrl = "https://api.guerrillamail.com/ajax.php"
    override val blocklisted = true
    override val domains =
        listOf(
            "guerrillamail.com",
            "grr.la",
            "sharklasers.com",
            "guerrillamailblock.com",
            "guerrillamail.net",
            "guerrillamail.org",
            "guerrillamail.biz",
            "guerrillamail.de",
            "spam4.me",
            "pokemail.net",
            "guerrillamail.info",
        )
}
