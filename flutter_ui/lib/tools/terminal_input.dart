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
  _SessionTerminal(
    super.cols,
    super.rows,
    super.screen, {
    required super.desktop,
  });
  final view = GlobalKey<TerminalViewState>();
  final _incoming = StringBuffer();
  int? _frame;
  Timer? _early;
  final _idle = TerminalIdleBudget();
  bool Function()? allowExtra;
  bool _largePlain = false;
  VoidCallback? _afterParse;
  _HistoryScroll? history;
  bool responding = false;
  String? modifier;
  VoidCallback? modifierChanged;
  ValueChanged<String>? checkPaste;
  bool _pasting = false;

  // xterm 4 的 Terminal.write 用 EscapeParser 处理整块后通知视图。使用同一个公开
  // 解析器跨批接续，避免大段普通日志先转成整型列表再逐字判断转义和字符宽度。
  late final _stream = EscapeParser(this);
  bool _inEscape = false;
  static const _minRun = 512;

  @override
  void write(String data) {
    _printedLast = false;
    var offset = 0;
    _largePlain = false;
    if (data.length >= _minRun &&
        history != null &&
        !_inEscape &&
        !insertMode &&
        !isUsingAltBuffer) {
      offset = _plainPrefix(data, 0);
      // 含控制符或宽字符的批次即使恢复了整行填充，也不能获得额外的空闲解析额度。
      _largePlain = offset == data.length && data.length >= 16384;
      while (data.length - offset > _minRun) {
        final next = _resumeAt(data, offset);
        if (next == data.length) break;
        _parseSpecial(data.substring(offset, next));
        offset = next;
        if (_inEscape || insertMode || isUsingAltBuffer) break;
        final end = _plainPrefix(data, offset);
        if (end == offset) break;
        offset = end;
      }
    }
    if (offset < data.length) {
      _parseSpecial(offset == 0 ? data : data.substring(offset));
    }
    // ESC 的结束字母本身也是 ASCII。只认可直接填入或被解析器独立消费的末字，宽度由单元数据决定。
    if (data.isNotEmpty &&
        (offset == data.length || _stream.tokenEnd - _stream.tokenBegin == 1)) {
      final last = data.codeUnitAt(data.length - 1);
      _printedLast = (last >= 0x20 && last <= 0x7e) || last >= 0xa0;
    }
    notifyListeners();
  }

  void _parseSpecial(String data) {
    _inEscape = true;
    _stream.write(data);
    // 未闭合的 CSI、OSC 或字符集指定会回滚至该序列开头，后续数据交还原解析器。
    _inEscape = _stream.tokenBegin == _stream.tokenEnd;
  }

  // 找连续的普通日志，避开 UTF-16 代理对。先让 xterm 解析开头 32 个字符，
  // 留出常见颜色序列的空间。切点只是候选，能否恢复仍由真实解析状态决定。
  int _resumeAt(String data, int offset) {
    var start = offset + 1;
    while (start + _minRun <= data.length) {
      // 从候选段末尾往前检查，遇到非普通字符便可跳过它之前的所有位置。
      var i = start + _minRun - 1;
      for (; i >= start; i--) {
        final code = data.codeUnitAt(i);
        if ((code < 0x20 || code > 0x7e) && code != 13 && code != 10) break;
      }
      if (i < start) return start + 32;
      start = i + 1;
    }
    return data.length;
  }

  int _plainPrefix(String data, int pos) {
    final target = buffer;
    final width = viewWidth;
    if (width < 3) return pos;
    // DEC 线框等字符集会改写码位。只在可打印 ASCII 全部原样映射时整行填充。
    for (var ch = 0x20; ch <= 0x7e; ch++) {
      if (target.charset.translate(ch) != ch) return pos;
    }
    final style = cursor;
    while (pos < data.length) {
      var code = data.codeUnitAt(pos);
      if (code == 0x0d || code == 0x0a) {
        if (code == 0x0d) {
          carriageReturn();
        } else {
          lineFeed();
        }
        pos++;
        continue;
      }
      if (code < 0x20 || code > 0x7e) break;
      final x = target.cursorX;
      // 最后一列与待折行状态有相同的公开光标值。让 xterm 完成折行和滚动。
      if (x == width - 1) {
        writeChar(code);
        pos++;
        continue;
      }
      final line = target.currentLine;
      final end = pos + width - x;
      var col = x;
      pos++;
      while (pos < end && pos < data.length) {
        final next = data.codeUnitAt(pos);
        if (next < 0x20 || next > 0x7e) break;
        line.setCell(col++, code, 1, style);
        code = next;
        pos++;
      }
      // 每段末字仍走 xterm，保留 REP 使用的上一字符以及行末待折行状态。
      target.setCursorX(col);
      writeChar(code);
    }
    return pos;
  }

  // 未满批的连续数据按帧合并。缓冲有上限，状态变化和输入前必须先处理已有数据。
  void enqueue(String data, {VoidCallback? afterParse}) {
    if (data.isEmpty) return;
    if (_incoming.length + data.length > 32 * 1024) drain();
    _incoming.write(data);
    // 本机尾包到达后宿主会等待，只有这批文本实际解析完成才能放行下一批。
    if (afterParse != null) _afterParse = afterParse;
    _frame ??= WidgetsBinding.instance.scheduleFrameCallback((_) {
      _frame = null;
      drain();
      _idle.reset();
    });
    // 前台空闲时可提前解析尾包，后续普通输出还要逐批检查耗时与交互状态。
    // 用事件而非连续微任务，先让已经排队的按键、状态切换和布局有机会执行。
    if (afterParse != null && _idle.canQueue) {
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
    if (_idle.extra &&
        (!_idle.canQueue ||
            binding.transientCallbackCount > 1 ||
            isUsingAltBuffer ||
            _inEscape ||
            insertMode ||
            !autoWrapMode ||
            originMode ||
            viewWidth < 24 ||
            buffer.marginTop != 0 ||
            buffer.marginBottom != viewHeight - 1 ||
            modifier != null ||
            _pasting ||
            allowExtra?.call() != true))
      return;
    final time = Stopwatch()..start();
    final data = _incoming.toString();
    if (_idle.extra &&
        !_idle.acceptsExtra(data, View.of(context).display.refreshRate))
      return;
    _parse(data);
    _idle.parsed(time.elapsedMicroseconds, plain: _largePlain);
  }

  void drain() {
    // 键盘、粘贴和状态变化要求立即解析已有数据，余下时间不再续批。
    _idle.interrupt();
    _early?.cancel();
    _early = null;
    if (_incoming.isEmpty) return;
    _parse(_incoming.toString());
  }

  void _parse(String data) {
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

  // xterm 改列宽时会重排文字，但可能沿用旧的光标列。只跟踪主屏最末折行中
  // 可以确认的追加位置，编辑器定位、受限滚动区和未完成的控制序列沿用原行为。
  bool _printedLast = false;

  CellAnchor? _appendPoint(int width) {
    final b = mainBuffer;
    if (!_printedLast ||
        history == null ||
        !reflowEnabled ||
        width == viewWidth ||
        width < 2 ||
        _inEscape ||
        isUsingAltBuffer ||
        insertMode ||
        originMode ||
        !autoWrapMode ||
        b.marginTop != 0 ||
        b.marginBottom != viewHeight - 1 ||
        b.absoluteCursorY != b.height - 1 ||
        b.cursorX <= 0) {
      return null;
    }
    final line = b.currentLine;
    if (!line.isWrapped || line.length < viewWidth) return null;
    final end = line.getTrimmedLength(viewWidth);
    // xterm 把零宽码点的起始列视作行尾，不能据此推断追加位置。
    if (end < viewWidth && line.getCodePoint(end) != 0) return null;
    if (end == viewWidth && b.cursorX == viewWidth - 1) {
      // xterm 4 将待折行和明确定位到末列显示为同一列。只在重排时从内部列左移一格，
      // 再用不夹到末列的 cursorGoForward 原样还原，不触碰保存的光标、样式或选区。
      b.moveCursorX(-1);
      final pendingWrap = b.cursorX == viewWidth - 1;
      b.cursorGoForward();
      if (!pendingWrap) return null;
    } else if (end != b.cursorX) {
      return null;
    }
    return line.createAnchor(end);
  }

  @override
  void _resizeScreen(int width, int height, int? pixelWidth, int? pixelHeight) {
    final point = _appendPoint(width);
    try {
      super._resizeScreen(width, height, pixelWidth, pixelHeight);
      final b = mainBuffer;
      if (point == null ||
          !point.attached ||
          point.y != b.height - 1 ||
          point.y != b.absoluteCursorY ||
          point.x <= 0 ||
          point.x > viewWidth ||
          point.x != b.currentLine.getTrimmedLength(viewWidth))
        return;
      b.setCursorX(point.x);
      if (point.x == viewWidth) b.cursorGoForward();
    } finally {
      point?.dispose();
    }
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
      if (width >= 2 && height >= 1) _measured = grid(width, height);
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
    allowExtra = null;
    modifierChanged = null;
    checkPaste = null;
    modifier = null;
    super.detach();
  }

  void toggle(String name) {
    _idle.interrupt();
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
