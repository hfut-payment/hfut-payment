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

        val notice = label("当前未验证线上签名和扣款。进入应用后，登录与查询会访问校园服务，部分接口使用明文 HTTP。缴费仍需在慧新易校确认。", 13, CampusUi.MUTED)
        content.append(notice, 16)
        content.append(CampusUi.button(this, "进入应用测试", true, false) {
            startActivity(Intent(this, MainActivity::class.java))
        }, 16)
        val retry = CampusUi.button(this, "重新自检", false, false) {}
        content.append(retry, 10)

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
}
