package dev.codex.hfutcampus

import dev.codex.hfutcampus.CommunityBudget.Approval
import dev.codex.hfutcampus.CommunityBudget.Service
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** This signed build permission is public to APK holders. Only the gateway can verify the MAC. */
internal class HuiXinGrant private constructor(
    val url: URI, internal val token: String, private val issued: Long, val expires: Long
) {
    fun active(now: Long) = now >= issued && now < expires

    companion object {
        private val label = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
        private val origin = Regex("https://(?:$label\\.)+[a-z]{2,63}(?:/[A-Za-z0-9_-]+)+")
        private val tokenSyntax = Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}")

        fun read(asset: String, app: String, version: Int): HuiXinGrant {
            require(asset.length <= 4200 && app == "dev.codex.hfutcampus.huixintest")
            val wrapper = JSONObject(asset)
            require(wrapper.length() == 1)
            val token = wrapper.get("grant") as String
            require(token.length <= 4096 && tokenSyntax.matches(token))
            val raw = Base64.getUrlDecoder().decode(token.substringBefore('.'))
            val data = JSONObject(String(raw, Charsets.US_ASCII))
            require(data.length() == 7 && data.opt("scope") == "hfut.huixin.manual-test.v1")
            require(data.opt("app") == app && data.opt("version") == version && version > 0)
            require(Regex("[0-9a-f]{32}").matches(data.get("jti") as String))
            val endpoint = data.get("aud") as String
            require(endpoint.length in 10..512 && origin.matches(endpoint))
            val url = URI(endpoint)
            val host = requireNotNull(url.host)
            require(host.length <= 253 && listOf(".localhost", ".local", ".internal").none(host::endsWith))
            fun epoch(key: String): Long {
                val value = data.get(key)
                require(value is Long || value is Int)
                return value.toString().toLong().also { require(it in 1L..253402300799L) }
            }
            val issued = epoch("iat")
            val expires = epoch("exp")
            require(expires - issued == 8 * 3600L)
            return HuiXinGrant(url, token, issued, expires)
        }
    }
}

/** Only a user-confirmed manual checkout can use this contract. Never install it for HFP or background jobs. */
internal class HuiXinGateway(
    private val grant: HuiXinGrant,
    private val clock: () -> Long = { Instant.now().epochSecond },
    private val transport: Transport = HttpsTransport()
) : HuiXinPaymentChannel.AuthorizedClient {
    override val supportsAutomatic = false
    override val serviceHost: String get() = grant.url.host
    override val passwordScope: String get() = grant.url.toASCIIString()
    val expiresAt: Long get() = grant.expires
    fun active() = grant.active(clock())

    fun interface Transport {
        fun send(grant: HuiXinGrant, session: String, body: JSONObject): JSONObject
    }

    private fun call(session: String, operation: String, data: JSONObject): JSONObject? {
        if (!active()) throw HuiXinPaymentChannel.AccessDenied()
        require(session.length in 1..8192 && session.all { it in '!'..'~' })
        val id = UUID.randomUUID().toString()
        val request = JSONObject().put("operation", operation).put("requestId", id).put("data", data)
        val res = transport.send(grant, session, request)
        if (res.opt("requestId") != id || res.opt("operation") != operation ||
            res.opt("success") != true || !CampusApi.successfulResponse(res)) return null
        return res.optJSONObject("data")
    }

    private fun Approval.fields() = JSONObject()
        .put("account", account).put("service", service.key).put("item", service.item)
        .put("target", room).put("cents", cents)

    private fun Approval.matches(row: JSONObject) =
        row.opt("service") == service.key && row.opt("item") == service.item &&
            row.opt("target") == room && row.opt("account") == account && row.opt("cents") == cents

    private fun JSONObject.reply() = JSONObject().put("success", true).put("data", this)
    private fun rejected() = JSONObject().put("success", false)

    override fun order(session: String, approval: Approval, destination: JSONObject): JSONObject {
        require(approval.account.isNotBlank() && approval.service.valid(approval.room) &&
            approval.cents in 1..CommunityBudget.MAX_CENTS && destination.length() > 0)
        // Never trust or forward the raw legacy balance response to determine who receives funds.
        // The gateway must resolve the target afresh and return the approved details with the order.
        val row = call(session, "order", approval.fields()) ?: return rejected()
        if (!approval.matches(row)) return rejected()
        return row.reply()
    }

    override fun keyboard(session: String, order: String, service: Service): JSONObject {
        val row = call(session, "keyboard", JSONObject().put("orderid", order).put("item", service.item))
            ?: return rejected()
        if (row.opt("orderid") != order || row.opt("item") != service.item) return rejected()
        return row.reply()
    }

    override fun settle(session: String, order: String, approval: Approval, keyboardId: String,
                        mappedPassword: String): HuiXinPaymentChannel.Settlement? {
        require(Regex("[0-9]{6}").matches(mappedPassword))
        val request = approval.fields().put("orderid", order)
            .put("keyboardId", keyboardId).put("mappedPassword", mappedPassword)
        val row = call(session, "settle", request) ?: return null
        if (row.opt("orderid") != order || row.has("orderId") && row.opt("orderId") != order ||
            !approval.matches(row) || row.opt("state") != "SETTLED" || row.opt("paid") != true) return null
        return HuiXinPaymentChannel.Settlement(order, approval, true)
    }

    internal class HttpsTransport(
        private val connect: (URI) -> HttpsURLConnection = { it.toURL().openConnection() as HttpsURLConnection }
    ) : Transport {
        private val maxBytes = 24 * 1024

        override fun send(grant: HuiXinGrant, session: String, body: JSONObject): JSONObject =
            post(grant.url, body, session, grant.token)

        fun campus(url: URI, body: JSONObject, session: String?) = post(url, body, session, null)

        // A separate, narrow call: no session, build grant, password, recipient or raw form.
        fun approve(url: URI, ticket: String) = post(url, JSONObject().put("ticket", ticket), null, null)

        private fun post(url: URI, body: JSONObject, session: String?, grantToken: String?): JSONObject {
            require(url.scheme == "https")
            val content = body.toString().toByteArray(Charsets.UTF_8)
            require(content.size <= maxBytes)
            val connection = connect(url)
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 6000
                connection.readTimeout = 12000
                connection.requestMethod = "POST"
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Accept", "application/json")
                connection.setRequestProperty("Cache-Control", "no-store")
                if (grantToken != null) connection.setRequestProperty("Authorization", "Bearer " + grantToken)
                if (session != null) connection.setRequestProperty("X-Campus-Session", session)
                connection.setRequestProperty("Connection", "close")
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(content.size)
                connection.outputStream.use { it.write(content) }
                val status = connection.responseCode
                if (status == 401 || status == 403) throw HuiXinPaymentChannel.AccessDenied()
                if (status != 200 ||
                    !connection.contentType.orEmpty().substringBefore(';').trim().equals("application/json", true))
                    throw IOException("缴费服务未返回有效回执")
                val bytes = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (bytes.size() + count > maxBytes) throw IOException("缴费回执过大")
                        bytes.write(buffer, 0, count)
                    }
                }
                return JSONObject(bytes.toString("UTF-8"))
            } finally {
                connection.disconnect()
            }
        }
    }
}
