package it.vixstreamcs

import android.util.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Risolve e verifica il dominio corrente di StreamingCommunity.
 *
 * I domini di questo sito cambiano spesso, quindi il resolver non si basa
 * solo su liste statiche: cerca attivamente il dominio nuovo dal canale
 * Telegram ufficiale del sito (preview pubblica t.me/s/..., senza login),
 * che posta ogni giorno i cambi dominio in formato
 * "🔄 Dominio Aggiornato ... Nuovo: dominio".
 *
 * Ordine di prova dei candidati in [resolve]:
 * 1. dominio personalizzato (passato dal chiamante);
 * 2. dominio in cache di sessione (TTL 30 min);
 * 3. override remoto in streamingcommunity-domains.json (push sul repo);
 * 4. domini storici integrati;
 * 5. DOMINI SCOPERTI DAL CANALE TELEGRAM (scoperta automatica, più recenti prima).
 *
 * Ogni candidato viene accettato solo se la homepage risponde con i marker
 * dello stack attuale del sito (attributo data-page di Inertia + nome
 * "StreamingCommunity"). Se nessun candidato è verificato, il resolver
 * scandaglia i domini scoperti dal Telegram con i marker del nuovo stack
 * (Next.js "Streaming-Community") e logga dove si è mosso il sito, così
 * il motivo del fallimento è chiaro nei log.
 *
 * Il primo dominio verificato viene memorizzato in cache per la sessione
 * (con TTL) per evitare richieste ripetute.
 */
object DomainResolver {
    private const val TAG = "DomainResolver"
    private const val VERIFY_TIMEOUT_MS = 10_000L
    private const val REMOTE_TIMEOUT_MS = 8_000L
    private const val TELEGRAM_TIMEOUT_MS = 12_000L
    private const val CACHE_TTL_MS = 30 * 60 * 1000L

    /** Usato solo come ultimo ripiego se nessun dominio viene verificato. */
    const val FALLBACK_BASE_URL = "https://streamingunity.day/"

    /** Domini storici conosciuti, in ordine di priorità. */
    private val BUILTIN_CANDIDATES = listOf(
        "https://streamingunity.day/",
        "https://streamingunity.fun/",
        "https://streamingcommunity.xyz/",
    )

    /**
     * Anteprime pubbliche dei canali Telegram del sito. Il preview web
     * (t.me/s/<canale>) è raggiungibile senza login e mostra gli ultimi
     * messaggi con il testo completo: è la fonte usata per la scoperta
     * automatica dei domini.
     */
    private val TELEGRAM_SOURCES = listOf(
        "https://t.me/s/streaming_community",
        "https://t.me/s/streamingcommunity",
    )

    /**
     * File JSON con override del dominio, hostato nel repo del plugin.
     * Formato: { "domains": ["https://nuovo-dominio.example/"] }
     * Se il file non esiste o non è raggiungibile viene ignorato in silenzio.
     */
    private const val REMOTE_CONFIG_URL =
        "https://raw.githubusercontent.com/MicheleCicinelli/VixStreamCS/main/streamingcommunity-domains.json"

    /**
     * Estrae i domini "streaming*" dai messaggi del canale Telegram,
     * normalizzando l'offuscamento tipografico usato per evitare i bot
     * ("streaming-community[.]st" → "streaming-community.st").
     * Restituisce i domini in ordine dal più recente al più vecchio.
     */
    private val TELEGRAM_DOMAIN_REGEX = Regex(
        """\bstreaming[a-z0-9-]*(?:\[\.\]|\(\.\)|\.)[a-z]{2,}(?:\.[a-z]{2,})?\b""",
        RegexOption.IGNORE_CASE,
    )

    private var cachedBase: String? = null
    private var cachedAt = 0L

    /** Normalizza un URL in forma "https://host/" oppure restituisce null se non valido. */
    fun normalizeBaseUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isBlank()) return null
        val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
        return runCatching {
            candidate.toHttpUrl()
                .newBuilder()
                .encodedPath("/")
                .query(null)
                .fragment(null)
                .build()
                .toString()
        }.getOrNull()
    }

    /**
     * Restituisce il baseUrl radice del sito (con slash finale, es.
     * "https://streamingunity.day/"). Non fallisce mai: se nessun candidato è
     * verificato prova la scoperta automatica dal canale Telegram e, se
     * ancora fallisce, restituisce [FALLBACK_BASE_URL] loggando l'errore,
     * così il provider mostra errori di rete normali invece di rompersi.
     */
    suspend fun resolve(customBaseUrl: String? = null): String {
        val now = System.currentTimeMillis()
        val cached = cachedBase
        if (cached != null && now - cachedAt < CACHE_TTL_MS) {
            return cached
        }

        val custom = normalizeBaseUrl(customBaseUrl)
        val remote = fetchRemoteDomains()
        // La scoperta Telegram costa una o più richieste: la eseguiamo solo se
        // i candidati "economici" non hanno già dato esito positivo.

        val candidates = buildList {
            if (custom != null) add(custom)
            if (cached != null) add(cached)
            addAll(remote)
            addAll(BUILTIN_CANDIDATES)
        }.distinct()

        for (candidate in candidates) {
            if (verify(candidate)) {
                cachedBase = candidate
                cachedAt = now
                Log.i(TAG, "Dominio StreamingCommunity verificato: $candidate")
                return candidate
            }
        }

        // Nessun candidato noto verificato: proviamo i domini annunciati dal
        // canale Telegram (scoperta automatica del dominio nuovo).
        val discovered = discoverFromTelegram()
        for (candidate in discovered) {
            if (verify(candidate)) {
                cachedBase = candidate
                cachedAt = now
                Log.i(TAG, "Dominio StreamingCommunity scoperto dal Telegram e verificato: $candidate")
                return candidate
            }
        }

        // Tutti i domini noti e scoperti falliscono: controlliamo se il sito
        // è migrato su un nuovo stack (marker diverso) per loggare dove si
        // è mosso, così il fallimento del provider ha una spiegazione chiara.
        logIfSiteMigrated(discovered)

        Log.e(TAG, "Nessun dominio StreamingCommunity verificato; uso fallback $FALLBACK_BASE_URL")
        return FALLBACK_BASE_URL
    }

    /** Verifica che la homepage contenga i marker dello stack Inertia attuale. */
    private suspend fun verify(url: String): Boolean {
        val html = fetchHtml(url) ?: return false
        return html.contains("data-page") && html.contains("StreamingCommunity")
    }

    /**
     * Scandaglia le anteprime Telegram dei canali ufficiali del sito ed
     * estrae i domini menzionati nei messaggi (dal più recente). Ogni
     * sorgente viene normalizzata e le richieste fallite vengono ignorate:
     * la scoperta è un percorso di miglioramento, mai bloccante.
     */
    private suspend fun discoverFromTelegram(): List<String> {
        val found = mutableListOf<String>()
        for (source in TELEGRAM_SOURCES) {
            val html = withTimeoutOrNull(TELEGRAM_TIMEOUT_MS) {
                runCatching { app.get(source).text }.getOrNull()
            } ?: continue
            val texts = runCatching {
                Jsoup.parse(html).select("div.tgme_widget_message_text").map { it.text() }
            }.getOrNull() ?: emptyList()
            // t.me/s mostra i messaggi in ordine cronologico: invertiamo per
            // avere prima i più recenti (i cambi dominio nuovi).
            for (text in texts.asReversed()) {
                for (match in TELEGRAM_DOMAIN_REGEX.findAll(text)) {
                    val normalized = match.value
                        .replace("[.]", ".")
                        .replace("(.)", ".")
                        .lowercase()
                    normalizeBaseUrl(normalized)?.let { if (it !in found) found.add(it) }
                }
            }
        }
        if (found.isNotEmpty()) {
            Log.i(TAG, "Domini scoperti dal canale Telegram: $found")
        }
        return found
    }

    /**
     * Percorso di diagnostica: se tra i domini scoperti dal Telegram qualcuno
     * risponde con i marker del nuovo stack del sito (Next.js, nome
     * "Streaming-Community" con trattino) significa che il sito è migrato e
     * che il provider attuale (stack Inertia) non sarà più compatibile finché
     * non viene aggiornato. Logga solo nei fallimenti, per rendere i log
     * del plugin auto-esplicativi.
     */
    private suspend fun logIfSiteMigrated(discovered: List<String>) {
        for (candidate in discovered) {
            val html = fetchHtml(candidate) ?: continue
            if (html.contains("Streaming-Community") || html.contains("streaming-community")) {
                Log.w(
                    TAG,
                    "Il sito StreamingCommunity sembra migrato su un nuovo dominio/stack: " +
                        "$candidate (nuovo stack non ancora supportato dal provider)"
                )
                return
            }
        }
    }

    /** Recupera il testo della homepage con timeout, oppure null su qualsiasi errore. */
    private suspend fun fetchHtml(url: String): String? = withTimeoutOrNull(VERIFY_TIMEOUT_MS) {
        runCatching { app.get(url).text }.getOrNull()
    }

    /**
     * Scarica l'override remoto dei domini. Qualsiasi errore (404, timeout,
     * JSON malformato) restituisce una lista vuota: è un percorso di
     * miglioramento opzionale, non mai bloccante.
     */
    private suspend fun fetchRemoteDomains(): List<String> {
        val text = withTimeoutOrNull(REMOTE_TIMEOUT_MS) {
            runCatching { app.get(REMOTE_CONFIG_URL).text }.getOrNull()
        } ?: return emptyList()
        return runCatching {
            val array = JSONObject(text).optJSONArray("domains") ?: return@runCatching emptyList()
            (0 until array.length()).mapNotNull { i -> normalizeBaseUrl(array.optString(i)) }
        }.getOrNull() ?: emptyList()
    }
}