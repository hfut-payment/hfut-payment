package dev.codex.hfutcampus

import android.app.Application
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Test build only. No runtime override via intent, plugin, settings, shared storage or URLs. */
internal class HuiXinTestApplication : Application(), HuiXinPaymentChannel.Provider {
    private var gateway: HuiXinGateway? = null
    private var invalid = false

    override fun onCreate() {
        super.onCreate()
        try {
            val path = "huixin-test-grant.json"
            if (assets.list("")?.contains(path) != true) return
            val text = assets.open(path).bufferedReader(Charsets.US_ASCII).use { it.readText() }
            val grant = HuiXinGrant.read(text, packageName, BuildConfig.VERSION_CODE)
            gateway = HuiXinGateway(grant)
        } catch (_: Exception) {
            invalid = true
        }
    }

    override val huiXinClient: HuiXinPaymentChannel.AuthorizedClient?
        get() = gateway?.takeIf { it.active() }

    override val unavailableReason: String? get() = when {
        invalid -> "缴费授权配置无效，请重新构建测试包。"
        gateway == null -> "未配置缴费服务，请安装带有效授权的测试包。可在启动页离线试用，不会扣款。"
        huiXinClient == null -> "测试授权已过期或设备时间不符，请检查时间或更新测试包。"
        else -> null
    }

    fun status(): String {
        unavailableReason?.let { return it }
        val client = gateway ?: return "未配置缴费服务。"
        val until = Instant.ofEpochSecond(client.expiresAt).atOffset(ZoneOffset.ofHours(8))
            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        return "已配置测试服务 ${client.serviceHost}，有效至北京时间 $until。确认缴费可能真实扣款。"
    }
}
