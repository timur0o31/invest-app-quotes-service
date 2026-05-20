package quotesService

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.auth.authentication
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.jwt.jwt
import io.ktor.server.plugins.callloging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.exception
import io.ktor.server.plugins.swagger.swaggerUI
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import org.slf4j.event.Level
import java.time.Duration

fun Application.module() {
    val config = environment.config
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    install(CallLogging) { level = Level.INFO }
    install(ContentNegotiation) { json(json) }
    install(WebSockets) {
        contentConverter = KotlinxWebsocketSerializationConverter(json)
        pingPeriodMillis = 20_000
        timeoutMillis = 30_000
        maxFrameSize = Long.MAX_VALUE
        masking = false
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("Unhandled quotes-service exception", cause)
            call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "Internal server error"))
        }
    }

    val jwtSecret = config.property("jwt.secret").getString()
    val jwtIssuer = config.property("jwt.issuer").getString()
    val jwtVerifier = JWT.require(Algorithm.HMAC256(jwtSecret)).withIssuer(jwtIssuer).build()

    authentication {
        jwt("auth-jwt") {
            verifier(jwtVerifier)
            validate { credential ->
                if (credential.payload.getClaim("userId").asString() != null) JWTPrincipal(credential.payload)
                else null
            }
        }
    }

    val valkeyUrl = config.property("valkey.url").getString()
    val quoteChannel = config.propertyOrNull("valkey.quotesChannel")?.getString() ?: "quotes.ticks"
    val clickHouseConfig = ClickHouseConfig(
        endpoint = config.propertyOrNull("clickhouse.endpoint")?.getString() ?: "http://127.0.0.1:8123",
        database = config.propertyOrNull("clickhouse.database")?.getString() ?: "default",
        table = config.propertyOrNull("clickhouse.table")?.getString() ?: "raw_ticks",
        username = config.propertyOrNull("clickhouse.username")?.getString()?.takeIf { it.isNotBlank() },
        password = config.propertyOrNull("clickhouse.password")?.getString(),
        timeout = config.propertyOrNull("clickhouse.timeout")?.getString()?.let(::parseDuration) ?: Duration.ofSeconds(5)
    )
    val quoteStore = QuoteStore()
    val candleRepository = ClickHouseCandleRepository(clickHouseConfig)
    val quoteScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val quoteSubscriber = ValkeyQuoteSubscriber(valkeyUrl, quoteStore, quoteChannel)
    val quoteJob = quoteSubscriber.start(quoteScope)

    routing {
        get("/") { call.respondText("Quotes service is running") }
        swaggerUI(path = "swagger", swaggerFile = "openapi/documentation.yaml")
        quoteRoutes(jwtVerifier, quoteStore, candleRepository)
    }

    environment.monitor.subscribe(ApplicationStopped) {
        quoteJob.cancel()
        quoteScope.cancel()
        quoteSubscriber.close()
    }
}

private fun parseDuration(value: String): Duration {
    val trimmed = value.trim()
    return runCatching { Duration.parse(trimmed) }.getOrElse {
        when {
            trimmed.endsWith("ms") -> Duration.ofMillis(trimmed.removeSuffix("ms").toLong())
            trimmed.endsWith("s") -> Duration.ofSeconds(trimmed.removeSuffix("s").toLong())
            trimmed.endsWith("m") -> Duration.ofMinutes(trimmed.removeSuffix("m").toLong())
            else -> throw it
        }
    }
}
