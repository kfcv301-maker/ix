# 自助注册与易支付

自助注册和付款默认关闭。现有部署可以合并额外的 Compose 配置 `docker-compose.commerce.yml`，沿用原项目名、数据库、镜像和安装地址。直接运行后端时，向后端进程传入相同的环境变量即可。

## 邮箱验证

在服务器保管的 `.env` 或密钥系统中设置 `PANEL_REGISTRATION_ENABLED=true`。配置 `PANEL_SMTP_HOST`、`PANEL_SMTP_PORT`、`PANEL_SMTP_SECURITY`、`PANEL_SMTP_USERNAME`、`PANEL_SMTP_PASSWORD` 和 `PANEL_SMTP_FROM`。常见组合是 587 端口搭配 `starttls`，或 465 端口搭配 `tls`，以邮件服务商文档为准。用独立的随机值填入 `PANEL_REGISTRATION_CODE_KEY`，至少 32 字节。

用户验证邮箱后用用户名登录。新账号从已购或管理员分配的隧道创建转发，可填写公网 IPv4 或 IPv6 和端口。邮箱验证码 10 分钟内有效。

## 易支付

管理员进入「商城与订单 → 支付设置」即可配置和编辑当前收款通道。两种接口均填写易支付网关 HTTPS 地址、商户号和面板公开 HTTPS 地址。

- 易支付 V1 使用商户密钥（KEY），网关可以填基址或完整的 submit.php 地址。可指定支付宝、微信支付、QQ 钱包，也可留空交给收银台选择。
- 易支付 V2 使用商户私钥（PKCS#8）和平台公钥（X.509），支持 PEM 和 Base64。网关可以填基址或完整的 /api/pay/submit 地址。
- 面板自动生成网关通知地址 /api/v1/shop/epay/notify 和回跳地址 /shop。可先保存配置，再勾选「开放下单」。编辑时留空密钥会沿用当前版本已保存的值。
- 在「商城与订单 → 套餐管理」选择带有效默认入口域名的共享隧道，设置价格、有效天数、流量和转发数量。已有订单在「订单管理」查看。
- 付款通知通过商户号、订单号、金额、签名和支付状态核对后，系统发放该套餐的隧道权限。暂停收款或变更网关后，已创建的订单仍按下单时的验签配置处理。账号不可用、已有隧道授权或逾期的付款会进入人工核对。

也可从服务器环境变量初始化配置。V2 使用 EPAY_MERCHANT_PRIVATE_KEY 和 EPAY_PLATFORM_PUBLIC_KEY。V1 使用 EPAY_PROTOCOL=V1 和 EPAY_MERCHANT_KEY。共用 EPAY_ENABLED、EPAY_GATEWAY_URL、EPAY_PUBLIC_ORIGIN、EPAY_PID 和可选的 EPAY_PAYMENT_TYPE。面板保存后优先使用保存的配置。

备份恢复时请保留数据库与原 JWT_SECRET，支付密钥存储使用它派生的独立加密密钥。外层 HTTPS 反向代理应关闭付款回调及 /shop 查询字符串的访问日志。
