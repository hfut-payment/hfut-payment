package dev.codex.hfutcampus

import android.app.Application
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ServiceLoader
import java.util.ServiceConfigurationError

/** Test build only. No runtime override via intent, plugin, settings, shared storage or URLs. */
internal class HuiXinTestApplication : Application(), HuiXinPaymentChannel.Provider {
    private var gateway: HuiXinGateway? = null
    private var operator: HuiXinDirectSdk? = null
    private var authorizationId: String? = null
    private var direct: HuiXinDirect? = null
    private var approval: HuiXinDirectApproval? = null
    @Volatile private var attempted = false
    private var invalid = false

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.HUIXIN_DIRECT) {
            // Static APK class path only. Never accept a plugin, URI or arbitrary class name.
            try {
                val files = checkNotNull(assets.list(""))
                check("huixin-test-grant.json" !in files)
                val config = "huixin-direct-authorization.json"
                check((config in files) == BuildConfig.HUIXIN_AUTH_ID_CONFIGURED)
                check((HuiXinDirectApproval.ASSET in files) == BuildConfig.HUIXIN_APPROVAL)
                if (BuildConfig.HUIXIN_APPROVAL) {
                    check(config !in files)
                    val text = assets.open(HuiXinDirectApproval.ASSET).bufferedReader(Charsets.US_ASCII)
                        .use { it.readText() }
                    approval = HuiXinDirectApproval.read(text, packageName)
                    return
                }
                val type = HuiXinDirectSdk::class.java
                val sdk = ServiceLoader.load(type, type.classLoader).single()
                sdk.initialize(this)
                if (BuildConfig.HUIXIN_AUTH_ID_CONFIGURED) {
                    val text = assets.open(config).bufferedReader(Charsets.US_ASCII).use { it.readText() }
                    authorizationId = HuiXinDirect.selectAuthorization(sdk, text)
                }
                operator = sdk
            } catch (_: ServiceConfigurationError) {
                invalid = true
            } catch (_: LinkageError) {
                invalid = true
            } catch (_: Exception) {
                invalid = true
            }
            return
        }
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

    @Synchronized
    private fun currentDirect(): HuiXinDirect? {
        val sdk = operator ?: return null
        // Enrollment may finish after initialization. Once bound, stay with that identity for
        // this process so an old confirmation never switches providers in the background.
        if (direct == null) direct = runCatching { HuiXinDirect.open(sdk, packageName, authorizationId) }.getOrNull()
        return direct?.takeIf { it.active() }
    }

    fun verifyApproval() {
        val client = approval ?: return
        attempted = true
        runCatching { client.connect() }
    }

    override val huiXinClient: HuiXinPaymentChannel.AuthorizedClient?
        get() = when {
            BuildConfig.HUIXIN_APPROVAL -> approval?.takeIf { it.active() }
            BuildConfig.HUIXIN_DIRECT -> currentDirect()
            else -> gateway?.takeIf { it.active() }
        }

    override val unavailableReason: String? get() = when {
        BuildConfig.HUIXIN_APPROVAL && (invalid || approval == null) -> "直付配置无效，未提交订单。"
        BuildConfig.HUIXIN_APPROVAL && huiXinClient == null -> if (attempted)
            "直付授权未通过或已过期，请在测试启动页重新核验。已有订单请先核对账单。"
            else "请先核验直付授权。核验不需要校园卡密码，也不会扣款。"
        BuildConfig.HUIXIN_APPROVAL -> null
        BuildConfig.HUIXIN_DIRECT && invalid -> "直付组件初始化失败，请核对授权组件和测试包版本。未提交任何订单。"
        BuildConfig.HUIXIN_DIRECT && authorizationId != null && huiXinClient == null ->
            "直付组件尚未确认当前授权。请核对授权编号、测试包名和签名证书。"
        BuildConfig.HUIXIN_DIRECT && huiXinClient == null -> "支付服务未开通或授权已失效。请核对服务方为本应用开通的权限，重新启动后再试。"
        BuildConfig.HUIXIN_DIRECT -> null
        invalid -> "缴费授权配置无效，请重新构建测试包。"
        gateway == null -> "未配置缴费服务，请安装带有效授权的测试包。可在启动页离线试用，不会扣款。"
        huiXinClient == null -> "测试授权已过期或设备时间不符，请检查时间或更新测试包。"
        else -> null
    }

    fun status(): String {
        approval?.let {
            val state = unavailableReason ?: "授权核验通过。请逐笔核对收款对象和金额，确认后可能真实扣款。"
            return "校方服务 ${it.serviceHost}\n授权服务 ${it.signerHost}\n$state"
        }
        unavailableReason?.let { return it }
        direct?.let { return "应用内直付 · ${it.serviceHost}。支付组件已就绪。确认缴费可能真实扣款，请核对账户和金额。" }
        val client = gateway ?: return "未配置缴费服务。"
        val until = Instant.ofEpochSecond(client.expiresAt).atOffset(ZoneOffset.ofHours(8))
            .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
        return "已配置测试服务 ${client.serviceHost}，有效至北京时间 $until。确认缴费可能真实扣款。"
    }
}
