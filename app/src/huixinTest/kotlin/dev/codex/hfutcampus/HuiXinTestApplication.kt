package dev.codex.hfutcampus

import android.app.Application

internal class HuiXinTestApplication : Application(), HuiXinPaymentChannel.Provider {
    override var huiXinClient: HuiXinPaymentChannel.AuthorizedClient? = null
        private set

    override fun onCreate() {
        super.onCreate()
        val key = BuildConfig.HUIXIN_PAYMENT_KEY
        if (key.isEmpty()) return
        val binding = HuiXinPersonalBinding(this)
        huiXinClient = HuiXinNative(key, {
            val runtime = CampusRuntime.get(this)
            if (runtime.isConfigured) runtime.feeProfileKey() else ""
        }, binding::requireAccount)
    }

    override val unavailableReason: String?
        get() = if (huiXinClient == null) "本测试包缺少缴费密钥。请配置 HUIXIN_PAYMENT_KEY 后重新打包。" else null
}
