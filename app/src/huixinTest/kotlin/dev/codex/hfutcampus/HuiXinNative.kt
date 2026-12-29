package dev.codex.hfutcampus

import dev.codex.hfutcampus.CommunityBudget.Approval
import dev.codex.hfutcampus.CommunityBudget.Service
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** HuiXin's published form signature, using the operator-issued key supplied by this build. */
internal class HuiXinSigning(private val key: String) {
    init {
        require(key.isNotEmpty() && key.length <= 1024 && key == key.trim() && key.none(Char::isISOControl))
    }

    fun sign(fields: Map<String, String>, timestamp: String = LocalDateTime.now().format(TIME),
             nonce: String = randomNonce()): Map<String, String> {
        require(timestamp.matches(Regex("[0-9]{17}")) && nonce.matches(Regex("[0-9a-z]{1,64}")))
        require(fields.keys.none { it in RESERVED })
        val values = LinkedHashMap(fields)
        values["APP_ID"] = "56321"
        values["TIMESTAMP"] = timestamp
        values["SIGN_TYPE"] = "SHA256"
        values["NONCE"] = nonce
        val input = values.filterValues(String::isNotEmpty).toSortedMap().entries
            .joinToString("") { (name, value) -> "$name=$value&" } + "SECRET_KEY=$key"
        values["SIGN"] = digest(input).uppercase(Locale.ROOT)
        return values
    }

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS", Locale.ROOT)
        private val RESERVED = setOf("APP_ID", "TIMESTAMP", "SIGN_TYPE", "NONCE", "SIGN", "SECRET_KEY")
        private val random = SecureRandom()
        private fun randomNonce() = CharArray(11) { "0123456789abcdefghijklmnopqrstuvwxyz"[random.nextInt(36)] }.concatToString()
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 255) }
    }
}

/** Manual checkout over the school's existing form API. A final confirmation is sent once. */
internal class HuiXinNative(
    key: String,
    private val currentAccount: () -> String,
    private val bindAccount: (String) -> Unit,
    private val transport: Transport = SchoolTransport()
) : HuiXinPaymentChannel.AuthorizedClient {
    private val signing = HuiXinSigning(key)
    override val supportsAutomatic = false
    override val serviceHost = URI(CommunitySpec.CAMPUS).host
    override val passwordScope = "huixin/native/56321/" + HuiXinSigning.digest(key)
    private data class Order(val id: String, val approval: Approval, val sessionHash: String,
                             var keyboard: String? = null, var submitted: Boolean = false)
    private var pending: Order? = null

    fun interface Transport {
        fun post(session: String, fields: Map<String, String>): JSONObject
    }

    class SchoolTransport(
        private val request: (URI, String, JSONObject, String?) -> JSONObject = CommunityNetwork::request
    ) : Transport {
        override fun post(session: String, fields: Map<String, String>): JSONObject {
            val response = request(URI(CommunitySpec.CAMPUS + "/blade-pay/pay"),
                "POST", JSONObject(fields), session)
            val status = response.optInt("status")
            if (status == 401 || status == 403) throw HuiXinPaymentChannel.AccessDenied()
            if (status !in 200..299) throw java.io.IOException("校园缴费服务暂未返回有效结果")
            return response.optJSONObject("body") ?: throw java.io.IOException("缴费响应格式异常")
        }
    }

    private fun authorized(session: String, account: String) {
        require(session.length in 1..8192 && session.all { it in '!'..'~' })
        check(account.isNotBlank() && currentAccount() == account) { "校园卡账户已变化，请重新确认" }
        bindAccount(account)
    }

    private fun current(session: String, id: String, approval: Approval): Order? {
        authorized(session, approval.account)
        return pending?.takeIf { it.id == id && it.approval == approval &&
            it.sessionHash == HuiXinSigning.digest(session) && !it.submitted }
    }

    // Earlier server versions use msg/code instead of an explicit boolean success flag.
    private fun normalize(response: JSONObject): JSONObject {
        val result = JSONObject(response.toString())
        if (!result.has("success") && CampusApi.successfulResponse(result) && result.opt("msg") == "操作成功")
            result.put("success", true)
        return result
    }

    @Synchronized
    override fun order(session: String, approval: Approval, destination: JSONObject): JSONObject {
        authorized(session, approval.account)
        val form = HuiXinDirectForms.order(approval, destination) ?: return rejected()
        val response = normalize(transport.post(session, signing.sign(form)))
        val id = HuiXinDirectForms.orderId(response, approval.service) ?: return rejected()
        authorized(session, approval.account)
        pending = Order(id, approval, HuiXinSigning.digest(session))
        return accepted(JSONObject().put("orderid", id))
    }

    @Synchronized
    override fun keyboard(session: String, order: String, service: Service): JSONObject {
        val saved = pending ?: return rejected()
        if (saved.approval.service != service || current(session, order, saved.approval) == null) return rejected()
        val response = normalize(transport.post(session, signing.sign(HuiXinDirectForms.keyboard(order, service))))
        val keys = HuiXinDirectForms.keyboardData(response, order, service) ?: return rejected()
        if (current(session, order, saved.approval) == null) return rejected()
        saved.keyboard = keys.id
        return accepted(JSONObject().put("orderid", order)
            .put("passwordMap", JSONObject().put(keys.id, keys.digits)))
    }

    @Synchronized
    override fun readyToSettle(session: String, order: String, approval: Approval) =
        current(session, order, approval)?.keyboard != null

    @Synchronized
    override fun settle(session: String, order: String, approval: Approval, keyboardId: String,
                        mappedPassword: String): HuiXinPaymentChannel.Settlement? {
        val saved = current(session, order, approval) ?: return null
        if (saved.keyboard != keyboardId) return null
        val fields = HuiXinDirectForms.confirmation(order, approval.service, keyboardId, mappedPassword)
        saved.submitted = true
        val response = transport.post(session, signing.sign(fields))
        val result = when (HuiXinDirectForms.classify(response, order, approval)) {
            HuiXinDirectForms.Reply.PREDEBIT -> CampusRecharge.Confirmation.ACCEPTED
            else -> CampusRecharge.Confirmation.UNKNOWN
        }
        return HuiXinPaymentChannel.Settlement(order, approval, result)
    }

    private fun accepted(data: JSONObject) = JSONObject().put("success", true).put("data", data)
    private fun rejected() = JSONObject().put("success", false)
}
