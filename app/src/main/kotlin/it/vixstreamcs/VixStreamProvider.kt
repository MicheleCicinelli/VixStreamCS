package it.vixstreamcs

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import it.vixstreamcs.util.TmdbApiHelper
import kotlinx.coroutines.*

class VixStreamCS : MainAPI() {
    override var name = "VixStreamCS"
    override var mainUrl = "https://vixsrc.to"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "it"
    override val hasMainPage = true

    private val tmdbAPI = "https://api.themoviedb.org/3"

    // BuildConfig generato da local.properties (vedi build.gradle.kts)
    private val apiKey: String = BuildConfig.TMDB_API_KEY.also {
        if (it.isBlank()) {
            throw IllegalStateException(
                "TMDB_API_KEY non impostata. Aggiungila in local.properties"
            )
        }
    }

    override val mainPage = mainPageOf(
        "$tmdbAPI/trending/all/day?language=it-IT&api_key=$apiKey" to "In Tendenza",
        "$tmdbAPI/movie/popular?language=it-IT&api_key=$apiKey" to "Film Popolari",
        "$tmdbAPI/tv/popular?language=it-IT&api_key=$apiKey" to "Serie TV Popolari",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=28&sort_by=popularity.desc" to "Film d'Azione",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=12&sort_by=popularity.desc" to "Film d'Avventura",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=16&sort_by=popularity.desc" to "Animazione",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=35&sort_by=popularity.desc" to "Commedie",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=18&sort_by=popularity.desc" to "Drammatici",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=14&sort_by=popularity.desc" to "Fantasy",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=27&sort_by=popularity.desc" to "Horror",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=878&sort_by=popularity.desc" to "Fantascienza",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=53&sort_by=popularity.desc" to "Thriller",
        "$tmdbAPI/discover/movie?language=it-IT&api_key=$apiKey&with_genres=10749&sort_by=popularity.desc" to "Romantici",
        "$tmdbAPI/movie/top_rated?language=it-IT&api_key=$apiKey" to "Film Più Votati",
        "$tmdbAPI/tv/top_rated?language=it-IT&api_key=$apiKey" to "Serie TV Più Votate"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "${request.data}&page=$page"
        val response = TmdbApiHelper.apiCall {
            app.get(url).parsedSafe<TmdbResults>()
        }
        val home = response?.results?.mapNotNull { it.toSearchResponse() }
            ?: throw ErrorLoadingException("Nessun risultato da TMDB")
        return newHomePageResponse(request.name, home)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "$tmdbAPI/search/multi?language=it-IT&api_key=$apiKey&query=$encodedQuery&include_adult=true"
        val response = TmdbApiHelper.apiCall {
            app.get(url).parsedSafe<TmdbResults>()
        }
        return response?.results?.mapNotNull { it.toSearchResponse() } ?: emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val data = if (url.startsWith("{")) {
            parseJson<TmdbData>(url)
        } else if (url.contains("themoviedb.org")) {
            val id = url.substringAfterLast("/").substringBefore("?").toIntOrNull()
                ?: throw ErrorLoadingException("ID TMDB non valido")
            val type = if (url.contains("/movie/")) "movie" else "tv"
            TmdbData(id, type)
        } else {
            url.toIntOrNull()?.let { TmdbData(it, "movie") }
                ?: throw ErrorLoadingException("Formato URL non supportato: $url")
        }

        val append = "external_ids,videos,credits,recommendations"
        val resUrl = if (data.type == "movie") {
            "$tmdbAPI/movie/${data.id}?language=it-IT&api_key=$apiKey&append_to_response=$append"
        } else {
            "$tmdbAPI/tv/${data.id}?language=it-IT&api_key=$apiKey&append_to_response=$append"
        }

        val res = TmdbApiHelper.apiCall {
            app.get(resUrl).parsedSafe<TmdbDetails>()
        } ?: throw ErrorLoadingException("Errore nel caricamento dei dettagli da TMDB")

        val trailerUrl = res.videos?.results
            ?.firstOrNull { it.type == "Trailer" && it.site == "YouTube" && it.language == "it" }
            ?.key?.let { "https://www.youtube.com/watch?v=$it" }
            ?: res.videos?.results
                ?.firstOrNull { it.type == "Trailer" && it.site == "YouTube" }
                ?.key?.let { "https://www.youtube.com/watch?v=$it" }

        return if (data.type == "movie") {
            newMovieLoadResponse(res.title ?: res.name ?: "", url, TvType.Movie, data.toJson()) {
                this.posterUrl = getImageUrl(res.posterPath)
                this.backgroundPosterUrl = getImageUrl(res.backdropPath, true)
                this.year = res.releaseDate?.split("-")?.firstOrNull()?.toIntOrNull()
                this.plot = res.overview
                this.addTMDbId(res.id.toString())
                this.addScore(res.voteAverage?.toString())
                this.addTrailer(trailerUrl)
            }
        } else {
            val episodes = mutableListOf<Episode>()
            coroutineScope {
                res.seasons?.map { season ->
                    async {
                        val sUrl = "$tmdbAPI/tv/${res.id}/season/${season.seasonNumber}?language=it-IT&api_key=$apiKey"
                        val seasonData = TmdbApiHelper.apiCall {
                            app.get(sUrl).parsedSafe<TmdbSeason>()
                        }
                        seasonData?.episodes?.map { ep ->
                            newEpisode(
                                TmdbData(res.id, "tv", season.seasonNumber, ep.episodeNumber).toJson()
                            ) {
                                this.name = ep.name
                                this.season = season.seasonNumber
                                this.episode = ep.episodeNumber
                                this.posterUrl = getImageUrl(ep.stillPath)
                                this.description = ep.overview
                            }
                        }
                    }
                }?.awaitAll()?.filterNotNull()?.flatten()?.let {
                    episodes.addAll(it)
                }
            }

            newTvSeriesLoadResponse(res.name ?: res.title ?: "", url, TvType.TvSeries, episodes) {
                this.posterUrl = getImageUrl(res.posterPath)
                this.backgroundPosterUrl = getImageUrl(res.backdropPath, true)
                this.year = res.firstAirDate?.split("-")?.firstOrNull()?.toIntOrNull()
                this.plot = res.overview
                this.addTMDbId(res.id.toString())
                this.addScore(res.voteAverage?.toString())
                this.addTrailer(trailerUrl)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val tmdbData = parseJson<TmdbData>(data)

        val season = tmdbData.season ?: 1
        val episode = tmdbData.episode ?: 1

        val vixUrl = if (tmdbData.type == "movie") {
            "https://vixsrc.to/movie/${tmdbData.id}"
        } else {
            "https://vixsrc.to/tv/${tmdbData.id}/$season/$episode"
        }
        val vidEmUrl = if (tmdbData.type == "movie") {
            "https://videm.cc/embed/movie/${tmdbData.id}"
        } else {
            "https://videm.cc/embed/tv/${tmdbData.id}/$season/$episode"
        }

        // Catena di sorgenti: VixSrc (principale) poi VidEm (fallback).
        // Ogni sorgente è isolata in un try/catch così che una fonte non
        // disponibile non blocchi le altre; il numero di link trovati
        // decide se la richiesta è andata a buon fine.
        var linkCount = 0
        val countingCallback: (ExtractorLink) -> Unit = { link ->
            linkCount++
            callback(link)
        }

        try {
            VixSrcExtractor().getUrl(
                url = vixUrl,
                referer = "https://vixsrc.to/",
                subtitleCallback = subtitleCallback,
                callback = countingCallback
            )
        } catch (e: Exception) {
            Log.w("VixStreamCS", "VixSrc non disponibile", e)
        }

        try {
            VidEmExtractor().getUrl(
                url = vidEmUrl,
                referer = "https://videm.cc/",
                subtitleCallback = subtitleCallback,
                callback = countingCallback
            )
        } catch (e: Exception) {
            Log.w("VixStreamCS", "VidEm non disponibile", e)
        }

        return linkCount > 0
    }

    private fun getImageUrl(path: String?, original: Boolean = false): String? {
        if (path == null) return null
        val size = if (original) "original" else "w500"
        return "https://image.tmdb.org/t/p/$size$path"
    }

    private fun TmdbResult.toSearchResponse(): SearchResponse? {
        val mediaType = this.mediaType ?: if (this.title != null) "movie" else "tv"
        if (mediaType == "person") return null
        val type = if (mediaType == "movie") TvType.Movie else TvType.TvSeries
        return if (type == TvType.Movie) {
            newMovieSearchResponse(
                this.title ?: this.name ?: return null,
                TmdbData(this.id, "movie").toJson(),
                type
            ) {
                this.posterUrl = getImageUrl(this@toSearchResponse.posterPath)
            }
        } else {
            newTvSeriesSearchResponse(
                this.name ?: this.title ?: return null,
                TmdbData(this.id, "tv").toJson(),
                type
            ) {
                this.posterUrl = getImageUrl(this@toSearchResponse.posterPath)
            }
        }
    }
}

data class TmdbData(
    @JsonProperty("id") val id: Int,
    @JsonProperty("type") val type: String,
    @JsonProperty("season") val season: Int? = null,
    @JsonProperty("episode") val episode: Int? = null
)

data class TmdbResults(
    @JsonProperty("results") val results: List<TmdbResult>? = null
)

data class TmdbResult(
    @JsonProperty("id") val id: Int,
    @JsonProperty("media_type") val mediaType: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null
)

data class TmdbDetails(
    @JsonProperty("id") val id: Int,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("seasons") val seasons: List<TmdbSeasonInfo>? = null,
    @JsonProperty("videos") val videos: TmdbVideos? = null
)

data class TmdbVideos(
    @JsonProperty("results") val results: List<TmdbVideo>? = null
)

data class TmdbVideo(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("site") val site: String? = null,
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("iso_639_1") val language: String? = null
)

data class TmdbSeasonInfo(
    @JsonProperty("season_number") val seasonNumber: Int
)

data class TmdbSeason(
    @JsonProperty("episodes") val episodes: List<TmdbEpisode>? = null
)

data class TmdbEpisode(
    @JsonProperty("episode_number") val episodeNumber: Int,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null
)
