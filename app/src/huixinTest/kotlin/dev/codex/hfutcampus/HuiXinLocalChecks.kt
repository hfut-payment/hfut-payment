package dev.codex.hfutcampus

import dev.codex.hfutcampus.CommunityBudget.Approval
import dev.codex.hfutcampus.CommunityBudget.Service
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** No Context, network, account store or user input. Runs the same checks on Android and the JVM. */
internal object HuiXinLocalChecks {
    class Result(val label: String, val ok: Boolean)

    fun run(): List<Result> = buildList {
        fun verify(label: String, test: () -> Unit) {
            add(Result(label, runCatching(test).isSuccess))
        }
        verify("登录键盘和付款码有效期") {
            val client = CampusApi(CampusApi.Transport { _, path, _, form, _ ->
                when (path) {
                    CampusApi.LOGIN_KEYBOARD -> JSONObject("""{"data":{"uuid":"fixture","numberKeyboard":"a%+;[}K09Y"}}""")
                    "/berserker-auth/oauth/token" -> {
                        check(form["password"] == "a%+;[}\$1\$fixture")
                        JSONObject("""{"access_token":"fixture"}""")
                    }
                    "/berserker-app/ykt/tsm/codebarPayinfo" ->
                        JSONObject("""{"data":[{"code":"CARD","account":"demo","payacc":"###","paytype":"1"}]}""")
                    "/berserker-app/ykt/tsm/batchGetBarCodeGet" ->
                        JSONObject("""{"data":{"barcode":["NOT-A-PAYMENT"],"expires":30}}""")
                    else -> error("Unexpected request")
                }
            }, CampusApi.Clock { 100L })
            client.configure("demo", "012345", "codebarPayinfo")
            check(client.refresh().deadline == 30_100L)
        }
        verify("余额、待圈存和账单搜索") {
            val reply = JSONObject("""{"data":{"card":[{"account":"demo","db_balance":2000,"unsettle_amount":-150}]}}""")
            check(CampusFees.parse(CampusFees.Kind.CARD, reply, "card:demo").primary == "¥18.50")
            check(CampusBills.query(1, " 电费 ")["info"] == "电费")
            val page = CampusBills.parse(JSONObject("""{"data":{"total":1,"records":[{"turnoverType":"缴费","tranamt":317}]}}"""), 1)
            check(page.rows.single().amountCents == -317L && !page.hasNext)
        }
        val targets = listOf(
            "常规电费" to Approval("fixture", "300123111", 317),
            "空调电费" to Approval("fixture", "300123112", 317),
            "校园网" to Approval("fixture", "current", 317, Service.NETWORK),
            "洗浴" to Approval("fixture", "13000000000", 317, Service.WATER)
        )
        for ((name, approval) in targets) verify("$name · 模拟订单") {
            val sdk = Fixture(approval)
            val receipt = sdk.checkout()
            check(receipt.paid && !receipt.unknown && sdk.calls == listOf("order", "keyboard", "settle"))
            check(sdk.destination.length() == 1)
        }
        val approval = targets.first().second
        verify("异常订单与支付键盘拦截") {
            for (reply in listOf("""{"success":false,"data":{"orderid":"demo"}}""",
                """{"code":401,"success":true,"data":{"orderid":"demo"}}""",
                """{"success":true,"data":{"orderid":"invalid order"}}""")) {
                val sdk = Fixture(approval).apply { orderResponse = JSONObject(reply) }
                check(!sdk.checkout().paid && sdk.calls == listOf("order"))
            }
            for (keys in listOf("""{"x":"1234567899"}""", """{"x":"0123456789","y":"9876543210"}""", "{}")) {
                val sdk = Fixture(approval).apply { keyboardData.put("passwordMap", JSONObject(keys)) }
                check(!sdk.checkout().paid && "settle" !in sdk.calls)
            }
            val mismatch = Fixture(approval).apply { keyboardData.put("orderid", "other") }
            check(!mismatch.checkout().paid && "settle" !in mismatch.calls)
        }
        verify("订单核对、超时和重复提交") {
            val sdk = Fixture(approval)
            check(sdk.checkout(doubleTap = true).paid && sdk.calls.count { it == "settle" } == 1)
            for (scenario in listOf("timeout", "unknown", "other", "amount", "target", "account", "unpaid")) {
                val uncertain = Fixture(approval).apply { result = scenario }
                val receipt = uncertain.checkout()
                check(!receipt.paid && receipt.unknown && receipt.orderId == "demo-order")
                check(uncertain.calls.count { it == "settle" } == 1)
            }
            val entries = JSONArray("""[{"order":"unresolved","cents":317,"time":1,"unknown":true}]""")
            check(runCatching { CommunityBudget.checkAvailable(entries, 100000000L, 1) }.isFailure)
            val pending = CommunityBudget.unresolved(entries).single()
            check(runCatching { CommunityBudget.markReviewed(entries, pending.copy(order = "stale")) }.isFailure)
            CommunityBudget.markReviewed(entries, pending)
            check(CommunityBudget.unresolved(entries).isEmpty())
        }
        verify("自动充值授权、限额与时段") {
            val rule = JSONObject("""{"limits":{"cardAfterSettlementAbove":1000,"belowMilli":3000}}""")
            val sdk = Fixture(approval)
            val provider = object : HuiXinPaymentChannel.Provider {
                override var huiXinClient: HuiXinPaymentChannel.AuthorizedClient? = null
            }
            check(HuiXinPaymentChannel.from(provider) == null)
            provider.huiXinClient = sdk
            val channel = checkNotNull(HuiXinPaymentChannel.from(provider))
            check(channel.isCurrent(provider))
            val open = Instant.parse("2026-11-10T22:00:00Z")
            fun allowed(available: Long, balance: Long, at: Instant = open) =
                CampusRecharge.automaticEligible(channel, approval, rule, available, balance, at)
            check(!allowed(2000, 1000))
            sdk.supportsAutomatic = true
            check(allowed(2000, 1000) && !allowed(1000, 1000) && !allowed(2000, 3000))
            check(!allowed(2000, 1000, open.minusMillis(1)) && !allowed(2000, 1000, open.plusSeconds(17 * 3600L)))
            provider.huiXinClient = null
            check(!channel.isCurrent(provider))
            val entries = JSONArray("""[{"order":"prior","cents":99900,"time":1,"unknown":false}]""")
            check(runCatching { CommunityBudget.checkAvailable(entries, 2, 1) }.exceptionOrNull() is CommunityBudget.LimitReached)
        }
    }

    private class Fixture(private val expected: Approval) : HuiXinPaymentChannel.AuthorizedClient {
        override var supportsAutomatic = false
        val destination = JSONObject("""{"account":"fixture"}""")
        var orderResponse = JSONObject("""{"success":true,"data":{"orderid":"demo-order"}}""")
        val keyboardData = JSONObject("""{"passwordMap":{"demo-key":"5830179624"}}""")
        var result = "paid"
        val calls = mutableListOf<String>()

        fun checkout(doubleTap: Boolean = false): CampusRecharge.Receipt =
            CampusRecharge.placeOrder(HuiXinPaymentChannel(this), "fixture", expected, destination, "012345", {}) { _, submit ->
                val receipt = submit("fixture")
                if (doubleTap) check(submit("fixture") == CampusRecharge.Confirmation.UNKNOWN)
                receipt
            }

        override fun order(session: String, approval: Approval, destination: JSONObject): JSONObject {
            check(session == "fixture" && expected == approval && approval.amount == "3.17")
            check(destination !== this.destination && destination.optString("account") == "fixture")
            calls += "order"
            destination.put("changed", true)
            return orderResponse
        }

        override fun keyboard(session: String, order: String, service: Service): JSONObject {
            check(order == "demo-order" && service == expected.service)
            calls += "keyboard"
            return JSONObject().put("success", true).put("data", keyboardData)
        }

        override fun settle(session: String, order: String, approval: Approval, keyboardId: String,
                            mappedPassword: String): HuiXinPaymentChannel.Settlement? {
            check(order == "demo-order" && expected == approval && keyboardId == "demo-key" && mappedPassword == "348290")
            calls += "settle"
            if (result == "timeout") throw java.net.SocketTimeoutException()
            if (result == "unknown") return null
            val settled = when (result) {
                "amount" -> approval.copy(cents = 318)
                "account" -> approval.copy(account = "other")
                "target" -> approval.copy(room = "300123112")
                else -> approval
            }
            return HuiXinPaymentChannel.Settlement(if (result == "other") "other" else order, settled, result != "unpaid")
        }
    }
}
