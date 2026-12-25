// 终端依赖 SDK 版 Material 的主题与本地化类型。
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
    'cwd': '/workspaces',
  };
  final calls = <MethodCall>[];
  final sizes = calls.where((call) => call.method == 'resize');
  String ticket = '';

  Future<void> emit(String type, {bool writable = true, String data = ''}) =>
      messenger.handlePlatformMessage(
        events.name,
        const StandardMethodCodec().encodeSuccessEnvelope({
          'type': type,
          'attachment': ticket,
          'writable': writable,
          'info': row,
          'screen': 'ready',
          'data': data,
        }),
        (_) {},
      );

  Future<Terminal> attach(
    WidgetTester tester, {
    bool writable = true,
    bool local = false,
  }) async {
    addTearDown(tester.view.resetViewInsets);
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 'p', local: local, onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('shell'));
    await tester.pump();
    await emit('snapshot', writable: writable);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 200));
    return tester.widget<TerminalView>(find.byType(TerminalView)).terminal;
  }

  setUp(() {
    calls.clear();
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      if (call.method == 'attach')
        ticket = call.arguments['attachment'] as String;
      return call.method == 'terminals'
          ? [
              row,
              {...row, 'id': 'b', 'title': 'logs'},
            ]
          : null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(methods, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  for (final layout in [false, true]) {
    testWidgets('环形历史滚满后改列宽仍按原顺序读写并保留选区，布局重排=$layout', (tester) async {
      final terminal = await attach(tester, local: true);
      final controller = tester
          .widget<TerminalView>(find.byType(TerminalView))
          .controller!;
      terminal.resize(10, 6);
      final buffer = terminal.mainBuffer;
      buffer.clear();
      buffer.setCursor(0, 0);
      final data =
          List.generate(3005, (n) => n.toString().padLeft(10, '_')).join() +
          'END';
      terminal.write(data);
      expect(buffer.height, 3000);
      final text = buffer.getText();
      expect(text == data.substring(60), isTrue);
      controller.setSelection(
        buffer.createAnchor(2, 105),
        buffer.createAnchor(9, 105),
      );
      final selected = buffer.getText(controller.selection!);
      expect(selected, isNotEmpty);
      if (layout) {
        terminal.resize(20, 6, 8, 16);
        await tester.pump(const Duration(milliseconds: 120));
      } else {
        terminal.resize(20, 6);
      }
      expect(buffer.height, 1500);
      for (var i = 0; i < buffer.height; i++) {
        if (buffer.lines[i].index != i) fail('物理行 $i 与逻辑行不一致');
      }
      expect(buffer.getText() == text, isTrue);
      expect(buffer.getText(controller.selection!), selected);
      controller.clearSelection();
      terminal.write('!');
      expect(buffer.getText() == '$text!', isTrue);
      terminal.resize(9, 6);
      expect(buffer.height, 3000);
      expect(buffer.getText(), endsWith('END!'));
      for (var i = 0; i < buffer.height; i++) {
        if (buffer.lines[i].index != i) fail('缩窄后物理行 $i 与逻辑行不一致');
      }
      await tester.pumpWidget(const SizedBox());
    });
  }

  testWidgets('环形历史清除滚动区后，切到备用屏再改列宽不破坏主屏', (tester) async {
    final terminal = await attach(tester, local: true);
    terminal.resize(32, 6);
    terminal.write('log\r\n' * 97 + 'done');
    final buffer = terminal.mainBuffer;
    buffer.clearScrollback();
    expect(buffer.height, 6);
    final text = buffer.getText();
    terminal.write('\x1b[?1049h');
    expect(terminal.isUsingAltBuffer, isTrue);
    terminal.resize(40, 6);
    terminal.write('\x1b[?1049l');
    expect(terminal.isUsingAltBuffer, isFalse);
    expect(buffer.getText(), text);
    terminal.write('!');
    expect(buffer.getText(), endsWith('done!'));
    await tester.pumpWidget(const SizedBox());
  });

  for (final (kind, prefix, tail) in [
    ('普通输出', '', 'abcdefghij' * 25),
    ('批量 ASCII', '', 'abcdefghij' * 250),
    ('中文宽字符', '', '终端输出中' * 25),
    ('跨批宽字符', 'abcdefghij' * 249 + 'abcdefgh', '界'),
    ('跨批表情', 'abcdefghij' * 24 + 'abcdefgh', '🚀'),
  ]) {
    testWidgets('首次写满再改宽不会覆盖末行文字：$kind', (tester) async {
      final terminal = await attach(tester, local: true);
      terminal.resize(10, 6);
      final buffer = terminal.mainBuffer;
      buffer.clear();
      buffer.setCursor(0, 0);
      if (prefix.isNotEmpty) terminal.write(prefix);
      terminal.write(tail);
      expect(buffer.cursorX, 9);
      terminal.resize(18, 6);
      terminal.write('!');
      expect(buffer.getText(), '$prefix$tail!');
      await tester.pumpWidget(const SizedBox());
    });
  }

  testWidgets('末列折行判定保留程序保存的光标，布局重排后依旧能恢复', (tester) async {
    final terminal = await attach(tester, local: true);
    terminal.resize(10, 6);
    final buffer = terminal.mainBuffer;
    buffer.clear();
    buffer.setCursor(0, 0);
    terminal.write('\x1b[2;3H\x1b7\x1b[1;1H');
    final text = 'abcdefghij' * 25;
    terminal.write(text);
    terminal.resize(18, 6, 8, 16);
    await tester.pump(const Duration(milliseconds: 120));
    terminal.write('!');
    expect(buffer.getText(), '$text!');
    terminal.write('\x1b8');
    expect((buffer.cursorX, buffer.cursorY), (2, 1));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('末列明确定位或改写倒数第二格不触发待折行', (tester) async {
    final terminal = await attach(tester, local: true);
    final buffer = terminal.mainBuffer;
    for (final edit in ['\x1b[10G', '\x1b[9GX']) {
      terminal.resize(10, 6);
      buffer.clear();
      buffer.setCursor(0, 0);
      terminal.write('abcdefghij' * 25);
      terminal.write(edit);
      expect(buffer.cursorX, 9);
      terminal.resize(18, 6);
      expect(buffer.cursorX, 9);
    }
    await tester.pumpWidget(const SizedBox());
  });

  for (final finalWidth in [11, 20]) {
    testWidgets('追加光标随折行重排，反复变宽变窄和选区均能保留，末宽=$finalWidth', (tester) async {
      final terminal = await attach(tester, local: true);
      terminal.resize(10, 6);
      final buffer = terminal.mainBuffer;
      buffer.clear();
      buffer.setCursor(0, 0);
      final text = 'abcdefghij' * 25 + 'END';
      terminal.write(text);
      final controller = tester
          .widget<TerminalView>(find.byType(TerminalView))
          .controller!;
      controller.setSelection(
        buffer.createAnchor(2, 10),
        buffer.createAnchor(5, 10),
      );
      final selected = buffer.getText(controller.selection!);
      expect(selected, 'cde');
      // 253 个字符恰好排满 11 列，继续输出时应自然折行。改回其他宽度则须跟随末格。
      for (final width in [20, 11, 24, 13, 11, 20, finalWidth]) {
        terminal.resize(width, 6);
        expect(buffer.getText(controller.selection!), selected);
      }
      terminal.write('!');
      expect(buffer.getText(), '$text!');
      expect(buffer.getText(controller.selection!), selected);
      controller.clearSelection();
      await tester.pumpWidget(const SizedBox());
    });
  }

  testWidgets('追加光标不改定位编辑、受限滚动区、插入模式或明确指定的最后一列', (tester) async {
    final terminal = await attach(tester, local: true);
    final buffer = terminal.mainBuffer;
    void seed() {
      terminal.resize(10, 6);
      buffer.clear();
      buffer.setCursor(0, 0);
      terminal.write('abcdefghij' * 25 + 'END');
    }

    seed();
    terminal.write('\x1b[2G');
    terminal.resize(20, 6);
    expect(buffer.cursorX, 1);
    seed();
    // 与文字末尾恰好同一列也不能把程序定位当成连续追加。
    terminal.write('\x1b[4G');
    terminal.resize(20, 6);
    expect(buffer.cursorX, 3);
    seed();
    terminal.write('\x1b[2;5r\x1b[6;4H');
    terminal.resize(20, 6);
    expect(buffer.cursorX, 3);
    seed();
    terminal.write('\x1b[4h');
    terminal.resize(20, 6);
    expect(buffer.cursorX, 3);
    terminal.write('\x1b[4l');
    seed();
    terminal.resize(11, 6);
    terminal.write('\x1b[11G');
    terminal.resize(20, 6);
    expect(buffer.cursorX, 10);
    seed();
    terminal.write('\x1b[?1049h');
    terminal.resize(20, 6);
    expect(buffer.cursorX, 3);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('字号调整保留原终端和控制权，避免重复建立连接', (tester) async {
    final terminal = await attach(tester);
    final state = tester.state(find.byType(TerminalView));
    final before = terminal.viewWidth;
    calls.clear();
    await tester.tap(find.byTooltip('终端选项'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('放大字号'));
    await tester.pumpAndSettle();
    await tester.pump(const Duration(milliseconds: 200));
    expect(tester.state(find.byType(TerminalView)), same(state));
    expect(terminal.viewWidth, lessThan(before));
    expect(calls.where((c) => c.method == 'attach'), isEmpty);
    expect(sizes, hasLength(1));
  });

  testWidgets('键盘动画期间保持缓冲区尺寸，稳定后只重排、上报一次', (tester) async {
    final terminal = await attach(tester);
    final initial = terminal.viewHeight;
    final state = tester.state(find.byType(TerminalView));
    calls.clear();
    for (final bottom in [48.0, 96.0, 144.0, 192.0, 240.0]) {
      tester.view.viewInsets = FakeViewPadding(
        bottom: bottom * tester.view.devicePixelRatio,
      );
      await tester.pump(const Duration(milliseconds: 16));
      expect(terminal.viewHeight, initial);
      expect(sizes, isEmpty);
    }
    await emit('output', data: '\r\nnext');
    await emit('state');
    await tester.pump(const Duration(milliseconds: 200));
    expect(tester.state(find.byType(TerminalView)), same(state));
    expect(terminal.viewHeight, lessThan(initial));
    expect(sizes.single.arguments['rows'], terminal.viewHeight);
    expect(sizes.single.arguments['cols'], terminal.viewWidth);
    expect(terminal.buffer.getText(), contains('next'));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('短暂尺寸变化折返不发更新，页面退出取消待处理更新', (tester) async {
    final terminal = await attach(tester);
    final initial = terminal.viewHeight;
    calls.clear();
    tester.view.viewInsets = const FakeViewPadding(bottom: 180);
    await tester.pump();
    tester.view.resetViewInsets();
    await tester.pump(const Duration(milliseconds: 16));
    await tester.pump(const Duration(milliseconds: 200));
    expect(sizes, isEmpty);
    expect(terminal.viewHeight, initial);
    tester.view.viewInsets = const FakeViewPadding(bottom: 180);
    await tester.pump();
    await tester.pumpWidget(const SizedBox());
    await tester.pump(const Duration(milliseconds: 200));
    expect(sizes, isEmpty);
    expect(terminal.viewHeight, initial);
  });

  testWidgets('只读期间仅适配本地，取得控制后同步一次', (tester) async {
    final terminal = await attach(tester, writable: false);
    expect(sizes, isEmpty);
    await emit('state');
    await tester.pump();
    await emit('state');
    await tester.pump(const Duration(milliseconds: 200));
    expect(sizes.single.arguments['rows'], terminal.viewHeight);
    expect(sizes.single.arguments['cols'], terminal.viewWidth);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('横屏键盘仅余 700×180 时保留多行、快捷键和终端切换', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(700, 430);
    addTearDown(tester.view.reset);
    final terminal = await attach(tester);
    final state = tester.state(find.byType(TerminalView));
    calls.clear();
    var height = tester.getSize(find.byType(TerminalView)).height;
    for (final h in [340, 300, 270, 240, 210, 180]) {
      tester.view.physicalSize = Size(700, h.toDouble());
      await tester.pump(const Duration(milliseconds: 16));
      expect(tester.takeException(), isNull);
      final next = tester.getSize(find.byType(TerminalView)).height;
      expect(next, lessThanOrEqualTo(height + .01));
      height = next;
    }
    await tester.pump(const Duration(milliseconds: 200));
    expect(tester.state(find.byType(TerminalView)), same(state));
    expect(terminal.viewHeight, greaterThanOrEqualTo(3));
    expect(sizes.single.arguments['rows'], terminal.viewHeight);
    await tester.tap(find.text('Ctrl C'));
    await tester.pump();
    expect(
      calls.singleWhere((c) => c.method == 'write').arguments['data'],
      '\x03',
    );
    await tester.tap(find.byTooltip('切换终端'));
    await tester.pumpAndSettle();
    final other = find.widgetWithText(CheckedPopupMenuItem<String>, 'logs');
    await tester.ensureVisible(other);
    await tester.pumpAndSettle();
    await tester.tap(other);
    await tester.pump();
    expect(calls.singleWhere((c) => c.method == 'attach').arguments['id'], 'b');
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });
}
