package dev.codex.hfutcampus

import dev.codex.hfutcampus.CommunityBudget.Approval
import dev.codex.hfutcampus.CommunityBudget.Service
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Native, manual-only checkout for payfor's proposed two-party test contract.
 * No provider SDK. A campus-issued challenge goes to the approval service.
 * The campus alone receives session and keypad data and can record a payment.
 */
internal class HuiXinDirectApproval private constructor(
    private val campus: URI, private val signer: URI, private val registration: String,
    private val http: HuiXinGateway.HttpsTransport, private val clock: () -> Long
) : HuiXinPaymentChannel.AuthorizedClient {
    private val audience = hash(PROTOCOL, APP, registration, campus.toASCIIString(), signer.toASCIIString())
    override val supportsAutomatic = false
    override val serviceHost: String get() = campus.host
    override val passwordScope = "approval/$audience"
    val signerHost: String get() = signer.host
    @Volatile private var validUntil = 0L
    @Volatile private var since = 0L

    private class Permit(val ticket: String, val proof: String, val expires: Long)
    private class Pending(
        val approval: Approval, val user: String, val deadline: Long,
        val keyboard: String? = null, val permit: Permit? = null
    )
    private val pending = ConcurrentHashMap<String, Pending>()
    fun active(): Boolean = clock() in since until validUntil

    private fun invalidate() {
        validUntil = 0L
        pending.clear()
    }

    private fun request(operation: String, data: JSONObject, session: String? = null,
                        id: String = UUID.randomUUID().toString()): JSONObject? {
        if (session != null && (!active() || session.length !in 1..8192 || session.any { it !in '!'..'~' }))
            throw HuiXinPaymentChannel.AccessDenied()
        val body = JSONObject().put("protocol", PROTOCOL).put("app", APP).put("registration", registration)
            .put("audience", audience).put("requestId", id).put("operation", operation).put("data", data)
        val reply = try {
            http.campus(campus, body, session)
        } catch (denied: HuiXinPaymentChannel.AccessDenied) {
            invalidate()
            throw denied
        }
        if (reply.opt("success") != true || !CampusApi.successfulResponse(reply) ||
            reply.opt("operation") != operation || reply.opt("audience") != audience ||
            reply.opt("requestId") != id || (session != null && !active())) return null
        return reply.optJSONObject("data")
    }

    /** Check both parties without exposing a campus login, PIN or personal account. */
    @Synchronized fun connect(): Boolean {
        invalidate()
        val id = UUID.randomUUID().toString()
        val reply = request("connect", JSONObject(), id = id) ?: return false
        val permit = authorize(reply, "connect", id) { nonce -> hash("connect", audience, id, nonce) }
            ?: return false
        val status = request("activate", permit.fields().put("connectionId", id)) ?: return false
        if (status.opt("enabled") != true || status.opt("registration") != registration) return false
        val deadline = epoch(status.opt("validUntil")) ?: return false
        val now = clock()
        if (now >= deadline || now >= permit.expires) return false
        since = now
        validUntil = minOf(deadline, now + 900L)
        return true
    }

    private fun authorize(row: JSONObject, kind: String, ref: String, binding: (String) -> String): Permit? {
        val ticket = row.opt("ticket") as? String ?: return null
        if (ticket.length > 420) return null
        val fields = TICKET.matchEntire(ticket)?.groupValues ?: return null
        val issued = fields[3].toLong()
        val expires = fields[4].toLong()
        val nonce = fields[5]
        if (fields[1] != kind || fields[2] != audience || expires - issued !in 1..90L ||
            clock() !in issued until expires || fields[6] != hash(kind, audience, ref) ||
            fields[7] != binding(nonce)) return null
        val reply = try {
            http.approve(signer, ticket)
        } catch (denied: HuiXinPaymentChannel.AccessDenied) {
            invalidate()
            throw denied
        }
        val proof = reply.opt("proof") as? String ?: return null
        if (reply.length() != 3 || reply.opt("ok") != true || reply.opt("nonce") != nonce ||
            !DIGEST.matches(proof) || clock() !in issued until expires) return null
        return Permit(ticket, proof, expires)
    }

    private fun Permit.fields() = JSONObject().put("ticket", ticket).put("proof", proof)

    private fun Approval.fields() = JSONObject().put("account", account).put("service", service.key)
        .put("item", service.item).put("target", room).put("cents", cents)

    private fun Approval.matches(row: JSONObject, order: String, state: String) =
        row.opt("orderid") == order && (!row.has("orderId") || row.opt("orderId") == order) &&
            row.opt("state") == state && row.opt("account") == account && row.opt("service") == service.key &&
            row.opt("item") == service.item && row.opt("target") == room && row.opt("cents") == cents

    private fun Pending.valid(session: String) = active() && deadline > clock() && user == hash("session", session)
    private fun rejected() = JSONObject().put("success", false)
    private fun accepted(data: JSONObject) = JSONObject().put("success", true).put("data", data)

    override fun order(session: String, approval: Approval, destination: JSONObject): JSONObject {
        require(ID.matches(approval.account) && approval.service.valid(approval.room) &&
            approval.cents in 1..CommunityBudget.MAX_CENTS && destination.length() > 0)
        // Pre-existing balance lookups are never used as the trusted beneficiary or sent onwards.
        pending.entries.forEach { if (it.value.deadline <= clock()) pending.remove(it.key, it.value) }
        if (pending.size >= 16) return rejected()
        val row = request("order", approval.fields(), session) ?: return rejected()
        val order = row.opt("orderid") as? String ?: return rejected()
        if (!identifier(order) || !approval.matches(row, order, WAITING)) return rejected()
        val pendingOrder = Pending(approval, hash("session", session), minOf(validUntil, clock() + 180))
        if (pending.putIfAbsent(order, pendingOrder) != null) return rejected()
        return accepted(JSONObject().put("orderid", order))
    }

    override fun keyboard(session: String, order: String, service: Service): JSONObject {
        val held = pending[order] ?: return rejected()
        if (!held.valid(session) || held.keyboard != null || held.approval.service != service) return rejected()
        val row = request("keyboard", JSONObject().put("orderid", order), session) ?: return rejected()
        if (!held.approval.matches(row, order, WAITING)) return rejected()
        val mapping = row.optJSONObject("passwordMap")?.takeIf { it.length() == 1 } ?: return rejected()
        val key = mapping.keys().next()
        val digits = mapping.opt(key) as? String ?: return rejected()
        if (!identifier(key) || digits.length != 10 || digits.toSet() != "0123456789".toSet()) return rejected()
        val next = Pending(held.approval, held.user, held.deadline, key)
        if (!pending.replace(order, held, next)) return rejected()
        return accepted(JSONObject().put("orderid", order).put("passwordMap", mapping))
    }

    override fun readyToSettle(session: String, order: String, approval: Approval): Boolean {
        val held = pending[order] ?: return false
        val keyboard = held.keyboard ?: return false
        if (held.approval != approval || !held.valid(session) || held.permit != null) return false
        val data = JSONObject().put("orderid", order).put("keyboardId", keyboard)
        val row = request("challenge", data, session) ?: return false
        if (!approval.matches(row, order, WAITING) || row.opt("keyboardId") != keyboard) return false
        val permit = authorize(row, "order", order) { nonce ->
            hash("order", audience, nonce, order, approval.account, approval.service.key,
                approval.service.item, approval.room, approval.cents.toString(), keyboard)
        } ?: return false
        return held.valid(session) && pending.replace(order, held,
            Pending(approval, held.user, held.deadline, keyboard, permit))
    }

    override fun settle(session: String, order: String, approval: Approval, keyboardId: String,
                        mappedPassword: String): HuiXinPaymentChannel.Settlement? {
        // Consume before the first write. Never resubmit on timeout, ambiguity, or a failed read.
        val held = pending.remove(order) ?: return null
        val permit = held.permit ?: return null
        if (held.approval != approval || !held.valid(session) || held.keyboard != keyboardId ||
            !PIN.matches(mappedPassword) || clock() >= permit.expires) return null
        val data = permit.fields().put("orderid", order).put("keyboardId", keyboardId)
            .put("mappedPassword", mappedPassword)
        val reply = request("submit", data, session) ?: return null
        if (reply.opt("orderid") != order || reply.opt("accepted") != true ||
            (reply.has("orderId") && reply.opt("orderId") != order)) return null
        val receipt = request("inspect", JSONObject().put("orderid", order), session) ?: return null
        return if (approval.matches(receipt, order, "SETTLED") && receipt.opt("paid") == true && active())
            HuiXinPaymentChannel.Settlement(order, approval, true) else null
    }

    companion object {
        const val ASSET = "huixin-approval.json"
        private const val APP = "dev.codex.hfutcampus.huixintest"
        private const val PROTOCOL = "payfor.approval.test.v1"
        private const val WAITING = "AWAITING_PAYMENT"
        private val ID = Regex("[A-Za-z0-9_-]{1,100}")
        private val PIN = Regex("[0-9]{6}")
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val TICKET = Regex(
            "v1\\.(connect|order)\\.([0-9a-f]{64})\\.([1-9][0-9]{9})\\.([1-9][0-9]{9})\\." +
                "([0-9a-f]{32})\\.([0-9a-f]{64})\\.([0-9a-f]{64})\\.([0-9a-f]{64})"
        )
        private val label = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
        private val urlPattern = Regex("https://(?:$label\\.)+[a-z]{2,63}(?:/[A-Za-z0-9_-]+)+")

        private fun epoch(value: Any?) = if (value is Long || value is Int) value.toString().toLong() else null
        private fun identifier(value: String) = ID.matches(value) && !value.equals("null", ignoreCase = true)
        private fun hash(vararg parts: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(parts.joinToString("\n").toByteArray(Charsets.US_ASCII))
            return digest.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }

        fun read(asset: String, app: String, http: HuiXinGateway.HttpsTransport = HuiXinGateway.HttpsTransport(),
                 clock: () -> Long = { Instant.now().epochSecond }): HuiXinDirectApproval {
            require(asset.length in 1..1400 && app == APP)
            val data = JSONObject(asset)
            require(data.length() == 3)
            fun url(key: String): URI {
                val value = data.get(key) as String
                require(value.length in 10..512 && urlPattern.matches(value))
                val uri = URI(value)
                val host = requireNotNull(uri.host)
                require(host.length <= 253 && listOf(".localhost", ".internal", ".local", ".onion").none(host::endsWith))
                return uri
            }
            val campus = url("campus")
            val signer = url("signer")
            val registration = data.get("registration") as String
            require(Regex("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,95}").matches(registration))
            require(!Regex("[a-zA-Z0-9_-]{43}").matches(registration))
            require(campus.host != signer.host && (campus.host.endsWith(".hfut.edu.cn") ||
                campus.host.endsWith(".example.invalid")) &&
                campus.host.endsWith(".invalid") == signer.host.endsWith(".invalid"))
            return HuiXinDirectApproval(campus, signer, registration, http, clock)
        }
    }
}
