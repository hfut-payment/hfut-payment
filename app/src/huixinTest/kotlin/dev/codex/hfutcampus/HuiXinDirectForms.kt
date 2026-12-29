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

    /** An acknowledgement only allows a separate receipt check. A message is never proof of payment. */
    fun acknowledged(reply: JSONObject, order: String, service: Service): Boolean {
        fun consistent(row: JSONObject) = matches(row, order, service) &&
            (!row.has("paid") || row.opt("paid") == true)
        if (!validId(order) || !successful(reply) || !consistent(reply)) return false
        if (reply.isNull("data")) return true
        val data = data(reply) ?: return false
        return consistent(data)
    }
}
