import 'dart:async';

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
  Completer<void>? delayCreate;
  var failAttach = false;
  var failList = false;
  var failCreate = false;
  var existing = false;
  final calls = <String>[];
  final requests = <MethodCall>[];
  late ChatModel chat;
  late List<Wire> response;

  Future<void> open(WidgetTester tester, {Wire delta = const {}}) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 720);
    addTearDown(tester.view.reset);
    calls.clear();
    failAttach = false;
    delayCreate = null;
    failList = false;
    failCreate = false;
    existing = false;
    requests.clear();
    response = [];
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const tools = MethodChannel('tanuki/tools');
    const events = MethodChannel('tanuki/tools/events');
    messenger.setMockMethodCallHandler(events, (call) async => null);
    messenger.setMockMethodCallHandler(tools, (call) async {
      requests.add(call);
      if (call.method == 'create' && delayCreate != null)
        await delayCreate!.future;
      if (call.method == 'attach' && failAttach) {
        throw PlatformException(code: 'tools', message: '未收到终端回显');
      }
      if (call.method == 'terminals' && failList)
        throw PlatformException(code: 'tools', message: '请重试');
      if (call.method == 'create' && failCreate)
        throw PlatformException(code: 'tools', message: '未收到创建结果，请核对终端列表。');
      if (call.method == 'terminals' && existing) {
        return [
          {
            'id': 'remote',
            'title': '已有窗口',
            'state': 'running',
            'cols': 80,
            'rows': 24,
            'cwd': '~',
          },
        ];
      }
      if (call.method == 'create')
        return {
          'title': 'ssh',
          'id': 'first',
          'state': 'running',
          'cols': 80,
          'rows': 24,
          'cwd': '~',
        };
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

  Future<void> enterSsh(WidgetTester tester) async {
    await open(tester);
    await tester.tap(find.text('电脑终端').hitTestable());
    await tester.pumpAndSettle();
    onlyOriginalTerminal();
  }

  VoidCallback acceptFirst(WidgetTester tester) =>
      tester.widget<FilledButton>(primary('确认新建')).onPressed!;

  // 合成电脑保留本页的真实窗口清单。可分别模拟拒绝创建和已创建但回执中断。
  Future<void> limitedComputer(WidgetTester tester, int limit) async {
    await enterSsh(tester);
    final tabs = <String, Wire>{};
    var next = 0;
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(const MethodChannel('tanuki/tools'), (
      call,
    ) async {
      requests.add(call);
      final args = call.arguments as Map;
      expect(args['page'], requests.first.arguments['page']);
      expect(args['sshScope'], 'connection-a');
      switch (call.method) {
        case 'terminals':
          if (failList)
            throw PlatformException(code: 'tools', message: '列表读取失败');
          return tabs.values.toList();
        case 'create':
          if (tabs.length >= limit) {
            throw PlatformException(
              code: 'tools',
              message: limit == 6
                  ? '最多打开 6 个 SSH 终端，请先关闭不用的标签。'
                  : '无法打开 SSH 终端，请确认电脑允许交互式登录。',
            );
          }
          final id = 'term-${++next}';
          final tab = tabs[id] = {
            'id': id,
            'title': '窗口$next',
            'state': 'running',
            'cols': 80,
            'rows': 24,
            'cwd': '~',
          };
          if (failCreate)
            throw PlatformException(code: 'tools', message: '未收到创建结果');
          return tab;
        case 'attach':
          await messenger.handlePlatformMessage(
            'tanuki/tools/events',
            const StandardMethodCodec().encodeSuccessEnvelope({
              'type': 'snapshot',
              'attachment': args['attachment'],
              'page': args['page'],
              'sshScope': args['sshScope'],
              'writable': true,
              'info': tabs[args['id']]!,
              'screen': '',
            }),
            (_) {},
          );
        case 'close':
          tabs.remove(args['id']);
      }
      return null;
    });
    await tester.tap(find.text('确认新建'));
    await tester.pumpAndSettle();
    expect(find.text('可输入'), findsOneWidget);
  }

  Future<void> addWindow(WidgetTester t) async {
    await t.tap(find.byTooltip('新建终端'));
    await t.pumpAndSettle();
    await t.tap(find.text('新建'));
    await t.pumpAndSettle();
  }

  Future<void> closeWindow(WidgetTester t, {bool previous = false}) async {
    await t.tap(find.byTooltip('终端选项'));
    await t.pumpAndSettle();
    await t.tap(find.text('结束终端'));
    await t.pumpAndSettle();
    await t.tap(find.text(previous ? '结束并返回' : '结束'));
    await t.pumpAndSettle();
  }

  testWidgets('SSH 第七窗被拒后关闭一窗可再新建，不自动重发', (t) async {
    await limitedComputer(t, 6);
    for (var i = 0; i < 6; i++) {
      await addWindow(t);
    }
    expect(find.textContaining('最多打开 6 个 SSH 终端'), findsOneWidget);
    await closeWindow(t, previous: true);
    expect(find.byTooltip('新建终端').hitTestable(), findsOneWidget);
    expect(requests.where((m) => m.method == 'terminals'), hasLength(2));
    expect(requests.where((m) => m.method == 'create'), hasLength(7));
    await addWindow(t);
    expect(requests.where((m) => m.method == 'create'), hasLength(8));
    expect(
      requests.lastWhere((m) => m.method == 'attach').arguments['id'],
      'term-7',
    );
    expect(find.text('可输入'), findsOneWidget);
  });

  for (final cancel in [true, false]) {
    testWidgets('SSH 第二窗被拒后关闭原窗，空列表可以${cancel ? '取消' : '确认新建'}', (t) async {
      await limitedComputer(t, 1);
      await addWindow(t);
      expect(find.textContaining('无法打开 SSH 终端'), findsOneWidget);
      await closeWindow(t);
      expect(find.text('确认新建').hitTestable(), findsOneWidget);
      expect(find.text('取消').hitTestable(), findsOneWidget);
      expect(requests.where((m) => m.method == 'create'), hasLength(2));
      await t.tap(find.text(cancel ? '取消' : '确认新建'));
      await t.pumpAndSettle();
      if (cancel) {
        expect(primary('电脑终端'), findsOneWidget);
        expect(requests.last.method, 'dispose');
      } else {
        expect(find.text('可输入'), findsOneWidget);
        expect(
          requests.lastWhere((m) => m.method == 'attach').arguments['id'],
          'term-2',
        );
      }
      expect(requests.where((m) => m.method == 'terminals'), hasLength(2));
      expect(
        requests.where((m) => m.method == 'create'),
        hasLength(cancel ? 2 : 3),
      );
    });
  }

  testWidgets('SSH 非首窗回执和核对都失败，关闭已知窗口后仍可核对，不重复创建', (t) async {
    await limitedComputer(t, 6);
    failCreate = failList = true;
    await addWindow(t);
    expect(find.text('核对终端列表').hitTestable(), findsOneWidget);
    expect(find.byTooltip('新建终端'), findsNothing);
    await closeWindow(t);
    expect(find.text('确认新建'), findsNothing);
    expect(find.text('取消'), findsNothing);
    await t.tap(find.text('核对终端列表'));
    await t.pumpAndSettle();
    expect(find.text('核对终端列表').hitTestable(), findsOneWidget);
    failList = false;
    await t.tap(find.text('核对终端列表'));
    await t.pumpAndSettle();
    expect(find.text('窗口2'), findsOneWidget);
    expect(find.text('核对终端列表'), findsNothing);
    expect(find.text('确认新建'), findsNothing);
    expect(find.byTooltip('新建终端'), findsOneWidget);
    expect(requests.where((m) => m.method == 'terminals'), hasLength(4));
    expect(requests.where((m) => m.method == 'create'), hasLength(2));
    expect(requests.where((m) => m.method == 'attach'), hasLength(1));
  });

  for (final systemBack in [true, false]) {
    testWidgets('电脑终端核对创建结果前，系统或顶部返回都需确认 $systemBack', (tester) async {
      await enterSsh(tester);
      final gate = Completer<void>();
      delayCreate = gate;
      failCreate = true;
      await tester.tap(find.text('确认新建'));
      await tester.pump();
      Future<void> ask() async {
        if (systemBack) {
          await tester.binding.handlePopRoute();
        } else {
          await tester.tap(find.byType(BackButton));
        }
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 450));
        expect(find.text('关闭电脑终端？'), findsOneWidget);
        expect(find.textContaining('电脑可能已打开终端'), findsOneWidget);
        expect(requests.where((c) => c.method == 'dispose'), isEmpty);
      }

      Future<void> stay() async {
        await tester.tap(find.text('取消').last);
        await tester.pump();
        await tester.pump(const Duration(milliseconds: 450));
      }

      await ask();
      await stay();
      failList = true;
      gate.complete();
      await tester.pumpAndSettle();
      await ask();
      await stay();
      await tester.tap(find.text('核对终端列表'));
      await tester.pumpAndSettle();
      expect(find.text('核对终端列表'), findsOneWidget);
      await ask();
      await tester.tap(find.text('退出'));
      await tester.pumpAndSettle();
      expect(requests.map((c) => c.method), [
        'terminals',
        'create',
        'terminals',
        'terminals',
        'dispose',
      ]);
      expect(primary('电脑终端'), findsOneWidget);
    });
  }

  testWidgets('电脑终端重试成功后旧的管理连接入口不能关闭当前窗口', (tester) async {
    await open(tester);
    failList = true;
    await tester.tap(find.text('电脑终端'));
    await tester.pumpAndSettle();
    final old = tester
        .widget<TextButton>(find.widgetWithText(TextButton, '管理连接'))
        .onPressed!;
    failList = false;
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    failAttach = true;
    await tester.tap(find.text('确认新建'));
    await tester.pumpAndSettle();
    old();
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    expect(find.text('重连此窗口'), findsOneWidget);
    expect(requests.map((c) => c.method), [
      'terminals',
      'terminals',
      'create',
      'attach',
    ]);
  });

  testWidgets('电脑终端确认退出后的迟到创建结果不能再请求连接', (tester) async {
    await enterSsh(tester);
    final gate = Completer<void>();
    delayCreate = gate;
    await tester.tap(find.text('确认新建'));
    await tester.pump();
    await tester.binding.handlePopRoute();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 420));
    await tester.tap(find.text('退出'));
    await tester.pump();
    gate.complete();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 600));
    await tester.pumpAndSettle();
    expect(requests.map((c) => c.method), ['terminals', 'create', 'dispose']);
    expect(primary('电脑终端'), findsOneWidget);
  });

  testWidgets('电脑终端首次连接已有窗口失败时只重连原窗口', (tester) async {
    await enterSsh(tester);
    failAttach = true;
    await tester.tap(find.text('确认新建'));
    await tester.pumpAndSettle();
    expect(find.text('重连此窗口'), findsOneWidget);
    expect(find.text('重连'), findsNothing);
    expect(find.text('新建终端'), findsNothing);
    expect(find.text('重试'), findsNothing);
    expect(find.text('未收到终端回显'), findsOneWidget);
    await tester.tap(find.text('重连此窗口'));
    await tester.pumpAndSettle();
    expect(requests.map((c) => c.method), [
      'terminals',
      'create',
      'attach',
      'attach',
    ]);
    final attempts = requests.where((c) => c.method == 'attach').toList();
    for (final m in attempts) {
      expect(m.arguments['id'], 'first');
      expect(m.arguments['sshScope'], 'connection-a');
    }
    expect(
      attempts.first.arguments['attachment'],
      isNot(attempts.last.arguments['attachment']),
    );
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('电脑终端断线后认出原主机，显式打开管理连接', (tester) async {
    await enterSsh(tester);
    chat.apply({
      'sshOnly': false,
      'remote': false,
      'agentScope': 'phone',
      'host': '这台手机',
    });
    await tester.pumpAndSettle();
    expect(find.text('与测试机的连接已断开'), findsOneWidget);
    expect(calls, isEmpty);
    await tester.tap(find.text('管理连接').hitTestable());
    await tester.pumpAndSettle();
    expect(calls, ['hosts']);
    expect(requests.map((c) => c.method), ['terminals', 'dispose']);
  });

  testWidgets('电脑终端切换到另一台电脑后可以直接返回，绝不重连新电脑', (tester) async {
    await enterSsh(tester);
    chat.apply({'agentScope': 'connection-b', 'host': '另一台电脑'});
    await tester.pumpAndSettle();
    expect(find.textContaining('另一台电脑'), findsOneWidget);
    await tester.tap(find.text('返回对话').hitTestable());
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    expect(primary('电脑终端'), findsOneWidget);
    expect(requests.map((c) => c.method), ['terminals', 'dispose']);
  });

  testWidgets('电脑终端首次读取失败时显示原主机并可管理连接', (tester) async {
    await open(tester);
    failList = true;
    await tester.tap(find.text('电脑终端'));
    await tester.pumpAndSettle();
    expect(find.textContaining('测试机'), findsOneWidget);
    await tester.tap(find.text('管理连接').hitTestable());
    await tester.pumpAndSettle();
    expect(calls, ['hosts']);
    expect(requests.map((c) => c.method), ['terminals', 'dispose']);
  });

  testWidgets('首次 SSH 在当前页核对电脑和权限，确认前只读列表，双击只开一个窗口', (tester) async {
    await enterSsh(tester);
    expect(find.text('测试机'), findsOneWidget);
    expect(find.textContaining('登录用户身份'), findsOneWidget);
    expect(find.byTooltip('新建终端'), findsNothing);
    expect(find.byType(AlertDialog), findsNothing);
    final confirm = acceptFirst(tester);
    await tester.tap(find.text('确认新建').hitTestable());
    confirm();
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 250));
    expect(requests.map((call) => call.method), [
      'terminals',
      'create',
      'attach',
    ]);
    for (final request in requests) {
      expect(request.arguments['session'], 'ssh');
      expect(request.arguments['sshScope'], 'connection-a');
      expect(request.arguments['local'], isNull);
    }
    expect(find.byType(AlertDialog), findsNothing);
    expect(find.byTooltip('新建终端'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('首次 SSH 创建回执中断，重新读取已有窗口，不能重复开 Shell', (tester) async {
    await enterSsh(tester);
    failCreate = failList = true;
    final confirm = acceptFirst(tester);
    await tester.tap(find.text('确认新建'));
    await tester.pumpAndSettle();
    expect(find.text('未收到创建结果，请核对终端列表。'), findsOneWidget);
    expect(find.text('确认新建'), findsNothing);
    expect(find.text('未能读取终端列表'), findsNothing);
    expect(find.text('核对终端列表'), findsOneWidget);
    expect(find.byTooltip('新建终端'), findsNothing);
    failList = false;
    existing = true;
    await tester.tap(find.text('核对终端列表'));
    await tester.pumpAndSettle();
    expect(find.text('已有窗口'), findsOneWidget);
    expect(find.text('确认新建'), findsNothing);
    confirm();
    await tester.pumpAndSettle();
    expect(requests.map((call) => call.method), [
      'terminals',
      'create',
      'terminals',
      'terminals',
    ]);
    await tester.pumpWidget(const SizedBox());
  });

  for (final created in [true, false]) {
    testWidgets('首次 SSH 自动核对后不得自动创建、连接或复用旧确认，已有窗口 $created', (t) async {
      await enterSsh(t);
      final old = acceptFirst(t);
      failCreate = true;
      existing = created;
      await t.tap(find.text('确认新建'));
      await t.pumpAndSettle();
      old();
      await t.pumpAndSettle();
      expect(requests.map((c) => c.method), [
        'terminals',
        'create',
        'terminals',
      ]);
      expect(find.text('核对终端列表'), findsNothing);
      if (created) {
        expect(find.text('已有窗口'), findsOneWidget);
        expect(find.text('确认新建'), findsNothing);
      } else {
        expect(find.text('确认新建').hitTestable(), findsOneWidget);
        await t.tap(find.text('取消'));
        await t.pumpAndSettle();
        expect(requests.last.method, 'dispose');
      }
    });
  }

  testWidgets('首次 SSH 刷新后旧取消按钮不影响当前确认', (tester) async {
    await enterSsh(tester);
    final cancel = tester
        .widget<TextButton>(find.widgetWithText(TextButton, '取消'))
        .onPressed!;
    await tester.tap(find.byTooltip('刷新列表'));
    await tester.pumpAndSettle();
    cancel();
    await tester.pumpAndSettle();
    expect(find.text('确认新建'), findsOneWidget);
    expect(requests.map((call) => call.method), ['terminals', 'terminals']);
  });

  testWidgets('首次 SSH 横屏时仍能看到确认和取消，取消后不发命令', (tester) async {
    await enterSsh(tester);
    tester.view.physicalSize = const Size(592, 264);
    tester.platformDispatcher.textScaleFactorTestValue = 1.6;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpAndSettle();
    await tester.ensureVisible(find.text('确认新建'));
    await tester.pumpAndSettle();
    expect(find.text('确认新建').hitTestable(), findsOneWidget);
    await tester.ensureVisible(find.text('取消'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('取消').hitTestable());
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    expect(requests.map((call) => call.method), ['terminals', 'dispose']);
  });

  testWidgets('首次 SSH 在确认时返回，只释放原页面，不建立终端', (tester) async {
    await enterSsh(tester);
    final confirm = acceptFirst(tester);
    await tester.tap(find.text('取消'));
    await tester.pumpAndSettle();
    confirm();
    await tester.pumpAndSettle();
    expect(requests.map((call) => call.method), ['terminals', 'dispose']);
    expect(primary('电脑终端'), findsOneWidget);
  });

  testWidgets('首次 SSH 切换电脑即阻止旧确认，刷新前的确认也会失效', (tester) async {
    await enterSsh(tester);
    final old = acceptFirst(tester);
    await tester.tap(find.byTooltip('刷新列表'));
    await tester.pumpAndSettle();
    old();
    await tester.pumpAndSettle();
    expect(requests.map((call) => call.method), ['terminals', 'terminals']);
    final confirm = acceptFirst(tester);
    chat.apply({'agentScope': 'connection-b', 'host': '新电脑'});
    confirm();
    await tester.pumpAndSettle();
    expect(requests.map((call) => call.method), [
      'terminals',
      'terminals',
      'dispose',
    ]);
    expect(find.text('连接已更改，请重新打开终端'), findsOneWidget);
  });

  testWidgets('首次 SSH 重新读取失败时不展示空白确认，重试成功后才允许新建', (tester) async {
    await enterSsh(tester);
    final old = acceptFirst(tester);
    failList = true;
    await tester.tap(find.byTooltip('刷新列表'));
    await tester.pumpAndSettle();
    expect(find.text('未能读取终端列表'), findsOneWidget);
    expect(find.text('确认新建'), findsNothing);
    expect(find.byTooltip('新建终端'), findsNothing);
    old();
    await tester.pumpAndSettle();
    expect(requests.map((call) => call.method), ['terminals', 'terminals']);
    failList = false;
    await tester.tap(find.text('重试'));
    await tester.pumpAndSettle();
    expect(find.text('确认新建'), findsOneWidget);
    expect(requests.map((call) => call.method), [
      'terminals',
      'terminals',
      'terminals',
    ]);
  });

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
    expect(find.textContaining('豆芽电脑端'), findsOneWidget);
    expect(find.textContaining('DSH Go'), findsNothing);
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
