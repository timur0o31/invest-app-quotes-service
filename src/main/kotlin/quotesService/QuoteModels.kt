package quotesService

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class QuoteUpdate(
    val type: String = "quote",
    val instrumentId: Long,
    val lastPriceKopecks: Long,
    val previousPriceKopecks: Long? = null,
    val basePriceKopecks: Long? = null,
    val absoluteChangeKopecks: Long? = null,
    val percentChange: Double? = null,
    val bidPriceKopecks: Long? = null,
    val askPriceKopecks: Long? = null,
    val qtyLots: Long,
    val side: Int,
    val seqNo: Long,
    val tsUnixMs: Long,
    val last: Long = lastPriceKopecks,
    val bid: Long? = bidPriceKopecks,
    val ask: Long? = askPriceKopecks,
    val ts: Long = tsUnixMs
)

@Serializable
data class CandleResponse(
    val instrumentId: Long,
    val period: String,
    val tsUnixMs: Long,
    val openPriceKopecks: Long,
    val highPriceKopecks: Long,
    val lowPriceKopecks: Long,
    val closePriceKopecks: Long,
    val volumeLots: Long,
    val open: Long = openPriceKopecks,
    val high: Long = highPriceKopecks,
    val low: Long = lowPriceKopecks,
    val close: Long = closePriceKopecks,
    val volume: Long = volumeLots,
    val ts: Long = tsUnixMs
)

@Serializable
data class MarketPriceResponse(
    val instrumentId: Long,
    val side: String,
    val priceKopecks: Long,
    val price: Long = priceKopecks,
    val tsUnixMs: Long,
    val ts: Long = tsUnixMs
)

@Serializable
data class QuoteProfileResponse(
    val id: String,
    val email: String? = null
)

@Serializable
data class QuoteClientMessage(
    val action: String,
    val instrumentIds: List<Long> = emptyList()
)

@Serializable
data class QuoteAckResponse(
    val type: String,
    val instrumentIds: List<Long>
)

@Serializable
data class QuoteErrorResponse(
    val type: String = "error",
    val code: String,
    val message: String
)

@Serializable
data class CollectorQuoteMessage(
    @SerialName("seq_no")
    val seqNo: Long,
    @SerialName("ts_unix_ms")
    val tsUnixMs: Long,
    @SerialName("instrument_id")
    val instrumentId: Long,
    @SerialName("price_kopecks")
    val priceKopecks: Long,
    @SerialName("qty_lots")
    val qtyLots: Long,
    val side: Int
)
