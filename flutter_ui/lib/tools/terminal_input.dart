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

  // 只在布局应用累计位移。jumpTo 会结束手指拖动，强行写像素还会被下一帧惯性滚动覆盖。
  double _adjustment = 0;
  double get readingAt => pixels + _adjustment;
  void alignTo(double target) {
    _adjustment = target - pixels;
  }

  @override
  bool applyContentDimensions(double min, double max) {
    if (_adjustment != 0 && hasPixels) {
      final target = readingAt;
      _adjustment = 0;
      if (pixels >= min) correctBy(target.clamp(min, max) - pixels);
    }
    return super.applyContentDimensions(min, max);
  }

  @override
  void jumpTo(double value) {
    if (WidgetsBinding.instance.schedulerPhase ==
            SchedulerPhase.postFrameCallbacks &&
        hasContentDimensions &&
        value == maxScrollExtent &&
        extentAfter > 1)
      return;
    _adjustment = 0;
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
  Timer? _early;
  bool _usedIdle = false;
  VoidCallback? _afterParse;
  _HistoryScroll? history;
  bool responding = false;
  String? modifier;
  VoidCallback? modifierChanged;
  ValueChanged<String>? checkPaste;
  bool _pasting = false;

  // 未满批的连续数据按帧合并。缓冲有上限，状态变化和输入前必须先处理已有数据。
  void enqueue(String data, {VoidCallback? afterParse}) {
    if (data.isEmpty) return;
    if (_incoming.length + data.length > 32 * 1024) drain();
    _incoming.write(data);
    // 本机尾包到达后宿主会等待，只有这批文本实际解析完成才能放行下一批。
    if (afterParse != null) _afterParse = afterParse;
    _frame ??= WidgetsBinding.instance.scheduleFrameCallback((_) {
      _frame = null;
      _usedIdle = false;
      drain();
    });
    // 宿主正在等待这一批的回执。只在前台空闲时提前解析一批，让重绘仍由下一帧合并。
    // 用事件而非连续微任务，先让已经排队的按键、状态切换和布局有机会执行。
    if (afterParse != null && !_usedIdle) {
      _early ??= Timer(Duration.zero, _drainIdle);
    }
  }

  void _drainIdle() {
    _early = null;
    final binding = WidgetsBinding.instance;
    final context = view.currentContext;
    final scroll = history;
    if (_frame == null ||
        _afterParse == null ||
        _pending != null ||
        !binding.framesEnabled ||
        binding.lifecycleState != AppLifecycleState.resumed ||
        binding.schedulerPhase != SchedulerPhase.idle ||
        context == null ||
        !context.mounted ||
        ModalRoute.isCurrentOf(context) != true ||
        scroll == null ||
        scroll.positions.length != 1 ||
        scroll.position.isScrollingNotifier.value ||
        _reading != null) {
      return;
    }
    _usedIdle = true;
    drain();
  }

  void drain() {
    _early?.cancel();
    _early = null;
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

  _HistoryPosition? get _reading {
    final scroll = history;
    if (scroll == null || scroll.positions.length != 1 || buffer.isAltBuffer)
      return null;
    final current = scroll.position;
    if (current is! _HistoryPosition ||
        !current.hasContentDimensions ||
        current.extentAfter <= 1 ||
        current.readingAt < 0)
      return null;
    return current;
  }

  double? _lastHeight;
  (int, int)? _measured;
  (int, int)? get settledGrid =>
      _pending == null && _measured == (viewWidth, viewHeight)
      ? _measured
      : null;

  // 字号变化发生在当前布局，行列重排则在尺寸稳定后。先按新行高保持同一行内的相对位置。
  @override
  void resize(int width, int height, [int? pixelWidth, int? pixelHeight]) {
    if (pixelHeight != null &&
        pixelHeight > 0 &&
        pixelWidth != null &&
        pixelWidth > 0) {
      // 只采纳布局传来的网格，不让主机输出的控制序列决定另一个窗口的初始尺寸。
      if (width >= 2 && height >= 1)
        _measured = (width.clamp(2, 500), height.clamp(1, 200));
      final before = _lastHeight;
      final after =
          view.currentState?.renderTerminal.lineHeight ??
          pixelHeight.toDouble();
      _lastHeight = after;
      if (before != null && before > 0 && before != after) {
        final position = _reading;
        if (position != null)
          position.alignTo(position.readingAt * after / before);
      }
    }
    super.resize(width, height, pixelWidth, pixelHeight);
  }

  // 横竖屏、分屏或字号改变列数后，同一条日志的物理行号也会变化。由 xterm 的单元锚点跟踪重排。
  @override
  void resizeViewport(int width, int height, int pixelWidth, int pixelHeight) {
    final position = _reading;
    final line = _lastHeight;
    if (position == null || width == viewWidth || line == null || line <= 0) {
      return super.resizeViewport(width, height, pixelWidth, pixelHeight);
    }
    final index = position.readingAt ~/ line;
    if (index >= buffer.lines.length)
      return super.resizeViewport(width, height, pixelWidth, pixelHeight);
    final within = position.readingAt - index * line;
    final anchor = buffer.createAnchor(0, index);
    try {
      super.resizeViewport(width, height, pixelWidth, pixelHeight);
      position.alignTo(anchor.attached ? anchor.y * line + within : 0);
    } finally {
      anchor.dispose();
    }
  }

  // 历史满时 xterm 会淘汰最早的行。回看日志要固定当前行，而非固定它原来的索引。
  void _writeFrame(String data) {
    final position = _reading;
    if (position == null || position.readingAt <= 0) return write(data);
    final height = view.currentState?.renderTerminal.lineHeight;
    if (height == null || height <= 0) return write(data);
    final lines = buffer.lines;
    final index = position.readingAt ~/ height;
    if (index >= lines.length) return write(data);
    final anchor = lines[index];
    write(data);
    if (!identical(buffer.lines, lines) || lines.length < lines.maxLength)
      return;
    if (!anchor.attached) {
      // 正在阅读的那行也已被淘汰，停在最早尚存的内容。
      position.alignTo(0);
    } else if (anchor.index < index) {
      position.alignTo(position.readingAt - (index - anchor.index) * height);
    }
  }

  @override
  void detach() {
    _early?.cancel();
    _early = null;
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

/// 会话终端与 Android 输入法之间只保留一格退格占位和未确认的组词。
/// 每个输入连接独占当前终端和控制权，退出、失焦或切换标签立即失效。
class _TerminalIme with TextInputClient {
  _TerminalIme(this.terminal, this.valid, this.candidate);

  final _SessionTerminal terminal;
  final bool Function() valid;
  final ValueChanged<String> candidate;
  TextInputConnection? _channel;
  static const _start = TextEditingValue(
    text: ' ',
    selection: TextSelection.collapsed(offset: 1),
  );
  TextEditingValue _value = _start;
  bool get composing =>
      _value.isComposingRangeValid && !_value.composing.isCollapsed;
  bool get attached => _channel?.attached == true && valid();

  void show() {
    if (!valid()) return;
    if (_channel == null) {
      // 关闭个性化学习和自动替换，保留中日韩候选。Android 关闭候选会强制切到密码键盘。
      _channel = TextInput.attach(
        this,
        const TextInputConfiguration(
          inputType: TextInputType.text,
          inputAction: TextInputAction.newline,
          autocorrect: false,
          enableSuggestions: true,
          enableIMEPersonalizedLearning: false,
          smartDashesType: SmartDashesType.disabled,
          smartQuotesType: SmartQuotesType.disabled,
          keyboardAppearance: Brightness.dark,
        ),
      );
      _channel!.setEditingState(_start);
    }
    _channel!.show();
  }

  void close() {
    final previous = _channel;
    connectionClosed();
    if (previous?.attached == true) previous!.close();
  }

  @override
  void connectionClosed() {
    _channel = null;
    if (composing) candidate('');
    _value = _start;
  }

  @override
  TextEditingValue get currentTextEditingValue => _value;
  @override
  AutofillScope? get currentAutofillScope => null;

  @override
  void updateEditingValue(TextEditingValue value) {
    if (!attached) return;
    final wasComposing = composing;
    _value = value;
    if (composing) {
      final text = value.composing.textInside(value.text);
      candidate(
        text.contains(_confirmPaste)
            ? ''
            : String.fromCharCodes(text.runes.take(64)),
      );
      return;
    }
    if (wasComposing) candidate('');
    _value = _start;
    if (value != _start) _channel!.setEditingState(_start);
    if (value.text.isEmpty) {
      // 清空输入法候选是取消组词，不能删除 shell 里已确认的字符。
      if (!wasComposing) terminal.keyInput(TerminalKey.backspace);
      return;
    }
    // 有些输入法整段替换，有些在光标后追加。不得 trim 用户的前导或末尾空白。
    final text = value.text.startsWith(_start.text)
        ? value.text.substring(1)
        : value.text;
    if (text.isEmpty) return;
    if (text == '\n' || text == '\r') {
      terminal.keyInput(TerminalKey.enter);
    } else if (text.contains(_confirmPaste)) {
      // 输入法内置剪贴板同样需要经过粘贴确认，不能逐行拆开直接执行。
      terminal.paste(text);
    } else {
      terminal.textInput(text);
    }
  }

  @override
  void performAction(TextInputAction action) {
    if (!attached || composing) return;
    if (action == TextInputAction.done || action == TextInputAction.newline) {
      terminal.keyInput(TerminalKey.enter);
    }
  }

  @override
  void performPrivateCommand(String action, Map<String, dynamic> data) {}
  @override
  void updateFloatingCursor(RawFloatingCursorPoint point) {}
  @override
  void showAutocorrectionPromptRect(int start, int end) {}
}
