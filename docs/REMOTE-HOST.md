# 手机连接电脑

在豆芽的首次设置、新对话空白页或侧栏工作台点「连接电脑」。手机可以暂时跳过 Linux 环境和助手安装。正在使用 SSH 连接时，入口会显示「远程主机」。

| 你要做什么 | 手机端入口 | 电脑端准备 |
| --- | --- | --- |
| 在电脑上运行命令或选择已安装的官方 CLI | 输入电脑地址，或点查找电脑 | 开启 SSH。终端需要支持 PTY，运行助手还需要兼容的 Node.js 和 CLI |
| 打开同一局域网中 DSH Go 电脑版的 DSH | 扫码连接电脑 | 打开「设备 → 连接手机」 |
| 从外网打开 DSH Remote | 扫码连接电脑 | 在已设置好的 DSH Remote 上生成配对码 |
| 管理自己的 DSH 服务或使用 SSH 中继 | 高级连接 | 见[服务与中继](REMOTE-CONNECT.md) |

## 通过 SSH 连接

1. 手机和电脑连到同一 Wi-Fi。电脑应允许当前用户远程登录。若使用可信的跨网连接，请使用手机可访问的电脑地址。
2. 点「输入电脑地址」。可以粘贴 `ssh 用户名@Mac.local` 或 `ssh -p 2200 mei@192.168.1.20`，也可以只填地址和用户名。默认端口为 22。IPv6 指定端口时用 `[2001:db8::1]:2200`。手机只提取登录字段，不执行粘贴的命令。点用户名右侧的「修改」可保留地址和端口。
3. 选择密码或私钥，点「连接」。请求在等待网络或指纹确认时可以取消。认证失败可以就地修改后重试。
4. 首次连接时在电脑本机核对 SSH 主机公钥的 SHA256 指纹。找不到完全匹配的值时取消。确认后才向电脑提交登录凭据。以后指纹变化会阻止连接，请先在电脑上排查。
5. 连接成功后返回原生聊天。在工作台打开「电脑终端」，或选择要在电脑上使用的助手。手机账号、API Key、文件和浏览器权限不会随连接转交电脑。
6. 再次进入「远程主机」可断开，之后可以点「连接上次的电脑」。要停止托管服务，请在断开前单独点「停止托管 DSH」。

### 在哪里查地址

- **Mac** 在「系统设置 → 通用 → 共享 → 远程登录」检查允许登录的用户。将这里给出的 ssh 命令粘贴到手机。参见 [Apple 使用说明](https://support.apple.com/zh-cn/guide/mac-help/mchlp1066/mac)。
- **Linux** 在电脑终端运行 `whoami` 查看用户名，运行 `hostname -I` 查看可选的局域网地址。确认 SSH 服务已经运行。
- **Windows** 需要启用 [OpenSSH 服务器](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh_install_firstuse)。在命令提示符中用 `ipconfig` 查看 IPv4 地址，`echo %USERNAME%` 查看用户名。使用电脑账户的远程登录凭据。PowerShell 或 cmd 无法直接运行豆芽的助手启动脚本。需要助手时，连接提供 POSIX Shell 和 Node.js 的 Linux 主机或 WSL 内的 SSH 服务。Windows 实机兼容性待验证。

「查找电脑」使用局域网的服务公告。Android 13 及以上在需要时申请附近设备权限。电脑没有发送 SSH 公告、路由器屏蔽组播或手机拒绝权限时，仍能手动输入地址。列表里的名称和地址仅供选择，无法证明对方身份。

### 如何核对指纹

在 Mac 或 Linux 的电脑终端执行以下只读命令。输出的多行对应不同的主机公钥。

```sh
for key in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf "$key"; done
```

Windows 可以在 PowerShell 查看[默认主机密钥目录](https://learn.microsoft.com/en-us/windows-server/administration/openssh/openssh-server-configuration)中的公钥。

```powershell
Get-ChildItem "$env:ProgramData\ssh\ssh_host_*_key.pub" | ForEach-Object { ssh-keygen -lf $_.FullName }
```

如果电脑改过密钥位置，请在实际位置用 [ssh-keygen -lf](https://man.openbsd.org/ssh-keygen) 查看对应的公钥。请勿将私钥、密码或配对链接发给其他人。

## 通过配对码连接

「扫码连接电脑」可打开相机、从图片识别或粘贴配对链接。识别在本机完成。只有用户确认后才发起配对。

- **DSH Go 电脑版** 在同一局域网内进入「设备 → 连接手机」，手机扫码后核对电脑名称、地址和公钥指纹。点「配对并打开电脑上的 DSH」。已配对的电脑以后可直接选择。码过期时在电脑上换一个。电脑仅启用其他助手、没有 DSH 服务时，请改用普通 SSH。
- **DSH Remote** 确认服务器地址，核对电脑身份，在电脑上输入手机显示的一次性码。之后从已配对列表点「连接」。
- **自建 SSH 中继** 比对电脑和手机的 6 位码，完成 SSH 登录。只有点击粘贴时才读取剪贴板。服务器证书、配对码、SSH 主机指纹各自单独核对。

DSH Go 桌面码目前只支持局域网内的私有 IPv4 地址。电脑有多个网卡时优先连接与手机同网段的地址，开始配对后不会向第二个地址重发配对码。需要跨网连接时选择 DSH Remote、已有的 SSH 中继或可信的专用网络。

两个桌面配对入口在本版提供原生 DSH 对话。需要 Shell 或其他电脑助手时选 SSH。使用「忘记」会清除手机的配对信息。要撤销电脑上的授权，还需要在电脑端移除手机。

## 连接后

电脑终端按当前登录用户运行，支持多个窗口。退出页面时会提示关闭本页所有 SSH 终端，运行中的命令可能中断。短暂切到后台时可以恢复同一窗口的显示。真正断线后需手动连接，之前的输入不会重发。电脑端长期任务请先使用适合自己的会话管理方式。

新的 SSH 连接完成身份核对、认证和必要的服务检查后才接替旧连接。拨号被取消或失败时，仍可用的旧连接会保留。切换成功可能中断旧连接上的任务。不同主机、用户名和主机指纹对应不同历史。已保存的登录信息通过 Android Keystore 保护，凭据不会进入项目导出。删除命名连接只清理由该条记录保存的活动配置副本。

## 故障排查

| 现象 | 先检查 |
| --- | --- |
| 列表里找不到电脑 | 手动输入电脑地址。确认手机和电脑可互访，访客 Wi-Fi 有时会隔离设备 |
| 连接超时或拒绝 | 地址、端口、SSH 服务和防火墙。无需为了同网连接开放公网端口 |
| 用户认证失败 | 电脑登录用户名、密码或私钥，账号是否获准使用 SSH |
| 能开终端，助手不可用 | 在电脑账号下检查 Node.js、官方 CLI 及该工具自己的授权 |
| 扫码后提示 DSH 未就绪 | 核对电脑的 DSH 服务。只用终端或其他 CLI 可选「输入电脑地址」 |

实现入口包括 [SSH 地址解析](../app/src/main/kotlin/com/tanuki/runtime/ComputerTarget.kt)、[连接控制器](../app/src/main/kotlin/com/tanuki/runtime/RemoteHostController.kt)、[终端连接](../app/src/main/kotlin/com/tanuki/tools/ToolsBridge.kt)、[扫码与桌面配对](../app/src/main/kotlin/com/tanuki/relay)以及[验证记录](TEST-REPORT.md)。手机通过原生界面使用远端接口，不显示 DSH 网页。
