import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/tools/tools.dart';
import 'package:xterm/xterm.dart';

typedef _Info = Map<String, dynamic>;
const _first = '1234abcd-1111-2222-3333-444455556666';
const _other = 'aaaa9999-1111-2222-3333-444455556666';
const _scope = 'private-ticket-a';

_Info _window([String state = 'running', String id = _first]) => {
  'id': id,
  'title': '终端 ${id.substring(0, 8)}',
  'state': state,
  'cols': 80,
  'rows': 24,
  'cwd': '/workspace',
  'exitCode': null,
};

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  const methods = MethodChannel('tanuki/tools');
  const events = MethodChannel('tanuki/tools/events');
  final calls = <MethodCall>[];
  late List<_Info> windows;
  late _Info connection;
  late bool online, failCreate, failAttach, failAck;
  Completer<void>? waitCreate, waitList, waitAttach;
  Iterable<MethodCall> sent(String name) =>
      calls.where((c) => c.method == name);
  Future<void> emit(
    String type, {
    _Info? info,
    _Info extra = const {},
    _Info? target,
  }) async {
    await messenger.handlePlatformMessage(
      events.name,
      const StandardMethodCodec().encodeSuccessEnvelope({
        ...target ?? connection,
        'type': type,
        'info': info ?? _window(),
        'writable': true,
        'screen': '初始内容',
        'data': '更新',
        ...extra,
      }),
      (_) {},
    );
  }

  setUp(() {
    calls.clear();
    windows = [_window()];
    online = true;
    failAck = failAttach = failCreate = false;
    waitCreate = waitList = waitAttach = null;
    connection = {};
    messenger.setMockMethodCallHandler(events, (_) async => null);
    messenger.setMockMethodCallHandler(methods, (call) async {
      calls.add(call);
      final args = call.arguments as Map;
      switch (call.method) {
        case 'displayConsumed':
          if (failAck) throw PlatformException(code: 'offline');
        case 'terminals':
          await waitList?.future;
          return windows;
        case 'create':
          await waitCreate?.future;
          if (failCreate)
            throw PlatformException(code: 'unknown', message: '未收到申请结果');
          final item = _window('pending');
          windows = [item];
          return item;
        case 'attach':
          connection = {
            for (final k in ['attachment', 'page', 'desktopScope'])
              if (args.containsKey(k)) k: args[k],
          };
          await waitAttach?.future;
          if (failAttach)
            throw PlatformException(code: 'gone', message: '请重新选择终端');
      }
      return null;
    });
  });
  tearDown(() {
    messenger.setMockMethodCallHandler(events, null);
    messenger.setMockMethodCallHandler(methods, null);
  });
  Widget page([String scope = _scope]) => TerminalPage(
    sessionId: 'desktop',
    desktopScope: scope,
    desktopName: '工作电脑',
    stillConnected: () => online,
    onSession: (_) => fail('不能切换手机会话'),
  );
  Future<void> open(
    WidgetTester t, {
    Size size = const Size(390, 800),
    double scale = 1,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    addTearDown(
      () => t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed),
    );
    await t.pumpWidget(MaterialApp(home: page()));
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, Finder f, {bool settle = true}) async {
    await t.ensureVisible(f.last);
    await t.pump();
    await t.tap(f.last);
    await t.pump();
    if (settle) await t.pumpAndSettle();
  }

  Future<void> choose(WidgetTester t, [String id = _first]) async {
    await tap(t, find.text('终端 ${id.substring(0, 8)}'), settle: false);
  }

  TerminalView view(WidgetTester t) =>
      t.widget<TerminalView>(find.byType(TerminalView));
  Future<Terminal> attach(WidgetTester t, [String id = _first]) async {
    await choose(t, id);
    await emit('snapshot', info: _window('running', id));
    await t.pumpAndSettle();
    await t.pump(const Duration(milliseconds: 140));
    return view(t).terminal;
  }

  Future<void> pending(WidgetTester t) async {
    windows = [];
    await open(t);
    await tap(t, find.text('申请新终端'), settle: false);
    await emit(
      'snapshot',
      info: _window('pending'),
      extra: {'writable': false, 'screen': ''},
    );
    await t.pumpAndSettle();
  }

  void envelope() {
    for (final c in calls) {
      final args = c.arguments as Map;
      expect(args['desktopScope'], _scope, reason: c.method);
      expect(args['session'], 'desktop');
      expect(args['page'], isNotEmpty);
      expect(args.containsKey('local'), isFalse);
      expect(args.containsKey('sshScope'), isFalse);
      if (c.method == 'attach') {
        expect(args['attachment'], startsWith('${args['page']}-'));
        expect((args['attachment'] as String).length, lessThanOrEqualTo(160));
      }
    }
  }

  testWidgets('进入和刷新只读取列表，手动申请后等待电脑批准，可以明确撤回', (t) async {
    windows = [];
    await open(t);
    expect(calls.single.method, 'terminals');
    expect(find.textContaining('工作电脑'), findsWidgets);
    expect(find.textContaining('普通用户'), findsWidgets);
    expect(find.textContaining('沙箱'), findsWidgets);
    expect(find.textContaining('仅分离'), findsWidgets);
    await tap(t, find.byTooltip('刷新列表'));
    expect(calls.map((c) => c.method), ['terminals', 'terminals']);
    await tap(t, find.text('申请新终端'), settle: false);
    expect(calls.map((c) => c.method), [
      'terminals',
      'terminals',
      'create',
      'attach',
    ]);
    expect(sent('create').single.arguments['cols'], 80);
    expect(sent('create').single.arguments['rows'], 24);
    await emit(
      'snapshot',
      info: _window('pending'),
      extra: {'writable': false, 'screen': ''},
    );
    await t.pumpAndSettle();
    expect(find.textContaining('等待电脑批准'), findsWidgets);
    expect(find.textContaining('1234abcd'), findsWidgets);
    expect(find.textContaining(_first), findsNothing);
    expect(find.byType(TerminalView), findsNothing);
    await tap(t, find.text('撤回申请'));
    await tap(t, find.text('取消'));
    expect(sent('close'), isEmpty);
    await tap(t, find.text('撤回申请'));
    await tap(t, find.text('确认撤回'));
    expect(sent('close').single.arguments['id'], _first);
    expect(sent('close').single.arguments['pending'], isTrue);
    expect(
      sent('close').single.arguments['attachment'],
      sent('attach').last.arguments['attachment'],
    );
    expect(sent('attach'), hasLength(1));
    expect(sent('write'), isEmpty);
    envelope();
  });

  testWidgets('待批准期间没有输出和按键，真实可写快照到达才可输入，撤回弹窗不能结束后来获批的进程', (t) async {
    await pending(t);
    await t.sendKeyEvent(LogicalKeyboardKey.keyA);
    await emit('output', extra: {'displaySequence': 1});
    await emit('state');
    await t.pump();
    expect(find.byType(TerminalView), findsNothing);
    expect(sent('write'), isEmpty);
    expect(sent('displayConsumed'), isEmpty);
    await tap(t, find.text('撤回申请'));
    await emit('snapshot');
    await t.pump();
    await tap(t, find.text('确认撤回'));
    expect(sent('close'), isEmpty);
    expect(view(t).readOnly, isFalse);
    view(t).terminal.textInput('测');
    await t.pump();
    expect(sent('write').single.arguments['data'], '测');
    expect(
      sent('write').single.arguments['attachment'],
      connection['attachment'],
    );
    envelope();
  });

  testWidgets('分屏失焦后回到前台，原电脑终端不能继续接受输入', (t) async {
    await open(t);
    final previous = await attach(t);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await t.pump();
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    previous.textInput('过时输入');
    await t.pump();
    expect(sent('suspend'), hasLength(1));
    expect(sent('write'), isEmpty);
    expect(sent('attach'), hasLength(1));
    expect(find.byType(TerminalView), findsNothing);
    expect(find.text('刷新列表'), findsOneWidget);
  });

  testWidgets('电脑终端允许 250 行，窄窗口按协议限制最小行列', (t) async {
    await open(t);
    await choose(t, _first);
    await emit('snapshot', info: {..._window(), 'rows': 250});
    await t.pumpAndSettle();
    final terminal = view(t).terminal;
    terminal.resize(2, 1, 12, 10);
    await t.pump(const Duration(milliseconds: 120));
    expect(sent('resize').last.arguments['cols'], 10);
    expect(sent('resize').last.arguments['rows'], 3);
    expect(terminal.viewWidth, 10);
    expect(terminal.viewHeight, 3);
    terminal.resize(4, 2);
    await t.pump();
    expect(sent('resize').last.arguments['cols'], 10);
    expect(sent('resize').last.arguments['rows'], 3);
    expect(sent('suspend'), isEmpty);
  });

  testWidgets('只接受本电脑、本页和当前附件，输出解析后确认，保留多语言宽度和调整尺寸', (t) async {
    await open(t);
    expect(sent('attach'), isEmpty);
    final terminal = await attach(t);
    expect(calls.take(3).map((c) => c.method), [
      'terminals',
      'terminals',
      'attach',
    ]);
    expect(find.textContaining('private-ticket'), findsNothing);
    for (final bad in [
      {'page': 'somewhere'},
      {'desktopScope': 'private-ticket-b'},
      {'attachment': 'old'},
      {'desktopScope': null},
      {'sshScope': 'wrong'},
      {'local': true},
    ]) {
      await emit(
        'output',
        extra: {...bad, 'data': '不应显示', 'displaySequence': 1},
      );
      await emit('disconnected', extra: {...bad, 'message': '不应退出'});
    }
    await t.pump();
    expect(terminal.buffer.getText(), isNot(contains('不应显示')));
    expect(sent('displayConsumed'), isEmpty);
    await emit('output', extra: {'data': '文件夹 A한字', 'displaySequence': 2});
    await t.pump();
    expect(terminal.buffer.getText(), contains('文件夹 A한字'));
    expect(sent('displayConsumed').single.arguments['displaySequence'], 2);
    expect(
      sent('displayConsumed').single.arguments['attachment'],
      connection['attachment'],
    );
    terminal.resize(90, 28);
    await t.pump();
    expect(sent('resize').last.arguments['cols'], 90);
    await tap(t, find.byTooltip('终端选项'));
    expect(find.text('重命名'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await t.pumpWidget(const SizedBox.shrink());
    expect(sent('dispose'), hasLength(1));
    expect(sent('close'), isEmpty);
    envelope();
  });

  testWidgets('后台立即分离并清掉输入，回前台和刷新都不自动接管，旧附件永久失效', (t) async {
    await open(t);
    final previous = await attach(t);
    final old = connection;
    await tap(t, find.byTooltip('显示键盘'), settle: false);
    expect(t.testTextInput.isVisible, isTrue);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.hidden);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await t.pump();
    expect(sent('suspend').single.arguments['attachment'], old['attachment']);
    expect(t.testTextInput.isVisible, isFalse);
    previous.textInput('旧输入');
    await emit('output', target: old, extra: {'displaySequence': 2});
    await emit('snapshot', target: old);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await t.pump();
    expect(sent('terminals'), hasLength(2));
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    expect(find.byType(TerminalView), findsNothing);
    expect(sent('resumeDisplay'), isEmpty);
    expect(sent('attach'), hasLength(1));
    await tap(t, find.text('刷新列表'));
    expect(sent('attach'), hasLength(1));
    final current = await attach(t);
    expect(connection['attachment'], isNot(old['attachment']));
    await emit(
      'output',
      target: old,
      extra: {'data': '旧消息', 'displaySequence': 4},
    );
    await emit('disconnected', target: old, extra: {'message': '旧连接'});
    await t.pump();
    expect(current.buffer.getText(), isNot(contains('旧消息')));
    expect(sent('displayConsumed'), isEmpty);
    expect(sent('write'), isEmpty);
    expect(sent('close'), isEmpty);
    envelope();
  });

  testWidgets('电脑拒绝或离线后显示宿主原因，刷新不自动恢复连接或重发输入', (t) async {
    await pending(t);
    await emit(
      'disconnected',
      extra: {'message': '电脑已拒绝本次申请', 'displayPaused': true},
    );
    await t.pumpAndSettle();
    expect(find.textContaining('电脑已拒绝本次申请'), findsOneWidget);
    await emit('snapshot');
    await t.pump();
    expect(find.byType(TerminalView), findsNothing);
    windows = [_window('denied')];
    await tap(t, find.text('刷新列表'));
    expect(find.textContaining('已拒绝'), findsWidgets);
    await tap(t, find.text('终端 1234abcd'));
    expect(sent('attach'), hasLength(1));
    expect(sent('create'), hasLength(1));
    expect(sent('resumeDisplay'), isEmpty);
  });

  testWidgets('重新选择先查清单，旧主机和连接代次变化不会读写另一台电脑', (t) async {
    await open(t);
    final oldTerminal = await attach(t);
    final old = connection;
    online = false;
    oldTerminal.textInput('stale');
    await emit('output', extra: {'data': 'stale', 'displaySequence': 1});
    await t.pumpAndSettle();
    expect(sent('write'), isEmpty);
    expect(sent('displayConsumed'), isEmpty);
    expect(find.byType(TerminalView), findsNothing);
    online = true;
    await t.pumpWidget(MaterialApp(home: page('private-ticket-b')));
    await t.pumpAndSettle();
    final recent = await attach(t);
    expect(connection['desktopScope'], 'private-ticket-b');
    expect(connection['page'], isNot(old['page']));
    await emit('snapshot', target: old, extra: {'screen': '跨主机'});
    await emit(
      'output',
      extra: {'desktopScope': _scope, 'data': '跨主机', 'displaySequence': 2},
    );
    await t.pump();
    expect(recent.buffer.getText(), isNot(contains('跨主机')));
    expect(sent('close'), isEmpty);
  });

  testWidgets('关闭第二个窗口不抢回前一个，菜单没有重命名，退出只分离', (t) async {
    windows = [_window(), _window('running', _other)];
    await open(t);
    final first = await attach(t);
    final origin = connection;
    final second = await attach(t, _other);
    first.textInput('old');
    await emit(
      'output',
      target: origin,
      extra: {'displaySequence': 1, 'data': '过期'},
    );
    await t.pump();
    expect(second.buffer.getText(), isNot(contains('过期')));
    expect(sent('write'), isEmpty);
    await tap(t, find.byTooltip('终端选项'));
    await tap(t, find.text('结束终端'));
    await tap(t, find.text('结束'));
    expect(sent('close').single.arguments['id'], _other);
    expect(sent('close').single.arguments['pending'], isFalse);
    expect(
      sent('close').single.arguments['attachment'],
      sent('attach').last.arguments['attachment'],
    );
    expect(sent('attach'), hasLength(2));
    expect(sent('rename'), isEmpty);
    await t.pumpWidget(const SizedBox());
    expect(sent('close'), hasLength(1));
    envelope();
  });

  testWidgets('已退出可补读，任何 writable 标志都不会使已退出进程接收输入', (t) async {
    windows = [_window('exited')];
    await open(t);
    await choose(t);
    await emit('snapshot', info: _window('exited'));
    await t.pumpAndSettle();
    expect(view(t).readOnly, isTrue);
    final terminal = view(t).terminal;
    terminal.textInput('只读');
    await emit('output', extra: {'displaySequence': 10, 'data': '末行'});
    await t.pump();
    expect(terminal.buffer.getText(), contains('末行'));
    expect(sent('displayConsumed').single.arguments['displaySequence'], 10);
    expect(sent('write'), isEmpty);
  });

  testWidgets('列表变化、申请失联和连接失败不自动重试', (t) async {
    await open(t);
    windows = [];
    await choose(t);
    await t.pumpAndSettle();
    expect(sent('attach'), isEmpty);
    failCreate = true;
    await tap(t, find.text('申请新终端'));
    expect(sent('create'), hasLength(1));
    windows = [_window()];
    await tap(t, find.text('刷新列表'));
    failAttach = true;
    await choose(t);
    await t.pumpAndSettle();
    expect(sent('attach'), hasLength(1));
    expect(sent('create'), hasLength(1));
    await emit('snapshot');
    await t.pump();
    expect(find.byType(TerminalView), findsNothing);
  });

  testWidgets('未返回的申请跨越暂停和恢复，不会安装旧回执或追加连接', (t) async {
    windows = [];
    await open(t);
    waitCreate = Completer<void>();
    await tap(t, find.text('申请新终端'), settle: false);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    waitCreate!.complete();
    await t.pumpAndSettle();
    expect(sent('attach'), isEmpty);
    expect(sent('create'), hasLength(1));
    expect(find.byType(TerminalView), findsNothing);
    await tap(t, find.text('刷新列表'));
    expect(sent('attach'), isEmpty);
  });

  testWidgets('迟到目录读取不可跨后台窗口重新 attach', (t) async {
    await open(t);
    waitList = Completer<void>();
    await choose(t);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    waitList!.complete();
    await t.pumpAndSettle();
    expect(sent('attach'), isEmpty);
    expect(find.byType(TerminalView), findsNothing);
  });

  testWidgets('短横屏和窄屏大字仍能查看批准编号和撤回按钮', (t) async {
    windows = [_window('pending')];
    await open(t, size: const Size(320, 510), scale: 1.65);
    await choose(t);
    await emit(
      'snapshot',
      info: windows.first,
      extra: {'writable': false, 'screen': ''},
    );
    await t.pumpAndSettle();
    expect(find.textContaining('1234abcd'), findsWidgets);
    t.view.physicalSize = const Size(720, 230);
    await t.pumpAndSettle();
    await tap(t, find.text('撤回申请'));
    expect(find.text('确认撤回'), findsWidgets);
    expect(t.takeException(), isNull);
    expect(sent('close'), isEmpty);
  });

  testWidgets('本机终端也拒绝带电脑凭据的同附件事件', (t) async {
    await t.pumpWidget(
      MaterialApp(
        home: TerminalPage(sessionId: 'local', local: true, onSession: (_) {}),
      ),
    );
    await t.pumpAndSettle();
    await choose(t);
    await emit('snapshot', extra: {'desktopScope': 'foreign'});
    await t.pump();
    expect(find.byType(TerminalView), findsNothing);
    await emit('snapshot');
    await t.pumpAndSettle();
    expect(view(t).readOnly, isFalse);
    expect(
      sent('attach').single.arguments.containsKey('desktopScope'),
      isFalse,
    );
  });

  testWidgets('未收到 attach 回执就切到后台，只分离一次，旧快照与旧失败都不污染下一次接入', (t) async {
    await open(t);
    waitAttach = Completer<void>();
    await choose(t);
    final old = connection;
    final previous = waitAttach!;
    waitAttach = null;
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    expect(sent('suspend').single.arguments['attachment'], old['attachment']);
    await tap(t, find.text('刷新列表'));
    final current = await attach(t);
    failAttach = true;
    previous.complete();
    await emit('snapshot', target: old, extra: {'screen': '旧画面'});
    await t.pumpAndSettle();
    expect(view(t).terminal, same(current));
    expect(current.buffer.getText(), isNot(contains('旧画面')));
    expect(sent('attach'), hasLength(2));
    expect(sent('suspend'), hasLength(1));
    envelope();
  });

  testWidgets('退出动画期间收到创建回执，不得接入或主动结束进程', (t) async {
    windows = [];
    await t.pumpWidget(
      MaterialApp(
        home: Builder(
          builder: (context) => TextButton(
            onPressed: () => Navigator.push(
              context,
              MaterialPageRoute<void>(builder: (_) => page()),
            ),
            child: const Text('入口'),
          ),
        ),
      ),
    );
    await tap(t, find.text('入口'));
    waitCreate = Completer<void>();
    await tap(t, find.text('申请新终端'), settle: false);
    await t.binding.handlePopRoute();
    waitCreate!.complete();
    await t.pumpAndSettle();
    expect(find.text('入口'), findsOneWidget);
    expect(sent('attach'), isEmpty);
    expect(sent('close'), isEmpty);
    expect(sent('dispose'), hasLength(1));
    envelope();
  });

  testWidgets('丢失控制权后普通状态不可提升权限，重新连接只按用户指令核对清单后接入', (t) async {
    await open(t, size: const Size(320, 520), scale: 1.8);
    final old = await attach(t);
    await emit('state', extra: {'writable': false});
    await t.pump();
    await emit('state');
    await t.pump();
    expect(view(t).readOnly, isTrue);
    old.textInput('旧按键');
    expect(sent('write'), isEmpty);
    await tap(t, find.byTooltip('终端选项'));
    await tap(t, find.text('重新连接'), settle: false);
    await t.pump(const Duration(milliseconds: 400));
    expect(sent('terminals'), hasLength(3));
    expect(sent('attach'), hasLength(2));
    await emit('snapshot');
    await t.pumpAndSettle();
    expect(view(t).readOnly, isFalse);
    t.view.physicalSize = const Size(670, 205);
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    envelope();
  });

  testWidgets('失效主机不请求，不接入，不显示创建按钮', (t) async {
    online = false;
    await open(t);
    expect(find.text('电脑连接已失效'), findsOneWidget);
    expect(find.text('申请新终端'), findsNothing);
    expect(sent('attach'), isEmpty);
    expect(sent('terminals'), isEmpty);
    expect(sent('create'), isEmpty);
  });

  testWidgets('电脑发来的空显示批次也须回执，丢失回执不能自动重发或继续写入', (t) async {
    await open(t);
    final terminal = await attach(t);
    await emit('output', extra: {'displaySequence': 11, 'data': ''});
    await t.pump();
    expect(sent('displayConsumed').single.arguments['displaySequence'], 11);
    failAck = true;
    await emit('output', extra: {'displaySequence': 12, 'data': '最后一段'});
    await t.pumpAndSettle();
    terminal.textInput('不会重发');
    expect(sent('displayConsumed'), hasLength(2));
    expect(sent('write'), isEmpty);
    expect(sent('suspend'), hasLength(1));
    expect(find.text('刷新列表'), findsOneWidget);
    expect(sent('attach'), hasLength(1));
  });

  testWidgets('等待批准也可回列表手动选择别的终端，旧申请不取消，迟到的批准不抢占', (t) async {
    windows = [_window('pending'), _window('running', _other)];
    await open(t);
    await choose(t);
    await emit(
      'snapshot',
      info: windows.first,
      extra: {'writable': false, 'screen': ''},
    );
    await t.pumpAndSettle();
    final pending = connection;
    await tap(t, find.text('查看其他终端'));
    expect(
      sent('suspend').single.arguments['attachment'],
      pending['attachment'],
    );
    expect(sent('close'), isEmpty);
    expect(sent('attach'), hasLength(1));
    final current = await attach(t, _other);
    await emit('snapshot', target: pending, extra: {'screen': '原申请'});
    await t.pump();
    expect(current.buffer.getText(), isNot(contains('原申请')));
    expect(view(t).terminal, same(current));
    envelope();
  });

  testWidgets('父页报告旧电脑失效后，不能凭一次就绪重绘恢复旧画面或输入', (t) async {
    await open(t);
    final old = await attach(t);
    await tap(t, find.byTooltip('显示键盘'), settle: false);
    online = false;
    await t.pumpWidget(MaterialApp(home: page()));
    await t.pumpAndSettle();
    expect(find.text('电脑连接已失效'), findsOneWidget);
    expect(t.testTextInput.isVisible, isFalse);
    online = true;
    await t.pumpWidget(MaterialApp(home: page()));
    await t.pumpAndSettle();
    old.textInput('旧输入');
    expect(sent('write'), isEmpty);
    expect(find.byType(TerminalView), findsNothing);
    expect(sent('attach'), hasLength(1));
  });

  testWidgets('页面在非活动时创建不读列表，回到前台后等待手动刷新', (t) async {
    // paused 时 Flutter 不构建路由，用同样尚未恢复、仍允许绘帧的 inactive 场景。
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    addTearDown(
      () => t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed),
    );
    await t.pumpWidget(MaterialApp(home: page()));
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    expect(sent('terminals'), isEmpty);
    expect(find.textContaining('正在读取'), findsNothing);
    await tap(t, find.text('刷新列表'));
    expect(sent('terminals'), hasLength(1));
    expect(sent('attach'), isEmpty);
  });
}
