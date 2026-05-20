package quotesService

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import redis.clients.jedis.JedisPool
import redis.clients.jedis.JedisPoolConfig
import redis.clients.jedis.JedisPubSub

class ValkeyQuoteSubscriber(
    valkeyUrl: String,
    private val quoteStore: QuoteStore,
    private val channel: String = DEFAULT_CHANNEL
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val pool = JedisPool(JedisPoolConfig(), valkeyUrl)
    private val json = Json { ignoreUnknownKeys = true }

    fun start(scope: CoroutineScope): Job =
        scope.launch(Dispatchers.IO) {
            while (currentCoroutineContext().isActive) {
                try {
                    subscribeOnce()
                } catch (error: Throwable) {
                    logger.warn("Valkey quote subscription failed: {}", error.message)
                    delay(RETRY_DELAY_MS)
                }
            }
        }

    override fun close() {
        pool.close()
    }

    private fun subscribeOnce() {
        pool.resource.use { jedis ->
            logger.info("Subscribed to Valkey quote channel {}", channel)
            jedis.subscribe(
                object : JedisPubSub() {
                    override fun onMessage(channel: String, message: String) {
                        runCatching {
                            val quote = quoteStore.accept(json.decodeFromString<CollectorQuoteMessage>(message))
                            logger.debug(
                                "Accepted quote instrumentId={} lagMs={}",
                                quote.instrumentId,
                                quoteStore.quoteLagMillis(quote)
                            )
                        }.onFailure { error ->
                            logger.warn("Invalid quote message in Valkey channel {}: {}", channel, error.message)
                        }
                    }
                },
                channel
            )
        }
    }

    private companion object {
        const val DEFAULT_CHANNEL = "quotes.ticks"
        const val RETRY_DELAY_MS = 2_000L
    }
}
