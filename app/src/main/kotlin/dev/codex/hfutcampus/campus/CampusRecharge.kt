package dev.codex.hfutcampus

import android.content.Context
import org.json.JSONObject
import java.math.RoundingMode
import java.net.URI
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicBoolean

/** The built-in checkout and the signed automation plugin use the same payment path. */
internal class CampusRecharge(private val app: Context) {
    data class Target(val service: CommunityBudget.Service, val id: String) {
        fun json(): JSONObject = JSONObject().put("kind", service.key).put("id", id)
    }

    data class Receipt(val status: String, val confirmation: Confirmation? = null, val orderId: String? = null) {
        val paid get() = confirmation == Confirmation.PAID
        val accepted get() = confirmation == Confirmation.ACCEPTED
        val unknown get() = confirmation == Confirmation.UNKNOWN
        val needsReview get() = accepted || unknown

        // Older plugins only know paid/unknown. Neither non-final outcome permits a retry.
        fun json(): JSONObject = JSONObject().put("status", status).put("paid", paid)
            .put("unknown", needsReview).put("orderId", orderId)
    }

    internal data class Card(val actual: Long, val pending: Long?) {
        val afterSettlement = pending?.let { actual + it }

        fun canAfford(cents: Int): Boolean = afterSettlement?.let { it >= cents } == true
    }

    internal interface PaymentChannel {
        val supportsAutomatic: Boolean

        fun createOrder(session: String, approval: CommunityBudget.Approval, destination: JSONObject): String?
        fun keyboard(session: String, order: String, service: CommunityBudget.Service): Keyboard?
        fun readyToSettle(session: String, order: String, approval: CommunityBudget.Approval): Boolean = true
        fun confirm(session: String, order: String, approval: CommunityBudget.Approval,
                    keyboardId: String, mappedPassword: String): Confirmation
    }

    internal data class Keyboard(val id: String, val digits: String)
    internal enum class Confirmation { PAID, ACCEPTED, UNKNOWN }

    private val runtime = CampusRuntime.get(app)
    private val secrets = CommunityStore(app, PROVIDER, PROVIDER_SIGNER)

    fun hasPassword(account: String): Boolean {
        val current = client(app) ?: return false
        return account.isNotBlank() && secrets.hasSecret(PASSWORD, owner(account, current.passwordScope))
    }

    // Allow clearing credentials after an upgrade, endpoint change or test grant expiry.
    fun hasStoredPassword(account: String) = secrets.hasAccountSecret(PASSWORD, account)

    fun setPassword(account: String, revision: Long, value: String?) {
        synchronized(runtime) {
            require(runtime.isConfigured && account.isNotBlank() && account == runtime.feeProfileKey() &&
                revision == runtime.configurationRevision()) { "请先登录校园卡" }
            if (value == null) {
                if (hasStoredPassword(account)) secrets.deleteSecret(PASSWORD)
            } else {
                val current = checkNotNull(client(app)) { PAYMENT_UNAVAILABLE }
                require(PIN.matches(value)) { "请输入六位支付密码" }
                secrets.saveSecret(PASSWORD, value, owner(account, current.passwordScope))
            }
        }
        CommunityJobs.cancel(app, AUTOMATION)
    }

    /** Captures the terms shown to the user. Reopening the amount page invalidates its previous action. */
    internal class ManualPayment(private val submit: (() -> Boolean) -> Receipt) {
        private val consumed = AtomicBoolean(false)
        fun cancel() { consumed.set(true) }
        fun confirm(alive: () -> Boolean): Receipt {
            if (!consumed.compareAndSet(false, true) || !alive()) return Receipt("请重新确认本次充值。")
            return submit(alive)
        }
    }

    fun prepareManual(entry: String, approval: CommunityBudget.Approval, revision: Long): ManualPayment {
        val account = approval.account
        val approvedClient = checkNotNull(client(app)) { PAYMENT_UNAVAILABLE }
        val binding = owner(account, approvedClient.passwordScope)
        val passwordRevision = requireNotNull(secrets.secretRevision(PASSWORD, binding)) { "请重新保存支付密码" }
        fun valid() = runtime.isConfigured && account == runtime.feeProfileKey() &&
            revision == runtime.configurationRevision() && client(app) === approvedClient &&
            secrets.secretRevision(PASSWORD, binding) == passwordRevision &&
            target(account, entry) == Target(approval.service, approval.room)
        check(valid()) { "充值设置已变化，请重新确认" }
        return ManualPayment { alive ->
            pay(entry, approval, revision, null) { alive() && valid() }
        }
    }

    fun target(account: String, entry: String): Target? {
        val profile = CampusFeeProfile.read(app, account)
        if (!profile.xuancheng()) return null
        val target = when (entry) {
            "regular" -> Target(CommunityBudget.Service.ELECTRIC, profile.meter(false))
            "ac" -> Target(CommunityBudget.Service.ELECTRIC, profile.meter(true))
            "shower" -> Target(CommunityBudget.Service.WATER, profile.phone)
            "net" -> Target(CommunityBudget.Service.NETWORK, "current")
            else -> return null
        }
        return target.takeIf { it.service.valid(it.id) }
    }

    fun status(account: String): JSONObject = JSONObject().put("passwordSaved", hasPassword(account))
        .put("pending", CommunityBudget.pending(app, account))

    fun balances(account: String, revision: Long, target: Target, alive: () -> Boolean): JSONObject {
        val session = session(account, revision, alive)
        val card = card(session) ?: error("无法确认校园卡余额")
        check(alive() && revision == runtime.configurationRevision())
        val fee = fee(session, target) ?: error("暂时无法查询这项余额")
        check(alive() && revision == runtime.configurationRevision() && account == runtime.feeProfileKey())
        return JSONObject().put("card", card.actual).put("cardPending", card.pending ?: JSONObject.NULL)
            .put("cardAfterSettlement", card.afterSettlement ?: JSONObject.NULL)
            .put("balanceMilli", balanceMilli(target.service, fee) ?: JSONObject.NULL)
    }

    fun payAutomatic(entry: String, approval: CommunityBudget.Approval, revision: Long, rule: JSONObject,
                     alive: () -> Boolean) = pay(entry, approval, revision, rule, alive)

    private fun pay(entry: String, approval: CommunityBudget.Approval, revision: Long, rule: JSONObject?,
                    alive: () -> Boolean): Receipt {
        val account = approval.account
        fun checkTarget(): Target {
            check(alive() && runtime.isConfigured && revision == runtime.configurationRevision() &&
                account == runtime.feeProfileKey()) {
                "账户或充值规则已变化，请重新确认"
            }
            val target = target(account, entry)
            require(target?.service == approval.service && target.id == approval.room) {
                "充值账户已变化，请重新确认"
            }
            require(approval.cents in 1..CommunityBudget.MAX_CENTS)
            if (rule != null && target.service == CommunityBudget.Service.ELECTRIC) {
                check(electricWindow()) { "电费自动充值会在 06:00–23:00 进行" }
            }
            return target
        }

        val target = checkTarget()
        val provider = app.applicationContext as? HuiXinPaymentChannel.Provider
        val channel = HuiXinPaymentChannel.from(provider) ?: return Receipt(PAYMENT_UNAVAILABLE)
        if (rule != null && !channel.supportsAutomatic) return Receipt(AUTOMATIC_UNAVAILABLE)
        val service = target.service
        val binding = owner(account, channel.passwordScope)
        val password = secrets.secret(PASSWORD, binding)
        require(PIN.matches(password)) { "请重新保存六位支付密码" }
        CommunityBudget.checkAvailable(app, approval)
        val session = session(account, revision, alive)
        val card = card(session) ?: return Receipt("暂时无法确认校园卡余额")
        val available = card.afterSettlement ?: return Receipt("暂时无法确认待圈存金额")
        if (!card.canAfford(approval.cents)) return Receipt("计入待圈存后，校园卡余额不足")
        checkTarget()
        val fee = fee(session, target) ?: return Receipt("暂时无法查询充值账户")
        if (rule != null) {
            val balance = balanceMilli(service, fee) ?: return Receipt("暂时无法确认这项余额")
            if (!automaticEligible(channel, approval, rule, available, balance)) return Receipt("重新核对后，充值条件未满足")
        }
        val destination = fee.optJSONObject("map")?.optJSONObject("data")?.takeIf { it.length() > 0 }
            ?: return Receipt("学校未返回充值账户信息")
        return placeOrder(channel, session, approval, destination, password, {
            checkTarget()
            check(channel.isCurrent(provider)) { PAYMENT_UNAVAILABLE }
            check(rule == null || channel.supportsAutomatic) { AUTOMATIC_UNAVAILABLE }
        }) { order, confirm ->
            val commitSession = session(account, revision, alive)
            checkTarget()
            check(commitSession == session && secrets.secret(PASSWORD, binding) == password) {
                "登录会话或支付设置已变化，请重新确认"
            }
            CommunityBudget.reserve(app, approval, order)
            try {
                val result = confirm(commitSession)
                when (result) {
                    Confirmation.PAID -> CommunityBudget.acknowledge(app, account, order)
                    Confirmation.ACCEPTED -> CommunityBudget.recordAccepted(app, account, order)
                    Confirmation.UNKNOWN -> Unit // Keep the reservation written before transmission.
                }
                result
            } catch (_: Exception) {
                Confirmation.UNKNOWN
            } finally {
                CommunityBudget.endSubmission(account, order)
            }
        }
    }

    private fun session(account: String, revision: Long, alive: () -> Boolean): String {
        check(alive() && runtime.isConfigured && account == runtime.feeProfileKey()) { "请先登录校园卡" }
        return runtime.communitySession(revision).also { check(alive()) { "充值操作已取消" } }
    }

    private fun card(session: String): Card? {
        val rows = request(session, CampusApi.CARDS, "GET").body()
            ?.optJSONObject("data")?.optJSONArray("card") ?: return null
        val card = (0 until rows.length()).mapNotNull(rows::optJSONObject)
            .filter { CampusApi.usableCard(it) }
            .singleOrNull() ?: return null
        val actual = integer(card.opt("db_balance"), CENTS) ?: return null
        return Card(actual, integer(card.opt("unsettle_amount"), CENTS))
    }

    private fun fee(session: String, target: Target): JSONObject? =
        request(session, CampusApi.FEE, "POST", target.service.query(target.id)).body()

    private fun request(token: String, path: String, method: String, fields: Map<String, String> = emptyMap()) =
        CommunityNetwork.request(URI(CommunitySpec.CAMPUS + path), method, JSONObject(fields), token)

    companion object {
        internal fun owner(account: String, scope: String): String {
            require(account.isNotBlank() && scope.isNotBlank() && '|' !in account && '|' !in scope)
            return "$account|$scope"
        }

        fun forgetPassword(context: Context) {
            CommunityStore(context, PROVIDER, PROVIDER_SIGNER).deleteSecret(PASSWORD)
        }

        internal fun automaticEligible(channel: PaymentChannel, approval: CommunityBudget.Approval, rule: JSONObject,
                                      available: Long, balanceMilli: Long, now: Instant = Instant.now()): Boolean {
            if (!channel.supportsAutomatic || approval.cents !in 1..CommunityBudget.MAX_CENTS ||
                available < approval.cents || !approval.service.valid(approval.room) ||
                approval.service == CommunityBudget.Service.ELECTRIC && !electricWindow(now)) return false
            val limits = rule.optJSONObject("limits") ?: return false
            val threshold = limits.opt("cardAfterSettlementAbove")?.toString()?.toLongOrNull() ?: return false
            val below = limits.opt("belowMilli")?.toString()?.toLongOrNull() ?: return false
            return threshold >= 0 && below >= 0 && available > threshold && balanceMilli < below
        }

        internal fun placeOrder(
            channel: PaymentChannel, session: String, approval: CommunityBudget.Approval, destination: JSONObject,
            password: String, validate: () -> Unit,
            submit: (String, (String) -> Confirmation) -> Confirmation
        ): Receipt {
            val service = approval.service
            require(session.isNotBlank() && approval.account.isNotBlank() && service.valid(approval.room))
            require(approval.cents in 1..CommunityBudget.MAX_CENTS && destination.length() > 0 && PIN.matches(password))
            validate()
            val order = channel.createOrder(session, approval, destination)?.takeIf(ORDER_ID::matches)
                ?: return Receipt("学校未返回有效订单号")
            validate()
            val keyboard = channel.keyboard(session, order, service)
                ?: return Receipt("暂时无法取得支付键盘")
            if (!ORDER_ID.matches(keyboard.id) || keyboard.digits.length != 10 || keyboard.digits.toSet() != DIGITS) {
                return Receipt("支付键盘格式异常，请稍后再试")
            }
            val encoded = password.map(keyboard.digits::indexOf).joinToString("")
            validate()
            // A provider read may take time. Re-check foreground, user, PIN and destination before
            // reserving an order so a cancellation during verification cannot reach the debit.
            if (!channel.readyToSettle(session, order, approval))
                return Receipt("学校未确认订单信息，请核对充值账户和金额。未提交扣款。")
            validate()
            val consumed = AtomicBoolean(false)
            val result = submit(order) { commitSession ->
                if (commitSession.isBlank() || !consumed.compareAndSet(false, true)) Confirmation.UNKNOWN
                else try {
                    validate()
                    channel.confirm(commitSession, order, approval, keyboard.id, encoded)
                } catch (_: Exception) {
                    Confirmation.UNKNOWN
                }
            }
            val message = when (result) {
                Confirmation.PAID -> ""
                Confirmation.ACCEPTED -> ACCEPTED
                Confirmation.UNKNOWN -> PENDING
            }
            return Receipt(message, result, order)
        }

        private fun JSONObject.body(): JSONObject? = optJSONObject("body")
            ?.takeIf { optInt("status") in 200..299 && CampusApi.successfulResponse(it) }

        const val PROVIDER = "dev.campusdemo.recharge"
        const val PROVIDER_SIGNER = "d0517a68cf443eff7efa88482f63740bbed92c3261e3992d5d1daf8a5faec725"
        const val AUTOMATION = "dev.campusdemo.auto-recharge"
        private const val AUTOMATION_SIGNER = "6059805b8795e1dbe7c89a8d73d737b6e6f95f13a6e52dd0cf7296ae5fbc01e7"
        private fun client(app: Context) = (app.applicationContext as? HuiXinPaymentChannel.Provider)?.huiXinClient

        fun inAppPaymentsAvailable(app: Context): Boolean = client(app) != null

        fun serviceHost(app: Context): String? = client(app)?.serviceHost

        // Legacy HFP forms do not use the authorized payment channel.
        fun legacyPaymentsAvailable(): Boolean = false

        fun automaticPaymentsAvailable(app: Context): Boolean = client(app)?.supportsAutomatic == true

        const val AUTOMATIC_UNAVAILABLE = "自动充值暂未开放。"
        const val PAYMENT_UNAVAILABLE = "应用内缴费暂不可用，请前往慧新易校缴费。"
        const val ACCEPTED = "已受理预扣，尚未确认实际扣款和到账。请核对校园卡账单和缴费项目余额，勿重复提交。"
        const val PENDING = "暂时无法确认是否已扣款。请核对校园卡账单和缴费项目余额，勿重复提交。"
        private const val PASSWORD = "payment-password"
        private val PIN = Regex("[0-9]{6}")
        private val DIGITS = "0123456789".toSet()
        private val ORDER_ID = Regex("[A-Za-z0-9_-]{1,100}")
        private val CENTS = Regex("[+-]?[0-9]{1,12}(?:\\.0{1,8})?")
        private val MILLI = Regex("-?[0-9]{1,12}")
        private val MONEY = Regex("""[¥￥]?\s*(-?[0-9]{1,10}(?:\.[0-9]{1,8})?)\s*(?:元|[（(]\s*元\s*[）)])?""")
        private val ELECTRIC_NAMES = setOf("剩余金额", "剩余电费", "电费余额", "当前余额", "账户余额", "余额")
        private val INLINE = Regex("""(?:剩余金额|剩余电费|电费余额|当前余额|账户余额)\s*[:：]\s*([¥￥]?\s*-?[0-9]{1,10}(?:\.[0-9]{1,8})?)(?![\d.])(?=[ \t]*(?:元|[（(]\s*元\s*[）)]|$|[\r\n,，;；。]))""")
        private val BEIJING = ZoneOffset.ofHours(8)

        private val AUTOMATION_METHODS = setOf("status", "balances", "recharge")

        fun signedAutomation(id: String, signer: String): Boolean = id == AUTOMATION && signer == AUTOMATION_SIGNER

        fun signedAutomation(plugin: PluginBundle): Boolean = signedAutomation(plugin.id, plugin.signer)

        fun officialAutomation(plugin: PluginBundle): Boolean = signedAutomation(plugin) && plugin.revision >= 10

        fun provides(plugin: PluginBundle, id: String, pin: CommunitySpec.Dependency): Boolean =
            id == PROVIDER && officialAutomation(plugin) && pin.signer == PROVIDER_SIGNER &&
                pin.revision == 13 && AUTOMATION_METHODS.containsAll(pin.methods)

        fun usesLegacyAutomationDependency(plugin: PluginBundle): Boolean {
            if (!signedAutomation(plugin) || plugin.revision !in 9..10) return false
            val spec = plugin.community ?: return false
            val pin = spec.dependencies[PROVIDER] ?: return false
            return spec.dependencies.size == 1 && pin.signer == PROVIDER_SIGNER &&
                pin.revision in 12..13 && pin.methods == AUTOMATION_METHODS
        }

        fun electricWindow(now: Instant = Instant.now()): Boolean = now.atOffset(BEIJING).hour in 6..22

        private fun integer(value: Any?, pattern: Regex): Long? = value?.toString()?.trim()
            ?.takeIf(pattern::matches)?.toBigDecimalOrNull()?.longValueExact()

        private fun money(value: Any?): Long? = MONEY.matchEntire(value?.toString()?.trim().orEmpty())
            ?.groupValues?.get(1)?.toBigDecimal()?.movePointRight(3)?.setScale(0, RoundingMode.CEILING)?.longValueExact()

        internal fun balanceMilli(service: CommunityBudget.Service, fee: JSONObject): Long? {
            val map = fee.optJSONObject("map") ?: return null
            if (service == CommunityBudget.Service.WATER) return integer(map.optJSONObject("data")?.opt("accountMoney"), MILLI)
            val details = map.optJSONObject("showData") ?: return null
            val labels = if (service == CommunityBudget.Service.NETWORK) setOf("储值余额") else ELECTRIC_NAMES
            val amounts = mutableSetOf<Long>()
            for (key in details.keys()) {
                val label = key.substringBefore('（').substringBefore('(').trim()
                if (label in labels) {
                    if (key.trim().removePrefix(label).trim() !in setOf("", "（元）", "(元)")) return null
                    amounts += money(details.opt(key)) ?: return null
                } else if (service == CommunityBudget.Service.ELECTRIC) {
                    val value = details.opt(key) as? String ?: continue
                    for (match in INLINE.findAll(value)) amounts += money(match.groupValues[1]) ?: return null
                }
            }
            return amounts.singleOrNull()
        }
    }
}
