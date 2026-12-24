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
  const methods = MethodChannel('tanuki/tools');
  const events = MethodChannel('tanuki/tools/events');
  const row = {
    'title': 'shell',
    'id': 'a',
    'state': 'running',
    'cols': 80,
    'rows': 24,
    'cwd': '/work',
  };
  final logs = {...row, 'id': 'b', 'title': 'logs'};
  final calls = <MethodCall>[];
  final sizes = calls.where((call) => call.method == 'resize');
  final writes = calls
      .where((call) => call.method == 'write')
      .map((e) => e.arguments['data']);
  String ticket = '';
  Future<void> emit(
    String type, {
    bool writable = true,
    String data = '',
    String? old,
    bool other = false,
  }) => messenger.handlePlatformMessage(
    events.name,
    const StandardMethodCodec().encodeSuccessEnvelope({
      'type': type,
      'attachment': old ?? ticket,
      'writable': writable,
      'info': other ? logs : row,
      'screen': other ? 'second' : 'ready',
      'data': data,
    }),
    (_) {},
  );
  Future<Terminal> start(WidgetTester tester, {bool writable = true}) async {
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 's', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('shell'));
    await tester.pump();
    await emit('snapshot', writable: writable);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 150));
    calls.clear();
    return tester.widget<TerminalView>(find.byType(TerminalView)).terminal;
  }

  setUp(() {
    calls.clear();
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'attach') ticket = call.arguments['attachment'];
      return call.method == 'terminals' ? [row, logs] : null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(methods, null);
    messenger.setMockMethodCallHandler(events, null);
    messenger.setMockMethodCallHandler(SystemChannels.platform, null);
  });
  testWidgets('同名终端分开编号，关闭后仅按确认返回本页连接过的窗口', (tester) async {
    final twin = {...row, 'id': 'c'};
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'attach') ticket = call.arguments['attachment'];
      return call.method == 'terminals' ? [row, logs, twin] : null;
    });
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 's', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.text('shell 1'), findsOneWidget);
    expect(find.text('shell 2'), findsOneWidget);
    expect(calls.map((call) => call.method), ['terminals']);
    await tester.tap(find.text('shell 1'));
    await tester.pump();
    await emit('snapshot');
    await tester.pumpAndSettle();
    await tester.tap(find.text('logs'));
    await tester.pump();
    await emit('snapshot', other: true);
    await tester.pumpAndSettle();
    final old = ticket;
    calls.clear();
    Future<void> confirm() async {
      await tester.tap(find.byTooltip('终端选项'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('结束终端'));
      await tester.pumpAndSettle();
      expect(find.textContaining('shell 1'), findsWidgets);
    }

    await confirm();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await confirm();
    await tester.tap(find.text('结束并返回'));
    await tester.pump(const Duration(milliseconds: 400));
    await tester.pump();
    expect(calls.map((call) => call.method), ['close', 'attach']);
    expect(calls.first.arguments['id'], 'b');
    expect(calls.last.arguments['id'], 'a');
    expect(ticket, isNot(old));
    await emit('snapshot');
    await emit('output', old: old, data: 'stale');
    await tester.pumpAndSettle();
    final term = tester
        .widget<TerminalView>(find.byType(TerminalView))
        .terminal;
    expect(term.buffer.getText(), isNot(contains('stale')));
    await tester.tap(find.byTooltip('终端选项'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('结束终端'));
    await tester.pumpAndSettle();
    expect(find.text('结束并返回'), findsNothing);
    await tester.tap(find.text('结束'));
    await tester.pumpAndSettle();
    expect(calls.last.method, 'close');
    expect(find.text('shell'), findsOneWidget);
    expect(find.byType(TerminalView), findsNothing);
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('重选当前终端不重连，长按另一标签重命名不会改变控制权', (tester) async {
    final active = await start(tester);
    await tester.tap(find.text('shell'));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await tester.longPress(find.text('logs'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), 'build');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(calls.single.method, 'rename');
    expect(calls.single.arguments['id'], 'b');
    expect(find.text('build'), findsOneWidget);
    expect(
      tester.widget<TerminalView>(find.byType(TerminalView)).terminal,
      same(active),
    );
  });
  testWidgets('控制权恢复时等待键盘动画结束，不发送旧行列', (tester) async {
    final active = await start(tester, writable: false);
    tester.view.viewInsets = const FakeViewPadding(bottom: 100);
    await tester.pump();
    await emit('state');
    await tester.pump();
    expect(sizes, isEmpty);
    tester.view.viewInsets = const FakeViewPadding(bottom: 170);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 150));
    expect(sizes.single.arguments['rows'], active.viewHeight);
  });
  testWidgets('单帧多段输出合并一次，查询回包不消费 Ctrl 或冒充输入', (tester) async {
    final active = await start(tester);
    var notifications = 0;
    active.addListener(() {
      notifications++;
    });
    await tester.tap(find.text('Ctrl'));
    await tester.pump();
    for (var i = 0; i < 40; i++) {
      await emit('output', data: 'line$i\r\n');
    }
    await emit('output', data: '\x1b[6n');
    await tester.pump();
    expect(notifications, 1);
    expect(active.buffer.getText(), contains('line39'));
    expect(calls.single.arguments['typed'], false);
    active.textInput('z');
    active.textInput('a');
    await tester.tap(find.text('Alt'));
    await tester.pump();
    active.keyInput(TerminalKey.keyB);
    await tester.pump();
    expect(writes.skip(1), ['\x1a', 'a', '\x1bb']);
  });
  testWidgets('标签切换丢弃过期输入和旧画面，断线回包不能恢复写权限', (tester) async {
    final active = await start(tester);
    final old = ticket;
    await tester.tap(find.text('Ctrl'));
    await tester.pump();
    await tester.tap(find.text('logs'));
    await tester.pump();
    active.textInput('discard');
    await emit('snapshot', other: true);
    await emit('output', data: 'stale', old: old);
    await tester.pump();
    final next = tester
        .widget<TerminalView>(find.byType(TerminalView))
        .terminal;
    expect(next.buffer.getText(), isNot(contains('stale')));
    next.textInput('a');
    await emit('disconnected', other: true);
    await emit('state', other: true);
    await tester.pump();
    next.textInput('b');
    await tester.pump();
    expect(writes, ['a']);
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('硬件键盘粘贴多行也必须确认，撤销控制后不发送待确认内容', (tester) async {
    await start(tester);
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.getData') return {'text': 'one\ntwo'};
      return null;
    });
    final view = tester.widget<TerminalView>(find.byType(TerminalView));
    view.focusNode!.requestFocus();
    await tester.pump();
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.keyV);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pumpAndSettle();
    expect(find.text('粘贴多行或控制字符？'), findsOneWidget);
    expect(writes, isEmpty);
    await emit('state', writable: false);
    await emit('state');
    await tester.pump();
    await tester.tap(find.text('粘贴'));
    await tester.pumpAndSettle();
    expect(writes, isEmpty);
  });
  testWidgets('回看日志时不被新数据拽回，回到底部不发送键盘命令', (tester) async {
    await start(tester);
    await emit('output', data: 'line\r\n' * 120);
    await tester.pumpAndSettle();
    final scroll = tester
        .widget<TerminalView>(find.byType(TerminalView))
        .scrollController!;
    scroll.jumpTo(0);
    await tester.pump();
    await emit('output', data: 'more\r\n');
    await tester.pump();
    expect(scroll.offset, 0);
    await tester.tap(find.byTooltip('回到底部'));
    await tester.pumpAndSettle();
    expect(scroll.offset, scroll.position.maxScrollExtent);
    expect(writes, isEmpty);
  });

  testWidgets('键盘改变可见区时保留正在回看的历史位置', (tester) async {
    await start(tester);
    final view = tester.widget<TerminalView>(find.byType(TerminalView));
    view.focusNode!.requestFocus();
    await emit('output', data: 'line\r\n' * 120);
    await tester.pumpAndSettle();
    final scroll = view.scrollController!;
    scroll.jumpTo(37);
    await tester.pump();
    for (final inset in [60.0, 120.0, 180.0]) {
      tester.view.viewInsets = FakeViewPadding(bottom: inset);
      await tester.pump(const Duration(milliseconds: 16));
      expect(scroll.offset, 37);
    }
    await tester.pump(const Duration(milliseconds: 150));
    expect(scroll.offset, 37);
    view.terminal.textInput('a');
    await tester.pump();
    expect(scroll.offset, scroll.position.maxScrollExtent);
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('窄屏软键盘和标签切换不挤出视口，箭头尊重程序的应用光标模式', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(270, 520);
    await start(tester);
    await tester.tap(find.byTooltip('显示键盘'));
    await tester.pump();
    expect(tester.testTextInput.isVisible, isTrue);
    tester.view.viewInsets = const FakeViewPadding(bottom: 305);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await emit('output', data: '\x1b[?1h');
    await tester.scrollUntilVisible(
      find.text('↑'),
      95,
      scrollable: find
          .descendant(
            of: find.byType(ListView),
            matching: find.byType(Scrollable),
          )
          .last,
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('↑'));
    await tester.pump();
    expect(writes.single, '\x1bOA');
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('再次点 Ctrl 取消，固定 Ctrl C 不受上一次 Alt 影响', (tester) async {
    final active = await start(tester);
    for (final key in ['Ctrl', 'Ctrl']) {
      await tester.tap(find.text(key));
      await tester.pump();
    }
    active.textInput('z');
    await tester.tap(find.text('Alt'));
    await tester.pump();
    await tester.tap(find.text('Ctrl C'));
    await tester.pump();
    active.textInput('a');
    await tester.pump();
    expect(writes, ['z', '\x03', 'a']);
  });

  testWidgets('输入法多行文本必须确认，粘贴使用应用开启的括号模式', (tester) async {
    final active = await start(tester);
    await emit('output', data: '\x1b[?2004h');
    active.textInput('one\ntwo');
    await tester.pumpAndSettle();
    expect(find.text('粘贴多行或控制字符？'), findsOneWidget);
    expect(writes, isEmpty);
    await tester.tap(find.text('粘贴'));
    await tester.pumpAndSettle();
    expect(writes.single, '\x1b[200~one\ntwo\x1b[201~');
  });

  testWidgets('页面复用给别的会话后销毁旧连接，新会话仍须手选标签', (tester) async {
    final active = await start(tester);
    final old = ticket;
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 'second', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    active.textInput('stale');
    await emit('snapshot', old: old);
    await tester.pump();
    expect(find.byType(TerminalView), findsNothing);
    expect(
      calls.where((e) => e.method == 'terminals').single.arguments['session'],
      'second',
    );
    expect(
      calls.where((e) => e.method == 'dispose').single.arguments['session'],
      's',
    );
    expect(calls.where((e) => e.method == 'attach'), isEmpty);
    expect(writes, isEmpty);
  });

  testWidgets('失去控制时保留最后的输出，不向已收回权限的会话回复光标查询', (tester) async {
    final active = await start(tester);
    await emit('output', data: 'final\x1b[6n');
    await emit('state', writable: false);
    await tester.pump();
    expect(active.buffer.getText(), contains('final'));
    expect(writes, isEmpty);
    await emit('state');
    await tester.pump();
    active.textInput('fresh');
    await tester.pump();
    expect(writes.single, 'fresh');
  });
}
