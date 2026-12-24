# 设置与外观

在聊天页点左上角，打开「设置」或「工作台」。两页都能搜索对方的功能。搜索支持全角字母、大小写、常用别名和空格分开的多个关键词。搜索和打开配置页不会发起登录、授权、安装或清理。输入内容只在手机上匹配，不作为执行指令。

| 要做的事 | 可以搜索 | 在哪里完成 |
|---|---|---|
| 多个助手使用 ChatGPT 方案 | 账号与模型 | 账号与模型 → 账号登录 → Continue with ChatGPT |
| 在手机登录官方 Codex CLI | Codex 登录、设备码 | 账号与模型 → 账号登录 → 仅登录 Codex |
| 保存渠道并分给助手 | API Key、共享、Magpie | 账号与模型 → 填写 API Key，或切到「按 Agent」 |
| 切换模型并核对来源 | 选模、切换模型 | 聊天页模型名，或账号与模型 → 切换模型 → 当前渠道 |
| 暂停或恢复一条渠道 | 账号与模型 | 按渠道 → 渠道右侧开关 |
| 限制一个助手可见的渠道或模型 | 账号与模型 | 按渠道 → 点渠道名称 → 可见范围 → 助手或「全部模型」 |
| 打开应用时启动本机 DSH | 自动启动、本机引擎 | 设置或工作台 → 本机引擎 → 打开豆芽时启动 DSH |
| 连接电脑 | SSH、DSH Remote | 远程主机 |
| 调整界面 | 深色 主题、字号 | 外观与字号 |
| 调整手机能力 | 无障碍、Shizuku | 手机控制 |

## 外观与字号

首次使用时，点欢迎页左上角的调色盘。日常使用时，点「设置 → 外观与字号」。更改后立即预览。右上角的重置按钮只恢复显示模式、主题色和字号。

- 支持浅色、深色、跟随系统。默认跟随系统。预览气泡是绘制的示意图，不读取聊天内容。
- 主题色可选豆芽绿、海蓝、鸢尾紫、蔷薇粉、琥珀橙、石墨灰。危险提示、成功状态及部分程序的品牌色各自保留。
- 界面文字可以跟随系统，或在系统缩放基础上再放大到 110% 和 120%。语言为简体中文。网页内容、终端字符大小、授权标签页和系统浮窗各有显示设置。
- 「设置 → 减少动效」同时作用于 Flutter 和 Android 宿主使用的动效。系统关闭动画时优先遵循系统偏好。

## 保存与实现

[Flutter 外观页](../flutter_ui/lib/appearance.dart)和[工作台搜索](../flutter_ui/lib/hub.dart)通过固定操作连接 [Android 宿主](../app/src/main/kotlin/com/tanuki/chat/WorkspaceHub.kt)。[配色](../app/src/main/kotlin/com/tanuki/ui/design/WorkbenchAccent.kt)供预览、Flutter 主题和 [Compose 根主题](../app/src/main/kotlin/com/tanuki/ui/TanukiDesign.kt)使用。

[偏好控制器](../app/src/main/kotlin/com/tanuki/ui/AppearancePreferences.kt)按操作顺序应用选择。模式、主题色和字号在后台写入[独立原子文件](../app/src/main/kotlin/com/tanuki/ui/AppearancePreferenceStore.kt)，成功后生效，离开页面不中断提交。保存失败保留原选择。读取失败时先点「重新读取」，避免覆盖原值。上述文件不包含账号、密钥或工作区数据。

原生管理页保留[固定目录](../app/src/main/kotlin/com/tanuki/ui/SettingsCatalog.kt)和[控件定位](../app/src/main/kotlin/com/tanuki/ui/SettingsSearch.kt)，用于宿主内部导航。此目录只允许选择已知页面和控件。发布验证范围见[测试记录](TEST-REPORT.md)。
