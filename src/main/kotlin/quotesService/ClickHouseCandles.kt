package quotesService

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64

data class ClickHouseConfig(
    val endpoint: String,
    val database: String,
    val table: String,
    val username: String?,
    val password: String?,
    val timeout: Duration
)

class ClickHouseCandleRepository(
    private val config: ClickHouseConfig,
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(config.timeout)
        .build()
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val tableRef = "${safeIdentifier(config.database)}.${safeIdentifier(config.table)}"

    fun supportedCandlePeriods(): Set<String> =
        CANDLE_PERIODS.keys

    suspend fun candles(
        instrumentId: Long,
        period: String,
        fromUnixMs: Long?,
        toUnixMs: Long?
    ): List<CandleResponse> = withContext(Dispatchers.IO) {
        val periodMs = CANDLE_PERIODS[period] ?: return@withContext emptyList()
        val filters = buildList {
            add("instrument_id = $instrumentId")
            if (fromUnixMs != null) add("ts_unix_ms >= $fromUnixMs")
            if (toUnixMs != null) add("ts_unix_ms <= $toUnixMs")
        }.joinToString(" AND ")

        val query = """
            SELECT
                instrument_id,
                intDiv(ts_unix_ms, $periodMs) * $periodMs AS bucket_ts_unix_ms,
                argMin(price, tuple(ts_unix_ms, seq_no)) AS open_price_kopecks,
                max(price) AS high_price_kopecks,
                min(price) AS low_price_kopecks,
                argMax(price, tuple(ts_unix_ms, seq_no)) AS close_price_kopecks,
                sum(qty) AS volume_lots
            FROM $tableRef
            WHERE $filters
            GROUP BY instrument_id, bucket_ts_unix_ms
            ORDER BY bucket_ts_unix_ms
            FORMAT JSONEachRow
        """.trimIndent()

        executeJsonEachRow(query).map { row ->
            CandleResponse(
                instrumentId = row.instrumentId,
                period = period,
                tsUnixMs = row.bucketTsUnixMs,
                openPriceKopecks = row.openPriceKopecks,
                highPriceKopecks = row.highPriceKopecks,
                lowPriceKopecks = row.lowPriceKopecks,
                closePriceKopecks = row.closePriceKopecks,
                volumeLots = row.volumeLots
            )
        }
    }

    private fun executeJsonEachRow(query: String): List<ClickHouseCandleRow> {
        val request = HttpRequest.newBuilder()
            .uri(URI.create("${config.endpoint}?query=${urlEncode(query)}"))
            .timeout(config.timeout)
            .header("Accept", "application/json")
            .applyBasicAuth()
            .POST(HttpRequest.BodyPublishers.noBody())
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() >= 300) {
            throw ClickHouseQueryException("ClickHouse returned ${response.statusCode()}: ${response.body().take(512)}")
        }

        return response.body()
            .lineSequence()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { json.decodeFromString<ClickHouseCandleRow>(it) }
            .toList()
    }

    private fun HttpRequest.Builder.applyBasicAuth(): HttpRequest.Builder {
        val username = config.username?.takeIf { it.isNotBlank() } ?: return this
        val password = config.password.orEmpty()
        val token = "$username:$password".toByteArray(StandardCharsets.UTF_8)
        return header("Authorization", "Basic ${Base64.getEncoder().encodeToString(token)}")
    }

    private fun safeIdentifier(value: String): String {
        require(IDENTIFIER_REGEX.matches(value)) { "Invalid ClickHouse identifier: $value" }
        return value
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8)

    private companion object {
        val CANDLE_PERIODS = linkedMapOf(
            "1m" to 60_000L,
            "5m" to 5 * 60_000L,
            "15m" to 15 * 60_000L,
            "1h" to 60 * 60_000L,
            "1d" to 24 * 60 * 60_000L
        )
        val IDENTIFIER_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")
    }
}

class ClickHouseQueryException(message: String) : RuntimeException(message)

@Serializable
private data class ClickHouseCandleRow(
    @SerialName("instrument_id")
    val instrumentId: Long,
    @SerialName("bucket_ts_unix_ms")
    val bucketTsUnixMs: Long,
    @SerialName("open_price_kopecks")
    val openPriceKopecks: Long,
    @SerialName("high_price_kopecks")
    val highPriceKopecks: Long,
    @SerialName("low_price_kopecks")
    val lowPriceKopecks: Long,
    @SerialName("close_price_kopecks")
    val closePriceKopecks: Long,
    @SerialName("volume_lots")
    val volumeLots: Long
)
