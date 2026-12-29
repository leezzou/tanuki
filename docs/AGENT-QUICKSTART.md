# Agent 上手指南

用户原始目标、功能差距、每批验收和下一步见[长期功能清单](PRODUCT-ROADMAP.md)。

目标：只拿到源码 ZIP、不访问此前聊天或 `.build`，也能定位代码、构建、选择正确的测试入口，并继续维护交接。

当前工作方式见根目录 [AGENTS.md](../AGENTS.md) 开头的说明。先核对[当前状态](AGENT-STATE.md)和[交接机制](HANDOFFS.md)，再查需要的历史验证及发布流程。

## 1. 项目是什么

豆芽（命名空间为 `com.tanuki`）在 Android Kotlin 宿主中嵌入 Flutter 工作台、引导、设置、账号、扩展和对话，使用 Compose 承载高级配置、文件和浏览器。RuntimeBackend 管理私有 Ubuntu ARM64、Node 和开发工具。普通设备按兼容性与实测耗时选择 tawcroot、Direct 或 PRoot。已授权的 Root 设备另有 DroidSpaces 和 chroot。首次安装不包含 Agent，用户可以先登录或只开终端。普通 SSH 和内网电脑配对不需要手机环境。各方式的适用条件和兼容性自检见 [本机启动方式](RUNTIME-LAUNCH.md)。独立浏览器有自己的 profile、工具连接和系统悬浮窗。

数据与程序分开：`runtime`、`engines`、`userdata`、`workspaces`，模拟硬链接内容另存 `link-store`。升级/卸载组件和卸载 App 不是一回事。不要用清数据或旧快照“修复”用户问题。

## 2. 新机器前置条件

手机模型网关需要 Git、tar 和 Go 1.27.5。初次构建会获取 Magpie 固定提交和模块依赖，详见[模型网关重建](MODEL-GATEWAY.md#重建与验证)。

已验证宿主是 Apple Silicon macOS。当前 `runtime/build-native-runtime.sh` 固定 Darwin NDK 工具链目录，`prepare-build-tools.sh` 下载 macOS ARM64 JDK；**不承诺 Linux/Windows 无修改可用**。Intel Mac 使用已有合适 JDK17并验证 NDK；其他系统须先移植宿主工具链路径，不能将 Android ARM64 运行验证当作宿主跨平台验证。

需要：

- 完整 JDK17，含 `jlink`；Gradle8.13 Wrapper、AGP8.13.2、Kotlin2.3.10及同版Compose编译插件由项目配置。Compose BOM2026.02.00 对齐 UI1.10.3/Material3 1.4.0，液态导航使用 Backdrop1.0.6。
- Android SDK：platform-tools、platforms/android-36、build-tools/35.0.0、cmdline-tools/latest；发布签名脚本仍需保留 build-tools/34.0.0。compileSdk36、minSdk26，仅保留 modern 构建，使用 targetSdk28，已有 SDK34 不必删除。
- NDK `27.2.12479018`、Git、GNU make、patch、curl、Python3。原生脚本不需要 CMake。
- [Flutter SDK 归档](https://docs.flutter.dev/install/archive) 中的 **3.50.4 stable**，使用随附的 Dart 3.14.4。Android 端依赖同一引擎的 Flutter embedding 与 ARM64 运行库。不要单独升级 Dart 或替换 Gradle 中的 `engineRevision`。
- 首次构建需要访问 Gradle/Maven、Flutter 官方存储、pub.dev、固定 GitHub PRoot 和 tawcroot 提交与官方 talloc 来源。打包的原生对应源码不等于自动离线构建，缓存齐全后才尝试 `--offline`。
- 设备测试需要 Android ARM64；当前完整回归环境是 API34、WebView159。x86 Android模拟器不能运行本项目的ARM64 Ubuntu链；管理页至少Chromium123+并通过实际CSS能力检测。

不要照搬前任绝对路径，也不要重装全局 SDK/Java 或清空 AVD。已有工具优先复用。

```bash
cd <解压后的工程目录>
export ANDROID_SDK_ROOT="<现有 SDK 路径>"
export TANUKI_JDK="<完整 JDK17 的 home>"  # Mac通常是 .../Contents/Home
export FLUTTER_ROOT="<Flutter 3.50.4 SDK 目录的绝对路径>"  # 该目录下应有 bin/flutter
printf 'sdk.dir=%s\n' "$ANDROID_SDK_ROOT" > local.properties

# 没有完整JDK、且宿主是Apple Silicon Mac，才用项目下载器：
# unset TANUKI_JDK
# bash scripts/prepare-build-tools.sh
# 它不会覆盖已有local.properties；复用工程时要自行确认SDK路径。
```

若未设置 `FLUTTER_ROOT`，Gradle 和工作区脚本都会使用工程下的 `.build/rewrite/flutter`。源码包包含 `flutter_ui/lib/`、`flutter_ui/test/`、`pubspec.yaml`、`pubspec.lock`，不包含 SDK、`local.properties`、`.build`、`.dart_tool` 或 `build` 目录。

Apple Silicon 可按以下命令下载 [macOS 官方归档](https://storage.googleapis.com/flutter_infra_release/releases/releases_macos.json) 到新临时目录。如果已有正确版本，直接复用即可。

```bash
sdk_parent="$(mktemp -d)"
export FLUTTER_ROOT="$sdk_parent/flutter"
(
  set -eu
  cd "$sdk_parent"
  curl --proto '=https' --proto-redir '=https' -fSL --retry 3 \
    https://storage.googleapis.com/flutter_infra_release/releases/stable/macos/flutter_macos_arm64_3.50.4-stable.zip \
    -o flutter.zip
  echo '1a2b7f8d79929ac65234d9e779f88be6f7ef94b1244abd694637c371ed72f8ed  flutter.zip' | shasum -a 256 -c -
  unzip -q flutter.zip
  "$FLUTTER_ROOT/bin/flutter" precache --android
)
```

## 3. 第一次构建（不操作设备）

日常改动先跑相关回归。Kotlin 使用 Gradle 的 <code>:app:testModernDebugUnitTest --tests '完整测试类名'</code>，Flutter 在 flutter_ui 中指定受影响的 test 文件，电脑端和桥接用 Node 指定对应测试文件。只改文字或工作流触发条件时检查差异、引用和对应脚本即可。避免反复对同一输入使用 <code>--rerun</code>。需要设备复现时才构建并安装调试与仪器包。用户数据、授权、运行后端、跨设备会话和升级等变更保留对应端到端验证。

GitHub 在面向 main 的 PR 上验证候选，合入后验证 main 的实际提交。电脑端变化另测 Windows、macOS 和 Linux。功能分支推送及版本标签不重复触发相同构建。等待 CI 时可在独立工作目录继续开发，合并前复查对应提交和检查结果。下方完整检查命令供跨模块验证和排障使用。

无需JDK/SDK的宿主流程自测：`python3 scripts/test-check-handoff.py`（交接三模式）、`python3 scripts/test-agent-workflow.py`、发布清单/版本回归 `python3 scripts/test-app-release.py`；上传过滤/脱敏回归为 `python3 scripts/test-publication.py`，合并前门禁离线回归为 `python3 scripts/test-development-gates.py`，发布前按 [上传检查](PUBLICATION.md) 检查候选文件。它只在临时目录使用模拟ADB/Gradle/gh/ao，验证交接过期检测、默认不操作设备、包名/target保护、失败/跳过/中断判定和门禁拒绝边界，不代表Android产品测试。

```bash
python3 scripts/check-handoff.py --pr          # 普通 PR 交接检查
python3 scripts/check-handoff.py --release     # 仅集成/发布前：严格核对共享状态
bash scripts/verify-workspace.sh
```

默认先执行 `bash scripts/verify-flutter.sh`，再构建独立 `.workspacecheck` 的 app/test APK，运行 JVM 测试和 lint。不会安装 APK、启动应用或读取设备数据。

只检查对话界面时可从项目根目录单独运行 `bash scripts/verify-flutter.sh`。它校验 Flutter 版本、提交、Dart 版本以及引擎与 Gradle 的一致性，随后在 `flutter_ui/` 中依次执行以下命令。依赖锁缺失、内容变化或本地存在 `pubspec_overrides.yaml` 都会使检查失败。详见 [Dart 锁文件校验](https://dart.dev/tools/pub/cmd/pub-get#enforce-lockfile)。

```bash
"$FLUTTER_ROOT/bin/flutter" pub get --enforce-lockfile
"$FLUTTER_ROOT/bin/dart" format --output=none --set-exit-if-changed lib test
"$FLUTTER_ROOT/bin/flutter" analyze --no-pub
"$FLUTTER_ROOT/bin/flutter" test --no-pub
```

CI 的两个作业通过 [同一安装脚本](../scripts/ci-flutter-sdk.sh) 获取固定 SHA-256 的 [Linux x64 官方 SDK](https://storage.googleapis.com/flutter_infra_release/releases/releases_linux.json)，脚本检查作业同时负责主机版 Magpie 合成测试和 Flutter 验证。另一台执行器独立构建 Android 版 Magpie 和 Flutter 资源，编译 APK 并检查 JVM 和 lint。两边验证都须通过。Linux 作业仍跳过依赖 macOS 的 `buildNativeRuntime`，无法据此验收 Ubuntu 启动和实际通话。不要同时从同一目录手动运行 Flutter 和 Gradle 的聊天模块构建。

对应的 Android 构建命令如下。

```bash
source scripts/env.sh
./gradlew -PtestBuildType=debug -I scripts/workspace-verification.init.gradle \
  :app:assembleModernDebug :app:assembleModernDebugAndroidTest \
  :app:testModernDebugUnitTest :app:lintModernDebug
```

输出：

- App：`app/build/outputs/apk/modern/debug/app-modern-debug.apk`
- Tests：`app/build/outputs/apk/androidTest/modern/debug/app-modern-debug-androidTest.apk`
- JVM报告：`app/build/test-results/testModernDebugUnitTest/`
- lint：`app/build/reports/lint-results-modernDebug.html`

**包名不能从输出文件名推断。**上面的init脚本生成 `com.tanuki.modern.workspacecheck`；不传init脚本则是旧标准 `.modern`，但输出路径相同。默认 `androidTest` 目标为probe，debug测试必须有 `-PtestBuildType=debug`。不要并行跑两种构建。

`scripts/build-debug.sh`、`scripts/install-and-launch.sh` 是标准包历史入口，后者硬编码启动 `.modern`；不要用它给当前用户保留的 `.workspacecheck` 安装/启动。非debuggable probe与正式release测试也不是此回归脚本的范围。

## 4. 设备验证（模拟器已获许可，真机另行确认）

用[专门的合成测试数据](TEST-REPORT.md)验证多主机任务。无 DSH 的测试只安装基础环境与目标 CLI。装有 DSH 的专用套件单独运行。任务中心仪器测试使用预览调试包 com.tanuki.modern.rewrite.workspacecheck，在授权了系统通知且没有在途任务的专用模拟器上运行 com.tanuki.tasks.TaskCenterDeviceTest，参数 taskTest 为 isolated。该测试会启动前台服务和发出真实通知。电脑服务的归档、审批、助手维护分别见 host-service/test，SSH 渠道使用 node --test scripts/test-ssh-channel.mjs。

用户已允许用模拟器测试代码，**每台开发机优先复用同一个现有测试 ARM64 AVD，不得每任 Agent 都新建**。先列出现有 AVD、确认数据可测且无安装/真实任务；本开发机沿用 `Pixel_7_API_34_arm64`。记录启动后的明确 serial，不必反复询问是否可启动；只有没有可用测试 AVD 时才新建。不得 wipe、恢复旧快照、清空已有安装或覆盖未确认数据的 AVD。真机与真实账号仍需另外授权；模拟器结果不等于真机验收。首次专用 AVD 未装运行环境时，可先运行不依赖 Ubuntu/Node/DSH 的合成 WebView/浏览器/更新安全测试，环境相关用例仍需满足下列前置条件。

先查看设备并确认是允许测试的数据集：

```bash
source scripts/env.sh
"$TANUKI_ADB" devices -l
```

在专用测试安装中先通过App四步安装 Ubuntu → Node → 基础工具 → DSH；停止DSH并确认没有apt/dpkg/下载/真实任务运行。测试可能改变该安装的环境包、设置、浏览器授权和合成文件，**不能对真实账号/项目的数据直接运行**。首次没有环境时，依赖环境的测试可能跳过；跳过不是完整通过。

```bash
bash scripts/verify-workspace.sh \
  --run-device-tests --confirm-test-data --device <明确选定的 ARM64 序列号>
```

脚本先检查交接、构建、用SDK `apkanalyzer`核验app/test包名和instrumentation target，再 `install -r` 两个APK并执行固定14类回归。不卸载、不 `pm clear`、不重置系统、不自动切换DSH权限。设备参数和确认缺一就拒绝；只传设备而未开启设备测试也会拒绝。

历史记录：14 类回归上次为 54 项（具体条目随开发可变化），约 5 分钟，调用工具建议预留至少 900 秒，环境首次补包还需网络时间；该数字未在本轮复跑。脚本不会给测试强加短超时。ADB返回0不代表JUnit成功，脚本检查最终OK、逐项完成以及失败/跳过/中断；本地完整日志在 `.build/logs/workspace-regression-*.txt`，不直接公开。

手机文件客户端宿主回归单独运行 `node scripts/test-phone-client.mjs`；0.1.7 视频/手机文件的历史目标设备集合见 [TEST-REPORT](TEST-REPORT.md)，0.1.8 没有随版本记录设备测试。`PhoneFileGuestClientTest` 只允许已有Ubuntu/Node且无真实任务的测试安装，不自动下载环境；本机环境缺失时明确记未运行。

它不是所有Android测试类的自动全选器：组件替换、冷安装、真实guest工具、更新矩阵、真机和模型等测试另有前置条件。执行前读对应测试与 [TEST-REPORT](TEST-REPORT.md)，不能把本脚本通过等同于全部功能验收。

## 5. 模块地图

| 责任 | 主要文件（相对工程根） |
|---|---|
| App/页面编排 | `app/src/main/kotlin/com/tanuki/TanukiApp.kt`、`MainActivity.kt`、`ui/TanukiUi.kt` |
| Flutter 对话、通话与测试 | `flutter_ui/lib/`、`flutter_ui/test/`、`app/src/main/kotlin/com/tanuki/chat/`、`scripts/verify-flutter.sh` |
| 安装状态/操作互斥/恢复 | `app/src/main/kotlin/com/tanuki/runtime/RuntimeManager.kt`、`State.kt`、`RuntimeComponents.kt` |
| Ubuntu工具 | `app/src/main/kotlin/com/tanuki/runtime/RuntimeRequirements.kt`（PROFILE变更需要使旧缓存失效） |
| 子进程/日志 | `app/src/main/kotlin/com/tanuki/runtime/Launcher.kt`（含EventLog）、`RuntimeService.kt` |
| 下载/选源/进度 | `app/src/main/kotlin/com/tanuki/download/Downloader.kt`、`runtime/SourceSpeedTester.kt`、`runtime/OperationProgress.kt` |
| Node/npm/DSH依赖 | `app/src/main/kotlin/com/tanuki/runtime/NpmPackageDownloads.kt`、`NpmDownloadProgress.kt` |
| DSH 原生协议与聊天 | `app/src/main/kotlin/com/tanuki/web/DshNativeApi.kt`、`chat/ChatSurface.kt`、`flutter_ui/lib/main.dart` |
| 独立浏览器/工具RPC | `app/src/main/kotlin/com/tanuki/browser/AgentBrowserController.kt`、`BrowserIntegration.kt`、`BrowserLibrary.kt` |
| 系统悬浮窗/后台 | `app/src/main/kotlin/com/tanuki/browser/BrowserService.kt`、`BrowserOverlayWindow.kt`、`BrowserOverlayGeometry.kt` |
| 文件/存储权限/阅读器 | `app/src/main/kotlin/com/tanuki/storage/WorkspaceFileManager.kt`、`FileTypeCatalog.kt`（扩展名/MIME 分类）、`storage/docx/`（DOCX 原生解析，见 [DOCX-PREVIEW](DOCX-PREVIEW.md)）、`XlsxWorkbook.kt`、`XlsxValueFormatter.kt`、`PhoneStorageAccess.kt`、`TextFileReader.kt`、`TextPageLayout.kt`（行号/截断策略）、`WorkspaceStorage.kt`、`L2sStore.kt`；界面见 `app/src/main/kotlin/com/tanuki/ui/WorkspaceFilesPage.kt`、`WorkspaceFileViewer.kt`、`WorkspacePdfPreview.kt`、`WorkspaceDocxPreview.kt`、`WorkspaceXlsxPreview.kt`、`XlsxPreviewPolicy.kt`、`ZoomableContent.kt` |
| DSH手机文件工具/权限 | `app/src/main/kotlin/com/tanuki/storage/PhoneFileAccess.kt`、`PhoneFileService.kt`、`PhoneFileIntegration.kt`；客户端/Skill见 `app/src/main/assets/phone/` |
| 视频封面/播放控制 | `app/src/main/kotlin/com/tanuki/ui/WorkspaceVideoPlayer.kt`、`VideoPlaybackPolicy.kt`；全屏外壳见 `TanukiUi.kt` |
| 快照/安全解包/DSH 更新 | `app/src/main/kotlin/com/tanuki/storage/DataSnapshots.kt`、`SafeTar.kt`、`update/UpdateManager.kt` |
| 豆芽 APK 更新/版本打包 | `app/src/main/kotlin/com/tanuki/update/ApplicationUpdateManager.kt`、`AppReleaseManifest.kt`、`AppUpdatePolicy.kt`、`scripts/prepare-app-release.py`；见 [应用内更新](APP-UPDATES.md) / [发布](RELEASE.md) |
| Android原生启动链 | `app/src/main/cpp/supervisor.c`、`runtime/build-native-runtime.sh`、`runtime/build-tawcroot.py`、`runtime/patches/proot-exitkill.patch` |
| AI浏览器客户端/Skill | `app/src/main/assets/browser/tanuki-browser.mjs`、`app/src/main/assets/browser/SKILL.md`；RPC/控制面契约见 [接口契约](INTERFACES.md) |
| 测试 | `app/src/test/kotlin/com/tanuki/`、`app/src/androidTest/kotlin/com/tanuki/` |

表中同一单元内省略目录的文件均与该单元第一个文件同目录。改动前核对实际定义，尤其不要误找不存在的 `runtime/EventLog.kt` 或把管理WebView与独立浏览器混为一谈。

## 6. 常见陷阱与决策

- `AtomicFile` 首写在 `.new`，不能只对base路径chmod；连接发布已用输出fd `fchmod`。
- PRoot模拟硬链接必须保留持久 `link-store`，不能把新写的用户数据藏进随后删除的staging。
- `RuntimeManager.deleteTree` 已处理自有rootfs的000目录恢复；不能把修复扩成遍历/修改外部符号链接目标。
- 浏览器默认授权、用户收回的规则来自用户最后选择；连接capability不等于已经证明的DSH模型/会话身份。
- `pauseTimers()`是进程级；会影响DSH/后台AI。整图flag也是进程级且无disable；不能“截图前开、截图后关”。不要退回 `draw(Canvas)` 裁小窗冒充整页。
- `workspace-write` 无可用bwrap/Landlock时拒绝shell是官方策略，不是Android缺“文件权限”；不替用户改 `danger-full-access`。
- 子资源重定向/私网拦截不是完整SSRF隔离；现有安全边界详见 [SECURITY](SECURITY.md)。

## 7. 完成与交付

当前已发布 **0.1.9/code11** 为 Pre-release（`v0.1.9` tag=`5c680b9`）；**0.1.11/code13** 为当前发布候选，准备基线 `main=1f7222d0e4ac`（#40 合并后 rebase），包含 0.1.9 之后的交接机制、文件查看器、复制稳定性、远程中继、原生会话管理、原生审批/工具、输入附件、DSH 版本卸载等。0.1.10/code12 为历史本地候选，未发布。本轮完整 JVM/lint/候选 APK 结果见 [测试现状](TEST-REPORT.md)；设备 QA 仍未执行，0.1.7/0.1.8/0.1.9 历史证据不能混算成 0.1.11 已通过设备验收。

1. 完成本次交接记录，诚实写明实际验证及未测范围。普通 PR **不修改 `AGENT-STATE.md` / `CURRENT.json`**；每次 Git 提交/推送前按 [上传检查](PUBLICATION.md) 先归档必要结论、清理本次确认过期的记录并修复引用；当前记录、模板和仍需使用的验证/未完成记录保留。
2. `python3 scripts/check-handoff.py --pr --record docs/handoffs/<本次记录>.md`。集成维护方在批量合并后更新状态，再运行 `--integrate` 与 `--release`；普通 PR 不运行写印章的命令。
3. `python3 scripts/check-publication.py --git` 检查实际Git候选；`python3 scripts/package-source.py` 生成 `artifacts/sources/` 下的源码包，再检查ZIP内容、嵌套附件与 `artifacts/SOURCE-SHA256SUMS`。
4. APK有变化才更新其交付副本/校验并核对包名、签名和安装目标。仅文档/宿主脚本变化，不声称业务APK已重编译或设备测试全套重跑。
5. 产物分类见 [取包说明](ARTIFACTS.md)：有效发布只在 `artifacts/releases/<版本>/`，源码准备区为 `artifacts/sources/`，旧包归入 `artifacts/archive/`，不要在根目录散放旧 APK/ZIP。
6. 最终答复给清楚的产物路径、完成项、暂停/阻塞项和下一步，不留下只存在聊天里的必要信息。

本轮发布分支为 `ao/handoff-conflicts/release-0.1.11`，准备基线为 `origin/main=1f7222d0e4ac`；只改版本号、发布文档、交接与印章，不改产品功能代码/协议。#40 合并后 rebase 到新 main，再统一 commit/push、创建 tag v0.1.11 与 Pre-release 上传；未获最终授权前不合并、不发布。
