# 远程主机与无公网 IP 连接

## 先选连接方式

| 目标 | 从远程主机页进入 | 电脑端准备 |
|---|---|---|
| 无公网 IP 连接 DSH Remote | DSH Remote → 扫码配对或从图片识别 | 在可信电脑上的 DSH Remote 打开设备配对码 |
| 接入已有 DSH，使用豆芽聊天页 | SSH 直连或自建中继 → 已有 DSH | SSH 服务、已运行的 DSH、本机监听端口与所需登录令牌 |
| 启动已装的 DSH | SSH 直连或自建中继 → 托管 DSH → 使用已安装版本 | macOS / Linux，SSH 环境中可运行 `node` 和 `dsh` |
| 自动安装或更新 DSH | SSH 直连或自建中继 → 托管 DSH → 自动安装最新版 | macOS / Linux，SSH 环境中可运行 `node` 和 `npm`，可访问 npm 官方仓库 |
| 在电脑上运行其他 Agent，无需 DSH | SSH 直连或自建中继 → 仅 SSH | Node.js 和已配置的官方 CLI |

从聊天左上角进入「工作台 → 远程主机」，或在聊天工具里点「远程主机」。没有公网 IP 时可以使用 DSH Remote 的配对功能，或使用下面的自建 SSH 中继。

### DSH Remote 配对

1. 点「DSH Remote → 扫码配对」，也可选择「从图片识别」。选择图片仅在手机上解码。不要把配对码、截图或验证码发给其他人。
2. 先确认服务器地址。手机查询后再比对电脑名称、身份和指纹，完全一致才继续。倒计时结束前在电脑上输入手机显示的一次性验证码。
3. 进入「我的电脑」点「连接」。连接后可查看对话、选用主机模型、收发消息、停止任务及处理审批。返回可断开连接。过期时请重新配对。点「忘记」只删除手机上的记录，需要在电脑上另行撤销服务器授权。
4. 配对记录在本机使用独立的 Android Keystore 密钥加密。连接采用 HTTPS 配对、WSS 中继和 Noise IK。当前为聊天通道，不接管电脑终端、CLI 安装、手机文件工具或账号管理。需要远程终端时请使用下方 SSH 方案。

[实现](../app/src/main/kotlin/com/tanuki/relay) 与 [DSH Remote](https://github.com/liguobao/ds-harness-remote) 协议互通测试覆盖合成对端、分片、心跳、并发消息、审批和中断。尚未使用真实公网账号扫码、相机、WebRTC 或弱网跨地区环境验收。

删除命名连接时，只同步清除来源 ID 属于该连接的活动配置。手动连接和其他命名连接即使指向同一服务，也各自保留凭据。

### SSH 托管实例

在「电脑上的服务」选「托管 DSH」，核对首次连接的主机指纹并通过 SSH 认证。SSH 登录脚本请避免向标准输出添加欢迎语。

- **使用已安装版本**是默认方式。测试和连接都会启动或复用目标账号的 `dsh`，不通过 npm 安装。
- **自动安装最新版**只在手动选择后启用。测试只检查 SSH、Node.js、npm 命令和安装目录条件，不联网查询版本、不启动服务。「仅保存」会记住选择，首次「保存并连接」或以后连接该配置时才准备 DSH。修改目标或 SSH 用户后请重新选择。
- **运行中的实例先复用**，不会在线替换。需要升级时，确认没有任务后手动停止托管实例，再连接。新启动会通过 npm 官方 HTTPS 仓库解析 `@deepseek-ai/dsh@latest`，复用相同版本或在 `~/.tanuki-remote/dsh-<版本>` 进行用户级安装。npm 使用独立配置和缓存、开启严格 TLS 和引擎版本校验，禁用安装脚本，不改全局包、sshd 或既有 DSH 服务。旧版本目录保留。
- 页面显示当前阶段和已用时间。检查版本或安装失败时，请核对电脑网络、磁盘空间及 Node.js 兼容性后重试。安装遇到非法目录或异常包入口会停止，不会自动改用其他来源。

1. 豆芽通过已认证的 SSH exec 发送内置脚本。DSH 以 `web --host 127.0.0.1 --port 0 --no-open` 参数启动。
2. 同一电脑账号用私有目录 `~/.tanuki-remote` 中的 Unix 套接字 `dsh-v1.sock` 复用服务。托管令牌只在监督进程和手机内存中经 SSH 传递。手机用随机回环端口转发，经 HTTP 探测成功后才切换到电脑上的 DSH。
3. **关闭向导、断开 SSH 和删除连接都保留托管服务**。要停止，请连接该托管实例，在“当前主机状态”点“停止托管 DSH”并确认。监督者只对自己创建且代次相符的子进程发送终止信号。其他正在使用同一实例的设备也会断开。停止结果丢失时，先在电脑上核实实例状态。
4. 目录为符号链接、目录归属不符、其他账号可访问该目录、套接字路径过长或存在失效套接字时会拒绝启动。先在电脑上检查目录权限、已有监督进程和服务状态。手机不会自动删除未知文件或按进程名停止其他 DSH。

### 远程 Agent

三种 SSH 模式均可在已认证的连接中创建独立 CLI 进程。「仅 SSH」只测试主机密钥和用户认证，不转发 DSH 端口。目标主机需要 Node.js，npm 渠道安装还需要 npm。命令表、程序标识及登录说明见[工作台](WORKBENCH.md)。

每个进程有独立的标准管道。远程程序以目标账号权限运行，只应连接可信主机。聊天记录按主机、用户名与密钥指纹隔离。切换连接不会把本机渠道密钥或其他主机的历史转发到新连接。

### 自建中继原理

主机端主动向 TLS 中继注册房间，手机用配对链接加入，中继只转发 SSH 密文字节。SSH 由手机与远程 sshd 端到端协商。下文说明豆芽自建中继的部署与协议。

## 自建中继快速上手

1. **主机端一条命令**（在仓库根目录执行）：

   ```bash
   bash scripts/remote-relay/quickstart.sh --name "书房 Mac"
   ```

   首次运行会自动生成/复用证书、计算证书钉扎、启动中继和 `host_agent`，并在终端打印配对链接、6 位核对码和二维码。`--name` 只改局域网显示名；跨网时加 `--public-host <手机可访问的公网地址或域名>`，端口冲突时加 `--port`。

2. **手机同 Wi-Fi**：打开豆芽的远程主机页面。Android 13 及以上首次点「查找电脑」时允许“附近设备”权限后，列表里应出现「书房 Mac」；点选并确认后填写账号、完成 SSH 指纹核对与认证。页面可见时每 5 秒重扫，也可下拉刷新；离开停止。拒绝权限后可点「去设置」开启，也可直接手动填写、扫码或粘贴连接。

3. **跨网或列表看不到**：在“其他方式”点“扫码连接”扫描终端二维码，或点“粘贴配对链接”填入 `~/.tanuki-relay/pairing.txt` 里的链接。空态还提供电脑端启动命令、一键复制和“改用扫码”。二维码只是配对链接的另一种展示，不改变 token、证书钉扎和 SSH 主机密钥校验。

**看不到电脑时先查这四项**

- **组播隔离**：手机和主机是否在同一 Wi-Fi/热点或同一允许组播的 VLAN；路由器是否开启 AP/客户端隔离、访客网络或 mDNS 屏蔽。
- **防火墙**：主机是否放行 UDP 5353 和组播 `224.0.0.251`；`~/.tanuki-relay/agent.log` 是否有 `mDNS 广播` 或 `mDNS 广播失败`。
- **开关/命名**：是否误加了 `--no-mdns`；多台同名主机用 `--name` 区分。
- **qrencode 缺失**：终端提示“未安装 qrencode”时，安装 `qrencode`（macOS `brew install qrencode`，Debian/Ubuntu `sudo apt install qrencode`），或直接复制上面的配对链接；缺少 qrencode 不影响连接。

## 1. 自建中继选型

| 方案 | NAT/CGNAT 适用性 | 依赖与成本 | 安全边界 | 本切片结论 |
|---|---|---|---|---|
| WebRTC DataChannel + STUN/TURN | STUN 只能覆盖部分锥形 NAT；对称 NAT、运营商 CGNAT 必须 TURN；TURN 仍是公网中继并消耗带宽 | Android 无原生 DataChannel API；需引入按 ABI 分发的 WebRTC 库或依赖隐藏 WebView，另需信令服务、STUN/TURN、ICE/DTLS/SCTP；APK 与运维复杂度高 | DTLS 指纹必须在信令中钉扎；信令、TURN 凭据和房间授权都需额外设计；组件多，审计面大 | 不作为第一切片；作为后续 P2P 优化，与现有配对/身份契约复用 |
| 反向隧道/中继 | 双方都主动出站，能穿过常见 NAT/CGNAT；不需要手机或远程主机有公网 IP | 需要一个手机和主机都能访问的中继端口；参考实现只依赖 Python 标准库与 TLS 证书；Android 侧复用 JSch，无新增运行时依赖 | 中继只看到房间元数据和 SSH 密文；SSH 主机密钥仍由手机校验；中继可拒绝服务或看流量元数据，但不能解密/冒充 sshd | **采用**；先做反向注册 + 字节透传 |
| 复用 SSH + 打洞 | UDP/TCP 打洞需要会合服务、NAT 类型判断和失败回退；TCP 打洞在运营商网络不可靠；SSH 跑在 UDP 上还需要用户态可靠传输 | 仍需信令/会合服务器；实现和测试成本高于中继；打洞失败时还是要中继 | 会合服务与打洞包都要认证；实现错误会引入明文/重放风险 | 不作为第一切片；保留为后续优化 |

**决策**：第一阶段采用“反向注册中继 + 既有 SSH 端到端 + 局域网/IPv6 直连降级”。理由：

1. 真正解决“双方都没有公网 IP”的问题，且不要求远程主机开放入站端口；
2. 复用已经实现并验证的 JSch 主机密钥确认、认证、`direct-tcpip` 本地转发和 loopback origin 契约；
3. 中继只做字节转发，不引入新的密码协议；安全边界集中在 TLS、房间 token 和既有 SSH 校验；
4. 资源需求小，可自建，也可在用户已有的一台可访问主机上运行；
5. WebRTC/TURN 的最坏情况仍然需要一个公网中继，先把可用的最小路径做对，再评估 P2P 优化。

## 2. 端到端流程

```text
远程主机                                    中继（TLS，公网/可达地址）                         手机
   |  生成 room/token/hostId，写 0600 配对文件  |                                              |
   |---- TLS 出站 HELLO host ------------------>|                                              |
   |<--- CHALLENGE -----------------------------|                                              |
   |---- AUTH(HMAC(token,...)) ---------------->|                                              |
   |<--- REGISTERED ----------------------------|                                              |
   |                                            |<---- TLS 出站 HELLO client + AUTH -----------|
   |<--- OPEN(stream) --------------------------|<---- QUEUED ---------------------------------|
   |---- 连接 127.0.0.1:sshd -------------------|                                              |
   |---- OPEN_OK(stream) ---------------------->|---- OPEN_OK(stream) ------------------------>|
   |<============ DATA：SSH 密文双向透传 =======>|<============ DATA ===========================>|
   |  本机 sshd <-> agent <-> 中继 <-> 手机桥 <-> JSch -> 远程 DSH loopback 转发 -> 管理 WebView |
```

### 2.1 主机端发现/配对

1. 远程主机运行参考 agent（`scripts/remote-relay/host_agent.py`）。agent 生成或读取稳定的 16 字节 `hostId`，生成 16 字节 `room` 和 32 字节 `token`，写入 `0600` 配对文件；token 是房间级一次性秘密，不是 SSH 密码/私钥。
2. agent 向配置的中继发起**出站** TLS 1.2+ 连接，提交 `room`、`hostId` 和 token 的 HMAC 证明。中继只在内存保存房间和 token，不落盘、不写日志。
3. 配对链接（二维码/剪贴板）只包含中继地址、房间、token、hostId 和可选证书钉扎；不包含 SSH 用户名、密码、私钥或 DSH token。手机扫码/粘贴即可，不需要知道远程主机的公网地址。
4. 中继只允许每个房间一个活动主机、一个活动客户端；主机掉线后房间按 TTL 保留，允许同一 token 重新注册；中继重启后房间消失，主机重连会重建房间，手机可继续用原配对链接（在 token 未更换的前提下）。

### 2.2 手机加入与受控通道

1. 手机设置 → 远程主机 → 其他方式 → 粘贴配对链接。进入链接步骤时手机自动读取剪贴板：内容是 `tanuki-relay://v1?...` 就自动填入并解析，用户不需要手抄长链接；读不到或不是配对链接时保留粘贴框，手动粘贴仍然可用。解析器严格拒绝未知/重复字段、非规范 base64url、非法端口和非法证书钉扎。
2. 链接解析成功后，手机按链接现场计算 6 位核对码并直接显示“电脑上应显示 XXXXXX”，用户只需和电脑屏幕对照，不需要手输。6 位码是链接的 SHA-256 前 8 字节 mod 1e6，用于人工核对，不是新的传输秘密；仍可在“可选校对”框输入从别处得到的码，不一致时提示自动值与修正入口。
3. 确认页展示电脑名（手机填写时显示，链接本身不含名字则显示主机标识前缀）、中继地址、中继证书指纹（默认截断，可展开完整值）和 SSH 目标提示；用户点“这是你的电脑”后才进入认证。链接变化会使确认失效，必须重新确认。
4. 已解析的链接在测试阶段失败时，按中继错误分流为中文原因和下一步：链接过期、房间不存在、电脑端离线、证书钉扎不匹配、中继端口不可达分别给出重新生成链接、检查电脑端服务、检查网络/端口或停止连接等建议；钉扎不匹配不提供直接重试。
5. 手机与中继建立 TLS：有 `pin` 时只信任该证书 DER 的 SHA-256（仍检查有效期）；没有 `pin` 时必须走系统 CA + 主机名校验。两者都没有合法结果就失败，不存在“忽略证书”开关。
6. 手机收到 `CHALLENGE` 后用 token 计算 `AUTH`，中继校验通过后返回 `QUEUED`；主机端连接本机 `127.0.0.1:sshd`，中继回 `OPEN_OK`。
7. 手机把中继字节流桥接到 **只监听 127.0.0.1** 的临时 TCP 端口；JSch 连接该端口，执行既有 SSH 主机密钥确认/比对、密码或私钥认证，再按所选服务启用 `direct-tcpip` 本地转发或独立 exec 通道。中继无法替代或关闭这些检查。
8. 已有 DSH 模式下，远程 DSH 仍只监听远程 `127.0.0.1:<port>`；手机管理 WebView 的 origin 仍是 `http://127.0.0.1:<本地转发端口>`。Cookie 按 `relay:<hostId>:<user>:<remoteDshPort>` 逻辑服务隔离：room 不参与，同一服务换房间复用 Cookie；同一主机上的不同用户/DSH 端口分别保存，切换时不会恢复上一服务的认证 Cookie。

### 2.3 身份与指纹

| 层 | 身份/校验 | 失败行为 |
|---|---|---|
| 中继 TLS | 系统 CA + 主机名，或配对链接中的 `sha256-<base64url(证书 DER SHA-256)>` 钉扎 | 握手失败/钉扎不匹配直接拒绝，不回退明文 |
| 房间 | 32 字节随机 token；中继用 HMAC-SHA256 证明校验；token 只在 TLS 内传输/存储 | `bad_token`、`room_not_found`、`room_busy`、`host_offline` 中文错误 |
| 主机稳定身份 | 16 字节随机 `hostId`（配对链接携带）；用于 known_hosts 信任键；Cookie 作用域在其后追加 SSH 用户与远程 DSH 端口 | 缺失/非法则拒绝配对 |
| SSH 主机密钥 | 既有 `SHA256:` 首次确认 + 后续比对，按 `relay:<hostId>` 保存 | 指纹变化直接拒绝 |
| SSH 用户认证 | 既有密码/私钥；凭据只经 Android Keystore 加密保存 | 认证失败关闭隧道并回退本地 |
| 远程 DSH token | 可选，只拼到本机 loopback 启动 URL，经 SSH 隧道发送 | 不写日志、不导出 |

### 2.4 断线、重连与回退

- **控制握手重试**：`relayRetry` 只对网络、房间忙、主机离线等可恢复错误做指数退避（1s/2s/4s/8s，带抖动，最多 4 次尝试，即首次 + 至多 3 次退避；协程取消可中断）；认证失败、证书钉扎不匹配、协议错误立即失败，不重试。该策略已接入 `RelaySshTransport.join` 的实际 probe/open 路径。
- **主机端重连**：agent 断开后按 1s→30s 退避重新连接并注册；同一 `room`/`token` 在 TTL 内可重新注册。中继重启后 agent 会重建房间。
- **已建立 SSH 会话**：本切片不把断线后的 SSH 会话透明迁移到新连接；隧道断开时 `RemoteHostController` 关闭隧道、切回本地端点并显示中文错误，用户可用已保存配置重连（token 仍有效时）。透明会话恢复留后续。
- **关闭与背压**：桥接/会话关闭直接关闭底层 TLS socket，不等待可能被阻塞的 `writerLock`，也不在关闭路径同步写 CLOSE 帧；`RelaySshTunnel.close` 先拆桥再关闭 JSch，避免向停止读取的中继无限写 SSH disconnect。参考中继用每 peer 写锁内的阻塞写向下游传播背压，不使用有损队列；慢消费者不会因 32 帧队列满被断开。
- **失败回退**：中继不可达、TLS/钉扎失败、token 错误、房间过期、主机端离线、sshd 不可达或 SSH 失败都会回退本地运行时；不自动降级明文，不静默信任新主机密钥。
- **无中继时的降级**：
  1. 同一局域网/热点：直接使用既有 SSH 直连切片，零额外基础设施；
  2. 远程主机有全局 IPv6：直接 SSH（仍受防火墙和 sshd 配置约束）；
  3. 用户已有一台可访问的 SSH 跳板/VPS/家庭服务器：把它作为中继运行参考实现；
  4. 用户已有可用的组网/隧道设施：本切片不绑定任何第三方，可继续用既有 SSH 直连；
  5. 双方都在 CGNAT 且没有任何可访问的会合/中继：跨网络直连在物理上无法保证，必须提供中继或已有组网，不能承诺“零基础设施”。

## 3. 主机端 5 分钟上手（quickstart）

`scripts/remote-relay/quickstart.sh` 把主机端启动收敛为一条命令：检查 python3/openssl；按需在 `~/.tanuki-relay` 生成自签名证书（复用 `gen-cert.sh`）；自动计算中继证书的 `sha256-...` 钉扎，不需要手工抄写；后台启动 TLS 中继并做端口健康检查；启动 `host_agent.py` 时自动带上 `--cert-pin`；默认广播 `_tanuki-remote._tcp.local` 局域网发现；把配对链接尽力复制到剪贴板，用 `qrencode` 打印可扫二维码（缺失时打印链接大字和安装提示），并在终端显示配对链接、6 位核对码和手机端步骤。Ctrl+C 会同时停止中继与主机端 agent，不留孤儿进程。

### 3.1 三条命令

```text
1) 主机：bash scripts/remote-relay/quickstart.sh --public-host <手机可访问的中继地址或域名>
2) 手机：设置 → 远程主机 → 其他方式 → 粘贴配对链接（手机自动读取剪贴板并算出 6 位码；读不到时手动粘贴）
3) 手机：核对手机算出的码与电脑屏幕一致并确认；首次确认 SSH 主机密钥后进入远程 DSH
```

只有第 1 条是主机命令，第 2、3 条是手机端操作。手机端会自动读取剪贴板并现场计算 6 位码，终端打印的核对码用于对照，不必手输。中继默认监听 `0.0.0.0:8443`；`--public-host` 必须是手机能访问的地址（同一 Wi-Fi 可用局域网 IP，跨网络用公网 IP/域名，并在防火墙或安全组放行端口）。本机 sshd 不在 22 时加 `--ssh-port`；端口 8443 被占用时加 `--port`。若主机尚未配置 SSH，先按 [REMOTE-HOST](REMOTE-HOST.md) 完成 sshd 和登录验证。

```bash
# 同一 Wi-Fi：自动探测局域网 IPv4，只需一条命令
bash scripts/remote-relay/quickstart.sh

# 公网域名 + 9443 端口
bash scripts/remote-relay/quickstart.sh --port 9443 --public-host relay.example.com

# 只打印解析后的参数和将执行的命令，不启动任何进程（排查用）
bash scripts/remote-relay/quickstart.sh --print-only
```

### 3.2 预期输出

首次运行会先看到证书生成与启动日志，随后是横幅。配对链接和 6 位核对码每次启动都会变化：

```text
首次运行：在 /home/you/.tanuki-relay 生成中继自签名证书（私钥仅本机可读）
启动中继：0.0.0.0:8443（日志 /home/you/.tanuki-relay/relay.log）
启动主机端 agent：连接 127.0.0.1:8443，配对地址 relay.example.com:8443

============================================================
  豆芽远程连接已就绪
============================================================

  配对链接（复制到手机；含一次性密钥，勿外传）：
  tanuki-relay://v1?relay=relay.example.com%3A8443&room=...&token=...&host=...&pin=sha256-...

  6 位核对码：  >>>  123456  <<<

  手机端：打开远程页面，列表里应出现「豆芽 Host」；不在同一网络时扫下面的码。
  手机端下一步：
    1. 打开豆芽 → 设置 → 远程主机 → 新增远程连接
    2. 选“配对链接”：手机一般会自动读取剪贴板，读不到时粘贴上面的链接
    3. 核对手机算出的 6 位码与上方一致并确认；首次 SSH 主机密钥确认后进入远程 DSH

  中继监听：0.0.0.0:8443（主机端连接 127.0.0.1:8443）
  配对地址：relay.example.com:8443
  配对文件：/home/you/.tanuki-relay/pairing.txt
  日志：/home/you/.tanuki-relay/agent.log
  Ctrl+C 会同时停止中继与主机端 agent
============================================================
```

看到 `远程连接已就绪` 且没有 `注意：主机端尚未确认注册`，表示中继已监听、agent 已注册房间。日志在 `~/.tanuki-relay/agent.log` 与 `relay.log`；配对链接同时写入 `~/.tanuki-relay/pairing.txt`（0600）。链接含一次性房间 token，不要截图、贴到公开聊天或提交到仓库。

主机终端旧提示中的“新增远程连接 → 配对链接”，在当前手机界面对应“其他方式 → 粘贴配对链接”；也可直接点“扫码连接”。

安装了 `qrencode` 时，横幅后还会打印 ANSI 二维码，内容就是上面的配对链接；没有安装时打印链接大字和安装提示（macOS `brew install qrencode`，Debian/Ubuntu `sudo apt install qrencode`）。二维码同样含 token，只在自己的终端显示。

### 3.3 常见失败对照

| 手机/终端现象 | 含义 | 主机端处理 |
|---|---|---|
| `bad_token` | 配对链接里的 token 与中继当前房间不一致，常见于复制了旧链接，或中继重启后换了新链接 | 回到主机终端复制本次横幅里的新链接；必要时重新运行 quickstart |
| `room_not_found` | 中继内存里没有该房间：中继重启、房间 TTL 过期，或手机连错中继地址/端口 | 确认 `--public-host`、`--port` 与手机一致；重新运行 quickstart 生成新房间 |
| `host_offline` | 房间存在但主机端 agent 未注册或已掉线 | 看 `~/.tanuki-relay/agent.log` 是否在重连；确认中继端口可达；重启 quickstart |
| 钉扎不匹配（`relay certificate pin mismatch`） | 手机或 agent 记录的证书指纹与中继当前证书不一致，常见于删除/重建了证书，或手机存的是旧链接 | 用本次 quickstart 输出的新链接，不要复用旧 `pairing.txt`；重新生成证书后重新配对 |
| 端口占用（`端口 8443 已被占用`） | 8443 已被其他进程监听 | 换端口：`--port 9443`；或停止占用进程后重试 |
| `中继未在 N 秒内监听` | relay.py 启动失败，如证书/私钥不可读、监听地址不属于本机 | 看 `~/.tanuki-relay/relay.log`；确认 `--listen` 地址可用、证书与私钥匹配 |
| `未能自动复制到剪贴板` | 主机没有 pbcopy/wl-copy/xclip/xsel，或没有图形会话 | 手动打开 `~/.tanuki-relay/pairing.txt` 复制，或加 `--no-clipboard` 跳过提示 |

失败时先看终端提示和 `agent.log`。`--print-only` 会打印解析后的证书路径、钉扎、监听地址和将执行的 relay/agent 命令，便于确认参数；它不建目录、不生成证书、不启动进程。中继日志只记录房间短前缀和错误码，不记录 token、配对链接或 SSH 数据。

### 3.4 局域网自动发现（mDNS）

`host_agent.py` 启动后默认同时广播 `_tanuki-remote._tcp.local`，手机在同一 Wi-Fi 打开远程页面时可直接看到电脑。广播只包含显示名、SSH/DSH 端口、hostId、协议版本和指纹摘要，**不包含配对 token**；手机仍必须用配对链接/token 或用户主动配置，并完成 SSH 主机密钥确认。

**前置条件**

- 手机和主机在同一 Wi-Fi/热点，或同一允许组播的 VLAN；
- 路由器/AP 未启用客户端隔离（AP isolation）、访客网络隔离或 mDNS 屏蔽；
- 主机防火墙放行 UDP 5353 入站和组播 `224.0.0.251`；
- 主机有非回环局域网 IPv4；只有 IPv6 或没有 LAN 地址时 Python 兜底会跳过并告警；
- 没有加 `--no-mdns`。

**广播内容**

| TXT 键 | 含义 |
|---|---|
| `name` | 显示名；默认 hostname 首段，可用 `--name` 覆盖（UTF-8，≤63 字节） |
| `ssh` | 本机 sshd 端口，与 `--ssh-port` 一致 |
| `dsh` | 远程 DSH 端口，默认 3080，可用 `--dsh-port` 覆盖 |
| `host` | 32 位小写十六进制 hostId，与配对链接的 `host` 相同 |
| `ver` | 协议版本，当前为 `1` |
| `fp` | `sha256(hostId)` 前 16 位小写十六进制，仅用于界面显示/人工对照，不是认证凭据 |

SRV 端口为 SSH 端口；A 记录为主机局域网 IPv4。实现优先调用系统 `avahi-publish-service`（Linux）或 `dns-sd`（macOS）；命令不存在或启动失败时，自动回退到 Python 标准库最小应答，只回答本服务的 PTR/SRV/TXT/A，不实现完整 mDNS 栈。广播失败只在 `agent.log` 记录，不影响中继注册；quickstart 横幅也会提示“mDNS 广播未确认成功”。端口冲突或不需要发现时用 `--no-mdns` 关闭。

**常见失败对照**

| 现象 | 可能原因 | 处理 |
|---|---|---|
| 手机列表看不到电脑 | 不在同一 Wi-Fi/VLAN；AP 隔离/访客网络；防火墙挡 UDP 5353；系统或路由器禁用 mDNS；加了 `--no-mdns` | 连同一网络并关闭客户端隔离；放行 5353/组播；看 `agent.log` 是否有 `mDNS 广播`；临时改用二维码 |
| 能看到但连不上 | SRV/SSH 端口不对；sshd 未监听或被防火墙挡；DSH 端口不是实际值；A 记录地址不可达 | 核对 `--ssh-port`、`--dsh-port`、sshd 监听和防火墙；用二维码/直连验证 |
| 看到多台同名电脑 | 显示名冲突；最小实现不做自动改名 | 用 `--name` 给不同主机起不同显示名 |
| 中文主机名 | SRV/A 目标回退为 `tanuki-<hostId 前 8 位>`，显示名仍是中文 | 正常行为；不需要改配置 |

发现信息可被同网段伪造，不能代替配对 token 和 SSH 主机密钥确认；`fp` 只用于对照。广播失败不会回退明文，也不会让中继模式失效。

## 4. 协议契约

完整契约见 [INTERFACES](INTERFACES.md) 1.6。摘要：

- 传输：TLS 1.2/1.3；服务端证书必须是系统 CA 链或配对链接中的 SHA-256 钉扎。
- 帧：`4 字节大端总长 | 1 字节类型 | 4 字节流号 | 负载`；总长上限 64 KiB，控制帧负载上限 1 KiB。
- 类型：`CONTROL=1`、`OPEN=2`、`OPEN_OK=3`、`DATA=4`、`CLOSE=5`、`PING=6`、`PONG=7`、`ERROR=8`。
- 主机握手：`HELLO 1 host <room> <hostId> <token> <hostNonce>` → `CHALLENGE <serverNonce>` → `AUTH <hostProof>` → `REGISTERED <expiresAt>`。
- 客户端握手：`HELLO 1 client <room> - <clientNonce>` → `CHALLENGE` → `AUTH <clientProof>` → `QUEUED` → `OPEN(stream)`（中继到主机）→ `OPEN_OK(stream)`（中继到客户端）。
- 证明：
  - `hostProof = HMAC-SHA256(token, "tanuki-relay-v1|host|<room>|<hostId>|<hostNonce>|<serverNonce>")`
  - `clientProof = HMAC-SHA256(token, "tanuki-relay-v1|client|<room>|<clientNonce>|<serverNonce>")`
  - 输出为无 padding base64url；比较使用常量时间比较。
- 数据阶段：同一 TLS 流只承载 `DATA/CLOSE/PING/PONG/ERROR`；`DATA` 负载就是 SSH 密文字节，中继不解析。
- 错误码：`room_not_found`、`bad_token`、`room_busy`、`host_offline`、`host_timeout`、`expired`、`too_large`、`protocol`、`internal`；客户端映射为中文提示，不回显原始载荷。
- 配对链接：`tanuki-relay://v1?relay=<host:port>&room=<16B b64url>&token=<32B b64url>&host=<16B hex>&pin=sha256-<32B b64url>`；`pin` 在系统 CA 可用时可省略，自签名中继必须提供。
- 共享测试向量：`app/src/test/resources/relay-protocol-vectors.json`，Kotlin 与 Python 回归都校验同一组 HMAC 值。

## 5. 资源需求与部署

### 5.1 中继

- 任意手机和远程主机都能访问的地址/端口；IPv4/IPv6 均可，建议 TLS 443 以穿过常见出站限制。
- 最低参考：1 vCPU、128–256 MiB 内存；空闲房间约几 MiB；带宽约等于被转发的 SSH/DSH Web UI 流量（中继只转发密文，不压缩、不缓存）。
- 需要 TLS 证书：公网域名可用系统 CA 证书；自签名证书必须在配对链接里带 `pin`。私钥只留在中继主机，权限 0600。
- 参考实现没有持久化、水平扩展、限流、审计存储和高可用；生产化需要补这些，不能把参考脚本当公网 SLA 服务。
- 中继必须能承受恶意连接的基本边界：房间上限、帧/控制帧上限、认证失败即关闭；参考实现的 TLS 握手在 accept 线程内完成，公开部署前应改为每连接独立握手线程并加限流。

### 5.2 远程主机端

- 推荐用 [3. 主机端 5 分钟上手](#3-主机端-5-分钟上手quickstart) 的 `quickstart.sh` 一条命令启动；它复用下面的 relay/agent，不改变安全边界。
- 默认广播 mDNS 发现信息（显示名/端口/hostId/版本/指纹摘要），不广播 token；广播失败只记日志，`--no-mdns` 可关闭。
- 只需要**出站**访问中继端口；不新增监听端口，不需要路由器端口映射/公网 IP。
- 本机 sshd 已运行，agent 只连接 `127.0.0.1:<sshPort>`；不读取/修改 sshd 配置，不执行命令。
- 配对文件包含 token，权限 0600；不要提交到仓库、贴到公开聊天或写入日志。

### 5.3 手机端

- 复用现有 JSch 与 Android JCA，不新增 WebRTC/中继 SDK；APK 体积不变。
- 中继 token 经 Android Keystore AES-256-GCM 加密后保存；配对链接输入框视为秘密，不应截图/转发。
- 只新增 loopback 桥监听 `127.0.0.1`，不开放局域网端口。

### 5.4 需要 TURN/WebRTC 时的额外资源

- 信令服务（房间/身份/ICE 候选交换）与 STUN；对称 NAT/CGNAT 还需要 TURN。
- TURN 需要公网地址、UDP/TCP 端口范围、带宽和凭据轮换；流量成本高于纯字节中继，且仍需 TLS/DTLS 指纹与授权设计。
- 因此本切片不假设用户有公网服务器，也不把 TURN 作为默认路径；没有中继时按 2.4 的局域网/IPv6/既有跳板降级。

## 6. 安全边界与威胁模型

- **传输**：中继连接必须 TLS 1.2+；有 pin 时只信该证书，没有 pin 时系统 CA + 主机名；不存在 `CERT_NONE` 无 pin、明文 scheme 或“忽略证书”的用户开关。
- **房间 token**：256 位随机；中继只存内存；手机加密保存；不写日志、不出现在 `toString()`/错误消息；配对文件 0600。token 泄露可让攻击者占用房间（DoS），但仍需通过 SSH 用户认证，不能直接获得 DSH。
- **端到端 SSH**：SSH 密钥交换/认证/主机密钥校验在手机与远程 sshd 之间完成；中继只看到 TLS 内的 SSH 密文和流量大小。中继被攻破可以拒绝服务、观察元数据或尝试替换房间对端，但不能解密 SSH，也不能让手机接受未确认的新主机密钥。
- **主机端 agent**：不监听、不执行命令、不读项目文件；只连中继和本机回环 sshd。中继不能让它连接任意地址/端口（目标由本地参数固定）。
- **管理页**：origin 仍是精确 `http://127.0.0.1:<本地端口>`；TLS/明文策略、Cookie 校验、Blob 导出边界不因中继而放宽；Cookie 按 `relay:<hostId>:<user>:<remoteDshPort>` 隔离，同一主机不同用户/DSH 端口不能互相恢复认证 Cookie。
- **参考实现限制**：不防同 UID 恶意代码、不提供发布者签名验证、不做 Relay 高可用/限流/审计；不是恶意远程主机沙箱。

## 7. 实现位置

| 责任 | 文件 |
|---|---|
| 配对链接、帧、HMAC、TLS 钉扎、重连策略 | `app/src/main/kotlin/com/tanuki/runtime/RemoteRelay.kt` |
| TLS 中继客户端、loopback 桥、直连/中继路由 | `app/src/main/kotlin/com/tanuki/runtime/RelayTransport.kt` |
| 远程配置/known_hosts/Cookie 作用域 | `app/src/main/kotlin/com/tanuki/runtime/RemoteHost.kt`、`RemoteHostStorage.kt`、`RemoteHostController.kt` |
| 关闭/背压与握手退避 | `app/src/main/kotlin/com/tanuki/runtime/RelayTransport.kt`、`scripts/remote-relay/relay.py` |
| 设置页配对链接入口 | `app/src/main/kotlin/com/tanuki/ui/RemoteHostSettings.kt` |
| JVM 回归 | `app/src/test/kotlin/com/tanuki/RemoteRelayTest.kt` |
| Python 参考中继/主机端/自测 | `scripts/remote-relay/{protocol,relay,host_agent,test_remote_relay,gen-cert}.py/sh` |
| 一键启动/钉扎与参数辅助/自测 | `scripts/remote-relay/{quickstart.sh,quickstart_lib.py,test_quickstart.py}` |
| 局域网发现/mDNS 编解码/自测 | `scripts/remote-relay/{discovery.py,test_mdns.py}` |
| 共享协议向量 | `app/src/test/resources/relay-protocol-vectors.json` |

## 8. 验证与未验证

已执行（JVM/宿主）：

- `RemoteRelayTest` 22 项：配对链接往返/拒绝未知字段/非规范 base64url；帧编解码/上限/截断/未知类型；共享 HMAC 向量；证书钉扎；重连策略；loopback 假中继的配对 + DATA 回声 + 早期字节不丢失；错误 token；中继配置身份/Cookie 作用域；加密存储往返/篡改拒绝/切回直连；控制器使用稳定 `relay:<hostId>` 信任键。
- `DshRemoteIsolationTest` 新增中继 Cookie 分区：同一 hostId/user/DSH 端口换 room 复用同一分区；不同用户、不同 DSH 端口分别保存，互不恢复认证 Cookie。
- `RemoteRelayTest` 新增 P2 回归：对端不读/写阻塞时 `RelayBridge.close` 与 `RelayClientSession.close` 及时返回；`relayRetry` 先失败后成功、重试耗尽、认证/钉扎/协议不重试、退避取消。
- `RemoteWizardTest` 新增配对交互回归：进入链接步骤自动读取剪贴板并算码、非链接/无效链接保留粘贴回退、手动编辑链接不被覆盖且可显式替换、可选码校对与自动回填、确认步骤仅链接方式出现、链接过期/房间不存在/电脑离线/钉扎不匹配/中继端口不可达五类中文原因与下一步。
- Python 参考实现 9 项回环端到端：自签名 TLS + pin、主机注册、客户端 JOIN/OPEN_OK/DATA 双向、2 MiB 慢消费者完整传输、错误 token、未知房间、明文连接不获得协议响应、共享向量一致、日志不泄露 token。
- `test_quickstart.py` 20 项离线自测（2026-11-11，本机 Python 3.9.6/OpenSSL 4.1.0）：证书 DER SHA-256 钉扎与 `protocol.cert_pin` 一致、不同证书钉扎不同、非法 PEM 拒绝；relay/agent 命令拼装与 `--cert-pin`/`--pairing-relay` 传递、非法端口/地址拒绝；配对文件解析与 6 位码、空/损坏文件拒绝；端口探测与等待、局域网 IPv4 探测；`--print-only` 不建目录/不启动进程；端口占用快速失败；真实回环启动后 SIGINT 退出码 130，relay 与 agent 均退出、端口释放、`quickstart.pids` 清理。
- `host_agent.py --pairing-relay` 回归：连接地址仍为 `127.0.0.1:1` 时，配对链接展示 `203.0.113.9:9443`，钉扎保持不变。
- `test_mdns.py` 20 项离线自测：TXT 必填键且不含 token、名称清洗/UTF-8 截断/非 ASCII 回退、固定 mDNS 查询与响应向量、压缩指针解析、系统 avahi/dns-sd 命令拼装、工具缺失/启动失败回退 Python 应答。
- `host_agent.py` 默认 mDNS 手动回环验证：macOS `dns-sd` 后端启动并记录 `mDNS 广播：测试主机（dns-sd...）`，SIGTERM 退出码 0；`--no-mdns` 只记录关闭日志，配对文件仍正常生成。

未验证：

- 真实 Android 设备与真实远程 sshd/DSH 的端到端；真实 Android 剪贴板自动读取（Android 10+ 仅前台可读、系统提示与厂商差异）；Android Keystore 在真机上的中继 token 存储；真实弱网/断线重连；中继公网部署、TLS 证书链/域名、运营商网络/CGNAT；多客户端并发/高可用/限流；真实二维码扫描；Ed25519；WebRTC/TURN。
- quickstart 的真实手机配对、真实剪贴板（pbcopy/xclip/wl-copy）与真实公网地址未验证；自测使用 `--no-clipboard` 和回环端口，不能替代设备/公网验收。
- 真实手机 mDNS 发现列表、真实 avahi/dns-sd 与路由器 AP 隔离/组播屏蔽、真实 `qrencode` 扫码未验证；自测用固定报文、假进程和 `--no-mdns`，不能替代同网段设备验收。
- 需要独立 Android QA 提供设备、APK、SHA 和实际步骤；需要用户提供一台可访问的中继主机或明确的中继地址后，才能做真实公网验收。
