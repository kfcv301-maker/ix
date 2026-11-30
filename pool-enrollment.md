# 流量池批量安装

管理员在「流量池」设置入口域名、Cloudflare API Token 和隧道后，可以生成本池安装命令。在各台使用独立公网地址的新服务器上以 root 执行同一条命令，或将命令放入云商换机后的初始化脚本。流量池可以保存和复制自己的换机脚本。

新服务器完成 Agent 上报、同步规则和入口探测后加入 DNS。原公网地址和本地池身份文件保留时，可以在同一台服务器上重复执行。安装会保护已有代理服务。流量池设置和 DNS 调整沿用已生成的命令，管理员显式重置安装密钥时应更新各处保存的命令。

## HTTPS 反向代理部署

将后端环境变量 TRAFFIC_POOL_ENROLLMENT_PROXY_SECRET 配置为 32 个随机字节的十六进制字符串。在面板的外层 Nginx HTTPS 站点为接入端点配置专用代理。用后端的相同值替换示例中的 PROXY_SECRET，并按实际部署填写本地端口。

~~~nginx
location ^~ /api/v1/traffic-pool/bootstrap/claim/ {
    access_log off;
    client_max_body_size 1k;
    proxy_set_header Host $host;
    proxy_set_header X-Lunaris-Pool-Proxy PROXY_SECRET;
    proxy_set_header X-Lunaris-Pool-Peer $remote_addr;
    proxy_pass http://127.0.0.1:6365;
}
~~~

经过 Cloudflare 时，使用站点上已受信任的代理网段恢复实际客户端地址，让 $remote_addr 指向服务器的真实连接来源。专用 location 覆盖请求自带的同名头。面板直接接收 HTTPS 连接时，可留空该变量以使用原始连接地址。
