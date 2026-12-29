part of 'tools.dart';

// 仅由宿主在本机维护与现有挂载互斥时返回，不能从 CLI 的输出推断。
const cliMaintenanceBusy = 'maintenanceBusy';
const cliMaintenanceNotice = '请先关闭本机终端和助手会话。如果 DSH 正在运行，请停止服务后重试。';

// 与 Android 的登录许可一致，添加新的 CLI 不会自动获得专用登录入口。
bool requiresModelChannel(String program) =>
    program == 'CLAUDE' || program == 'GEMINI';

bool allowsLoginTerminal(String program) =>
    const {'OPENCODE', 'QWEN', 'GOOSE', 'PI', 'ANTIGRAVITY'}.contains(program);

/// 单次本机登录。与会话终端、聊天和任务记录完全分离，不缓存或重放输出。
class LoginTerminal extends StatefulWidget {
  const LoginTerminal({super.key, required this.program, required this.label});
  final String program;
  final String label;
  @override
  State<LoginTerminal> createState() => _LoginTerminalState();
}

class _LoginTerminalState extends State<LoginTerminal> {
  static const channel = MethodChannel('douya/cli-login');
  static int _next = 0;
  static _LoginTerminalState? _active;
  final ticket = 'login-${DateTime.now().microsecondsSinceEpoch}-${_next++}';
  final terminal = _TerminalScreen(80, 24, '');
  final controller = TerminalController();
  final focus = FocusNode();
  bool _closed = false;
  bool _opened = false;
  bool? _ok;
  bool _maintenanceBlocked = false;
  bool get current => mounted && !_closed && _active == this;
  bool get running => current && _ok == null;

  @override
  void initState() {
    super.initState();
    if (!allowsLoginTerminal(widget.program)) {
      _closed = true;
      return;
    }
    _active?._release();
    _active = this;
    channel.setMethodCallHandler(_receive);
    terminal.onOutput = _write;
    terminal.onResize = (cols, rows, _, _) {
      if (running && _opened)
        unawaited(_send('resize', {'cols': cols, 'rows': rows}));
    };
    unawaited(_open());
  }

  @override
  void didUpdateWidget(LoginTerminal oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.program != widget.program) _release();
  }

  Future<void> _open() async {
    final size = (terminal.viewWidth, terminal.viewHeight);
    await _send('open', {
      'program': widget.program,
      'cols': size.$1,
      'rows': size.$2,
    });
    if (!running) return;
    setState(() => _opened = true);
    if (size != (terminal.viewWidth, terminal.viewHeight)) {
      await _send('resize', {
        'cols': terminal.viewWidth,
        'rows': terminal.viewHeight,
      });
    }
  }

  Future<void> _send(String method, Map<String, Object> args) async {
    if (!running) return;
    try {
      await channel.invokeMethod<void>(method, {'ticket': ticket, ...args});
    } catch (error) {
      if (running) {
        _finish(false, error is PlatformException ? error.code : null);
        _release();
      }
    }
  }

  void _finish(bool ok, Object? issue) {
    focus.unfocus();
    terminal.detach();
    setState(() {
      _ok = ok;
      _maintenanceBlocked = !ok && issue == cliMaintenanceBusy;
    });
  }

  Future<void> _receive(MethodCall call) async {
    final args = call.arguments;
    if (!running || args is! _Row || args['ticket'] != ticket) return;
    if (call.method == 'output' && args['data'] is String) {
      terminal.write(args['data'] as String);
    } else if (call.method == 'exit') {
      _finish(args['ok'] == true, args['issue']);
    }
  }

  void _write(String value) {
    if (!running || value.isEmpty) return;
    if (utf8.encode(value).length > 4096) {
      _toast(context, '单次输入不能超过 4096 字节');
      return;
    }
    unawaited(_send('write', {'data': value}));
  }

  Future<void> _paste() async {
    try {
      final text = (await Clipboard.getData(Clipboard.kTextPlain))?.text;
      if (!running || text == null || text.isEmpty) return;
      if (text.contains(RegExp(r'[\x00-\x1f\x7f]'))) {
        _toast(context, '请只粘贴单行登录信息');
        return;
      }
      terminal.paste(text);
    } on PlatformException {
      if (running) _toast(context, '无法读取剪贴板');
    }
  }

  Future<void> _copy({bool link = false}) async {
    String? value;
    if (link) {
      final matches = RegExp(
        r'''https?://[^\s<>"']+''',
      ).allMatches(terminal.buffer.getText());
      for (final match in matches) {
        final url = match.group(0)!;
        final uri = Uri.tryParse(url);
        if (uri != null && uri.host.isNotEmpty && uri.userInfo.isEmpty)
          value = url;
      }
    } else if (controller.selection != null) {
      value = terminal.buffer.getText(controller.selection!);
    }
    if (value == null || value.isEmpty) {
      _toast(context, link ? '尚无登录链接，也可长按选择文本' : '请先长按选择文本');
      return;
    }
    try {
      await Clipboard.setData(ClipboardData(text: value));
      if (current) _toast(context, link ? '已复制链接，请核对登录网站' : '已复制选区');
    } on PlatformException {
      if (current) _toast(context, '无法访问剪贴板');
    }
  }

  void _release() {
    if (_closed) return;
    _closed = true;
    terminal.detach();
    if (_active == this) {
      _active = null;
      channel.setMethodCallHandler(null);
    }
    unawaited(
      channel
          .invokeMethod<void>('close', {'ticket': ticket})
          .catchError((_) {}),
    );
  }

  @override
  void dispose() {
    _release();
    focus.dispose();
    controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    if (!allowsLoginTerminal(widget.program)) {
      return Scaffold(
        appBar: AppBar(title: Text(widget.label)),
        body: const Center(child: Text('请在「账号与模型」选择已授权的模型')),
      );
    }
    final writable = running && _opened;
    final height = MediaQuery.sizeOf(context).height;
    final status = _ok == true
        ? '登录命令已完成'
        : _maintenanceBlocked
        ? '登录未开始'
        : _ok == false
        ? '登录未完成'
        : _closed
        ? '已关闭'
        : writable
        ? '本机登录'
        : '正在连接…';
    return PopScope<void>(
      onPopInvokedWithResult: (didPop, _) {
        if (didPop) _release();
      },
      child: StudioToolPage(
        toolbarHeight: (height * .29).clamp(0.0, 56.0),
        title: SizedBox(
          height: (height * .29).clamp(0.0, 56.0),
          child: Column(
            mainAxisAlignment: MainAxisAlignment.center,
            crossAxisAlignment: CrossAxisAlignment.center,
            children: [
              Flexible(
                child: Text(
                  widget.label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              Flexible(
                child: Text(
                  status,
                  style: Theme.of(context).textTheme.bodySmall,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
            ],
          ),
        ),
        actions: [
          if (!_maintenanceBlocked)
            IconButton(
              tooltip: '复制登录链接',
              onPressed: () => _copy(link: true),
              icon: const Icon(Icons.link_rounded),
            ),
          if (_ok != null)
            TextButton(
              onPressed: () => Navigator.pop(context),
              child: const Text('完成'),
            ),
        ],
        body: _maintenanceBlocked
            ? const Center(
                child: SingleChildScrollView(
                  padding: EdgeInsets.all(24),
                  child: Text(cliMaintenanceNotice),
                ),
              )
            : Column(
                children: [
                  Expanded(
                    child: RepaintBoundary(
                      child: TerminalView(
                        terminal,
                        controller: controller,
                        focusNode: focus,
                        readOnly: !writable,
                        padding: const EdgeInsets.all(8),
                        keyboardType: TextInputType.visiblePassword,
                        textStyle: const TerminalStyle(
                          fontSize: 13,
                          height: 1.24,
                        ),
                      ),
                    ),
                  ),
                  SizedBox(
                    height: (height * .29).clamp(0.0, 50.0),
                    child: ListView(
                      scrollDirection: Axis.horizontal,
                      children: [
                        IconButton(
                          tooltip: '复制选区',
                          onPressed: _copy,
                          icon: const Icon(Icons.copy_outlined, size: 20),
                        ),
                        IconButton(
                          tooltip: '粘贴',
                          onPressed: writable ? _paste : null,
                          icon: const Icon(Icons.content_paste, size: 20),
                        ),
                        for (final key in const {
                          'Enter': '\r',
                          '↑': '\x1b[A',
                          '↓': '\x1b[B',
                          '←': '\x1b[D',
                          '→': '\x1b[C',
                          'Tab': '\t',
                          'Esc': '\x1b',
                          'Ctrl C': '\x03',
                        }.entries)
                          TextButton(
                            onPressed: writable
                                ? () => _write(key.value)
                                : null,
                            child: Text(key.key),
                          ),
                      ],
                    ),
                  ),
                ],
              ),
      ),
    );
  }
}
