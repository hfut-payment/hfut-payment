package dev.codex.hfutcampus

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView

/** Test variant only. No external input is used to select the client or run the fixtures. */
class HuiXinCheckActivity : Activity() {
    private var opened: CampusSheet? = null
    @Volatile private var foreground = false
    private lateinit var notice: android.widget.TextView

    private fun dp(size: Int) = CampusUi.dp(this, size.toFloat())
    private fun label(value: String, size: Int, color: Int = CampusUi.INK) =
        CampusUi.text(this, value, size, color).apply { setLineSpacing(dp(3).toFloat(), 1f) }

    private fun LinearLayout.append(child: View, gap: Int = 0) =
        addView(child, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = ScrollView(this).apply { setBackgroundColor(CampusUi.BG); isFillViewport = true }
        setContentView(root)
        CampusInsets.page(window, root)
        val content = CampusUi.column(this).apply { setPadding(dp(20), dp(20), dp(20), dp(24)) }
        root.addView(content)
        val header = CampusUi.row(this)
        header.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_brand)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        header.addView(label(getString(R.string.app_name), 19).also(CampusUi::medium),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        header.addView(label(BuildConfig.VERSION_NAME, 12, CampusUi.MUTED))
        content.append(header)

        if (BuildConfig.HUIXIN_DIRECT) {
            val panel = CampusUi.column(this).apply {
                background = CampusUi.shape(this@HuiXinCheckActivity, CampusUi.WHITE, 24f)
                setPadding(dp(18), dp(18), dp(18), dp(18))
            }
            panel.append(label("应用内直付", 20).also(CampusUi::medium))
            notice = label("", 15, CampusUi.INK)
            panel.append(notice, 12)
            panel.append(label("宣城校区 · 常规电费、空调电费、校园网、洗浴", 13, CampusUi.MUTED), 12)
            content.append(panel, 18)
            if (BuildConfig.HUIXIN_APPROVAL) {
                val app = application as HuiXinTestApplication
                lateinit var verify: View
                verify = CampusUi.button(this, "核验直付授权", true, false) {
                    if (!verify.isEnabled) return@button
                    verify.isEnabled = false
                    notice.text = "正在核验校方和授权服务，不会提交订单…"
                    Thread({
                        app.verifyApproval()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                verify.isEnabled = true
                                updateNotice()
                            }
                        }
                    }, "check-payment-authorization").start()
                }
                content.append(verify, 16)
            }
            content.append(CampusUi.button(this, "进入校园卡", true, false) {
                startActivity(Intent(this, MainActivity::class.java))
            }, 16)
            return
        }

        val card = CampusUi.column(this).apply {
            background = CampusUi.shape(this@HuiXinCheckActivity, CampusUi.WHITE, 24f)
            setPadding(dp(18), dp(18), dp(18), dp(14))
        }
        val headline = CampusUi.row(this)
        headline.addView(label("慧新易校离线自检", 19).also(CampusUi::medium), LinearLayout.LayoutParams(0, -2, 1f))
        val summary = label("检查中", 14, CampusUi.PRIMARY).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = CampusUi.shape(this@HuiXinCheckActivity, CampusUi.TINT, 12f)
        }
        headline.addView(summary)
        card.append(headline)
        card.append(label("使用本机样例，无需登录。不会联网、生成真实订单或扣款。", 13, CampusUi.MUTED), 9)
        val results = CampusUi.column(this)
        card.append(results, 10)
        content.append(card, 18)

        notice = label("", 13, CampusUi.MUTED)
        content.append(notice, 16)
        content.append(CampusUi.button(this, "进入应用测试", true, false) {
            startActivity(Intent(this, MainActivity::class.java))
        }, 16)
        val actions = CampusUi.row(this)
        actions.addView(CampusUi.button(this, "离线试用缴费", false, false) { sampleMenu() },
            LinearLayout.LayoutParams(0, -2, 1f))
        val retry = CampusUi.button(this, "重新自检", false, false) {}
        actions.addView(retry, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        content.append(actions, 10)

        fun runChecks() {
            retry.isEnabled = false
            summary.text = "检查中"
            results.removeAllViews()
            Thread({
                val checks = HuiXinLocalChecks.run()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val passed = checks.count { it.ok }
                    summary.text = getString(R.string.huixin_check_count, passed, checks.size)
                    summary.setTextColor(if (passed == checks.size) CampusUi.PRIMARY else CampusUi.ERROR)
                    for (check in checks) {
                        val row = CampusUi.row(this).apply { minimumHeight = dp(37) }
                        row.addView(label(check.label, 14), LinearLayout.LayoutParams(0, -2, 1f))
                        val result = if (check.ok) label("通过", 13, CampusUi.PRIMARY) else label("未通过", 13, CampusUi.ERROR)
                        result.gravity = Gravity.END
                        row.addView(result)
                        results.append(row)
                    }
                    retry.isEnabled = true
                }
            }, "offline-huixin-check").start()
        }
        retry.setOnClickListener { runChecks() }
        runChecks()
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        updateNotice()
    }

    private fun updateNotice() {
        val message = (application as HuiXinTestApplication).status() +
            " 进入应用后，部分登录与查询接口使用明文 HTTP。"
        notice.text = message
    }

    override fun onPause() {
        foreground = false
        super.onPause()
    }

    override fun onDestroy() {
        opened?.dismiss()
        opened = null
        super.onDestroy()
    }

    private fun sampleSheet(title: String, detail: String): CampusSheet {
        opened?.dismiss()
        return CampusSheet(this, title, detail, {}, {}).also { opened = it }
    }

    private fun sampleMenu() {
        val store = CommunityStore(applicationContext, "local-training", "huixin-test-only")
        val account = "fixture"
        val field = "example-pin"
        val saved = store.hasSecret(field, account)
        val page = sampleSheet("离线缴费演练", "仅使用独立样例账户，不连接校园服务。"
            + if (saved) "已记住样例密码，可直接核对金额。" else "首次演练将预填样例密码。")
        fun item(label: String, service: CommunityBudget.Service, id: String) {
            val target = CampusRecharge.Target(service, id)
            page.row("receipt", label, service.destination(id), false, false) {
                val sheet = sampleSheet("", "")
                CampusCheckout(sheet, { foreground }, HuiXinLocalChecks.SAMPLE_PIN).start(
                    label, account, target, hasPassword = { store.hasSecret(field, account) },
                    save = { value ->
                        check(value == HuiXinLocalChecks.SAMPLE_PIN)
                        store.saveSecret(field, value, account)
                    },
                    prepare = { permit -> HuiXinLocalChecks.preview(permit, store.secret(field, account)) },
                    refresh = {}, pending = { false }, review = {})
            }
        }
        item("常规电费", CommunityBudget.Service.ELECTRIC, "300123111")
        item("空调电费", CommunityBudget.Service.ELECTRIC, "300123112")
        item("校园网", CommunityBudget.Service.NETWORK, "current")
        item("洗浴", CommunityBudget.Service.WATER, "13000000000")
        if (saved) page.action("清除样例密码", false, false) {
            runCatching { store.deleteSecret(field) }.onSuccess { sampleMenu() }.onFailure {
                android.widget.Toast.makeText(this, "未能清除样例密码", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        page.action("关闭", true, false) { page.dismiss() }
        page.show()
    }
}
