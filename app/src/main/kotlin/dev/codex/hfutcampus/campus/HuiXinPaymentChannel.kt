package dev.codex.hfutcampus

import org.json.JSONObject

/**
 * Adapts verified HuiXin responses to the shared checkout. The provider owns the application
 * identity, signing and transport. It must validate the destination against the user's approval.
 * No arbitrary HTTP endpoint or application credential is accepted from Android settings or HFP.
 */
internal class HuiXinPaymentChannel(private val client: AuthorizedClient) : CampusRecharge.PaymentChannel {
    class AccessDenied : java.io.IOException()
    class AccountMismatch : IllegalStateException("此安装的直付已绑定首次缴费的手机和校园卡账户，请使用原账户。")

    /** Only the host Application in a provisioned build can implement this binding. */
    interface Provider {
        val huiXinClient: AuthorizedClient?
        val unavailableReason: String? get() = null
    }

    interface AuthorizedClient {
        val supportsAutomatic: Boolean
        val serviceHost: String? get() = null
        val passwordScope: String

        fun order(session: String, approval: CommunityBudget.Approval, destination: JSONObject): JSONObject
        fun keyboard(session: String, order: String, service: CommunityBudget.Service): JSONObject
        fun readyToSettle(session: String, order: String, approval: CommunityBudget.Approval): Boolean = true

        // Only a final, provider-verified result may be PAID. A pre-debit still requires review.
        fun settle(session: String, order: String, approval: CommunityBudget.Approval,
                   keyboardId: String, mappedPassword: String): Settlement?
    }

    class Settlement(val order: String, val approval: CommunityBudget.Approval, val result: CampusRecharge.Confirmation) {
        constructor(order: String, approval: CommunityBudget.Approval, paid: Boolean) :
            this(order, approval, if (paid) CampusRecharge.Confirmation.PAID else CampusRecharge.Confirmation.UNKNOWN)
    }

    override val supportsAutomatic get() = client.supportsAutomatic
    val passwordScope get() = client.passwordScope

    fun isCurrent(provider: Provider?) = provider?.huiXinClient === client

    override fun createOrder(session: String, approval: CommunityBudget.Approval, destination: JSONObject): String? {
        val account = JSONObject(destination.toString())
        val data = client.order(session, approval, account).acceptedData() ?: return null
        val id = data.opt("orderid") as? String ?: return null
        return id.takeIf { !id.equals("null", ignoreCase = true) && (!data.has("orderId") || data.opt("orderId") == id) }
    }

    override fun keyboard(session: String, order: String, service: CommunityBudget.Service): CampusRecharge.Keyboard? {
        val data = client.keyboard(session, order, service).acceptedData() ?: return null
        if (listOf("orderid", "orderId").any { data.has(it) && data.opt(it) != order }) return null
        val keys = data.optJSONObject("passwordMap")?.takeIf { it.length() == 1 } ?: return null
        val id = keys.keys().next()
        val digits = keys.opt(id) as? String ?: return null
        return CampusRecharge.Keyboard(id, digits)
    }

    override fun readyToSettle(session: String, order: String, approval: CommunityBudget.Approval) =
        client.readyToSettle(session, order, approval)

    override fun confirm(session: String, order: String, approval: CommunityBudget.Approval,
                         keyboardId: String, mappedPassword: String): CampusRecharge.Confirmation {
        val settlement = client.settle(session, order, approval, keyboardId, mappedPassword)
        return settlement?.takeIf { it.order == order && it.approval == approval }?.result
            ?: CampusRecharge.Confirmation.UNKNOWN
    }

    private fun JSONObject.acceptedData(): JSONObject? =
        if (opt("success") == true && CampusApi.successfulResponse(this)) optJSONObject("data") else null

    companion object {
        fun from(provider: Provider?): HuiXinPaymentChannel? = provider?.huiXinClient?.let(::HuiXinPaymentChannel)
    }
}
