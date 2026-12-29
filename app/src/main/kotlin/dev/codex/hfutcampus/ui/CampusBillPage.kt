package dev.codex.hfutcampus

import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.progressindicator.CircularProgressIndicator
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class CampusBillPage(
    private val activity: MainActivity,
    private val runtime: CampusRuntime,
    private val navigation: CampusNavigation,
    private val pending: CommunityBudget.Pending? = null
) {
    private val screen = CampusFeePages.Screen(activity, navigation, if (pending == null) "校园卡账单" else "核对缴费账单")
    private val content = CampusUi.column(activity)
    private val header = CampusUi.row(activity)
    private val count = text("", 13, CampusUi.MUTED)
    private val search = button("搜索") { searchBills() }
    private val clear = CampusUi.iconButton(activity, "close", "清除搜索") {
        if (!loading) { keyword = ""; load(1) }
    }.apply { visibility = View.GONE }
    private val refresh = CampusUi.iconButton(activity, "refresh", "刷新账单") { load(current) }
    private var keyword = ""
    private var current = 1
    private var active = false
    private var loading = false
    private val accountRevision = runtime.configurationRevision()

    fun open(source: View?) {
        count.maxLines = 2
        count.ellipsize = TextUtils.TruncateAt.END
        header.addView(count, LinearLayout.LayoutParams(0, -2, 1f))
        if (pending == null) {
            header.addView(clear, LinearLayout.LayoutParams(dp(44), dp(44)))
            header.addView(search, LinearLayout.LayoutParams(-2, dp(44)))
        }
        header.addView(refresh, LinearLayout.LayoutParams(dp(44), dp(44)))
        add(screen.body, header, 8)
        add(screen.body, content, 4)
        active = navigation.push(screen, source) { active = false }
        if (active) load(1)
    }

    private fun searchBills() {
        if (pending != null || !active || loading || !accountIsCurrent()) return
        val sheet = activity.sheet("搜索账单", "关键词会发送到校园卡服务。请勿输入学号、密码或付款码。")
        val field = CampusUi.edit(activity).apply {
            hint = "例如 食堂、电费"
            setTextColor(CampusUi.INK)
            setHintTextColor(CampusUi.MUTED)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = CampusUi.shape(activity, CampusUi.BG, 14f)
            isSingleLine = true
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            filters = arrayOf(InputFilter.LengthFilter(CampusBills.MAX_KEYWORD))
            setText(keyword)
            setSelection(length())
        }
        fun submit() {
            if (!sheet.isShowing || loading || !active) return
            val term = field.text?.toString().orEmpty().trim()
            if (term.any(Char::isISOControl)) {
                field.error = "请输入单行关键词"
                return
            }
            sheet.dismiss()
            keyword = term
            load(1)
        }
        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEARCH) { submit(); true } else false
        }
        sheet.field(field)
        sheet.action("搜索", true, false, Runnable { submit() })
        sheet.show()
    }

    private fun load(page: Int) {
        if (!active || loading) return
        if (!accountIsCurrent()) {
            listOf(refresh, search, clear).forEach { it.isEnabled = false }
            count.text = ""
            content.removeAllViews()
            message("请重新打开账单", "校园卡登录状态已变化。")
            return
        }
        current = page
        loading = true
        listOf(refresh, search, clear).forEach { it.isEnabled = false }
        clear.visibility = if (keyword.isEmpty()) View.GONE else View.VISIBLE
        count.text = keyword
        content.removeAllViews()
        val box = card(content, 0)
        box.gravity = Gravity.CENTER_HORIZONTAL
        add(box, CircularProgressIndicator(activity).apply {
            isIndeterminate = true
            setIndicatorColor(CampusUi.PRIMARY)
        }, 5, -2)
        add(box, text("正在查询账单…", 14, CampusUi.MUTED), 12, -2)
        screen.scrollTo(0, 0)
        // Always compare the order locally. Never put it in the campus search query.
        runtime.requestBills(page, if (pending == null) keyword else "") { result ->
            if (!active || activity.isDestroyed) return@requestBills
            loading = false
            listOf(refresh, search, clear).forEach { it.isEnabled = accountIsCurrent() }
            content.removeAllViews()
            if (!accountIsCurrent()) {
                count.text = ""
                message("请重新打开账单", "校园卡登录状态已变化。")
            } else result.fold(::render) { failure ->
                val reason = (failure as? CampusApi.Failure)?.message ?: "请稍后重试。"
                val hint = pending?.let {
                    "${it.label} · ¥${it.amount}\n订单号 ${it.order}\n$reason\n请稍后刷新账单，勿重复提交缴费。"
                } ?: reason
                message("暂时无法查看账单", hint, if (pending == null) "重试" else "刷新账单") { load(page) }
            }
        }
    }

    private fun accountIsCurrent(): Boolean =
        runtime.isConfigured && accountRevision == runtime.configurationRevision()

    private fun render(page: CampusBills.Page) {
        count.text = if (keyword.isEmpty()) "共 ${page.total} 笔" else "「$keyword」\n共 ${page.total} 笔"
        pending?.let { review(page, it) }
        if (page.rows.isEmpty()) {
            if (page.current == 1 && keyword.isNotEmpty()) {
                message("没有匹配的账单", "可换个关键词，或清除搜索查看全部记录。")
            } else if (page.current == 1) message("暂无交易记录")
            else message("这一页暂无交易", action = "返回第一页") { load(1) }
        }
        page.rows.groupBy { it.date }.forEach { (date, bills) ->
            val title = date?.format(DAY) ?: "日期未提供"
            add(content, text(title, 14, CampusUi.MUTED).also(CampusUi::medium), 14)
            val group = CampusUi.column(activity).apply {
                background = CampusUi.shape(activity, CampusUi.WHITE, 22f)
                setPadding(dp(8), dp(4), dp(8), dp(4))
            }
            add(content, group, 8)
            bills.forEachIndexed { index, bill ->
                if (index > 0) group.addView(View(activity).apply {
                    setBackgroundColor(CampusUi.BG)
                }, LinearLayout.LayoutParams(-1, dp(1)).apply { marginStart = dp(10); marginEnd = dp(10) })
                group.addView(billRow(bill, pending == null && page.singlePredebit(bill)))
            }
        }
        if (page.current > 1 || page.rows.isNotEmpty() && page.hasNext) {
            val controls = CampusUi.row(activity)
            controls.addView(button("上一页") { load(page.current - 1) }.apply {
                isEnabled = page.current > 1
                if (!isEnabled) alpha = 0.45f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            controls.addView(text("第 ${page.current} 页", 13, CampusUi.MUTED).apply {
                gravity = Gravity.CENTER
                setPadding(dp(8), 0, dp(8), 0)
            }, LinearLayout.LayoutParams(-2, -2))
            controls.addView(button("下一页") { load(page.current + 1) }.apply {
                isEnabled = page.rows.isNotEmpty() && page.hasNext
                if (!isEnabled) alpha = 0.45f
            }, LinearLayout.LayoutParams(0, -2, 1f))
            add(content, controls, 18)
        }
    }

    private fun review(page: CampusBills.Page, order: CommunityBudget.Pending) {
        val match = page.compare(order)
        val hint = when (match) {
            CampusBills.Review.ABSENT -> "本页未找到相同订单号。流水可能延迟或未提供订单号，请勿重复付款。"
            CampusBills.Review.MULTIPLE -> "本页有多条同号流水，请逐条核对扣款与退款。"
            CampusBills.Review.CHECK_DIRECTION -> "找到同号流水，尚不能确认支出。请核对交易类型、金额和退款情况。"
            CampusBills.Review.CHECK_AMOUNT -> "同号流水金额与订单不符，请核对明细。"
            CampusBills.Review.PREDEBIT -> "本页有同号、同金额的预扣记录。实际扣款和到账仍需核对，请勿重复提交。"
            CampusBills.Review.SAME_DEBIT -> "本页有一笔订单号和金额相符的支出。请再核实是否退款和实际到账情况。"
        }
        val box = card(content, 0, CampusUi.TINT)
        val label = when (match) {
            CampusBills.Review.PREDEBIT -> "已受理"
            CampusBills.Review.MULTIPLE, CampusBills.Review.CHECK_AMOUNT, CampusBills.Review.CHECK_DIRECTION -> "结果待核对"
            else -> order.label
        }
        add(box, text("$label  ¥${order.amount}", 16, CampusUi.PRIMARY).also(CampusUi::medium), 0)
        add(box, text("订单号 ${order.order}", 13, CampusUi.INK), 6)
        add(box, text(hint, 14, CampusUi.INK), 10)
        add(box, text("仅在本机比对当前页，不会更改订单状态。", 12, CampusUi.MUTED), 8)
    }

    private fun billRow(bill: CampusBills.Bill, predebit: Boolean): View {
        val row = CampusUi.row(activity).apply {
            setPadding(dp(10), dp(12), dp(10), dp(12))
            background = CampusUi.ripple(activity, CampusUi.WHITE, 14f)
            isFocusable = true
            setOnClickListener { if (accountIsCurrent()) detail(bill, predebit) }
        }
        val icon = CampusUi.icon(activity, "receipt", CampusUi.PRIMARY).apply {
            setPadding(dp(8), dp(8), dp(8), dp(8))
            background = CampusUi.shape(activity, CampusUi.BG, 12f)
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(36), dp(36)))
        val labels = CampusUi.column(activity)
        if (bill.order.isNotEmpty() && bill.order == pending?.order) {
            labels.addView(text("同一订单号", 12, CampusUi.PRIMARY).also(CampusUi::medium))
        }
        labels.addView(text(bill.title, 15, CampusUi.INK).also(CampusUi::medium))
        val subtitle = listOfNotNull(bill.clock, bill.type, "已受理".takeIf { predebit })
            .filter(String::isNotEmpty).joinToString(" · ")
        if (subtitle.isNotEmpty()) add(labels, text(subtitle, 12, CampusUi.MUTED), 4)
        row.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(10)
            marginEnd = dp(10)
        })
        val color = when {
            bill.amountCents == null -> CampusUi.MUTED
            bill.credit -> CampusUi.PRIMARY
            else -> CampusUi.INK
        }
        row.addView(text(bill.amount, if (bill.amountCents == null) 12 else 16, color).apply {
            gravity = Gravity.END
            maxWidth = dp(125)
            fontFeatureSettings = "tnum"
            CampusUi.medium(this)
        })
        return row
    }

    private fun detail(bill: CampusBills.Bill, predebit: Boolean) {
        val sheet = activity.sheet("交易详情", bill.title)
        if (predebit) sheet.paragraph("预扣已受理。请再核对后续扣款和缴费项目到账情况，勿重复付款。", CampusUi.MUTED)
        val box = card(sheet.body, 0, CampusUi.BG)
        listOf(
            "交易金额" to bill.amount,
            "交易类型" to bill.type,
            "交易时间" to bill.transactionTime,
            "入账时间" to bill.postedTime,
            "订单号" to bill.order
        ).filter { it.second.isNotEmpty() }.forEachIndexed { index, (label, value) ->
            add(box, text(label, 12, CampusUi.MUTED), if (index == 0) 0 else 14)
            add(box, text(value, 15, CampusUi.INK).apply {
                CampusUi.medium(this)
                setTextIsSelectable(label == "订单号")
            }, 4)
        }
        sheet.show()
    }

    private fun message(title: String, description: String = "", action: String = "重试", tap: (() -> Unit)? = null) {
        val box = card(content, 0)
        add(box, text(title, 16, CampusUi.INK).also(CampusUi::medium), 0)
        if (description.isNotEmpty()) add(box, text(description, 13, CampusUi.MUTED), 6)
        tap?.let { add(box, button(action, it), 12) }
    }

    private fun card(parent: LinearLayout, gap: Int, color: Int = CampusUi.WHITE): LinearLayout =
        CampusUi.column(activity).apply {
            background = CampusUi.shape(activity, color, 22f)
            setPadding(dp(17), dp(16), dp(17), dp(16))
            add(parent, this, gap)
        }

    private fun add(parent: LinearLayout, child: View, gap: Int, width: Int = -1) {
        parent.addView(child, LinearLayout.LayoutParams(width, -2).apply { topMargin = dp(gap) })
    }

    private fun text(value: String, size: Int, color: Int): TextView = CampusUi.text(activity, value, size, color)
    private fun button(label: String, tap: () -> Unit) = CampusUi.button(activity, label, false, false, tap)
    private fun dp(value: Int) = CampusUi.dp(activity, value.toFloat())

    private companion object {
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy年M月d日  EEEE", Locale.SIMPLIFIED_CHINESE)
    }
}
