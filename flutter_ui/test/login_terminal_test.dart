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
  const channel = MethodChannel('douya/cli-login');
  final calls = <MethodCall>[];
  final copied = <String>[];
  setUp(() {
    calls.clear();
    copied.clear();
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return null;
    });
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData')
        copied.add(call.arguments['text'] as String);
      return null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(SystemChannels.platform, null);
  });

  Future<void> emit(
    String ticket,
    String method, {
    String data = '',
    bool ok = true,
    String? issue,
  }) => messenger.handlePlatformMessage(
    channel.name,
    const StandardMethodCodec().encodeMethodCall(
      MethodCall(method, {
        'ticket': ticket,
        'data': data,
        'ok': ok,
        'issue': issue,
      }),
    ),
    (_) {},
  );

  for (final program in ['CLAUDE', 'GEMINI']) {
    testWidgets('$program 不打开专用登录终端，过期页面也不发送授权请求', (tester) async {
      await tester.pumpWidget(
        MaterialApp(
          home: LoginTerminal(program: program, label: program),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.byType(TerminalView), findsNothing);
      expect(find.textContaining('账号与模型'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
      expect(calls, isEmpty);
    });
  }

  testWidgets('CLI 登录因本机占用中止会给出操作提示，拒绝过期结果', (tester) async {
    await tester.pumpWidget(
      const MaterialApp(
        home: LoginTerminal(program: 'QWEN', label: 'Qwen Code'),
      ),
    );
    await tester.pumpAndSettle();
    final ticket = calls.first.arguments['ticket'] as String;
    await emit('expired', 'exit', ok: false, issue: 'maintenanceBusy');
    await tester.pump();
    expect(find.textContaining('请先关闭本机终端'), findsNothing);
    await emit(ticket, 'exit', ok: false, issue: 'maintenanceBusy');
    await emit(ticket, 'exit');
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsOneWidget);
    expect(find.text('登录未完成'), findsNothing);
    expect(find.byType(TerminalView), findsNothing);
    expect(find.byTooltip('复制登录链接'), findsNothing);
    expect(calls.any((c) => c.method == 'write'), isFalse);
    expect(copied, isEmpty);
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.method == 'close'), hasLength(1));
  });

  testWidgets('排队按键先收到维护冲突仍给出相同提示，只关闭一次', (tester) async {
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      if (call.method == 'write')
        throw PlatformException(code: 'maintenanceBusy');
      return null;
    });
    await tester.pumpWidget(
      const MaterialApp(
        home: LoginTerminal(program: 'QWEN', label: 'Qwen Code'),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('Enter'));
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsOneWidget);
    await tester.pumpWidget(const SizedBox.shrink());
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.method == 'close'), hasLength(1));
  });

  testWidgets('本机 CLI 专用终端显式启动，拒绝过期回包和退出后的输入，关闭时释放一次', (tester) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () => Navigator.of(context).push(
                MaterialPageRoute<void>(
                  builder: (_) =>
                      const LoginTerminal(program: 'QWEN', label: 'Qwen Code'),
                ),
              ),
              child: const Text('开始'),
            ),
          ),
        ),
      ),
    );
    expect(calls, isEmpty);
    await tester.tap(find.text('开始'));
    await tester.pumpAndSettle();
    expect(calls.first.method, 'open');
    final ticket = calls.first.arguments['ticket'] as String;
    expect(calls.first.arguments['program'], 'QWEN');
    expect(calls.first.arguments['cols'], greaterThan(0));
    expect(calls.first.arguments['rows'], greaterThan(0));
    await emit('old', 'output', data: '过期回包');
    await emit(
      ticket,
      'output',
      data: 'https://login.example.invalid/demo\r\n',
    );
    await tester.pump();
    final terminal = tester
        .widget<TerminalView>(find.byType(TerminalView))
        .terminal;
    expect(terminal.buffer.getText(), isNot(contains('过期回包')));
    expect(copied, isEmpty);
    await tester.tap(find.byTooltip('复制登录链接'));
    await tester.pump();
    expect(copied.single, 'https://login.example.invalid/demo');
    await tester.tap(find.text('Enter'));
    await tester.pump();
    expect(calls.where((c) => c.method == 'write').single.arguments, {
      'ticket': ticket,
      'data': '\r',
    });
    await emit(ticket, 'exit');
    await emit(ticket, 'output', data: '结束后回包');
    await tester.pumpAndSettle();
    expect(find.text('登录命令已完成'), findsOneWidget);
    expect(terminal.buffer.getText(), isNot(contains('结束后回包')));
    expect(
      tester
          .widget<TextButton>(find.widgetWithText(TextButton, 'Enter'))
          .onPressed,
      isNull,
    );
    await tester.tap(find.text('完成'));
    await tester.pump();
    expect(
      calls.where((c) => c.method == 'close').single.arguments['ticket'],
      ticket,
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('开始'));
    await tester.pumpAndSettle();
    final next =
        calls.where((c) => c.method == 'open').last.arguments['ticket']
            as String;
    expect(next, isNot(ticket));
    await emit(ticket, 'exit');
    await tester.pump();
    expect(find.text('本机登录'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pump();
    expect(calls.last.method, 'close');
    expect(calls.last.arguments['ticket'], next);
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.method == 'close'), hasLength(2));
  });
}
