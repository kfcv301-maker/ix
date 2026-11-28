# 自助注册与易支付

自助注册和付款默认关闭。现有部署可以合并额外的 Compose 配置 `docker-compose.commerce.yml`，沿用原项目名、数据库、镜像和安装地址。直接运行后端时，向后端进程传入相同的环境变量即可。

## 邮箱验证

在服务器保管的 `.env` 或密钥系统中设置 `PANEL_REGISTRATION_ENABLED=true`。配置 `PANEL_SMTP_HOST`、`PANEL_SMTP_PORT`、`PANEL_SMTP_SECURITY`、`PANEL_SMTP_USERNAME`、`PANEL_SMTP_PASSWORD` 和 `PANEL_SMTP_FROM`。常见组合是 587 端口搭配 `starttls`，或 465 端口搭配 `tls`，以邮件服务商文档为准。用独立的随机值填入 `PANEL_REGISTRATION_CODE_KEY`，至少 32 字节。

用户验证邮箱后用用户名登录。新账号从已购或管理员分配的隧道创建转发，可填写公网 IPv4 或 IPv6 和端口。邮箱验证码 10 分钟内有效。

## 易支付

- 选择支持 V2 RSA 签名和 `/api/pay/submit` 的网关。将 `EPAY_GATEWAY_URL` 设为网关文档给出的 HTTPS 基址，例如网关域名或带 `/xpay/epayn` 的基址。将 `EPAY_PUBLIC_ORIGIN` 设为面板的公共 HTTPS 根地址。两者均不带参数。
- 填写 `EPAY_PID`、`EPAY_MERCHANT_PRIVATE_KEY` 和 `EPAY_PLATFORM_PUBLIC_KEY`。商户私钥使用 PKCS#8，平台公钥使用 X.509，可以传不换行的 Base64。可用 `EPAY_PAYMENT_TYPE` 固定为 `alipay` 或 `wxpay`，留空由收银台选择。
- 管理员在「商城与订单 → 套餐管理」选择带有效默认入口域名的共享隧道，设置价格、有效天数、流量和转发数量。可以先保存套餐，完成网关配置后再开放收款。已有订单在「订单管理」查看。
- 网关通知入口是 `/api/v1/shop/epay/notify`。面板仅在可信支付通知通过核对后发放隧道权限。已有授权、已停用或已删除账号等特殊订单会转为人工核对。首购可以自助完成，已有隧道授权的续期仍由管理员处理。回跳地址为 `/shop`，由登录后的买家读取订单结果。

外层 HTTPS 反向代理应避免记录付款回调和 `/shop` 的查询字符串，并在信任上游转发头前清理公网客户端自带的同名头。商户和 SMTP 密钥只放在后端环境中。
