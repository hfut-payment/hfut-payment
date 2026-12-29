package dev.codex.hfutcampus

import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import dev.codex.hfutcampus.CommunityBudget.Approval
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** Amount → optional local PIN enrolment → explicit confirmation. Saving never submits. */
internal class CampusCheckout(
    private val page: CampusSheet,
    private val current: () -> Boolean,
    private val samplePin: String? = null
) {
    private val sample get() = samplePin != null
    private val activity = page.activity
    private val active = AtomicBoolean(true)
    private var pinField: EditText? = null
    private var payment: CampusRecharge.ManualPayment? = null
    private var step = 0
    private fun dp(n: Int) = CampusUi.dp(activity, n.toFloat())
    private fun title(text: String) = if (sample) "离线演练 · $text" else text
    private fun valid() = active.get() && current()

    private fun showRecipient() {
        if (!sample) CampusRecharge.serviceHost(activity)?.let { host ->
            page.paragraph("测试缴费服务 $host 将处理校园卡会话、缴费对象和支付验证信息。请确认这是获准的服务。", CampusUi.MUTED)
        }
    }

    init {
        page.dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        page.onDismiss {
            active.set(false)
            pinField?.text?.clear()
            payment?.cancel()
        }
    }

    private fun next(heading: String, description: String, loading: Boolean = false): Int {
        pinField?.text?.clear()
        pinField = null
        page.replace(title(heading), description, loading)
        return ++step
    }

    private fun field(hintText: String, password: Boolean) = CampusUi.edit(activity).apply {
        hint = hintText
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_NUMBER or if (password) InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else InputType.TYPE_NUMBER_FLAG_DECIMAL
        imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        isSaveEnabled = false
        setPadding(dp(16), dp(12), dp(16), dp(12))
        minHeight = dp(54)
        setTextSize(if (password) 19f else 24f)
    }

    private fun hideKeyboard(field: EditText) {
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(field.windowToken, 0)
    }

    private fun stop(message: String) {
        next("未提交充值", message)
        page.setWarning(true)
        page.action("关闭", true, false) { page.dismiss() }
    }

    fun password(save: (String) -> Unit, checkout: Boolean, onSaved: () -> Unit) {
        if (!sample && !CampusRecharge.inAppPaymentsAvailable(activity))
            return stop("缴费授权当前不可用，请检查测试包的服务配置和有效期。")
        val index = next(if (sample) "记住样例密码" else "保存支付密码",
            when {
                sample -> "以下是预填的虚构密码，无需输入。仅保存到本机演练区，不能用于实际缴费。"
                checkout -> "只为当前账户加密保存在这台手机。保存后还需核对金额并确认扣款。退出登录时清除。"
                else -> "只为当前账户加密保存在这台手机。更换后需重新启用自动充值规则。退出登录时清除。"
            })
        showRecipient()
        val input = field("六位支付密码", true).apply {
            filters = arrayOf(InputFilter.LengthFilter(6))
            if (sample) {
                setText(samplePin)
                isFocusable = false
                isLongClickable = false
                keyListener = null
                transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
            }
        }
        pinField = input
        page.field(input)
        page.action("取消", false, false) { page.dismiss() }
        page.action(if (checkout) "保存并继续" else "保存", true, false) {
            if (index != step) return@action
            if (!valid()) return@action stop("账户或缴费设置已变化，请重新打开。")
            val value = input.text.toString()
            if (!value.matches(Regex("[0-9]{6}"))) {
                input.error = "请输入六位数字"
                return@action
            }
            hideKeyboard(input)
            val saving = next("正在保存", "正在使用本机密钥加密。", true)
            Thread({
                val saved = runCatching { check(valid()); save(value) }.isSuccess
                activity.runOnUiThread {
                    if (saving != step || !page.isShowing || activity.isDestroyed) return@runOnUiThread
                    if (saved && valid()) onSaved()
                    else stop("未能完成密码设置，请检查当前账户和本机安全设置。")
                }
            }, "campus-pin-save").start()
        }
    }

    fun start(
        name: String, account: String, target: CampusRecharge.Target,
        hasPassword: () -> Boolean, save: (String) -> Unit,
        prepare: (Approval) -> CampusRecharge.ManualPayment,
        refresh: () -> Unit, pending: () -> Boolean, review: (String?) -> Unit
    ) {
        fun amount(value: String) {
            payment?.cancel()
            payment = null
            val index = next("$name · 充值", target.service.destination(target.id))
            if (sample) page.paragraph("只在本机验证操作，不发起真实扣款。", CampusUi.MUTED)
            else if (target.service == CommunityBudget.Service.ELECTRIC && !CampusRecharge.electricWindow())
                page.paragraph("现在可以提交电费充值，可能要等到早上 6 点后到账。", CampusUi.MUTED)
            val input = field("输入充值金额", false).apply {
                background = null
                setPadding(dp(10), 0, 0, 0)
                CampusUi.medium(this)
                setText(value)
                setSelection(length())
            }
            page.field(CampusUi.row(activity).apply {
                background = CampusUi.shape(activity, CampusUi.BG, 14f)
                setPadding(dp(16), dp(4), dp(16), dp(4))
                addView(CampusUi.text(activity, "¥", 22, CampusUi.MUTED).also(CampusUi::medium))
                addView(input, LinearLayout.LayoutParams(0, -2, 1f))
            })
            fun confirm(approval: Approval) {
                if (!valid()) return stop("账户已变化，请重新打开缴费。")
                val attempt = try {
                    prepare(approval)
                } catch (_: Exception) {
                    return stop("缴费服务、账户或密码设置已变化，请重新核对。")
                }
                payment = attempt
                val confirmation = next("确认充值", approval.destination)
                page.status("receipt", "¥${approval.amount}", if (sample) "本机样例 · 不扣款" else "从校园卡余额扣除", true)
                showRecipient()
                page.paragraph(if (sample) "这次确认仅使用演练区的样例密码。" else
                    "将使用已保存的支付密码。结果未确认时，请核对学校账单，避免重复支付。", CampusUi.MUTED)
                page.action("修改金额", false, false) { if (step == confirmation) amount(approval.amount) }
                page.action(if (sample) "确认演练" else "确认充值", true, false) {
                    if (confirmation != step) return@action
                    if (!valid()) return@action stop("账户或缴费设置已变化，请重新核对。")
                    next("正在处理", if (sample) "正在核对本机样例。" else "正在等待学校返回结果。", true)
                    Thread({
                        val receipt = try {
                            attempt.confirm(::valid)
                        } catch (limit: CommunityBudget.LimitReached) {
                            CampusRecharge.Receipt(limit.message.orEmpty())
                        } catch (_: HuiXinPaymentChannel.AccessDenied) {
                            CampusRecharge.Receipt("缴费服务未接受本次授权。请检查有效期或重新登录。")
                        } catch (failure: HuiXinPaymentChannel.AccountMismatch) {
                            CampusRecharge.Receipt(failure.message.orEmpty())
                        } catch (_: Exception) {
                            if (runCatching(pending).getOrDefault(true))
                                CampusRecharge.Receipt(CampusRecharge.PENDING, CampusRecharge.Confirmation.UNKNOWN)
                            else CampusRecharge.Receipt("未能完成充值，请核对账户、余额和支付密码。")
                        }
                        activity.runOnUiThread {
                            if (activity.isDestroyed || !page.isShowing) return@runOnUiThread
                            if (!valid()) { page.dismiss(); return@runOnUiThread }
                            if (receipt.paid) refresh()
                            next(when {
                                sample && receipt.unknown -> "结果待核对"
                                sample -> "流程未完成"
                                receipt.paid -> "充值成功"
                                receipt.accepted -> "已受理"
                                receipt.unknown -> "结果待核对"
                                else -> "充值未完成"
                            }, when {
                                sample && receipt.unknown -> "${approval.destination} · ¥${approval.amount}。样例只收到受理消息。实际缴费遇到这种情况，请先核对账单，避免重复付款。本次没有联网、保存订单或扣款。"
                                sample -> "请重新进行离线演练。没有创建真实订单或扣款。"
                                receipt.paid -> "学校已确认这笔充值。余额可能需要一会儿才会更新。"
                                receipt.needsReview -> "${approval.destination} · ¥${approval.amount}\n${receipt.status}"
                                else -> receipt.status
                            })
                            page.setWarning(if (sample) !receipt.unknown else !receipt.paid)
                            if (!sample) receipt.orderId?.let { page.paragraph("订单号 $it", CampusUi.MUTED) }
                            if (!sample && receipt.needsReview) page.action("核对账单", false, false) {
                                val canReview = valid()
                                page.dismiss()
                                if (canReview) review(receipt.orderId)
                            }
                            page.action("完成", true, false) { page.dismiss() }
                        }
                    }, "campus-recharge").start()
                }
            }
            fun proceed() {
                if (index != step) return
                val approval = try {
                    CommunityBudget.approval(account, JSONObject().put("amount", input.text.toString().trim()), target.json())
                } catch (invalid: IllegalArgumentException) {
                    input.error = invalid.message
                    return
                }
                hideKeyboard(input)
                if (!valid()) return stop("账户或缴费设置已变化，请重新核对。")
                if (hasPassword()) confirm(approval) else password(save, true) { confirm(approval) }
            }
            input.setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_DONE ||
                    event?.let { it.keyCode == KeyEvent.KEYCODE_ENTER && it.action == KeyEvent.ACTION_UP } == true) {
                    proceed()
                    true
                } else false
            }
            page.action("继续", true, false) { proceed() }
        }
        amount("")
        page.show()
    }
}
