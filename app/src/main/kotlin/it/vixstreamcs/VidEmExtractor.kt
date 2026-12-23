package it.vixstreamcs

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Estrattore VidEm (https://videm.cc) — fonte di fallback.
 *
 * Flusso verificato:
 * 1. La pagina embed (https://videm.cc/embed/movie/{id} oppure
 *    /embed/tv/{id}/{season}/{episode}) reindirizza al backend e contiene
 *    un JSON SSR `Q = {...}` con un token firmato `t` e la lista dei server
 *    (`ssr.servers[]`, ognuno con un `ref`).
 * 2. Per ogni server si chiama `api.php?a=play&ref={ref}&t={token}` che
 *    risponde con `{"url":"/_stream?id=...","type":"hls"}`.
 * 3. L'URL relativo si risolve su `https://videm.cc` e serve una master
 *    playlist M3U8.
 *
 * Alcuni server possono rispondere con errori transitori: vengono saltati
 * e si continua con gli altri.
 */
class VidEmExtractor : ExtractorApi() {
    override val mainUrl = "https://videm.cc"
    override val name = "VidEm"
    override val requiresReferer = false

    companion object {
        private const val TAG = "VidEmExtractor"
        private const val API_TIMEOUT_MS = 15_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36"
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val headers = mapOf(
            "Accept" to "*/*",
            "Referer" to "$mainUrl/",
            "User-Agent" to USER_AGENT,
        )

        val page = withTimeout(API_TIMEOUT_MS) {
            app.get(url, headers = headers).text
        }

        val qJson = extractBalancedJson(page, "Q = {") ?: run {
            Log.w(TAG, "Impossibile trovare il JSON Q nella pagina embed")
            return
        }

        val q = JSONObject(qJson)
        val token = q.optString("t")
        val servers = q.optJSONObject("ssr")?.optJSONArray("servers") ?: JSONArray()

        if (token.isEmpty() || servers.length() == 0) {
            Log.w(TAG, "VidEm: token o servers mancanti")
            return
        }

        for (i in 0 until servers.length()) {
            try {
                val server = servers.getJSONObject(i)
                val ref = server.optString("ref")
                if (ref.isEmpty()) continue

                val serverName = server.optString("name").ifEmpty { "Server ${i + 1}" }
                val playUrl = "$mainUrl/api.php?a=play" +
                    "&ref=${URLEncoder.encode(ref, "UTF-8")}" +
                    "&t=${URLEncoder.encode(token, "UTF-8")}"

                val playResp = withTimeout(API_TIMEOUT_MS) {
                    app.get(playUrl, headers = headers).text
                }

                val streamPath = JSONObject(playResp).optString("url")
                if (streamPath.isEmpty()) continue

                val streamUrl =
                    if (streamPath.startsWith("http")) streamPath else "$mainUrl$streamPath"

                Log.d(TAG, "VidEm server '$serverName' -> $streamUrl")
                callback.invoke(
                    newExtractorLink(
                        source = "VidEm",
                        name = "VidEm - $serverName",
                        url = streamUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                    }
                )
            } catch (e: Exception) {
                Log.w(TAG, "VidEm: server ${i + 1} non disponibile", e)
            }
        }
    }

    /**
     * Estrae il primo oggetto JSON bilanciato che segue [marker]
     * (es. "Q = {"), rispettando le stringhe (escape e virgolette interne).
     */
    private fun extractBalancedJson(text: String, marker: String): String? {
        val start = text.indexOf(marker)
        if (start < 0) return null
        val open = text.indexOf('{', start)
        if (open < 0) return null

        var depth = 0
        var inString = false
        var escaped = false
        for (i in open until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return text.substring(open, i + 1)
                }
            }
        }
        return null
    }
}