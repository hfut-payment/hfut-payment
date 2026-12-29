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
        // Each step validates its own response. Only the last one can be a message-only pre-debit.
        return if (active()) response else rejected()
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
        val form = HuiXinDirectForms.order(approval, recipient.data) ?: return rejected()
        val id = HuiXinDirectForms.orderId(submit(session, form), service) ?: return rejected()
        if (!verified(session, id, approval, State.AWAITING_PAYMENT)) return rejected()
        return accepted(JSONObject().put("orderid", id))
    }

    override fun keyboard(session: String, order: String, service: Service): JSONObject {
        val result = submit(session, HuiXinDirectForms.keyboard(order, service))
        val keys = HuiXinDirectForms.keyboardData(result, order, service) ?: return rejected()
        return accepted(JSONObject().put("orderid", order).put("passwordMap", JSONObject().put(keys.id, keys.digits)))
    }

    override fun readyToSettle(session: String, order: String, approval: Approval) =
        HuiXinDirectForms.validId(order) && verified(session, order, approval, State.AWAITING_PAYMENT)

    override fun settle(session: String, order: String, approval: Approval, keyboardId: String,
                        mappedPassword: String): HuiXinPaymentChannel.Settlement? {
        val form = HuiXinDirectForms.confirmation(order, approval.service, keyboardId, mappedPassword)
        return when (HuiXinDirectForms.classify(submit(session, form), order, approval)) {
            HuiXinDirectForms.Reply.PREDEBIT ->
                HuiXinPaymentChannel.Settlement(order, approval, CampusRecharge.Confirmation.ACCEPTED)
            HuiXinDirectForms.Reply.CHECK_RECEIPT -> if (verified(session, order, approval, State.SETTLED))
                HuiXinPaymentChannel.Settlement(order, approval, true) else null
            HuiXinDirectForms.Reply.UNCERTAIN -> null
        }
    }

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
