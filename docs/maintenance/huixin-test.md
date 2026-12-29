# 原生手机直付测试

`2.0.30-beta.8` 使用手机直接调用慧新易校现有缴费接口，覆盖宣城常规电费、空调电费、校园网和洗浴。支付签名按聚在工大 `c77856b4ca768348a4cb2a8522e18d2190c62f37` 的公开实现适配，使用本应用获得授权的密钥。接入编号按已确认的授权使用 `APP_ID=56321`。

## 填写一个支付密钥并构建

在 GitHub 仓库的 **Settings → Environments → huixin-test → Environment secrets** 中填写 `HUIXIN_PAYMENT_KEY`，值为校方签发的完整密钥字符串。请直接保存为 Secret。代码与工作流只引用变量名称。

随后在 **Actions → Android release → Run workflow** 中选择 `test/huixin-2.0.30`，保持 `signed_candidate` 未勾选。完成后下载 `payfor-huixin-direct` 里的 APK 和 SHA-256 文件。此工作流只需这个支付变量，旧的模式、组件下载地址、摘要、授权编号和网关地址均不参与本版构建。

支付密钥缺失或格式有误时，工作流会明确失败。密钥写入测试 APK，所以应仅把该安装包交给获准使用者。构建采用现有测试证书设置。已配置的独立测试证书会继续使用，未配置时使用 Android 测试证书。

本机构建可把同名环境变量设置在当前终端，然后执行以下命令。

```powershell
python scripts/build_huixin_test.py --offline
```

不要把真实密钥写进脚本、终端历史、提交记录或聊天。使用本机缓存构建时需要已经安装的 JDK、Android SDK 和 Gradle 依赖，联网构建可去掉 `--offline`。

## 手机使用

安装后直接进入校园卡页面，登录自己的账户，在费用查询设置中选择宣城校区、宿舍和洗浴手机号。点击需要缴费项目的加号，输入金额，保存支付密码，核对账户和金额后确认缴费。支付密码沿用应用原有的本机加密存储。

首次确认缴费会把该安装绑定到当前手机标识和校园卡账户，退出登录和覆盖升级会保留绑定。此为本机使用限制，清除应用数据或重新安装会重置绑定，校方的访问权限仍由校方校验。

## 签名与扣款流程

客户端按原接口完成下单、获取订单随机键盘、映射六位支付密码、提交确认。表单参数按原规范排序，使用时间戳、随机值、公开应用编号和自己的密钥计算签名。每个步骤都会重新签名，金额使用精确的小数字符串。

原接口地址通过现有校园卡配置固定。请求使用校方要求的 HTTP，并沿用 `synjones-auth` 会话。每次确认仅提交一次，拒绝跟随重定向。支付表单、密码、密钥及响应内容不写入日志。

| 返回情况 | 页面表现 |
| --- | --- |
| 明确预扣成功 | 已受理，保留订单供核对 |
| 请求超时、返回含糊、只有笼统成功消息或字段冲突 | 结果待核对，保留订单 |
| 尚有待核对订单 | 阻止同一账户再次缴费 |

从结果页点击「核对账单」可查看对应订单。请确认校园卡扣款和缴费项目余额后再解除待核对状态。自动充值在此测试通道中关闭。

## 验证范围

已使用虚构密钥核对签名排序、中文和特殊字符、四个项目的完整调用、重复提交、账户与会话变化、超时和异常回执。已验证 APK 构建、配置缺失处理和测试包身份。真实校方密钥的有效性及实单扣款需在获准的手机和账户上完成验收。

参考源码为 [HuiXinPayInterceptor](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c77856b4ca768348a4cb2a8522e18d2190c62f37/network-api/src/main/java/com/hfut/schedule/network/api/util/HuiXinPayInterceptor.kt) 和 [HuiXinRepository](https://github.com/Chiu-xaH/HFUT-Schedule/blob/c77856b4ca768348a4cb2a8522e18d2190c62f37/app/src/main/java/com/hfut/schedule/logic/network/repo/HuiXinRepository.kt)。实现仅使用自有授权密钥。
