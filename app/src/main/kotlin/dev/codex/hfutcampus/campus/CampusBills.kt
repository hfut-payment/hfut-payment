package dev.codex.hfutcampus

import org.json.JSONObject
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

internal object CampusBills {
    const val PATH = "/berserker-search/search/personal/turnover"
    const val PAGE_SIZE = 30
    const val MAX_PAGE = Int.MAX_VALUE / PAGE_SIZE
    const val MAX_KEYWORD = 60

    fun query(page: Int, keyword: String): Map<String, String> {
        require(page in 1..MAX_PAGE)
        val term = keyword.trim()
        require(term.length <= MAX_KEYWORD && term.none(Char::isISOControl))
        return linkedMapOf("current" to page.toString(), "size" to PAGE_SIZE.toString()).apply {
            if (term.isNotEmpty()) put("info", term)
        }
    }

    data class Bill(
        val title: String,
        val type: String,
        val amountCents: Long?,
        val transactionTime: String,
        val postedTime: String,
        val order: String
    ) {
        private val time get() = transactionTime.ifEmpty { postedTime }
        val date: LocalDate? get() = runCatching { LocalDate.parse(time.take(10)) }.getOrNull()
        val clock: String get() = runCatching {
            LocalDateTime.parse(time.replace(' ', 'T')).format(CLOCK)
        }.getOrDefault("")
        val amount: String
            get() {
                val cents = amountCents ?: return "金额未提供"
                val number = BigDecimal.valueOf(cents, 2)
                val sign = when {
                    cents < 0 -> "−"
                    cents > 0 && isIncome(type, title) -> "+"
                    else -> ""
                }
                return "$sign¥${number.abs().toPlainString()}"
            }
        val credit: Boolean get() = (amountCents ?: 0) > 0 && isIncome(type, title)
        val predebit: Boolean get() = (type == "预扣" || type == "预扣款") &&
            amountCents != null && amountCents != 0L && REVERSAL_MARKERS.none(title::contains)
    }

    enum class Review { ABSENT, MULTIPLE, CHECK_DIRECTION, CHECK_AMOUNT, PREDEBIT, SAME_DEBIT }

    data class Page(val current: Int, val rows: List<Bill>, val total: Long, val size: Int = PAGE_SIZE) {
        val hasNext get() = rows.isNotEmpty() && current < MAX_PAGE && current.toLong() * size < total

        fun singlePredebit(bill: Bill) = bill.predebit && bill.order.isNotEmpty() &&
            rows.singleOrNull { it.order == bill.order } == bill

        /** A page of card transactions cannot attest to delivery or exclude a later reversal. */
        fun compare(pending: CommunityBudget.Pending): Review {
            if (pending.order.isBlank() || pending.cents !in 1..CommunityBudget.MAX_CENTS) return Review.ABSENT
            val same = rows.filter { it.order == pending.order }
            if (same.isEmpty()) return Review.ABSENT
            if (same.size != 1) return Review.MULTIPLE
            val row = same.single()
            // Do not infer direction from user-visible free text or an unsigned amount.
            val amount = row.amountCents ?: return Review.CHECK_DIRECTION
            if (REVERSAL_MARKERS.any(row.title::contains)) return Review.CHECK_DIRECTION
            val expected = pending.cents.toLong()
            if (row.predebit) {
                return if (amount == expected || amount == -expected) Review.PREDEBIT else Review.CHECK_AMOUNT
            }
            if (row.type.isEmpty() || !isExpense(row.type, "") || amount >= 0 || "预扣" in row.title)
                return Review.CHECK_DIRECTION
            return if (amount == -expected) Review.SAME_DEBIT else Review.CHECK_AMOUNT
        }
    }

    fun parse(response: JSONObject, page: Int): Page {
        val data = response.optJSONObject("data") ?: invalid()
        val records = data.optJSONArray("records") ?: invalid()
        val total = integer(data.opt("total"))?.takeIf { it >= 0 } ?: invalid()
        if (data.has("current") && integer(data.opt("current")) != page.toLong()) invalid()
        val size = if (data.has("size")) integer(data.opt("size"))?.takeIf { it in 1L..PAGE_SIZE.toLong() }
            ?.toInt() ?: invalid() else PAGE_SIZE
        if (records.length() > size) invalid()
        val rows = List(records.length()) { index ->
            val row = records.optJSONObject(index) ?: invalid()
            val type = row.text("turnoverType", 40)
            val description = row.text("resume", 160)
            val cents = integer(row.opt("tranamt"))
            val signed = when {
                cents == null || cents <= 0 -> cents
                isIncome(type, description) -> cents
                isExpense(type, description) -> -cents
                else -> cents
            }
            Bill(description.ifEmpty { type.ifEmpty { "校园卡交易" } }, type, signed,
                row.text("jndatetimeStr", 40), row.text("effectdateStr", 40),
                orderReference(row))
        }.sortedByDescending { it.transactionTime.ifEmpty { it.postedTime } }
        return Page(page, rows, total, size)
    }

    private fun orderReference(row: JSONObject): String {
        val names = listOf("orderId", "orderid").filterNot(row::isNull)
        val references = names.map { key ->
            val value = CampusApi.field(row, key) ?: return ""
            if (value != row.opt(key)?.toString()) return ""
            value
        }
        return references.distinct().singleOrNull().orEmpty()
    }

    private val REVERSAL_MARKERS = listOf("退款", "退费", "退回", "撤销", "冲正", "冲销", "取消", "失败", "未扣", "未预扣")
    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
    private val CONTROL = Regex("[\\p{Cc}]+")
    private fun isIncome(type: String, description: String): Boolean =
        type in setOf("充值", "补助", "退款", "存款", "圈存") ||
            (type.isEmpty() && listOf("充值", "补助", "退款", "存款", "圈存").any(description::contains))

    private fun isExpense(type: String, description: String): Boolean =
        type in setOf("消费", "扣款", "取款", "支出", "缴费") ||
            (type.isEmpty() && listOf("消费", "扣款", "缴费").any(description::contains))

    private fun JSONObject.text(name: String, limit: Int): String =
        (opt(name) as? String).orEmpty().replace(CONTROL, " ").trim().take(limit)

    private fun integer(value: Any?): Long? = value?.toString()?.toLongOrNull()

    private fun invalid(): Nothing = throw CampusApi.Failure("protocol", "校园卡服务未返回有效账单，请稍后再试。", false)
}
