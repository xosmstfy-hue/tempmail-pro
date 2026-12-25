package com.bhnsoftech.tempmailpro

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId

class ApiException(
    val status: Int,
    val body: String,
    /** Seconds the server asked us to wait, taken from `Retry-After` on a 429 or 503. */
    val retryAfterSeconds: Int? = null,
) : Exception("HTTP $status")

data class CreatedAccount(
    val address: String,
    val provider: String,
)

data class ProviderStatus(
    val id: String,
    val name: String,
    val status: String,
    val active: Boolean,
    val latencyMs: Long?,
    val error: String?,
    val domains: List<String>,
)

data class MailSummary(
    val id: String,
    val senderName: String,
    val senderAddress: String,
    val subject: String,
    val intro: String,
    val seen: Boolean,
    val hasAttachments: Boolean,
    val createdAt: Long,
)

data class AttachmentInfo(
    val id: String,
    val filename: String,
    val size: Long,
    val downloadUrl: String,
)

data class MailDetail(
    val id: String,
    val senderName: String,
    val senderAddress: String,
    val to: String,
    val subject: String,
    val createdAt: Long,
    val html: String,
    val text: String,
    val attachments: List<AttachmentInfo>,
)

object Api {
    private val BASE = BuildConfig.MAIL_API_BASE
    private const val USER_AGENT = "TempMailPro/" + BuildConfig.VERSION_NAME + " (Android)"
    private const val MAX_DOWNLOAD_BYTES = 25L * 1024 * 1024

    private fun open(
        method: String,
        pathOrUrl: String,
        token: String?,
        body: String?,
        contentType: String,
    ): HttpURLConnection {
        val url = if (pathOrUrl.startsWith("http")) pathOrUrl else BASE + pathOrUrl
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = false
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", USER_AGENT)
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", contentType)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        return connection
    }

    private fun read(connection: HttpURLConnection): String {
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream else connection.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (status !in 200..299) {
            throw ApiException(status, text.take(500), retryAfter(connection.getHeaderField("Retry-After")))
        }
        return text
    }

    /** `Retry-After` is either a number of seconds or an HTTP date; only the first form is worth honouring. */
    internal fun retryAfter(header: String?): Int? = header?.trim()?.toIntOrNull()?.takeIf { it > 0 }

    private fun request(
        method: String,
        pathOrUrl: String,
        token: String?,
        body: String?,
        contentType: String,
    ): String {
        var attempt = 0
        while (true) {
            var connection: HttpURLConnection? = null
            try {
                connection = open(method, pathOrUrl, token, body, contentType)
                return read(connection)
            } catch (e: ApiException) {
                if (!RetryPolicy.retryable(e) || attempt >= RetryPolicy.DELAYS_MS.size) throw e
                Thread.sleep(RetryPolicy.delayMillis(attempt, e.retryAfterSeconds))
                attempt++
            } catch (e: IOException) {
                // A dropped connection or a timeout is transient: retry, then let the caller classify it.
                if (attempt >= RetryPolicy.DELAYS_MS.size) throw e
                Thread.sleep(RetryPolicy.delayMillis(attempt, null))
                attempt++
            } finally {
                connection?.disconnect()
            }
        }
    }

    // mail.tm returns a plain JSON array for Accept: application/json and a Hydra
    // collection for application/ld+json, so both shapes have to be accepted.
    private fun members(text: String): JSONArray {
        val trimmed = text.trim()
        if (trimmed.startsWith("[")) return JSONArray(trimmed)
        return JSONObject(trimmed).optJSONArray("hydra:member") ?: JSONArray()
    }

    fun domains(): List<String> = parseDomains(request("GET", "/domains?page=1", null, null, "application/json"))

    fun providers(): List<ProviderStatus> = parseProviders(request("GET", "/providers", null, null, "application/json"))

    internal fun parseProviders(text: String): List<ProviderStatus> {
        val root = JSONObject(text)
        val result = ArrayList<ProviderStatus>()
        val multi = root.optJSONArray("multiProviders")
        if (multi != null && multi.length() > 0) {
            for (i in 0 until multi.length()) {
                val item = multi.optJSONObject(i) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                result.add(
                    ProviderStatus(
                        id = id,
                        name = item.optString("name").ifBlank { id },
                        status = item.optString("status").ifBlank { "unchecked" },
                        active = item.optBoolean("active", false),
                        latencyMs = if (item.has("latencyMs") && !item.isNull("latencyMs")) item.optLong("latencyMs") else null,
                        error = item.optString("error").takeIf { it.isNotBlank() },
                        domains = strings(item.optJSONArray("domains")),
                    ),
                )
            }
            return result
        }
        val simple = root.optJSONArray("providers") ?: return result
        for (i in 0 until simple.length()) {
            val item = simple.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            val active = item.optBoolean("active", false)
            result.add(
                ProviderStatus(
                    id = id,
                    name = item.optString("name").ifBlank { id },
                    status = if (active) "healthy" else "unhealthy",
                    active = active,
                    latencyMs = null,
                    error = null,
                    domains = strings(item.optJSONArray("domains")),
                ),
            )
        }
        return result
    }

    private fun strings(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index -> array.optString(index).takeIf { it.isNotBlank() } }
    }

    internal fun parseDomains(text: String): List<String> {
        val items = members(text)
        val result = ArrayList<String>(items.length())
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            if (!item.optBoolean("isActive", true)) continue
            if (item.optBoolean("isPrivate", false)) continue
            val domain = item.optString("domain")
            if (domain.isNotBlank()) result.add(domain)
        }
        return result
    }

    fun createAccount(
        address: String,
        password: String,
    ): String = createAccountInfo(address, password).address

    /**
     * Creates the mailbox and returns the provider the server bound it to, so the address keeps that
     * provider for every later request instead of being replayed against a different one.
     */
    fun createAccountInfo(
        address: String,
        password: String,
    ): CreatedAccount {
        val payload = JSONObject().put("address", address).put("password", password).toString()
        val json = JSONObject(request("POST", "/accounts", null, payload, "application/json"))
        return CreatedAccount(
            address = json.optString("id").ifBlank { json.optString("address") },
            provider = json.optString("provider"),
        )
    }

    fun login(
        address: String,
        password: String,
    ): String {
        val payload = JSONObject().put("address", address).put("password", password).toString()
        val json = JSONObject(request("POST", "/token", null, payload, "application/json"))
        return json.optString("token")
    }

    fun messages(token: String): List<MailSummary> = parseMessages(request("GET", "/messages?page=1", token, null, "application/json"))

    internal fun parseMessages(text: String): List<MailSummary> {
        val items = members(text)
        val result = ArrayList<MailSummary>(items.length())
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val from = item.optJSONObject("from")
            result.add(
                MailSummary(
                    id = item.optString("id"),
                    senderName = from?.optString("name").orEmpty(),
                    senderAddress = from?.optString("address").orEmpty(),
                    subject = item.optString("subject"),
                    intro = item.optString("intro"),
                    seen = item.optBoolean("seen", false),
                    hasAttachments = item.optBoolean("hasAttachments", false),
                    createdAt = parseTime(item.optString("createdAt")),
                ),
            )
        }
        result.sortByDescending { it.createdAt }
        return result
    }

    fun message(
        token: String,
        id: String,
    ): MailDetail = parseDetail(request("GET", "/messages/$id", token, null, "application/json"))

    internal fun parseDetail(text: String): MailDetail {
        val json = JSONObject(text)
        val from = json.optJSONObject("from")

        val htmlBuilder = StringBuilder()
        val htmlArray = json.optJSONArray("html")
        if (htmlArray != null) {
            for (i in 0 until htmlArray.length()) {
                if (htmlBuilder.isNotEmpty()) htmlBuilder.append('\n')
                htmlBuilder.append(htmlArray.optString(i))
            }
        }

        val recipients = json.optJSONArray("to")
        val toAddress =
            if (recipients != null && recipients.length() > 0) {
                recipients.getJSONObject(0).optString("address")
            } else {
                ""
            }

        val attachments = ArrayList<AttachmentInfo>()
        val attachmentArray = json.optJSONArray("attachments")
        if (attachmentArray != null) {
            for (i in 0 until attachmentArray.length()) {
                val item = attachmentArray.getJSONObject(i)
                attachments.add(
                    AttachmentInfo(
                        id = item.optString("id"),
                        filename = item.optString("filename").ifBlank { "attachment" },
                        size = item.optLong("size", 0L),
                        downloadUrl = item.optString("downloadUrl"),
                    ),
                )
            }
        }

        return MailDetail(
            id = json.optString("id"),
            senderName = from?.optString("name").orEmpty(),
            senderAddress = from?.optString("address").orEmpty(),
            to = toAddress,
            subject = json.optString("subject"),
            createdAt = parseTime(json.optString("createdAt")),
            html = htmlBuilder.toString(),
            text = json.optString("text"),
            attachments = attachments,
        )
    }

    fun markSeen(
        token: String,
        id: String,
    ) {
        request("PATCH", "/messages/$id", token, "{\"seen\":true}", "application/merge-patch+json")
    }

    fun deleteMessage(
        token: String,
        id: String,
    ) {
        request("DELETE", "/messages/$id", token, null, "application/json")
    }

    fun deleteAccount(
        token: String,
        id: String,
    ) {
        request("DELETE", "/accounts/$id", token, null, "application/json")
    }

    /** True when both URLs point at the same host, i.e. the bearer token may be reused. */
    fun sameHost(
        first: String,
        second: String,
    ): Boolean =
        runCatching {
            URL(first).host.equals(URL(second).host, ignoreCase = true)
        }.getOrDefault(false)

    /**
     * Resolves a redirect target, refusing cleartext downgrades so the bearer token
     * can never be sent over plain HTTP.
     */
    fun resolveRedirect(
        currentUrl: String,
        location: String,
    ): String {
        val scheme =
            Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):")
                .find(location)
                ?.groupValues
                ?.get(1)
                ?.lowercase()
        if (scheme != null && scheme != "http" && scheme != "https") {
            throw ApiException(400, "unsupported redirect scheme")
        }
        val resolved =
            when {
                location.startsWith("//") -> "https:$location"
                location.startsWith("https://") || location.startsWith("http://") -> location
                location.startsWith("/") -> {
                    val current = URL(currentUrl)
                    "${current.protocol}://${current.authority}$location"
                }
                else -> currentUrl.substringBeforeLast('/') + "/" + location
            }
        if (!resolved.startsWith("https://")) throw ApiException(400, "insecure redirect")
        return resolved
    }

    fun download(
        token: String,
        url: String,
        destination: File,
    ) {
        var target = url
        var redirects = 0
        while (true) {
            val hostToken = if (sameHost(target, BASE)) token else null
            val connection = open("GET", target, hostToken, null, "application/json")
            connection.setRequestProperty("Accept", "*/*")
            try {
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank() || redirects >= 5) throw ApiException(status, "redirect")
                    redirects++
                    target = resolveRedirect(target, location)
                    continue
                }
                if (status !in 200..299) throw ApiException(status, "download")
                writeAtomically(connection, destination)
                return
            } finally {
                connection.disconnect()
            }
        }
    }

    private fun writeAtomically(
        connection: HttpURLConnection,
        destination: File,
    ) {
        val temp = File(destination.absoluteFile.parentFile, destination.name + ".part")
        try {
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(8 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES) throw ApiException(413, "attachment too large")
                        output.write(buffer, 0, read)
                    }
                }
            }
            if (!temp.renameTo(destination)) {
                destination.delete()
                if (!temp.renameTo(destination)) throw ApiException(500, "cannot store attachment")
            }
        } catch (t: Throwable) {
            temp.delete()
            throw t
        }
    }

    fun parseTime(value: String): Long {
        if (value.isBlank()) return 0L
        return try {
            OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (e: Exception) {
            try {
                LocalDateTime
                    .parse(value)
                    .atZone(ZoneId.systemDefault())
                    .toInstant()
                    .toEpochMilli()
            } catch (e2: Exception) {
                0L
            }
        }
    }
}
