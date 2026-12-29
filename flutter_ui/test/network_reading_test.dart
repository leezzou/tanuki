// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

Wire _line(int seq, [String? text, String type = 'user']) => {
  'seq': seq,
  'id': 'event-$seq',
  'task': 'task',
  'type': type,
  'text': text ?? '记录 $seq',
  'note': '',
  'at': 1234,
};

// 同一个名字、会话号和消息序号在另一台电脑上都可能出现。
Wire _frame(
  String phase, {
  String id = 'mac',
  String name = '书房',
  String ticket = 'initial',
  String anchor = 'pair',
  String session = 'chat',
  String agent = 'CODEX',
  String cwd = '/example/book',
  List<String> permissions = const ['chat', 'files.read'],
  bool latest = true,
  bool waiting = false,
  bool duplicate = false,
  String draft = '',
  int count = 1,
  List<Wire>? lines,
}) {
  final events = lines ?? [for (var i = 1; i <= count; i++) _line(i)];
  final seq = events.lastOrNull?['seq'] as int? ?? 0;
  final item = {
    'id': session,
    'title': '同一条会话',
    'agentId': agent,
    'updated': 10,
  };
  final host = {'id': id, 'name': name, 'phase': phase, 'platform': 'darwin'};
  return {
    'hosts': [
      {
        'id': 'phone',
        'name': '本机',
        'kind': 'phone',
        'token': 'phone',
        'online': true,
      },
      {
        ...host,
        'kind': 'desktop',
        'current': true,
        'anchor': anchor,
        'token': 'owner-$ticket',
        'online': phase == 'online',
        'agents': [
          if (phase == 'online')
            {
              'id': agent,
              'name': 'Codex',
              'sessions': [
                item,
                if (duplicate) {...item},
              ],
            },
        ],
      },
    ],
    'desktop': {
      ...host,
      'ticket': ticket,
      'agent': agent,
      'model': 'test-model',
      'cwd': cwd,
      'session': session,
      'seq': seq,
      'task': 'task',
      'active': waiting,
      'loaded': true,
      'status': waiting ? 'waiting' : 'completed',
      'draft': draft,
      'permissions': permissions,
      'approval': {
        if (waiting) ...{'id': 'request', 'title': '允许读取文件？', 'detail': '示例文件'},
      },
      'messages': {
        'latest': latest,
        'seq': seq,
        'first': events.firstOrNull?['seq'] ?? 1,
        'last': seq,
        'events': events,
        'older': true,
        'trimmed': false,
      },
    },
  };
}

void main() {
  final sent = <Wire>[];
  late ChatModel chat;
  Future<void> show(WidgetTester t, Wire data) async {
    sent.clear();
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 780);
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (op, args) async {
        if (op == 'desktop') sent.add(args);
      },
    );
    chat.apply(data);
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    sent.clear();
  }

  Future<void> update(WidgetTester t, Wire frame) async {
    chat.apply(frame);
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
  }

  testWidgets('临时离线保留同一配对的当前消息，禁止读回执、投递、审批和翻页', (t) async {
    await show(t, _frame('online', waiting: true));
    expect(find.text('仅允许这次'), findsOneWidget);
    await update(t, _frame('offline', ticket: 'lost', waiting: true));
    expect(find.text('记录 1'), findsOneWidget);
    expect(find.textContaining('只读'), findsOneWidget);
    for (final s in ['仅允许这次', '待确认', '查看更早记录', '拒绝']) {
      expect(find.text(s), findsNothing);
    }
    expect(find.byType(TextField), findsNothing);
    expect(find.byTooltip('发送消息'), findsNothing);
    expect(find.byTooltip('停止任务'), findsNothing);
    expect(sent, isEmpty);
    await t.tap(find.text('重新连接'));
    expect(sent.single, containsPair('op', 'resume'));
    expect(sent.single, containsPair('ticket', 'lost'));
    await update(t, _frame('connecting', ticket: 'verify', waiting: true));
    expect(find.text('记录 1'), findsOneWidget);
    expect(find.text('重新连接'), findsNothing);
    await update(t, _frame('online', ticket: 'restored', draft: '未发草稿'));
    expect(find.text('未发草稿'), findsOneWidget);
    expect(find.text('记录 1'), findsOneWidget);
    expect(sent.where((a) => !['resume', 'read'].contains(a['op'])), isEmpty);
  });

  testWidgets('首次离线、主机或配对改变、会话和权限不符时不复用消息', (t) async {
    await show(t, _frame('offline'));
    expect(find.text('记录 1'), findsNothing);
    for (final invalid in [
      _frame('offline', id: 'other'),
      _frame('offline', anchor: 'paired-again'),
      _frame('offline', anchor: ''),
      _frame('offline', agent: 'GOOSE'),
      _frame('offline', session: 'another'),
      _frame('offline', cwd: '/example/other'),
      _frame('offline', permissions: ['chat']),
      _frame('offline', permissions: ['files.read']),
      _frame('offline')..['hosts'] = [],
      _frame('offline', count: 0),
      _frame('blocked'),
      _frame('paused'),
    ]) {
      await update(t, _frame('online'));
      expect(find.text('记录 1'), findsOneWidget);
      await update(t, _frame('offline', ticket: 'lost'));
      expect(find.text('记录 1'), findsOneWidget);
      await update(t, invalid);
      expect(find.text('记录 1'), findsNothing);
      await update(t, _frame('offline', ticket: 'lost-again'));
      expect(find.text('记录 1'), findsNothing);
    }
  });

  testWidgets('上滑阅读不会因断线换票、补齐记录或重连而跳到底部或标为已读', (t) async {
    await show(t, _frame('online', count: 45));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 850));
    await t.pumpAndSettle();
    expect(find.text('回到最新'), findsOneWidget);
    final item = find.byType(SelectableText).hitTestable().first;
    final value = t.widget<SelectableText>(item).data!;
    final at = t.getTopLeft(find.text(value)).dy;
    sent.clear();
    for (final state in [
      _frame('offline', ticket: 'lost', count: 45),
      _frame('connecting', ticket: 'verify', count: 45),
      _frame('online', ticket: 'restored', count: 45),
      _frame('online', ticket: 'restored', count: 47),
    ]) {
      await update(t, state);
      expect(find.text(value), findsOneWidget);
      expect(t.getTopLeft(find.text(value)).dy, closeTo(at, 1));
      expect(sent, isEmpty);
    }
    await t.tap(find.text('有新消息'));
    await t.pumpAndSettle();
    expect(find.text('记录 47').hitTestable(), findsOneWidget);
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('seq', 47));
    expect(sent.single, containsPair('ticket', 'restored'));
  });

  testWidgets('只消除相同事件和相同会话的重复项，不按正文去重', (t) async {
    final again = _line(1, '同一句话');
    await show(
      t,
      _frame(
        'online',
        duplicate: true,
        lines: [
          again,
          {...again},
          _line(2, '同一句话'),
          _line(3, '第', 'delta'),
          _line(3, '第', 'delta'),
          _line(4, '二段', 'delta'),
        ],
      ),
    );
    expect(find.text('同一句话'), findsNWidgets(2));
    expect(find.textContaining('第第二段', findRichText: true), findsNothing);
    expect(find.textContaining('第二段', findRichText: true), findsWidgets);
    await t.tap(find.byTooltip('对话列表'));
    await t.pumpAndSettle();
    expect(find.text('同一条会话'), findsOneWidget);
  });

  testWidgets('多行草稿收起和断线期间积累的消息不应挪动阅读行', (t) async {
    const draft = '第一行\n第二行\n第三行\n第四行';
    await show(t, _frame('online', count: 64, draft: draft));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 1140));
    await t.pumpAndSettle();
    final visible = find.byType(SelectableText).hitTestable();
    final value = t.widget<SelectableText>(visible.at(2)).data!;
    final at = t.getTopLeft(find.text(value)).dy;
    sent.clear();
    for (final frame in [
      _frame('offline', ticket: 'lost', count: 64, draft: draft),
      _frame('online', ticket: 'back', count: 64, draft: draft),
      _frame('online', ticket: 'back', count: 84, draft: draft),
    ]) {
      await update(t, frame);
      expect(find.text(value), findsOneWidget);
      expect(t.getTopLeft(find.text(value)).dy, closeTo(at, 1));
      expect(sent, isEmpty);
    }
    await t.tap(find.text('有新消息'));
    await t.pumpAndSettle();
    expect(find.text('记录 84').hitTestable(), findsOneWidget);
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('seq', 84));
  });

  testWidgets('同名电脑分别标明当前设备，离线侧栏不误报清空，失效按钮不能重连新设备', (t) async {
    Wire pair(String phase, {bool second = false}) {
      final frame = _frame(
        phase,
        id: second ? 'mac2' : 'mac',
        ticket: '$phase-$second',
        anchor: second ? 'pair-B' : 'pair-A',
        lines: [_line(1, second ? '另一台电脑的对话' : '这台电脑的对话')],
      );
      final hosts = frame['hosts'] as List;
      hosts.insert(second ? 1 : 2, {
        'id': second ? 'mac' : 'mac2',
        'anchor': second ? 'pair-A' : 'pair-B',
        'name': '书房',
        'platform': 'darwin',
        'kind': 'desktop',
        'current': false,
        'token': 'neighbour',
        'online': true,
        'phase': 'online',
      });
      return frame;
    }

    await show(t, pair('online'));
    expect(find.text('Mac 1 · 书房'), findsOneWidget);
    await update(t, pair('offline'));
    final stale = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '重新连接'))
        .onPressed!;
    await t.tap(find.byTooltip('对话列表'));
    await t.pumpAndSettle();
    expect(find.text('连接后查看对话'), findsOneWidget);
    expect(find.text('暂无对话'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await update(t, pair('online', second: true));
    expect(find.text('Mac 2 · 书房'), findsOneWidget);
    expect(find.text('这台电脑的对话'), findsNothing);
    expect(find.text('另一台电脑的对话'), findsOneWidget);
    stale();
    await t.pump();
    expect(sent.where((a) => a['op'] != 'read'), isEmpty);
  });

  testWidgets('旧页离线窄屏没有回到最新和发送，恢复后只能显式请求最新页', (t) async {
    await show(t, _frame('online', latest: false, count: 14));
    t.view.physicalSize = const Size(320, 600);
    t.platformDispatcher.textScaleFactorTestValue = 1.6;
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    await update(
      t,
      _frame('offline', latest: false, count: 14, ticket: 'lost'),
    );
    expect(find.textContaining('书房'), findsWidgets);
    expect(find.text('回到最新'), findsNothing);
    expect(find.byTooltip('发送消息'), findsNothing);
    expect(find.text('记录 14'), findsOneWidget);
    expect(t.takeException(), isNull);
    await update(
      t,
      _frame('online', latest: false, count: 14, ticket: 'restored'),
    );
    expect(sent, isEmpty);
    await t.tap(find.text('回到最新'));
    await t.pump();
    expect(sent.single, containsPair('op', 'newest'));
    expect(sent.single, containsPair('ticket', 'restored'));
    expect(t.takeException(), isNull);
  });

  testWidgets('上滑期间新审批仍能打开，用户主动批准不把补齐的整页标为已读', (t) async {
    await show(t, _frame('online', count: 40));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 700));
    await t.pumpAndSettle();
    await update(t, _frame('offline', ticket: 'lost', count: 40));
    await update(t, _frame('online', ticket: 'back', count: 43, waiting: true));
    expect(find.text('有新消息'), findsOneWidget);
    expect(sent, isEmpty);
    await t.tap(find.text('仅允许这次'));
    await t.pump();
    expect(sent.single, containsPair('op', 'approve'));
    expect(sent.single, containsPair('ticket', 'back'));
    expect(sent.single, containsPair('approval', 'request'));
    expect(sent.single, containsPair('seq', 43));
  });

  testWidgets('上滑期间流式更新保留停止入口，确认只中止所见电脑的任务', (t) async {
    await show(t, _frame('online', count: 40));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 700));
    await t.pumpAndSettle();
    final live = _frame('online', ticket: 'live', count: 44);
    live['desktop']['active'] = true;
    live['desktop']['status'] = 'running';
    await update(t, live);
    expect(find.text('有新消息'), findsOneWidget);
    expect(sent, isEmpty);
    await t.tap(find.byTooltip('停止任务'));
    await t.pumpAndSettle();
    await t.tap(find.text('停止任务'));
    await t.pumpAndSettle();
    expect(sent.single, containsPair('op', 'cancel'));
    expect(sent.single, containsPair('ticket', 'live'));
    expect(sent.single, containsPair('task', 'task'));
  });

  testWidgets('历史页被裁掉不能代替用户点击回到最新或标为已读', (t) async {
    await show(t, _frame('online', latest: false, count: 15));
    final replaced = _frame(
      'online',
      lines: [for (var i = 4250; i <= 4260; i++) _line(i)],
    );
    final page = (replaced['desktop'] as Map)['messages'] as Map;
    page['older'] = false;
    page['trimmed'] = true;
    await update(t, replaced);
    expect(sent, isEmpty);
    expect(find.text('记录 4260'), findsNothing);
    expect(find.text('回到最新'), findsOneWidget);
    await t.tap(find.text('回到最新'));
    await t.pumpAndSettle();
    expect(find.text('记录 4260').hitTestable(), findsOneWidget);
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('seq', 4260));
  });

  testWidgets('上滑后窗口暂时清空又补齐不能重置阅读位置并发回执', (t) async {
    await show(t, _frame('online', count: 46));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 700));
    await t.pumpAndSettle();
    final item = find.byType(SelectableText).hitTestable().at(1);
    final text = t.widget<SelectableText>(item).data!;
    final before = t.getTopLeft(find.text(text)).dy;
    final reset = _frame('online', count: 70);
    (reset['desktop'] as Map)['messages'] = <String, dynamic>{};
    (reset['desktop'] as Map)['loaded'] = false;
    await update(t, reset);
    await update(t, _frame('online', count: 70));
    expect(sent, isEmpty);
    expect(find.text('记录 70'), findsNothing);
    expect(t.getTopLeft(find.text(text)).dy, closeTo(before, 1));
    expect(find.text('有新消息'), findsOneWidget);
    await t.tap(find.text('有新消息'));
    await t.pumpAndSettle();
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('seq', 70));
  });

  testWidgets('非前台期间新票据不能替用户已读，回前台再核对', (t) async {
    await show(t, _frame('online', count: 4));
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    try {
      await update(t, _frame('online', count: 6, ticket: 'renewed'));
      expect(sent, isEmpty);
    } finally {
      t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    }
    await t.pumpAndSettle();
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('ticket', 'renewed'));
  });

  testWidgets('历史窗口消失后换票并恢复仍须用户选择回到最新', (t) async {
    await show(t, _frame('online', latest: false, count: 15));
    final reset = _frame('offline', count: 22, ticket: 'lost');
    (reset['desktop'] as Map)['messages'] = <String, dynamic>{};
    await update(t, reset);
    await update(t, _frame('online', count: 22, ticket: 'back'));
    expect(sent, isEmpty);
    expect(find.text('记录 22'), findsNothing);
    await t.tap(find.text('回到最新'));
    await t.pumpAndSettle();
    expect(sent.single, containsPair('ticket', 'back'));
    expect(sent.single, containsPair('op', 'read'));
  });

  testWidgets('阅读窗口只剩一条交叠记录时不能将布局收缩当成用户主动滑回', (t) async {
    await show(t, _frame('online', count: 46));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 700));
    await t.pumpAndSettle();
    final page = _frame(
      'online',
      lines: [for (var i = 46; i < 72; i++) _line(i)],
    );
    await update(t, page);
    await t.pumpAndSettle();
    expect(sent, isEmpty);
    expect(find.text('记录 71'), findsNothing);
    expect(find.text('有新消息'), findsOneWidget);
    await t.tap(find.text('有新消息'));
    await t.pumpAndSettle();
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('seq', 71));
  });

  testWidgets('整页滚出后明确提示，只有点击后向同一主机请求上页', (t) async {
    await show(t, _frame('online', count: 46));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 700));
    await t.pumpAndSettle();
    final page = _frame(
      'online',
      lines: [for (var i = 97; i < 112; i++) _line(i)],
    );
    await update(t, page);
    expect(find.text('阅读位置已移出当前页'), findsOneWidget);
    expect(find.text('记录 111'), findsNothing);
    expect(sent, isEmpty);
    await t.tap(find.text('查看更早记录'));
    await t.pump();
    expect(sent.single, containsPair('op', 'older'));
    expect(sent.single, containsPair('first', 97));
    await update(t, _frame('online', latest: false, count: 46));
    expect(find.text('记录 46'), findsOneWidget);
    expect(sent, hasLength(1));
    await t.tap(find.text('回到最新'));
    await t.pump();
    expect(sent.last, containsPair('op', 'newest'));
    await update(t, page);
    expect(find.text('记录 111').hitTestable(), findsOneWidget);
    expect(sent.last, containsPair('op', 'read'));
    expect(sent.last, containsPair('seq', 111));
  });

  testWidgets('同一帧换授权或收回聊天权时，原审批和按钮已失效', (t) async {
    await show(t, _frame('online', waiting: true));
    final oldApprove = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '仅允许这次'))
        .onPressed!;
    chat.apply(_frame('online', anchor: 'new-pair', waiting: true));
    oldApprove();
    await t.pump();
    expect(sent.where((m) => m['op'] == 'approve'), isEmpty);
    await update(
      t,
      _frame('online', permissions: ['files.read'], waiting: true),
    );
    expect(find.text('记录 1'), findsNothing);
    expect(find.text('仅允许这次'), findsNothing);
    expect(find.byTooltip('发送消息'), findsNothing);
    expect(sent.where((m) => m['op'] != 'read'), isEmpty);
  });

  testWidgets('离线仍可上下阅读，重连后主动滑到底部才回执最后一条消息', (t) async {
    await show(t, _frame('online', count: 45));
    await update(t, _frame('offline', ticket: 'lost', count: 45));
    await t.drag(find.bySubtype<ListView>(), const Offset(0, 660));
    await t.pumpAndSettle();
    expect(find.text('记录 45').hitTestable(), findsNothing);
    expect(sent, isEmpty);
    await update(t, _frame('online', ticket: 'again', count: 47));
    expect(find.text('有新消息'), findsOneWidget);
    expect(sent, isEmpty);
    await t.drag(find.bySubtype<ListView>(), const Offset(0, -1000));
    await t.pumpAndSettle();
    expect(find.text('记录 47').hitTestable(), findsOneWidget);
    expect(sent.single, containsPair('op', 'read'));
    expect(sent.single, containsPair('seq', 47));
    expect(sent.single, containsPair('ticket', 'again'));
  });

  testWidgets('在线目录与会话不符，切换后不显示旧内容，也不自动回执', (t) async {
    await show(t, _frame('online', count: 2));
    final stale = _frame('online', count: 3);
    stale['hosts'].last['id'] = 'another';
    await update(t, stale);
    expect(find.text('记录 2'), findsNothing);
    expect(find.text('记录 3'), findsNothing);
    expect(find.text('管理电脑'), findsOneWidget);
    expect(sent, isEmpty);
    await update(t, _frame('online', anchor: '', count: 2));
    expect(find.text('记录 2'), findsNothing);
    expect(sent, isEmpty);
  });

  testWidgets('撤权时收起确认框中的原会话标题，不能在新主机继续确认旧指令', (t) async {
    final frame = _frame('online');
    frame['desktop']['title'] = '仅此会话的名称';
    frame['desktop']['active'] = true;
    frame['desktop']['status'] = 'running';
    await show(t, frame);
    await t.tap(find.byTooltip('停止任务'));
    await t.pumpAndSettle();
    expect(find.textContaining('仅此会话的名称'), findsOneWidget);
    await update(t, _frame('blocked', ticket: 'revoked'));
    expect(find.textContaining('仅此会话的名称'), findsNothing);
    await t.tap(find.text('停止任务'));
    await t.pumpAndSettle();
    expect(sent, isEmpty);
  });
}
