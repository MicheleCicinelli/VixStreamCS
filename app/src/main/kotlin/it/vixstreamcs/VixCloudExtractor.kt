package it.vixstreamcs

import android.util.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

/**
 * Estrae la playlist HLS dagli embed vixcloud (vixcloud.cc / vixcloud.co),
 * il player nativo di StreamingCommunity.
 *
 * La logica è identica a [VixSrcExtractor] (stesso stack VixSrc/VixContent
 * dietrodominio): cerca lo script con "masterPlaylist", ricava token/expires
 * e costruisce l'URL della playlist master.
 */
class VixCloudExtractor : ExtractorApi() {
    override val mainUrl = "vixcloud.cc"
    override val name = "VixCloud"
    override val requiresReferer = false

    companion object {
        private const val TAG = "VixCloudExtractor"
        private const val API_TIMEOUT_MS = 15_000L
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val effectiveReferer = referer ?: "https://$mainUrl/"
        val playlistUrl = getPlaylistLink(url, effectiveReferer)

        callback.invoke(
            newExtractorLink(
                source = "StreamingCommunity",
                name = "VixCloud",
                url = playlistUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = effectiveReferer
            }
        )
    }

    private suspend fun getPlaylistLink(url: String, referer: String): String {
        val script = getScript(url, referer)
        val masterPlaylist = script.getJSONObject("masterPlaylist")
        val masterPlaylistParams = masterPlaylist.getJSONObject("params")
        val token = masterPlaylistParams.getString("token")
        val expires = masterPlaylistParams.getString("expires")
        val playlistUrl = masterPlaylist.getString("url")

        val params = "token=${token}&expires=${expires}"
        var masterPlaylistUrl = if ("?b" in playlistUrl) {
            "${playlistUrl.replace("?b:1", "?b=1")}&$params"
        } else {
            "${playlistUrl}?$params"
        }

        if (script.optBoolean("canPlayFHD", false)) {
            masterPlaylistUrl += "&h=1"
        }

        return masterPlaylistUrl
    }

    private suspend fun getScript(url: String, referer: String): JSONObject {
        val headers = mapOf(
            "Accept" to "*/*",
            "Referer" to referer,
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/119.0.0.0 Safari/537.36",
        )

        val resp = withTimeout(API_TIMEOUT_MS) {
            app.get(url, headers = headers).document
        }
        val scripts = resp.select("script")
        val scriptMatch = scripts.find { it.data().contains("masterPlaylist") }
            ?: throw Exception("Impossibile trovare lo script masterPlaylist nella pagina")
        val scriptData = scriptMatch.data().replace("\n", "\t")

        val scriptJson = getSanitisedScript(scriptData)
        return JSONObject(scriptJson)
    }

    private fun getSanitisedScript(script: String): String {
        val parts = Regex("""window\.(\w+)\s*=""")
            .split(script)
            .drop(1)

        val keys = Regex("""window\.(\w+)\s*=""")
            .findAll(script)
            .map { it.groupValues[1] }
            .toList()

        val jsonObjects = keys.zip(parts).map { (key, value) ->
            val cleaned = value
                .replace(";", "")
                .replace(Regex("""(\{|\[|,)\s*(\w+)\s*:"""), "$1 \"$2\":")
                .replace(Regex(""",(\s*[}\]])"""), "$1")
                .trim()

            "\"$key\": $cleaned"
        }
        return "{\n${jsonObjects.joinToString(",\n")}\n}".replace("'", "\"")
    }
}