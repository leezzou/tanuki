# 豆芽 Linux 运行环境核对

2026-12-29 17:37–17:45（北京时间）核对公开仓库 main HEAD。豆芽 0.1.61 合并提交 `587d9602c2d4e98d4f3e9d67403623a9dcd327ef` 与审查基线 `709fa1fc188e6a3a49287a0551767c7382eff4d4` 在所查运行核心与基准记录上相同。0.1.62 检查快照与 0.1.61 的 runtime 和 cpp 目录仅 `DshCookieIsolation.kt` 有差异。仅核对源码与公开测试记录，未执行新测试。

## 来源与版本

| 项目 | 实际版本和许可 | 与已有副本的关系 |
|---|---|---|
| [DroidSpaces](https://github.com/KDJCPM/Droidspaces-OSS/tree/2ac9f5af650ae20149d9d46606526d5b003ca626/src) | `src/include/droidspace.h:68` 6.6.0，核心 GPL-3.0-or-later | 副本与豆芽内置改写基线均为 2ac9f5a |
| [Trierarch](https://github.com/Beauty114514/trierarch-app/tree/b2a4c564d1217475d7900e378f7ba02615ce8b0f/app/src/main/java/app/trierarch) | `app/build.gradle.kts:394–395` 0.6.1 (12)，NOTICE 指定 GPL-3.0，独立 PRoot 为 GPL-2.0-only | 副本同步。构建引用另一仓库 [trierarch-packages](https://github.com/Beauty114514/trierarch-packages/tree/a0015e42529727170ed69387de105ff9d759c5c6/native/src)，此处核对其 main（GPL-3.0），不能据此断定已发 APK 的原生提交 |
| [DSH Go](https://github.com/ccch1mneyyy/dsh-Go/tree/8d197d8a9f0f77bdcaf953cc5c05e514425a1032/app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime) | `app/pubspec.yaml` 2.3.3+1，AGPL-3.0，独立 tawc 为 MIT | 副本 9a2c6fe 落后，按 8d197d8 阅读。版本字符串相同，后台恢复代码已变 |

没有移入上游代码。豆芽已改写的 DroidSpaces 核心继续保留原署名、GPL 和改动说明。下文豆芽 Kotlin 文件位于 `app/src/main/kotlin/com/tanuki/runtime/`，C 文件位于 `app/src/main/cpp/douya-root/`。

## 核心差异

1. **免 Root 执行。** DSH Go 的 `DshProcess.kt:91–111,187–219` 和 `TawcrootLaunch.kt:8–79` 将共同的参数及映射转成独立的 `libtawcroot.so` 命令。它通过 seccomp 和 SIGSYS 转译路径，执行时无需 PRoot。API 29 起有库时默认开启，优先于 Direct，安全模式或启动失败走兼容路径（`RuntimeController.kt:249–267,1399–1408`）。Direct 通过 glibc 装载主程序。豆芽已经注册五个后端，`RuntimeBackend.kt:189–240`、`EngineLaunch.kt:64–108`、`DirectEngine.kt:54–83` 显示 tawcroot 可直接运行会话与终端，Direct 仅直启 Node，外部命令和 PTY 经 PRoot，安装、登录均经兼容装载器。DSH Go 的 `runtime/tawcroot/source.json` 固定 tawc a49a407，切换到其他模式前会整理虚拟硬链接。豆芽 `runtime/build-tawcroot.py:13,71–78` 固定 dbbb002，禁用该链接存储，无法硬链接时由工具选择复制。不能照搬迁移逻辑。
2. **基础环境与选择。** DSH Go 随包展开 Noble ARM64 并处理升级恢复（`RuntimeInstaller.kt:55–96,182–216`）。Trierarch 原生 `native/src/setup.rs:11–13,159–267` 校验同一 Arch Linux ARM 0.6.0 归档，为三后端准备独立目录。豆芽 `RuntimeManager.kt:894–924,1963–1967` 固定 Ubuntu Base 24.04.5 ARM64、Node 24.24.0 及校验值，Ubuntu 先解压到暂存目录再提交，开发工具见 `RuntimeRequirements.kt`，DSH 不参与基础就绪。共享根目录切换前检查进程、文件传输和读写租约（`RuntimeCoordinator.kt:179–210,244–264`）。`RuntimeMetrics.kt:96–130` 的 SELinux、OverlayFS 和命名空间可见性仅作诊断。安装前标明待实测，安装后用 Node 和子进程探测，授权后按 DroidSpaces、chroot 分层，免 Root 按实测耗时、相差一成内按注册顺序（`RuntimeBackend.kt:139–151`、`RuntimePolicy.kt:33–45`）。
3. **Root 与普通用户。** 上游 DroidSpaces `src/check.c:157–209` 要求 Root、内核至少 3.10、挂载/PID/UTS/IPC 和切根能力，`monitor.c:110,245–263,393` 可选独立网络和 NAT，`boot.c:217` 设置私有挂载。Trierarch 的 `core/SessionService.kt:201–206,272–321` 按配置分发，`core/SessionConflicts.kt:12–31` 检查来源和显示服务冲突，`core/ProfileService.kt:299` 的 DroidSpaces 用户缺省为 root，原生 `droidspaces.rs:10,125–239` 依赖外部 DroidSpaces CLI，启动时绑定目录，已有容器校验所需附件。DSH Go 的 `root/RootAccessGate.kt:19–26` 与 `RootPtyManager.kt:121` 是宿主特权入口。豆芽内置管理器按用户主动授权检测，`droidspaces.c:61–118` 实测私有 proc、挂载、过滤和降权，`RootPolicy.kt:6–41` 区分拒绝、撤权与不兼容。执行前 `privileges.c:81–111` 降到应用 UID，保留网络组，清能力并限制系统调用。各 Agent 仍共享应用身份，普通 chroot、PRoot 不提供恶意代码隔离。禁止把宿主 Root 终端、系统分区写入或其他应用目录合并进来。
4. **生命周期。** DroidSpaces `src/container.c:118,869,911,1113,1404` 以容器名加锁，可重新进入运行中的命名空间，区分 systemd/OpenRC 停机，另有 OverlayFS、自定义挂载、cgroup 限额及统计（`mount.c:645,787`、`cgroup.c:730,920`）。豆芽 `RuntimeBackend.kt:92–109` 已声明 16 项能力。`RuntimeCoordinator.kt:231–240,300–329` 的 start 进行启动自检，attach 获得使用租约。每次特权执行单独建环境，共享持久目录，退出由 `init.c`、`monitor.c` 回收。默认共享网络保留手机回环网关，只在现有应用 cgroup v2 下尝试子组。没有跨进程共享的常驻容器、完整 init、NAT 或 GPU 直通。
5. **后台与开机。** DSH Go 新版 `RuntimeController.kt:41,409–419,504,722` 避免运行时重复解包或重复启动，`DshService.kt:147` 只在允许恢复时使用 START_STICKY，`RuntimeServiceRecovery.kt:3–65` 只保存两项非敏感偏好并校验停止事件归属。DroidSpaces 有系统 init 或开机模块路径。豆芽 `RuntimeService.kt:151–177` 用 START_NOT_STICKY 和按需唤醒锁，`RuntimeBoot.kt`、`BootActivation.kt` 仅按授权检查或启动指定免 Root 环境。服务替换、系统回收、用户停止应分开处理，开机不申请 Root。

## 现有验证及 P2 建议

- `docs/RUNTIME-BENCHMARK.md:77–84,110–120` 的 0.1.58 Android 14 ARM64 模拟器开发任务三轮端到端中位数，tawcroot 381.901 ms、Direct 3387.175 ms、PRoot 3310.685 ms、ADB 特权 chroot 夹具 347.536 ms。独立 ARM64 Linux 虚拟机的 DroidSpaces 和两种 chroot 共核对 180 次写入，含 PTY 调整、停止与回收。这两组条件不同，不作横向排名。
- [测试报告](TEST-REPORT.md)中的 0.1.61 模拟器开机计数 2→3，TAWCROOT 激活后空闲无所列残留进程。Root 真机、授权中途被撤、厂商后台回收、长时耗电及系统杀进程后的自动恢复仍未验收。
- **P2 优先验证实际运行路径**。先在获准 Root 真机把同一套拒绝、撤权、切换、异常退出与挂载清理验证跑完，显示探测和执行的实际装载器。接着向运行中长任务重复发起初始化、前台服务重建和旧停止请求，验证用户主动停机不会被恢复，故障恢复只重连、补状态，不重放任务。若需要长期 Linux 服务，给后端增加可选的共享实例能力，分别验证启动与接入归属、最后一个会话退出、重新挂接、进程和挂载回收。继续保持按需执行可用，独立网络和硬件访问另行评估。
