# 应用内更新

## 从 0.1.69 更新至 0.1.70

开发签名和包名相同。Android 14 ARM64 模拟器实测版本码 76 → 77 覆盖安装，原安装身份、测试模型渠道、手机环境和 Codex 保留。新建协作后冷启动仍可核对本机和电脑原会话。没有为历史版本未保存的协作补造记录。未在实体手机上测试。

## 从 0.1.68 更新至 0.1.69

版本码 75 → 76。开发签名和包名相同。Android 14 ARM64 模拟器已用签名包覆盖安装，保留应用身份、本机环境、Codex 与测试渠道，直接打开新对话完成长回复检查。未用实体手机的安装器验证。

## 从 0.1.67 更新至 0.1.68

版本码 74 → 75，包名与开发签名一致。Android 14 ARM64 模拟器覆盖安装保留应用身份、模型渠道及默认选择。首轮候选已配对后再次覆盖同版，重启保留授权和两轮对话。使用「同一 Wi-Fi 查找」需电脑端也更新至本版或更新版本。已有扫码与手工连接仍可用。真机及两设备同网发现待验。

## 从 0.1.66 更新至 0.1.67

版本码 71 → 74，包名和开发签名保持一致。72 和 73 只用于内部验证，未发布。Android 14 ARM64 模拟器按 71 → 72 → 73 → 74 依次覆盖，用户标识和首次安装时间保持不变。旧渠道无需重填密钥，重新获取模型并保存即可同步供应商声明的规格。没有设置输出上限时继续遵守助手请求。没有单独重跑 71 直接到 74，未测试真机系统安装器。

## 从 0.1.65 更新至 0.1.66

版本码 70 → 71，使用相同开发签名。Pixel_7_API_34_arm64 验证安装前后的 APK、证书、应用身份和首次安装时间，保留原有合成密钥渠道、两个模型及 Codex 选择。渠道统计只记录升级后的新请求。电脑端协议未变，原 0.1.65 电脑端可继续使用。未测试实体手机系统安装器。

复审修正后再以同签名、同版本码覆盖安装初始候选，首次安装时间、应用身份、Codex 的已选渠道和两次测试统计保留。合成拒答后实际页面显示三条测试、两次失败和已知 24 Token。初始候选没有公开发布。

## 从 0.1.64 更新至 0.1.65

同包名开发签名，版本码 69 → 70。模拟器使用 adb install -r 两次核对摘要、应用身份和首次安装时间，保留测试渠道、助手选择和电脑配对。断开电脑并安装同版本修订包后，原配对重连，历史两轮可读，无重复任务。未测真机系统安装器。电脑端升级应先退出再将新版解压到新目录，保留原账号及用户数据目录。

## 从 0.1.63 更新至 0.1.64

同一开发签名与包名，版本码 68 → 69。模拟器 adb install -r 安装聊天候选后保留双模型测试渠道和原 Codex 选择，打开对话、切到模型列表和关闭助手正常。随后两次安装同版本网关修订包，核对摘要、应用身份与首次安装时间。未经过物理机系统安装器。

## 从 0.1.62 更新至 0.1.63

核对同一开发签名、包名、版本码 67 到 68 和安装前后摘要，在 Android 14 ARM64 模拟器使用 adb install -r 保留数据。原 Codex 选择、双模型合成渠道及两位助手各自的默认项得到保留。新增授权需在手机前台确认，升级不会分配新渠道。未测试物理手机安装器。

审查修订包另在同一模拟器完成 68 到 68 的覆盖验证，核对签名和摘要。应用身份与初装时间不变，原有三项默认值保留。

## 从 0.1.61 更新至 0.1.62

使用 Android 14 ARM64 模拟器核对同签名、应用身份与 APK 摘要，以 adb install -r 保留安装，版本码从 66 升至 67。升级后核对版本、首次安装时间和启动结果。电脑请停止旧服务并备份数据，再解压整包。已有配对不会自动获得终端权限。没有测试物理设备系统安装器。

## 从 0.1.60 更新至 0.1.61

Android 14 ARM64 模拟器先用 adb install -r 从 0.1.60（版本码 65）升级到首次候选，再以同一版本码 66 覆盖到最终候选。两次都核对 APK 字节摘要、证书、应用身份和首次安装时间，并启动豆芽。应用标识为 com.tanuki.modern.workspacecheck。未单独测试跳过首次候选的升级或厂商安装器。原有 0.1.60 电脑端仍可使用。开机检查和启动独立授权，之前只允许检查的用户仍只检查。

## 从 0.1.59 更新至 0.1.60

在 Pixel_7_API_34_arm64 测试模拟器上先核对原安装与已发布的 0.1.59 APK 摘要和新旧证书，再用 adb install -r 覆盖安装 com.tanuki.modern.workspacecheck，版本码从 64 增加到 65。安装后核对 APK 摘要、版本、原安装身份和首次安装时间，启动豆芽。电脑服务的会话库另有迁移，升级前请[关闭服务并备份](DESKTOP-HOST.md)。未测试物理设备系统安装器或卸载重装。

## 从 0.1.58 更新至 0.1.59

Android 14 ARM64 专用模拟器，使用 adb install -r，应用为 com.tanuki.modern.workspacecheck。先从已发布的 0.1.58 覆盖到首次 0.1.59 候选（SHA-256 为 `f08e3ce7e6939489c61d06b85ce8272fc28789185d36ccf8187ec4ef90fce80b`），再覆盖到[最终 APK](ARTIFACTS.md)。两次均复核证书和安装前后摘要。首次安装时间与应用标识不变。最终包冷启动单次记录为 2311 毫秒。原有 Model-Lab 合成渠道保持启用，仍显示两个模型、两个可见助手。展开「账号登录 → CLI 专属登录」，没有 Claude 或 Gemini 的个人订阅登录选项。两个官方程序仍可用独立授权渠道。

没有卸载、清数据或恢复快照。本次不涵盖从公开网络下载更新的完整过程，未使用用户个人账号。

## 从 0.1.56 更新至 0.1.57

在未安装 DSH 的 Android 14 ARM64 测试副本上，从 0.1.56 的侧栏更新提示进入，下载并经系统确认覆盖安装。新版本保留 10 条旧测试会话、Model-Lab 的两种模型和 Codex、Claude Code 的不同选择。首次启动合成服务时，测试脚本缺少本地端口记录，手机收到 502。恢复本机测试连接后，原会话再次发送收到回复。带失败轮次的历史在切换模型前提示需要新建对话，已取消。随后在全新会话里用 Codex 完成第一轮，确认切换模型没有发出请求。手动发送第二轮后，另一个合成模型收到两条用户消息和第一轮回复。归档后侧栏可找到两条新增会话。

分别用两个合成 SSH 登录进入同一个临时主机。首次核对指纹后连接，终端能输入并收到响应。断开、修改登录、重连后，第二个终端单独响应。仅清除了本次测试的活动 SSH 配置。

实测使用开发签名的 [0.1.57 APK](https://github.com/leezzou/tanuki/releases/download/v0.1.57/Tanuki-0.1.57-workspacecheck-arm64-release.apk)。系统安装后文件摘要与下载附件一致，并已恢复原先的安装权限。仅覆盖 Android 14 ARM64 测试模拟器，未验收真实用户账号。

## 从 0.1.55 更新至 0.1.56

使用 0.1.55 从侧栏的更新卡片进入。设置有红点，下载后通过系统安装器覆盖升级。0.1.56 重新打开后，原有 9 条合成归档仍可见，Codex 和 Claude Code 分配到同一测试渠道的两个不同模型。未安装完整 DSH。以官方 Codex 发送两轮，在原对话中明确确认换模型。切换没有发起推理，第二轮包含上轮可见回答。隔离的模型服务各收到一次请求。停止后新增一条归档。

在这份安装上先用 SSH 直连，核对主机指纹。断开后修改为第二个测试用户，两个窗口都收到了键盘输入。又从「电脑怎么准备？」进入「不在同一网络」，用一次性合成链接核对配对码、TLS 证书和独立 SSH 主机指纹。验证登录后保存，再从「我的连接」重连一次，两次均打开终端、接收输入、正常关闭。已移除本轮测试条目和转发。SSH 与中继均为本机受控服务，未用真实公网或个人登录。

实测使用开发签名的 [0.1.56 APK](https://github.com/leezzou/tanuki/releases/download/v0.1.56/Tanuki-0.1.56-workspacecheck-arm64-release.apk)。系统安装后文件摘要与下载附件一致，并已恢复原先的安装权限。仅覆盖 Android 14 ARM64 测试模拟器，未验收真实用户账号。

## 从 0.1.54 更新至 0.1.55

在未安装 DSH 的 Android 14 ARM64 模拟器上，从 0.1.54 的侧栏红点和「豆芽 0.1.55 可更新」卡进入下载，按进度下载、确认同签名覆盖并从安装器打开。首页直接给出 Codex、原渠道、模型和「开始对话」。原 8 条测试历史、同一合成渠道的两个模型和 Codex、Claude Code 的不同默认项均保留。

点「开始对话」后用官方 Codex 向回环测试服务发送首轮。在输入框点模型，明确确认切换到同一渠道的第二个模型。切换本身没有发起推理，第二次手动发送后，回执显示包含两轮输入和首轮回复，两个模型各收到一次请求。关闭后会话在列表归档。

从首页「连接电脑 → 电脑怎么准备 → Mac → 去填写地址」输入合成 SSH 地址，通过「检查连接」确认响应，再核对临时主机指纹。第一组测试用户收到交互终端的输入。断开并「修改登录」后，第二组用户同样成功收到独立的输入。再次断开，确认只移除本次合成活动配置，模拟器已返回手机。已关闭模拟服务并移除测试转发。登录测试使用隔离的 SSH 实现，模型使用本地固定回复。

实测使用开发签名的 [0.1.55 APK](https://github.com/leezzou/tanuki/releases/download/v0.1.55/Tanuki-0.1.55-workspacecheck-arm64-release.apk)。系统安装后文件摘要与下载附件一致，并已恢复原先的安装权限。仅覆盖 Android 14 ARM64 测试模拟器，未验收真实用户账号。

## 从 0.1.53 更新至 0.1.54

在 emulator-5584 的 0.1.53 中看到设置红点和侧栏更新卡片。点卡片下载预发布包，经 Android 安装器确认更新，安装后点「打开」进入 0.1.54。本机环境仍已准备好。原 7 条历史、1 个合成渠道的 2 个模型、Codex 与 Claude Code 各自的默认模型都保留。冷启动首页还要先让「选择 Agent」读一次本机清单，返回才显示「开始对话」。本次仍未安装 DSH。

点快捷入口启动手机上的官方 Codex。第一次发问使用第一项测试模型，手动选第二个模型并确认后，请求数仍为 1。再发送时，回环服务只收到 1 次新请求，包含两轮输入和第一轮回复。停止后侧栏可见共 8 条记录。未接外部付费渠道。

同一预发布包分别验证两种连接。按 Mac 帮助填直连地址，匹配 SSH 指纹，首个登录进入交互终端。断开后修改登录，用第二个合成用户再打开终端。测试服务器记录两次不同登录、输入回显和关闭。然后从「不在同一网络」选择粘贴配对链接，逐一匹配测试电脑的配对码、TLS 证书和 SSH 指纹。保存配置并连接，断开后从「我的连接」重新进入，两次都收到 PTY 输入回执。最后移除两份临时连接并撤销反向转发。仅覆盖隔离回环网络，不代表公网、中继延迟、真实登录或多台实体设备验收。

实测使用开发签名的 [0.1.54 APK](https://github.com/leezzou/tanuki/releases/download/v0.1.54/Tanuki-0.1.54-workspacecheck-arm64-release.apk)。系统安装后文件摘要与下载附件一致，并已恢复原先的安装权限。仅覆盖 Android 14 ARM64 测试模拟器，未验收真实用户账号。

## 从 0.1.52 更新至 0.1.53

在已有六条归档的 0.1.52 上打开侧栏，设置出现红点和 0.1.53 更新卡片。通过卡片下载并确认覆盖。安装完成后，点 Android 系统的「打开」直接回到豆芽，更新卡片消失，无需手动从桌面重启。六条旧对话、共享渠道、Codex 与 Claude Code 的模型设置和基础环境仍在。

这台测试机只装有官方 Codex。先向合成渠道发送一条消息，切换到同渠道第二个模型并确认。确认本身不请求模型，发送第二条才请求新模型，保留前文。两次各一条推理请求。关闭 Codex 后第七条对话进入归档。

从空白页点「连接电脑 → 电脑怎么准备？ → Mac」，手工填写测试端点，检查连接，核对并确认独立的合成主机指纹，用第一个测试身份登录。打开「电脑终端 → 确认新建」，输入按键并收到第一份回显。退出终端并断开连接，直接点「修改登录」更换用户名及口令。第二个测试身份也能打开终端和接收按键回显。服务端两次收到 PTY 关闭，两次登录均通过。最后只删除本次合成连接和指纹并撤回测试端口转发。该 SSH 连接使用模拟器到本机测试服务的转发，不覆盖真实公网。

实测使用开发签名的 [0.1.53 APK](https://github.com/leezzou/tanuki/releases/download/v0.1.53/Tanuki-0.1.53-workspacecheck-arm64-release.apk)。系统安装后文件摘要与下载附件一致，并已恢复原先的安装权限。仅覆盖 Android 14 ARM64 测试模拟器，未验收真实用户账号。

## 从 0.1.51 更新至 0.1.52

在 Android 14 ARM64 无 DSH 测试模拟器上，发布后十几秒内第一次手动查询仍显示当前为最新。约半分钟时再查发现 0.1.52，聊天页菜单及抽屉里的设置出现红点。点抽屉里的更新卡片，实际看到进度 2%、32% 和待安装状态。系统确认应用为「豆芽」。覆盖后安装文件与 [GitHub 上的成品](https://github.com/leezzou/tanuki/releases/tag/v0.1.52) SHA-256 一致，七份附件回读匹配。安装权限已恢复。两次检查使用真实发布服务，旧结果的具体缓存位置没有确认。

安装由 0.1.51 发起，点系统完成页的「打开」回到桌面。从桌面再次启动正常。0.1.52 起改用单独的安装任务，需在下一次升级后复核效果。

升级后五份合成归档仍可见。两个助手的默认模型及同一个合成渠道的两个模型均保留。只安装 Codex，第一轮收到本地模拟服务的流式回复后，确认换到该渠道的另一个模型。切换没有产生额外请求，手动再发一轮才收到下一次调用和上轮文字。关闭后共六份归档。

还用已发布 APK 从「连接电脑」进入 Mac 准备页，手填合成的 SSH 地址、端口和用户名。「检查连接」先显示响应，此时没有发起登录。核对临时服务的指纹后连接。终端有输入和回显，退出时服务端确认通道关闭。在「上次连接 → 连接详情 → 编辑配置」改为第二个合成登录，再次打开终端收到了对应的第二组回显。测试结束清除这台临时电脑与指纹并断开回环映射。没有测试实际局域网、公网或个人主机。

## 从 0.1.50 更新至 0.1.51

在 Android 14 ARM64 模拟器的无 DSH 测试盘，发布前刚完成一次检查。发布后手动检查发现 0.1.51。聊天页菜单与抽屉出现红点，直接点抽屉里的更新卡片下载，看到 3% 和 100%。允许安装后经系统确认。安装成品 SHA-256 和 GitHub 一致。已恢复测试前的安装权限。

系统确认页和完成页显示「豆芽」。完成页图标在这次测试中变为系统通用图标。点「打开」时，旧任务仍由安装器占据，系统记录启动结果为 3，随后关闭安装完成页和整个任务。此时从桌面启动正常，没有应用崩溃记录。原 4 条归档、已装的 Codex、测试渠道的 2 个模型和不同助手的默认选择均保留。新建合成对话后同渠道切换模型，切换未追加请求。再次发送时第二个模型收到首轮输入与输出，归档后总计 5 条。

从 0.1.52 发起安装时，`ApkInstallAccess.prepare` 为系统安装器附加 `FLAG_ACTIVITY_NEW_TASK`，保留原有文件授权与签名验证。依据见 [Android 任务与返回栈](https://developer.android.com/guide/components/activities/tasks-and-back-stack)。发起更新的是旧版应用，升级到 0.1.52 本身不能验证新版发起逻辑。需在后续覆盖更新时单独核对安装完成页的「打开」。

## 从 0.1.49 更新至 0.1.50

在已有的 Android 14 ARM64 无 DSH 测试盘，从开发签名包内的更新提示进入下载，观察进度后用系统安装器覆盖至 0.1.50。核对 APK 摘要并还原该包的安装权限。原有三条归档和两个助手的不同默认模型仍在。用 Codex 新建一条合成会话，重启应用后切换同账号的模型，第二次请求能看到第一轮对话，未自动重发。另核对电脑连接入口。本次结论只涉及该签名、模拟器和测试账号。

## 从 0.1.48 更新至 0.1.49

在 Android 14 ARM64 测试模拟器的开发签名应用上，实际看到更新红点、下载进度和安装入口。允许此次安装后，系统安装器的确认页和完成页均显示「豆芽」。覆盖安装的 APK 与 GitHub 附件逐字节校验一致，随后恢复测试前的安装授权状态。原有环境、三条测试会话、已装 Codex 和含两个模型的合成渠道仍在。重开旧对话后用同一个模型收到新回复，另一次换模取消后没有额外请求。

当前用户拒绝外部来源安装时，允许下载并保留经校验的 APK，安装仍需由用户在系统页面确认。模拟器结果不能代替不同厂商的系统安装器验证。

## 0.1.49 安装时的名称

应用清单直接保存「豆芽」这个名称。早期 Android 14 安装器完成更新时可能已无法读取暂存包中的字符串资源，使用字面名称可避免退回显示应用类名。品牌名称不随系统语言变化。系统安装器控制完成页的图标和按钮。没有改动应用包名、签名或用户确认步骤。

## 0.1.48 系统安装权限

已有新版时，设置入口显示红点。下载和校验通过后，尚未授权的设备显示「允许安装更新」。从 Android 设置返回时会重新检查权限。点「安装更新」才把已校验的 APK 交给系统安装器。中途离开或拒绝授权可以回到此处继续。安装器读取权限仅指向本次文件并有期限，恢复页面不会自行触发安装。

## 0.1.41 安装包回收

安装成功后，豆芽在后台比较应用内更新缓存和当前基础 APK。文件路径、普通文件类型、长度、SHA-256 和删除前的文件身份必须一致，才移除 cache/application-updates/update.apk。未完成的下载、不同版本、链接与异常路径保留。用户目录和 Linux 环境不参与清理。

## 0.1.40 的检查与提示

新版本通过验证后，聊天页左上角、会话抽屉和设置中的应用更新入口显示红点。点「设置 → 应用更新」可以手动检查、下载，或继续安装已校验的 APK。发现版本和下载分离，点检查不会启动下载服务。后台、前台、手动检查共享一次正在执行的请求，成功后两分钟内普通前台检查复用结果，失败后间隔一分钟。手动检查可提前刷新。

预发布渠道按版本号从新到旧读取 GitHub 发布清单。第一份有效、与本机渠道匹配的清单即可给出结果。没有匹配包或附件不存在时继续查找。连接失败时保留仍适配当前安装身份的已知更新。覆盖后通过实际证书、包名和 versionCode 清除过期候选。网络异常时不宣称已是最新版。下载按来源、强 ETag 和字节范围恢复，失败不能绕过清单哈希、实际签名及用户最终确认。进程重建后重新验证已下载文件。正在使用的环境和文件任务会阻止打开安装器。

实现见 [ApkReleaseLookup](../app/src/main/kotlin/com/tanuki/update/ApkReleaseLookup.kt)、[更新仓库](../app/src/main/kotlin/com/tanuki/update/BackgroundUpdateRepositories.kt) 与 [APK 安装管理](../app/src/main/kotlin/com/tanuki/update/ApplicationUpdateManager.kt)。

## 早期版本与通用规则

0.1.23 / code 28 保持 `com.tanuki.modern.workspacecheck`、开发证书、ARM64 和最低 SDK 26。发布脚本对 code 28 起的包核验 targetSdk 28，保留 code 27 及更早版本的 targetSdk 34 记录。发布状态以 [GitHub Releases](https://github.com/leezzou/tanuki/releases) 为准。

**历史测试版：0.1.14/code19，workspacecheck；tag `v0.1.14` 指向 `3c56167b94efeff47a20bd609b389708ba080ce5`。** 以下构建记录的源码基线为 `16c07591b7ba170a77fdc0720b201a77e5477db3`，属于历史候选验证。 实核 `com.tanuki.modern.workspacecheck`、ARM64、non-debuggable、minSdk26/targetSdk34；普通准备入口重新生成 `artifacts/releases/0.1.14/` 六附件。APK **13,073,258 字节**，SHA-256 `57c2038c22f206f62a2a3b8424bc435e2bb1c515de397620a024f95cf9b89fff`；证书 SHA-256 `371dc301e7bb4d5cb2840510855f191eeb2f1ce4d058618361419409654cd84f`。 PR #105 已合并，六附件已发布为 Pre-release；自动发布方案及启用边界见[发布说明](RELEASE.md)。

0.1.14 已合入最终 main 的 #104 常驻 sheet 宿主完整断言，覆盖单一宿主、visible互斥、直属层级和失败详情可空模型；传输与失败详情的产品代码不变。已包含此前 #98/#103 及主题/文案、聊天/分页、动效 A/B/C/D/E/F 等实现。本轮测试类与最终main按字节相等，不保留上一轮发布分支的最小替代断言。

**最终集成验证：** 完整 JVM **1408 tests / 144 XML / 0 failures / 0 errors / 0 skipped**；lint **0 errors / 117 warnings / 2 hints**。 本轮在合并工作树无过滤执行JVM/lint，BUILD SUCCESSFUL（59s）。普通release构建成功（15s，增量；package任务实际执行），既有开发证书由私有缓存init显式引用；APK身份/签名与六附件清单已独立核验。设备、Android仪器、真实链路未执行，API Key/真实模型/账号/真机仍暂停。

到 **设置 → 应用更新 → 检查更新** 下载豆芽 APK。下载期间可以保留会话。安装前，在同页「已打开」确认关闭各个本机 Agent，点「停止本机 DSH」。安装条件随实际进程退出重新计算，仍在进行的文件传输、登录或维护操作需要先结束。关闭会保留对话记录。

更新官方 CLI 时请用对话「⋯ → 更新 Agent」，可以保持对话打开。更新本机 DSH 请用「设置 → 运行环境」。详见[工作台操作](WORKBENCH.md#选择其他-agent)。

## 更新页信息层级

主体说明为“只会安装同一来源的更高版本，下载后会校验完整性”，包名、签名、哈希与数据保留说明默认收进“了解详情”。检查更新使用主按钮，当前版本旁通过状态点区分有新版本、已是最新、尚未检查、检查中与失败；后台周期和上次时间为次要说明。既有错误分类、缓存清理/空间设置/重试入口，以及下载、校验和系统安装规则保留。

页面与其他主页面共用 Scaffold 导航/系统栏避让；大字体、深色和末项滚动仍需独立设备 QA，Host 编译不能替代。

## 来源与检查

- 固定读取 `https://github.com/leezzou/tanuki` 的公开 Release 信息，**不调用 GitHub REST API，不需要 GitHub token**。避免匿名 API 额度导致「请求受限」。
- `workspacecheck` / debug 渠道读取公开 `releases.atom` 中最近最多 10 个 tag，再取同一 tag 的 `app-update.json`，包括公开 Pre-release。正式渠道只读取 `releases/latest/download/app-update.json`，从 GitHub 的稳定版跳转取得明确 tag，不跟随预发布。
- 只允许本仓库的合法 tag/附件名、HTTPS 与 GitHub 官方附件 CDN；限制重定向、单份元数据 1 MiB、最多 8 个包条目。未发布清单（404）、没有更高兼容版本、网络/发布页失败分别反馈，不能把「没有 Release」当成「已是最新版」。
- 清单只声明预期包名、版本、SDK、附件名、大小、SHA-256 和证书指纹；应用用固定仓库/tag 构造附件 URL，不信任任意镜像 URL。公开清单不是独立发布者签名，最终还须核对 APK 的实际身份和 Android 安装签名。

实现：[`ApplicationUpdateManager.kt`](../app/src/main/kotlin/com/tanuki/update/ApplicationUpdateManager.kt)、[`AppReleaseManifest.kt`](../app/src/main/kotlin/com/tanuki/update/AppReleaseManifest.kt)、[`AppUpdatePolicy.kt`](../app/src/main/kotlin/com/tanuki/update/AppUpdatePolicy.kt)。

## 后台周期检查（APK 与 DSH 独立）

应用用 WorkManager 注册两个唯一周期任务，均要求联网；它们是系统尽力调度，省电模式或 OEM 后台限制可能推迟，不承诺精确到分钟，也不替代用户主动检查。

- **Tanuki APK**：`tanuki-apk-update-check`，每 **30 分钟**。只读取稳定 Release 的 `https://github.com/leezzou/tanuki/releases/latest/download/app-update.json`，用当前安装的 `BuildConfig.VERSION_CODE` 与清单中同包名条目比较；同 `versionName`、更高 code 也视为更新。恢复快照时按当前安装身份重算可用性，保留远端结果与通知去重。发现更高版本只记录并提示，不下载、不安装。debug/预发布渠道的候选发现仍走“设置 → 应用更新 → 检查更新”的 Atom 流程。
- **DSH 引擎**：`dsh-engine-update-check`，每 **24 小时**。先读 `https://registry.npmmirror.com/@deepseek-ai%2Fdsh`，网络失败或元数据不完整时回退 `https://registry.npmjs.org/@deepseek-ai%2Fdsh`；连接/读取超时各 12 秒。只比较 `dist-tags.latest` 与已安装 `installed.json` 的 `dsh` 版本，不触发下载、安装、快照或 `UpdateManager` 事务。

两份状态独立持久化，不能互相覆盖：

- `files/state/apk-update-check.json`：`lastCheckedAt`、`latestVersion/Code`、`available`、`lastError/At`、`notifiedVersion`。
- `files/state/dsh-update-check.json`：`lastCheckedAt`、`latestVersion`、`available`、`source`、`lastError/At`、`notifiedVersion`。

前台的 [DSH 自动升级](UPDATE-RECOVERY.md) 独立于上述 WorkManager 提醒任务。本机已安装 DSH 时回到前台会检查官方 npm latest，自动升级只在本机服务停止且环境空闲时执行。APK 当前版本旁显示真实状态点和短文案，DSH 版本卡片保留“有更新：`<version>`”徽标；手动“检查更新”仍可用，官方版本检查完成时会同步独立后台快照；开始时间早于后台结果的旧结果不会覆盖较新快照。后台发现新版本且通知权限允许时，分别通过 `updates` 通知渠道提示一次；同一版本由持久化 `notifiedVersion` 去重，不重复骚扰，不自动下载/安装。Android 13+ 未授予 `POST_NOTIFICATIONS` 时静默跳过，手动检查入口会顺带申请权限。DSH 安装/切换/卸载后只按当前安装身份重算 `installedVersion/available`，保留已知 latest 与通知去重，不重新联网。检查失败只记录时间和简短原因，不弹错误、不影响应用使用；最小查询间隔 60 秒避免重复请求。

实现：[`BackgroundUpdateChecks.kt`](../app/src/main/kotlin/com/tanuki/update/BackgroundUpdateChecks.kt)、[`BackgroundUpdateRepositories.kt`](../app/src/main/kotlin/com/tanuki/update/BackgroundUpdateRepositories.kt)、[`UpdateCheckWorkers.kt`](../app/src/main/kotlin/com/tanuki/update/UpdateCheckWorkers.kt)、[`UpdateNotifier.kt`](../app/src/main/kotlin/com/tanuki/update/UpdateNotifier.kt)。

## 下载与安装

1. 检查当前安装的实际包名/证书，仅接受同包名、同签名证书、适配当前 Android 且 `versionCode` 更高的候选。不跨 `com.tanuki.modern.workspacecheck` / `com.tanuki.modern` 迁移。
2. 用户点击「下载更新」才下载，使用应用专属 CDN 范围、实际大小/字节进度、耗时、取消和 SHA-256；单 APK 最多 512 MiB。未知总量/检查/校验阶段是不定进度，不编造百分比。
3. 文件只放 `cacheDir/application-updates`，验证目录/文件归属与链接，下载后及安装前重新检查真实 APK 包名、版本、最低 SDK、签名证书和字节哈希。主线程不做网络、磁盘哈希或 APK 解析。
4. 安装前要求 DSH 已停止、没有组件安装/更新、真实子进程和文件任务；如果环境忙碌，保留已下载文件，提示先停止。下载和安装前验证通过前台任务显示状态，不自动中断真实工作。
5. 更新与浏览器下载分别使用独立的非导出FileProvider子类，保持原authority和目录范围，避免两个authority共用同一组件身份。更新provider仅共享已经复验的APK。Intent同时带data、ClipData和只读标记；仅向实际匹配APK的系统安装处理器补充单文件只读授权，并使用解析到的系统组件，兼容MIUI安装器在Activity启动前的预读。不授予普通APK关联应用，不申请全量应用可见性。需要用户确认安装；未获「安装未知应用」许可时先由用户在系统设置授权，再明确重试，不偷偷自动安装。系统还会校验 APK 的真实签名与安装兼容性。
6. 校验/网络失败或取消不清除现有 App 和环境，不卸载、不 `pm clear`，也不自动回滚用户数据。

补充读取授权最多10分钟，下一次检查/下载/安装准备或启动安装器失败时收回；只保存本应用更新URI与到期时刻，进程重建后继续按原期限回收，不自动重放安装。安装器可能先把读取工作交给后台组件，不能依赖Activity立即返回就撤销授权。实现见 `update/ApkInstallAccess.kt`，FileProvider仍为 `exported=false`，不扩大可共享目录。

旧版本发起安装时的授权逻辑无法由待安装APK倒过来修改。如旧版本已遇到MIUI拒绝读取，可将新APK保存到系统下载目录，使用系统文件管理器手动覆盖一次；保持同包同证书，不卸载或清数据。后续由修复版发起更新使用新的授权链。MIUI真机仍需复验，AOSP模拟器结果不冒充其通过。

实现：[`Downloader.kt`](../app/src/main/kotlin/com/tanuki/download/Downloader.kt)、[`AppUpdateFiles.kt`](../app/src/main/kotlin/com/tanuki/update/AppUpdateFiles.kt)、[`MainActivity.kt`](../app/src/main/kotlin/com/tanuki/MainActivity.kt)、[`update_file_paths.xml`](../app/src/main/res/xml/update_file_paths.xml)。

同包同证书覆盖安装保留私有 Ubuntu/Node/DSH、项目与配置；仅更新 APK 不触发重装组件。安装失败时不要先卸载旧 App，详见 [组件边界](COMPONENTS.md#升级-tanuki-apk-与组件重装) 和 [安全](SECURITY.md)。

## 发布者必须提供什么

按用户最新要求，main 每次合并由[本机持久队列](RELEASE.md)按整数递增 patch 和 versionCode 后程序化上传，不逐次询问版本、不派 Agent 上传。`0.1.99` 后是 `0.1.100`、`0.1.101`。封装前核对公开、已安装上限配置及队列保留身份，确保 code 严格递增；重试不重占身份。独立审查、CI、适用 QA 继续在合并前完成。沿用原 workspacecheck 开发证书；目标为 `com.tanuki.modern.workspacecheck`、ARM64、non-debuggable、minSdk26/targetSdk28。


下面命令保留 0.1.14/code19 的手工封装示例；该版本已公开发布，不能重建覆盖。自动发布由持久队列传入本次保留版本/code：

```bash
source scripts/env.sh
python3 scripts/prepare-app-release.py --version 0.1.14 --version-code 19 --channel workspacecheck \
  --verified-apk <已完成测试的候选.apk> --verified-apk-sha256 <候选实际SHA256>
```

脚本验证实际 APK 包名、版本、SDK、证书和文件字节，生成 `artifacts/releases/0.1.14/`：

- `Tanuki-0.1.14-workspacecheck-arm64-release.apk`：开发证书、non-debuggable 的测试发布包；GitHub 应标 Pre-release。
- **`app-update.json`**：脚本生成的更新清单，必须与 APK 上传到 tag `v0.1.14` 的同一个 Release，不能只上传 APK。
- `RELEASE-SHA256SUMS`、完整 `Tanuki-0.1.14-source.zip`、原生对应源码与校验文件。

清单结构为 `schemaVersion:1` / `packages` 数组，每个包包含 `packageName`、`versionName`、整数 `versionCode/minSdk/bytes`、`assetName`、`sha256`、`certificateSha256`。不要把文档示例或其他包/版本的元数据当成实际附件。更换/重打 APK 后必须重跑生成和外部散列检查。

正式渠道使用 `--channel production` 与仓库外的正式密钥，包名不同且不能覆盖当前测试包。完整步骤见 [发布说明](RELEASE.md)。

## 验证范围

既有回归覆盖公开Feed、清单、来源/大小/哈希、APK身份、缓存文件与签名边界；早期ARM64 API34模拟器曾实际进入更新页并点击检查，得到「暂无可用于应用内更新的Release」，而非API限流。这是历史结果，不代表当前公开 Release 状态或 0.1.9 已通过验证；0.1.9 没有随版本记录完整设备测试。后续候选的实际命令和结果以[测试现状](TEST-REPORT.md)为准。网络始终不可达时仍会失败，不承诺GitHub全球可用。

真实未来 Release 的发现→下载→系统授权→安装完整链仍需在用户上传本版清单及更高版本 APK 后验收；合成私有文件跨覆盖保留、模拟器安装不等于真实账号/真机/全套运行环境升级。最新结果见 [测试现状](TEST-REPORT.md)。

0.1.14 的已发布身份以公开 tag/更新清单为准；旧版附件保持原样，后续版本由队列单独分配。自动清单额外包含 `sourceCommit` 和 `sourceTree`，客户端继续按 schemaVersion1 的包条目进行兼容检查。
