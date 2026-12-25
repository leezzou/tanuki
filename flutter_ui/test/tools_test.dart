// Markdown 和终端依赖 SDK 版 Material 的主题与本地化类型。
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
  const channel = MethodChannel('tanuki/tools');
  const events = MethodChannel('tanuki/tools/events');

  tearDown(() {
    messenger.setMockMethodCallHandler(channel, null);
    messenger.setMockMethodCallHandler(events, null);
  });

  testWidgets('协作通过官方主会话发起请求，投影未更新时不伪造成员', (tester) async {
    final calls = <MethodCall>[];
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      if (call.method == 'team')
        return {'members': [], 'tasks': [], 'teamEnabled': true};
      return null;
    });
    await tester.pumpWidget(
      MaterialApp(
        home: TeamPage(sessionId: 's1', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    expect(find.textContaining('还没有子代理'), findsOneWidget);
    await tester.tap(find.text('委派任务'));
    await tester.pumpAndSettle();
    expect(calls.where((x) => x.method == 'prompt'), isEmpty);
    await tester.enterText(find.byType(TextField), '请检查文档');
    await tester.tap(find.text('发送'));
    await tester.pumpAndSettle();
    final args =
        calls.singleWhere((x) => x.method == 'prompt').arguments as Map;
    expect(args['session'], 's1');
    expect(args['text'], '请检查文档');
    expect(args['child'], isNull);
    expect(find.textContaining('还没有子代理'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('团队投递未获模型授权时保留原草稿且不自动重试', (tester) async {
    var prompts = 0;
    const reason = '无法确认计费渠道，请回到主对话重新选择模型。';
    messenger.setMockMethodCallHandler(channel, (call) async {
      if (call.method == 'team') {
        return {'members': [], 'tasks': [], 'teamEnabled': true};
      }
      if (call.method == 'prompt') {
        prompts++;
        throw PlatformException(code: 'tools', message: reason);
      }
      return null;
    });
    await tester.pumpWidget(
      MaterialApp(
        home: TeamPage(sessionId: 's1', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    await tester.tap(find.text('委派任务'));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), '这条任务保留在原处');
    await tester.tap(find.text('发送'));
    await tester.pumpAndSettle();
    expect(find.text(reason), findsOneWidget);
    expect(find.text('这条任务保留在原处'), findsOneWidget);
    expect(find.text('发送'), findsOneWidget);
    expect(prompts, 1);
  });

  testWidgets('团队模式由主机确认，取消无写入，失败刷新而不重发', (tester) async {
    final calls = <MethodCall>[];
    bool enabled = false;
    bool reject = false;
    Map<String, dynamic> snapshot() => {
      'teamAvailable': true,
      'teamEnabled': enabled,
      'members': [],
      'tasks': [],
    };
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      if (call.method == 'team') return snapshot();
      if (call.method == 'teamMode') {
        if (reject) throw PlatformException(code: 'tools', message: '未能确认团队状态');
        enabled = !enabled;
        return snapshot();
      }
      return null;
    });
    await tester.pumpWidget(
      MaterialApp(
        home: TeamPage(sessionId: 'team-test', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    bool selected() =>
        tester.widget<SwitchListTile>(find.byType(SwitchListTile)).value;
    expect(selected(), isFalse);
    await tester.tap(find.text('共享任务板'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    expect(calls.map((m) => m.method), ['team']);
    await tester.tap(find.text('共享任务板'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('开启'));
    await tester.pumpAndSettle();
    expect(calls.last.arguments['previous'], isFalse);
    expect(calls.last.arguments['session'], 'team-test');
    expect(selected(), isTrue);
    reject = true;
    await tester.tap(find.text('共享任务板'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('关闭'));
    await tester.pumpAndSettle();
    expect(selected(), isTrue);
    expect(calls.map((m) => m.method), [
      'team',
      'teamMode',
      'teamMode',
      'team',
    ]);
    expect(find.text('未能确认团队状态'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('终端手选连接，忽略过期连接数据并在离开时只分离', (tester) async {
    final calls = <MethodCall>[];
    final row = {
      'title': 'bash',
      'id': 't1',
      'state': 'running',
      'cols': 80,
      'rows': 24,
      'cwd': '/workspaces',
    };
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      if (call.method == 'terminals') return [row];
      return null;
    });
    await tester.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 'p', onSession: (_) {}),
      ),
    );
    await tester.pumpAndSettle();
    expect(calls.map((call) => call.method), ['terminals']);
    await tester.tap(find.text('bash'));
    await tester.pump();
    final ticket = calls
        .singleWhere((x) => x.method == 'attach')
        .arguments['attachment'];
    Future<void> snapshot(String key) async {
      final data = const StandardMethodCodec().encodeSuccessEnvelope({
        'type': 'snapshot',
        'screen': 'demo',
        'info': row,
        'writable': true,
        'attachment': key,
      });
      await messenger.handlePlatformMessage(events.name, data, (_) {});
      await tester.pump();
    }

    await snapshot('stale');
    expect(find.byType(TerminalView), findsNothing);
    await snapshot(ticket as String);
    expect(find.byType(TerminalView), findsOneWidget);
    await tester.tap(find.text('Ctrl C'));
    await tester.pump();
    expect(
      calls.singleWhere((x) => x.method == 'write').arguments['data'],
      '\x03',
    );
    expect(
      calls.singleWhere((x) => x.method == 'write').arguments['typed'],
      true,
    );
    final query = const StandardMethodCodec().encodeSuccessEnvelope({
      'type': 'output',
      'data': '\x1b[6n',
      'attachment': ticket,
    });
    await messenger.handlePlatformMessage(events.name, query, (_) {});
    await tester.pump();
    final writes = calls.where((x) => x.method == 'write').toList();
    expect(writes.length, 2);
    expect(writes.last.arguments['typed'], false);
    await tester.pumpWidget(const SizedBox());
    await tester.pumpAndSettle();
    expect(calls.last.method, 'dispose');
    expect(calls.where((x) => x.method == 'close'), isEmpty);
  });
}
