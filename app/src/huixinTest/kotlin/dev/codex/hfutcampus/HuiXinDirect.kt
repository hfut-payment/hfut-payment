package dev.codex.hfutcampus

import dev.codex.hfutcampus.CommunityBudget.Approval
import dev.codex.hfutcampus.CommunityBudget.Service
import dev.codex.hfutcampus.HuiXinDirectSdk.Enrollment
import dev.codex.hfutcampus.HuiXinDirectSdk.State
import org.json.JSONObject
import java.net.URI
import java.util.Collections

/** In-process manual checkout. Only the enrolled operator SDK performs payment I/O. */
internal class HuiXinDirect private constructor(
    private val sdk: HuiXinDirectSdk,
    private val identity: Enrollment,
    override val serviceHost: String
) : HuiXinPaymentChannel.AuthorizedClient {
    override val supportsAutomatic = false
    override val passwordScope = "direct/${identity.issuer}/${identity.origin}" +
        (identity.authorizationId?.let { "/$it" } ?: "")

    fun active(): Boolean = runCatching {
        val now = sdk.enrollment()
        now != null && now.packageName == identity.packageName &&
            now.issuer == identity.issuer && now.origin == identity.origin &&
            now.authorizationId == identity.authorizationId
    }.getOrDefault(false)

    private fun authorized(session: String) {
        if (!active() || session.length !in 1..8192 || session.any { it !in '!'..'~' })
            throw HuiXinPaymentChannel.AccessDenied()
    }

    private fun verified(session: String, order: String, approval: Approval, state: State): Boolean {
        authorized(session)
        val proof = sdk.inspect(session, order) ?: return false
        return active() && proof.state == state && proof.order == order && proof.account == approval.account &&
            proof.item == approval.service.item && proof.target == approval.room && proof.cents == approval.cents
    }

    private fun submit(session: String, form: Map<String, String>): JSONObject {
        authorized(session)
        val response = sdk.pay(session, Collections.unmodifiableMap(form))
        if (!active() || response.opt("success") != true || !CampusApi.successfulResponse(response))
            return rejected()
        return response
    }

    override fun order(session: String, approval: Approval, destination: JSONObject): JSONObject {
        val service = approval.service
        require(approval.account.isNotBlank() && service.valid(approval.room) &&
            approval.cents in 1..CommunityBudget.MAX_CENTS && destination.length() > 0)
        // Legacy fee-query results are only a preflight. Never use them to address a payment.
        authorized(session)
        val recipient = sdk.resolve(session, service.item, approval.room) ?: return rejected()
        if (recipient.account != approval.account || recipient.item != service.item ||
            recipient.target != approval.room || recipient.data.length() == 0) return rejected()
        val account = JSONObject(recipient.data.toString())
        account.put("myCustomInfo", service.comment(approval.room))
        val payload = account.toString()
        if (payload.toByteArray(Charsets.UTF_8).size > 8192) return rejected()
        val response = submit(session, mapOf(
            "feeitemid" to service.item, "flag" to "choose", "paystep" to "0",
            "tranamt" to approval.amount, "third_party" to payload
        ))
        val data = response.optJSONObject("data") ?: return rejected()
        val id = data.opt("orderid") as? String ?: return rejected()
        if (!validId(id) || !belongsTo(data, id, service) || !belongsTo(response, id, service) ||
            !verified(session, id, approval, State.AWAITING_PAYMENT)) return rejected()
        return accepted(JSONObject().put("orderid", id))
    }

    override fun keyboard(session: String, order: String, service: Service): JSONObject {
        require(validId(order))
        // The keyboard selector is independent of the actual beneficiary's fee project.
        val result = submit(session, payment(order, service) + ("feeitemid" to "261"))
        val data = result.optJSONObject("data") ?: return rejected()
        if (!belongsTo(result, order, service, keyboard = true) ||
            !belongsTo(data, order, service, keyboard = true)) return rejected()
        val map = data.optJSONObject("passwordMap")?.takeIf { it.length() == 1 } ?: return rejected()
        val id = map.keys().next()
        val digits = map.opt(id) as? String ?: return rejected()
        if (!validId(id) || digits.length != 10 || digits.toSet() != "0123456789".toSet()) return rejected()
        return accepted(JSONObject().put("orderid", order).put("passwordMap", JSONObject().put(id, digits)))
    }

    override fun readyToSettle(session: String, order: String, approval: Approval) =
        validId(order) && verified(session, order, approval, State.AWAITING_PAYMENT)

    override fun settle(session: String, order: String, approval: Approval, keyboardId: String,
                        mappedPassword: String): HuiXinPaymentChannel.Settlement? {
        require(validId(order) && validId(keyboardId) && Regex("[0-9]{6}").matches(mappedPassword))
        val reply = submit(session, payment(order, approval.service) + mapOf(
            "uuid" to keyboardId, "isWX" to "0", "password" to mappedPassword
        ))
        if (reply.opt("success") != true || !belongsTo(reply, order, approval.service) ||
            reply.optJSONObject("data")?.let { !belongsTo(it, order, approval.service) } == true) return null
        // A text message or HTTP 200 alone is not evidence of settlement.
        return if (verified(session, order, approval, State.SETTLED))
            HuiXinPaymentChannel.Settlement(order, approval, true) else null
    }

    private fun payment(order: String, service: Service) = mapOf(
        "orderid" to order, "paytype" to "CARDTSM", "paytypeid" to service.payType, "paystep" to "2"
    )

    private fun belongsTo(data: JSONObject, order: String, service: Service, keyboard: Boolean = false) =
        listOf("orderId", "orderid").none { data.has(it) && data.opt(it) != order } &&
            (!data.has("item") || data.optString("item") == service.item) &&
            listOf("feeItemId", "feeitemid").none {
                data.has(it) && data.optString(it) != service.item && !(keyboard && data.optString(it) == "261")
            }

    private fun validId(id: String) = id.matches(Regex("[A-Za-z0-9_-]{1,100}")) && !id.equals("null", true)
    private fun accepted(data: JSONObject) = JSONObject().put("success", true).put("data", data)
    private fun rejected() = JSONObject().put("success", false)

    companion object {
        private val publicId = Regex("[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,95}")

        fun selectAuthorization(sdk: HuiXinDirectSdk, config: String): String {
            require(config.length <= 160)
            val data = JSONObject(config)
            val id = data.opt("authorizationId") as? String
            require(data.length() == 1 && id != null && publicId.matches(id))
            require(sdk is HuiXinDirectSdk.WithAuthorizationId)
            sdk.selectAuthorization(id)
            return id
        }

        fun open(sdk: HuiXinDirectSdk, appId: String, expectedId: String? = null): HuiXinDirect? {
            val identity = sdk.enrollment() ?: return null
            if (expectedId != null && (sdk !is HuiXinDirectSdk.WithAuthorizationId ||
                identity.authorizationId != expectedId)) return null
            if (identity.authorizationId?.let { !publicId.matches(it) } == true) return null
            if (appId != "dev.codex.hfutcampus.huixintest" || identity.packageName != appId ||
                !identity.issuer.matches(Regex("[a-zA-Z0-9_.-]{1,100}"))) return null
            val uri = runCatching { URI(identity.origin) }.getOrNull() ?: return null
            val host = uri.host ?: return null
            if (identity.origin != "https://$host" || host.length !in 4..253 ||
                host != host.lowercase() || !host.substringAfterLast('.', "").matches(Regex("[a-z]{2,63}")) ||
                listOf(".localhost", ".internal", ".local").any(host::endsWith)) return null
            return HuiXinDirect(sdk, identity, host).takeIf { it.active() }
        }
    }
}
