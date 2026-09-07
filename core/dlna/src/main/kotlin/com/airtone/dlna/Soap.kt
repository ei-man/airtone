package com.airtone.dlna

import java.io.IOException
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

/** The response envelope, read by output argument name. */
class SoapResponse(val body: String) {
    fun argument(name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(body)
            ?.groupValues?.get(1)?.let(Xml::unescape)
}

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
    ): SoapResponse {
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
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            if (status !in 200..299) {
                val code = Regex("<errorCode>(\\d+)</errorCode>").find(text)?.groupValues?.get(1)?.toIntOrNull()
                val description = Regex("<errorDescription>(.*?)</errorDescription>").find(text)
                    ?.groupValues?.get(1)?.let(Xml::unescape)
                log("$action rejected: HTTP $status${code?.let { " UPnP $it" }.orEmpty()}")
                throw SoapException(status, code, description)
            }
            return SoapResponse(text)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 5_000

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
        for (c in text) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(c)
        }
    }

    fun unescape(text: String): String = text
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}
