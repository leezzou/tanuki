# 豆芽电脑端免安装版

完整解压，保留同一文件夹内的全部文件。无需管理员权限，无需另装 Node.js，也不会修改系统 PATH。

| 系统 | 打开方式 |
|---|---|
| Windows x64 或 ARM64 | 使用本地目录，双击 `start.cmd`。使用系统 PowerShell 和 .NET。 |
| macOS 13.5 或更高 | Apple 芯片选 arm64，Intel 选 x64。打开 `start.command`。 |
| Linux x64 或 ARM64 | 在终端执行 `./start.sh`。文件管理器支持运行脚本时也可选择运行。需要 glibc 2.28 以上和 4.18 以上内核。 |

请使用仍受支持的系统。macOS 和 Linux 首次配对需要系统 OpenSSL。遇到系统安全提示请先核对下载来源和发布摘要，不要关闭安全检查。解压工具若未保留执行权限，请改用能保留 Unix 权限的工具重新解压。

拖入项目文件夹，核对助手与地址，输入 `p` 邀请手机。没有可用助手时按 `m`，按提示确认后才会下载专用助手。按 `q` 停止。文件传输和终端默认关闭，安装助手和启用终端均须在电脑上确认。Linux 终端组件按需编译，包内已有匹配的 Node 开发头文件，另需系统编译器。更多设置见 [使用指南](README.md)。

升级请先停止服务，将新版解压到新文件夹。使用同一系统账号并选择原项目，不要删除原来的豆芽数据目录。无需覆盖系统 Node 或现有助手。

## 运行时来源

附带 [Node.js 24.24.0 LTS](https://nodejs.org/en/blog/release/v24.24.0) 和该版本随附的 npm 11.21.3。来自 Node.js 官方压缩包，未更改二进制和 npm 文件。Linux 另含终端组件所需的 Node-API 头文件。未包含 Corepack、系统安装器或其他助手。平台与下载链接记录在 `runtime/origin.json`，官方摘要清单与签名保留在 `runtime/SHASUMS256.txt` 和 `runtime/SHASUMS256.txt.asc`，对应 [Node.js 官方发布密钥](https://github.com/nodejs/release-keys)。解压目录的 `SHA256SUMS` 可核对文件完整性。下载时应先核对发布页的压缩包摘要。

- Node.js 及随附组件许可见 `runtime/LICENSE`。
- npm 和依赖许可保留在 Windows 的 `runtime/node_modules/npm` 或其他系统的 `runtime/lib/node_modules/npm`，包括其 `LICENSE` 及各子目录中的许可文件。
- 豆芽及其他组件的许可与署名见 `LICENSE`、`THIRD_PARTY_NOTICES` 和 `scripts/douya-ssh.mjs`。
