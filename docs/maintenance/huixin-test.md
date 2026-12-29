# 应用内直付测试

`2.0.30-beta.3` 在 `test/huixin-2.0.30` 分支提供独立的 Android 直付路径。直付包不使用 beta.2 的网关授权、不打开外部应用、不带离线演练入口。自动充值关闭。**这里提供的是客户端和适配接口。仓库没有慧新易校为 payfor 工大开通的支付组件，真实扣款与到账仍待服务方联调。**

## 目前能验证什么

对照聚在工大的[接口文档](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/docs/HfutApi.md)、[当前项目枚举](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/network-api/src/main/java/com/hfut/schedule/network/api/model/response/json/huixin/HuiXinFeeType.kt)、[支付调用](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/app/src/main/java/com/hfut/schedule/logic/network/repo/HuiXinRepository.kt#L132-L219)和[网络配置](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/network-api/src/main/java/com/hfut/schedule/network/api/impl/HuiXinServiceCreator.kt)核对了三步支付操作。旧文档部分编号已过时。宣城电费、校园网和洗浴的当前项目编号依次为 414、417 和 445。付款前必须以服务端核准的收款项目和账户为准。

[客户端](../../app/src/huixinTest/kotlin/dev/codex/hfutcampus/HuiXinDirect.kt)负责金额、订单、键盘、用户确认和查单流程。支付请求由服务方授权的 Android 组件直接签名并发送。客户端不复制其他应用的身份或长期密钥，不通过普通插件加载支付代码。

## 服务方对接

以下是本项目为适配支付服务定义的接口。普通厂商 SDK 需要接到这个接口后才能随包构建。原始支付密钥或任意一个 AAR 文件都不能直接启用。接入前需要确认服务方对测试包名、签名证书、测试账户和四个缴费项目的准入，以及 HTTPS 支付和查单方式。

运行 `./gradlew :app:huixinDirectApi`（Windows 使用 `.\gradlew.bat`），将生成的 `app/build/huixin-api/payfor-huixin-api.jar` 作为组件的 `compileOnly` 依赖。它只包含[接口定义](../../app/src/huixinTest/kotlin/dev/codex/hfutcampus/HuiXinDirectSdk.kt)。使用 Android 系统自带的 `org.json`。提供一个公开、可无参构造的实现类，在 JAR 的 `META-INF/services/dev.codex.hfutcampus.HuiXinDirectSdk` 写入唯一实现类全名。交付自包含 JAR 或 AAR。AAR 的实现及服务描述需放在主 `classes.jar` 中。

| 方法 | 组件职责 |
| --- | --- |
| `initialize` | 只初始化本机环境，不发起交易。 |
| `enrollment` | 无阻塞地检查本应用的支付权限。未开通、凭据过期或被撤销时返回空值。已开通时返回稳定的服务方标识、HTTPS 来源地址和包名 `dev.codex.hfutcampus.huixintest`。 |
| `resolve` | 通过受保护的连接重新核验用户、项目、收款对象，返回学校核准的缴费数据。不可直接使用旧 HTTP 查询返回的收款信息。 |
| `pay` | 使用获准的 SDK 验证用户、签名并提交客户端给出的单步表单。固定服务方，禁止重定向、自动重试、记录请求凭据及支付验证数据。核实响应后返回布尔成功标记和相应数据。 |
| `inspect` | 按订单号取得受信订单信息，核对真实用户、收款目标、项目、金额（整数分）和最终状态。不能把请求值直接回填，不能仅凭返回文字、余额变化或 HTTP 状态码判断到账。 |

账户比对值采用 `CampusRuntime.feeKey` 的同一规则，基于通过认证的学号去除首尾空白后的 UTF-8 数据调用 `UUID.nameUUIDFromBytes`。这个值仅用于比对。电费目标为实际电表编号，校园网目标 `current` 指当前会话对应的账户，洗浴目标为本人选定的手机号。禁止仅凭客户端输入确定付款人。服务方还须按用户和订单做幂等控制，确保重复消息不能再次扣款。

## 构建直付包

**本机**使用 `HUIXIN_DIRECT_SDK` 指向经审核的组件文件，`HUIXIN_DIRECT_SDK_SHA256` 填入来自可信发布渠道的独立 SHA-256 摘要。在未设置旧网关变量的终端运行以下命令。

```powershell
python scripts/check_huixin_build.py
python scripts/build_huixin_test.py --require-direct
```

组件最大 64 MiB。缺少组件、校验值不符、服务声明缺失、混用网关参数或 APK 内发现旧授权都会中止打包。输出位于 `app/build/outputs/apk/huixinTest/app-huixinTest.apk`，同目录有 SHA-256 校验文件。失败后不要使用以前的 APK。

**GitHub Actions** 仅适用于获准公开分发且不含任何长期密钥的组件。进入 [Settings → Environments](https://github.com/hfut-payment/hfut-payment/settings/environments)，把 `huixin-test` 允许部署的分支限定为 `test/huixin-2.0.30`，审核提交及组件后在 Environment variables 配置以下项目。

| 名称 | 内容 |
| --- | --- |
| `HUIXIN_DIRECT_SDK_URL` | 公开 GitHub Release 中已审核的 JAR 或 AAR 下载地址，不带查询串和凭据 |
| `HUIXIN_DIRECT_SDK_SHA256` | 独立核实的 64 位十六进制文件摘要 |
| `HUIXIN_TEST_MODE` | 选填。留空或填 `direct` 使用直付 |

进入 [Android release](https://github.com/hfut-payment/hfut-payment/actions/workflows/release.yml) 手动运行，选择 `test/huixin-2.0.30`，不要勾选 `signed_candidate`。产物 `payfor-huixin-direct` 保留一天。打包不会创建正式标签或 Release。测试包使用 Android 调试证书，关闭调试功能。不同构建机的证书可能不同，若服务方绑定证书，须确认当前测试证书已获准。不能分发的组件只在获准的本机环境构建。

## 联调与验收

1. 安装后先核对直付组件的开通状态和服务域名。未开通时不允许输入支付密码。启动页显示组件就绪也不能证明该账户已经扣款成功。
2. 使用服务方批准的测试账号进入费用详情，选定常规电费、空调电费、校园网或洗浴。首次保存六位密码只写入本机加密存储，仍须核对目标和金额，逐笔点击确认。换账户或换服务后旧密码不会复用。
3. 首次下单后和扣款前分别核实订单。结果不确定时核对学校账单和实际到账情况，不自动重提。验证换用户、变更金额、收款方变化、断网、重复点击、撤销授权和支付拒绝。
4. 旧版部分登录与查询接口仍使用 HTTP。联调须使用获准的隔离环境。未完成真实扣款与到账验证前，不合入主分支、不发正式包。

## 兼容 beta.2

手动指定 `HUIXIN_TEST_MODE=gateway` 才会在 Actions 选择此前的测试网关。该模式需要 `HUIXIN_PAYMENT_KEY` 和 `HUIXIN_PAYMENT_URL`。前者只签发 8 小时的网关测试授权。两个变量都不参与直付构建。仅运行普通无配置的本机 `assembleHuixinTest` 或无参数构建脚本可测试离线样例。

### 旧版网关协议

本节描述 payfor工大 测试客户端与授权网关之间的协议。服务端可复用 [huixin_grant.py](../../scripts/huixin_grant.py) 和 [huixin_gateway.py](../../scripts/huixin_gateway.py)。客户端不会选择外部插件或用户输入的支付地址。

- 构建脚本对版本、包名、服务地址、用途、随机构建标识及起止时间签发 8 小时授权。APK 持有人可读取这张限时授权。它只用于识别测试构建，不证明用户身份，也不授予扣款权限。
- 网关只接受上述地址的 HTTPS POST，关闭重定向。请求使用 JSON，最大 24 KiB。请求头 `Authorization` 携带 Bearer 构建授权，`X-Campus-Session` 携带用户校园卡会话。网关必须独立验证用户会话及项目权限并限制访问频率。禁止记录这些请求头、支付验证数据和原始请求体。
- 请求体含 `operation`、唯一 UUID `requestId` 和对象 `data`。服务端把收到的两个请求头和原始 body 传给 `dispatch`，从服务端受信配置读取 key、url、versionCode 和 provider。服务端不得从请求体读取上述配置。
- `dispatch` 返回 HTTP 状态码和 JSON 对象。成功响应必须为 HTTP 200、`application/json`，包含相同的 `requestId` 和 `operation`、布尔 `success=true` 和对象 `data`。验证失败、网络中断、订单不符或缺少最终状态时，不返回成功回执。

服务方提供的 `provider` 实现以下三个方法，参数均为 `session`、`build_id`、`request_id`、`data`。授权网关使用自身受管凭据调用服务商接口。接入后无需更改 Android 端的地址或签名代码。

| 方法 | 请求数据 | 服务端必须核实并返回的数据 |
| --- | --- | --- |
| `order` | `account`、`service`、`item`、`target`、整数分 `cents` | 使用用户会话重新核对账户、项目和实际收款对象，返回已核准的五项数据和 `orderid` |
| `keyboard` | `orderid`、`item` | 同一用户和订单的 `orderid`、`item`、仅含一组键盘标识与数字排列的 `passwordMap` |
| `settle` | 五项核准数据、`orderid`、`keyboardId`、`mappedPassword` | 核实服务商最终回执后返回五项核准数据、`orderid`、`paid=true` 和 `state=SETTLED` |

`account` 是客户端账户关联标识，不能作为身份凭据。服务必须用会话确定实际付款账户，核准目标和金额，并按用户、订单和请求号防止重复执行。电费、校园网、洗浴分别对应 414、417、445。键盘映射值属于敏感支付验证信息，不能保留。仅受理、超时或无法确定结果时，保留待核对状态，不自动重新提交。测试网关不接受自动充值。
