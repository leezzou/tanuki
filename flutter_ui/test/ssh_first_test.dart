// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

List<Wire> _batch(String state, {bool invalid = false}) => [
  for (final program in const [
    'CODEX',
    'CLAUDE',
    'GEMINI',
    'OPENCODE',
    'QWEN',
    'GOOSE',
    'PI',
    'ANTIGRAVITY',
    'CUSTOM',
  ])
    {'program': program, 'state': state, if (invalid) 'invalidInventory': true},
];

void main() {
  final calls = <String>[];
  final requests = <MethodCall>[];
  late ChatModel chat;
  late List<Wire> response;

  Future<void> open(WidgetTester tester, {Wire delta = const {}}) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 720);
    addTearDown(tester.view.reset);
    calls.clear();
    requests.clear();
    response = [];
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const tools = MethodChannel('tanuki/tools');
    const events = MethodChannel('tanuki/tools/events');
    messenger.setMockMethodCallHandler(events, (call) async => null);
    messenger.setMockMethodCallHandler(tools, (call) async {
      requests.add(call);
      return call.method == 'terminals' ? [] : null;
    });
    addTearDown(() {
      messenger.setMockMethodCallHandler(events, null);
      messenger.setMockMethodCallHandler(tools, null);
    });
    chat = ChatModel(
      dispatch: (method, _) async {
        calls.add(method);
        if (method == 'agentInventory') chat.apply({'agentSetup': response});
        return null;
      },
    );
    chat.apply({
      'id': '',
      'sshOnly': true,
      'remote': true,
      'online': false,
      'agentScope': 'connection-a',
      'host': '测试机',
      ...delta,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    expect(requests, isEmpty);
  }

  Future<void> inspect(WidgetTester tester, List<Wire> rows) async {
    response = rows;
    await tester.tap(find.text('选择 Agent').hitTestable());
    await tester.pumpAndSettle();
    expect(calls, ['agentInventory']);
    expect(requests, isEmpty);
  }

  void onlyOriginalTerminal() {
    expect(requests.single.method, 'terminals');
    expect(requests.single.arguments['session'], 'ssh');
    expect(requests.single.arguments['sshScope'], 'connection-a');
    expect(requests.single.arguments['local'], isNull);
  }

  Finder primary(String label) => find.ancestor(
    of: find.text(label),
    matching: find.byWidgetPredicate((widget) => widget is FilledButton),
  );

  VoidCallback retryAction(WidgetTester tester) => tester
      .widget<OutlinedButton>(
        find.ancestor(
          of: find.text('重新检测'),
          matching: find.byWidgetPredicate(
            (widget) => widget is OutlinedButton,
          ),
        ),
      )
      .onPressed!;

  testWidgets('已连接 SSH 首屏首选电脑终端，点开前不发命令，始终绑定原连接', (tester) async {
    await open(tester);
    expect(primary('电脑终端'), findsOneWidget);
    expect(primary('选择 Agent'), findsNothing);
    expect(find.text('选择 Agent').hitTestable(), findsOneWidget);
    expect(find.text('管理连接').hitTestable(), findsOneWidget);
    final previous = tester.widget<FilledButton>(primary('电脑终端')).onPressed!;
    await tester.tap(find.text('电脑终端').hitTestable());
    previous();
    await tester.pumpAndSettle();
    onlyOriginalTerminal();
    chat.apply({'agentScope': 'connection-b'});
    await tester.pumpAndSettle();
    expect(find.text('连接已更改，请重新打开终端'), findsOneWidget);
    expect(requests.last.method, 'dispose');
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(primary('电脑终端'), findsOneWidget);
    final count = requests.length;
    previous();
    await tester.pumpAndSettle();
    expect(requests, hasLength(count));
    expect(calls, isEmpty);
  });

  testWidgets('无作用域、转发模式或已有对话错误均不取代原主操作', (tester) async {
    await open(tester, delta: {'agentScope': ''});
    expect(primary('选择 Agent'), findsOneWidget);
    expect(find.text('电脑终端'), findsNothing);
    chat.apply({'agentScope': 'connection-a', 'relayOnly': true});
    await tester.pumpAndSettle();
    expect(find.text('电脑终端'), findsNothing);
    chat.apply({'relayOnly': false, 'error': '合成错误'});
    await tester.pumpAndSettle();
    expect(primary('重试'), findsOneWidget);
    expect(primary('电脑终端'), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('整批清单无效时只说明通用前提，选择终端不再检测或安装', (tester) async {
    await open(tester);
    await inspect(tester, _batch('FAILED', invalid: true));
    expect(find.text('未收到有效的助手清单'), findsOneWidget);
    expect(find.textContaining('POSIX'), findsOneWidget);
    expect(find.textContaining('WSL'), findsOneWidget);
    expect(find.textContaining('DSH Go'), findsOneWidget);
    expect(find.text('SSH 找不到 Node.js'), findsNothing);
    expect(find.text('Codex'), findsNothing);
    expect(find.text('检查更新'), findsNothing);
    expect(find.textContaining('核对安装目录'), findsNothing);
    expect(find.text('重新检测').hitTestable(), findsOneWidget);
    expect(find.text('管理连接').hitTestable(), findsOneWidget);
    final previous = tester.widget<FilledButton>(primary('打开电脑终端')).onPressed!;
    final retry = retryAction(tester);
    await tester.tap(find.text('打开电脑终端').hitTestable());
    previous();
    retry();
    await tester.pumpAndSettle();
    onlyOriginalTerminal();
    expect(calls, ['agentInventory']);
  });

  testWidgets('明确缺少 Node 时显示非交互 PATH 建议，主动重试后恢复清单', (tester) async {
    await open(tester);
    await inspect(tester, _batch('NO_NODE'));
    expect(find.text('SSH 找不到 Node.js'), findsOneWidget);
    expect(find.textContaining('非交互'), findsOneWidget);
    expect(find.textContaining('Mac'), findsOneWidget);
    expect(find.textContaining('Windows'), findsNothing);
    expect(find.text('Codex'), findsNothing);
    expect(find.text('打开电脑终端').hitTestable(), findsOneWidget);
    response = _batch('AVAILABLE');
    await tester.tap(find.text('重新检测').hitTestable());
    await tester.pumpAndSettle();
    expect(calls, ['agentInventory', 'agentInventory']);
    expect(find.text('SSH 找不到 Node.js'), findsNothing);
    expect(find.text('Codex').hitTestable(), findsOneWidget);
    expect(find.text('检查更新'), findsOneWidget);
    expect(requests, isEmpty);
  });

  testWidgets('明确的单项失败、忙碌、超时或不完整清单均保留逐项列表', (tester) async {
    await open(tester);
    await inspect(tester, _batch('FAILED'));
    for (final rows in [
      _batch('FAILED'),
      _batch('BUSY'),
      _batch('TIMEOUT'),
      _batch('NO_NODE')..removeLast(),
      _batch('NO_NODE')..last = {'program': 'CODEX', 'state': 'NO_NODE'},
      _batch('FAILED', invalid: true)
        ..last = {'program': 'CUSTOM', 'state': 'FAILED'},
      _batch('NO_NODE')..first = {'program': 'CODEX', 'state': 'AVAILABLE'},
    ]) {
      chat.apply({'agentSetup': rows});
      await tester.pumpAndSettle();
      expect(find.text('Codex'), findsOneWidget);
      expect(find.text('打开电脑终端'), findsNothing);
      expect(find.text('未收到有效的助手清单'), findsNothing);
      expect(find.text('SSH 找不到 Node.js'), findsNothing);
    }
    expect(calls, ['agentInventory']);
    expect(requests, isEmpty);
  });

  testWidgets('同一帧重复点重新检测只发起一次只读检查', (tester) async {
    await open(tester);
    await inspect(tester, _batch('FAILED', invalid: true));
    final retry = retryAction(tester);
    retry();
    retry();
    await tester.pumpAndSettle();
    expect(calls, ['agentInventory', 'agentInventory']);
    expect(requests, isEmpty);
    expect(find.text('重新检测').hitTestable(), findsOneWidget);
    await tester.tap(find.text('管理连接').hitTestable());
    await tester.pumpAndSettle();
    expect(calls.last, 'hosts');
    expect(requests, isEmpty);
  });

  for (final remote in [true, false]) {
    testWidgets(remote ? '托管 DSH 不误导用户打开普通 SSH 终端' : '本机环境清单错误不提示电脑侧问题', (
      tester,
    ) async {
      await open(
        tester,
        delta: {
          'remote': remote,
          'sshOnly': false,
          'online': remote,
          'agentReady': true,
          if (!remote) 'host': '本机',
        },
      );
      response = _batch('FAILED', invalid: true);
      await tester.tap(find.text('选择 Agent').hitTestable());
      await tester.pumpAndSettle();
      expect(calls.where((call) => call == 'agentInventory'), hasLength(1));
      expect(requests, isEmpty);
      expect(find.text('未收到有效的助手清单'), findsNothing);
      expect(find.text('打开电脑终端'), findsNothing);
      expect(find.text('Codex'), findsOneWidget);
      chat.apply({'agentSetup': _batch('NO_NODE')});
      await tester.pumpAndSettle();
      expect(find.text('SSH 找不到 Node.js'), findsNothing);
      expect(find.text('Codex'), findsOneWidget);
    });
  }

  testWidgets('切换主机后的旧回调不能检测或打开电脑终端', (tester) async {
    await open(tester);
    await inspect(tester, _batch('FAILED', invalid: true));
    final action = tester.widget<FilledButton>(primary('打开电脑终端')).onPressed!;
    final retry = retryAction(tester);
    chat.apply({'agentScope': 'connection-b'});
    retry();
    action();
    await tester.pumpAndSettle();
    expect(requests, isEmpty);
    expect(calls, ['agentInventory']);
  });
}
