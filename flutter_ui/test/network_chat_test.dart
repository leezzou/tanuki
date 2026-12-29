// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:tanuki_ui/tools/tools.dart' show TerminalPage;
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

Wire _panel({
  String id = 'oak',
  String session = 'one',
  String task = '',
  String phase = 'online',
  String ticket = 'first',
  String draft = '',
  int seq = 0,
  List<Wire> events = const [],
  bool running = false,
  Wire approval = const {},
  bool uncertain = false,
}) => {
  'id': id,
  'name': id == 'oak' ? '书房' : '客厅',
  'platform': 'linux',
  'cwd': '/test/$id',
  'ticket': ticket,
  'phase': phase,
  'problem': '',
  'task': task,
  'seq': seq,
  'session': session,
  'agent': session.isEmpty ? '' : 'CODEX',
  'model': session.isEmpty ? '' : 'test-model',
  'loaded': true,
  'busy': false,
  'active': running,
  'approval': approval,
  'draft': draft,
  'uncertain': uncertain,
  'error': uncertain ? '发送结果未确认' : '',
  'status': running ? (approval.isEmpty ? 'running' : 'waiting') : 'idle',
  'tools': [
    {'id': 'CODEX', 'name': 'Codex', 'version': '0.180.0', 'available': true},
    {'id': 'PI', 'name': 'Pi', 'version': '', 'available': false},
  ],
  'permissions': ['chat'],
  'messages': {'latest': true, 'older': false, 'events': events, 'seq': seq},
};

void main() {
  final calls = <(String, Wire)>[];
  late ChatModel chat;
  Future<void> show(
    WidgetTester t,
    Wire frame, {
    Size size = const Size(390, 860),
  }) async {
    calls.clear();
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (m, p) async {
        calls.add((m, p));
      },
    );
    chat.apply({
      'id': 'phone-session',
      'agent': 'DSH',
      'online': true,
      'live': true,
      'sessions': [
        {'id': 'phone-session', 'title': '手机原对话'},
      ],
      'hosts': [
        {
          'id': 'phone',
          'kind': 'phone',
          'token': 'phone-ticket',
          'name': '本机',
          'online': true,
        },
        {
          'id': 'oak',
          'anchor': 'oak-pair',
          'platform': 'linux',
          'phase': 'online',
          'kind': 'desktop',
          'name': '书房',
          'token': 'computer-ticket',
          'online': true,
          'current': true,
          'agents': [
            {
              'id': 'CODEX',
              'name': 'Codex',
              'sessions': [
                {'id': 'one', 'title': '第一条', 'agentId': 'CODEX', 'updated': 2},
                {
                  'id': 'two',
                  'title': '第二条',
                  'agentId': 'CODEX',
                  'updated': 3,
                  'unread': true,
                },
              ],
            },
          ],
        },
      ],
      'desktop': frame,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pump();
    await t.pump(const Duration(milliseconds: 350));
  }

  Iterable<Wire> sent(String op) => calls
      .where((e) => e.$1 == 'desktop' && e.$2['op'] == op)
      .map((e) => e.$2);
  testWidgets('电脑端新建只列出电脑授权的助手，不走手机的渠道或 DSH', (t) async {
    await show(t, _panel(session: ''));
    expect(find.text('选择助手'), findsOneWidget);
    expect(find.text('/test/oak'), findsOneWidget);
    await t.tap(find.text('Pi'));
    expect(sent('create'), isEmpty);
    await t.tap(find.text('Codex'));
    expect(sent('create').single, containsPair('program', 'CODEX'));
    expect(sent('create').single, containsPair('id', 'oak'));
    expect(sent('create').single, containsPair('agent', ''));
    expect(calls.any((e) => e.$1 == 'agent' || e.$1 == 'model'), isFalse);
  });
  testWidgets('电脑 Gemini 只用该机 API Key，配对文件权限不改变对话范围', (t) async {
    final page = _panel(session: '')
      ..['permissions'] = ['chat', 'files.read', 'files.write']
      ..['tools'] = [
        {
          'id': 'GEMINI',
          'name': 'Gemini CLI',
          'version': '0.74.1',
          'available': true,
        },
      ];
    await show(t, page);
    expect(find.text('0.74.1 · 仅对话 · 电脑 API Key'), findsOneWidget);
    await t.tap(find.text('Gemini CLI'));
    expect(sent('create').single, containsPair('program', 'GEMINI'));
    expect(sent('create').single, containsPair('id', 'oak'));
    expect(calls.any((e) => e.$1 == 'agent' || e.$1 == 'model'), isFalse);
  });

  testWidgets('电脑上的 Qwen 与 OpenCode 只使用这次配对的文件权限', (t) async {
    final page = _panel(session: '')
      ..['tools'] = [
        {
          'id': 'QWEN',
          'name': 'Qwen Code',
          'version': '0.32.0',
          'available': true,
        },
        {
          'id': 'OPENCODE',
          'name': 'OpenCode',
          'version': '2.6.7',
          'available': true,
        },
      ];
    await show(t, page);
    expect(find.text('0.32.0 · 仅对话'), findsOneWidget);
    expect(find.text('2.6.7 · 仅对话'), findsOneWidget);
    chat.apply({
      'desktop': {
        ...page,
        'permissions': ['chat', 'files.read'],
      },
    });
    await t.pump();
    expect(find.text('0.32.0 · 读取文件需确认'), findsOneWidget);
    expect(find.text('2.6.7 · 读取文件需确认'), findsOneWidget);
    await t.tap(find.text('OpenCode'));
    expect(sent('create').single, containsPair('program', 'OPENCODE'));
    expect(sent('create').single, containsPair('id', 'oak'));
  });

  testWidgets('Qwen 文件引用先在手机提醒并保留草稿，普通 @ 可转义发送', (t) async {
    await show(t, _panel()..['agent'] = 'QWEN');
    for (final text in [' @demo.txt', '  /help', '!ls']) {
      await t.enterText(find.byType(TextField), text);
      await t.pump();
      await t.tap(find.byTooltip('发送消息'));
      await t.pump();
      expect(sent('send'), isEmpty);
      expect(find.text(text), findsOneWidget);
    }
    await t.enterText(find.byType(TextField), r'问候 \@demo');
    await t.pump();
    await t.tap(find.byTooltip('发送消息'));
    expect(sent('send').single, containsPair('text', r'问候 \@demo'));
    expect(sent('send').single, containsPair('agent', 'QWEN'));
  });

  testWidgets('发送只使用原电脑和序号，双击、切换及迟到的事件不能重投', (t) async {
    final page = _panel();
    await show(t, page);
    await t.enterText(find.byType(TextField), 'check-a');
    await t.pump();
    expect(sent('draft').last['text'], 'check-a');
    await t.tap(find.byTooltip('发送消息'));
    await t.tap(find.byTooltip('发送消息'));
    expect(sent('send').single, {
      'op': 'send',
      'id': 'oak',
      'agent': 'CODEX',
      'session': 'one',
      'text': 'check-a',
      'ticket': 'first',
      'task': '',
      'seq': 0,
    });
    chat.apply({
      'hosts': [
        {
          ...chat.rows('hosts').last,
          'id': 'ash',
          'anchor': 'ash-pair',
          'name': '客厅',
        },
      ],
      'desktop': _panel(id: 'ash', ticket: 'later', draft: 'check-b'),
    });
    await t.pump();
    expect(find.text('check-a'), findsNothing);
    expect(find.text('check-b'), findsOneWidget);
    expect(await chat.desktopAction(page, 'send', {'text': 'late'}), isFalse);
    expect(sent('send'), hasLength(1));
    expect(calls.where((e) => e.$1 == 'send'), isEmpty);
  });
  testWidgets('未确认的投递只能先核对，恢复时既不自动发送也不误清空草稿', (t) async {
    await show(t, _panel(uncertain: true, draft: 'waiting'));
    expect(find.byTooltip('发送消息'), findsNothing);
    await t.tap(find.text('我已核对记录，保留草稿'));
    expect(sent('acknowledge'), hasLength(1));
    chat.apply({'desktop': _panel(ticket: 'second', draft: 'waiting')});
    await t.pump();
    expect(find.text('waiting'), findsOneWidget);
    expect(sent('send'), isEmpty);
  });
  testWidgets('审批严格归属当前任务，历史里的同名提示不能再点击', (t) async {
    final events = <Wire>[
      {'type': 'user', 'text': '检查项目', 'task': 'task-1', 'seq': 1, 'id': 'e1'},
      {
        'type': 'approval',
        'text': '历史提示',
        'task': 'task-1',
        'seq': 2,
        'id': 'e2',
      },
    ];
    final card = _panel(
      task: 'task-1',
      seq: 2,
      running: true,
      events: events,
      approval: {
        'id': 'permission-1',
        'title': '允许写入一个文件？',
        'detail': '/test/oak/newfile',
      },
    );
    await show(t, card);
    expect(find.text('检查项目'), findsOneWidget);
    expect(find.text('/test/oak/newfile'), findsOneWidget);
    await t.tap(find.text('仅允许这次'));
    expect(sent('approve').single['task'], 'task-1');
    expect(sent('approve').single['approval'], 'permission-1');
    chat.apply({'desktop': _panel(task: 'task-1', seq: 2, events: events)});
    await t.pump();
    expect(find.text('仅允许这次'), findsNothing);
    expect(sent('read'), hasLength(1));
  });
  testWidgets('找回电脑只传原连接的票据，过时按钮不能打开另一台电脑', (t) async {
    final page = _panel(phase: 'offline')..['connectMs'] = 41;
    await show(t, page);
    expect(find.textContaining('上次核验'), findsNothing);
    final action = find.widgetWithText(OutlinedButton, '电脑换了网络？');
    final oldTap = t.widget<OutlinedButton>(action).onPressed!;
    await t.tap(action);
    await t.pump();
    expect(sent('recover').single, containsPair('ticket', 'first'));
    expect(sent('recover').single, containsPair('id', 'oak'));
    expect(sent('recover').single, isNot(contains('address')));
    expect(sent('resume'), isEmpty);
    expect(sent('send'), isEmpty);
    expect(calls.any((e) => e.$1 == 'hosts'), isFalse);
    chat.apply({'desktop': _panel(id: 'pine', phase: 'paused', ticket: 'new')});
    await t.pump();
    oldTap();
    await t.pump();
    expect(sent('recover'), hasLength(1));
    await t.tap(action);
    expect(sent('recover').last['id'], 'pine');
    expect(sent('recover').last['ticket'], 'new');
  });

  testWidgets('显示已核验电脑的时延，正在重连及异常值不显示上次读数', (t) async {
    await show(t, _panel(session: '')..['connectMs'] = 37);
    expect(find.textContaining('上次核验 37 ms'), findsOneWidget);
    for (final phase in ['connecting', 'offline', 'blocked']) {
      chat.apply({
        'desktop': _panel(session: '', phase: phase)..['connectMs'] = 37,
      });
      await t.pump();
      expect(find.textContaining('上次核验'), findsNothing);
      expect(
        find.text('电脑换了网络？'),
        phase == 'connecting' ? findsNothing : findsOneWidget,
      );
    }
    for (final invalid in [null, -1, 'unknown']) {
      chat.apply({'desktop': _panel(session: '')..['connectMs'] = invalid});
      await t.pump();
      expect(find.textContaining('上次核验'), findsNothing);
    }
    chat.apply({'desktop': _panel(session: '')..['connectMs'] = 0});
    await t.pump();
    expect(find.textContaining('上次核验 <1 ms'), findsOneWidget);
  });

  testWidgets('窄屏和大号文字能显式重连，离线没有投递按钮', (t) async {
    await show(t, _panel(phase: 'offline'), size: const Size(320, 538));
    t.platformDispatcher.textScaleFactorTestValue = 1.6;
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    await t.pump();
    expect(find.byTooltip('发送消息'), findsNothing);
    await t.ensureVisible(find.text('重新连接'));
    await t.tap(find.text('重新连接'));
    expect(sent('resume').single['ticket'], 'first');
    expect(sent('send'), isEmpty);
    expect(t.takeException(), isNull);
  });
  testWidgets('侧栏在同一台电脑切换会话，不穿透到手机对话', (t) async {
    await show(t, _panel(), size: const Size(1070, 864));
    expect(find.text('第二条'), findsOneWidget);
    expect(find.text('手机原对话'), findsNothing);
    await t.tap(find.text('第二条'));
    final selection = sent('select').single;
    expect(selection['session'], 'one');
    expect(selection['target'], 'two');
    expect(selection['id'], 'oak');
    expect(t.takeException(), isNull);
  });
  testWidgets('电脑任务的临时状态随本轮推进移除，权限记录留在原位', (t) async {
    final events = <Wire>[];
    void add(String type, String text, [String task = 'task-A']) {
      final i = events.length + 1;
      events.add({
        'id': 'event-$i',
        'seq': i,
        'task': task,
        'type': type,
        'text': text,
      });
    }

    Wire frame({String task = 'task-A', bool running = true}) => _panel(
      task: task,
      running: running,
      events: List<Wire>.of(events),
      seq: events.length,
    );
    add('user', '试一下');
    add('progress', '正在处理');
    add('progress', '正在重试');
    await show(t, frame());
    expect(find.text('正在重试'), findsOneWidget);
    expect(find.text('正在处理'), findsNothing);
    add('progress', '已拒绝超出授权范围的请求');
    add('delta', '第一段');
    add('progress', '正在处理');
    add('delta', '第二段');
    add('complete', '');
    chat.apply({'desktop': frame(running: false)});
    await t.pump();
    await t.pump(const Duration(milliseconds: 600));
    expect(find.text('正在重试'), findsNothing);
    expect(find.text('正在处理'), findsNothing);
    expect(find.text('已拒绝超出授权范围的请求'), findsOneWidget);
    expect(find.textContaining('第一段第二段', findRichText: true), findsWidgets);
    add('user', '再试一下', 'task-B');
    add('progress', '正在重试', 'task-B');
    chat.apply({'desktop': frame(task: 'task-B')});
    await t.pump();
    await t.pump(const Duration(milliseconds: 600));
    expect(find.text('正在重试'), findsOneWidget);
    chat.apply({'desktop': frame(task: 'task-B', running: false)});
    await t.pump();
    await t.pump(const Duration(milliseconds: 600));
    expect(find.text('正在重试'), findsNothing);
    expect(t.takeException(), isNull);
  });
  testWidgets('同任务的增量回复连续渲染，并在停止前核对任务编号', (t) async {
    final before = _panel(
      task: 'task-A',
      running: true,
      seq: 3,
      events: [
        {
          'id': 'e1',
          'seq': 1,
          'task': 'task-A',
          'type': 'user',
          'text': '看看工程',
        },
        {'id': 'e2', 'seq': 2, 'task': 'task-A', 'type': 'delta', 'text': '走读'},
        {'id': 'e3', 'seq': 3, 'task': 'task-A', 'type': 'delta', 'text': '完成'},
      ],
    );
    await show(t, before);
    expect(find.textContaining('走读完成', findRichText: true), findsWidgets);
    await t.tap(find.byTooltip('停止任务'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    chat.apply({'desktop': _panel(task: 'task-B', seq: 4, running: true)});
    await t.pump();
    await t.tap(find.text('停止任务'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    expect(sent('cancel'), isEmpty);
    expect(t.takeException(), isNull);
  });
  testWidgets('持续输出时可停止同一个任务，不要求事件页已经追平', (t) async {
    final panel = {
      ..._panel(task: 'inflight', seq: 2, running: true),
      'loaded': false,
    };
    await show(t, panel);
    await t.tap(find.byTooltip('停止任务'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    chat.apply({
      'desktop': {...panel, 'seq': 4},
    });
    await t.pump();
    await t.tap(find.text('停止任务'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    expect(sent('cancel').single, containsPair('task', 'inflight'));
    expect(sent('send'), isEmpty);
  });
  testWidgets('连接电脑时仍能从侧栏更新手机应用', (t) async {
    await show(t, _panel());
    chat.apply({'appUpdateVersion': '0.8.9'});
    chat.openDrawer();
    await t.pump();
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    await t.tap(find.text('豆芽 0.8.9 可更新'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    expect(calls.where((e) => e.$1 == 'appUpdate'), hasLength(1));
    expect(sent('send'), isEmpty);
  });
  testWidgets('电脑端结束后未发的草稿能取回，另开对话不转发', (t) async {
    await show(t, {..._panel(draft: '留给自己的草稿'), 'ended': true, 'closed': true});
    expect(
      find.byWidgetPredicate((w) => w is SelectableText && w.data == '留给自己的草稿'),
      findsOneWidget,
    );
    await t.tap(find.text('对话已结束，另开对话'));
    expect(sent('new').single, containsPair('session', 'one'));
    expect(sent('send'), isEmpty);
  });

  Wire earlier(Wire frame) => {
    ...frame,
    'messages': {
      'latest': false,
      'older': false,
      'first': 1,
      'seq': frame['seq'],
      'events': [
        {'type': 'user', 'id': 'e1', 'task': 'prev', 'seq': 1, 'text': '之前的任务'},
      ],
    },
  };
  Wire request({String detail = 'data/a', String id = 'ask-1'}) => {
    ..._panel(
      task: 'now',
      seq: 6,
      running: true,
      approval: {'id': id, 'title': '允许本次文件修改？', 'detail': detail},
    ),
    'title': '检查报表',
  };
  Wire ended(String text) => {
    ..._panel(task: 'now', seq: 5, draft: text),
    'ended': true,
    'closed': true,
    'title': '检查报表',
  };
  Future<void> tap(WidgetTester t, Finder where) async {
    await t.ensureVisible(where.last);
    await t.pump();
    await t.tap(where.last);
    await t.pump();
    await t.pump(const Duration(milliseconds: 400));
  }

  Future<void> next(WidgetTester t, Wire page) async {
    chat.apply({'desktop': page});
    await t.pump();
    await t.pump(const Duration(milliseconds: 400));
  }

  Wire permissionFrame({
    String ticket = 'first',
    bool terminal = false,
    bool temporary = false,
  }) => {
    ..._panel(ticket: ticket),
    'terminalCode': '0ab983de',
    'terminal': terminal,
    'terminalTemporary': temporary,
  };

  testWidgets('原配对仅对话，按本机编号临时授权，重连后可申请，停用后收回入口', (t) async {
    await show(
      t,
      permissionFrame()..['connectMs'] = 18,
      size: const Size(320, 536),
    );
    await tap(t, find.byTooltip('对话操作'));
    expect(find.text('电脑终端'), findsNothing);
    await tap(t, find.text('连接与权限'));
    expect(find.text('0ab983de'), findsOneWidget);
    expect(find.textContaining('上次核验 18 ms'), findsOneWidget);
    expect(find.text('打开电脑终端'), findsNothing);
    await tap(t, find.text('刷新电脑能力'));
    expect(sent('refresh').single['ticket'], 'first');
    expect(sent('refresh').single['id'], 'oak');
    await next(t, _panel(phase: 'connecting', ticket: 'connecting'));
    expect(find.text('正在刷新电脑能力…'), findsOneWidget);
    expect(find.textContaining('上次核验'), findsNothing);
    expect(find.text('0ab983de'), findsNothing);
    final approved = permissionFrame(
      ticket: 'verified',
      temporary: true,
      terminal: true,
    );
    await next(t, approved);
    expect(find.text('临时允许申请终端'), findsOneWidget);
    expect(find.text('打开电脑终端'), findsOneWidget);
    await tap(t, find.text('刷新电脑能力'));
    expect(sent('refresh').last['ticket'], 'verified');
    await next(t, permissionFrame(ticket: 'after'));
    expect(find.text('终端许可已失效'), findsOneWidget);
    expect(find.text('打开电脑终端'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await tap(t, find.byTooltip('对话操作'));
    expect(find.text('电脑终端'), findsNothing);
  });

  testWidgets('当前连接具备临时或原配对许可时显示终端，只有单个标志时不显示', (t) async {
    await show(t, permissionFrame(terminal: true, temporary: true));
    for (final (frame, allowed) in [
      (permissionFrame(terminal: true, temporary: true), true),
      (permissionFrame(terminal: true), false),
      (permissionFrame(temporary: true), false),
      (
        {
          ...permissionFrame(terminal: true),
          'permissions': ['chat', 'terminal'],
        },
        true,
      ),
      (
        {
          ...permissionFrame(),
          'permissions': ['chat', 'terminal'],
        },
        false,
      ),
    ]) {
      await next(t, frame);
      await tap(t, find.byTooltip('对话操作'));
      expect(find.text('电脑终端'), allowed ? findsOneWidget : findsNothing);
      await t.binding.handlePopRoute();
      await t.pumpAndSettle();
    }
  });

  testWidgets('刷新重连后直接打开电脑终端仅使用新票据', (t) async {
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const tools = MethodChannel('tanuki/tools');
    const events = MethodChannel('tanuki/tools/events');
    final ops = <String>[];
    messenger.setMockMethodCallHandler(tools, (call) async {
      ops.add(call.method);
      return [];
    });
    messenger.setMockMethodCallHandler(events, (_) async => null);
    addTearDown(() {
      messenger.setMockMethodCallHandler(tools, null);
      messenger.setMockMethodCallHandler(events, null);
    });
    await show(t, permissionFrame());
    await tap(t, find.byTooltip('对话操作'));
    await tap(t, find.text('连接与权限'));
    await tap(t, find.text('刷新电脑能力'));
    await next(t, _panel(phase: 'connecting', ticket: 'waiting'));
    await next(
      t,
      permissionFrame(ticket: 'new-ticket', terminal: true, temporary: true),
    );
    await tap(t, find.text('打开电脑终端'));
    await t.pumpAndSettle();
    expect(
      t.widget<TerminalPage>(find.byType(TerminalPage)).desktopScope,
      'new-ticket',
    );
    expect(ops, ['terminals']);
    await next(
      t,
      permissionFrame(ticket: 'renewed', terminal: true, temporary: true),
    );
    expect(find.text('电脑连接已失效'), findsOneWidget);
    expect(ops.where((op) => op == 'terminals'), hasLength(1));
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
  });

  testWidgets('切换电脑后隐藏编号且不转发先前的刷新操作', (t) async {
    await show(t, permissionFrame());
    await tap(t, find.byTooltip('对话操作'));
    await tap(t, find.text('连接与权限'));
    final stale = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '刷新电脑能力'))
        .onPressed!;
    await next(t, {
      ...permissionFrame(terminal: true, temporary: true),
      'id': 'pine',
      'ticket': 'other',
      'terminalCode': 'ffeedd00',
    });
    expect(find.text('0ab983de'), findsNothing);
    expect(find.text('ffeedd00'), findsNothing);
    expect(find.text('刷新电脑能力'), findsNothing);
    expect(find.text('打开电脑终端'), findsNothing);
    stale();
    await t.pump();
    expect(sent('refresh'), isEmpty);
  });

  testWidgets('查看较早记录时不能发送、结束或标已读，显式回最新后保留原草稿', (t) async {
    final latest = _panel(
      task: 'now',
      seq: 5,
      draft: '保留草稿',
      events: [
        {'type': 'user', 'id': 'e5', 'seq': 5, 'task': 'now', 'text': '当前提问'},
      ],
    );
    await show(t, earlier(latest));
    expect(find.text('之前的任务'), findsOneWidget);
    expect(find.byTooltip('发送消息'), findsNothing);
    expect(find.byType(TextField), findsNothing);
    await tap(t, find.byTooltip('对话操作'));
    expect(find.text('结束对话'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await tap(t, find.text('回到最新'));
    expect(sent('newest').single, containsPair('task', 'now'));
    expect(sent('read'), isEmpty);
    expect(sent('draft'), isEmpty);
    expect(sent('send'), isEmpty);
    expect(find.byTooltip('发送消息'), findsNothing);
    await next(t, latest);
    expect(find.text('保留草稿'), findsOneWidget);
    expect(sent('read'), hasLength(1));
    await t.tap(find.byTooltip('发送消息'));
    expect(sent('send').single['text'], '保留草稿');
  });
  testWidgets('旧页不展示当前审批，旧回调不能同意或拒绝。没有正文的旧页也能返回', (t) async {
    final current = request();
    await show(t, current);
    final allow = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '仅允许这次'))
        .onPressed!;
    final deny = t
        .widget<OutlinedButton>(find.widgetWithText(OutlinedButton, '拒绝'))
        .onPressed!;
    final previous = earlier(current);
    await next(t, previous);
    expect(find.text('仅允许这次'), findsNothing);
    expect(find.text('拒绝'), findsNothing);
    expect(find.text('允许本次文件修改？'), findsNothing);
    allow();
    await t.pump();
    deny();
    await t.pump();
    expect(sent('approve'), isEmpty);
    expect(sent('deny'), isEmpty);
    await next(t, {
      ...earlier(_panel(seq: 6)),
      'messages': {'latest': false, 'events': []},
    });
    await tap(t, find.text('回到最新'));
    expect(sent('newest'), hasLength(1));
  });
  testWidgets('用户确认结束前被切回旧记录，不能提交关闭。旧发送按钮也失效', (t) async {
    final current = _panel(draft: '继续');
    await show(t, current);
    final action = t
        .widget<IconButton>(
          find.byWidgetPredicate(
            (widget) => widget is IconButton && widget.tooltip == '发送消息',
          ),
        )
        .onPressed!;
    await tap(t, find.byTooltip('对话操作'));
    await tap(t, find.text('结束对话'));
    expect(find.textContaining('保留草稿'), findsWidgets);
    expect(find.textContaining('清除草稿'), findsWidgets);
    await next(t, earlier(current));
    await tap(t, find.text('结束对话'));
    action();
    await t.pump();
    expect(sent('send'), isEmpty);
    expect(sent('close'), isEmpty);
    expect(sent('discardDraft'), isEmpty);
  });
  testWidgets('正常结束对话时说明草稿去向，不自动丢弃、不转发草稿', (t) async {
    await show(t, _panel());
    await t.enterText(find.byType(TextField), '草稿未送达电脑');
    await t.pump();
    await tap(t, find.byTooltip('对话操作'));
    await tap(t, find.text('结束对话'));
    expect(find.textContaining('保留草稿'), findsWidgets);
    await tap(t, find.text('结束对话'));
    expect(sent('close').single['session'], 'one');
    expect(sent('discardDraft'), isEmpty);
    expect(sent('send'), isEmpty);
  });
  testWidgets('长审批在窄屏先看会话和明细，操作在末尾，提交时仍用原审批号', (t) async {
    final details = List.generate(
      36,
      (i) => 'update reports/export-$i.csv',
    ).join('\n');
    await show(t, request(detail: details), size: const Size(320, 536));
    t.platformDispatcher.textScaleFactorTestValue = 1.55;
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    await t.pump();
    expect(find.text('仅允许这次'), findsNothing);
    await tap(t, find.text('查看审批详情'));
    expect(find.textContaining('检查报表'), findsWidgets);
    expect(find.textContaining('书房'), findsWidgets);
    expect(find.textContaining('允许本次文件修改'), findsWidgets);
    expect(find.text(details), findsWidgets);
    expect(find.text('仅允许这次').hitTestable(), findsNothing);
    t.view.physicalSize = const Size(690, 265);
    await t.pump();
    await t.ensureVisible(find.text('仅允许这次'));
    await t.pump();
    expect(find.textContaining('检查报表').hitTestable(), findsWidgets);
    expect(find.text('仅允许这次').hitTestable(), findsOneWidget);
    await tap(t, find.text('仅允许这次'));
    expect(sent('approve').single, containsPair('approval', 'ask-1'));
    expect(sent('approve').single, containsPair('task', 'now'));
    expect(sent('deny'), isEmpty);
    expect(t.takeException(), isNull);
  });
  testWidgets('审批详情打开后请求变化，不能沿用旧许可，也不展示旧文件名', (t) async {
    final detail = 'update docs/a\nupdate docs/b';
    await show(t, request(detail: detail));
    await tap(t, find.text('查看审批详情'));
    final old = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '仅允许这次'))
        .onPressed!;
    await next(t, request(detail: 'new', id: 'ask-2'));
    expect(find.text(detail), findsNothing);
    expect(find.text('仅允许这次'), findsNothing);
    expect(find.textContaining('请求已变化'), findsOneWidget);
    old();
    await t.pump();
    expect(sent('approve'), isEmpty);
    expect(sent('deny'), isEmpty);
  });
  testWidgets('过期审批回调不能批准改过内容的同名请求', (t) async {
    await show(t, request(detail: 'data-a'));
    final old = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '仅允许这次'))
        .onPressed!;
    chat.apply({'desktop': request(detail: 'data-b')});
    old();
    await t.pump();
    expect(sent('approve'), isEmpty);
    await t.tap(find.text('拒绝'));
    expect(sent('deny').single['approval'], 'ask-1');
  });
  testWidgets('结束后清除仅提交原样草稿，等待宿主新帧才移除展示', (t) async {
    const text = '  第一行\n第二行  ';
    await show(t, ended(text));
    await tap(t, find.text('清除草稿'));
    await tap(t, find.text('取消'));
    expect(sent('discardDraft'), isEmpty);
    await tap(t, find.text('清除草稿'));
    await tap(t, find.text('确认清除'));
    expect(sent('discardDraft').single, {
      'op': 'discardDraft',
      'text': text,
      'id': 'oak',
      'task': 'now',
      'seq': 5,
      'ticket': 'first',
      'session': 'one',
      'agent': 'CODEX',
    });
    expect(find.text(text), findsOneWidget);
    await next(t, ended(''));
    expect(find.text(text), findsNothing);
    expect(find.text('清除草稿'), findsNothing);
    expect(sent('draft'), isEmpty);
    expect(sent('send'), isEmpty);
  });
  testWidgets('全空白草稿也能清除，旧页和未确认投递时不能清除', (t) async {
    const spaces = '  \n ';
    await show(t, earlier(ended(spaces)));
    expect(find.text('清除草稿'), findsNothing);
    await next(t, {...ended(spaces), 'uncertain': true});
    await tap(t, find.text('回到最新'));
    expect(find.text('清除草稿'), findsNothing);
    await next(t, ended(spaces));
    expect(find.textContaining('仅含空白'), findsOneWidget);
    await tap(t, find.text('清除草稿'));
    await tap(t, find.text('确认清除'));
    expect(sent('discardDraft').single['text'], spaces);
  });
  testWidgets('清除确认期间改稿、换页、离线、开始任务或切换电脑，旧确认必须失效', (t) async {
    final original = ended('不能清除');
    await show(t, original);
    for (final stale in [
      ended('已经修改'),
      earlier(original),
      {...original, 'phase': 'offline'},
      {...original, 'busy': true},
      {...original, 'active': true},
      {...original, 'uncertain': true},
      {...original, 'ended': false},
      {...original, 'task': 'new'},
      {...original, 'ticket': 'next'},
      {...original, 'session': 'other'},
      {...original, 'id': 'ash'},
    ]) {
      await tap(t, find.text('清除草稿'));
      await next(t, stale);
      if (find.text('确认清除').evaluate().isNotEmpty) {
        await tap(t, find.text('确认清除'));
      }
      await next(t, original);
      if (find.text('回到最新').evaluate().isNotEmpty) {
        await tap(t, find.text('回到最新'));
      }
      expect(sent('discardDraft'), isEmpty);
      expect(sent('draft'), isEmpty);
    }
  });

  testWidgets('同一对话的回合已变化，旧发送按钮不能发送当前草稿', (t) async {
    await show(t, _panel(task: 'one', seq: 3, draft: '保存的草稿'));
    final action = t
        .widget<IconButton>(
          find.byWidgetPredicate((w) => w is IconButton && w.tooltip == '发送消息'),
        )
        .onPressed!;
    await next(t, _panel(task: 'two', seq: 6, draft: '后来编辑的内容'));
    action();
    await t.pump();
    expect(sent('send'), isEmpty);
    await t.tap(find.byTooltip('发送消息'));
    expect(sent('send').single['text'], '后来编辑的内容');
  });
  testWidgets('审批详情待核对期间断开，或换了同一助手的对话，不能批准', (t) async {
    const details = '路径甲\n路径乙';
    final current = request(detail: details);
    await show(t, current);
    for (final result in [
      {...current, 'phase': 'offline'},
      {...current, 'ticket': 'new', 'session': 'two'},
      earlier(current),
    ]) {
      await tap(t, find.text('查看审批详情'));
      await next(t, result);
      expect(find.text('仅允许这次'), findsNothing);
      expect(find.text(details), findsNothing);
      expect(find.textContaining('请求已变化'), findsWidgets);
      await t.binding.handlePopRoute();
      await t.pumpAndSettle();
      expect(sent('approve'), isEmpty);
      expect(sent('deny'), isEmpty);
      await next(t, current);
    }
  });
  testWidgets('非主动结束的未发草稿仍然允许明确清除，返回后不能自动发送', (t) async {
    final page = {...ended('准备中的字'), 'closed': false};
    await show(t, page, size: const Size(320, 546));
    expect(find.text('无法续接这个进程，另开对话'), findsOneWidget);
    await tap(t, find.text('清除草稿'));
    await tap(t, find.text('确认清除'));
    expect(sent('discardDraft').single['text'], '准备中的字');
    expect(sent('send'), isEmpty);
  });

  testWidgets('320 宽大字单行草稿保留清除和另开入口，不为一行草稿保留三行空白', (t) async {
    await show(t, ended('待整理的草稿'), size: const Size(320, 490));
    t.platformDispatcher.textScaleFactorTestValue = 1.6;
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    await t.pumpAndSettle();
    expect(find.text('清除草稿').hitTestable(), findsOneWidget);
    final button = find.ancestor(
      of: find.text('对话已结束，另开对话'),
      matching: find.byWidgetPredicate((w) => w is FilledButton),
    );
    expect(button, findsOneWidget);
    expect(t.getBottomLeft(button).dy, lessThanOrEqualTo(490));
    expect(t.takeException(), isNull);
  });
}
