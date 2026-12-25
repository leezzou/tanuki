import 'dart:async';

// 使用 Flutter 的文本输入通道发送合成编辑事件，不借用系统剪贴板或真实终端。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/tools/tools.dart';
import 'package:xterm/xterm.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const api = MethodChannel('tanuki/tools');
  const events = MethodChannel('tanuki/tools/events');
  const row = {
    'title': 'shell',
    'id': 'a',
    'state': 'running',
    'cols': 80,
    'rows': 24,
    'cwd': '/workspaces',
  };
  final view = find.byType(TerminalView);
  final calls = <MethodCall>[];
  final writes = calls
      .where((c) => c.method == 'write')
      .map((c) => c.arguments['data']);
  late Map route;
  Completer<void>? delayResize;

  Future<void> emit(
    String type, {
    bool writable = true,
    String data = '',
    int? seq,
  }) => messenger.handlePlatformMessage(
    events.name,
    const StandardMethodCodec().encodeSuccessEnvelope({
      'type': type,
      'attachment': route['attachment'],
      if (route.containsKey('sshScope')) 'sshScope': route['sshScope'],
      if (route.containsKey('sshScope')) 'page': route['page'],
      'info': {
        ...row,
        'id': route['id'],
        if (route['id'] == 'b') ...{
          'cols': calls
              .singleWhere((e) => e.method == 'create')
              .arguments['cols'],
          'rows': calls
              .singleWhere((e) => e.method == 'create')
              .arguments['rows'],
        },
      },
      'screen': 'ready\r\n',
      'writable': writable,
      'data': data,
      if (seq != null) 'displaySequence': seq,
    }),
    (_) {},
  );

  Future<TerminalView> open(WidgetTester tester, {bool ssh = false}) async {
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(
          sessionId: ssh ? 'ssh' : 'p',
          local: !ssh,
          sshScope: ssh ? 'test-ssh' : null,
          onSession: (_) {},
        ),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('shell'));
    await tester.pump();
    await emit('snapshot');
    await tester.pumpAndSettle();
    await tester.pump(const Duration(milliseconds: 160));
    await tester.tap(find.byTooltip('显示键盘'));
    await tester.pump();
    expect(tester.testTextInput.isVisible, isTrue);
    calls.clear();
    return tester.widget<TerminalView>(view);
  }

  void edit(TestTextInput input, String text, {bool composing = false}) {
    final prefix = input.editingState!['text'] as String;
    input.updateEditingValue(
      TextEditingValue(
        text: prefix + text,
        selection: TextSelection.collapsed(offset: prefix.length + text.length),
        composing: composing
            ? TextRange(start: prefix.length, end: prefix.length + text.length)
            : TextRange.empty,
      ),
    );
  }

  setUp(() {
    calls.clear();
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(api, (call) async {
      calls.add(call);
      if (call.method == 'resize' && delayResize != null) {
        final waiting = delayResize!;
        delayResize = null;
        await waiting.future;
      }
      if (call.method == 'attach') route = call.arguments as Map;
      if (call.method == 'create') return {...row, 'id': 'b', 'title': 'log'};
      return call.method == 'terminals' ? [row] : null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(api, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  for (final ssh in [false, true]) {
    final place = ssh ? 'SSH' : '本机';
    testWidgets('$place 空闲续批尊重组词，未确认文字不写入，下一批留到绘制帧', (tester) async {
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await open(tester, ssh: ssh);
      final input = tester.testTextInput;
      edit(input, 'zhong', composing: true);
      await tester.pumpAndSettle();
      final received = calls.where((c) => c.method == 'displayConsumed');
      final chunk = 'z' * 16384;
      int? before;
      await emit('output', data: chunk);
      await emit('output', data: chunk, seq: 1);
      Timer(Duration.zero, () async {
        if (received.length != 1) return;
        await emit('output', data: chunk);
        await emit('output', data: chunk, seq: 2);
        Timer(Duration.zero, () => before = received.length);
      });
      await tester.pump(const Duration(milliseconds: 16));
      expect(before, 1);
      expect(received.map((e) => e.arguments['displaySequence']), [1, 2]);
      expect(writes, isEmpty);
      expect(find.text('zhong'), findsOneWidget);
      edit(input, '中');
      await tester.pump();
      expect(writes.toList(), ['中']);
      await tester.pumpWidget(const SizedBox());
    });

    testWidgets('$place 输入法退格和换行走真实编辑通道，输入顺序匹配控制权', (tester) async {
      await open(tester, ssh: ssh);
      final input = tester.testTextInput;
      edit(input, '文🌱');
      await tester.pump();
      final prefix = input.editingState!['text'] as String;
      input.enterText(prefix.isEmpty ? '' : prefix.substring(1));
      await tester.pump();
      await input.receiveAction(TextInputAction.newline);
      await tester.pump();
      await input.receiveAction(TextInputAction.done);
      await tester.pump();
      expect(writes.toList(), ['文🌱', '\x7f', '\r', '\r']);
      expect(
        calls
            .where((c) => c.method == 'write')
            .every(
              (c) =>
                  c.arguments['attachment'] == route['attachment'] &&
                  c.arguments['sshScope'] == route['sshScope'] &&
                  c.arguments['typed'] == true,
            ),
        isTrue,
      );
      expect(input.setClientArgs!['inputType']['name'], 'TextInputType.text');
      expect(input.setClientArgs!['enableIMEPersonalizedLearning'], false);
      expect(input.setClientArgs!['autocorrect'], false);
      await tester.pumpWidget(const SizedBox());
    });

    testWidgets('$place 拼音组词中点快捷键不能抢先写命令，候选只提交一次', (tester) async {
      await open(tester, ssh: ssh);
      final input = tester.testTextInput;
      edit(input, 'zh', composing: true);
      await tester.pump();
      edit(input, 'zhong', composing: true);
      await tester.pump();
      expect(find.text('zhong'), findsOneWidget);
      await tester.tap(find.text('Tab'));
      await tester.pump();
      await input.receiveAction(TextInputAction.done);
      await tester.pump();
      expect(writes, isEmpty);
      edit(input, '中');
      await tester.pump();
      expect(find.text('zhong'), findsNothing);
      await tester.tap(find.text('Tab'));
      await tester.pump();
      expect(writes.toList(), ['中', '\t']);
      await tester.pumpWidget(const SizedBox());
    });

    testWidgets('$place 快速输出且手指尚未抬起仍保持当前历史行和拖动', (tester) async {
      final terminal = await open(tester, ssh: ssh);
      final scroll = terminal.scrollController!;
      final lines = terminal.terminal.buffer.lines;
      for (int n = 0; n < 30; ++n) {
        await emit(
          'output',
          data: List.generate(100, (i) => 'log-$n-$i\r\n').join(),
        );
        await tester.pump(const Duration(milliseconds: 16));
      }
      expect(lines.length, 3000);
      final height = tester
          .state<TerminalViewState>(view)
          .renderTerminal
          .lineHeight;
      scroll.jumpTo(1400 * height + 3);
      await tester.pump();
      final drag = await tester.startGesture(tester.getCenter(view));
      await drag.moveBy(const Offset(0, 40));
      await tester.pump(const Duration(milliseconds: 16));
      await drag.moveBy(const Offset(0, 10));
      await tester.pump(const Duration(milliseconds: 16));
      expect(scroll.position.isScrollingNotifier.value, isTrue);
      final anchor = lines[scroll.offset ~/ height];
      final inset = scroll.offset - anchor.index * height;
      for (int n = 1; n <= 4; ++n) {
        await emit('output', data: 'next\r\n' * 75, seq: n);
        await tester.pump(const Duration(milliseconds: 16));
      }
      final drift = (scroll.offset - anchor.index * height - inset).abs();
      debugPrint('DOUYA_DRAG $place driftPixels=$drift height=$height');
      expect(anchor.attached, isTrue);
      expect(drift, lessThan(.01));
      expect(scroll.position.isScrollingNotifier.value, isTrue);
      final before = scroll.offset;
      await drag.moveBy(const Offset(0, 14));
      await tester.pump();
      expect(scroll.offset, lessThan(before));
      expect(calls.where((c) => c.method == 'displayConsumed').length, 4);
      await drag.up();
      await tester.pumpWidget(const SizedBox());
    });
  }

  testWidgets('键盘连续调整 24 帧不清空字号缓存、不重建输入连接', (tester) async {
    final original = await open(tester);
    final input = tester.testTextInput;
    input.log.clear();
    final styles = Set<TerminalStyle>.identity()..add(original.textStyle);
    final clock = Stopwatch()..start();
    for (int i = 0; i < 24; i++) {
      tester.view.viewInsets = FakeViewPadding(
        bottom: (i < 12 ? i + 1 : 23 - i) * 10,
      );
      await emit('output', data: 'text\r\n' * 30);
      await tester.pump(const Duration(milliseconds: 16));
      final current = tester.widget<TerminalView>(view);
      styles.add(current.textStyle);
      expect(current.terminal, same(original.terminal));
    }
    clock.stop();
    final styleCount = styles.length;
    final micros = clock.elapsedMicroseconds;
    debugPrint('DOUYA_INSETS frames=24 styles=$styleCount micros=$micros');
    expect(styleCount, 1);
    expect(input.log.where((e) => e.method == 'TextInput.setClient'), isEmpty);
    expect(
      calls.where((c) => c.method == 'attach' || c.method == 'resize'),
      isEmpty,
    );
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('分屏重排行宽后仍看到同一条长日志，调整字号仍跟踪阅读位置', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(840, 550);
    final page = await open(tester);
    final screen = page.terminal;
    final lines = screen.buffer.lines;
    final scroll = page.scrollController!;
    final original = tester.state<TerminalViewState>(view);
    final width = screen.viewWidth;
    for (int n = 0; n < 3; n++) {
      await emit(
        'output',
        data: List.generate(
          50,
          (i) => 'line-$n-$i'.padRight(width - 2, '-') + '\r\n',
        ).join(),
      );
      await tester.pump();
    }
    final height = original.renderTerminal.lineHeight;
    scroll.jumpTo(50 * height + 3);
    await tester.pump();
    final anchor = lines[50].createAnchor(0);
    addTearDown(anchor.dispose);
    calls.clear();
    tester.view.physicalSize = const Size(510, 550);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 160));
    expect(anchor.attached, isTrue);
    expect(anchor.y, greaterThan(50));
    final diff = (scroll.offset - anchor.y * height - 3).abs();
    debugPrint('DOUYA_REFLOW driftPixels=$diff');
    expect(diff, lessThan(.01));
    expect(calls.where((c) => c.method == 'resize').length, 1);
    await tester.tap(find.byTooltip('终端选项'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('放大字号'));
    await tester.pumpAndSettle();
    await tester.pump(const Duration(milliseconds: 160));
    final after = original.renderTerminal.lineHeight;
    expect(anchor.attached, isTrue);
    expect(scroll.offset / after, closeTo(anchor.y + 3 / height, .01));
    expect(tester.state<TerminalViewState>(view), same(original));
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('输入法粘贴不能借换行绕过确认，权限回收后丢弃旧候选', (tester) async {
    await open(tester);
    final input = tester.testTextInput;
    final client =
        (input.log.lastWhere((e) => e.method == 'TextInput.setClient').arguments
                as List)
            .first;
    edit(input, 'test\r\ntest');
    await tester.pumpAndSettle();
    expect(find.text('粘贴多行或控制字符？'), findsOneWidget);
    expect(writes, isEmpty);
    await emit('state', writable: false);
    await tester.pump();
    await tester.tap(find.text('粘贴'));
    await tester.pumpAndSettle();
    expect(writes, isEmpty);
    expect(input.hasAnyClients, isFalse);
    await emit('state');
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('显示键盘'));
    await tester.pump();
    expect(input.hasAnyClients, isTrue);
    await messenger.handlePlatformMessage(
      SystemChannels.textInput.name,
      SystemChannels.textInput.codec.encodeMethodCall(
        MethodCall('TextInputClient.updateEditingState', [
          client,
          const TextEditingValue(text: '旧会话').toJSON(),
        ]),
      ),
      (_) {},
    );
    await tester.pump();
    expect(writes, isEmpty);
    edit(input, 'a', composing: true);
    await tester.pump();
    input.enterText('');
    await tester.pump();
    expect(writes, isEmpty);
    edit(input, ' 已确认 ');
    await tester.pump();
    expect(writes.single, ' 已确认 ');
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('浮动输入法组词期间键盘高度归零又恢复不丢字不闪退，不发送部分输入', (tester) async {
    final page = await open(tester, ssh: true);
    final input = tester.testTextInput;
    input.log.clear();
    edit(input, 'dou', composing: true);
    for (final value in [80.0, 160.0, 0.0, 90.0, 150.0]) {
      tester.view.viewInsets = FakeViewPadding(bottom: value);
      await emit('output', data: 'trace\r\n' * 20);
      await tester.pump(const Duration(milliseconds: 16));
      expect(writes, isEmpty);
      expect(page.focusNode!.hasFocus, isTrue);
    }
    expect(
      input.log.where(
        (e) =>
            e.method == 'TextInput.setClient' || e.method == 'TextInput.show',
      ),
      isEmpty,
    );
    edit(input, '豆芽');
    await tester.pump();
    expect(writes.single, '豆芽');
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('已知窗口尺寸的新标签以当前终端尺寸启动，不能先画默认 80×24', (tester) async {
    final original = await open(tester);
    final cols = original.terminal.viewWidth;
    final rows = original.terminal.viewHeight;
    expect((cols, rows), isNot((80, 24)));
    await tester.tap(find.byTooltip('新建终端'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('新建'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 220));
    final args = calls.singleWhere((e) => e.method == 'create').arguments;
    expect((args['cols'], args['rows']), (cols, rows));
    expect(calls.where((e) => e.method == 'attach').length, 1);
    await emit('snapshot');
    await tester.pumpAndSettle();
    await tester.pump(const Duration(milliseconds: 160));
    expect(calls.where((e) => e.method == 'resize'), isEmpty);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('SSH 大输出中穿插即时组词、用户输入和查询，严格按原连接回执', (tester) async {
    final page = await open(tester, ssh: true);
    final input = tester.testTextInput;
    final expected = <String>[];
    var total = 0;
    for (int i = 0; i < 64; i++) {
      final packet =
          'trace\r\n' * 2300 + 'END-$i'.padRight(278, '_') + '\x1b[6n\r\n';
      total += packet.length;
      await emit('output', data: packet, seq: i.isOdd ? i ~/ 2 + 1 : null);
      if (i % 8 == 7) {
        edit(input, 'ci', composing: true);
        final text = '词-$i';
        expected.add(text);
        edit(input, text);
      }
      if (i.isOdd) await tester.pump(const Duration(milliseconds: 16));
    }
    expect(total, 1 << 20);
    expect(page.terminal.buffer.getText(), contains('END-63'));
    final received = calls.where((c) => c.method == 'displayConsumed');
    final typed = calls.where(
      (c) => c.method == 'write' && c.arguments['typed'] == true,
    );
    final replies = calls.where(
      (c) => c.method == 'write' && c.arguments['typed'] == false,
    );
    expect(
      received.map((e) => e.arguments['displaySequence']),
      List.generate(32, (i) => i + 1),
    );
    expect(typed.map((e) => e.arguments['data']), expected);
    expect(replies.length, 64);
    expect(
      calls.every(
        (e) =>
            e.arguments['sshScope'] == 'test-ssh' &&
            e.arguments['attachment'] == route['attachment'],
      ),
      isTrue,
    );
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('隐藏键盘后打开菜单再退出不会自动弹出或重连，可手动再次唤起', (tester) async {
    await open(tester);
    final keyboard = tester.testTextInput;
    tester.view.viewInsets = const FakeViewPadding(bottom: 160);
    await tester.pump();
    keyboard.hide();
    tester.view.resetViewInsets();
    await tester.pump();
    keyboard.log.clear();
    await tester.tap(find.byTooltip('终端选项'));
    await tester.pumpAndSettle();
    await tester.tapAt(const Offset(15, 15));
    await tester.pumpAndSettle();
    expect(
      keyboard.log.where((item) => item.method == 'TextInput.show'),
      isEmpty,
    );
    expect(calls.where((item) => item.method == 'attach'), isEmpty);
    await tester.tap(find.byTooltip('显示键盘'));
    await tester.pump();
    expect(keyboard.isVisible, isTrue);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('手指拖动和长按不会唤醒键盘，点击终端才重新打开', (tester) async {
    final term = await open(tester);
    final input = tester.testTextInput;
    await emit('output', data: 'scroll\r\n' * 150);
    term.focusNode!.unfocus();
    await tester.pumpAndSettle();
    input.log.clear();
    expect(input.isVisible, isFalse);
    await tester.drag(view, const Offset(0, 64));
    await tester.pumpAndSettle();
    expect(input.isVisible, isFalse);
    await tester.longPress(view);
    await tester.pumpAndSettle();
    expect(input.isVisible, isFalse);
    term.controller!.clearSelection();
    await tester.tap(view);
    await tester.pump();
    expect(input.isVisible, isTrue);
    expect(
      input.log.where((item) => item.method == 'TextInput.setClient'),
      hasLength(1),
    );
    // 等待 xterm 用于区分普通点按和双击选词的单次计时结束。
    await tester.pump(const Duration(milliseconds: 320));
    expect(
      input.log.where((item) => item.method == 'TextInput.setClient'),
      hasLength(1),
    );
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('SSH 旋转后旧网格未确认时，新标签使用默认值重新测量，不接收旧窗口的迟到尺寸', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(810, 580);
    final old = await open(tester, ssh: true);
    final waiting = Completer<void>();
    delayResize = waiting;
    addTearDown(() {
      delayResize = null;
      if (!waiting.isCompleted) waiting.complete();
    });
    final oldTicket = route['attachment'];
    tester.view.physicalSize = const Size(604, 495);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 170));
    expect(delayResize, isNull);
    expect((old.terminal.viewWidth, old.terminal.viewHeight), isNot((80, 24)));
    await tester.tap(find.byTooltip('新建终端'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('新建'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 220));
    final args = calls.singleWhere((e) => e.method == 'create').arguments;
    expect((args['cols'], args['rows']), (80, 24));
    expect(route['attachment'], isNot(oldTicket));
    await emit('snapshot');
    await tester.pump();
    waiting.complete();
    await tester.pump(const Duration(milliseconds: 180));
    final fresh = tester.widget<TerminalView>(view).terminal;
    final resized = calls
        .where(
          (c) =>
              c.method == 'resize' &&
              c.arguments['attachment'] == route['attachment'],
        )
        .single;
    expect(
      (resized.arguments['cols'], resized.arguments['rows']),
      (fresh.viewWidth, fresh.viewHeight),
    );
    await tester.pumpWidget(const SizedBox());
  });
}
