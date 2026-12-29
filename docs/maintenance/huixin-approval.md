# 手机直付与单笔授权服务

适用于 payfor 工大 `2.0.30-beta.5` 测试分支，包名为 `dev.codex.hfutcampus.huixintest`。

**当前仅完成本项目双方协议的本地联调。** `payfor.approval.test.v1` 是本项目为无 SDK 直付设计的测试协议。未证实慧新易校或合肥工业大学已经提供兼容接口，未在校方环境扣款。仅获得其他协议的支付密钥不能开通此版本。

## 接入条件

- 校方或支付服务方需要确认是否支持这套单笔授权方式，提供校园测试接口、授权编号、测试账户及最终对账方法。若只支持其他协议，需要先按对方规范适配。请勿直接向旧系统发送下方报文。
- 校方负责识别本人会话、独立核准付款人和收款目标、核验支付密码、限制授权范围、幂等扣款并查单。校园测试端须为经审批的 HTTPS 服务。本版只接受 `hfut.edu.cn` 的子域名，另保留 `.example.invalid` 供本机隔离测试。
- 应用运营方部署签名服务。它不接收校园卡会话、支付密码、映射后的密码、收款目标或客户表单，也不代发扣款请求。签名服务与校园服务使用不同主机。只有手机向校方提交交易。
- 此模式只支持用户逐笔确认。现有部分旧登录和余额预查仍使用 HTTP。进入校方受控联调环境前，请先核实这部分连接及会话是否可安全使用。不得用真实个人账户替代测试账户。

## 配置与打包

新模式只有一个私密变量，保存在你方签名服务。校方需通过受控渠道为本协议配置同一份独立测试密钥。手机和 GitHub Actions 都不持有这份密钥。

| 名称 | 存放位置 | 填写内容 |
| --- | --- | --- |
| `HUIXIN_APPROVAL_KEY` | 签名服务的运行时密钥管理系统 | 双方为本协议专门配置的 32 个随机字节，经不带填充的 Base64URL 编码，共 43 个字符 |
| `HUIXIN_APPROVAL_PROFILE` | 签名服务环境及 GitHub 的 `huixin-test` 环境变量 | 同一份公开 JSON，包含校方 HTTPS 地址、你方 HTTPS 地址和可公开登记号 |
| `HUIXIN_APPROVAL_DB` | 仅签名服务，选填 | 持久化 SQLite 文件的绝对路径。默认文件为进程工作目录的 `huixin-orders.sqlite3` |

下面是不可联网的配置示例。请将三个值换成经双方核准的真实测试资料。示例域名在 Actions 里会被拒绝。

```json
{"campus":"https://campus.example.invalid/test/v1","signer":"https://approver.example.invalid/approve","registration":"test-approval"}
```

1. 两个地址都使用带路径的 HTTPS URL，主机名小写，不带用户凭据、端口、查询或片段。路径每段仅使用英文字母、数字、短横线、下划线。登记号使用 1 到 96 个字符，首位为英文字母或数字，其余可用字母、数字、点、冒号、短横线、下划线。登记号不得填密钥。配置会进入 APK，请按公开信息处理。
2. 在 [Settings → Environments](https://github.com/hfut-payment/hfut-payment/settings/environments) 中只允许 `test/huixin-2.0.30` 使用 `huixin-test`。新增一个 Environment variable `HUIXIN_APPROVAL_PROFILE`，清空旧的 `HUIXIN_DIRECT_SDK_URL`、`HUIXIN_DIRECT_SDK_SHA256` 和 `HUIXIN_DIRECT_AUTH_ID`。模式留空或设为 `approval`。不要将服务端密钥放进仓库、Actions、Android 资源或构建机器。
3. 打开 [Android release](https://github.com/hfut-payment/hfut-payment/actions/workflows/release.yml)，手动选择测试分支且不勾选 `signed_candidate`。下载产物 `payfor-huixin-direct`。若校方绑定 Android 签名证书，可按[固定测试证书说明](huixin-test.md#服务方绑定签名证书时)配置专用测试签名。
4. 在测试包启动页核对双方域名，点击“核验直付授权”。这个操作不登录、不交费，只检查双方是否能核验同一张测试票据。核验通过后才允许设置支付密码。切换登记号或任一服务地址后，需重新核验并重新设置密码。

本机在隔离的打包进程中只设置公开配置，运行 `python scripts/build_huixin_test.py --require-approval`。多种支付模式混用、配置缺失、检测到服务端密钥或 APK 中残留旧支付配置均会报错。不要分发失败后遗留的旧包。

## 运行签名服务

[服务入口](../../scripts/huixin_approval.py)使用 Python 标准库和 SQLite。保留 `scripts/huixin_grant.py` 作为公开包名和 HTTPS 地址校验依赖。不需要 Android SDK、旧网关密钥或校园卡账户。

1. 使用独立的服务账户和持久化本地目录。由密钥管理系统在启动进程时提供 `HUIXIN_APPROVAL_KEY`。为本项目的测试协议配置专用密钥，禁止复用 Android 发布密钥或其他应用的凭据。
2. 使用现有的 WSGI 服务器加载 `scripts.huixin_approval:create_app()`，只对外提供公开配置中的签名路径。连接必须使用受信的 HTTPS。若使用反向代理，应用只接受可信代理的本地连接，由代理覆盖协议信息并使 WSGI 的 `wsgi.url_scheme` 等于 `https`。不要根据任意客户端转发头信任明文请求。
3. 所有工作进程须使用同一份持久化数据库。不同主机不得分别保存去重记录。签名服务只保存随机值、订单引用摘要和过期时间。同一订单在 24 小时内不重复授权。校方仍需完整实现订单幂等、登录会话绑定、过期检查和重复扣款保护。
4. 仅接受不带查询参数的 HTTPS POST，限制请求体至 1024 字节，并配置请求限速、超时和日志脱敏。不得记录请求体、响应体、用户凭据、票据或密钥。数据库不可用时停止签发，禁止绕过。
5. 运行 `python scripts/check_huixin_approval.py` 验证票据、重放保护、传输隔离和打包配置。测试只使用临时密钥和本地文件，不对外请求。

## 校方联调协议草案

以下操作和字段是本项目的测试约定，不能直接套用到现有校园支付接口。只有双方确认支持时方可启用。

[Android 客户端](../../app/src/huixinTest/kotlin/dev/codex/hfutcampus/HuiXinDirectApproval.kt)向 `campus` 的固定地址 POST JSON。协议 `protocol` 固定为 `payfor.approval.test.v1`，`app` 为本测试包名。每个请求还包含 `registration`、`audience`、随机 UUID `requestId`、`operation` 和对象 `data`。回包要求 HTTPS 200、JSON、布尔值 `success=true`，并核对 `operation`、`audience`、`requestId` 和对象 `data`。拒绝重定向，客户端不自动重提扣款。

前两个操作不携带任何用户凭据。之后只对校方主机发送 `X-Campus-Session`。下表的“订单明细”指校方独立查询确认的 `account`、`service`、`item`、`target`、整数分 `cents`、`orderid` 和 `state`。不可仅回显客户端提供的字段。

| 操作 | 手机向校方提交 | 校方返回 |
| --- | --- | --- |
| `connect` | 空对象 | 专用于连通性核验的 `ticket` |
| `activate` | 上一步的 `connectionId`（即原请求 ID）、`ticket` 和签名服务返回的 `proof` | `enabled=true`、当前 `registration` 和 UTC 秒 `validUntil`。手机最多缓存 15 分钟 |
| `order` | 经用户确认的账户、服务、项目、目标和金额 | 待付款订单明细，状态为 `AWAITING_PAYMENT` |
| `keyboard` | `orderid` | 同一待付款订单明细及单次 `passwordMap`。仅能有一个键盘 ID，对应 0–9 各出现一次的字符串 |
| `challenge` | `orderid`、`keyboardId` | 同一待付款订单明细、`keyboardId` 和绑定本次操作的 `ticket` |
| `submit` | `orderid`、`keyboardId`、本机处理的 `mappedPassword`、`ticket` 和 `proof` | `accepted=true` 和原 `orderid`，仅表示已受理 |
| `inspect` | `orderid` | 校方查账后的订单明细。仅 `paid=true`、`state=SETTLED` 且全部字段吻合时显示成功 |

校方在授权和扣款前都必须确认账户归属、收款目标、项目、金额、当前会话与用户授权，校验票据及单笔签名并原子消费订单。客户端不会把旧余额查询的原始结果作为收款依据。提交结果不确定时保留待核对订单，请核对校方账单和实际到账情况。

### 单笔票据与签名

签名服务仅接受只含 `ticket` 的 JSON 对象。拒绝附带用户认证头、Cookie、任意待签名文本、会话和表单。成功响应仅有 `ok=true`、`nonce` 和 `proof`。只有校方可核销，手机不能凭该回包判定到账。

本协议的 `hash(...)` 对以单个 LF 分隔的 ASCII 字段计算 SHA-256，结果为小写十六进制。不在末尾追加换行。时间、分和其他整数使用十进制。票据各字段之间用一个英文句点连接，顺序为 `v1.kind.audience.iat.exp.nonce.reference.binding.tag`。

- `kind` 分为 `connect` 与 `order`，授权用途隔离。校方按固定协议、应用包名、公开登记号、校方地址、签名服务地址计算 `audience = hash(protocol, app, registration, campus, signer)`。
- `iat`、`exp` 为十位 UTC 秒，有效期最多 90 秒。每张票据的 `nonce` 是独立随机的 16 字节，使用小写十六进制。与订单对应的 `reference = hash(kind, audience, orderid)`，连通核验用 `connectionId` 替代订单号。
- 连通核验绑定 `hash("connect", audience, connectionId, nonce)`。订单绑定 `hash("order", audience, nonce, orderid, account, service, item, target, cents, keyboardId)`。客户端会依据已确认的本次订单重新计算，不匹配时不会申请签名。
- 双方用协议专用测试密钥和标准库 HMAC-SHA256 对两种用途分别派生子密钥。校方票据和服务端回执使用不同的用途名称。精确字节约定见[签名服务](../../scripts/huixin_approval.py)和[离线互操作测试](../../scripts/check_huixin_approval.py)。对方如不使用本项目协议，需要以对方提供的正式接入说明和脱敏测试样例为准，不能替换成其他应用的签名。

## 发布前验收

用获准的测试账户逐一核对宣城常规电费、空调电费、校园网、洗浴。需要校方确认收款项目、账户映射和对账依据，验证重复提交、授权撤销、密码错误、提交后断网、到账延迟和进程重启。未通过真实扣款与到账核验前，不发布正式版。
