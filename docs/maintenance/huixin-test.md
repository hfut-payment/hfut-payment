# 应用内缴费测试打包

适用于 `test/huixin-2.0.30` 的 `huixinTest` 变体。默认只提供离线自检和演练，未向学校申请或部署支付服务。配置后，手动确认可能真实扣款。请先使用服务方提供的测试账户和测试环境。

## 一次性配置

先由校方或获准的服务商提供支持下述协议的 HTTPS 地址及网关授权密钥。网关要能对校园卡用户进行认证，使用获准的支付 SDK 签名和验证最终扣款结果。仓库带有服务端校验和转接代码，不能代替服务方 SDK。

在 GitHub 的 [Settings → Environments](https://github.com/hfut-payment/hfut-payment/settings/environments) 创建 `huixin-test`。将允许的部署分支限定为 `test/huixin-2.0.30`，只允许运行已审阅的提交。在这个环境添加以下两项。

| 名称 | 在哪里设置 | 作用 |
| --- | --- | --- |
| `HUIXIN_PAYMENT_KEY` | Environment secrets | 与授权测试网关共享的高熵构建凭据，32 至 512 个可打印 ASCII 字符，不含空白。用于产生限时测试授权。 |
| `HUIXIN_PAYMENT_URL` | Environment variables | 服务方核准的 HTTPS POST 完整地址。使用小写域名和明确路径，路径只用字母、数字、下划线、连字符和斜杠。禁止查询参数、片段、端口和内嵌账号。 |

后续在同一服务上轮换网关密钥时，只需同时更新服务端配置和同名 Secret，再重新打包。支付机构的长期签名密钥由服务方保管。不要把支付密码、Android 发布证书、其他客户端的固定密钥或原始商户私钥填入这个变量。**如果申请到的材料只有机构签名密钥，还需要服务方的 SDK 或网关把下述操作接到实际支付系统。**

## GitHub 手动打包

1. 进入 [Actions → Android release](https://github.com/hfut-payment/hfut-payment/actions/workflows/release.yml)，选择 Run workflow。
2. 分支选 `test/huixin-2.0.30`，不要选中 `signed_candidate`。运行的任务为 `huixin-test`，不创建版本标签和 Release。
3. 从 Artifacts 下载 `payfor-huixin-test`。其中包含独立测试 APK 和对应 SHA-256。产物保留一天。公开仓库的构建产物可能被其他人下载，服务端应使用独立的测试账户准入名单。
4. 打开「payfor工大测试」核对网关域名和有效期。未配置、已过期和无效配置都不会提示用户输入支付密码。调试证书在不同构建机上可能不同，无法覆盖安装时请核对包名和证书，避免误删正式版。

只有手动从指定分支运行的测试打包步骤会接收这两个配置项。普通推送、PR、正式构建和手环构建不会读取它们。两项都不设置会生成关闭线上缴费的测试包，只填一项或格式无效会中止构建。GitHub 上的 Secret 不会被回显为打包输出。

## 本机验证

通过本机凭据管理工具给当前进程注入同名环境变量。不要把密钥写入 Gradle 属性、命令行参数、脚本、聊天记录或 Git 文件。普通 `assembleHuixinTest` 不会读取密钥，需要带授权时使用以下脚本。

```powershell
python scripts/check_huixin_build.py
python scripts/build_huixin_test.py --require-gateway
```

未配置网关时去掉 `--require-gateway`，需要离线使用缓存时加 `--offline`。生成的 APK 位于 `app/build/outputs/apk/huixinTest/app-huixinTest.apk`。签名为 Android 调试证书，包名为 `dev.codex.hfutcampus.huixintest`，关闭调试功能。打包脚本从传给 Gradle 的环境中移除密钥，检查最终 APK 内授权文件是否一致，并扫描原密钥和常见编码形式。打包失败时不要使用之前的输出文件。

启动页「离线试用缴费」只读写独立的样例密码。首次演练输入金额后，预填的虚构密码不可编辑。点击「保存并继续」仅保存样例，再次核对金额并确认才执行本机测试。可重启验证密码读取，可单独清除样例密码。

## 网关接线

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

## 上线前验收

使用校方许可的联调账户分别验证常规电费、空调电费、校园网及洗浴。检查收款对象、金额单位、支付拒绝、取消、重试拦截、断网、切换账户和实际到账。保存的密码由 Android Keystore 保护，只用于当前账户及服务地址。更换地址后需重新保存，退出登录清除本机保存的登录密码和支付密码。

部分校园登录和查询仍使用明文 HTTP。线上验证之前只用本机演练或批准的隔离环境。以校方账单为准，直连缴费验证前不向主分支或正式版发布。
