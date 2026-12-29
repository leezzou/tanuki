import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart' show RenderSliverList, SliverGeometry;
import 'package:flutter/services.dart';
import 'package:flutter/foundation.dart' show mapEquals;
import 'package:gpt_markdown/gpt_markdown.dart' as md;
import 'package:val_highlight/languages/all.dart' show allLanguagesRegistry;
import 'package:val_highlight_flutter/val_highlight_flutter.dart' as syntax;

import 'chat.dart';
import 'style.dart';
import 'go_motion.dart';
import 'chat_details.dart';
import 'tools/tools.dart';

part 'desktop.dart';
part 'host_drawer.dart';
part 'task_inbox.dart';
part 'team_board.dart';
part 'team_history.dart';
part 'desktop_care.dart';
part 'network_chat.dart';
part 'conversation.dart';
part 'phone_start.dart';
part 'dialogue.dart';
part 'reply.dart';
part 'session_details.dart';
part 'permissions.dart';
part 'composer.dart';
part 'questions.dart';
part 'call.dart';
part 'agents.dart';
part 'custom_cli.dart';
part 'agent_tools.dart';
part 'local_tool_card.dart';
part 'project_review.dart';
part 'project_recovery.dart';
part 'agent_lifecycle.dart';
part 'parallel.dart';
part 'hub.dart';
part 'hub_chrome.dart';
part 'runtime.dart';
part 'appearance.dart';
part 'account.dart';
part 'channel_usage.dart';
part 'model_spec.dart';
part 'channels.dart';
part 'plan.dart';
part 'bindings.dart';
part 'model_grant.dart';
part 'routes.dart';
part 'extensions.dart';
part 'setup.dart';
part 'studio.dart';

@pragma('vm:entry-point')
void desktopMain() {
  WidgetsFlutterBinding.ensureInitialized();
  late final ChatModel chat;
  chat = ChatModel(
    dispatch: (method, args) => _desktopLink(chat, method, args),
  );
  runApp(
    DouyaApp(
      chat: chat,
      startPage: DesktopPage(chat: chat),
    ),
  );
}

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  final chat = ChatModel();
  runApp(DouyaApp(chat: chat));
  unawaited(chat.attach());
}

class DouyaApp extends StatelessWidget {
  const DouyaApp({super.key, required this.chat, this.startPage});
  final ChatModel chat;
  final Widget? startPage;

  static final _light = douyaTheme(Brightness.light);
  static final _dark = douyaTheme(Brightness.dark);

  // 宿主只下发固定的六套配色，连续消息不重新计算 Material 主题。
  static final _themes = <(Brightness, StudioTone), ThemeData>{};
  ThemeData _theme(BuildContext context) {
    final brightness = chat.has('customTheme')
        ? (chat.has('dark') ? Brightness.dark : Brightness.light)
        : switch (chat.text('theme')) {
            'dark' => Brightness.dark,
            'light' => Brightness.light,
            _ => Theme.of(context).brightness,
          };
    final tone = _activeTone(chat, brightness);
    if (tone == null) return brightness == Brightness.dark ? _dark : _light;
    return _themes.putIfAbsent((
      brightness,
      tone,
    ), () => douyaTheme(brightness, tone: tone));
  }

  @override
  Widget build(BuildContext context) => MaterialApp(
    debugShowCheckedModeBanner: false,
    title: '豆芽',
    navigatorKey: chat.navigator,
    scaffoldMessengerKey: chat.scaffold,
    theme: _light,
    darkTheme: _dark,
    // 系统栏与软键盘由宿主按实际可见区域裁定，避免 Flutter 再占一份高度。
    builder: (context, child) => ListenableBuilder(
      listenable: chat,
      child: _KeyboardViewport(chat, child!),
      builder: (context, content) => MediaQuery(
        data: MediaQuery.of(context).copyWith(
          textScaler: _scaledText(
            MediaQuery.textScalerOf(context),
            chat.number('textPercent'),
          ),
          disableAnimations:
              MediaQuery.disableAnimationsOf(context) ||
              chat.flag('effectiveReduceMotion') ||
              chat.flag('reduceMotion'),
          padding: EdgeInsets.zero,
          viewInsets: EdgeInsets.zero,
          viewPadding: EdgeInsets.zero,
        ),
        child: Theme(
          data: _theme(context),
          child: Builder(
            builder: (context) {
              final theme = Theme.of(context);
              return AnnotatedRegion<SystemUiOverlayStyle>(
                value: systemBars(
                  theme.brightness,
                  theme.scaffoldBackgroundColor,
                ),
                child: Stack(
                  fit: StackFit.expand,
                  children: [
                    content!,
                    _ConfirmationLayer(chat: chat, key: ObjectKey(chat)),
                  ],
                ),
              );
            },
          ),
        ),
      ),
    ),
    home: startPage ?? Workbench(chat: chat),
  );
}

/// 键盘升降时只布局可见区域，避免 Android 每帧重新分配渲染表面。
class _KeyboardViewport extends StatelessWidget {
  const _KeyboardViewport(this.chat, this.child);
  final ChatModel chat;
  final Widget child;

  @override
  Widget build(BuildContext context) => ValueListenableBuilder<int>(
    valueListenable: chat.keyboardPixels,
    child: child,
    builder: (context, pixels, content) {
      final media = MediaQuery.of(context);
      final size = media.size;
      final inset = (pixels / media.devicePixelRatio)
          .clamp(0.0, math.max(0.0, size.height - 96.0))
          .toDouble();
      return ColoredBox(
        color: Theme.of(context).scaffoldBackgroundColor,
        child: Padding(
          padding: EdgeInsets.only(bottom: inset),
          child: MediaQuery(
            data: media.copyWith(size: Size(size.width, size.height - inset)),
            child: content!,
          ),
        ),
      );
    },
  );
}

// 应用更新只读本机 APK 的可用版本。它与 DSH 引擎、CLI 升级分开。
String _appUpdate(ChatModel chat) =>
    chat.has('relayOnly') ? '' : chat.text('appUpdateVersion');

class _UpdateMark extends StatelessWidget {
  const _UpdateMark(this.child, this.visible);
  final Widget child;
  final bool visible;
  @override
  Widget build(BuildContext context) {
    if (!visible) return child;
    final colors = Theme.of(context).colorScheme;
    return Semantics(
      label: '豆芽有新版本',
      child: Stack(
        clipBehavior: Clip.none,
        children: [
          child,
          PositionedDirectional(
            end: -3,
            top: -3,
            child: DecoratedBox(
              key: const ValueKey('app-update-dot'),
              decoration: BoxDecoration(
                color: colors.brightness == Brightness.dark
                    ? const Color(0xffff716a)
                    : const Color(0xffe43c43),
                shape: BoxShape.circle,
                border: Border.all(color: colors.surface, width: 1.5),
              ),
              child: const SizedBox.square(dimension: 11),
            ),
          ),
        ],
      ),
    );
  }
}

class _UpdateLink extends StatelessWidget {
  const _UpdateLink(this.version, this.onTap);
  final String version;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    if (version.isEmpty) return const SizedBox.shrink();
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.only(top: 8),
      child: Material(
        color: theme.colorScheme.primary.withValues(alpha: .075),
        borderRadius: BorderRadius.circular(14),
        clipBehavior: Clip.antiAlias,
        child: ListTile(
          contentPadding: const EdgeInsets.symmetric(horizontal: 12),
          minTileHeight: 48,
          horizontalTitleGap: 8,
          minLeadingWidth: 20,
          leading: const Icon(Icons.system_update_rounded, size: 20),
          title: Text('豆芽 $version 可更新', style: theme.textTheme.labelLarge),
          trailing: const Icon(Icons.chevron_right_rounded, size: 20),
          onTap: onTap,
        ),
      ),
    );
  }
}

const _files = ('files', Icons.folder_open_rounded, '文件');
const _browser = ('openBrowser', Icons.language_rounded, '浏览器');
const _navigation = [
  ('workspace', Icons.dashboard_outlined, '工作台'),
  _files,
  _browser,
  ('settings', Icons.settings_outlined, '设置'),
];

typedef _ToolAction = (String, IconData, String);

class _ToolGroup extends StatelessWidget {
  const _ToolGroup({required this.actions, this.title, this.quick = false});
  final List<_ToolAction> actions;
  final String? title;
  final bool quick;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        if (title != null)
          Padding(
            padding: const EdgeInsets.fromLTRB(4, 16, 0, 7),
            child: Text(
              title!,
              style: theme.textTheme.labelMedium?.copyWith(
                color: colors.onSurfaceVariant,
                fontWeight: FontWeight.w600,
              ),
            ),
          ),
        Material(
          color: quick
              ? colors.primaryContainer.withValues(alpha: .33)
              : theme.scaffoldBackgroundColor,
          borderRadius: BorderRadius.circular(18),
          clipBehavior: Clip.antiAlias,
          child: LayoutBuilder(
            builder: (_, bounds) {
              final scale = MediaQuery.textScalerOf(context).scale(14) / 14;
              final minimum = quick ? 74.0 : 139.0;
              final count =
                  (bounds.maxWidth / (minimum * scale.clamp(1.0, 2.5)))
                      .floor()
                      .clamp(1, quick ? actions.length : 2);
              final rows = (actions.length / count).ceil();
              final columns = (actions.length / rows).ceil();
              return Wrap(
                children: [
                  for (final (id, icon, label) in actions)
                    SizedBox(
                      width: bounds.maxWidth / columns,
                      child: InkWell(
                        onTap: () => Navigator.pop(context, id),
                        child: ConstrainedBox(
                          constraints: const BoxConstraints(minHeight: 50),
                          child: quick
                              ? Padding(
                                  padding: const EdgeInsets.symmetric(
                                    vertical: 11,
                                    horizontal: 3,
                                  ),
                                  child: Column(
                                    mainAxisSize: MainAxisSize.min,
                                    children: [
                                      Icon(
                                        icon,
                                        size: 22,
                                        color: colors.primary,
                                      ),
                                      const SizedBox(height: 5),
                                      Text(
                                        label,
                                        textAlign: TextAlign.center,
                                        style: theme.textTheme.labelMedium
                                            ?.copyWith(color: colors.primary),
                                      ),
                                    ],
                                  ),
                                )
                              : Padding(
                                  padding: const EdgeInsets.symmetric(
                                    vertical: 9,
                                    horizontal: 13,
                                  ),
                                  child: Row(
                                    children: [
                                      Icon(
                                        icon,
                                        size: 20,
                                        color: colors.onSurfaceVariant,
                                      ),
                                      const SizedBox(width: 10),
                                      Expanded(
                                        child: Text(
                                          label,
                                          style: theme.textTheme.bodyMedium,
                                        ),
                                      ),
                                    ],
                                  ),
                                ),
                        ),
                      ),
                    ),
                ],
              );
            },
          ),
        ),
      ],
    );
  }
}

class _Shortcut extends StatelessWidget {
  const _Shortcut(
    this.icon,
    this.label,
    this.onTap, {
    this.compact = false,
    this.updateDot = false,
    this.pending = 0,
  });
  final IconData icon;
  final String label;
  final VoidCallback onTap;
  final bool compact;
  final bool updateDot;
  final int pending;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Pressable(
      child: Material(
        color: theme.scaffoldBackgroundColor,
        borderRadius: BorderRadius.circular(12),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: Padding(
            padding: EdgeInsets.symmetric(
              vertical: compact ? 9 : 12,
              horizontal: 3,
            ),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                Badge.count(
                  count: pending,
                  isLabelVisible: pending > 0,
                  smallSize: 5,
                  largeSize: 15,
                  child: _UpdateMark(
                    Icon(
                      icon,
                      color: theme.colorScheme.primary,
                      size: compact ? 21 : 23,
                    ),
                    updateDot,
                  ),
                ),
                SizedBox(height: compact ? 4 : 7),
                FittedBox(
                  fit: BoxFit.scaleDown,
                  child: Text(
                    label,
                    style: theme.textTheme.bodySmall?.copyWith(
                      color: theme.colorScheme.onSurface,
                      fontWeight: FontWeight.w500,
                    ),
                  ),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class Workbench extends StatefulWidget {
  final ChatModel chat;
  const Workbench({super.key, required this.chat});
  @override
  State<Workbench> createState() => _WorkbenchState();
}

class _WorkbenchState extends State<Workbench> {
  GlobalKey<ScaffoldState> get _scaffold => chat.home;
  ChatModel get chat => widget.chat;

  bool _newCliBusy = false;
  MaterialPageRoute<void>? _inbox;
  String _handledNotice = '';

  bool _teamOpen = false;
  Future<void> _showTeam() async {
    if (_teamOpen || !mounted) return;
    _teamOpen = true;
    final owner = chat;
    FocusManager.instance.primaryFocus?.unfocus();
    _scaffold.currentState?.closeDrawer();
    var subscribed = false;
    try {
      subscribed = await owner.tryAction('team', {'op': 'openPanel'});
      if (!subscribed) return;
      if (!mounted || !identical(owner, chat)) return;
      await Navigator.of(context).push<void>(
        MaterialPageRoute<void>(builder: (_) => TeamBoard(chat: owner)),
      );
    } finally {
      // 面板可能在第一帧成员清单返回之前退出。
      if (subscribed && mounted && identical(owner, chat)) {
        await owner.tryAction('team', {'op': 'closePanel'});
      }
      _teamOpen = false;
    }
  }

  void _showInbox() {
    if (_inbox?.isActive == true || !mounted) return;
    FocusManager.instance.primaryFocus?.unfocus();
    _scaffold.currentState?.closeDrawer();
    final owner = chat;
    final route = MaterialPageRoute<void>(
      builder: (_) => TaskInbox(chat: owner),
    );
    _inbox = route;
    unawaited(
      Navigator.of(context).push(route).whenComplete(() {
        if (_inbox == route) _inbox = null;
      }),
    );
  }

  void _openNotice() {
    final owner = chat;
    final id = owner.taskBoard['open'];
    if (id is! String || id.isEmpty || id == _handledNotice) return;
    _handledNotice = id;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted || !identical(owner, chat) || owner.taskBoard['open'] != id)
        return;
      if (_inbox?.isActive == true) {
        Navigator.of(
          context,
        ).popUntil((route) => route == _inbox || route.isFirst);
      } else {
        _showInbox();
      }
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (mounted &&
            identical(chat, owner) &&
            owner.taskBoard['open'] == id &&
            _inbox?.isActive == true) {
          unawaited(owner.action('tasks', {'op': 'shown', 'id': id}));
        }
      });
      WidgetsBinding.instance.ensureVisualUpdate();
    });
  }

  // 新设备先由宿主选中。每次请求只打开一次选择器，不能代用户创建、发消息或启动 DSH。
  void _composeOnSelectedHost(_DrawerHosts hosts) {
    final owner = chat;
    final request = owner.text('hostCompose');
    if (request.isEmpty) return;
    final handled = _consumedHostCompose[owner] ??= <String>{};
    if (!handled.add(request) ||
        owner.has('relayOnly') ||
        hosts.current?.available != true ||
        owner.flag('needsGuide'))
      return;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted ||
          !identical(chat, owner) ||
          chat.text('hostCompose') != request ||
          chat.flag('needsGuide') ||
          chat.has('relayOnly') ||
          ModalRoute.of(context)?.isCurrent != true)
        return;
      final latest = _DrawerHosts(chat);
      if (!hosts.samePage(latest) || latest.current?.available != true) return;
      _scaffold.currentState?.closeDrawer();
      _open('agents');
    });
  }

  Future<void> _newLocalConversation() async {
    if (_newCliBusy) return;
    _newCliBusy = true;
    final source = chat.id;
    final scope = chat.text('agentScope');
    bool current() =>
        mounted &&
        source == chat.id &&
        chat.has('cli') &&
        !_computerSession(chat) &&
        scope.isNotEmpty &&
        scope == chat.text('agentScope');
    try {
      await chat.query('create');
    } on PlatformException catch (error) {
      final details = error.details;
      if (error.code != 'confirm_cli_channel' ||
          details is! Map ||
          details['review'] is! String ||
          details['label'] is! String ||
          details['model'] is! String ||
          details['startDsh'] is! bool) {
        if (mounted) chat.reportActionError(error);
        return;
      }
      if (!mounted || !current()) return;
      final starts = details['startDsh'] == true;
      final answer = await showDialog<bool>(
        context: context,
        animationStyle: panelMotion(context),
        builder: (ctx) => AlertDialog(
          scrollable: true,
          title: Text(starts ? '启动本机 DSH？' : '新对话使用默认渠道？'),
          content: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                details['label'] as String,
                style: Theme.of(ctx).textTheme.titleMedium,
              ),
              Text(details['model'] as String),
              const SizedBox(height: 12),
              Text(starts ? '将使用其中已登录的账号。原对话和草稿保留。' : '这个选择和当前对话不同，原对话和草稿保留。'),
            ],
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: () => Navigator.pop(ctx, true),
              child: Text(starts ? '启动并新建' : '确认新建'),
            ),
          ],
        ),
      );
      if (answer == true && current()) {
        await chat.tryAction('create', {'review': details['review']});
      }
    } on MissingPluginException {
      if (mounted) chat.message('没有连接 Android 宿主');
    } finally {
      _newCliBusy = false;
    }
  }

  void _open(String method) {
    if (method == 'teamBoard') {
      unawaited(_showTeam());
      return;
    }
    if (method == 'tasks') {
      _showInbox();
      return;
    }
    FocusManager.instance.primaryFocus?.unfocus();
    final desktop = chat.desktop;
    if (desktop.isNotEmpty) {
      if (method == 'desktopTerminal') {
        _openDesktopTerminal(context, chat, desktop);
      } else if (method == 'hosts' || method == 'appUpdate') {
        unawaited(chat.action(method));
      } else if (const {
        'create',
        'refresh',
        'files',
        'back',
      }.contains(method)) {
        unawaited(
          chat.desktopAction(desktop, method == 'create' ? 'new' : method),
        );
      }
      return;
    }
    if ((method == 'create' || method == 'refresh') &&
        _waitingComputerDsh(chat)) {
      chat.action('hosts');
    } else if (method == 'create' &&
        chat.has('cli') &&
        !_computerSession(chat)) {
      unawaited(_newLocalConversation());
    } else if (method == 'model') {
      showModelPicker(context, chat);
    } else if (method == 'agents' ||
        (method == 'create' &&
            (chat.has('sshOnly') || _chooseAgentFirst(chat)) &&
            !chat.has('cli'))) {
      chooseAgent(context, chat);
    } else if (method == 'closeCurrent') {
      final active = _currentAgent(chat);
      if (active != null) closeExternal(context, chat, active);
    } else if (method == 'agentTools') {
      showAgentTools(context, chat);
    } else if (method == 'customCli' && _localCustomAvailable(chat)) {
      _pushHub(context, _CustomCliPage(chat));
    } else if (method == 'agentUpdate') {
      if (chat.has('cli') && !chat.has('relayOnly')) {
        chooseAgent(context, chat, updateProgram: chat.text('program'));
      }
    } else if (method == 'dshUpdate') {
      if (!chat.has('remote') && !chat.has('sshOnly')) {
        _pushHub(context, _RuntimePage(chat));
        if (!chat.has('busy')) chat.action('hubCheck');
      }
    } else if (method == 'settings') {
      showDouyaSettings(context, chat);
    } else if (method == 'workspace') {
      showDouyaWorkspace(context, chat);
    } else if (method == 'runtime') {
      _pushHub(context, _RuntimePage(chat));
    } else if (method == 'details' || method == 'progress') {
      if (chat.id.isNotEmpty)
        _pushHub(
          context,
          _SessionDetails(chat, progress: method == 'progress'),
        );
    } else if (method == 'permissions') {
      _showPermissions(context, chat);
    } else if (method == 'accounts') {
      showAccounts(context, chat);
    } else if (method == 'extensions') {
      showExtensions(context, chat);
    } else if (method == 'licenses') {
      showLicensePage(
        context: context,
        applicationName: '豆芽',
        applicationIcon: const _Sprout(size: 48),
      );
    } else if (method == 'approval') {
      reviewPermission(context, chat);
    } else if (method == 'peers') {
      Navigator.push(
        context,
        MaterialPageRoute<void>(builder: (_) => PeerPage(chat: chat)),
      );
    } else if (method == 'terminal' && _computerSession(chat)) {
      _openComputerTerminal(context, chat);
    } else if (method == 'terminal' && _useLocalTerminal(chat)) {
      _localTerminal(context, chat);
    } else if (method == 'terminal' || method == 'team' || method == 'voice') {
      if (chat.id.isEmpty) {
        chat.message('请先新建或选择对话');
        return;
      }
      void select(String id) {
        chat.navigator.currentState?.popUntil((route) => route.isFirst);
        chat.action('select', {'target': id});
      }

      final page = switch (method) {
        'terminal' => TerminalPage(sessionId: chat.id, onSession: select),
        'team' => TeamPage(sessionId: chat.id, onSession: select),
        _ => CallPage(chat: chat),
      };
      Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => page));
    } else {
      chat.action(method);
    }
  }

  Future<void> _menu() async {
    FocusManager.instance.primaryFocus?.unfocus();
    final source = chat.id;
    final origin = _accountHost(chat);
    final available = source.isNotEmpty;
    final nativeDsh = chat.has('online') && !chat.has('cli');
    final relay = chat.has('relayOnly');
    final cli = chat.has('cli');
    final shortcuts = <_ToolAction>[
      if (relay) ...[
        ('model', Icons.tune_rounded, '切换模型'),
        if (available) ('details', Icons.timeline_rounded, '会话详情'),
      ] else ...[
        _files,
        _browser,
        if ((available && nativeDsh) ||
            _hasSshTerminal(chat) ||
            _hasComputerDshTerminal(chat) ||
            _useLocalTerminal(chat))
          ('terminal', Icons.terminal_rounded, '终端'),
      ],
      if (available) ('voice', Icons.graphic_eq_rounded, '语音通话'),
    ];
    final showDsh =
        !cli &&
        !chat.has('remote') &&
        !chat.has('sshOnly') &&
        _dshInstalled(chat);
    final conversation = <_ToolAction>[
      if (relay) ...[
        ('refresh', Icons.refresh_rounded, '刷新对话'),
        ('hosts', Icons.link_off_rounded, '断开连接'),
      ] else ...[
        ('accounts', Icons.manage_accounts_outlined, '账号与模型'),
        if (cli && chat.has('agentToolsAvailable'))
          ('agentTools', Icons.admin_panel_settings_outlined, '工具权限'),
        if (nativeDsh) ('manage', Icons.tune_rounded, '模型与会话'),
        ('agents', Icons.swap_horiz_rounded, '选择 Agent'),
        if (available) ('details', Icons.timeline_rounded, '会话详情'),
        if (cli &&
            chat.text('program').isNotEmpty &&
            chat.text('program') != 'CUSTOM')
          ('agentUpdate', Icons.system_update_alt_rounded, '更新 Agent'),
        if (cli &&
            chat.text('program') == 'CUSTOM' &&
            _localCustomAvailable(chat))
          ('customCli', Icons.terminal_rounded, '管理自定义 CLI'),
        if (_currentAgent(chat) != null)
          ('closeCurrent', Icons.power_settings_new_rounded, '关闭 Agent'),
        if (showDsh) ('dshUpdate', Icons.system_update_alt_rounded, '更新 DSH'),
        if (showDsh && nativeDsh)
          ('hubStop', Icons.power_settings_new_rounded, '关闭 DSH'),
      ],
    ];
    final workspace = <_ToolAction>[
      if (!relay) ...[
        ('extensions', Icons.extension_outlined, 'MCP 与技能'),
        ('peers', Icons.groups_outlined, '并行协作'),
        ('phone', Icons.phone_android_rounded, '手机协助'),
        ('browser', Icons.picture_in_picture_alt_rounded, '浏览器小窗'),
        (
          'hosts',
          Icons.dns_outlined,
          chat.has('remote') || chat.has('sshOnly') ? '远程主机' : '连接电脑',
        ),
        if (available && nativeDsh) ('team', Icons.hub_outlined, 'Agent 团队'),
      ],
    ];
    final result = await showModalBottomSheet<String>(
      context: context,
      sheetAnimationStyle: panelMotion(context),
      showDragHandle: true,
      isScrollControlled: true,
      builder: (ctx) {
        final theme = Theme.of(ctx);
        return ConstrainedBox(
          constraints: BoxConstraints(
            maxHeight: MediaQuery.sizeOf(ctx).height * .82,
          ),
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text('对话工具', style: theme.textTheme.titleLarge),
                    ),
                    if (!relay &&
                        (!chat.has('sshOnly') || chat.has('cli')) &&
                        (chat.has('cli') ||
                            chat.has('remote') ||
                            _dshInstalled(chat)))
                      TextButton.icon(
                        onPressed: () => Navigator.pop(ctx, 'refresh'),
                        icon: const Icon(Icons.refresh_rounded, size: 18),
                        label: const Text('重新连接'),
                      ),
                  ],
                ),
                if (!chat.flag('simple'))
                  Text(_hostLabel(chat), style: theme.textTheme.bodySmall),
                if (!relay)
                  ListenableBuilder(
                    listenable: chat,
                    builder: (_, _) => _UpdateLink(
                      _appUpdate(chat),
                      () => Navigator.pop(ctx, 'appUpdate'),
                    ),
                  ),
                const SizedBox(height: 10),
                _ToolGroup(actions: shortcuts, quick: true),
                _ToolGroup(
                  title: relay ? '远程连接' : '当前对话',
                  actions: conversation,
                ),
                if (workspace.isNotEmpty)
                  _ToolGroup(title: '工作台', actions: workspace),
                const SizedBox(height: 8),
                for (final (id, icon, label) in [
                  if (!relay) ('settings', Icons.settings_outlined, '设置'),
                  ('licenses', Icons.description_outlined, '开源许可'),
                ])
                  ListTile(
                    contentPadding: const EdgeInsets.symmetric(horizontal: 4),
                    leading: Icon(icon),
                    title: Text(label),
                    trailing: const Icon(Icons.chevron_right_rounded),
                    onTap: () => Navigator.pop(ctx, id),
                  ),
              ],
            ),
          ),
        );
      },
    );
    if (mounted &&
        result != null &&
        chat.id == source &&
        origin == _accountHost(chat))
      _open(result);
  }

  @override
  Widget build(BuildContext context) {
    final viewport = MediaQuery.sizeOf(context);
    // 侧栏只占用宽屏空间，手机上通过左上角或从屏幕边缘滑动打开。
    final wide = viewport.width >= 840;
    final headerHeight = math.min(56.0, viewport.height * .30);
    return ListenableBuilder(
      listenable: chat,
      builder: (context, _) {
        // 宿主还未送达首帧，暂不猜测选择了哪台主机、是否需要安装。
        if (!chat.hasFrame) {
          return const Scaffold(body: Center(child: _Sprout(size: 52)));
        }
        final hosts = _DrawerHosts(chat);
        final desktop = chat.desktop;
        _openNotice();
        if (desktop.isEmpty && _inbox?.isActive != true)
          _composeOnSelectedHost(hosts);
        if (desktop.isEmpty && chat.flag('needsGuide'))
          return DouyaSetup(chat: chat);
        final id = chat.id;
        final starting =
            chat.has('serviceStarting') &&
            !chat.has('cli') &&
            !_computerSession(chat);
        final failed =
            chat.has('serviceFailed') &&
            !chat.has('cli') &&
            !_computerSession(chat) &&
            !chat.has('online') &&
            !chat.has('busy');
        final issue = starting ? '' : chat.text('modelIssue').trim();
        final composeError = starting || id.isEmpty
            ? ''
            : chat.text('composeError').trim();
        final notice = starting || id.isEmpty ? '' : chat.text('notice').trim();
        final alert = composeError.isNotEmpty
            ? composeError
            : issue.isNotEmpty
            ? issue
            : notice == '已发送'
            ? ''
            : notice;
        final tiny = viewport.height < 226 || viewport.width < 265;
        final toolsHeight = math.min(44.0, viewport.height * .22);
        final compose = id.isNotEmpty || chat.preparingDraft;
        final showAccess = !compose;
        final progressHeight = math.min(2.0, viewport.height * .05);
        final statusHeight = alert.isNotEmpty && !tiny ? 42.0 : 0.0;
        final remaining = math.max(
          0.0,
          viewport.height -
              headerHeight -
              progressHeight -
              (showAccess ? toolsHeight : 0) -
              statusHeight,
        );
        final access = ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 820),
          child: Padding(
            padding: EdgeInsets.symmetric(
              horizontal: viewport.width < 300 ? 8 : 16,
            ),
            child: _ModelActions(chat: chat, height: toolsHeight),
          ),
        );
        final drawer = _Sessions(
          key: _DrawerKey((chat, hosts.current?.anchor, chat.has('relayOnly'))),
          hosts: hosts,
          chat: chat,
          wide: wide,
          onOpen: (method) {
            // 新页面由主页打开，避免回调依赖已收起的抽屉。
            if (!wide) _scaffold.currentState?.closeDrawer();
            _open(method);
          },
        );
        if (desktop.isNotEmpty) {
          return Scaffold(
            key: _scaffold,
            drawerEdgeDragWidth: 32,
            drawer: wide
                ? null
                : Drawer(
                    width: (viewport.width - 24).clamp(0.0, 320.0),
                    child: drawer,
                  ),
            body: StudioBackdrop(
              child: Row(
                children: [
                  if (wide) SizedBox(width: 296, child: drawer),
                  Expanded(
                    child: _NetworkChat(
                      key: _DrawerKey((
                        desktop['id'],
                        desktop['ticket'],
                        desktop['session'],
                      )),
                      chat: chat,
                      desk: desktop,
                      wide: wide,
                    ),
                  ),
                ],
              ),
            ),
          );
        }
        final source = chat.text('agent');
        final placeholder = source == 'DSH' && !chat.has('cli');
        final idlePhone =
            placeholder &&
            !_computerSession(chat) &&
            (!_dshInstalled(chat) ||
                (_idleModelSelection(chat) && !starting && !failed));
        final agent = placeholder && _chooseComputerAgent(chat)
            ? 'SSH'
            : _chooseAgentFirst(chat) || idlePhone
            ? '豆芽'
            : source;
        final name = chat.text('title');
        final host = _hostLabel(chat);
        final detail = [
          if (agent.isNotEmpty) agent,
          if (starting)
            '正在启动'
          else if (failed)
            '启动未完成'
          else if (chat.has('running'))
            chat.has('thinking') ? '正在思考' : '回复中'
          else if (chat.has('loading') || chat.checkingModel)
            '连接中'
          else
            host,
        ].join(' · ');
        return Scaffold(
          key: _scaffold,
          drawerEdgeDragWidth: 32,
          drawer: wide
              ? null
              : Drawer(
                  width: (viewport.width - 24).clamp(0.0, 320.0),
                  child: drawer,
                ),
          body: StudioBackdrop(
            child: Row(
              children: [
                if (wide) SizedBox(width: 296, child: drawer),
                Expanded(
                  child: Column(
                    children: [
                      SizedBox(
                        height: headerHeight,
                        child: Padding(
                          padding: EdgeInsets.symmetric(
                            horizontal: viewport.width < 320 ? 2 : 8,
                          ),
                          child: IconButtonTheme(
                            data: IconButtonThemeData(
                              style: IconButton.styleFrom(
                                shape: const CircleBorder(),
                                iconSize: 21,
                                backgroundColor: Theme.of(
                                  context,
                                ).colorScheme.surface.withValues(alpha: .88),
                                elevation: 2,
                                shadowColor: const Color(0x35305f55),
                                minimumSize: const Size.square(40),
                                tapTargetSize: MaterialTapTargetSize.padded,
                              ),
                            ),
                            child: Row(
                              children: [
                                if (!wide)
                                  IconButton(
                                    tooltip: '对话列表',
                                    icon: _UpdateMark(
                                      const Icon(Icons.menu_rounded),
                                      _appUpdate(chat).isNotEmpty,
                                    ),
                                    onPressed: () =>
                                        _scaffold.currentState?.openDrawer(),
                                  ),
                                Expanded(
                                  child: Align(
                                    alignment: Alignment.centerLeft,
                                    child: _SessionSelector(
                                      title: name.isNotEmpty ? name : '新对话',
                                      detail: detail,
                                      live: chat.has('live'),
                                      relay: chat.has('relayOnly'),
                                      onTap: () => _open(
                                        chat.has('relayOnly')
                                            ? 'hosts'
                                            : 'agents',
                                      ),
                                    ),
                                  ),
                                ),
                                if (!chat.has('relayOnly') &&
                                    !chat.flag('simple') &&
                                    id.isNotEmpty &&
                                    viewport.width >= 365)
                                  IconButton(
                                    tooltip: chat.has('cli') ? '并行协作' : '终端',
                                    icon: Icon(
                                      chat.has('cli')
                                          ? Icons.groups_outlined
                                          : Icons.terminal_rounded,
                                      size: 21,
                                    ),
                                    onPressed: () => _open(
                                      chat.has('cli') ? 'peers' : 'terminal',
                                    ),
                                  ),
                                if (viewport.width >= 320 &&
                                    !chat.has('relayOnly') &&
                                    _currentAgent(chat) != null)
                                  IconButton(
                                    tooltip: '关闭 Agent',
                                    icon: const Icon(
                                      Icons.power_settings_new_rounded,
                                    ),
                                    onPressed: () => _open('closeCurrent'),
                                  )
                                else if (viewport.width >= 358 &&
                                    id.isNotEmpty &&
                                    chat.flag('simple'))
                                  IconButton(
                                    tooltip: '打开通话',
                                    icon: const Icon(Icons.call_outlined),
                                    onPressed: () => _open('voice'),
                                  ),
                                if (viewport.width >= 280)
                                  IconButton(
                                    tooltip: '新对话',
                                    icon: const Icon(
                                      Icons.edit_square,
                                      size: 21,
                                    ),
                                    onPressed: chat.has('creating')
                                        ? null
                                        : () => _open('create'),
                                  ),
                                if (failed && viewport.width >= 300)
                                  IconButton(
                                    tooltip: '查看启动状态',
                                    icon: const Icon(
                                      Icons.info_outline_rounded,
                                    ),
                                    onPressed: () => _open('runtime'),
                                  ),
                                IconButton(
                                  tooltip: '更多功能',
                                  icon: const Icon(Icons.more_horiz_rounded),
                                  onPressed: _menu,
                                ),
                              ],
                            ),
                          ),
                        ),
                      ),
                      SizedBox(
                        height: progressHeight,
                        child:
                            starting ||
                                chat.has('loading') ||
                                chat.checkingModel ||
                                chat.has('creating')
                            ? const LinearProgressIndicator()
                            : null,
                      ),
                      if (statusHeight > 0)
                        SizedBox(
                          height: statusHeight,
                          child: Padding(
                            padding: const EdgeInsets.symmetric(horizontal: 18),
                            child: _Notice(
                              message: alert,
                              label: alert == issue ? '切换' : '关闭',
                              onTap: () =>
                                  _open(alert == issue ? 'model' : 'dismiss'),
                            ),
                          ),
                        ),
                      if (showAccess) access,
                      Expanded(
                        child: Center(
                          child: ConstrainedBox(
                            constraints: const BoxConstraints(maxWidth: 820),
                            child: _SessionView(
                              id: id,
                              child: Conversation(
                                key: ValueKey(id),
                                chat: chat,
                                open: _open,
                              ),
                            ),
                          ),
                        ),
                      ),
                      if (compose) ...[
                        ConstrainedBox(
                          constraints: BoxConstraints(
                            maxWidth: 820,
                            maxHeight: math.min(
                              math.max(100.0, viewport.height * .56),
                              remaining,
                            ),
                          ),
                          child: switch (chat.localToolRequest) {
                            final Wire card => _LocalToolCard(
                              key: ValueKey(card['request']),
                              chat: chat,
                              request: card,
                            ),
                            null => switch (chat.projectEdit) {
                              final Wire edit
                                  when !chat.has('running') &&
                                      !chat.has('loading') &&
                                      !chat.has('sending') =>
                                _ProjectEditCard(
                                  key: ValueKey(edit['id']),
                                  chat: chat,
                                  edit: edit,
                                ),
                              _ => Composer(chat: chat, open: _open),
                            },
                          },
                        ),
                      ],
                    ],
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }
}

// 只为新会话做入场，旧消息立即卸载，不与新主机的内容叠显。
class _SessionView extends StatefulWidget {
  const _SessionView({required this.id, required this.child});
  final String id;
  final Widget child;
  @override
  State<_SessionView> createState() => _SessionViewState();
}

class _SessionViewState extends State<_SessionView>
    with SingleTickerProviderStateMixin {
  late final _arrival = AnimationController(
    value: 1,
    duration: const Duration(milliseconds: 180),
    vsync: this,
  );
  late final _progress = _arrival.drive(CurveTween(curve: Curves.easeOutCubic));
  late final _offset = _progress.drive(
    Tween(begin: const Offset(0, .015), end: Offset.zero),
  );

  @override
  void didUpdateWidget(_SessionView oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.id == oldWidget.id) return;
    if (MediaQuery.disableAnimationsOf(context)) {
      _arrival.value = 1;
    } else {
      _arrival.forward(from: 0);
    }
  }

  @override
  void dispose() {
    _arrival.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => FadeTransition(
    opacity: _progress,
    child: SlideTransition(position: _offset, child: widget.child),
  );
}

String _hostLabel(ChatModel chat) {
  final name = chat.text('host').trim();
  if (!chat.has('remote') && !chat.has('sshOnly')) return '这台手机';
  return name.isEmpty ? '远程主机' : '远程主机 $name';
}

class _SessionSelector extends StatelessWidget {
  const _SessionSelector({
    required this.title,
    required this.detail,
    required this.live,
    required this.relay,
    required this.onTap,
  });
  final String title;
  final String detail;
  final bool live;
  final bool relay;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Tooltip(
      message: relay ? '返回我的电脑' : '切换 Agent',
      child: Material(
        color: colors.surface,
        shape: const StadiumBorder(),
        elevation: 3,
        shadowColor: const Color(0x35305f55),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 2),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Flexible(
                  child: Column(
                    mainAxisSize: MainAxisSize.min,
                    crossAxisAlignment: CrossAxisAlignment.start,
                    children: [
                      Flexible(
                        child: Text(
                          title,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: theme.textTheme.titleMedium?.copyWith(
                            fontSize: 15,
                            height: 1.15,
                          ),
                        ),
                      ),
                      Flexible(
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Icon(
                              Icons.circle,
                              size: 7,
                              color: live
                                  ? colors.primary
                                  : colors.onSurfaceVariant,
                            ),
                            const SizedBox(width: 5),
                            Flexible(
                              child: Text(
                                detail,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: theme.textTheme.bodySmall,
                              ),
                            ),
                          ],
                        ),
                      ),
                    ],
                  ),
                ),
                const SizedBox(width: 6),
                Icon(
                  Icons.expand_more_rounded,
                  color: colors.onSurfaceVariant,
                  size: 18,
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

class _Sessions extends StatefulWidget {
  final _DrawerHosts hosts;
  final ChatModel chat;
  final bool wide;
  final ValueChanged<String> onOpen;
  const _Sessions({
    super.key,
    required this.hosts,
    required this.chat,
    required this.wide,
    required this.onOpen,
  });
  @override
  State<_Sessions> createState() => _SessionsState();
}

enum _SessionFilter {
  all('全部'),
  active('运行中'),
  attention('待确认'),
  archived('已归档');

  const _SessionFilter(this.label);
  final String label;
  bool accepts(Wire row) => switch (this) {
    _SessionFilter.all => true,
    _SessionFilter.active =>
      row['running'] == true || row['loading'] == true || _isOpenAgent(row),
    _SessionFilter.attention =>
      row['pending'] == true || row['attention'] == true,
    _SessionFilter.archived => row['archived'] == true,
  };
}

class _SessionsState extends State<_Sessions> with _DeviceBrowser {
  _SessionFilter _status = _SessionFilter.all;
  final _list = ScrollController();

  void _refine(VoidCallback change) {
    setState(() {
      change();
      _refineDevices(
        _search.text.trim().isNotEmpty || _status != _SessionFilter.all,
      );
    });
    if (_list.hasClients && _list.offset > 0) _list.jumpTo(0);
  }

  final _header = GlobalKey();
  final _search = TextEditingController();

  @override
  void dispose() {
    _list.dispose();
    _search.dispose();
    super.dispose();
  }

  void pick(String method, [Wire args = const {}]) {
    FocusManager.instance.primaryFocus?.unfocus();
    if (!widget.wide) Navigator.pop(context);
    widget.chat.action(method, args);
  }

  Future<void> rename(Wire item) async {
    final origin = widget.hosts;
    var text = item['title'] as String;
    final name = await showDialog<String>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (ctx) => AlertDialog(
        title: const Text('重命名对话'),
        content: TextFormField(
          initialValue: text,
          onChanged: (value) => text = value,
          autofocus: true,
          maxLength: 100,
          onFieldSubmitted: (name) => Navigator.pop(ctx, name),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, text),
            child: const Text('保存'),
          ),
        ],
      ),
    );
    if (name != null &&
        name.trim().isNotEmpty &&
        mounted &&
        !_hostPending &&
        origin.active(widget.chat, item)) {
      widget.chat.action('rename', {
        'target': item['id'],
        'title': name.trim(),
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    final chat = widget.chat;
    final colors = Theme.of(context).colorScheme;
    final filter = _search.text.trim().toLowerCase();
    final hosts = widget.hosts;
    final multiple = hosts.multiple;
    final localQuery =
        multiple &&
            _drawerMatch(filter, [hosts.current?.name, hosts.current?.kind])
        ? ''
        : filter;
    final localBusy = hosts.inTransition || _hostPending;
    final board = chat.taskBoard;
    final attention = records(
      board['items'],
    ).where((row) => row['state'] == 'waiting' && row['online'] == true).length;
    final desktop = chat.desktop;
    final hasComputerArchive =
        desktop['phase'] == 'online' &&
        _networkMap(desktop['care'])['archive'] == true;
    void chooseStatus(_SessionFilter desired) {
      if (desired != _SessionFilter.archived || desktop.isEmpty) {
        _refine(() => _status = desired);
        return;
      }
      // 电脑归档保存在原设备，需按授权单独分页。当前目录中的已结束对话仍属于普通列表。
      final current = chat.desktop;
      if (!mounted ||
          localBusy ||
          !hasComputerArchive ||
          current['ticket'] != desktop['ticket'] ||
          current['id'] != desktop['id'] ||
          current['phase'] != 'online' ||
          _networkMap(current['care'])['archive'] != true) {
        return;
      }
      FocusManager.instance.primaryFocus?.unfocus();
      final nav = Navigator.of(context);
      if (!widget.wide) chat.home.currentState?.closeDrawer();
      unawaited(
        nav.push(
          MaterialPageRoute<void>(
            builder: (_) =>
                DesktopCare(chat: chat, shown: desktop, openArchive: true),
          ),
        ),
      );
    }

    final remoteRows = desktop.isEmpty
        ? const <Wire>[]
        : _networkSessions(hosts.current);
    final list = (desktop.isEmpty ? chat.sessions : remoteRows)
        .where(
          (s) =>
              _status.accepts(s) &&
              (localQuery.isEmpty ||
                  _drawerMatch(localQuery, [
                    s['title'],
                    s['cwd'],
                    s['model'],
                    s['draftHint'],
                    s['name'],
                    s['agent'],
                    s['program'],
                    if (desktop.isEmpty && s['external'] != true) 'DSH',
                  ])),
        )
        .toList();
    final deviceRows = _deviceSlivers(
      filter,
      _status,
      list.isNotEmpty,
      () => pick('hosts'),
    );
    final filtering = filter.isNotEmpty || _status != _SessionFilter.all;
    final showFilters =
        _status != _SessionFilter.all ||
        multiple ||
        chat.sessions.any(_SessionFilter.active.accepts) ||
        chat.sessions.any(_SessionFilter.archived.accepts) ||
        chat.sessions.any(_SessionFilter.attention.accepts);
    final short =
        MediaQuery.sizeOf(context).height < (showFilters ? 420 : 340) ||
        MediaQuery.textScalerOf(context).scale(14) > 20;
    final connect =
        !chat.has('relayOnly') &&
        !_computerSession(chat) &&
        (hosts.rows.isEmpty || hosts.current?.phone == true);
    final host = Column(
      children: [
        const Divider(),
        ListTile(
          leading: Icon(
            connect
                ? Icons.add_link_rounded
                : chat.has('remote') || chat.has('sshOnly')
                ? Icons.dns_outlined
                : Icons.phone_android_rounded,
          ),
          title: Text(
            connect
                ? '连接电脑'
                : hosts.rows.isNotEmpty
                ? '管理设备'
                : _hostLabel(chat),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          trailing: const Icon(Icons.unfold_more),
          onTap: () => pick('hosts'),
        ),
      ],
    );
    // 键盘压缩窗口时移动同一棵子树，保留搜索焦点。
    final header = Padding(
      key: _header,
      padding: const EdgeInsets.fromLTRB(12, 4, 12, 10),
      child: Column(
        children: [
          Row(
            children: [
              if (multiple) ...[
                Expanded(
                  child: _DeviceHeader(hosts, _devicesOpen, () {
                    FocusManager.instance.primaryFocus?.unfocus();
                    setState(() => _devicesOpen = !_devicesOpen);
                    if (_list.hasClients) _list.jumpTo(0);
                  }),
                ),
                const SizedBox(width: 8),
              ] else ...[
                const _Sprout(size: 32),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    '豆芽',
                    style: Theme.of(context).textTheme.titleLarge,
                    maxLines: 1,
                    overflow: TextOverflow.ellipsis,
                  ),
                ),
              ],
              if (chat.teamBoard.isNotEmpty) ...[
                Tooltip(
                  message: '跨设备协作',
                  child: TextButton(
                    style: TextButton.styleFrom(
                      minimumSize: const Size(48, 48),
                      padding: const EdgeInsets.symmetric(horizontal: 6),
                    ),
                    onPressed: localBusy
                        ? null
                        : () => widget.onOpen('teamBoard'),
                    child: Badge(
                      isLabelVisible: chat.teamBoard['active'] == true,
                      child: const Text(
                        '协作',
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                    ),
                  ),
                ),
                const SizedBox(width: 4),
              ],
              IconButton.filled(
                tooltip: '新对话',
                style: multiple
                    ? IconButton.styleFrom(minimumSize: const Size.square(48))
                    : null,
                onPressed:
                    (desktop.isEmpty
                            ? chat.has('creating')
                            : desktop['phase'] != 'online') ||
                        localBusy
                    ? null
                    : () {
                        if (mounted && !_hostPending && hosts.active(chat))
                          widget.onOpen('create');
                      },
                icon: const Icon(Icons.edit_square, size: 20),
              ),
            ],
          ),
          const SizedBox(height: 8),
          Row(
            spacing: 6,
            children: [
              if (board.isNotEmpty)
                Expanded(
                  child: _Shortcut(
                    Icons.inbox_outlined,
                    '任务',
                    () => widget.onOpen('tasks'),
                    compact: true,
                    pending: attention,
                  ),
                ),
              for (final (method, icon, label)
                  in (desktop.isNotEmpty
                      ? _networkShortcuts(desktop)
                      : chat.has('relayOnly')
                      ? const [
                          ('model', Icons.tune_rounded, '模型'),
                          ('refresh', Icons.refresh_rounded, '刷新'),
                          ('hosts', Icons.link_off_rounded, '断开'),
                        ]
                      : _navigation))
                Expanded(
                  child: _Shortcut(
                    icon,
                    label,
                    () => widget.onOpen(method),
                    compact: true,
                    updateDot:
                        method == 'settings' && _appUpdate(chat).isNotEmpty,
                  ),
                ),
            ],
          ),
          _UpdateLink(_appUpdate(chat), () => widget.onOpen('appUpdate')),
          const SizedBox(height: 12),
          TextField(
            controller: _search,
            onChanged: (_) => _refine(() {}),
            decoration: InputDecoration(
              hintText: multiple ? '搜索设备、助手或对话' : '搜索对话或目录',
              prefixIcon: const Icon(Icons.search_rounded),
              suffixIcon: _search.text.isEmpty
                  ? null
                  : IconButton(
                      tooltip: '清空搜索',
                      icon: const Icon(Icons.close_rounded, size: 18),
                      onPressed: () => _refine(_search.clear),
                    ),
              filled: true,
              isDense: true,
              fillColor: colors.surfaceContainerLow,
              border: const OutlineInputBorder(
                borderSide: BorderSide.none,
                borderRadius: BorderRadius.all(Radius.circular(12)),
              ),
            ),
          ),
          if (showFilters) ...[
            const SizedBox(height: 8),
            SizedBox(
              width: double.infinity,
              child: DecoratedBox(
                decoration: BoxDecoration(
                  color: colors.surfaceContainerLow,
                  borderRadius: BorderRadius.circular(12),
                ),
                child: SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  child: Row(
                    children: [
                      for (final status in _SessionFilter.values)
                        if (status != _SessionFilter.archived ||
                            desktop.isEmpty ||
                            hasComputerArchive)
                          Semantics(
                            selected: _status == status,
                            child: TextButton(
                              style: TextButton.styleFrom(
                                minimumSize: Size(56, multiple ? 48 : 40),
                                padding: const EdgeInsets.symmetric(
                                  horizontal: 10,
                                ),
                                tapTargetSize: MaterialTapTargetSize.shrinkWrap,
                                textStyle: const TextStyle(
                                  fontSize: 13,
                                  fontWeight: FontWeight.w500,
                                ),
                                backgroundColor: _status == status
                                    ? colors.secondaryContainer
                                    : null,
                                foregroundColor: _status == status
                                    ? colors.primary
                                    : colors.onSurfaceVariant,
                              ),
                              onPressed: () => chooseStatus(status),
                              child: Row(
                                mainAxisSize: MainAxisSize.min,
                                children: [
                                  Text(status.label),
                                  if (status == _SessionFilter.attention &&
                                      (chat.sessions.any(status.accepts) ||
                                          multiple && hosts.attention > 0))
                                    Padding(
                                      padding: const EdgeInsets.only(left: 4),
                                      child: Badge(
                                        backgroundColor: colors.error,
                                      ),
                                    ),
                                ],
                              ),
                            ),
                          ),
                    ],
                  ),
                ),
              ),
            ),
          ],
        ],
      ),
    );
    return Material(
      color: colors.surface,
      child: Column(
        children: [
          if (!short) header,
          Expanded(
            // 窄屏键盘弹出时整栏滚动，长对话列表仍按视口加载。
            child: CustomScrollView(
              controller: _list,
              primary: false,
              keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
              slivers: [
                if (short) ...[
                  SliverToBoxAdapter(child: header),
                  if (!multiple) SliverToBoxAdapter(child: host),
                ],
                ...deviceRows,
                if (list.isEmpty && !(filtering && deviceRows.isNotEmpty))
                  SliverToBoxAdapter(
                    child: Padding(
                      padding: const EdgeInsets.symmetric(vertical: 24),
                      child: Center(
                        child: Text(
                          filter.isNotEmpty
                              ? '没有匹配的对话'
                              : _status == _SessionFilter.all
                              ? '暂无对话'
                              : '没有${_status.label}的对话',
                          style: Theme.of(context).textTheme.bodySmall,
                        ),
                      ),
                    ),
                  )
                else
                  SliverPadding(
                    padding: const EdgeInsets.symmetric(horizontal: 8),
                    sliver: SliverList.builder(
                      itemCount: list.length,
                      itemBuilder: (context, i) {
                        final item = list[i];
                        if (desktop.isNotEmpty) {
                          return _NetworkSessionTile(
                            desk: desktop,
                            item: item,
                            onTap: localBusy
                                ? null
                                : () {
                                    if (!mounted ||
                                        _hostPending ||
                                        !hosts.active(chat))
                                      return;
                                    if (!widget.wide)
                                      chat.home.currentState?.closeDrawer();
                                    unawaited(
                                      chat.desktopAction(desktop, 'select', {
                                        'target': item['id'],
                                      }),
                                    );
                                  },
                          );
                        }
                        final archived = item['archived'] == true;
                        final external = archived || item['external'] == true;
                        final hint = item['draftHint'] as String?;
                        final detail = [
                          if (item['loading'] == true)
                            '正在启动'
                          else if (archived)
                            '已归档 · 点按继续'
                          else if (item['needsAnswer'] == true)
                            '待回答'
                          else if (item['pending'] == true)
                            '待授权'
                          else if (item['running'] == true)
                            '运行中'
                          else if (_isOpenAgent(item))
                            '已打开',
                          if (item['hasDraft'] == true && hint == null) '草稿',
                          if (item['name'] is String &&
                              item['name'] != item['cwd'])
                            item['name'],
                          if (item['cwd'] != null) item['cwd'],
                          if (item['model'] is String &&
                              (item['model'] as String).isNotEmpty)
                            _modelLabel(item['model']),
                        ].join(' · ');
                        return ListTile(
                          shape: RoundedRectangleBorder(
                            borderRadius: BorderRadius.circular(14),
                          ),
                          key: _DrawerKey((
                            hosts.origin,
                            item['id'],
                            item['connection'],
                            archived,
                          )),
                          enabled: !localBusy,
                          selected: item['id'] == chat.id,
                          selectedTileColor: colors.secondaryContainer,
                          title: Text(
                            hint == null ? item['title'] : '草稿 · $hint',
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                          ),
                          subtitle: detail.isEmpty
                              ? null
                              : Text(
                                  detail,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                ),
                          trailing: external
                              ? IconButton(
                                  tooltip: archived ? '删除归档' : '关闭此 Agent',
                                  icon: Icon(
                                    archived
                                        ? Icons.delete_outline_rounded
                                        : Icons.close,
                                    size: 20,
                                  ),
                                  onPressed: localBusy
                                      ? null
                                      : () {
                                          if (mounted &&
                                              context.mounted &&
                                              !_hostPending &&
                                              hosts.active(chat, item)) {
                                            closeExternal(context, chat, item);
                                          }
                                        },
                                )
                              : item['running'] == true
                              ? Icon(Icons.graphic_eq, color: colors.primary)
                              : null,
                          onTap: localBusy
                              ? null
                              : () {
                                  if (!mounted ||
                                      _hostPending ||
                                      !hosts.active(chat, item))
                                    return;
                                  pick(archived ? 'resumeAgent' : 'select', {
                                    'target': item['id'],
                                  });
                                },
                          onLongPress: archived || localBusy
                              ? null
                              : () {
                                  if (mounted &&
                                      !_hostPending &&
                                      hosts.active(chat, item))
                                    rename(item);
                                },
                        );
                      },
                    ),
                  ),
              ],
            ),
          ),
          if (!short && !multiple) host,
        ],
      ),
    );
  }
}

/// 与桌面图标共用豆芽轮廓，深浅主题下保留两片叶子的层次。
class _Sprout extends StatelessWidget {
  final double size;
  const _Sprout({required this.size});
  @override
  Widget build(BuildContext context) => CustomPaint(
    size: Size.square(size),
    painter: _SproutPainter(Theme.of(context).colorScheme),
  );
}

class _SproutPainter extends CustomPainter {
  final ColorScheme colors;
  _SproutPainter(this.colors);
  @override
  void paint(Canvas c, Size size) {
    c.scale(size.width / 64);
    final brush = Paint()
      ..color = colors.brightness == Brightness.dark
          ? const Color(0xffade777)
          : const Color(0xff78b735);
    c.drawPath(
      Path()
        ..moveTo(30, 26)
        ..cubicTo(28, 11, 42, 3, 58, 5)
        ..cubicTo(59, 20, 47, 31, 30, 26)
        ..close(),
      brush,
    );
    brush.color = const Color(0xff39b981);
    c.drawPath(
      Path()
        ..moveTo(27, 32)
        ..cubicTo(12, 35, 4, 26, 4, 15)
        ..cubicTo(18, 13, 28, 20, 27, 32)
        ..close(),
      brush,
    );
    brush.color = colors.primary;
    c.drawPath(
      Path()
        ..moveTo(31, 21)
        ..cubicTo(30, 33, 42, 30, 42, 43)
        ..cubicTo(42, 53, 35, 60, 23, 60)
        ..cubicTo(12, 60, 7, 52, 9, 44)
        ..cubicTo(11, 36, 20, 34, 27, 38)
        ..lineTo(30, 40)
        ..cubicTo(30, 35, 24, 30, 21, 28)
        ..lineTo(25, 25)
        ..lineTo(30, 29)
        ..close(),
      brush,
    );
    brush.color = colors.surface;
    c.drawCircle(const Offset(18, 48), 2.1, brush);
    c.drawCircle(const Offset(28, 48), 2.1, brush);
  }

  @override
  bool shouldRepaint(_SproutPainter old) => old.colors != colors;
}
