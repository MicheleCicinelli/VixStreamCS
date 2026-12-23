package it.vixstreamcs

import android.util.Log
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Provider StreamingCommunity (dominio corrente gestito da [DomainResolver]).
 *
 * Catalogo, ricerca e dettagli vengono dal sito; il recupero dei link usa
 * due percorsi alternativi:
 *  - il player nativo del sito (iframe -> embed VixCloud) via [VixCloudExtractor];
 *  - VixSrc usando il tmdb_id esposto dal sito, via [VixSrcExtractor].
 *
 * I segmenti HLS sono scaricabili (verificato end-to-end), quindi il tasto
 * download di CloudStream funziona.
 */
class StreamingCommunity(
    override var lang: String = "it",
    customBaseUrl: String? = null
) : MainAPI() {

    private val customBaseUrl = customBaseUrl
    private var resolved = false

    private var siteRootUrl = DomainResolver.FALLBACK_BASE_URL
    private var siteHost = siteRootUrl.toHttpUrl().host
    private var cdnHost = "cdn.$siteHost"

    private var inertiaVersion = ""
    private var decodedXsrfToken = ""
    private val headers = mapOf(
        "Cookie" to "",
        "X-Inertia" to true.toString(),
        "X-Inertia-Version" to inertiaVersion,
        "X-Requested-With" to "XMLHttpRequest",
    ).toMutableMap()

    override var mainUrl = siteRootUrl + lang
    override var name = Companion.name
    override val supportedTypes =
        setOf(TvType.Movie, TvType.TvSeries, TvType.Cartoon, TvType.Documentary)
    override val hasMainPage = true

    companion object {
        const val name = "StreamingCommunity"
        const val TAG = "StreamingCommunity"
    }

    override val mainPage = mainPageOf(
        SliderFetchRequestSlider(name = "top10", genre = null).toJson() to "Slider",
        SliderFetchRequestSlider(name = "trending", genre = null).toJson() to "Slider",
        SliderFetchRequestSlider(name = "latest", genre = null).toJson() to "Slider",
        SliderFetchRequestSlider(name = "upcoming", genre = null).toJson() to "Slider",
        GenreRequest(nameEN = "Animation", nameIT = "Animazione", id = 19).toJson() to "Genre",
        GenreRequest(nameEN = "Adventure", nameIT = "Avventura", id = 11).toJson() to "Genre",
        GenreRequest(nameEN = "Action", nameIT = "Azione", id = 4).toJson() to "Genre",
        GenreRequest(nameEN = "Comedy", nameIT = "Commedia", id = 12).toJson() to "Genre",
        GenreRequest(nameEN = "Crime", nameIT = "Crime", id = 2).toJson() to "Genre",
        GenreRequest(nameEN = "Documentary", nameIT = "Documentario", id = 24).toJson() to "Genre",
        GenreRequest(nameEN = "Drama", nameIT = "Dramma", id = 1).toJson() to "Genre",
        GenreRequest(nameEN = "Family", nameIT = "Famiglia", id = 16).toJson() to "Genre",
        GenreRequest(nameEN = "Science Fiction", nameIT = "Fantascienza", id = 10).toJson() to "Genre",
        GenreRequest(nameEN = "Fantasy", nameIT = "Fantasy", id = 8).toJson() to "Genre",
        GenreRequest(nameEN = "Horror", nameIT = "Horror", id = 7).toJson() to "Genre",
        GenreRequest(nameEN = "Reality", nameIT = "Reality", id = 18).toJson() to "Genre",
        GenreRequest(nameEN = "Romance", nameIT = "Romance", id = 15).toJson() to "Genre",
        GenreRequest(nameEN = "Thriller", nameIT = "Thriller", id = 5).toJson() to "Genre",
    )

    /** Risolve il dominio alla prima chiamata e aggiorna mainUrl/CDN. */
    private suspend fun ensureResolved() {
        if (resolved) return
        val root = DomainResolver.resolve(customBaseUrl)
        resolved = true
        siteRootUrl = root
        siteHost = root.toHttpUrl().host
        cdnHost = "cdn.$siteHost"
        mainUrl = siteRootUrl + lang
    }

    /** Riscrive l'host di un URL memorizzato da una sessione precedente. */
    private fun refreshHost(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val currentHost = siteRootUrl.toHttpUrl().host
        return if (parsed.host != currentHost) url.replace(parsed.host, currentHost) else url
    }

    // ------------------------------------------------------------------
    // Parsing Inertia: il sito risponde sia con HTML (data-page) sia,
    // con header X-Inertia, con JSON diretto. Supportiamo entrambi.
    // ------------------------------------------------------------------

    private fun isHtmlPayload(payload: String): Boolean {
        val trimmed = payload.trimStart()
        return trimmed.startsWith("<") || trimmed.contains("<!DOCTYPE", ignoreCase = true)
    }

    private fun extractInertiaPageJson(html: String): String? {
        val dataPageRaw = org.jsoup.Jsoup.parse(html).selectFirst("#app")?.attr("data-page")
        if (dataPageRaw.isNullOrBlank()) return null
        return Parser.unescapeEntities(dataPageRaw, true)
    }

    private fun inertiaJsonOf(payload: String): String? {
        if (payload.isBlank()) return null
        return if (isHtmlPayload(payload)) extractInertiaPageJson(payload) else payload
    }

    private fun parseTitlePage(payload: String): ScTitlePage? {
        val json = inertiaJsonOf(payload) ?: return null
        return runCatching { parseJson<ScTitlePage>(json) }.getOrNull()
    }

    private fun parseBrowseTitles(payload: String): List<ScTitle> {
        val json = inertiaJsonOf(payload) ?: return emptyList()
        return runCatching { parseJson<ScBrowse>(json) }.getOrNull()?.props?.titles ?: emptyList()
    }

    // ------------------------------------------------------------------
    // Header e sessione (cookie + CSRF per le API Inertia)
    // ------------------------------------------------------------------

    private suspend fun setupHeaders() {
        val response = app.get("$mainUrl/archive")
        val cookieJar = linkedMapOf<String, String>()
        response.cookies.forEach { cookieJar[it.key] = it.value }

        val csrfResponse = app.get(
            "${siteRootUrl}sanctum/csrf-cookie",
            headers = mapOf(
                "Referer" to "$mainUrl/",
                "X-Requested-With" to "XMLHttpRequest"
            )
        )
        csrfResponse.cookies.forEach { cookieJar[it.key] = it.value }

        headers["Cookie"] = cookieJar.entries.joinToString("; ") { "${it.key}=${it.value}" }
        decodedXsrfToken = cookieJar["XSRF-TOKEN"]
            ?.let { URLDecoder.decode(it, StandardCharsets.UTF_8.name()) }
            ?: ""

        val inertiaPageObject = response.document.select("#app").attr("data-page")
        inertiaVersion = inertiaPageObject
            .substringAfter("\"version\":\"")
            .substringBefore("\"")
        headers["X-Inertia-Version"] = inertiaVersion
    }

    private suspend fun ensureHeaders() {
        if (headers["Cookie"].isNullOrEmpty()) setupHeaders()
    }

    private fun getSliderFetchHeaders(): Map<String, String> {
        return mapOf(
            "Cookie" to (headers["Cookie"] ?: ""),
            "X-Requested-With" to "XMLHttpRequest",
            "X-XSRF-TOKEN" to decodedXsrfToken,
            "Referer" to "$mainUrl/",
            "Accept" to "application/json, text/plain, */*",
            "Content-Type" to "application/json",
            "Origin" to siteRootUrl.removeSuffix("/")
        )
    }

    // ------------------------------------------------------------------
    // Catalogo e ricerca
    // ------------------------------------------------------------------

    private fun imageOf(images: List<ScImage>?, vararg types: String): String? {
        val matching = images?.filter { it.type in types && !it.filename.isNullOrBlank() } ?: return null
        return (matching.firstOrNull { it.lang == "it" } ?: matching.first()).filename
    }

    private fun titlePoster(title: ScTitle): String? {
        val poster = imageOf(title.images, "poster") ?: return null
        return "https://$cdnHost/images/$poster"
    }

    private fun titleBackground(title: ScTitle): String? {
        val background = imageOf(title.images, "background") ?: return null
        return "https://$cdnHost/images/$background"
    }

    private fun searchResponseBuilder(list: List<ScTitle>): List<SearchResponse> {
        return list.filter { it.type == "movie" || it.type == "tv" }.map { title ->
            val url = "$mainUrl/titles/${title.id}-${title.slug}"
            val poster = titlePoster(title)
            if (title.type == "tv") {
                newTvSeriesSearchResponse(title.name ?: "Senza titolo", url) {
                    posterUrl = poster
                }
            } else {
                newMovieSearchResponse(title.name ?: "Senza titolo", url) {
                    posterUrl = poster
                }
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        ensureResolved()
        ensureHeaders()

        val body = request.data
        return when (request.name) {
            "Slider" -> {
                val slider = parseJson<SliderFetchRequestSlider>(body)
                val payload = "{\"sliders\":[${slider.toJson()}]}"
                val response = app.post(
                    "${siteRootUrl}api/sliders/fetch?lang=$lang",
                    headers = getSliderFetchHeaders(),
                    requestBody = payload.toRequestBody()
                )
                val text = response.body.string()
                if (text.isBlank() || isHtmlPayload(text)) return null
                val sliderList = runCatching { parseJson<List<ScSlider>>(text) }.getOrNull() ?: return null
                val first = sliderList.firstOrNull() ?: return null
                val items = searchResponseBuilder(first.titles ?: emptyList())
                if (items.isEmpty()) return null
                newHomePageResponse(
                    HomePageList(
                        name = first.label?.ifBlank { first.name ?: "Slider" } ?: "Slider",
                        list = items,
                        isHorizontalImages = false
                    ),
                    hasNext = false
                )
            }
            "Genre" -> {
                val genre = parseJson<GenreRequest>(body)
                val response = app.get(
                    "${siteRootUrl}$lang/archive",
                    params = mapOf(
                        "page" to page.toString(),
                        "lang" to lang,
                        "genre[]" to genre.id.toString()
                    ),
                    headers = getSliderFetchHeaders(),
                )
                val text = response.body.string()
                // L'endpoint archive risponde JSON (paginator Laravel) quando
                // vengono inviati gli header XHR; in HTML non c'è uno shape
                // equivalente, quindi in quel caso la sezione resta vuota.
                val archive = if (isHtmlPayload(text)) null
                    else runCatching { parseJson<ScArchive>(text) }.getOrNull()
                val titles = archive?.data ?: emptyList()
                if (titles.isEmpty()) return null
                val hasNext = (archive?.currentPage ?: page) < (archive?.lastPage ?: page + 1)
                val name = if (lang == "en") genre.nameEN else genre.nameIT
                newHomePageResponse(
                    HomePageList(name = name, list = searchResponseBuilder(titles)),
                    hasNext = hasNext
                )
            }
            else -> null
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        ensureResolved()
        val response = app.get("$mainUrl/search", params = mapOf("q" to query))
        val titles = parseBrowseTitles(response.body.string())
        return searchResponseBuilder(titles)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        ensureResolved()
        val params = mutableMapOf("q" to query)
        if (page > 1) params["page"] = page.toString()
        val response = app.get("$mainUrl/search", params = params)
        val titles = parseBrowseTitles(response.body.string())
        val items = searchResponseBuilder(titles)
        val hasNext = items.isNotEmpty() && items.size >= 60
        return newSearchResponseList(items, hasNext = hasNext)
    }

    // ------------------------------------------------------------------
    // Load (film e serie)
    // ------------------------------------------------------------------

    override suspend fun load(url: String): LoadResponse {
        ensureResolved()
        ensureHeaders()
        val actualUrl = refreshHost(url)
        val response = app.get(actualUrl, headers = headers)
        var page = parseTitlePage(response.body.string())
        if (page == null) {
            // X-Inertia può restituire 409 se la versione in cache non è più
            // valida (deploy del sito): riprovo con una richiesta semplice.
            Log.w(TAG, "Caricamento X-Inertia fallito, riprovo senza header")
            page = parseTitlePage(app.get(actualUrl).body.string())
        }
        page ?: throw ErrorLoadingException("Impossibile leggere la pagina del titolo")
        val props = page.props ?: throw ErrorLoadingException("Pagina del titolo senza props")
        val title = props.title ?: throw ErrorLoadingException("Titolo non trovato nella pagina")

        val poster = titlePoster(title)
        val background = titleBackground(title)
        val genres = title.genres?.mapNotNull { it.name } ?: emptyList()
        val year = title.releaseDate?.substringBefore('-')?.toIntOrNull()
        val related = props.sliders?.firstOrNull()?.titles?.let { searchResponseBuilder(it) }
        val trailers = title.trailers?.mapNotNull { tr ->
            tr.youtubeId?.let { "https://www.youtube.com/watch?v=$it" }
        }

        return if (title.type == "tv") {
            val episodes = getEpisodes(props)
            newTvSeriesLoadResponse(
                title.name ?: "Senza titolo",
                actualUrl,
                TvType.TvSeries,
                episodes
            ) {
                posterUrl = poster
                backgroundPosterUrl = background
                tags = genres
                this.episodes = episodes
                this.year = year
                plot = title.plot
                title.age?.let { contentRating = "$it+" }
                recommendations = related
                title.imdbId?.let { addImdbId(it) }
                title.tmdbId?.let { addTMDbId(it.toString()) }
                addActors(title.mainActors?.mapNotNull { it.name })
                addScore(title.score)
                if (!trailers.isNullOrEmpty()) addTrailer(trailers)
            }
        } else {
            val data = ScLoadData(
                url = "$mainUrl/iframe/${title.id}&canPlayFHD=1",
                type = "movie",
                tmdbId = title.tmdbId
            )
            newMovieLoadResponse(
                title.name ?: "Senza titolo",
                actualUrl,
                TvType.Movie,
                dataUrl = data.toJson()
            ) {
                posterUrl = poster
                backgroundPosterUrl = background
                tags = genres
                this.year = year
                plot = title.plot
                title.age?.let { contentRating = "$it+" }
                recommendations = related
                addActors(title.mainActors?.mapNotNull { it.name })
                addScore(title.score)
                title.imdbId?.let { addImdbId(it) }
                title.tmdbId?.let { addTMDbId(it.toString()) }
                title.runtime?.let { duration = it }
                if (!trailers.isNullOrEmpty()) addTrailer(trailers)
            }
        }
    }

    private suspend fun getEpisodes(props: ScTitleProps): List<Episode> {
        val title = props.title ?: return emptyList()
        val episodeList = mutableListOf<Episode>()
        val cdnBase = props.cdnUrl?.takeIf { it.isNotBlank() } ?: "https://$cdnHost"

        title.seasons?.forEach { season ->
            val seasonNumber = season.number ?: return@forEach
            val episodes = if (seasonNumber == props.loadedSeason?.number) {
                props.loadedSeason?.episodes
            } else {
                runCatching {
                    val url = "$mainUrl/titles/${title.id}-${title.slug}/season-$seasonNumber"
                    var loaded = parseTitlePage(app.get(url, headers = headers).body.string())
                        ?.props?.loadedSeason?.episodes
                    if (loaded == null) {
                        loaded = parseTitlePage(app.get(url).body.string())
                            ?.props?.loadedSeason?.episodes
                    }
                    loaded
                }.getOrNull()
            } ?: emptyList()

            episodes.forEach { ep ->
                val epPoster = imageOf(ep.images, "cover", "poster")?.let { "$cdnBase/images/$it" }
                val loadData = ScLoadData(
                    url = "$mainUrl/iframe/${title.id}?episode_id=${ep.id}&canPlayFHD=1",
                    type = "tv",
                    tmdbId = title.tmdbId,
                    seasonNumber = seasonNumber,
                    episodeNumber = ep.number
                )
                episodeList.add(
                    newEpisode(loadData.toJson()) {
                        name = ep.name ?: "Episodio ${ep.number ?: ""}"
                        posterUrl = epPoster
                        description = ep.plot
                        episode = ep.number
                        this.season = seasonNumber
                        runTime = ep.duration
                    }
                )
            }
        }

        return episodeList
    }

    // ------------------------------------------------------------------
    // Link: doppio percorso con fallback isolato
    // ------------------------------------------------------------------

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ensureResolved()
        if (data.isEmpty()) return false
        val loadData = parseJson<ScLoadData>(data)

        var linkCount = 0
        val countingCallback: (ExtractorLink) -> Unit = { link ->
            linkCount++
            callback(link)
        }

        // Percorso 1: player nativo del sito (iframe -> embed VixCloud)
        try {
            val iframeUrl = refreshHost(loadData.url)
            val response = app.get(iframeUrl).document
            val iframeSrc = response.select("iframe").attr("src")
            if (iframeSrc.isNotBlank()) {
                VixCloudExtractor().getUrl(
                    url = iframeSrc,
                    referer = siteRootUrl,
                    subtitleCallback = subtitleCallback,
                    callback = countingCallback
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Percorso iframe VixCloud fallito", e)
        }

        // Percorso 2: VixSrc via tmdb_id esposto dal sito
        val tmdbId = loadData.tmdbId
        if (tmdbId != null) {
            try {
                val vixUrl = if (loadData.type == "movie") {
                    "https://vixsrc.to/movie/$tmdbId"
                } else {
                    "https://vixsrc.to/tv/$tmdbId/${loadData.seasonNumber ?: 1}/${loadData.episodeNumber ?: 1}"
                }
                VixSrcExtractor().getUrl(
                    url = vixUrl,
                    referer = "https://vixsrc.to/",
                    subtitleCallback = subtitleCallback,
                    callback = countingCallback
                )
            } catch (e: Exception) {
                Log.w(TAG, "Percorso VixSrc fallito", e)
            }
        }

        return linkCount > 0
    }
}

// ----------------------------------------------------------------------
// Modelli JSON (shape verificata sul sito live, dicembre 2026)
// ----------------------------------------------------------------------

data class ScImage(
    @JsonProperty("filename") val filename: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("lang") val lang: String? = null
)

data class ScGenre(
    @JsonProperty("name") val name: String? = null
)

data class ScActor(
    @JsonProperty("name") val name: String? = null
)

data class ScTrailer(
    @JsonProperty("youtube_id") val youtubeId: String? = null,
    @JsonProperty("name") val name: String? = null
)

data class ScSeason(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("number") val number: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("plot") val plot: String? = null,
    @JsonProperty("episodes_count") val episodesCount: Int? = null
)

data class ScEpisode(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("number") val number: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("plot") val plot: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("images") val images: List<ScImage>? = null
)

data class ScLoadedSeason(
    @JsonProperty("id") val id: Int? = null,
    @JsonProperty("number") val number: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("plot") val plot: String? = null,
    @JsonProperty("episodes") val episodes: List<ScEpisode>? = null
)

data class ScTitle(
    @JsonProperty("id") val id: Int = 0,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("score") val score: String? = null,
    @JsonProperty("age") val age: Int? = null,
    @JsonProperty("plot") val plot: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
    @JsonProperty("tmdb_id") val tmdbId: Int? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    @JsonProperty("seasons_count") val seasonsCount: Int? = null,
    @JsonProperty("seasons") val seasons: List<ScSeason>? = null,
    @JsonProperty("genres") val genres: List<ScGenre>? = null,
    @JsonProperty("main_actors") val mainActors: List<ScActor>? = null,
    @JsonProperty("trailers") val trailers: List<ScTrailer>? = null,
    @JsonProperty("images") val images: List<ScImage>? = null
)

data class ScSlider(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("label") val label: String? = null,
    @JsonProperty("titles") val titles: List<ScTitle>? = null
)

data class ScTitleProps(
    @JsonProperty("title") val title: ScTitle? = null,
    @JsonProperty("loadedSeason") val loadedSeason: ScLoadedSeason? = null,
    @JsonProperty("sliders") val sliders: List<ScSlider>? = null,
    @JsonProperty("cdn_url") val cdnUrl: String? = null
)

data class ScTitlePage(
    @JsonProperty("props") val props: ScTitleProps? = null
)

data class ScBrowseProps(
    @JsonProperty("titles") val titles: List<ScTitle>? = null,
    @JsonProperty("totalCount") val totalCount: Int? = null
)

data class ScBrowse(
    @JsonProperty("props") val props: ScBrowseProps? = null
)

data class ScArchive(
    @JsonProperty("data") val data: List<ScTitle>? = null,
    @JsonProperty("current_page") val currentPage: Int? = null,
    @JsonProperty("last_page") val lastPage: Int? = null
)

/** Dati serializzati nell'URL dei link (passano da load a loadLinks). */
data class ScLoadData(
    @JsonProperty("url") val url: String,
    @JsonProperty("type") val type: String,
    @JsonProperty("tmdbId") val tmdbId: Int? = null,
    @JsonProperty("seasonNumber") val seasonNumber: Int? = null,
    @JsonProperty("episodeNumber") val episodeNumber: Int? = null
)

/** Richieste per le voci della home page. */
data class SliderFetchRequestSlider(
    @JsonProperty("name") val name: String,
    @JsonProperty("genre") val genre: Int? = null
)

data class GenreRequest(
    @JsonProperty("nameEN") val nameEN: String,
    @JsonProperty("nameIT") val nameIT: String,
    @JsonProperty("id") val id: Int
)