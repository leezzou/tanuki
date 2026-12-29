part of 'tools.dart';

/// xterm 会在每次布局时同步重排两个缓冲区。先等键盘或分屏动画稳定，
/// 再将相同的行列数交给本地缓冲区和主机，避免折返时反复改变滚动位置。
class _TerminalScreen extends Terminal {
  _TerminalScreen(int cols, int rows, String screen, {this.desktop = false})
    : super(maxLines: 3000) {
    super.resize(cols, rows);
    write(screen);
  }

  final bool desktop;
  // 同一次分屏布局中，屏幕缓冲区和实际 PTY 必须约定相同的网格。
  (int, int) grid(int width, int height) => desktop
      ? (width.clamp(10, 500), height.clamp(3, 250))
      : (width.clamp(2, 500), height.clamp(1, 200));
  Timer? _delay;
  (int, int)? _pending;
  bool _syncAfterLayout = false;

  // 只读恢复到可写时若软键盘还在移动，不把旧尺寸先发给主机。
  void synchronize() {
    if (_pending == null) {
      onResize?.call(viewWidth, viewHeight, 0, 0);
    } else {
      _syncAfterLayout = true;
    }
  }

  @override
  void resize(int width, int height, [int? pixelWidth, int? pixelHeight]) {
    // 转义序列的尺寸请求没有像素信息，必须与前后控制字符按原顺序处理。
    if (pixelWidth == null || pixelHeight == null) {
      final size = desktop ? grid(width, height) : (width, height);
      _resizeScreen(size.$1, size.$2, pixelWidth, pixelHeight);
      return;
    }
    final size = grid(width, height);
    if (_pending == size) return;
    _delay?.cancel();
    _pending = null;
    if (width < 2 || height < 1) return;
    if (size == (viewWidth, viewHeight) && !_syncAfterLayout) return;
    _pending = size;
    _delay = Timer(const Duration(milliseconds: 96), () {
      _pending = null;
      _syncAfterLayout = false;
      if ((viewWidth, viewHeight) == size) return synchronize();
      resizeViewport(size.$1, size.$2, pixelWidth, pixelHeight);
      // 延后执行时已经离开布局阶段，需要通知视图刷新可见行和光标。
      notifyListeners();
    });
  }

  void resizeViewport(int width, int height, int pixelWidth, int pixelHeight) {
    _resizeScreen(width, height, pixelWidth, pixelHeight);
  }

  void _resizeScreen(int width, int height, int? pixelWidth, int? pixelHeight) {
    // xterm 4.0.0 在主屏换列时用旧的环形起点写入重排结果，再把起点设为零。
    // 历史滚满或清除滚动区后这会错行，变宽时甚至留下空槽。只在真正换列前，
    // 按逻辑顺序重新挂接原行（最多 3000 个引用），不复制文字或替换选区锚点。
    if (reflowEnabled && width != viewWidth) {
      final lines = mainBuffer.lines;
      final ordered = lines.toList();
      lines.clear();
      lines.pushAll(ordered);
    }
    super.resize(width, height, pixelWidth, pixelHeight);
  }

  void detach() {
    _delay?.cancel();
    onOutput = null;
    onResize = null;
  }
}

/// 每次点选才申请终端控制权。离开会关闭本页的 SSH 终端，其他终端只分离显示。
class TerminalPage extends StatefulWidget {
  const TerminalPage({
    super.key,
    required this.sessionId,
    required this.onSession,
    this.local = false,
    this.sshScope,
    this.sshName = '',
    this.desktopScope,
    this.desktopName = '',
    this.stillConnected,
    this.manageConnection,
  }) : assert(
         (sshScope == null ||
                 (!local && sessionId == 'ssh' && sshScope != '')) &&
             (desktopScope == null ||
                 (!local &&
                     sshScope == null &&
                     sessionId == 'desktop' &&
                     desktopScope != '' &&
                     stillConnected != null)),
       );
  final String? sshScope;
  final String sshName;
  final String? desktopScope;
  final String desktopName;
  final bool Function()? stillConnected;
  final VoidCallback? manageConnection;
  final bool local;
  final String sessionId;
  final ValueChanged<String> onSession;
  @override
  State<TerminalPage> createState() => _TerminalPageState();
}

// 让连接换代销毁旧页面，同时避免把连接票据写入调试树。
class _TerminalBinding extends LocalKey {
  const _TerminalBinding(this.scope);
  final String scope;
  @override
  bool operator ==(Object other) =>
      other is _TerminalBinding && scope == other.scope;
  @override
  int get hashCode => scope.hashCode;
}

class _TerminalPageState extends State<TerminalPage> {
  // 即使父路由复用了这个页面，会话变更时也必须销毁旧连接及其全部异步回调。
  @override
  Widget build(BuildContext context) {
    final scope = widget.desktopScope;
    if ((scope != null || widget.sessionId == 'desktop') &&
        (scope == null ||
            scope.isEmpty ||
            widget.sessionId != 'desktop' ||
            widget.local ||
            widget.sshScope != null ||
            widget.stillConnected == null)) {
      return const StudioToolPage(
        title: Text('电脑终端'),
        body: Center(child: Text('电脑连接已失效')),
      );
    }
    return _TerminalPane(
      key: scope == null
          ? ValueKey((widget.sessionId, widget.local, widget.sshScope))
          : _TerminalBinding(scope),
      desktopScope: scope,
      desktopName: widget.desktopName,
      sshScope: widget.sshScope,
      sshName: widget.sshName,
      stillConnected: widget.stillConnected,
      manageConnection: widget.manageConnection,
      sessionId: widget.sessionId,
      local: widget.local,
    );
  }
}

class _TerminalPane extends StatefulWidget {
  const _TerminalPane({
    super.key,
    required this.sessionId,
    required this.local,
    required this.sshScope,
    required this.sshName,
    required this.desktopScope,
    required this.desktopName,
    required this.stillConnected,
    required this.manageConnection,
  });
  final String? sshScope;
  final String sshName;
  final String? desktopScope;
  final String desktopName;
  final bool Function()? stillConnected;
  final VoidCallback? manageConnection;
  final bool local;
  final String sessionId;
  @override
  State<_TerminalPane> createState() => _TerminalPaneState();
}

class _TerminalPaneState extends State<_TerminalPane>
    with WidgetsBindingObserver {
  late final api = _Tools(
    widget.sessionId,
    local: widget.local,
    sshScope: widget.sshScope,
    desktopScope: widget.desktopScope,
  );
  bool get ssh => widget.sshScope != null;
  bool get desktop => widget.desktopScope != null;
  bool get streamed => widget.local || ssh || desktop;
  bool foreground = true;
  bool expired = false;
  // 跨后台作废所有在途读取、创建和弹窗，不能因稍后又回前台而继续接入。
  int visibilityEpoch = 0;
  bool askingExit = false;
  bool leaving = false;
  late final StreamSubscription<dynamic> subscription;
  final focus = FocusNode();
  _TerminalIme? ime;
  final candidate = ValueNotifier<String>('');
  bool requestOnFocus = false;
  ({int pointer, Offset origin})? tap;
  Timer? tapLimit;
  final _touches = <int>{};

  void cancelTap() {
    tapLimit?.cancel();
    tapLimit = null;
    tap = null;
  }

  void closeIme() {
    requestOnFocus = false;
    cancelTap();
    ime?.close();
    ime = null;
  }

  void focusChanged() {
    if (!focus.hasFocus) {
      closeIme();
    } else if (requestOnFocus) {
      // 菜单、弹窗归还焦点时不要自动弹出键盘。只有用户点按输入区或键盘按钮才会设置此标志。
      showKeyboard();
    }
  }

  void showKeyboard() {
    final current = emulator;
    if (!currentPage || !writable || current == null || ticket == null) return;
    if (!focus.hasFocus) {
      requestOnFocus = true;
      focus.requestFocus();
      return;
    }
    requestOnFocus = false;
    if (ime?.attached != true) {
      closeIme();
      final generation = permissionEpoch;
      ime = _TerminalIme(
        current,
        () =>
            currentPage &&
            writable &&
            focus.hasFocus &&
            generation == permissionEpoch &&
            emulator == current &&
            ticket != null,
        (text) => candidate.value = text,
      );
    }
    ime!.show();
  }

  // xterm 4 的内部识别器消费点击。旁听短按不会抢走滚动、双击选词和长按选区。
  void trackTap(PointerDownEvent event) {
    _touches.add(event.pointer);
    emulator?._idle.interrupt();
    if (!writable ||
        tap != null ||
        controller.selection != null ||
        event.buttons != 1) {
      return cancelTap();
    }
    tap = (pointer: event.pointer, origin: event.position);
    // 部分触控事件没有时间戳。仅按住时设置一个超时，松开、移动或离开页面均立即释放。
    tapLimit = Timer(const Duration(milliseconds: 480), cancelTap);
  }

  void moveTap(PointerMoveEvent event) {
    final start = tap;
    if (start != null && (start.origin - event.position).distance > 14)
      cancelTap();
  }

  void releaseTap(PointerUpEvent event) {
    _touches.remove(event.pointer);
    final start = tap;
    cancelTap();
    if (start == null ||
        start.pointer != event.pointer ||
        controller.selection != null ||
        (start.origin - event.position).distance > 14 ||
        choosing)
      return;
    if (ime?.attached != true || MediaQuery.viewInsetsOf(context).bottom == 0)
      showKeyboard();
  }

  bool get choosing => ime?.composing == true;
  void confirmedInput(VoidCallback action) {
    if (choosing) {
      _toast(context, '请先完成输入法选词');
    } else {
      action();
    }
  }

  final controller = TerminalController();
  final Map<String, _Row> items = {};
  // 只记录本页收到过可写快照的终端。关闭时不抢占从未选择过的窗口。
  final recent = <String>[];
  _SessionTerminal? emulator;
  final scroll = _HistoryScroll();
  final reviewing = ValueNotifier(false);
  final activeTab = GlobalKey();
  int permissionEpoch = 0;
  bool pasting = false;

  void scrollChanged() {
    if (scroll.hasClients) reviewing.value = scroll.position.extentAfter > 1;
  }

  void bottom() {
    if (scroll.hasClients && reviewing.value) {
      scroll.jumpTo(scroll.position.maxScrollExtent);
    }
  }

  void revealTab() {
    WidgetsBinding.instance.addPostFrameCallback((_) {
      final target = activeTab.currentContext;
      if (mounted && target != null) {
        Scrollable.ensureVisible(
          target,
          alignment: .5,
          duration: MediaQuery.disableAnimationsOf(context)
              ? Duration.zero
              : const Duration(milliseconds: 140),
          curve: Curves.easeOut,
        );
      }
    });
  }

  void revoke() {
    permissionEpoch++;
    sizing = null;
    writable = false;
    emulator?.modifier = null;
    closeIme();
    focus.unfocus();
  }

  String? selected;
  String? ticket;
  (String, String)? pausedDisplay;
  int epoch = 0;
  bool writable = false;
  // xterm 4 的 TerminalStyle 按对象比较。键盘高度改变时沿用原对象，防止每帧清空字形缓存。
  TerminalStyle terminalStyle = const TerminalStyle(fontSize: 13, height: 1.24);
  double get fontSize => terminalStyle.fontSize;
  set fontSize(double value) =>
      terminalStyle = terminalStyle.copyWith(fontSize: value);
  bool connecting = false;
  bool busy = false;
  bool listed = false;
  // 只接受当前这次空列表展示的确认，旧按钮不能跨刷新、重试或切换电脑复用。
  int emptyRevision = 0;
  bool uncertainCreation = false;
  String? creationError;
  bool get currentPage =>
      mounted &&
      !leaving &&
      (!ssh || widget.stillConnected?.call() != false) &&
      (!desktop ||
          foreground && !expired && widget.stillConnected?.call() == true);
  bool get firstSsh =>
      ssh && listed && !uncertainCreation && items.isEmpty && selected == null;
  bool get canCreate =>
      currentPage &&
      !busy &&
      !askingExit &&
      !uncertainCreation &&
      listed &&
      widget.sessionId.isNotEmpty &&
      ModalRoute.of(context)?.isCurrent == true;

  String? error;
  (int, int)? remoteSize;
  Object? sizing;
  _Row? get info => items[selected];

  @override
  void initState() {
    super.initState();
    if (streamed) WidgetsBinding.instance.addObserver(this);
    if (desktop) {
      final state = WidgetsBinding.instance.lifecycleState;
      foreground = state == null || state == AppLifecycleState.resumed;
      expired = widget.stillConnected?.call() != true;
    }
    focus.addListener(focusChanged);
    scroll.addListener(scrollChanged);
    subscription = _Tools.events.listen(
      event,
      onError: (Object e) {
        if (desktop) {
          if (currentPage) dropDesktop('电脑终端已断开，请刷新列表。', suspend: true);
          return;
        }
        if (mounted)
          setState(() {
            error = _error(e);
            pausedDisplay = null;
            revoke();
            connecting = false;
            ticket = null;
          });
      },
    );
    if (widget.sessionId.isNotEmpty) refresh();
  }

  @override
  void didUpdateWidget(_TerminalPane oldWidget) {
    super.didUpdateWidget(oldWidget);
    // 即使没有后续事件，父页面一旦报告电脑失效，也要立刻清除旧画面和输入。
    if (desktop && !expired && widget.stillConnected?.call() != true) {
      expired = true;
      dropDesktop('电脑连接已失效');
    }
  }

  @override
  void dispose() {
    if (streamed) WidgetsBinding.instance.removeObserver(this);
    pausedDisplay = null;
    emulator?.detach();
    focus.removeListener(focusChanged);
    closeIme();
    unawaited(subscription.cancel());
    api.close();
    scroll.dispose();
    reviewing.dispose();
    candidate.dispose();
    controller.dispose();
    focus.dispose();
    super.dispose();
  }

  Future<void> request(Future<void> Function() run) async {
    if (busy || !mounted || leaving || desktop && !desktopLive()) return;
    final visibility = visibilityEpoch;
    setState(() {
      busy = true;
      error = null;
      if (!uncertainCreation) creationError = null;
    });
    try {
      await run();
    } catch (e) {
      if (desktop) {
        if (desktopLive(visibility)) dropDesktop(_error(e), suspend: true);
        return;
      }
      if (mounted)
        setState(() {
          connecting = false;
          error = _error(e);
        });
    } finally {
      if (mounted && visibility == visibilityEpoch)
        setState(() => busy = false);
    }
  }

  Future<void> refresh() => request(readWindows);

  Future<void> readWindows() async {
    if (!currentPage) return;
    if (firstSsh) {
      emptyRevision++;
      listed = false;
    }
    final visibility = visibilityEpoch;
    final rows = (await api.call<List>('terminals')).cast<_Row>();
    if (!currentPage || visibility != visibilityEpoch) return;
    final next = {for (final row in rows) row['id'] as String: row};
    if (desktop &&
        (next.length != rows.length || rows.any((r) => !validDesktopRow(r))))
      throw StateError('无法核对电脑终端');
    items
      ..clear()
      ..addAll(next);
    uncertainCreation = false;
    creationError = null;
    listed = true;
    recent.removeWhere((id) => items[id]?['state'] != 'running');
    if (!items.containsKey(selected) ||
        desktop && selected != null && !canAttach(info)) {
      if (desktop) pauseTicket();
      clearScreen();
    } else if (desktop && info?['state'] != 'running' && writable) {
      revoke();
    }
  }

  void clearScreen() {
    pausedDisplay = null;
    emulator?.detach();
    remoteSize = null;
    controller.clearSelection();
    revoke();
    reviewing.value = false;
    connecting = false;
    emulator = null;
    ticket = selected = null;
  }

  static const desktopStates = {
    'pending': '等待电脑批准',
    'running': '运行中',
    'exited': '已退出',
    'denied': '已拒绝',
    'expired': '申请已过期',
    'failed': '启动失败',
    'closed': '已关闭',
  };
  bool canAttach(_Row? row) =>
      const {'pending', 'running', 'exited'}.contains(row?['state']);
  bool validDesktopRow(_Row row) =>
      row['id'] is String &&
      (row['id'] as String).isNotEmpty &&
      row['title'] is String &&
      row['cwd'] is String &&
      desktopStates.containsKey(row['state']);
  bool desktopLive([int? expected]) {
    if (!mounted ||
        leaving ||
        expired ||
        !foreground ||
        expected != null && expected != visibilityEpoch)
      return false;
    if (widget.stillConnected?.call() == true) return true;
    expired = true;
    dropDesktop('电脑连接已失效');
    return false;
  }

  void pauseTicket() {
    final current = ticket;
    if (current != null) {
      unawaited(
        api.call<void>('suspend', {'attachment': current}).catchError((_) {}),
      );
    }
  }

  void dropDesktop(String reason, {bool suspend = false}) {
    if (!mounted || leaving) return;
    if (suspend) pauseTicket();
    setState(() {
      visibilityEpoch++;
      clearScreen();
      _touches.clear();
      candidate.value = '';
      recent.clear();
      items.clear();
      listed = false;
      busy = false;
      error = reason;
    });
  }

  bool firstActionAllowed(int revision) =>
      canCreate && firstSsh && !connecting && revision == emptyRevision;

  void cancelFirst(int revision) {
    if (!firstActionAllowed(revision)) return;
    emptyRevision++;
    Navigator.maybePop(context);
  }

  Future<void> confirmFirst(int revision) async {
    if (!firstActionAllowed(revision)) return;
    emptyRevision++;
    await createTerminal();
  }

  Future<void> create() async {
    if (!canCreate || firstSsh) return;
    final visibility = visibilityEpoch;
    if (desktop) {
      if (!await _confirm(
            context,
            '申请电脑终端？',
            '请在「$desktopHost」批准。命令以普通用户权限运行，无沙箱隔离。返回仅分离，进程继续。',
            '提交申请',
          ) ||
          !desktopLive(visibility) ||
          !canCreate)
        return;
      await createTerminal();
      return;
    }
    if (!await _confirm(
          context,
          '新建终端？',
          ssh
              ? '命令将以登录用户身份在电脑上运行，退出页面会关闭本页的 SSH 终端。'
              : '命令直接使用当前用户权限，跳过助手审批。离开后进程继续运行。',
          '新建',
        ) ||
        !canCreate ||
        firstSsh)
      return;
    await createTerminal();
  }

  Future<void> createTerminal() async {
    await request(() async {
      final visibility = visibilityEpoch;
      // 仅沿用当前可写窗口已稳定且宿主已接收的网格。首次创建、旋转中或旧回包未到时重新测量。
      final measured =
          streamed &&
              writable &&
              !connecting &&
              ticket != null &&
              info?['state'] == 'running' &&
              sizing == null &&
              emulator?.settledGrid == remoteSize
          ? remoteSize
          : null;
      // 远端创建和手机收到结果有时间差。请求一发出，返回键就须保护可能已创建的窗口。
      if (ssh) uncertainCreation = true;
      final String id;
      try {
        final item = await api.call<_Row>('create', {
          'cols': measured?.$1 ?? 80,
          'rows': measured?.$2 ?? 24,
        });
        if (!currentPage || visibility != visibilityEpoch) return;
        if (desktop && (!validDesktopRow(item) || item['state'] != 'pending')) {
          throw StateError('申请未确认，请核对终端列表');
        }
        id = item['id'] as String;
        items[id] = item;
      } catch (e) {
        if (!ssh) rethrow;
        if (!currentPage) return;
        // 限额拒绝和回执丢失都先在同一请求内只读核对。发现新窗口也由用户选择是否连接。
        final known = items.keys.toSet();
        try {
          await readWindows();
        } catch (_) {
          // 保留未确认状态和原始错误，关闭旧窗口不能解除保护。
        }
        if (currentPage && !items.keys.any((key) => !known.contains(key))) {
          creationError = _error(e);
        }
        return;
      }
      uncertainCreation = false;
      await attach(id);
    });
  }

  void select(String id, {bool reconnect = false}) {
    if (!reconnect && id == selected && ticket != null && error == null) return;
    if (!desktop) {
      request(() => attach(id));
      return;
    }
    if (!desktopLive() ||
        !canAttach(items[id]) ||
        ModalRoute.of(context)?.isCurrent != true)
      return;
    final visibility = visibilityEpoch;
    request(() async {
      // 重新接入前只读核对原窗口，不能用其他窗口代替。
      await readWindows();
      if (!desktopLive(visibility) ||
          !canAttach(items[id]) ||
          ModalRoute.of(context)?.isCurrent != true)
        return;
      await attach(id);
    });
  }

  Future<void> attach(String id) async {
    if (!items.containsKey(id) ||
        desktop && (!desktopLive() || !canAttach(items[id])))
      return;
    clearScreen();
    setState(() {
      connecting = true;
      selected = id;
      ticket = '${api.page}-${++epoch}';
    });
    revealTab();
    await api.call<void>('attach', {'id': id, 'attachment': ticket});
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (!desktop) {
      if (state == AppLifecycleState.resumed) resumeWhenVisible();
      return;
    }
    if (state == AppLifecycleState.resumed) {
      if (!foreground && mounted) setState(() => foreground = true);
    } else if (foreground) {
      // 分屏失焦时 Android 宿主已停止读取，可能直接从 inactive 恢复。
      foreground = false;
      dropDesktop('已分离，请刷新列表后手动选择终端。', suspend: true);
    }
  }

  // 恢复事件和宿主的断开通知可能先后任意到达。等一帧再检查当前页面和原标签。
  void resumeWhenVisible() {
    final target = pausedDisplay;
    final binding = WidgetsBinding.instance;
    if (target == null || binding.lifecycleState != AppLifecycleState.resumed)
      return;
    binding.addPostFrameCallback((_) {
      if (!mounted ||
          target != pausedDisplay ||
          binding.lifecycleState != AppLifecycleState.resumed)
        return;
      pausedDisplay = null;
      if ((!widget.local && !ssh) ||
          selected != target.$1 ||
          ticket != null ||
          connecting ||
          busy ||
          info?['state'] != 'running' ||
          ModalRoute.of(context)?.isCurrent != true)
        return;
      unawaited(resumeDisplay(target.$1, target.$2));
    });
    binding.ensureVisualUpdate();
  }

  Future<void> resumeDisplay(String id, String previous) async {
    // 保留旧屏直至收到新快照。不能改走普通 attach，否则会接管另一个窗口的连接。
    final next = '${api.page}-${++epoch}';
    controller.clearSelection();
    setState(() {
      ticket = next;
      connecting = true;
      error = null;
    });
    try {
      await api.call<void>('resumeDisplay', {
        'id': id,
        'previous': previous,
        'attachment': next,
      });
    } catch (_) {
      if (mounted && ticket == next && connecting) {
        setState(() {
          ticket = null;
          connecting = false;
          error = '显示未恢复，请确认当前标签后手动重连。';
        });
      }
    }
  }

  // 等待批准的快照只给出编号。收到对应的正式快照以前，按键和控制序列均不得进入终端。
  bool acceptDesktopEvent(_Row value) {
    if (!desktopLive()) return false;
    switch (value['type']) {
      case 'output':
        return emulator != null &&
            const {'running', 'exited'}.contains(info?['state']) &&
            value['displaySequence'] is int &&
            value['data'] is String;
      case 'disconnected':
      case 'refused':
        final message = value['message'];
        dropDesktop(
          message is String && message.isNotEmpty
              ? message
              : '电脑终端已断开，请刷新列表后重新选择。',
        );
        return false;
      case 'state':
      case 'snapshot':
        final row = value['info'];
        if (row is! _Row || row['id'] != selected || !validDesktopRow(row))
          return false;
        if (!canAttach(row)) {
          dropDesktop(desktopStates[row['state']] ?? '终端已断开');
          return false;
        }
        if (row['state'] == 'pending') {
          if (emulator == null &&
              value['type'] == 'snapshot' &&
              value['writable'] != true) {
            setState(() {
              items[selected!] = row;
              connecting = false;
              revoke();
            });
          }
          return false;
        }
        if (info?['state'] == 'exited' && row['state'] != 'exited')
          return false;
        if (value['type'] == 'state') return emulator != null;
        final cols = row['cols'], rows = row['rows'];
        return cols is int &&
            cols >= 10 &&
            cols <= 500 &&
            rows is int &&
            rows >= 3 &&
            rows <= 250 &&
            value['screen'] is String;
      default:
        return false;
    }
  }

  void event(dynamic value) {
    if (!mounted ||
        ticket == null ||
        value is! _Row ||
        value['attachment'] != ticket ||
        (desktop
            ? value['desktopScope'] != widget.desktopScope ||
                  value['page'] != api.page ||
                  value.containsKey('local') ||
                  value.containsKey('sshScope')
            : value.containsKey('desktopScope')) ||
        (ssh
            ? (value['sshScope'] != widget.sshScope ||
                  value['page'] != api.page)
            : value.containsKey('sshScope')))
      return;
    if (desktop && !acceptDesktopEvent(value)) return;
    if (value['type'] == 'output') {
      final sequence = streamed ? value['displaySequence'] : null;
      final current = ticket;

      final data = value['data'] as String;
      final VoidCallback? consumed = sequence is int && current != null
          ? () {
              if (!mounted || ticket != current || desktop && !desktopLive())
                return;
              // 回执不重发。电脑端依次等待每一批的回执，出现异常需要重新选择终端。
              unawaited(
                api
                    .call<void>('displayConsumed', {
                      'attachment': current,
                      'displaySequence': sequence,
                    })
                    .catchError((_) {
                      if (desktop && current == ticket && desktopLive()) {
                        dropDesktop('输出确认失败，请刷新列表后重新选择终端。', suspend: true);
                      }
                    }),
              );
            }
          : null;
      if (desktop && data.isEmpty) {
        consumed?.call();
      } else {
        emulator?.enqueue(data, afterParse: consumed);
      }
      return;
    }
    if (value['type'] == 'snapshot' || value['type'] == 'state') {
      if ((value['info'] as _Row)['id'] != selected) return;
    }
    if (value['type'] == 'state' &&
        writable == value['writable'] &&
        mapEquals(info, value['info'] as _Row))
      return;
    if ((widget.local || ssh) &&
        value['type'] == 'disconnected' &&
        value['displayPaused'] == true &&
        writable &&
        !busy &&
        !connecting &&
        selected != null &&
        info?['state'] == 'running') {
      pausedDisplay = (selected!, ticket!);
    }
    // 宿主已经收回权限时，仍要解析此前的输出，但不能再回复其中的终端状态查询。
    if (writable &&
        (value['type'] == 'refused' ||
            value['type'] == 'disconnected' ||
            value['type'] == 'state' &&
                (value['writable'] != true ||
                    (value['info'] as _Row)['state'] != 'running')))
      revoke();
    emulator?.drain();
    setState(() {
      switch (value['type']) {
        case 'snapshot':
        case 'state':
          final row = value['info'] as _Row;
          items[row['id'] as String] = row;
          final wasWritable = writable;
          writable =
              value['writable'] == true &&
              row['state'] == 'running' &&
              (!desktop || value['type'] == 'snapshot' || wasWritable);
          if (!writable && wasWritable) revoke();
          if (writable && selected != null) {
            recent
              ..remove(selected)
              ..add(selected!);
          } else {
            recent.remove(selected);
          }
          if (value['type'] == 'snapshot') {
            closeIme();
            emulator?.detach();
            final cols = row['cols'] as int;
            final rows = row['rows'] as int;
            sizing = null;
            remoteSize = (cols, rows);
            final newTerminal = _SessionTerminal(
              cols,
              rows,
              value['screen'] as String,
              desktop: desktop,
            );
            if (streamed) {
              newTerminal.history = scroll;
              newTerminal.allowExtra = () =>
                  mounted &&
                  emulator == newTerminal &&
                  ticket != null &&
                  writable &&
                  !connecting &&
                  !busy &&
                  !askingExit &&
                  !requestOnFocus &&
                  !choosing &&
                  _touches.isEmpty &&
                  controller.selection == null &&
                  HardwareKeyboard.instance.logicalKeysPressed.isEmpty;
            }
            newTerminal.modifierChanged = () {
              if (mounted && emulator == newTerminal) setState(() {});
            };
            newTerminal.checkPaste = paste;
            newTerminal.onOutput = (data) {
              if (emulator == newTerminal && writable) write(data);
            };
            newTerminal.onResize = (cols, rows, _, _) {
              if (mounted && emulator == newTerminal) resizeHost(cols, rows);
            };
            emulator = newTerminal;
            connecting = false;
          } else if (!wasWritable && writable && emulator != null) {
            remoteSize = (row['cols'] as int, row['rows'] as int);
            emulator!.synchronize();
          }
        case 'refused':
          break;
        case 'disconnected':
          ticket = null;
          connecting = false;
          if (info?['state'] == 'running' && pausedDisplay == null)
            error = '终端连接已断开。重连不会重发之前的输入。';
      }
    });
    if (pausedDisplay != null) resumeWhenVisible();
  }

  void resizeHost(int cols, int rows) {
    if (!writable || remoteSize == (cols, rows)) return;
    remoteSize = (cols, rows);
    final request = sizing = Object();
    unawaited(
      send('resize', {'cols': cols, 'rows': rows}).whenComplete(() {
        if (identical(sizing, request)) sizing = null;
      }),
    );
  }

  Future<void> send(String method, _Row fields) async {
    final current = ticket;
    final generation = permissionEpoch;
    if (!writable || current == null || desktop && !desktopLive()) return;
    try {
      await api.call<void>(method, {'attachment': current, ...fields});
    } catch (e) {
      if (mounted && current == ticket && generation == permissionEpoch) {
        if (desktop) {
          dropDesktop('输入未确认，请重新选择终端并核对输出。', suspend: true);
          return;
        }
        setState(() {
          revoke();
          ticket = null;
          error = '输入未确认，请重连后核对终端内容。';
        });
      }
    }
  }

  void write(String data) {
    if (data.isEmpty || !writable) return;
    if (data.length > 4096 || utf8.encode(data).length > 4096) {
      _toast(context, '每次最多输入 4096 字节，请分段粘贴。');
      return;
    }
    final typed = emulator?.responding != true;
    if (typed) bottom();
    send('write', {'data': data, 'typed': typed});
  }

  Future<void> paste([String? supplied]) async {
    if (pasting || !writable || ticket == null || desktop && !desktopLive())
      return;
    if (choosing) return _toast(context, '请先完成输入法选词');
    final current = ticket;
    final generation = permissionEpoch;
    bool valid() =>
        currentPage &&
        writable &&
        !choosing &&
        current == ticket &&
        generation == permissionEpoch;
    pasting = true;
    try {
      final value =
          supplied ?? (await Clipboard.getData(Clipboard.kTextPlain))?.text;
      if (!valid()) return;
      if (value == null || value.isEmpty) return _toast(context, '剪贴板为空');
      if (value.length > 4096 || utf8.encode(value).length > 4096)
        return _toast(context, '每次最多输入 4096 字节，请分段粘贴。');
      if (value.contains(_confirmPaste) &&
          !await _confirm(context, '粘贴多行或控制字符？', '这些内容可能立即执行命令。请确认来源可信。', '粘贴'))
        return;
      if (valid()) emulator?.commitPaste(value);
    } on PlatformException {
      if (valid()) _toast(context, '无法读取剪贴板');
    } finally {
      pasting = false;
    }
  }

  KeyEventResult hardware(FocusNode _, KeyEvent event) {
    if (choosing) return KeyEventResult.skipRemainingHandlers;
    final keys = HardwareKeyboard.instance;
    final v =
        event.logicalKey == LogicalKeyboardKey.keyV &&
        (keys.isControlPressed || keys.isMetaPressed);
    final insert =
        event.logicalKey == LogicalKeyboardKey.insert && keys.isShiftPressed;
    final copyKey =
        event.logicalKey == LogicalKeyboardKey.keyC &&
        (keys.isMetaPressed || (keys.isControlPressed && keys.isShiftPressed));
    if (keys.isAltPressed || !(v || insert || copyKey))
      return KeyEventResult.ignored;
    if (event is KeyDownEvent) unawaited(copyKey ? copy() : paste());
    return KeyEventResult.handled;
  }

  Future<void> copy() async {
    if (desktop && !desktopLive()) return;
    final range = controller.selection;
    if (range == null || emulator == null) {
      _toast(context, '请长按并选中需要复制的内容');
      return;
    }
    await Clipboard.setData(
      ClipboardData(text: emulator!.buffer.getText(range)),
    );
    if (mounted) _toast(context, '已复制');
  }

  String labelFor(String id) {
    final title = items[id]!['title'] as String;
    final same = items.keys
        .where((key) => items[key]?['title'] == title)
        .toList();
    if (same.length == 1) return title;
    return '$title ${same.indexOf(id) + 1}';
  }

  Future<void> closeTerminal() async {
    final id = selected;
    if (id == null) return;
    if (desktop) {
      if (!desktopLive() || busy || ticket == null) return;
      final old = ticket;
      final state = info?['state'];
      final pending = state == 'pending';
      final yes = await _confirm(
        context,
        pending ? '撤回电脑终端申请？' : '结束电脑终端？',
        pending
            ? '将撤回「${labelFor(id)}」的待批准申请。'
            : '将结束「${labelFor(id)}」及其运行的进程。返回页面只会分离连接。',
        pending ? '确认撤回' : '结束',
      );
      // 电脑可能在确认框打开期间批准申请。撤回的意向不得套用到已启动的进程。
      if (!yes ||
          !desktopLive() ||
          old != ticket ||
          selected != id ||
          state != info?['state'] ||
          ModalRoute.of(context)?.isCurrent != true)
        return;
      await request(() async {
        await api.call<void>('close', {
          'id': id,
          'pending': pending,
          'attachment': old,
        });
        if (!desktopLive() || old != ticket || selected != id) return;
        items.remove(id);
        recent.remove(id);
        clearScreen();
      });
      return;
    }
    final back = recent.reversed
        .where(
          (previous) =>
              previous != id && items[previous]?['state'] == 'running',
        )
        .firstOrNull;
    final message = '将终止「${labelFor(id)}」及其运行的进程。';
    if (!await _confirm(
          context,
          '结束终端？',
          back == null ? message : '${message}随后重新连接「${labelFor(back)}」并取得输入权。',
          back == null ? '结束' : '结束并返回',
        ) ||
        !mounted ||
        id != selected)
      return;
    await request(() async {
      await api.call<void>('close', {'id': id});
      if (!mounted) return;
      items.remove(id);
      recent.remove(id);
      clearScreen();
      error = null;
      if (back != null && items[back]?['state'] == 'running') {
        await attach(back);
      }
    });
  }

  Future<void> rename([String? target]) async {
    if (desktop) return;
    final id = target ?? selected;
    if (id == null || !items.containsKey(id)) return;
    var title = items[id]!['title'] as String;
    final next = await showDialog<String>(
      context: context,
      animationStyle: panelMotion(context),
      builder: (context) => AlertDialog(
        title: const Text('重命名终端'),
        content: TextFormField(
          initialValue: title,
          autofocus: true,
          maxLength: 120,
          onChanged: (v) => title = v,
          onFieldSubmitted: (v) => Navigator.pop(context, v),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, title),
            child: const Text('保存'),
          ),
        ],
      ),
    );
    if (!mounted ||
        next == null ||
        next.trim().isEmpty ||
        !items.containsKey(id) ||
        items[id]!['title'] == next.trim())
      return;
    await request(() async {
      await api.call<void>('rename', {'id': id, 'title': next.trim()});
      if (mounted && items.containsKey(id))
        items[id] = {...items[id]!, 'title': next.trim()};
    });
  }

  String get status {
    if (connecting) return '正在连接…';
    if (emulator == null) return '未连接';
    if (info?['state'] == 'failed') return '已失败';
    if (info?['state'] == 'exited') {
      final code = info?['exitCode'];
      return code == null ? '已退出' : '已退出 · $code';
    }
    return writable ? '可输入' : '只读';
  }

  String get desktopHost =>
      widget.desktopName.trim().isEmpty ? '当前电脑' : widget.desktopName;

  Widget desktopRoute(Widget page) => PopScope<void>(
    onPopInvokedWithResult: (didPop, _) {
      if (!didPop) return;
      // 退场动画还没结束时也不再处理迟到的创建结果和输入。
      leaving = true;
      visibilityEpoch++;
      revoke();
    },
    child: page,
  );

  Widget desktopLobby(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final note = theme.textTheme.bodyMedium?.copyWith(
      color: colors.onSurfaceVariant,
      height: 1.55,
    );
    final active = currentPage;
    final epoch = visibilityEpoch;
    final id = selected;
    final picking = active && listed && id == null;
    final pending = id != null && info?['state'] == 'pending';
    final loading = busy || connecting && !pending;
    final number = id == null ? '' : id.substring(0, id.length.clamp(0, 8));
    return StudioToolPage(
      title: const Text('电脑终端', maxLines: 1, overflow: TextOverflow.ellipsis),
      actions: [
        if (picking)
          IconButton(
            tooltip: '刷新列表',
            icon: const Icon(Icons.refresh_rounded),
            onPressed: busy ? null : refresh,
          ),
      ],
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(22, 16, 22, 28),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 460),
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  Icon(
                    pending ? Icons.schedule_rounded : Icons.terminal_rounded,
                    size: 44,
                    color: colors.primary,
                  ),
                  const SizedBox(height: 14),
                  Text(
                    desktopHost,
                    maxLines: 3,
                    overflow: TextOverflow.ellipsis,
                    style: theme.textTheme.titleLarge,
                    textAlign: TextAlign.center,
                  ),
                  const SizedBox(height: 12),
                  if (picking) ...[
                    Text(
                      '命令以普通用户权限运行，无沙箱隔离。\n新建需电脑批准。返回仅分离，进程继续。',
                      style: note,
                      textAlign: TextAlign.center,
                    ),
                    if (items.isNotEmpty) ...[
                      const SizedBox(height: 18),
                      Material(
                        color: colors.surface,
                        shape: RoundedRectangleBorder(
                          borderRadius: BorderRadius.circular(20),
                          side: BorderSide(color: colors.outlineVariant),
                        ),
                        clipBehavior: Clip.antiAlias,
                        child: Column(
                          children: [
                            for (final entry in items.entries)
                              ListTile(
                                enabled: !busy && canAttach(entry.value),
                                title: Text(labelFor(entry.key)),
                                subtitle: Text(
                                  desktopStates[entry.value['state']]!,
                                ),
                                trailing: canAttach(entry.value)
                                    ? const Icon(Icons.chevron_right_rounded)
                                    : null,
                                onTap: !busy && canAttach(entry.value)
                                    ? () {
                                        if (desktopLive(epoch) &&
                                            selected == null)
                                          select(entry.key);
                                      }
                                    : null,
                              ),
                          ],
                        ),
                      ),
                    ],
                    const SizedBox(height: 20),
                    FilledButton.icon(
                      onPressed: !busy
                          ? () {
                              if (desktopLive(epoch) &&
                                  canCreate &&
                                  selected == null)
                                createTerminal();
                            }
                          : null,
                      icon: const Icon(Icons.add_rounded),
                      label: const Text('申请新终端'),
                    ),
                  ] else if (active && pending) ...[
                    Semantics(
                      liveRegion: true,
                      child: Text(
                        '等待电脑批准',
                        style: theme.textTheme.titleMedium,
                        textAlign: TextAlign.center,
                      ),
                    ),
                    const SizedBox(height: 6),
                    Text(
                      '编号 $number',
                      textAlign: TextAlign.center,
                      style: theme.textTheme.titleMedium?.copyWith(
                        color: colors.primary,
                        fontFamily: 'monospace',
                        letterSpacing: 1,
                      ),
                    ),
                    const SizedBox(height: 12),
                    Text(
                      '请在电脑核对编号。返回不会撤回申请。',
                      style: note,
                      textAlign: TextAlign.center,
                    ),
                    const SizedBox(height: 20),
                    OutlinedButton(
                      onPressed: busy ? null : closeTerminal,
                      child: const Text('撤回申请'),
                    ),
                    if (items.length > 1)
                      TextButton(
                        onPressed: busy
                            ? null
                            : () {
                                if (!desktopLive(epoch) ||
                                    id != selected ||
                                    info?['state'] != 'pending' ||
                                    busy)
                                  return;
                                dropDesktop('', suspend: true);
                                refresh();
                              },
                        child: const Text('查看其他终端'),
                      ),
                  ] else ...[
                    Semantics(
                      liveRegion: true,
                      child: Text(
                        !active
                            ? (foreground ? '电脑连接已失效' : '已暂停显示')
                            : error ??
                                  (listed
                                      ? '正在连接终端…'
                                      : busy
                                      ? '正在读取终端列表…'
                                      : '请刷新列表后选择终端。'),
                        style: note,
                        textAlign: TextAlign.center,
                      ),
                    ),
                    if (active && !loading) ...[
                      const SizedBox(height: 18),
                      FilledButton.icon(
                        onPressed: refresh,
                        icon: const Icon(Icons.refresh_rounded),
                        label: const Text('刷新列表'),
                      ),
                    ],
                  ],
                  const SizedBox(height: 12),
                  SizedBox(
                    height: 2,
                    child: active && loading
                        ? const LinearProgressIndicator()
                        : null,
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    if (desktop && (!currentPage || emulator == null || selected == null))
      return desktopRoute(desktopLobby(context));
    final colors = Theme.of(context).colorScheme;
    final disabled = busy || widget.sessionId.isEmpty;
    final waitingForList = !listed || (uncertainCreation && items.isEmpty);
    final confirmation = emptyRevision;
    final reconnect =
        ssh &&
        selected != null &&
        emulator == null &&
        !connecting &&
        !uncertainCreation &&
        info?['state'] == 'running' &&
        error != null;
    final retryId = selected;
    final media = MediaQuery.of(context);
    final height =
        media.size.height - media.padding.vertical - media.viewInsets.vertical;
    final toolbar = (height * .27).clamp(0.0, kToolbarHeight);
    final keys = selected == null ? 0.0 : (height * .27).clamp(0.0, 50.0);
    // 键盘逐步挤压上方的标签和状态栏，优先为终端保留可见行。
    // 标签不能完整显示时，标题栏提供同一份终端列表，切换不会依赖被裁掉的控件。
    final heading = (height - toolbar - keys - 2 - (selected == null ? 0 : 88))
        .clamp(0.0, double.infinity);
    final compact = heading < 54 && items.isNotEmpty;
    final page = StudioToolPage(
      toolbarHeight: toolbar,
      title: compact
          ? PopupMenuButton<String>(
              tooltip: '切换终端',
              enabled: !disabled,
              onSelected: select,
              itemBuilder: (_) => [
                for (final entry in items.entries)
                  CheckedPopupMenuItem(
                    value: entry.key,
                    checked: selected == entry.key,
                    enabled: !desktop || canAttach(entry.value),
                    child: Text(
                      labelFor(entry.key),
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
              ],
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Flexible(
                    child: Text(
                      error ??
                          '${info == null ? '终端' : labelFor(selected!)} · $status',
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                    ),
                  ),
                  const Icon(Icons.expand_more),
                ],
              ),
            )
          : Text(
              ssh || desktop
                  ? '电脑终端'
                  : widget.local
                  ? '本机终端'
                  : '会话终端',
            ),
      actions: [
        if (uncertainCreation && items.isNotEmpty)
          TextButton(
            onPressed: disabled ? null : refresh,
            child: const Text('核对终端列表'),
          )
        else if (selected == null && !waitingForList)
          IconButton(
            tooltip: '刷新列表',
            icon: const Icon(Icons.refresh_rounded),
            onPressed: disabled ? null : refresh,
          ),
        if (listed && !firstSsh && !uncertainCreation)
          IconButton(
            tooltip: desktop ? '申请新终端' : '新建终端',
            icon: const Icon(Icons.add_rounded),
            onPressed: disabled ? null : create,
          ),
        if (selected != null)
          PopupMenuButton<String>(
            enabled: !disabled,
            onSelected: (action) {
              switch (action) {
                case 'larger':
                  setState(() => fontSize++);
                case 'smaller':
                  setState(() => fontSize--);
                case 'refresh':
                  refresh();
                case 'paste':
                  paste();
                case 'keyboard':
                  showKeyboard();
                case 'rename':
                  rename();
                case 'attach':
                  if (selected != null) select(selected!, reconnect: true);
                case 'close':
                  closeTerminal();
              }
            },
            tooltip: '终端选项',
            itemBuilder: (_) => [
              if (writable) ...[
                const PopupMenuItem(value: 'keyboard', child: Text('唤起键盘')),
                const PopupMenuItem(value: 'paste', child: Text('粘贴')),
              ],
              const PopupMenuItem(value: 'refresh', child: Text('刷新列表')),
              const PopupMenuItem(value: 'attach', child: Text('重新连接')),
              if (!desktop)
                const PopupMenuItem(value: 'rename', child: Text('重命名')),
              PopupMenuItem(
                value: 'larger',
                enabled: fontSize < 22,
                child: const Text('放大字号'),
              ),
              PopupMenuItem(
                value: 'smaller',
                enabled: fontSize > 10,
                child: const Text('缩小字号'),
              ),
              const PopupMenuItem(value: 'close', child: Text('结束终端')),
            ],
          ),
      ],
      body: SafeArea(
        child: Column(
          children: [
            SizedBox(
              height: 2,
              child: busy || connecting
                  ? const LinearProgressIndicator()
                  : null,
            ),
            if (heading > 0)
              ConstrainedBox(
                constraints: BoxConstraints(maxHeight: heading),
                child: SingleChildScrollView(
                  primary: false,
                  child: Column(
                    children: [
                      if (items.isNotEmpty)
                        SizedBox(
                          height: 54,
                          child: SingleChildScrollView(
                            scrollDirection: Axis.horizontal,
                            padding: const EdgeInsets.symmetric(horizontal: 12),
                            child: Row(
                              children: [
                                for (final entry in items.entries)
                                  Padding(
                                    padding: const EdgeInsets.only(right: 8),
                                    child: GestureDetector(
                                      key: entry.key == selected
                                          ? activeTab
                                          : ValueKey(entry.key),
                                      onLongPress: disabled || desktop
                                          ? null
                                          : () => rename(entry.key),
                                      child: ChoiceChip(
                                        selected: entry.key == selected,
                                        showCheckmark: false,
                                        selectedColor: colors.primary,
                                        backgroundColor: colors.surface,
                                        labelStyle: TextStyle(
                                          color: entry.key == selected
                                              ? colors.onPrimary
                                              : colors.onSurface,
                                          fontWeight: FontWeight.w600,
                                        ),
                                        shape: const StadiumBorder(),
                                        side: BorderSide.none,
                                        avatar: Icon(
                                          entry.value['state'] == 'running'
                                              ? Icons.terminal
                                              : Icons.stop_circle_outlined,
                                          size: 17,
                                          color: entry.key == selected
                                              ? colors.onPrimary
                                              : colors.primary,
                                        ),
                                        label: ConstrainedBox(
                                          constraints: const BoxConstraints(
                                            maxWidth: 180,
                                          ),
                                          child: Text(
                                            labelFor(entry.key),
                                            maxLines: 1,
                                            overflow: TextOverflow.ellipsis,
                                          ),
                                        ),
                                        onSelected:
                                            disabled ||
                                                desktop &&
                                                    !canAttach(entry.value)
                                            ? null
                                            : (_) => select(entry.key),
                                      ),
                                    ),
                                  ),
                              ],
                            ),
                          ),
                        ),
                      if (creationError != null &&
                          !waitingForList &&
                          error == null)
                        _Notice(creationError!),
                      if (error != null && !waitingForList && !reconnect)
                        _Notice(
                          error!,
                          retry: uncertainCreation
                              ? null
                              : selected == null
                              ? refresh
                              : () => select(selected!, reconnect: true),
                        ),
                      if (info != null)
                        Container(
                          constraints: const BoxConstraints(minHeight: 48),
                          padding: const EdgeInsets.symmetric(horizontal: 14),
                          child: Row(
                            children: [
                              Expanded(
                                child: Text(
                                  desktop
                                      ? (info!['cwd'] == ''
                                            ? desktopHost
                                            : '$desktopHost · ${info!['cwd']}')
                                      : info!['cwd'] as String,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  style: const TextStyle(
                                    fontFamily: 'monospace',
                                    fontSize: 13,
                                  ),
                                ),
                              ),
                              if (writable)
                                Icon(
                                  Icons.circle,
                                  color: colors.primary,
                                  size: 8,
                                ),
                              const SizedBox(width: 6),
                              Text(status),
                              if (!writable &&
                                  !reconnect &&
                                  !connecting &&
                                  info!['state'] == 'running')
                                TextButton(
                                  onPressed: disabled
                                      ? null
                                      : () =>
                                            select(selected!, reconnect: true),
                                  child: const Text('重连'),
                                ),
                            ],
                          ),
                        ),
                    ],
                  ),
                ),
              ),
            Expanded(
              key: const ValueKey('terminal-screen'),
              child: waitingForList && widget.sessionId.isNotEmpty
                  ? _TerminalInitial(
                      error: error ?? creationError,
                      retry: busy ? null : refresh,
                      uncertainCreation: uncertainCreation,
                      host: widget.sshName,
                      manage:
                          widget.manageConnection != null &&
                              !uncertainCreation &&
                              !busy
                          ? () {
                              if (!mounted ||
                                  listed ||
                                  busy ||
                                  leaving ||
                                  uncertainCreation ||
                                  items.isNotEmpty)
                                return;
                              widget.manageConnection?.call();
                            }
                          : null,
                    )
                  : reconnect
                  ? _TerminalInitial(
                      error: error,
                      host: widget.sshName,
                      retry: disabled
                          ? null
                          : () {
                              if (!mounted ||
                                  selected != retryId ||
                                  retryId == null ||
                                  widget.stillConnected?.call() == false ||
                                  ModalRoute.of(context)?.isCurrent != true)
                                return;
                              request(() => attach(retryId));
                            },
                      reconnect: true,
                    )
                  : firstSsh
                  ? _NewComputerTerminal(
                      host: widget.sshName,
                      cancel: () => cancelFirst(confirmation),
                      create: disabled || connecting
                          ? null
                          : () => confirmFirst(confirmation),
                    )
                  : emulator != null
                  ? Stack(
                      fit: StackFit.expand,
                      children: [
                        // 控制权改变时 xterm 会移除内部 Focus。保留语义边界，让弹窗下的可访问节点不跨父级移动。
                        Semantics(
                          container: true,
                          explicitChildNodes: true,
                          child: RepaintBoundary(
                            child: Listener(
                              onPointerDown: trackTap,
                              onPointerMove: moveTap,
                              onPointerCancel: (event) {
                                _touches.remove(event.pointer);
                                cancelTap();
                              },
                              onPointerUp: releaseTap,
                              child: TerminalView(
                                emulator!,
                                key: emulator!.view,
                                controller: controller,
                                focusNode: focus,
                                scrollController: scroll,
                                shortcuts: const {},
                                onKeyEvent: hardware,
                                readOnly: !writable,
                                padding: const EdgeInsets.all(8),
                                hardwareKeyboardOnly: true,
                                textStyle: terminalStyle,
                              ),
                            ),
                          ),
                        ),
                        // 组词只在当前输入连接内短暂显示，不占终端行、不发给主机，不进入无障碍或历史。
                        Positioned(
                          left: 8,
                          right: 8,
                          top: 6,
                          child: IgnorePointer(
                            child: ExcludeSemantics(
                              child: ValueListenableBuilder<String>(
                                valueListenable: candidate,
                                builder: (_, text, _) => text.isEmpty
                                    ? const SizedBox.shrink()
                                    : Align(
                                        alignment: Alignment.centerLeft,
                                        child: DecoratedBox(
                                          decoration: BoxDecoration(
                                            color: colors.primaryContainer,
                                            borderRadius: BorderRadius.circular(
                                              8,
                                            ),
                                          ),
                                          child: Padding(
                                            padding: const EdgeInsets.symmetric(
                                              horizontal: 10,
                                              vertical: 4,
                                            ),
                                            child: Text(
                                              text,
                                              maxLines: 1,
                                              overflow: TextOverflow.ellipsis,
                                              style: TextStyle(
                                                color:
                                                    colors.onPrimaryContainer,
                                              ),
                                            ),
                                          ),
                                        ),
                                      ),
                              ),
                            ),
                          ),
                        ),
                        Positioned(
                          right: 10,
                          bottom: 8,
                          child: ValueListenableBuilder<bool>(
                            valueListenable: reviewing,
                            builder: (_, show, _) => show
                                ? IconButton.filledTonal(
                                    tooltip: '回到底部',
                                    onPressed: bottom,
                                    icon: const Icon(
                                      Icons.vertical_align_bottom_rounded,
                                    ),
                                  )
                                : const SizedBox.shrink(),
                          ),
                        ),
                      ],
                    )
                  : Center(
                      child: SingleChildScrollView(
                        child: Padding(
                          padding: const EdgeInsets.all(26),
                          child: Column(
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Icon(
                                Icons.terminal_rounded,
                                size: 46,
                                color: colors.primary,
                              ),
                              const SizedBox(height: 18),
                              Text(
                                widget.sessionId.isEmpty
                                    ? '请先打开一个会话'
                                    : connecting
                                    ? '正在连接终端…'
                                    : items.isEmpty
                                    ? (widget.local
                                          ? '打开一个本机终端'
                                          : '当前会话没有打开的终端')
                                    : '选择上方终端以连接',
                                textAlign: TextAlign.center,
                                style: Theme.of(context).textTheme.titleMedium,
                              ),
                              const SizedBox(height: 8),
                              Text(
                                ssh
                                    ? '退出页面会关闭本页的 SSH 终端'
                                    : widget.local
                                    ? 'Ubuntu  ·  /workspaces'
                                    : '终端输出不会加入对话。',
                                textAlign: TextAlign.center,
                              ),
                              const SizedBox(height: 20),
                              if (!connecting && !ssh)
                                FilledButton.icon(
                                  onPressed: disabled ? null : create,
                                  icon: const Icon(Icons.add),
                                  label: const Text('新建终端'),
                                ),
                            ],
                          ),
                        ),
                      ),
                    ),
            ),
            if (selected != null)
              SizedBox(
                height: keys,
                child: emulator == null
                    ? null
                    : _keys(emulator!, media.viewInsets.bottom > 0),
              ),
          ],
        ),
      ),
    );
    if (desktop) return desktopRoute(page);
    if (!ssh) return page;
    return PopScope<void>(
      canPop:
          !uncertainCreation &&
          !items.values.any((item) => item['state'] == 'running'),
      onPopInvokedWithResult: (didPop, _) async {
        // 退场动画结束前仍然 mounted。用户确认离开后，迟到的创建结果不能触发连接。
        if (didPop) {
          leaving = true;
          return;
        }
        if (askingExit || !mounted || leaving) return;
        askingExit = true;
        try {
          final close = await _confirm(
            context,
            '关闭电脑终端？',
            uncertainCreation
                ? '电脑可能已打开终端，退出会关闭本页的 SSH 终端。取消后可核对窗口。'
                : '退出会关闭本页所有 SSH 终端，正在执行的命令可能中断。',
            '退出',
          );
          if (close && mounted && ModalRoute.of(context)?.isCurrent == true) {
            leaving = true;
            Navigator.of(context).pop();
          }
        } finally {
          askingExit = false;
        }
      },
      child: page,
    );
  }

  Widget _keys(_SessionTerminal terminal, bool keyboardShown) {
    final colors = Theme.of(context).colorScheme;
    Widget key(String label, VoidCallback press, {bool active = false}) =>
        TextButton(
          style: TextButton.styleFrom(
            padding: const EdgeInsets.symmetric(horizontal: 9),
            minimumSize: const Size(44, 44),
            backgroundColor: active ? colors.primary : null,
            foregroundColor: active ? colors.onPrimary : colors.onSurface,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(12),
            ),
          ),
          onPressed: writable ? () => confirmedInput(press) : null,
          child: Text(label, maxLines: 1),
        );
    return ListView(
      padding: const EdgeInsets.symmetric(horizontal: 4),
      scrollDirection: Axis.horizontal,
      children: [
        IconButton(
          tooltip: keyboardShown ? '收起键盘' : '显示键盘',
          icon: Icon(
            keyboardShown
                ? Icons.keyboard_hide_outlined
                : Icons.keyboard_alt_outlined,
            size: 21,
          ),
          onPressed: !writable
              ? null
              : () {
                  if (keyboardShown) {
                    focus.unfocus();
                  } else {
                    showKeyboard();
                  }
                },
        ),
        key('Esc', () => terminal.keyInput(TerminalKey.escape)),
        key('Tab', () => terminal.keyInput(TerminalKey.tab)),
        for (final name in ['Ctrl', 'Alt'])
          Semantics(
            selected: terminal.modifier == name,
            child: key(
              name,
              () => terminal.toggle(name),
              active: terminal.modifier == name,
            ),
          ),
        key('Ctrl C', () => terminal.keyInput(TerminalKey.keyC, ctrl: true)),
        IconButton(
          tooltip: '粘贴',
          onPressed: writable ? paste : null,
          icon: const Icon(Icons.content_paste, size: 20),
        ),
        IconButton(
          tooltip: '复制选区',
          onPressed: copy,
          icon: const Icon(Icons.copy_outlined, size: 20),
        ),
        for (final entry in const {
          '←': TerminalKey.arrowLeft,
          '↑': TerminalKey.arrowUp,
          '↓': TerminalKey.arrowDown,
          '→': TerminalKey.arrowRight,
          'Enter': TerminalKey.enter,
          'Home': TerminalKey.home,
          'End': TerminalKey.end,
          'PgUp': TerminalKey.pageUp,
          'PgDn': TerminalKey.pageDown,
        }.entries)
          key(entry.key, () => terminal.keyInput(entry.value)),
        for (final symbol in const ['/', '-', '|', '~'])
          key(symbol, () => terminal.textInput(symbol)),
        key('Ctrl D', () => terminal.keyInput(TerminalKey.keyD, ctrl: true)),
        key('Ctrl L', () => terminal.keyInput(TerminalKey.keyL, ctrl: true)),
      ],
    );
  }
}

// 首次 SSH 确认与空状态合并。关闭确认不会创建远程进程。
class _NewComputerTerminal extends StatelessWidget {
  const _NewComputerTerminal({
    required this.host,
    required this.create,
    required this.cancel,
  });
  final VoidCallback cancel;
  final String host;
  final VoidCallback? create;

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.symmetric(horizontal: 28, vertical: 16),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 400),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.terminal_rounded, size: 46, color: colors.primary),
              const SizedBox(height: 16),
              Text(
                host.isEmpty ? '当前电脑' : host,
                style: theme.textTheme.titleLarge,
                textAlign: TextAlign.center,
              ),
              const SizedBox(height: 10),
              Text(
                '命令将以登录用户身份在电脑上运行。退出此页会关闭本页的 SSH 终端。',
                textAlign: TextAlign.center,
                style: theme.textTheme.bodyMedium?.copyWith(
                  color: colors.onSurfaceVariant,
                ),
              ),
              const SizedBox(height: 22),
              FilledButton.icon(
                icon: const Icon(Icons.add_rounded),
                label: const Text('确认新建'),
                onPressed: create,
              ),
              if (Navigator.canPop(context))
                TextButton(
                  onPressed: create == null ? null : cancel,
                  child: const Text('取消'),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

// 列表未返回时无法确定有没有会话。只在成功后展示空列表和创建入口。
class _TerminalInitial extends StatelessWidget {
  const _TerminalInitial({
    required this.error,
    required this.retry,
    this.uncertainCreation = false,
    this.reconnect = false,
    this.host = '',
    this.manage,
  });
  final String host;
  final bool uncertainCreation;
  final bool reconnect;
  final VoidCallback? manage;

  final String? error;
  final VoidCallback? retry;

  @override
  Widget build(BuildContext context) {
    if (error == null) return const SizedBox.expand();
    final theme = Theme.of(context);
    return Center(
      child: SingleChildScrollView(
        padding: const EdgeInsets.all(24),
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 360),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(
                Icons.terminal_rounded,
                size: 42,
                color: theme.colorScheme.onSurfaceVariant,
              ),
              const SizedBox(height: 16),
              Text(
                reconnect
                    ? '窗口已创建，尚未连接'
                    : uncertainCreation
                    ? '未能确认新终端'
                    : '未能读取终端列表',
                textAlign: TextAlign.center,
                style: theme.textTheme.titleMedium,
              ),
              if (host.isNotEmpty) ...[
                const SizedBox(height: 6),
                Text(
                  host,
                  textAlign: TextAlign.center,
                  style: theme.textTheme.labelLarge,
                ),
              ],
              const SizedBox(height: 8),
              Semantics(
                liveRegion: true,
                child: Text(
                  error!,
                  textAlign: TextAlign.center,
                  style: theme.textTheme.bodyMedium?.copyWith(
                    color: theme.colorScheme.onSurfaceVariant,
                  ),
                ),
              ),
              const SizedBox(height: 20),
              FilledButton.icon(
                onPressed: retry,
                icon: const Icon(Icons.refresh_rounded),
                label: Text(
                  reconnect
                      ? '重连此窗口'
                      : uncertainCreation
                      ? '核对终端列表'
                      : '重试',
                ),
              ),
              if (manage != null)
                TextButton(onPressed: manage, child: const Text('管理连接')),
            ],
          ),
        ),
      ),
    );
  }
}
