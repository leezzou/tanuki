# 免安装桌面附件的构建和验收

## 构建

先在同版公开源码中生成原有的 `douya-host.zip`。它仍是便携源码版，供已安装 Node.js 的用户使用。不要从旧版附件或本机整个服务目录拼接新包。准备 Python 3.9 或更高版本，包含标准库 lzma、ssl 和 zlib。

```bash
python3 scripts/package-desktop-host.py \
  --kit "$RELEASE_DIR/douya-host.zip" \
  --output "$RELEASE_DIR" --cache "$CACHE_DIR" --platform all
```

单平台可用 `macos-arm64`、`macos-x64`、`windows-arm64`、`windows-x64`、`linux-arm64`、`linux-x64`。首次会向 nodejs.org 请求已锁定的清单、签名文件和指定平台压缩包。当前六份官方压缩包共 243,136,087 字节，单份不足 55 MB。同一版本复用专用缓存并重新校验。缓存齐全后可加 `--offline` 完全离线运行。缓存异常时先单独移走损坏文件再重试。

输出名为 `douya-host-<平台>-<架构>.zip`。沿用源码包的发布文件清单，校验源码项与本次工作树逐字节一致。发布工具根据实际版本和渠道另行生成 `host-service/release.json`。确认其版本、渠道和格式后原样复制到六个系统包，再替换启动入口、加入包内运行时与来源说明。脚本不执行目标平台的 Node，不启动服务。打包只流式复制选定的普通文件，不执行上游包脚本，不重写二进制。每个 ZIP 固定排序依据、时间戳和 Unix 权限。可在相同 Python 与 zlib 环境中，用第二个空输出目录重建并比较 SHA-256。请将六个最终 ZIP 的摘要纳入发布清单，下载者应先核对外部摘要。

## 来源和版本更新

[Node.js 24.24.0 LTS](https://nodejs.org/en/blog/release/v24.24.0) 提供六个目标的官方归档与 npm 11.21.3。[平台要求](https://github.com/nodejs/node/blob/v24.24.0/BUILDING.md#platform-list)和[发布密钥](https://github.com/nodejs/release-keys)以官方记录为准。更新时先在隔离目录依据官方密钥核验 `https://nodejs.org/dist/v24.24.0/SHASUMS256.txt.asc` 签名、正文和签名者指纹。核对六个归档的包名、原始字节数和摘要，再从每个已验证归档单独计算 Node 可执行文件摘要。将结果、两个清单文件摘要、签名者和版本一起更新到 `node-lock.json`，同步使用指南和测试。不要仅凭更新接口自动替换固定值。

例行打包逐项比对固定 SHA-256、签名正文和归档内容。它依靠维护者更新锁文件时完成的签名验证，不会自行安装 GnuPG。Windows 和 Unix 采用官方包各自的 npm 目录布局，以便维护功能定位同一份 `npm-cli.js`。Linux 仅保留 `terminal-install.cjs` 以及当前 [node-pty](https://github.com/microsoft/node-pty/blob/v1.1.0/src/unix/pty.cc) 和 [node-addon-api](https://github.com/nodejs/node-addon-api/blob/v7.1.1/napi.h) 所需的 Node-API 头文件。以后升级终端组件要同步复查包含关系，并用 Linux 真机或 CI 的真实 PTY 用例重新验证。

## host-platform 集成

```bash
python3 host-service/test/portable_package_test.py
python3 host-service/ci/portable.py "$RELEASE_DIR"/douya-host-*.zip
python3 host-service/ci/portable.py --run "$RELEASE_DIR/douya-host-$TARGET.zip"
```

第一行需要检出打包脚本。第二行可在单个构建任务中完成六包的结构、架构、权限、锁文件和逐文件完整性检查。第三行只对本机刚构建并已核验的对应平台包运行，不能用于未知来源的 ZIP。可将该包作为临时制品交给现有 host-platform 的原生跑机。只做运行验收时检出 `host-service` 即可。Windows PowerShell 使用 `python host-service/ci/portable.py --run "$env:HOST_ZIP"`。

`--run` 创建带空格和中文的全新临时目录，使用无系统 Node 的 PATH，验证 Node、npm 和启动帮助。Unix 需要普通用户和系统 OpenSSL，另在 PTY 内验证直接打开、回车退出、合成助手发现、本机确认、固定回环上的 TLS 证书与指纹、仅聊天配对、撤销、关闭和释放端口。合成助手只响应版本查询，不调用真实模型。Windows 这里仅验证运行时和启动帮助，交互式配对仍需标准用户手测。继续保留现有三平台官方 CLI 和原生终端验收，不能用静态或合成结果代替。未在对应系统上执行的项目标明未验收。
