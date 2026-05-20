package quotesService

import com.auth0.jwt.interfaces.JWTVerifier
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.websocket.WebSocketServerSession
import io.ktor.server.websocket.receiveDeserialized
import io.ktor.server.websocket.sendSerialized
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.Instant

fun Routing.quoteRoutes(
    jwtVerifier: JWTVerifier,
    quoteStore: QuoteStore,
    candleRepository: ClickHouseCandleRepository
) {
    authenticate("auth-jwt") {
        get("/me") {
            call.respond(call.quoteProfile())
        }

        get("/quotes/market-price") {
            val instrumentId = call.request.queryParameters["instrumentId"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "instrumentId must be a number"))
            val side = call.request.queryParameters["side"]?.let(MarketSide::parse)
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "side must be BUY or SELL"))
            val quote = quoteStore.latest(instrumentId)
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "PRICE_UNAVAILABLE"))
            val price = quote.marketPriceFor(side)
                ?: return@get call.respond(HttpStatusCode.NotFound, mapOf("error" to "PRICE_UNAVAILABLE"))

            call.respond(
                MarketPriceResponse(
                    instrumentId = instrumentId,
                    side = side.name,
                    priceKopecks = price,
                    tsUnixMs = quote.tsUnixMs
                )
            )
        }

        get("/quotes/current") {
            val instrumentIds = call.request.queryParameters["instrumentIds"]
                ?.split(",")
                ?.mapNotNull { it.trim().toLongOrNull() }
                ?: emptyList()

            call.respond(quoteStore.latest(instrumentIds.distinct()))
        }

        get("/candles") {
            val instrumentId = call.request.queryParameters["instrumentId"]?.toLongOrNull()
                ?: return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "instrumentId must be a number"))
            val period = call.request.queryParameters["period"] ?: DEFAULT_CANDLE_PERIOD
            val supportedPeriods = candleRepository.supportedCandlePeriods()

            if (period !in supportedPeriods) {
                return@get call.respond(
                    HttpStatusCode.BadRequest,
                    mapOf("error" to "period must be one of: ${supportedPeriods.joinToString(",")}")
                )
            }

            val fromRaw = call.request.queryParameters["from"]
            val toRaw = call.request.queryParameters["to"]
            val fromUnixMs = fromRaw?.let { call.parseTimestampParameter("from", it) }
            val toUnixMs = toRaw?.let { call.parseTimestampParameter("to", it) }
            if (fromRaw != null && fromUnixMs == null) return@get
            if (toRaw != null && toUnixMs == null) return@get

            if (fromUnixMs != null && toUnixMs != null && fromUnixMs > toUnixMs) {
                return@get call.respond(HttpStatusCode.BadRequest, mapOf("error" to "from must be less than or equal to to"))
            }

            runCatching {
                candleRepository.candles(
                    instrumentId = instrumentId,
                    period = period,
                    fromUnixMs = fromUnixMs,
                    toUnixMs = toUnixMs
                )
            }.onSuccess { candles ->
                call.respond(candles)
            }.onFailure { error ->
                call.application.environment.log.warn("ClickHouse candles query failed", error)
                call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "ClickHouse is unavailable"))
            }
        }
    }

    webSocket("/quotes") {
        val token = call.request.queryParameters["token"]
            ?: call.request.header(HttpHeaders.Authorization)
                ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substringAfter(" ")
                ?.trim()

        if (token == null || !jwtVerifier.isValidAccessToken(token)) {
            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication is required"))
            return@webSocket
        }

        quoteSocket(quoteStore)
    }
}

private fun ApplicationCall.quoteProfile(): QuoteProfileResponse {
    val payload = principal<JWTPrincipal>()?.payload
        ?: error("No JWT principal")
    val userId = payload.getClaim("userId").asString()
        ?: error("userId missing in token")

    return QuoteProfileResponse(
        id = userId,
        email = payload.getClaim("email").asString()
    )
}

private fun JWTVerifier.isValidAccessToken(token: String): Boolean =
    runCatching {
        verify(token).getClaim("userId").asString() != null
    }.getOrDefault(false)

private enum class MarketSide {
    BUY,
    SELL;

    companion object {
        fun parse(value: String): MarketSide? =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
}

private fun QuoteUpdate.marketPriceFor(side: MarketSide): Long? =
    when (side) {
        MarketSide.BUY -> askPriceKopecks
        MarketSide.SELL -> bidPriceKopecks
    }

private suspend fun WebSocketServerSession.quoteSocket(quoteStore: QuoteStore) {
    val subscriptions = linkedSetOf<Long>()
    val sender = launch {
        quoteStore.stream.collect { quote ->
            if (quote.instrumentId in subscriptions) {
                sendSerialized(quote)
            }
        }
    }

    try {
        while (true) {
            val message = receiveDeserialized<QuoteClientMessage>()
            when (message.action.lowercase()) {
                "subscribe" -> subscribeQuotes(quoteStore, subscriptions, message.instrumentIds)
                "unsubscribe" -> unsubscribeQuotes(subscriptions, message.instrumentIds)
                else -> sendSerialized(QuoteErrorResponse(code = "UNKNOWN_ACTION", message = "Unknown quote action"))
            }
        }
    } finally {
        sender.cancel()
    }
}

private suspend fun WebSocketServerSession.subscribeQuotes(
    quoteStore: QuoteStore,
    subscriptions: LinkedHashSet<Long>,
    instrumentIds: List<Long>
) {
    val next = LinkedHashSet(subscriptions).apply {
        addAll(instrumentIds)
    }

    if (next.size > MAX_SUBSCRIPTIONS_PER_CONNECTION) {
        sendSerialized(
            QuoteErrorResponse(
                code = "LIMIT_EXCEEDED",
                message = "A WebSocket connection can subscribe to at most $MAX_SUBSCRIPTIONS_PER_CONNECTION instruments"
            )
        )
        return
    }

    subscriptions.clear()
    subscriptions.addAll(next)
    sendSerialized(QuoteAckResponse(type = "subscribed", instrumentIds = subscriptions.toList()))
    quoteStore.latest(instrumentIds.distinct()).forEach { quote ->
        sendSerialized(quote)
    }
}

private suspend fun WebSocketServerSession.unsubscribeQuotes(
    subscriptions: LinkedHashSet<Long>,
    instrumentIds: List<Long>
) {
    subscriptions.removeAll(instrumentIds.toSet())
    sendSerialized(QuoteAckResponse(type = "unsubscribed", instrumentIds = subscriptions.toList()))
}

private suspend fun io.ktor.server.application.ApplicationCall.parseTimestampParameter(name: String, value: String): Long? {
    return value.toLongOrNull()
        ?: runCatching { Instant.parse(value).toEpochMilli() }.getOrElse {
            respond(HttpStatusCode.BadRequest, mapOf("error" to "$name must be unix milliseconds or ISO-8601 instant"))
            null
        }
}

private const val DEFAULT_CANDLE_PERIOD = "1m"
private const val MAX_SUBSCRIPTIONS_PER_CONNECTION = 50
