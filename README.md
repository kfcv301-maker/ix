# Lunaris Relay

Lunaris Relay 是一个面向自建基础设施的高性能流量转发控制面板。它以 GOST Agent 为执行层，通过统一的 Web 控制台管理节点、隧道、端口转发、用户配额和链路状态，适合跨地域服务暴露、多入口容灾及长期运行的节点运维。

项目基于 [bqlpfy/flux-panel](https://github.com/bqlpfy/flux-panel) 持续维护，保留原有的核心工作流，并将重心放在实际生产维护中最容易出问题的环节：节点重装后的自动恢复、多入口转发、实时可观测性、动态 DNS 与安全的一键部署更新。

## 核心能力

- **多入口转发与容灾**：一条隧道可部署到多个入口节点；将同一域名的 A/AAAA 记录指向不同入口，即可实现分流或故障切换。
- **节点自动恢复**：节点重装或重新上线时，面板会重新下发数据库中已启用的规则，避免逐条手工保存恢复。
- **链路可观测性与诊断**：节点页展示 CPU、内存、磁盘和上下行实时指标；隧道支持一键 PING，汇总检测其下所有转发的入口、出口和目标连通性。
- **流量与权限管理**：集中管理用户、隧道和转发规则，提供限速、配额、流量统计和节点在线状态。
- **Cloudflare DDNS**：节点可按公网 IPv4/IPv6 变化自动校验并更新 DNS 记录，减少换机或网络变更后的人工处理。
- **VPS 托管与在线运维**：用户可托管自己的 VPS，管理员也可托管库存 VPS 并分配给用户；SSH 状态只在手动检测、打开网页终端或执行受限部署时更新，不会按分钟扫描全部 VPS。
- **可切换控制台主题**：在不影响默认界面的前提下提供额外主题选择，适配不同的控制台使用偏好。
- **可维护的部署方式**：面板与 Agent 均提供本仓库的一键安装脚本；面板更新会保留数据库卷和环境配置，并先创建本机备份。

## 功能概览

登录密码现在使用 BCrypt 保存；已有 MD5 密码会在首次成功登录后自动升级。流量订阅链接请在控制台首页点击“复制订阅链接”重新获取。旧版 `open_api/sub_store?user=...&pwd=...` 密码链接已停用，订阅令牌仅可读取流量与到期信息，修改账号密码后自动失效。

- TCP / UDP 端口转发与隧道转发
- 多入口节点部署、域名解析容灾与转发规则自动同步
- 节点、用户、隧道及转发规则管理
- 转发限速、配额与流量统计
- 节点在线状态、系统资源监控与隧道一键连通性检测
- VPS 托管、按需 SSH 检测、在线 SSH 终端与后端一键安装
- 基于 GOST 的 Agent 生命周期与转发服务管理

同一条转发可添加多个目标。在「转发 → 编辑」中每行填一个 `IP:端口`，然后选择出站模式。**负载均衡**轮流分配新连接，**故障转移**按填写顺序选择第一个正常目标。随机与 IP 哈希也先检查目标健康状态。

从 Agent 1.4.18 起，多目标 TCP 转发由实际拨号的节点每约 10 秒检查目标。连续失败 3 次后暂停向该目标分配新的 TCP 连接，连续成功 2 次后重新纳入选路。全部目标都不可用时，新连接失败。可在「节点监控 → 出站路由」查看每个目标的探测状态。TCP 握手检查不判定 UDP 或应用协议是否健康。

「流量池」按池显示卡片。展开卡片可以查看成员服务器、云商余量、入口解析和探测状态，并进入本池的设置或接入流程。

## 项目结构

| 目录 | 说明 |
| --- | --- |
| `springboot-backend/` | 面板后端与 WebSocket 节点通信服务 |
| `vite-frontend/` | React / Vite 前端 |
| `go-gost/` | 节点 Agent 与 GOST 相关代码 |
| `docker-compose.local.yml` | 本地构建用 Compose 示例 |

## 本地构建

```bash
git clone git@github.com:kfcv301-maker/ix.git
cd ix
docker compose -f docker-compose.yml -f docker-compose.local.yml build
```

正式环境部署前，请自行准备数据库、反向代理、域名和安全配置。

若只有公网 IP，也可以为面板配置受信任的 IP HTTPS 证书；证书仅约六天有效，必须自动续期。部署步骤见 [IP HTTPS 配置](doc/ip-https.md)。节点安装命令需要从 HTTPS 面板生成。

## 一键安装

IPv4/IPv6 Compose 示例也从本仓库源码构建，请在完整的发布源码目录使用；它们不再启动原版仓库的旧镜像。

升级会保留已有数据库版本；没有 `MYSQL_IMAGE` 的旧环境继续使用 MySQL 5.7，新安装明确使用 8.4。数据库主版本迁移须分阶段执行，不会在面板更新时自动切换。发布脚本和 Agent 资产先完整上传，再公开 Release；面板由源码构建，不需要 Docker Hub 凭据。

新安装的初始管理员凭据保存在 `.env`。旧更新器升级后若没有初始管理员变量，后端会生成随机密码并保存在持久卷中的 `/app/config/initial-admin-credentials`，可由主机管理员执行 `docker compose --project-name flux-panel-enhanced exec backend cat /app/config/initial-admin-credentials` 读取。原 `admin_user/admin_user` 会改为该凭据中记录的用户名和密码；已经修改过默认密码的管理员不会被重置。

流量计费按选项执行：以客户端视角显示方向。单向只计算下载，双向计算上传加下载，再按各方向应用倍率并取整。此修复只影响后续报告，已有累计计数保留。历史重复授权会合并上传/下载计数、采用 ID 最大记录的配置，并将原记录归档到 `user_tunnel_duplicate_archive`；旧节点授权 ID 在完成节点配置清理前仍能计入合并后的授权。

以下命令会下载本仓库的脚本；面板端从源码构建 Docker 镜像，首次构建需要一些时间。请在你拥有授权的 Linux 服务器上以 root 或 sudo 执行。

### 安装面板

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/panel_install.sh | sudo bash
```

默认使用前端端口 `6366`、后端端口 `6365`，数据库密码与 JWT 密钥在服务器本机的 `/opt/flux-panel-enhanced/.env` 自动生成，脚本不会把它们上传到 GitHub。需要自定义端口时：

前端默认只监听 `127.0.0.1:6366`，适合由宿主机 Nginx/Caddy 反向代理并管理 HTTPS；确需直接暴露前端端口时，在 `.env` 设置 `FRONTEND_BIND_ADDRESS=0.0.0.0` 后重新执行更新。

网页终端默认只接受与面板同源的浏览器请求。若在前端容器前另设 HTTPS 反向代理，需将原始 `Host` 和 `X-Forwarded-Proto` 传给前端，并对 `/vps-terminal` 关闭访问日志（URL 中包含短时一次性票据）；内置 Nginx 会继续将公网协议传给后端。若前端和 API 刻意部署在不同域名，需在服务器 `.env` 设置 `VPS_TERMINAL_ALLOWED_ORIGINS=https://你的前端域名`；普通用户托管的 SSH 地址始终只允许公网地址。管理员确有内网库存 VPS 需求时，才可显式设置 `VPS_ALLOW_PRIVATE_ADMIN_TARGETS=true`。

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/panel_install.sh | sudo env FRONTEND_PORT=8080 BACKEND_PORT=6365 bash
```

更新面板（保留数据库卷与 `.env`）：

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/panel_install.sh | sudo bash -s -- update
```

完成一次上述更新后，管理员也可以在面板的“网站配置”页面使用“检查并更新”。它会先在服务器本机导出 MySQL 备份，再拉取已固定的 Release 标签并重建面板；不会删除数据库卷、节点、转发、账号、设置或 `.env`。更新器不开放公网端口，仅接受面板内部的带随机密钥请求。

### 从原版哆啦A梦面板升级

原版 `bqlpfy/flux-panel` 的数据库放在 Docker 卷 `mysql_data` 中。下面的迁移脚本会先在新版目录创建一份仅留在服务器本机的 SQL 备份，再复用这个数据卷和原 `.env` 启动新版；节点、用户、隧道、转发、流量和密钥不需要导入或重新创建。原面板目录和原容器不会被删除；如果新版后端未通过检查，脚本会自动恢复原容器。

在原版面板的安装目录运行：

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/upgrade_from_original.sh | sudo bash
```

原版不在当前目录时，填写其目录：

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/upgrade_from_original.sh | sudo bash -s -- --source-dir /path/to/original-panel
```

先只检查兼容性、不做任何修改可加 `--dry-run`。迁移完成后，后续更新仍使用上面的 `panel_install.sh ... update` 命令；它会保留原数据库卷和 `.env`。

### 发送客户端 IP（Proxy Protocol）

在转发的新增、编辑或批量修改中选择发送 PROXY v1 或 v2，仅对 TCP 生效。入口节点会在目标连接的应用数据之前发送 PROXY 报头，携带入口实际看到的客户端 IP 和端口；直连和面板内的中继隧道均支持。未升级或未确认支持的入口节点会拒绝开启。

目标监听必须启用对应版本的 Proxy Protocol 接收，并让应用或日志读取报头中的客户端 IP。目标操作系统看到的 TCP 对端仍是转发出口，普通 socket 地址、未配置的日志或 UDP 流量不会因此显示客户端 IP；目标不接收 PROXY 报头时，开启后可能导致业务连接失败。目标只应信任受控的转发入口，避免把外部伪造的报头当成真实 IP。入口上游 NAT 或其他未传递源信息的代理所隐藏的地址无法自动还原。

面板诊断只分别验证入口、出口和目标之间的 TCP 端口连通性，不验证完整业务会话、目标是否解析 PROXY 报头或日志是否正确识别客户端 IP。“TCP 连通”不能作为接收端配置正确的证明；缺失或无效的节点检测结果会明确显示失败。

### 安装节点 Agent

在面板的节点管理页面复制安装命令即可。安装命令会自动带入当前面板域名和该节点独立密钥，无须设置或暴露后端固定端口：

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/install.sh | sudo bash -s -- --panel 'https://panel.example.com' --token '节点独立密钥'
```

脚本会根据服务器架构从固定 Release 下载 `amd64` 或 `arm64` Agent，并在写入 `/etc/flux-panel-agent/gost` 前校验 SHA-256；校验资源不可用或不匹配时会安全失败，不会执行仓库分支上的回退代码。它会创建 `flux-panel-agent.service` 并立即启动；重新安装 Agent 会短暂重启该节点进程，但不会修改面板数据库中的节点与转发记录。

安装命令自动读取管理员当前浏览器的面板域名。例如从 `https://panel.example.com` 打开面板时，Agent 使用 `wss://panel.example.com/system-info` 保持通信，并通过 `https://panel.example.com/flow/*` 上报数据；不再要求管理员在网站配置填写 IP 或后端端口。新 Agent 将独立节点密钥放在 `Authorization: Bearer` 请求头中；后端仍接受旧 Agent 的 URL 密钥参数，已有节点无需重装。域名的反向代理须把 `/system-info`（WebSocket）、`/flow/upload` 与 `/flow/config` 转到后端，并使用有效 HTTPS 证书。

节点安装时会先检测内核版本、CPU、内存、默认出口网卡以及 BBR/FQ 支持，再做 TCP 调优，最后才下载和启动 Agent。调优写入 `/etc/sysctl.d/99-flux-panel-network.conf`，不需要额外确认。管理员在“新增/编辑节点”时可选固定档位，也可启用“动态 TCP 内存保护”并设定最低/最高档位；未传档位的旧命令仍会按机器配置自动选择。

| 档位 | 建议机器配置 | 单连接收发缓存上限 | 接入 / SYN / 收包队列 |
| --- | --- | --- | --- |
| `tiny` | 内存低于 512 MB | 4 MB | 2048 / 1024 / 2048 |
| `small` | 512 MB 至 1 GB 内存 | 8 MB | 4096 / 2048 / 4096 |
| `balanced` | 内存低于 2 GB、单核，或无法读到内存 | 12 MB | 8192 / 4096 / 4096 |
| `standard` | 至少 2 GB 内存、至少双核 | 16 MB | 16384 / 8192 / 8192 |

所有档位都会开启接收缓存自动调节、MTU 探测、TCP Fast Open，并关闭空闲慢启动。`standard` 正好使用你给出的最大参数，其余档位只会往下收缩，不会超出 16 MB、16384、8192 的上限。支持 BBR/FQ 的节点启用 BBR/FQ；旧内核缺少其中某项时脚本会自动保留可用算法、跳过不支持的参数，Agent 仍会继续安装。需要跳过调优可加 `--skip-tcp-tuning`：

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/install.sh | sudo bash -s -- --panel 'https://panel.example.com' --token '节点独立密钥' --skip-tcp-tuning
```

启用动态 TCP 内存保护后，节点本机每分钟读取一次 Linux 的 `MemAvailable`（不会把文件缓存误判为不可用内存）。可用内存处于紧急区间时立即降一档；处于压力区间连续三次采样才降档；资源稳定十分钟后才逐级恢复，且永远不会超过管理员设定的最高档位或低于最低档位。它只限制后续 TCP socket 的缓存增长与队列上限，不会重启 Agent、删除规则或主动断开现有转发。低内存机器还会自动把可用最高档位压到安全范围。运行状态会随节点监控上报；旧 Agent 和固定档位节点显示为 `--`。

### VPS 托管与网页 SSH

在“VPS 托管”中添加服务器的 SSH 地址、端口、用户名和密码后，面板只在手动检测、打开终端或发起受限部署时验证 SSH；不会按分钟扫描全部主机。密码以独立的 `VPS_CREDENTIAL_KEY` 派生的 AES-GCM 密文保存，列表和浏览器接口均不返回明文。

- 普通用户托管的 VPS：该用户与全部管理员均可检测、SSH、部署和维护。
- 管理员托管的 VPS：管理员可将其分配给一个用户；该用户可使用 SSH 与部署功能，但不能修改连接凭据、重新分配或移除服务器。
- 在线 SSH：浏览器仅收到终端输入输出，真正的 SSH 连接由后端建立；首次成功连接后会固定 SSH 主机指纹，指纹变化时必须由可管理者确认后重新验证。
- 一键安装后端：固定安装 Spring Boot 后端及其必需的 MySQL，不会部署前端、更新器或完整面板；不接受浏览器提交任意 Shell 命令，并保留有限长度的任务日志。

后端一键安装入口是长期兼容地址，不随发布版本更改：

```bash
curl -fsSL https://raw.githubusercontent.com/kfcv301-maker/ix/main/backend_install.sh | sudo bash
```

脚本通过 `REPO_REF` 固定后端源码的发布标签，面板同时校验固定入口旁的 `backend_install.sh.sha256`。调整版本时保留此入口地址。隔离安装可设置 `INSTALL_DIR`、`BACKEND_PORT`、`BACKEND_COMPOSE_PROJECT` 和 `INITIAL_ADMIN_CREDENTIAL_FILE`；默认项目、数据卷及凭据文件路径兼容既有安装。

### Cloudflare DDNS（可选）

在“新增/编辑节点”中开启 Cloudflare DDNS，并填写 API Token 和完整记录域名；这些设置会随节点保存。Token 使用面板 JWT 密钥派生的 AES-GCM 加密后才写入数据库，节点列表与日志不会返回明文。编辑已配置节点时令牌框留空并保存会保留原令牌；填写新值才会替换。此后点击“安装”不再要求重复填写。安装完成及每次开机后的首次任务都会核验 Cloudflare 记录，仅在不一致时更新；节点运行期间每 1 分钟检查公网 IPv4/IPv6，地址变化时才调用 Cloudflare 更新记录。每种记录类型只能有一条，若同一个 DDNS 域名存在多条 A 或 AAAA 记录，脚本会拒绝修改以避免误改。AWS 换机后重跑同一条命令即可恢复。检测到 IPv6 时会创建或更新同名 AAAA 记录；没有可用 IPv6 时不会创建、修改或删除 AAAA 记录。Token 需要 Cloudflare 的 `Zone:Read` 与 `DNS:Edit` 权限。

节点每次连接或重连面板后都会立即上报当前 GOST 配置，面板据此补回重装/重启后确实缺失的转发服务；十分钟一次的周期上报仍保留作漂移校验。这样无需为了恢复规则而手工编辑保存转发。

1.4.13 修复全新或清空配置的节点无法自动恢复的问题：Agent 在加载已保存服务之后才连接面板，并明确上报空的服务、链和限速器数组。后端也兼容旧版 `Config-Reporter/1.0` 将空服务编码为 `null`、省略空链和限速器的完整清单；其他不完整清单仍不会触发恢复。恢复继续遵守转发暂停状态、用户到期和流量额度，不修改已保存的入口端口与目标。DDNS 首次创建不存在的 A/AAAA 记录也已修复。

1.4.15 的“安装”按钮生成固定 Git 入口、面板地址、节点 ID 和独立安装密钥组成的永久命令。Git 引导脚本先通过请求头认证获取面板当前配置，再下载面板指定发布版本并校验安装器和 Agent。命令不包含 Cloudflare Token 或 DDNS 域名，不随账号登录、密码变更、发布版本、DDNS 或 TCP 设置改变；重复安装和面板重启后仍可使用。删除节点或明确轮换节点身份会撤销安装密钥，停用节点所属账号会拒绝其安装访问。旧版安装入口继续兼容原授权规则。

1.4.15 Agent 将 DDNS 配置原子保存到节点 config.json（0600），在线编辑通过认证控制通道立即推送，并每 60 秒从面板补同步；断网保留最后有效配置，重连后恢复。新 Agent 接管时停止旧 DDNS 定时器以避免重复更新。TCP 系统调优设置需重新运行同一条固定安装命令才能应用，DDNS 修改无需重装。

需要保持旧节点连接时，不应重新执行安装器或替换运行中的 Agent。`node-runtime/ddns_runtime_sidecar.py` 为旧 Agent 提供独立的 DDNS 配置同步：默认 `--check` 仅核对，`--sync` 将面板配置保存到独立的 `runtime-ddns-sidecar.json`（0600），仅在 DNS 地址变化时更新记录。它不会修改转发配置或控制节点服务；接入原有 DDNS 定时任务时应替换旧 DNS 写入入口，避免两个任务竞争。新 Agent 已原生管理 DDNS，兼容脚本会拒绝重复接管。节点身份失效会停止使用缓存凭据，临时网络故障则保留最后有效配置。

1.4.16 修复用户协议策略的保存与重载：兼容旧配置中的大小写别名，按最新策略版本恢复 TLS 与 UDP 限制，拒绝同版本冲突；不依赖重启后重新连接面板才恢复限制。已运行节点升级到此版本仍需重启 Agent，因此必须安排允许中断的维护时段，不能作为无中断更新执行。

用户的概览、隧道、转发和诊断接口统一执行入口地址授权：CUSTOM 仅返回该用户分配的域名；失效或缺失的分配不会退回默认或底层地址。管理员明确分配的 NONE 原始入口与 DEFAULT 默认域名仍按授权使用。显示投影不会改动真实转发路由。

手动命令格式：

```bash
curl -fsSL https://github.com/kfcv301-maker/ix/releases/download/1.4.18/install.sh | sudo bash -s -- --panel 'https://panel.example.com' --token '节点独立密钥' --cf-api-token 'Cloudflare_API_Token' --cf-record 'node.example.com'
```

## 节点硬件信息说明

面板前端只能展示 Agent 上报的数据。旧版 Agent 只会上报 CPU/内存使用率和流量计数；要显示 CPU 核数、内存总量及硬盘容量，需要升级为包含硬件采集字段的 Agent。升级 Agent 会短暂重启节点侧进程，但不应修改面板数据库中的节点与转发记录。

## 上游项目与许可

本项目基于 [bqlpfy/flux-panel](https://github.com/bqlpfy/flux-panel) 进行二次开发，并依赖 [go-gost/gost](https://github.com/go-gost/gost) 和 [go-gost/x](https://github.com/go-gost/x)。请遵守仓库中的许可证及相关上游项目许可证。

## 使用边界

本项目仅限在你拥有授权的服务器与网络环境中使用。使用者须自行负责部署安全、账号保护、数据备份与所在地法律合规。
