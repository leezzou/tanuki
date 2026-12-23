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

  Future<Terminal> attach(WidgetTester tester, {bool writable = true}) async {
    addTearDown(tester.view.resetViewInsets);
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 'p', onSession: (_) {}),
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
