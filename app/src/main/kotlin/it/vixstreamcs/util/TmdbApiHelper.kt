package it.vixstreamcs.util

import com.lagradost.cloudstream3.ErrorLoadingException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Helper per chiamate API con retry e timeout.
 *
 * - Retry con backoff esponenziale + jitter per errori di rete
 * - Timeout configurabile per ogni richiesta (default 15s)
 * - Gli errori client (4xx: 401/403/404/429) non vengono ritentati
 *
 * Uso:
 *   val res = TmdbApiHelper.apiCall { app.get(url).parsedSafe<TmdbDetails>() }
 */
object TmdbApiHelper {

    const val DEFAULT_TIMEOUT_MS = 15_000L
    const val MAX_RETRIES = 3
    private const val INITIAL_DELAY_MS = 500L
    private const val MAX_DELAY_MS = 4_000L

    /**
     * Esegue una chiamata con timeout e retry automatico.
     *
     * @param timeoutMs timeout per singolo tentativo
     * @param maxRetries numero massimo di tentativi totali
     * @param block blocco da eseguire (la chiamata HTTP)
     * @throws ErrorLoadingException se tutte le retry falliscono
     */
    suspend fun <T> apiCall(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        maxRetries: Int = MAX_RETRIES,
        block: suspend () -> T
    ): T {
        var lastException: Throwable? = null

        repeat(maxRetries) { attempt ->
            try {
                return withTimeout(timeoutMs) { block() }
            } catch (e: Exception) {
                // Gli errori client (4xx) non meritano retry
                if (isClientError(e)) throw mapToApiException(e)

                lastException = e

                if (attempt < maxRetries - 1) {
                    delay(calculateBackoffDelay(attempt))
                }
            }
        }

        throw mapToApiException(lastException)
    }

    /** Backoff esponenziale con jitter ±20% (evita thundering herd). */
    private fun calculateBackoffDelay(attempt: Int): Long {
        val exponentialDelay = INITIAL_DELAY_MS * 2.0.pow(attempt.toDouble())
        val cappedDelay = min(exponentialDelay, MAX_DELAY_MS.toDouble())
        val jitter = cappedDelay * 0.2 * (Random.nextDouble() - 0.5)
        return (cappedDelay + jitter).toLong()
    }

    /** Errori client (4xx): la retry non aiuterebbe. */
    private fun isClientError(e: Throwable): Boolean {
        val message = e.message?.lowercase() ?: return false
        return CLIENT_ERROR_MARKERS.any { message.contains(it) }
    }

    private val CLIENT_ERROR_MARKERS = listOf(
        "400", "401", "403", "404", "429",
        "bad request", "unauthorized", "forbidden", "not found"
    )

    /** Mappa le eccezioni a ErrorLoadingException con messaggi comprensibili per l'utente. */
    private fun mapToApiException(e: Throwable?): ErrorLoadingException {
        return when {
            e == null -> ErrorLoadingException("Errore sconosciuto durante la chiamata API")
            e is SocketTimeoutException -> ErrorLoadingException("Timeout: il server non ha risposto")
            e is UnknownHostException -> ErrorLoadingException("Impossibile raggiungere il server")
            e is kotlinx.coroutines.TimeoutCancellationException ->
                ErrorLoadingException("Timeout della richiesta")
            e.message?.contains("401") == true -> ErrorLoadingException("API key TMDB non valida")
            e.message?.contains("403") == true -> ErrorLoadingException("API key TMDB negata")
            e.message?.contains("404") == true -> ErrorLoadingException("Risorsa non trovata su TMDB")
            e.message?.contains("429") == true ->
                ErrorLoadingException("Rate limit TMDB superato, riprova più tardi")
            else -> ErrorLoadingException("Errore API: ${e.message ?: "sconosciuto"}")
        }
    }
}