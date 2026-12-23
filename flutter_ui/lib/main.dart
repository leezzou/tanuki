import 'dart:async';
import 'dart:math' as math;
// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown_plus/flutter_markdown_plus.dart';
import 'chat.dart';
import 'tools/tools.dart';

part 'conversation.dart';
part 'composer.dart';
part 'call.dart';
part 'agents.dart';

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  final chat = ChatModel();
  runApp(DouyaApp(chat: chat));
  unawaited(chat.attach());
}

class DouyaApp extends StatelessWidget {
  const DouyaApp({super.key, required this.chat});
  final ChatModel chat;

  static final _light = _theme(Brightness.light);
  static final _dark = _theme(Brightness.dark);
  static ThemeData _theme(Brightness brightness) {
    final dark = brightness == Brightness.dark;
    final colors =
        ColorScheme.fromSeed(
          seedColor: const Color(0xff11664e),
          brightness: brightness,
        ).copyWith(
          primary: dark ? const Color(0xff93e4bb) : const Color(0xff09654e),
          onPrimary: dark ? const Color(0xff033c2e) : Colors.white,
          surface: dark ? const Color(0xff101714) : Colors.white,
          surfaceContainerLow: dark
              ? const Color(0xff1b2621)
              : const Color(0xfff5f8f6),
          surfaceContainer: dark
              ? const Color(0xff26332c)
              : const Color(0xffedf4ef),
          onSurface: dark ? const Color(0xffe8f1ea) : const Color(0xff18221d),
          onSurfaceVariant: dark
              ? const Color(0xffb7c9bf)
              : const Color(0xff56645c),
          outlineVariant: dark
              ? const Color(0xff3b4e45)
              : const Color(0xffdae5de),
        );
    return ThemeData(
      useMaterial3: true,
      colorScheme: colors,
      scaffoldBackgroundColor: colors.surface,
      appBarTheme: AppBarThemeData(
        backgroundColor: colors.surface,
        scrolledUnderElevation: 0,
      ),
      dividerTheme: DividerThemeData(
        color: colors.outlineVariant,
        thickness: .7,
        space: 1,
      ),
      snackBarTheme: const SnackBarThemeData(
        behavior: SnackBarBehavior.floating,
      ),
    );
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
      child: child,
      builder: (context, content) => MediaQuery(
        data: MediaQuery.of(context).copyWith(
          padding: EdgeInsets.zero,
          viewInsets: EdgeInsets.zero,
          viewPadding: EdgeInsets.zero,
        ),
        child: Theme(
          data: chat.has('customTheme')
              ? (chat.has('dark') ? _dark : _light)
              : Theme.of(context),
          child: content!,
        ),
      ),
    ),
    home: Workbench(chat: chat),
  );
}

class Workbench extends StatefulWidget {
  final ChatModel chat;
  const Workbench({super.key, required this.chat});
  @override
  State<Workbench> createState() => _WorkbenchState();
}

class _WorkbenchState extends State<Workbench> {
  final _scaffold = GlobalKey<ScaffoldState>();
  ChatModel get chat => widget.chat;

  void _open(String method) {
    FocusManager.instance.primaryFocus?.unfocus();
    if (method == 'agents' ||
        (method == 'create' && chat.has('sshOnly') && !chat.has('acp'))) {
      chooseAgent(context, chat);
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
    final available = chat.id.isNotEmpty;
    final result = await showModalBottomSheet<String>(
      context: context,
      showDragHandle: true,
      isScrollControlled: true,
      constraints: BoxConstraints(
        maxHeight: MediaQuery.sizeOf(context).height * .9,
      ),
      builder: (ctx) => ListView(
        shrinkWrap: true,
        padding: const EdgeInsets.only(bottom: 12),
        children: [
          for (final (id, icon, label) in [
            ('agents', Icons.swap_horiz_rounded, '选择 Agent'),
            ('peers', Icons.groups_outlined, '并行协作'),
            if (available && !chat.has('acp'))
              ('terminal', Icons.terminal_rounded, '交互式终端'),
            if (available && !chat.has('acp'))
              ('team', Icons.hub_outlined, 'Agent 团队'),
            if (available) ('voice', Icons.graphic_eq_rounded, '语音通话'),
            ('hosts', Icons.devices_rounded, '连接远程主机'),
            ('browser', Icons.language_rounded, '浏览器小窗'),
            ('phone', Icons.phone_android_rounded, '手机协助'),
            if (chat.has('online') && !chat.has('acp'))
              ('manage', Icons.tune_rounded, '模型、插件与对话设置'),
            if (!chat.has('sshOnly'))
              ('official', Icons.open_in_browser_rounded, '打开 DSH 官方网页'),
            if (chat.has('online') && !chat.has('acp'))
              ('refresh', Icons.refresh_rounded, '重新连接'),
            ('licenses', Icons.description_outlined, '开源许可'),
          ])
            ListTile(
              leading: Icon(icon),
              title: Text(label),
              onTap: () => Navigator.pop(ctx, id),
            ),
        ],
      ),
    );
    if (mounted && result != null) _open(result);
  }

  @override
  Widget build(BuildContext context) {
    final viewport = MediaQuery.sizeOf(context);
    // 宿主在 840dp 开始预留自己的导航栏，Flutter 看到的是剩余宽度。
    // 同一门槛可避免窗口放宽时会话列表先出现、被导航挤掉、再出现。
    final wide = viewport.width >= 840;
    final headerHeight = math.min(60.0, viewport.height * .35);
    final colors = Theme.of(context).colorScheme;
    return ListenableBuilder(
      listenable: chat,
      builder: (context, _) {
        final id = chat.id;
        final title = chat.text('title');
        final host = chat.text('host');
        final path =
            chat.text('cwd').split('/').where((s) => s.isNotEmpty).lastOrNull ??
            '';
        final ready = chat.has('live');
        final drawer = _Sessions(chat: chat, wide: wide);
        return Scaffold(
          key: _scaffold,
          drawer: wide ? null : Drawer(child: drawer),
          body: Row(
            children: [
              if (wide) SizedBox(width: 260, child: drawer),
              Expanded(
                child: Column(
                  children: [
                    SizedBox(
                      height: headerHeight,
                      child: Row(
                        children: [
                          if (!wide)
                            IconButton(
                              tooltip: '对话列表',
                              icon: const Icon(Icons.menu_rounded),
                              onPressed: _scaffold.currentState == null
                                  ? () => _scaffold.currentState?.openDrawer()
                                  : () => _scaffold.currentState!.openDrawer(),
                            ),
                          if (wide) const SizedBox(width: 16),
                          Expanded(
                            child: InkWell(
                              onTap: () => _open(
                                chat.has('online') && !chat.has('acp')
                                    ? 'manage'
                                    : 'agents',
                              ),
                              child: Column(
                                mainAxisAlignment: MainAxisAlignment.center,
                                crossAxisAlignment: CrossAxisAlignment.start,
                                children: [
                                  Flexible(
                                    child: Text(
                                      title.isEmpty ? '豆芽' : title,
                                      maxLines: 1,
                                      overflow: TextOverflow.ellipsis,
                                      style: const TextStyle(
                                        fontSize: 16,
                                        fontWeight: FontWeight.w600,
                                      ),
                                    ),
                                  ),
                                  Flexible(
                                    child: Row(
                                      children: [
                                        Container(
                                          width: 7,
                                          height: 7,
                                          decoration: BoxDecoration(
                                            shape: BoxShape.circle,
                                            color: ready
                                                ? const Color(0xff239464)
                                                : colors.outline,
                                          ),
                                        ),
                                        const SizedBox(width: 6),
                                        Flexible(
                                          child: Text(
                                            [
                                              if (host.isNotEmpty) host,
                                              if (chat.has('sshOnly')) '仅 SSH',
                                              if (path.isNotEmpty) path,
                                              if (!ready && id.isNotEmpty)
                                                chat.has('loading')
                                                    ? '连接中'
                                                    : '未连接',
                                            ].join(' · '),
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                            style: TextStyle(
                                              fontSize: 12,
                                              color: colors.onSurfaceVariant,
                                            ),
                                          ),
                                        ),
                                      ],
                                    ),
                                  ),
                                ],
                              ),
                            ),
                          ),
                          if (id.isNotEmpty &&
                              !chat.has('acp') &&
                              viewport.width >= 365)
                            IconButton(
                              tooltip: '终端',
                              icon: const Icon(
                                Icons.terminal_rounded,
                                size: 21,
                              ),
                              onPressed: () => _open('terminal'),
                            ),
                          IconButton(
                            tooltip: '新对话',
                            icon: const Icon(Icons.edit_square, size: 21),
                            onPressed: chat.has('creating')
                                ? null
                                : () => _open('create'),
                          ),
                          IconButton(
                            tooltip: '更多功能',
                            icon: const Icon(Icons.more_horiz_rounded),
                            onPressed: _menu,
                          ),
                        ],
                      ),
                    ),
                    SizedBox(
                      height: math.min(2.0, viewport.height * .05),
                      child: chat.has('loading') || chat.has('creating')
                          ? const LinearProgressIndicator()
                          : null,
                    ),
                    Expanded(
                      child: Center(
                        child: ConstrainedBox(
                          constraints: const BoxConstraints(maxWidth: 820),
                          child: Conversation(
                            key: ValueKey(id),
                            chat: chat,
                            open: _open,
                          ),
                        ),
                      ),
                    ),
                    if (id.isNotEmpty)
                      ConstrainedBox(
                        constraints: BoxConstraints(
                          maxWidth: 820,
                          maxHeight: viewport.height * .56,
                        ),
                        child: Composer(chat: chat, open: _open),
                      ),
                  ],
                ),
              ),
            ],
          ),
        );
      },
    );
  }
}

class _Sessions extends StatefulWidget {
  final ChatModel chat;
  final bool wide;
  const _Sessions({required this.chat, required this.wide});
  @override
  State<_Sessions> createState() => _SessionsState();
}

class _SessionsState extends State<_Sessions> {
  String filter = '';

  void pick(String method, [Wire args = const {}]) {
    if (!widget.wide) Navigator.pop(context);
    widget.chat.action(method, args);
  }

  Future<void> rename(Wire item) async {
    final origin = widget.chat.id;
    var text = item['title'] as String;
    final name = await showDialog<String>(
      context: context,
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
        widget.chat.id == origin) {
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
    final list = chat.sessions
        .where(
          (s) => '${s['title']} ${s['cwd']}'.toLowerCase().contains(filter),
        )
        .toList();
    final pane = Column(
      children: [
        ListTile(
          leading: const _Sprout(size: 32),
          title: const Text(
            '豆芽',
            style: TextStyle(fontWeight: FontWeight.w700, fontSize: 20),
          ),
          trailing: IconButton(
            tooltip: '新对话',
            onPressed: () {
              if (chat.has('sshOnly') && !chat.has('acp')) {
                chooseAgent(context, chat);
              } else {
                pick('create');
              }
            },
            icon: const Icon(Icons.edit_square),
          ),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(12, 4, 12, 10),
          child: TextField(
            onChanged: (s) => setState(() => filter = s.trim().toLowerCase()),
            decoration: InputDecoration(
              hintText: '搜索对话或目录',
              prefixIcon: const Icon(Icons.search_rounded),
              filled: true,
              fillColor: colors.surface,
              border: const OutlineInputBorder(
                borderSide: BorderSide.none,
                borderRadius: BorderRadius.all(Radius.circular(18)),
              ),
            ),
          ),
        ),
        Expanded(
          child: list.isEmpty
              ? Center(child: Text(filter.isEmpty ? '暂无对话' : '没有匹配的对话'))
              : ListView.builder(
                  padding: const EdgeInsets.symmetric(horizontal: 8),
                  itemCount: list.length,
                  itemBuilder: (context, i) {
                    final item = list[i];
                    return ListTile(
                      shape: RoundedRectangleBorder(
                        borderRadius: BorderRadius.circular(14),
                      ),
                      selected: item['id'] == chat.id,
                      selectedTileColor: colors.secondaryContainer,
                      title: Text(
                        item['title'],
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                      subtitle: item['cwd'] == null
                          ? null
                          : Text(
                              (item['pending'] == true
                                      ? '待授权 · '
                                      : item['running'] == true
                                      ? '运行中 · '
                                      : '') +
                                  item['cwd'],
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                      trailing: item['external'] == true
                          ? IconButton(
                              tooltip: '关闭会话',
                              icon: const Icon(Icons.close, size: 18),
                              onPressed: () =>
                                  closeExternal(context, chat, item),
                            )
                          : item['running'] == true
                          ? Icon(Icons.graphic_eq, color: colors.primary)
                          : null,
                      onTap: () => pick('select', {'target': item['id']}),
                      onLongPress: () => rename(item),
                    );
                  },
                ),
        ),
        const Divider(),
        ListTile(
          leading: const Icon(Icons.devices),
          title: Text(
            chat.text('host').isEmpty ? '远程主机' : chat.text('host'),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
          trailing: const Icon(Icons.unfold_more),
          onTap: () => pick('hosts'),
        ),
      ],
    );
    // 横屏带键盘时，允许整栏滚动，让新建、搜索和主机入口仍可到达。
    return Material(
      color: colors.surfaceContainerLow,
      child: LayoutBuilder(
        builder: (context, bounds) => SingleChildScrollView(
          primary: false,
          child: SizedBox(
            height: math.max(280.0, bounds.maxHeight),
            child: pane,
          ),
        ),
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
