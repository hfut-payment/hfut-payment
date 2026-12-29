package dev.codex.hfutcampus

import dev.codex.hfutcampus.CommunityBudget.Approval
import dev.codex.hfutcampus.CommunityBudget.Service
import org.json.JSONObject

/** HuiXin form and response handling shared by the test client and its in-memory checks.
 * No host, session, signing credentials, network access or ability to mark a debit as paid.
 */
internal object HuiXinDirectForms {
    private val idPattern = Regex("[A-Za-z0-9_-]{1,100}")
    private const val KEYBOARD_ITEM = "261"

    fun validId(value: String) = idPattern.matches(value) && !value.equals("null", true)

    fun order(approval: Approval, recipient: JSONObject): Map<String, String>? {
        val service = approval.service
        if (approval.account.isBlank() || !service.valid(approval.room) ||
            approval.cents !in 1..CommunityBudget.MAX_CENTS || recipient.length() == 0) return null
        val payload = JSONObject(recipient.toString())
            .put("myCustomInfo", service.comment(approval.room)).toString()
        if (payload.toByteArray(Charsets.UTF_8).size > 8192) return null
        return mapOf("feeitemid" to service.item, "flag" to "choose", "paystep" to "0",
            "tranamt" to approval.amount, "third_party" to payload)
    }

    private fun payment(order: String, service: Service): Map<String, String> {
        require(validId(order))
        return mapOf("orderid" to order, "paytype" to "CARDTSM", "paytypeid" to service.payType, "paystep" to "2")
    }

    fun keyboard(order: String, service: Service) =
        payment(order, service) + ("feeitemid" to KEYBOARD_ITEM)

    fun confirmation(order: String, service: Service, keyboardId: String, mappedPassword: String): Map<String, String> {
        require(validId(keyboardId) && Regex("[0-9]{6}").matches(mappedPassword))
        return payment(order, service) + mapOf("uuid" to keyboardId, "isWX" to "0", "password" to mappedPassword)
    }

    private fun successful(reply: JSONObject) =
        reply.opt("success") == true && CampusApi.successfulResponse(reply)

    // Do not silently prefer one spelling when two supplied identifiers disagree.
    private fun matches(row: JSONObject, order: String, service: Service, keyboard: Boolean = false): Boolean {
        if (listOf("orderId", "orderid").any { row.has(it) && row.opt(it) != order }) return false
        if (row.has("item") && row.optString("item") != service.item) return false
        val ids = listOf("feeItemId", "feeitemid").filter(row::has).map { row.optString(it) }.distinct()
        if (ids.size > 1) return false
        return ids.isEmpty() || ids.single() == service.item || keyboard && ids.single() == KEYBOARD_ITEM
    }

    private fun data(reply: JSONObject): JSONObject? {
        if (!successful(reply)) return null
        return reply.optJSONObject("data")?.takeIf { CampusApi.successfulResponse(it) }
    }

    fun orderId(reply: JSONObject, service: Service): String? {
        val data = data(reply) ?: return null
        val id = (data.opt("orderid") ?: data.opt("orderId")) as? String ?: return null
        return id.takeIf { validId(it) && matches(data, it, service) && matches(reply, it, service) }
    }

    fun keyboardData(reply: JSONObject, order: String, service: Service): CampusRecharge.Keyboard? {
        val data = data(reply) ?: return null
        if (!validId(order) || !matches(reply, order, service, true) || !matches(data, order, service, true)) return null
        val map = data.optJSONObject("passwordMap")?.takeIf { it.length() == 1 } ?: return null
        val id = map.keys().next()
        val digits = map.opt(id) as? String ?: return null
        if (!validId(id) || digits.length != 10 || digits.toSet() != "0123456789".toSet()) return null
        return CampusRecharge.Keyboard(id, digits)
    }

    enum class Reply { PREDEBIT, CHECK_RECEIPT, UNCERTAIN }

    private val predebitMessages = setOf("预扣成功", "已预扣", "预扣款成功", "已预扣款", "预扣已受理", "预扣款已受理")
    private val receiptFields = setOf("msg", "message", "success", "code", "error", "orderid", "orderId",
        "item", "feeItemId", "feeitemid", "account", "target", "cents", "tranamt", "paid")

    /** Only classify the reply to this submission. No message is evidence of a final payment. */
    fun classify(reply: JSONObject, order: String, approval: Approval): Reply {
        if (!validId(order)) return Reply.UNCERTAIN
        val rows = mutableListOf(reply)
        if (!reply.isNull("data")) rows.add(reply.optJSONObject("data") ?: return Reply.UNCERTAIN)
        val messages = mutableSetOf<String>()
        for (row in rows) {
            // Unknown status fields cannot establish acceptance, even when a success flag is present.
            if (row.keys().asSequence().any { it !in receiptFields && !(row === reply && it == "data") })
                return Reply.UNCERTAIN
            if (!matches(row, order, approval.service) || !CampusApi.successfulResponse(row) ||
                row.has("success") && row.opt("success") != true ||
                row.has("account") && row.opt("account") != approval.account ||
                row.has("target") && row.opt("target") != approval.room ||
                row.has("cents") && row.optString("cents") != approval.cents.toString() ||
                row.has("tranamt") && row.optString("tranamt") != approval.amount) return Reply.UNCERTAIN
            for (field in listOf("msg", "message")) {
                if (row.isNull(field)) continue
                val text = row.opt(field) as? String ?: return Reply.UNCERTAIN
                messages.add(text.trim().removeSuffix("。").removeSuffix("！"))
            }
        }
        if (messages.size > 1) return Reply.UNCERTAIN
        val message = messages.singleOrNull()
        if (message in predebitMessages || reply.opt("success") == true && message in setOf("预扣", "预扣款")) {
            return if (rows.any { it.has("paid") }) Reply.UNCERTAIN else Reply.PREDEBIT
        }
        if (reply.opt("success") != true || rows.any { it.has("paid") && it.opt("paid") != true } ||
            message != null && message !in setOf("成功", "操作成功", "支付成功", "缴费成功"))
            return Reply.UNCERTAIN
        return Reply.CHECK_RECEIPT
    }
}
