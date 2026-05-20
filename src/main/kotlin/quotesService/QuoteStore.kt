package quotesService

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

class QuoteStore(
    private val clock: Clock = Clock.systemUTC()
) {
    private val latest = ConcurrentHashMap<Long, QuoteUpdate>()
    private val basePrices = ConcurrentHashMap<Long, Long>()
    private val updates = MutableSharedFlow<QuoteUpdate>(
        extraBufferCapacity = 1_024,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    val stream: SharedFlow<QuoteUpdate> = updates

    fun accept(message: CollectorQuoteMessage): QuoteUpdate {
        val previous = latest[message.instrumentId]
        val basePrice = basePrices.computeIfAbsent(message.instrumentId) { message.priceKopecks }
        val absoluteChange = message.priceKopecks - basePrice
        val bidPrice = (message.priceKopecks - DEFAULT_SPREAD_KOPECKS).coerceAtLeast(0)
        val askPrice = message.priceKopecks + DEFAULT_SPREAD_KOPECKS

        val quote = QuoteUpdate(
            instrumentId = message.instrumentId,
            lastPriceKopecks = message.priceKopecks,
            previousPriceKopecks = previous?.lastPriceKopecks,
            basePriceKopecks = basePrice,
            absoluteChangeKopecks = absoluteChange,
            percentChange = if (basePrice == 0L) null else absoluteChange.toDouble() * 100.0 / basePrice.toDouble(),
            bidPriceKopecks = bidPrice,
            askPriceKopecks = askPrice,
            qtyLots = message.qtyLots,
            side = message.side,
            seqNo = message.seqNo,
            tsUnixMs = message.tsUnixMs
        )

        latest[quote.instrumentId] = quote
        updates.tryEmit(quote)
        return quote
    }

    fun latest(instrumentId: Long): QuoteUpdate? =
        latest[instrumentId]

    fun latest(instrumentIds: Collection<Long>): List<QuoteUpdate> =
        instrumentIds.mapNotNull { latest(it) }

    fun quoteLagMillis(quote: QuoteUpdate): Long =
        (clock.millis() - quote.tsUnixMs).coerceAtLeast(0)

    companion object {
        private const val DEFAULT_SPREAD_KOPECKS = 1L
    }
}
