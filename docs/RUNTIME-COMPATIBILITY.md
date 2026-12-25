# Android / Ubuntu 运行兼容性

## 当前运行方式

Android ARM64 通过应用内监护程序启动客体，普通工作区按实测选择 tawcroot、Direct 或 PRoot。主动检测并授权后，兼容设备可以使用内置 DroidSpaces 或 chroot。选择手动方式后，失效时请回到「设置 → 运行环境」确认。执行路径和能力分别见[启动](RUNTIME-LAUNCH.md)、[特权环境](ROOT-RUNTIME.md)和[测试记录](TEST-REPORT.md)。

首次安装仅准备 Ubuntu 和开发工具。官方 DSH 以及其他 CLI 均按需安装。豆芽使用原生聊天界面，DSH 运行时的回环连接只用于访问它的接口。文件管理器、独立浏览器、账号、应用更新及连接电脑无需 DSH。

| 项目 | 当前实现/边界 |
|---|---|
| SDK/ABI | minSdk26、compileSdk36、modern 和 compat 均为 targetSdk28、arm64-v8a。0.1.22 及更早的 modern 为 targetSdk34 |
| 历史运行环境 | Android14/API34 ARM64模拟器、SELinux Enforcing；未覆盖全部内核/真机 |
| 原生构建 | NDK `27.2.12479018`、Android26 Bionic工具链；源码与补丁固定来源 |
| 初始客体 | Ubuntu Base24.04.5 ARM64、glibc2.39；不启动客体内核/systemd/桌面 |
| 初始工具 | Node.js、npm、Python、pip、venv、Git、curl、编译工具和豆芽 Bridge。安装 DSH 时解析官方 `@deepseek-ai/dsh@latest` |
| DSH | 正常 `web --no-open --host 127.0.0.1 --port 0`；安全模式 `rescue [--from-default-profile web]` + 独立最小 HOME/DSH_HOME；只采信官方就绪日志中的精确origin |
| 认证 | 官方启动token→HTTP重定向→签名Cookie，不禁用认证或复制给独立浏览器 |

## 早期版本的验证范围

当时已发布 0.1.9/code11（`v0.1.9` tag 为 `5c680b9`，Pre-release）；**0.1.9 没有随版本记录完整设备测试**。0.1.11/code13 为当时的发布候选（基线 `main=1f7222d0e4ac`，#40 合并后 rebase），目标 push/tag/Pre-release 上传；0.1.10/code12 为历史本地候选，未发布。构建和已测/未测以 [TEST-REPORT](TEST-REPORT.md) 为准，历史数字不当作 0.1.9/0.1.10 已通过。PRoot 依赖 ptrace 与宿主内核，Ubuntu 内模拟 root 不等于 Android Root。

## 早期 DSH 网页的 WebView 要求

此节保留原网页的兼容性记录。当前原生聊天无需这些网页特性。

正常官方页面要求 Chromium123+，并通过离线页实际检测 CSS `subgrid`、`light-dark()`；AndroidX WebKit 升级不等于系统内核升级。优先使用设备厂商/Google Play 的正式 WebView 更新渠道，App 不自动替换用户 provider。历史模拟器使用WebView159，不代表用户手机已更新。

对固定旧 DSH 的 `Promise.withResolvers` / `AbortSignal.any` 补充仅限精确管理origin和受支持版本，不伪造CSS检测、不修改官方npm包；不能把两个JS补充当作完整兼容。WebView必须使用 `MATCH_PARENT` 布局，不能由 `wrap_content` 引发零高度视口。全屏复用当前WebView，改变绘制/进程策略后需实际像素验证。

## 必须保留的实现决策

- Android宿主不直接创建rootfs硬链接。安全解包先准备文件/链接记录，再由PRoot重建；未完成启动验证不写环境就绪标记。
- PRoot link2symlink 的内容存入持久 `link-store`，不跟随DSH临时staging删除；统计/导出/快照校验真实内容。已经丢失的旧内容不能凭空恢复。
- `/tmp` 单独绑定私有 `guest-tmp`，`/dev/shm` 为磁盘目录映射，不具备真正tmpfs语义。
- 子进程创建使用常驻所有者线程，避免创建线程结束导致PDEATHSIG误杀；监督器处理管道退出竞态和后代回收，只终止本App记录且身份匹配的进程。
- rootfs受限权限恢复只作用于自有树，不遍历外部符号链接；apt/dpkg中断恢复不得关闭SELinux或杀死其他应用。
- 默认不安装推荐包/额外语言索引，按需补必需工具、保留版权许可；完整编译器/桌面由任务另行选择。
- bwrap/Landlock必须实际探测。无后端时官方 `workspace-write` 拒绝Shell是权限策略，不是简单的文件权限问题；用户自己决定是否在官方UI选择 `danger-full-access`。

不承诺任意Android版本、16KB page-size、HyperOS后台、桌面/特殊内核插件或任意APK编译能力。账号和 API Key 分配见[工作台](WORKBENCH.md)。代理服务器和合成数据的测试不能证明真实个人额度可用。安全和存储边界见 [SECURITY](SECURITY.md)、[设计](DESIGN.md)。

## 上游参考

- https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission
- https://developer.android.com/develop/ui/views/layout/webapps/webview
- https://developer.android.com/develop/background-work/services/fgs/service-types
- https://proot-me.github.io/
- https://github.com/termux/proot/tree/v5.1.107.101
- 所选官方npm包的已发布源码与README；固定来源/许可见 [THIRD_PARTY_NOTICES](../THIRD_PARTY_NOTICES)
