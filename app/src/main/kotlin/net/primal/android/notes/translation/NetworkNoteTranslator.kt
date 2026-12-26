package net.primal.android.notes.translation

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import net.primal.core.utils.runCatching
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

data class NetworkTranslation(
    val text: String,
    val detectedSourceLanguage: String?,
)

class NetworkNoteTranslator(
    private val client: OkHttpClient = defaultClient(),
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun translate(
        text: String,
        targetLanguage: String,
        libreTranslateUrl: String,
        libreTranslateApiKey: String,
    ): NetworkTranslation {
        val target = TranslationLanguages.normalize(targetLanguage)
        return if (libreTranslateUrl.isNotBlank()) {
            translateLibreTranslate(
                text = text,
                targetLanguage = target,
                baseUrl = libreTranslateUrl,
                apiKey = libreTranslateApiKey,
            )
        } else {
            val google = runCatching { translateGoogle(text = text, targetLanguage = target) }.getOrNull()
            if (google != null && google.text.isNotBlank()) {
                google
            } else {
                translateMyMemory(text = text, targetLanguage = target)
            }
        }
    }

    private fun translateGoogle(text: String, targetLanguage: String): NetworkTranslation {
        val chunks = chunk(text)
        val translated = StringBuilder()
        var detected: String? = null
        chunks.forEach { chunk ->
            val url = GOOGLE_ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("client", "dict-chrome-ex")
                .addQueryParameter("sl", "auto")
                .addQueryParameter("tl", targetLanguage)
                .addQueryParameter("q", chunk)
                .build()
            val body = get(url.toString())
            val parsed = parseGoogle(body)
            if (translated.isNotEmpty()) translated.append('\n')
            translated.append(parsed.text)
            if (detected == null) detected = parsed.detectedSourceLanguage
        }
        val result = translated.toString().trim()
        if (result.isEmpty()) throw IOException("Empty Google translation")
        return NetworkTranslation(text = result, detectedSourceLanguage = detected)
    }

    private fun translateMyMemory(text: String, targetLanguage: String): NetworkTranslation {
        val chunks = chunk(text, maxChars = MYMEMORY_CHUNK)
        val translated = StringBuilder()
        chunks.forEach { chunk ->
            val url = MYMEMORY_ENDPOINT.toHttpUrl().newBuilder()
                .addQueryParameter("q", chunk)
                .addQueryParameter("langpair", "Autodetect|$targetLanguage")
                .build()
            val body = get(url.toString())
            val root = json.parseToJsonElement(body) as? JsonObject
            val status = (root?.get("responseStatus") as? JsonPrimitive)?.contentOrNull
            val data = root?.get("responseData") as? JsonObject
            val piece = (data?.get("translatedText") as? JsonPrimitive)?.contentOrNull.orEmpty()
            val failed = root == null || piece.isBlank() || (status != null && status != "200")
            if (failed) {
                throw IOException("MyMemory translation failed")
            }
            if (translated.isNotEmpty()) translated.append('\n')
            translated.append(piece)
        }
        return NetworkTranslation(text = translated.toString().trim(), detectedSourceLanguage = null)
    }

    private fun translateLibreTranslate(
        text: String,
        targetLanguage: String,
        baseUrl: String,
        apiKey: String,
    ): NetworkTranslation {
        val endpoint = normalizeLibreTranslateUrl(baseUrl)
        val payload = buildString {
            append('{')
            append("\"q\":").append(jsonString(text)).append(',')
            append("\"source\":\"auto\",")
            append("\"target\":").append(jsonString(libreTarget(targetLanguage))).append(',')
            append("\"format\":\"text\"")
            if (apiKey.isNotBlank()) {
                append(",\"api_key\":").append(jsonString(apiKey))
            }
            append('}')
        }
        val request = Request.Builder()
            .url(endpoint)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        val body = execute(request)
        val root = json.parseToJsonElement(body) as? JsonObject
            ?: throw IOException("Unexpected LibreTranslate response")
        val translated = (root["translatedText"] as? JsonPrimitive)?.contentOrNull
            ?: (root["translation"] as? JsonPrimitive)?.contentOrNull
            ?: ""
        if (translated.isBlank()) throw IOException("Empty LibreTranslate translation")
        val detected = (root["detectedLanguage"] as? JsonObject)
            ?.get("language")
            ?.jsonPrimitive
            ?.contentOrNull
        return NetworkTranslation(text = translated, detectedSourceLanguage = detected)
    }

    internal fun parseGoogle(body: String): NetworkTranslation {
        val root = json.parseToJsonElement(body)
        val parsed = if (root is JsonArray && root.isNotEmpty()) {
            parseGoogleArray(root)
        } else {
            null
        }
        return parsed ?: throw IOException("Unexpected translation response")
    }

    private fun parseGoogleArray(root: JsonArray): NetworkTranslation? {
        val first = root.first()
        return when {
            first is JsonPrimitive && first.isString -> NetworkTranslation(
                text = root.joinToString(separator = "") { element ->
                    (element as? JsonPrimitive)?.contentOrNull.orEmpty()
                },
                detectedSourceLanguage = null,
            )

            first is JsonArray && first.firstOrNull() is JsonPrimitive -> NetworkTranslation(
                text = root.joinToString(separator = "") { element ->
                    ((element as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty()
                },
                detectedSourceLanguage = (first.getOrNull(1) as? JsonPrimitive)?.contentOrNull,
            )

            first is JsonArray -> NetworkTranslation(
                text = first.joinToString(separator = "") { sentence ->
                    ((sentence as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull.orEmpty()
                },
                detectedSourceLanguage = (root.getOrNull(2) as? JsonPrimitive)?.contentOrNull,
            )

            else -> null
        }
    }

    private fun get(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return execute(request)
    }

    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("Translation HTTP " + response.code)
            }
            if (body.length > MAX_RESPONSE_CHARS) {
                throw IOException("Translation response too large")
            }
            return body
        }
    }

    companion object {
        private const val GOOGLE_ENDPOINT = "https://clients5.google.com/translate_a/t"
        private const val MYMEMORY_ENDPOINT = "https://api.mymemory.translated.net/get"
        private const val USER_AGENT = "Primal-Android"
        private const val MAX_RESPONSE_CHARS = 512_000
        private const val GOOGLE_CHUNK = 1400
        private const val MYMEMORY_CHUNK = 450
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 20L
        private const val CALL_TIMEOUT_SECONDS = 25L
        private const val CONTROL_CHAR_LIMIT = 0x20
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

        fun normalizeLibreTranslateUrl(raw: String): String {
            var cleaned = raw.trim().trimEnd('/')
            if (cleaned.endsWith("/translate", ignoreCase = true)) {
                cleaned = cleaned.dropLast("/translate".length).trimEnd('/')
            }
            return cleaned + "/translate"
        }

        private fun libreTarget(targetLanguage: String): String {
            return when (targetLanguage) {
                "zh-CN" -> "zh"
                "zh-TW" -> "zt"
                else -> targetLanguage.substringBefore('-')
            }
        }

        internal fun chunk(text: String, maxChars: Int = GOOGLE_CHUNK): List<String> {
            if (text.length <= maxChars) return listOf(text)
            val chunks = mutableListOf<String>()
            val current = StringBuilder()
            text.split('\n').forEach { line ->
                if (current.isNotEmpty() && current.length + line.length + 1 > maxChars) {
                    chunks += current.toString()
                    current.clear()
                }
                if (line.length > maxChars) {
                    if (current.isNotEmpty()) {
                        chunks += current.toString()
                        current.clear()
                    }
                    var start = 0
                    while (start < line.length) {
                        val end = (start + maxChars).coerceAtMost(line.length)
                        chunks += line.substring(start, end)
                        start = end
                    }
                } else {
                    if (current.isNotEmpty()) current.append('\n')
                    current.append(line)
                }
            }
            if (current.isNotEmpty()) chunks += current.toString()
            return chunks.ifEmpty { listOf(text) }
        }

        private fun jsonString(value: String): String {
            val escaped = buildString {
                value.forEach { char ->
                    when (char) {
                        '\\' -> append("\\\\")
                        '"' -> append("\\\"")
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        else -> if (char.code < CONTROL_CHAR_LIMIT) {
                            append("\\u%04x".format(char.code))
                        } else {
                            append(char)
                        }
                    }
                }
            }
            return "\"" + escaped + "\""
        }
    }
}
