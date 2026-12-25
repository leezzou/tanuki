part of 'tools.dart';

// xterm 4 在键盘高度每次变化后的帧尾都会要求跳到末尾。用户已上翻时保留原位置，
// 不影响手势滚动、主动回到底部和输入按键。
class _HistoryScroll extends ScrollController {
  _HistoryScroll() : super(keepScrollOffset: false);

  @override
  ScrollPosition createScrollPosition(
    ScrollPhysics physics,
    ScrollContext context,
    ScrollPosition? oldPosition,
  ) => _HistoryPosition(
    physics: physics,
    context: context,
    oldPosition: oldPosition,
    keepScrollOffset: false,
  );
}

class _HistoryPosition extends ScrollPositionWithSingleContext {
  _HistoryPosition({
    required super.physics,
    required super.context,
    super.oldPosition,
    super.keepScrollOffset,
  });

  @override
  void jumpTo(double value) {
    if (WidgetsBinding.instance.schedulerPhase ==
            SchedulerPhase.postFrameCallbacks &&
        hasContentDimensions &&
        value == maxScrollExtent &&
        extentAfter > 1)
      return;
    super.jumpTo(value);
  }
}

final _confirmPaste = RegExp(r'[\x00-\x1f\x7f-\x9f\u2028\u2029]');

/// 仅供会话终端使用。系统登录终端有独立的输入生命周期。
class _SessionTerminal extends _TerminalScreen {
  _SessionTerminal(super.cols, super.rows, super.screen);
  final view = GlobalKey<TerminalViewState>();
  final _incoming = StringBuffer();
  int? _frame;
  VoidCallback? _afterParse;
  _HistoryScroll? history;
  bool responding = false;
  String? modifier;
  VoidCallback? modifierChanged;
  ValueChanged<String>? checkPaste;
  bool _pasting = false;

  // 同一帧内的连续数据只触发一次解析和重绘。缓冲设上限，状态变化和输入前必须先处理已有数据。
  void enqueue(String data, {VoidCallback? afterParse}) {
    if (data.isEmpty) return;
    if (_incoming.length + data.length > 32 * 1024) drain();
    _incoming.write(data);
    // 本机尾包到达后宿主会等待，只有这批文本实际解析完成才能放行下一批。
    if (afterParse != null) _afterParse = afterParse;
    _frame ??= WidgetsBinding.instance.scheduleFrameCallback((_) {
      _frame = null;
      drain();
    });
  }

  void drain() {
    if (_incoming.isEmpty) return;
    final data = _incoming.toString();
    _incoming.clear();
    final done = _afterParse;
    _afterParse = null;
    responding = true;
    try {
      _writeFrame(data);
    } finally {
      responding = false;
    }
    done?.call();
  }

  // 历史满时 xterm 会淘汰最早的行。回看日志要固定当前行，而非固定它原来的索引。
  void _writeFrame(String data) {
    final scroll = history;
    if (scroll == null || !scroll.hasClients || buffer.isAltBuffer)
      return write(data);
    final position = scroll.position;
    if (!position.hasContentDimensions ||
        position.extentAfter <= 1 ||
        position.pixels <= 0 ||
        position.isScrollingNotifier.value)
      return write(data);
    final height = view.currentState?.renderTerminal.lineHeight;
    if (height == null || height <= 0) return write(data);
    final lines = buffer.lines;
    final index = position.pixels ~/ height;
    if (index >= lines.length) return write(data);
    final anchor = lines[index];
    write(data);
    if (!identical(buffer.lines, lines) || lines.length < lines.maxLength)
      return;
    if (!anchor.attached) {
      // 正在阅读的那行也已被淘汰，停在最早尚存的内容。
      position.jumpTo(0);
    } else if (anchor.index < index) {
      position.jumpTo(position.pixels - (index - anchor.index) * height);
    }
  }

  @override
  void detach() {
    if (_frame != null)
      WidgetsBinding.instance.cancelFrameCallbackWithId(_frame!);
    _frame = null;
    _incoming.clear();
    _afterParse = null;
    history = null;
    modifierChanged = null;
    checkPaste = null;
    modifier = null;
    super.detach();
  }

  void toggle(String name) {
    modifier = modifier == name ? null : name;
    modifierChanged?.call();
  }

  String? _take() {
    final key = modifier;
    if (key != null) {
      modifier = null;
      modifierChanged?.call();
    }
    return key;
  }

  // 不在 onOutput 上拼接修饰符，否则终端查询回复、鼠标上报也会被改写。
  @override
  bool keyInput(
    TerminalKey key, {
    bool shift = false,
    bool ctrl = false,
    bool alt = false,
  }) {
    drain();
    if (ctrl || alt) _take();
    // xterm 4 默认键表用数字小键盘模式判断方向键。这里按 DECCKM 和实际修饰键编码。
    final arrow = switch (key) {
      TerminalKey.arrowUp => 'A',
      TerminalKey.arrowDown => 'B',
      TerminalKey.arrowRight => 'C',
      TerminalKey.arrowLeft => 'D',
      _ => null,
    };
    if (arrow != null) {
      final mode =
          1 +
          (shift ? 1 : 0) +
          ((alt || modifier == 'Alt') ? 2 : 0) +
          ((ctrl || modifier == 'Ctrl') ? 4 : 0);
      _take();
      final prefix = mode != 1
          ? '[1;$mode'
          : cursorKeysMode
          ? 'O'
          : '[';
      super.textInput('\x1b$prefix$arrow');
      return true;
    }
    if (modifier == 'Alt' &&
        key.index >= TerminalKey.keyA.index &&
        key.index <= TerminalKey.keyZ.index) {
      textInput(
        String.fromCharCode(
          (shift ? 65 : 97) + key.index - TerminalKey.keyA.index,
        ),
      );
      return true;
    }
    final accepted = super.keyInput(
      key,
      shift: shift,
      ctrl: ctrl || modifier == 'Ctrl',
      alt: alt || modifier == 'Alt',
    );
    // 输入法可能先尝试按键，再回退到 textInput。
    if (accepted) _take();
    return accepted;
  }

  @override
  void textInput(String text) {
    drain();
    if (text.isEmpty) return;
    final key = _take();
    // 输入法的剪贴板可能直接提交多行文本，不能绕过显式确认。
    if (!_pasting && text.length > 1 && text.contains(_confirmPaste)) {
      checkPaste?.call(text);
      return;
    }
    if (key != null && text.length == 1) {
      if (key == 'Alt') return super.textInput('\x1b$text');
      final code = text.toUpperCase().codeUnitAt(0);
      if (code >= 64 && code <= 95)
        return super.textInput(String.fromCharCode(code - 64));
      if (text == ' ') return super.textInput('\x00');
      if (text == '?') return super.textInput('\x7f');
    }
    super.textInput(text);
  }

  @override
  void paste(String text) => checkPaste?.call(text);

  void commitPaste(String text) {
    drain();
    _take();
    _pasting = true;
    try {
      super.paste(text);
    } finally {
      _pasting = false;
    }
  }
}
