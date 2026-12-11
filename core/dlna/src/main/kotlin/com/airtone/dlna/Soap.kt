package com.airtone.dlna

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** A UPnP action the renderer refused, with its `UPnPError` if it gave one. */
class SoapException(
    val httpStatus: Int,
    val errorCode: Int?,
    val errorDescription: String?,
) : IOException(
    buildString {
        append("HTTP $httpStatus")
        if (errorCode != null) append(", UPnP error $errorCode")
        if (!errorDescription.isNullOrBlank()) append(": $errorDescription")
    },
)

/**
 * The one SOAP shape UPnP uses: an action with in-arguments, one HTTP POST
 * each. Blocking, with timeouts short enough that a renderer that has gone
 * away fails the caller in seconds rather than minutes.
 */
class SoapClient(
    private val log: (String) -> Unit = {},
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
) {

    fun call(
        controlUrl: String,
        serviceType: String,
        action: String,
        arguments: List<Pair<String, String>> = emptyList(),
    ): String {
        val body = envelope(serviceType, action, arguments).toByteArray(Charsets.UTF_8)
        val connection = URL(controlUrl).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = timeoutMillis
            connection.readTimeout = timeoutMillis
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            connection.setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
            connection.setRequestProperty("Connection", "close")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readAtMost(MAX_RESPONSE_BYTES).toString(Charsets.UTF_8) }.orEmpty()
            if (status !in 200..299) {
                val code = ERROR_CODE.find(text)?.groupValues?.get(1)?.toIntOrNull()
                val description = ERROR_DESCRIPTION.find(text)?.groupValues?.get(1)?.let(Xml::unescape)
                log("$action rejected: HTTP $status${code?.let { " UPnP $it" }.orEmpty()}")
                throw SoapException(status, code, description)
            }
            return text
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 5_000
        private const val MAX_RESPONSE_BYTES = 64 * 1024
        private val ERROR_CODE = Regex("""<(?:\w+:)?errorCode>(\d+)</(?:\w+:)?errorCode>""")
        private val ERROR_DESCRIPTION = Regex(
            """<(?:\w+:)?errorDescription>(.*?)</(?:\w+:)?errorDescription>""",
            RegexOption.DOT_MATCHES_ALL,
        )

        fun envelope(serviceType: String, action: String, arguments: List<Pair<String, String>>): String =
            buildString {
                append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
                append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
                append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
                append("<s:Body><u:").append(action).append(" xmlns:u=\"").append(serviceType).append("\">")
                for ((name, value) in arguments) {
                    append('<').append(name).append('>').append(Xml.escape(value))
                    append("</").append(name).append('>')
                }
                append("</u:").append(action).append("></s:Body></s:Envelope>")
            }
    }
}

internal object Xml {
    fun escape(text: String): String = buildString(text.length + 16) {
        for (c in text) when {
            c == '&' -> append("&amp;")
            c == '<' -> append("&lt;")
            c == '>' -> append("&gt;")
            c == '"' -> append("&quot;")
            c == '\'' -> append("&apos;")
            // XML 1.0 rejects C0 control characters outside tab/LF/CR; omit them so titles can't 400 strict renderers.
            c.code < 0x20 && c != '\t' && c != '\n' && c != '\r' -> Unit
            else -> append(c)
        }
    }

    fun unescape(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")

    fun tagValue(xml: String, tag: String): String? =
        Regex("""<(?:\w+:)?$tag>(.*?)</(?:\w+:)?$tag>""", RegexOption.DOT_MATCHES_ALL)
            .find(xml)
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?.let(::unescape)
}

/**
 * Reads up to [limit] bytes from this stream without using [InputStream.readNBytes],
 * which requires Android 13 (API 33).
 */
fun InputStream.readAtMost(limit: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var remaining = limit
    while (remaining > 0) {
        val read = read(buffer, 0, minOf(buffer.size, remaining))
        if (read < 0) break
        out.write(buffer, 0, read)
        remaining -= read
    }
    return out.toByteArray()
}
