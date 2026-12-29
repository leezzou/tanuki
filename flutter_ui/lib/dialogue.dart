part of 'main.dart';

/// 一条回复共用一个选择区域。流式追加时复用已完成的排版和绘制层。
class _ReplyBody extends StatefulWidget {
  const _ReplyBody({
    required this.text,
    required this.chat,
    required this.streaming,
    required this.reveal,
  });
  final ChatModel chat;
  final String text;
  final bool streaming;
  final bool reveal;

  @override
  State<_ReplyBody> createState() => _ReplyBodyState();
}

// 每块只持有自己的原文，避免在链接和代码回调里保留之前的整篇快照。
class _ReplyPage extends StatelessWidget {
  const _ReplyPage({
    required this.text,
    required this.chat,
    required this.streaming,
    required this.reveal,
  });
  final ChatModel chat;
  final String text;
  final bool streaming;
  final bool reveal;

  static const _size = 16.0;
  static const _spacing = 11.0;

  static double gap(BuildContext context) => md.blockGap(
    context,
    const md.GptMarkdownConfig(
      style: TextStyle(fontSize: _size),
      styleSheet: md.GptMarkdownStyleSheet(blockSpacing: _spacing),
    ),
  );

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final motion = reveal && !MediaQuery.disableAnimationsOf(context);
    final style = TextStyle(
      fontSize: _size,
      height: 1.58,
      letterSpacing: .05,
      color: colors.onSurface,
    );
    final accent = colors.surfaceContainerLow;
    return md.GptMarkdown(
      text,
      style: style,
      isStreaming: streaming,
      animation: motion
          ? md.GptMarkdownAnimation.fade
          : md.GptMarkdownAnimation.none,
      charactersPerSecond: 120,
      revealFadeSeconds: .16,
      // 消息不触发网络图片或 HTML 资源加载，链接交给宿主检查。
      html: false,
      autolinkSchemes: const {'https', 'http'},
      imageBuilder: (context, url, width, height) => const Text('〔图片〕'),
      onLinkTap: (url, title) => chat.action('link', {'url': url}),
      styleSheet: md.GptMarkdownStyleSheet(
        blockSpacing: _spacing,
        // 表头与正文共用豆芽主题，避免系统与应用明暗设置不同时失去对比度。
        table: md.TableStyle(
          headerBackground: colors.surfaceContainerHighest,
          borderColor: colors.outline.withValues(alpha: .55),
        ),
        heading: md.HeadingStyle(
          showDivider: false,
          textStyle: style.copyWith(
            fontSize: 18,
            height: 1.42,
            fontWeight: FontWeight.w700,
          ),
        ),
        inlineCode: md.InlineCodeStyle(
          color: colors.onSurface,
          fontFamily: 'monospace',
          fontSizeFactor: .84,
          backgroundColor: colors.surface.withValues(alpha: .65),
          borderColor: colors.outlineVariant.withValues(alpha: .45),
          borderRadius: const Radius.circular(5),
        ),
      ),
      codeBuilder: (context, name, code, closed) {
        final source = code.endsWith('\n')
            ? code.substring(0, code.length - 1)
            : code;
        return DecoratedBox(
          decoration: BoxDecoration(
            color: Color.alphaBlend(
              colors.surface.withValues(alpha: .55),
              accent,
            ),
            borderRadius: BorderRadius.circular(16),
            border: Border.all(
              color: colors.outlineVariant.withValues(alpha: .66),
            ),
          ),
          child: _CodeCard(
            chat: chat,
            text: source,
            language: name.trim().split(RegExp(r'\s+')).first,
            closed: closed,
          ),
        );
      },
    );
  }
}

// 保留解析器的分段缓存。只合并连续追加的展示快照，首段、纠正、落盘都立即渲染。
class _ReplyBodyState extends State<_ReplyBody> {
  static const _interval = Duration(milliseconds: 32);
  Widget? _document;
  _ReplyBody? _shown;
  late Duration _drawnAt;
  Timer? _trailing;

  // 解析器内部会缓存段落，但每次仍要遍历全文，尾部淡入时还会重绘所有段落。
  // 一块至少约千字，避免短段落各占一个图层。历史静态消息沿用单个文档。
  static const _pageSize = 1024;
  static final _plainStart = RegExp(r'^[\p{L}\p{N}]', unicode: true);
  static final _interactive = RegExp(r'[\x60~|\\<\[]|://');
  final _pages = <Widget>[];
  int _tail = 0;
  bool _live = false;
  bool _keepTogether = false;
  bool _selecting = false;
  Set<_ReplyBodyState>? _selectionOwner;

  // 从底部开始选取时，后续增量也要保持原文的屏幕坐标，避免选区首行被滚掉。
  void _selectionChanged(bool active) {
    if (_selecting == active) return;
    _selecting = active;
    if (active) {
      _selectionOwner = context
          .findAncestorStateOfType<_ConversationState>()
          ?._selectedReplies;
      _selectionOwner?.add(this);
    } else {
      _selectionOwner?.remove(this);
      _selectionOwner = null;
    }
  }

  Widget _page(String text, {bool sealed = false}) => _ReplyPage(
    text: text,
    chat: widget.chat,
    streaming: !sealed && widget.streaming,
    // 新块挂载时会立即显示。已完成部分同时收尾，不能让结论先于正文出现。
    reveal: !sealed && widget.reveal,
  );

  // 读屏保留各段、链接等子节点，更新尾段时不再合并前面各块的语义树。
  Widget _isolate(Widget page) => Semantics(
    container: true,
    explicitChildNodes: true,
    child: RepaintBoundary(child: page),
  );

  void _seal(String text, int shownLength) {
    // 已显示的内容不能搬到新块。缩短旧块会重播前文，还会丢失选区和表格滚动位置。
    final earliest = math.max(shownLength, _tail + _pageSize);
    if (_keepTogether ||
        text.length <= earliest ||
        text.indexOf('\n\n', earliest - 2) < 0) {
      return;
    }
    if (shownLength > _tail &&
        widget.reveal &&
        !MediaQuery.disableAnimationsOf(context)) {
      // 退出逐字动画会替换段落外层。已有选区、代码卡或可横滑内容时保留原树。
      if (_selecting) return;
      if (_interactive.hasMatch(text.substring(_tail, shownLength))) {
        _keepTogether = true;
        return;
      }
    }
    final active = text.substring(_tail);
    // 原文偏移必须和解析器一致；遇到换行归一化时留在同一文档。
    if (active.contains('\r')) {
      _keepTogether = true;
      return;
    }
    final segments = md.splitStreamSegments(
      active.trim(),
      html: md.MarkdownHtml.none,
    );
    var end = _tail;
    for (final segment in segments) {
      final start = text.indexOf(segment, end);
      if (start < 0) return;
      // 只在解析器确认独立、边界没有缩进或尾空格、下一段已有正文时落块。
      if (start >= earliest &&
          start - _tail >= _pageSize &&
          start == end + 2 &&
          text.startsWith('\n\n', end) &&
          text[end - 1].trim().isNotEmpty &&
          _plainStart.hasMatch(segment)) {
        _pages.add(_isolate(_page(text.substring(_tail, start), sealed: true)));
        _tail = start;
      }
      // 引用链接和脚注的定义可出现在任意后续段落，从首个可能的引用起不再切分。
      if (segment.contains('[')) {
        _keepTogether = true;
        return;
      }
      end = start + segment.length;
    }
  }

  Widget _body(BuildContext context, _ReplyBody? shown) {
    _live |= widget.streaming;
    if (!_live) return _page(widget.text);

    final append =
        shown != null &&
        shown.chat == widget.chat &&
        shown.reveal == widget.reveal &&
        widget.text.startsWith(shown.text);
    if (!append) {
      _pages.clear();
      _tail = 0;
      _keepTogether = false;
    }
    if (widget.streaming) _seal(widget.text, append ? shown.text.length : 0);
    final last = _page(widget.text.substring(_tail));
    return Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.start,
      textDirection: TextDirection.ltr,
      spacing: _ReplyPage.gap(context),
      children: [..._pages, _isolate(last)],
    );
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _document = null;
  }

  @override
  void dispose() {
    _trailing?.cancel();
    _selectionOwner?.remove(this);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final now = WidgetsBinding.instance.currentFrameTimeStamp;
    final document = _document;
    final shown = _shown;
    if (document != null &&
        shown != null &&
        shown.chat == widget.chat &&
        shown.streaming == widget.streaming &&
        shown.reveal == widget.reveal) {
      if (widget.text == shown.text) {
        _trailing?.cancel();
        _trailing = null;
        return document;
      }
      final remaining = _interval - (now - _drawnAt);
      if (widget.streaming &&
          !MediaQuery.disableAnimationsOf(context) &&
          remaining > Duration.zero &&
          widget.text.startsWith(shown.text)) {
        // 以首帧为准，后续增量不重置截止时间。绘制时再取最新内容。
        _trailing ??= Timer(remaining, () {
          _trailing = null;
          setState(() {});
        });
        return document;
      }
    }
    _trailing?.cancel();
    _trailing = null;
    _shown = widget;
    _drawnAt = now;
    return _document = _ReplyPhase(
      streaming: widget.streaming,
      child: SelectionArea(
        onSelectionChanged: (selection) =>
            _selectionChanged(selection?.plainText.isNotEmpty ?? false),
        child: _body(context, shown),
      ),
    );
  }
}

// 解析器会复用原封不动的代码段，尤其是末尾没写结束围栏的段落。
// 让未闭合的代码卡单独接收完成状态，无需重建或重播整篇回答。
class _ReplyPhase extends InheritedWidget {
  const _ReplyPhase({required this.streaming, required super.child});

  final bool streaming;

  @override
  bool updateShouldNotify(_ReplyPhase oldWidget) =>
      oldWidget.streaming != streaming;
}

class _SourceListing extends StatelessWidget {
  const _SourceListing({
    required this.text,
    required this.language,
    required this.ready,
    required this.wrap,
  });
  final String text;
  final String language;
  final bool ready;
  final bool wrap;
  static final _syntax = allLanguagesRegistry();

  @override
  Widget build(BuildContext context) {
    final style = TextStyle(
      fontFamily: 'monospace',
      fontSize: 13,
      height: 1.5,
      color: Theme.of(context).colorScheme.onSurface,
    );
    // 源码还在增长时不为每个字触发整块高亮，超长块和未知语法退回可选择的文本。
    final grammar = ready && text.length <= 16384
        ? _syntax.lookup(language.toLowerCase())
        : null;
    if (grammar == null) {
      final body = SelectableText(text, style: style);
      return wrap
          ? body
          : SingleChildScrollView(
              primary: false,
              scrollDirection: Axis.horizontal,
              child: body,
            );
    }
    return syntax.CodeTheme(
      data: syntax.CodeThemeData(brightness: Theme.of(context).brightness),
      child: syntax.CodeView(
        text,
        language: grammar,
        wrap: wrap,
        padding: EdgeInsets.zero,
        style: style,
      ),
    );
  }
}

// 旧卡在回执展开期间继续绘制，提交后第一帧即退出触摸、焦点和读屏。
class _QuestionSpace extends StatelessWidget {
  const _QuestionSpace({required this.question});
  final Widget? question;

  static Widget _reveal(Widget child, Animation<double> animation) =>
      SizeTransition(
        alignment: Alignment.topCenter,
        sizeFactor: animation,
        child: FadeTransition(opacity: animation, child: child),
      );

  static Widget _entry(Widget child, {required bool leaving}) => IgnorePointer(
    key: child.key,
    ignoring: leaving,
    child: ExcludeFocus(
      excluding: leaving,
      child: ExcludeSemantics(excluding: leaving, child: child),
    ),
  );

  @override
  Widget build(BuildContext context) {
    final reduce = MediaQuery.disableAnimationsOf(context);
    return AnimatedSwitcher(
      duration: reduce ? Duration.zero : _answerDuration,
      switchInCurve: Curves.easeOutCubic,
      switchOutCurve: Curves.easeOutCubic.flipped,
      transitionBuilder: _reveal,
      layoutBuilder: (current, old) {
        if (current != null) return _entry(current, leaving: false);
        if (reduce || old.isEmpty) return const SizedBox.shrink();
        return _entry(old.last, leaving: true);
      },
      // 两个问题直接交替时复用展开位置，内部问题仍按各自的标识重置。
      child: question == null ? null : KeyedSubtree(child: question!),
    );
  }
}

const _answerDuration = Duration(milliseconds: 230);

class _AnswerSpace extends StatelessWidget {
  const _AnswerSpace({required this.children});
  final List<Widget> children;
  @override
  Widget build(BuildContext context) {
    final body = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: children,
    );
    if (MediaQuery.disableAnimationsOf(context)) return body;
    return AnimatedSize(
      alignment: Alignment.topCenter,
      duration: _answerDuration,
      curve: Curves.easeOutCubic,
      child: body,
    );
  }
}

const _replyEntrance = Duration(milliseconds: 240);
const _arrivalEase = Cubic(.23, 1, .32, 1);
const _replyGrowth = Interval(0, .85, curve: Curves.easeOutCubic);

/// 只有到达时就在视口内的行才有入场效果。滚回历史和重复投递不再次播放。
class _Arrival extends StatefulWidget {
  const _Arrival({
    super.key,
    this.receipts,
    this.replacesWait = false,
    required this.animate,
    required this.outgoing,
    required this.child,
  });
  final List<_AnswerReceipt>? receipts;
  final bool replacesWait;
  final bool animate;
  final bool outgoing;
  final Widget child;
  @override
  State<_Arrival> createState() => _ArrivalState();
}

class _ArrivalState extends State<_Arrival>
    with SingleTickerProviderStateMixin {
  AnimationController? entrance;
  bool firstFrame = true;
  late final bool replacesWait = widget.replacesWait;

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    // 低动态也要消耗首次展示机会，切换偏好不能把已读消息收回再展开。
    final arriving = firstFrame && widget.animate;
    firstFrame = false;
    if (MediaQuery.disableAnimationsOf(context)) {
      entrance?.value = 1;
    } else if (arriving) {
      entrance = AnimationController(
        vsync: this,
        duration: widget.outgoing
            ? const Duration(milliseconds: 280)
            : _replyEntrance,
      )..forward();
    }
  }

  @override
  void dispose() {
    entrance?.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final animation = entrance;
    final body = Column(
      mainAxisSize: MainAxisSize.min,
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        widget.child,
        if (widget.child is _Steps)
          _AnswerSpace(children: widget.receipts ?? const [])
        else
          ...?widget.receipts,
      ],
    );
    if (animation == null) return body;
    // 发出时输入框已清空，立刻给气泡完整高度，第一帧就能读到全部文字。
    if (widget.outgoing) {
      return AnimatedBuilder(
        animation: animation,
        child: body,
        builder: (context, child) {
          final t = Easing.emphasizedDecelerate.transform(animation.value);
          return Opacity(
            opacity: .88 + .12 * t,
            child: Transform.translate(
              offset: Offset(0, 8 * (1 - t)),
              child: Transform.scale(
                alignment: Alignment.bottomRight,
                scale: .98 + .02 * t,
                child: child,
              ),
            ),
          );
        },
      );
    }
    // 等待提示退场时，将原地的一行高度交给正文，剩余部分再渐进展开。
    final incoming = SizeTransition(
      alignment: Alignment.topCenter,
      sizeFactor: animation
          .drive(CurveTween(curve: _replyGrowth))
          .drive(Tween<double>(begin: replacesWait ? 0 : .024, end: 1)),
      child: AnimatedBuilder(
        animation: animation,
        child: body,
        builder: (context, child) {
          final t = _arrivalEase.transform((animation.value * 1.5).clamp(0, 1));
          return Opacity(
            opacity: replacesWait ? .82 + .18 * t : t,
            child: Transform.translate(
              offset: Offset(0, 3 * (1 - t)),
              child: child,
            ),
          );
        },
      ),
    );
    if (!replacesWait) return incoming;
    final height = MediaQuery.textScalerOf(context).scale(14) * 1.3;
    return ConstrainedBox(
      constraints: BoxConstraints(
        minHeight: 12 + math.max(24.0, height.ceilToDouble()),
      ),
      child: incoming,
    );
  }
}

/// 保留倒序懒加载与手势行为，只替换列表布局时的阅读位置补偿。
class _ConversationList extends ListView {
  _ConversationList({
    required this.heldOffset,
    required this.onMetrics,
    required this.onTouch,
    required super.controller,
    required super.findChildIndexCallback,
    required super.padding,
    required super.itemCount,
    required super.itemBuilder,
  }) : super.builder(
         reverse: true,
         shrinkWrap: true,
         keyboardDismissBehavior: ScrollViewKeyboardDismissBehavior.onDrag,
       );

  final double? Function() heldOffset;
  final VoidCallback onMetrics;
  final void Function(int pointer, bool down) onTouch;

  // 布局修正不会触发控制器监听。内容变短或视口变大后也要同步回到底部的状态。
  @override
  Widget build(BuildContext context) => Listener(
    onPointerDown: (event) => onTouch(event.pointer, true),
    onPointerUp: (event) => onTouch(event.pointer, false),
    onPointerCancel: (event) => onTouch(event.pointer, false),
    child: NotificationListener<ScrollMetricsNotification>(
      onNotification: (event) {
        if (event.depth == 0) onMetrics();
        return false;
      },
      child: super.build(context),
    ),
  );

  @override
  Widget buildChildLayout(BuildContext context) => _HistorySliver(
    delegate: childrenDelegate,
    heldOffset: heldOffset,
    inset: padding?.vertical ?? 0,
  );
}

class _HistorySliver extends SliverList {
  const _HistorySliver({
    required super.delegate,
    required this.heldOffset,
    required this.inset,
  });
  final double? Function() heldOffset;
  final double inset;

  @override
  _HistoryLayout createRenderObject(BuildContext context) => _HistoryLayout(
    childManager: context as SliverMultiBoxAdaptorElement,
    heldOffset: heldOffset,
    inset: inset,
  );

  @override
  void updateRenderObject(BuildContext context, _HistoryLayout renderObject) {
    renderObject
      ..heldOffset = heldOffset
      ..inset = inset;
  }
}

class _HistoryLayout extends RenderSliverList {
  _HistoryLayout({
    required super.childManager,
    required this.heldOffset,
    required this.inset,
  });
  double? Function() heldOffset;
  double inset;
  double _occupied = 0;
  final _edges = <RenderBox, double>{};
  int _count = 0;
  Size? _viewport;

  @override
  void collectGarbage(int leadingGarbage, int trailingGarbage) {
    // 一帧收起很高的卡片时，先让当前行参与位置修正，再按修正后的视口回收。
    // 否则第一遍布局会提前卸载卡片，高度动画停在半途。
    final row = firstChild;
    if (row != null &&
        leadingGarbage > 0 &&
        childCount - leadingGarbage - trailingGarbage > 1 &&
        heldOffset() != null) {
      final old = _edges[row];
      final start = childScrollOffset(row);
      if (old != null && start != null && start + row.size.height < old - .01) {
        leadingGarbage = 0;
      }
    }
    super.collectGarbage(leadingGarbage, trailingGarbage);
  }

  @override
  void performLayout() {
    super.performLayout();
    if (geometry?.scrollOffsetCorrection != null) return;

    // 懒列表按可见行的平均高度估算总长度。用总长度之差补偿会把一行的增量
    // 放大到整段历史，改为对照同一条消息的实测上沿，只记录当前渲染的行。
    final viewport = Size(
      constraints.crossAxisExtent,
      constraints.viewportMainAxisExtent,
    );
    final offset = _viewport == viewport ? heldOffset() : null;
    _viewport = viewport;
    // 短会话贴顶。列表本身能长高的部分无需再滚动，只有超过视口的增量需要补偿。
    final occupied = math.min(
      viewport.height,
      geometry!.maxPaintExtent + inset,
    );
    final growth = occupied - _occupied;
    _occupied = occupied;
    final count = childManager.childCount;
    double shift = 0;
    if (offset != null) {
      for (var row = lastChild; row != null; row = childBefore(row)) {
        final old = _edges[row];
        if (old == null) continue;
        // 首批回答可能大到把原本可见的行全部挤出缓存。此时第 0 行是唯一
        // 留下的占位，比较它原来的上沿和新插入内容的上沿。
        final edge =
            indexOf(row) == 0 &&
                count > _count &&
                indexOf(lastChild!) == count - _count
            ? lastChild!
            : row;
        shift = math.max(
          -offset,
          childScrollOffset(edge)! + edge.size.height - old - growth,
        );
        break;
      }
    }
    _count = count;
    _edges.clear();
    for (var row = firstChild; row != null; row = childAfter(row)) {
      if (indexOf(row) == count - 1) continue;
      _edges[row] = childScrollOffset(row)! + row.size.height;
    }

    // 同一次布局内修正，不在绘制后 jumpTo，也不打断用户的拖动。
    if (shift.isFinite && shift.abs() > .01) {
      geometry = SliverGeometry(scrollOffsetCorrection: shift);
    }
  }
}

class _ReplyActivity extends StatelessWidget {
  const _ReplyActivity({required this.sending, required this.thinking});
  final bool sending;
  final bool thinking;
  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Row(
        children: [
          _ActionMark(
            icon: sending
                ? Icons.send_outlined
                : thinking
                ? Icons.hub_outlined
                : Icons.more_horiz_rounded,
            running: true,
          ),
          const SizedBox(width: 8),
          Text(
            sending
                ? '正在发送'
                : thinking
                ? '正在思考'
                : '等待回复',
            style: theme.textTheme.bodyMedium?.copyWith(
              height: 1.3,
              color: theme.colorScheme.onSurfaceVariant,
            ),
          ),
        ],
      ),
    );
  }
}

class _ActionMark extends StatelessWidget {
  const _ActionMark({
    required this.icon,
    this.running = false,
    this.failed = false,
  });
  final IconData icon;
  final bool running;
  final bool failed;
  @override
  Widget build(BuildContext context) {
    final colors = Theme.of(context).colorScheme;
    final tint = failed
        ? colors.error
        : running
        ? colors.primary
        : colors.onSurfaceVariant;
    return SizedBox.square(
      dimension: 24,
      child: Icon(icon, size: 19, color: tint),
    );
  }
}

/// 同组工具共用一行，优先展示仍在执行的动作。只显示已知程序名和安全参数。
class _LiveSteps extends StatelessWidget {
  const _LiveSteps({
    required this.steps,
    required this.summary,
    required this.failed,
  });
  final List<Wire> steps;
  final String summary;
  final bool failed;

  (IconData, String) _summary(Wire step) {
    if (_codexCommand(step))
      return (Icons.terminal_rounded, 'Codex 命令 · ${_codexLabel(step)}');
    final name = (step['name'] as String? ?? '').toLowerCase();
    if (name.contains('bash') || name == 'exec' || name.contains('shell')) {
      final command = (step['command'] as String? ?? '').trim();
      final program = RegExp(r'^[\w.-]+').firstMatch(command)?.group(0);
      if ([
        'pwd',
        'uname -m',
        'node -v',
        'git status',
        'git diff',
        'ls',
        'ls -la',
      ].contains(command)) {
        return (Icons.terminal_rounded, '运行 · $command');
      }
      final shown = [
        'git',
        'ls',
        'rg',
        'npm',
        'node',
        'dart',
        'flutter',
        'python3',
        'bash',
        'sh',
        'go',
        'cargo',
        'gradle',
        'java',
        'cat',
        'find',
        'grep',
      ].contains(program);
      return (Icons.terminal_rounded, shown ? '运行 · $program' : '运行命令');
    }
    if (name.contains('ask_user')) return (Icons.help_outline, '提问');
    if (name.contains('read')) return (Icons.article_outlined, '读取文件');
    if (name.contains('write') ||
        name.contains('edit') ||
        name.contains('patch'))
      return (Icons.edit_note_rounded, '修改文件');
    if (name.contains('search') || name.contains('grep'))
      return (Icons.manage_search_rounded, '搜索');
    if (name.contains('agent')) return (Icons.groups_2_outlined, '与助手协作');
    if (name.contains('browser') || name.contains('web_fetch'))
      return (Icons.language_rounded, '访问网页');
    if (name.contains('phone')) return (Icons.phone_android_outlined, '手机工具');
    return (Icons.extension_outlined, name.isEmpty ? '调用工具' : name);
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    final colors = theme.colorScheme;
    final step = steps.lastWhere(
      (item) => item['status'] == 'RUNNING',
      orElse: () => steps.last,
    );
    final (icon, label) = _summary(step);
    final running = step['status'] == 'RUNNING';
    final (mark, status) = switch (step['status']) {
      'FAILED' || 'NONZERO' => (Icons.error_outline, '失败'),
      'DENIED' => (Icons.block_rounded, '未授权'),
      'CANCELLED' => (Icons.stop_circle_outlined, '已中断'),
      'SUCCESS' || 'DONE' => (Icons.done_rounded, '完成'),
      'RUNNING' => (Icons.schedule_rounded, '执行中'),
      _ => (Icons.pending_outlined, '等待结果'),
    };
    return Row(
      children: [
        _ActionMark(icon: icon, running: running, failed: !running && failed),
        const SizedBox(width: 8),
        Expanded(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                label,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: theme.textTheme.bodyMedium?.copyWith(
                  height: 1.3,
                  color: colors.onSurfaceVariant,
                ),
              ),
              if (steps.length > 1 || failed && !_codexCommand(step))
                Text(
                  summary,
                  style: theme.textTheme.bodySmall?.copyWith(
                    height: 1.35,
                    color: failed ? colors.error : colors.onSurfaceVariant,
                  ),
                ),
            ],
          ),
        ),
        const SizedBox(width: 8),
        SizedBox.square(
          dimension: 18,
          child: running && !MediaQuery.disableAnimationsOf(context)
              ? const RepaintBoundary(
                  child: Padding(
                    padding: EdgeInsets.all(2),
                    child: CircularProgressIndicator(
                      strokeWidth: 1.5,
                      semanticsLabel: '执行中',
                    ),
                  ),
                )
              : Icon(
                  mark,
                  semanticLabel: status,
                  size: 16,
                  color:
                      step['status'] == 'FAILED' || step['status'] == 'NONZERO'
                      ? colors.error
                      : colors.onSurfaceVariant,
                ),
        ),
      ],
    );
  }
}
