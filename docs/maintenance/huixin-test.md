# 应用内直付测试

`2.0.30-beta.7` 仅在 `test/huixin-2.0.30` 更新。**当前测试版未开通真实缴费。** 填写密钥或授权编号不能单独开通支付。不要把长期支付密钥写进 APK、构建变量或仓库。Android 官方说明了[随包分发密钥的风险](https://developer.android.com/privacy-and-security/risks/hardcoded-cryptographic-secrets)。

## 预扣和账单核对

[宣城校区校园卡服务说明](https://xc.hfut.edu.cn/2027/list.htm)指出，预扣服务可能在下次贴卡时才扣除卡上金额。参考项目的[缴费响应示例](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c77856b4ca768348a4cb2a8522e18d2190c62f37/docs/HfutApi.md#L1178-L1185)只列出了消息字段，未列出完整的状态码和消息集合。以下是客户端的保守显示规则，尚未经校方实单验证。

| 确认提交后的结果 | 应用提示 | 后续处理 |
| --- | --- | --- |
| 收到明确的预扣消息，例如「已预扣」「预扣成功」，无冲突信息 | 已受理 | 保留订单，核对后续扣款和项目到账 |
| 超时、仅有笼统的成功文字、订单或金额冲突、返回值无法识别 | 结果待核对 | 保留订单，提示核对账单 |
| 已取得独立的最终支付凭证，订单、账户、项目、收款目标和金额全部匹配 | 充值成功 | 刷新余额 |

「核对账单」打开对应订单的校园卡流水。重新启动后可从「设置 → 充值设置 → 待核对订单」继续。前两种状态均阻止同一账户再次提交。只有人工核对后才解除限制，金额仍计入原有的 24 小时额度。旧版本的未决记录继续按「结果待核对」处理。

普通账单页也会标注本页有唯一订单号、金额有效且交易类型明确为预扣的流水。若同页有多条同号记录或明细提示退款、撤销等情况，需人工核实。查看账单不会改变订单状态。

从 beta.6 起已移除旧的自建票据协议。旧的 `approval` 模式和 `HUIXIN_APPROVAL_PROFILE` 会导致构建停止，避免装错测试包。

## 无 SDK 核对三步缴费流程

[表单与响应处理](../../app/src/huixinTest/kotlin/dev/codex/hfutcampus/HuiXinDirectForms.kt)供离线样例和已有直付组件共同使用。按聚在工大的[缴费调用](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c77856b4ca768348a4cb2a8522e18d2190c62f37/app/src/main/java/com/hfut/schedule/logic/network/repo/HuiXinRepository.kt#L132-L219)核对订单、支付键盘和付款确认。测试仅使用合成数据，不带其他应用的凭据。检查覆盖以下情况。

- 下单需明确成功并返回订单号。出现矛盾的订单号、缴费项目或错误状态时停止。
- 支付键盘仅接受一组有效映射。校验订单归属，检查有无缺失、重复数字及异常标识。
- 只有文字或受理消息时不显示到账。提交后结果不明确的订单保留待核对状态，不自动重试。
- 在「设置 → 充值设置 → 待核对订单 → 在账单中核对」逐页查看校园卡流水。只用现有分页请求，订单号不作为关键词上传。若当前页没有同号流水、金额不符、发生退款或有多笔同号记录，请继续核对学校记录和实际到账。此页不自动修改订单或解除重复付款保护。

**本机构建**可在不含任何缴费配置的环境执行以下命令。生成的测试包可在启动页离线演练。只有进入校园卡功能后才会使用原有校园服务。

```sh
python scripts/check_huixin_build.py
python scripts/build_huixin_test.py --checks-only
```

**GitHub 构建**可在 [huixin-test 环境](https://github.com/hfut-payment/hfut-payment/settings/environments)中将 `HUIXIN_TEST_MODE` 设为 `checks`，清空旧票据配置、组件地址、摘要、授权编号和网关地址。在 [Android release](https://github.com/hfut-payment/hfut-payment/actions/workflows/release.yml) 选择测试分支，不勾选 `signed_candidate`，下载 `payfor-huixin-checks`。此任务不会读取支付密钥。构建直付组件失败时不会改发演练包。

参考项目的[默认校园服务地址](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c77856b4ca768348a4cb2a8522e18d2190c62f37/network-api/src/main/java/com/hfut/schedule/network/api/model/Constant.kt#L48)使用明文 HTTP。接入无 SDK 实付前，请向服务方确认适用于测试包的 HTTPS 服务地址、移动端签名材料的使用和分发范围、脱敏签名样例、确认与退款的判据。若提供的是允许公开的移动端参数，请与长期签名密钥区分。无需在工单或聊天中提供真实凭据。

## 使用已有组件打包

1. 先确认服务方交付了**适配本项目接口的支付组件**，并为测试包 `dev.codex.hfutcampus.huixintest` 及其签名证书开通了直付和订单查询。若只拿到授权函、密钥或普通厂商 SDK，仍需完成组件适配。下文的 `payfor-huixin-api.jar` 只包含接口，不能作为支付组件上传。
2. 在 [GitHub 环境设置](https://github.com/hfut-payment/hfut-payment/settings/environments) 的 `huixin-test` 下配置组件地址、校验值。若组件要求选择授权，填入 `HUIXIN_DIRECT_AUTH_ID`。它会随 APK 公开，只能填服务方允许公开的授权编号。不要填支付密钥、私钥、访问令牌、密码或任何保密材料。
3. 在 [Android release](https://github.com/hfut-payment/hfut-payment/actions/workflows/release.yml) 选择测试分支手动运行，下载 `payfor-huixin-direct`。安装后先核对开通状态。组件确认授权、账户登录并逐笔确认后才能尝试扣款。

`HUIXIN_DIRECT_AUTH_ID` 是本项目定义的可选配置。服务方没有公开编号或组件可自行开通时请留空。配置此项后，组件必须实现 `HuiXinDirectSdk.WithAuthorizationId`，并在独立核验后返回完全相同的编号。编号有误、未开通或授权失效时不会改用其他授权或网关。

## 组件模式的客户端流程

对照聚在工大的[接口文档](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/docs/HfutApi.md)、[当前项目枚举](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/network-api/src/main/java/com/hfut/schedule/network/api/model/response/json/huixin/HuiXinFeeType.kt)、[支付调用](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/app/src/main/java/com/hfut/schedule/logic/network/repo/HuiXinRepository.kt#L132-L219)和[网络配置](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c61b315534e2bd762565e162e03827252390b95e/network-api/src/main/java/com/hfut/schedule/network/api/impl/HuiXinServiceCreator.kt)核对了三步支付操作。旧文档部分编号已过时。宣城电费、校园网和洗浴的当前项目编号依次为 414、417 和 445。付款前必须以服务端核准的收款项目和账户为准。

[客户端](../../app/src/huixinTest/kotlin/dev/codex/hfutcampus/HuiXinDirect.kt)负责金额、订单、键盘、用户确认和查单流程。支付请求由服务方授权的 Android 组件直接签名并发送。客户端不复制其他应用的身份或长期密钥，不通过普通插件加载支付代码。

## 组件实现接口

以下是本项目为适配支付服务定义的接口。普通厂商 SDK 需要接到这个接口后才能随包构建。原始支付密钥或任意一个 AAR 文件都不能直接启用。接入前需要确认服务方对测试包名、签名证书、测试账户和四个缴费项目的准入，以及 HTTPS 支付和查单方式。

运行 `./gradlew :app:huixinDirectApi`（Windows 使用 `.\gradlew.bat`），将生成的 `app/build/huixin-api/payfor-huixin-api.jar` 作为组件的 `compileOnly` 依赖。它只包含[接口定义](../../app/src/huixinTest/kotlin/dev/codex/hfutcampus/HuiXinDirectSdk.kt)。使用 Android 系统自带的 `org.json`。提供一个公开、可无参构造的实现类，在 JAR 的 `META-INF/services/dev.codex.hfutcampus.HuiXinDirectSdk` 写入唯一实现类全名。交付自包含 JAR 或 AAR。AAR 的实现及服务描述需放在主 `classes.jar` 中。

| 方法 | 组件职责 |
| --- | --- |
| `initialize` | 只初始化本机环境，不发起交易。 |
| `selectAuthorization` | 仅在配置公开编号时调用一次，位于 `initialize` 之后、首次 `enrollment` 之前。组件必须独立核实应用、签名证书及该编号的实时权限，不得仅把传入的值当作授权。 |
| `enrollment` | 无阻塞地检查本应用的支付权限。未开通、凭据过期或被撤销时返回空值。已开通时返回稳定的服务方标识、HTTPS 来源地址和包名 `dev.codex.hfutcampus.huixintest`。有授权编号时通过 `Enrollment` 的第四个参数 `authorizationId` 返回核准值。原三参数构造方法保留。 |
| `resolve` | 通过受保护的连接重新核验用户、项目、收款对象，返回学校核准的缴费数据。不可直接使用旧 HTTP 查询返回的收款信息。 |
| `pay` | 使用获准的 SDK 验证用户、签名并提交客户端给出的单步表单。固定服务方，禁止重定向、自动重试、记录请求凭据及支付验证数据。核实响应后返回布尔成功标记和相应数据。 |
| `inspect` | 按订单号取得受信订单信息，核对真实用户、收款目标、项目、金额（整数分）和最终状态。不能把请求值直接回填，不能仅凭返回文字、余额变化或 HTTP 状态码判断到账。 |

账户比对值采用 `CampusRuntime.feeKey` 的同一规则，基于通过认证的学号去除首尾空白后的 UTF-8 数据调用 `UUID.nameUUIDFromBytes`。这个值仅用于比对。电费目标为实际电表编号，校园网目标 `current` 指当前会话对应的账户，洗浴目标为本人选定的手机号。禁止仅凭客户端输入确定付款人。服务方还须按用户和订单做幂等控制，确保重复消息不能再次扣款。

## 构建组件模式直付包

**本机**使用 `HUIXIN_DIRECT_SDK` 指向经审核的组件文件，`HUIXIN_DIRECT_SDK_SHA256` 填入来自可信发布渠道的独立 SHA-256 摘要。在未设置旧网关变量的终端运行以下命令。

以下占位值必须替换。仅在组件需要公开编号时设置第三个变量。

```powershell
$env:HUIXIN_DIRECT_SDK = 'C:\path\to\provider.aar'
$env:HUIXIN_DIRECT_SDK_SHA256 = '<服务方提供并独立核对过的文件 SHA-256>'
$env:HUIXIN_DIRECT_AUTH_ID = '<服务方允许公开的授权编号>'
python scripts/check_huixin_build.py
python scripts/build_huixin_test.py --require-direct
```

若组件自行开通，请在当前 PowerShell 执行 `$env:HUIXIN_DIRECT_AUTH_ID = $null` 清除旧值。组件最大 64 MiB。缺少组件、校验值不符、服务声明缺失、服务实现与所选接口不兼容、混用网关参数或 APK 内发现旧授权都会中止打包。输出位于 `app/build/outputs/apk/huixinTest/app-huixinTest.apk`，同目录有 SHA-256 校验文件。失败后不要使用以前的 APK。

**GitHub Actions** 仅适用于获准公开分发且不含任何长期密钥的组件。进入 [Settings → Environments](https://github.com/hfut-payment/hfut-payment/settings/environments)，把 `huixin-test` 允许部署的分支限定为 `test/huixin-2.0.30`，审核提交及组件后在 Environment variables 配置以下项目。

| 名称 | 内容 |
| --- | --- |
| `HUIXIN_DIRECT_SDK_URL` | 公开 GitHub Release 中已审核的 JAR 或 AAR 下载地址，不带查询串和凭据 |
| `HUIXIN_DIRECT_SDK_SHA256` | 独立核实的 64 位十六进制文件摘要 |
| `HUIXIN_DIRECT_AUTH_ID` | 选填。服务方允许公开的授权编号，区分大小写。长度 1 至 96 个字符，首位为英文字母或数字，其余可用英文字母、数字及 `_`、`.`、`:`、`-` |
| `HUIXIN_TEST_MODE` | 选填。留空或填 `direct` 使用直付 |

进入 [Android release](https://github.com/hfut-payment/hfut-payment/actions/workflows/release.yml) 手动运行，选择 `test/huixin-2.0.30`，不要勾选 `signed_candidate`。产物 `payfor-huixin-direct` 保留一天。打包不会创建正式标签或 Release。测试包默认使用 Android 调试证书，关闭调试功能。在工作流的 `Verify test APK signature` 步骤查看 `Signer #1 certificate SHA-256 digest`。它与组件文件摘要不同。不同构建机的证书可能不同，若服务方绑定证书，须确认当前测试证书已获准。不能分发的组件只在获准的本机环境构建。

### 服务方绑定签名证书时

若需要跨构建机保持同一测试身份，先准备专用于 `dev.codex.hfutcampus.huixintest` 的 Android 测试证书，再把**测试证书的 SHA-256 指纹**交给服务方登记。请勿上传正式发布证书的私钥或支付密钥。下面三项仅用于 Android 测试包签名。

在同一个 `huixin-test` 环境中配置以下三项，或全部留空以使用默认测试证书。

| 存放位置 | 名称 | 内容 |
| --- | --- | --- |
| Environment variables | `HUIXIN_TEST_APK_CERT_SHA256` | 获准的 Android 测试证书指纹，64 位十六进制，不含冒号 |
| Environment secrets | `HUIXIN_TEST_APK_P12_B64` | 仅含一个测试签名身份和一张自签名证书的 PKCS#12 文件的 Base64 |
| Environment secrets | `HUIXIN_TEST_APK_PASSWORD` | 该测试密钥库和密钥共用的密码 |

这一步只对组件直付包生效。签名脚本在构建完成后运行。缺项、指纹不符、与正式版同证书、包名或版本不符、文件校验失败都会停止上传。重签后再次验签并刷新 APK 摘要。若本机构建需使用同一测试证书，可在受控环境准备同名变量，设置 `JAVA_HOME` 和 `ANDROID_HOME`，安装 Android Build Tools 35.0.0，在直付构建成功后运行 `python scripts/sign_huixin_test.py`。

## 联调与验收

1. 安装后先核对直付组件的开通状态和服务域名。未开通时不允许输入支付密码。启动页显示组件就绪也不能证明该账户已经扣款成功。
2. 使用服务方批准的测试账号进入费用详情，选定常规电费、空调电费、校园网或洗浴。首次保存六位密码只写入本机加密存储，仍须核对目标和金额，逐笔点击确认。换账户、换服务或换授权编号后旧密码不会复用。
3. 首次下单后和扣款前分别核实订单。结果不确定时核对学校账单和实际到账情况，不自动重提。验证换用户、变更金额、收款方变化、断网、重复点击、撤销授权和支付拒绝。
4. 旧版部分登录与查询接口仍使用 HTTP。联调须使用获准的隔离环境。未完成真实扣款与到账验证前，不合入主分支、不发正式包。

## 兼容 beta.2

手动指定 `HUIXIN_TEST_MODE=gateway` 才会在 Actions 选择此前的测试网关。该模式需要 `HUIXIN_PAYMENT_KEY` 和 `HUIXIN_PAYMENT_URL`。前者只签发 8 小时的网关测试授权。两个变量都不参与直付构建。使用网关模式前须清空组件地址、摘要和直付授权编号。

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
