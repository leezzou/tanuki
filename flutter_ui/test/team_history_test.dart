import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

Wire _member(
  String run, {
  String host = '办公室',
  String agent = 'CODEX',
  String state = 'interrupted',
  bool open = true,
}) => {
  'runId': run, 'hostName': host, 'agent': agent, 'state': state,
  'role': 'executor', 'canOpen': open,
  // 意外多传的字段也不能出现在历史页。
  'session': 'hidden-session', 'cwd': '/hidden-work', 'title': 'hidden-title',
  'answer': 'hidden-answer',
  'assignment': 'hidden-assignment',
  'prompt': 'hidden-prompt',
};

Wire _room(String roomId, List<Wire> members, {List<Wire>? next}) => {
  'roomId': roomId,
  'time': 1798538400000,
  'goal': 'hidden-goal',
  'phases': [
    {'phase': 'work', 'time': 1798538400000, 'entries': members},
    if (next != null)
      {'phase': 'summary', 'time': 1798538450000, 'entries': next},
  ],
};

Wire _history(List<Wire> rooms, {int revision = 1}) => {
  'revision': 17,
  'active': false,
  'phases': <Wire>[],
  'peers': <Wire>[],
  'historyRevision': revision,
  'history': rooms,
};

void main() {
  late ChatModel chat;
  final calls = <(String, Wire)>[];
  Future<void> Function()? action;
  Future<void> open(
    WidgetTester t,
    Wire data, {
    double scale = 1.0,
    String current = 'current-page',
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(320, 680);
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    calls.clear();
    action = null;
    chat =
        ChatModel(
          dispatch: (method, args) async {
            calls.add((method, args));
            await action?.call();
          },
        )..apply({
          'host': 'phone',
          'id': current,
          'team': data,
          'reduceMotion': true,
        });
    await t.pumpWidget(
      DouyaApp(
        chat: chat,
        startPage: const Scaffold(body: Text('聊天页')),
      ),
    );
    chat.navigator.currentState!.push(
      MaterialPageRoute<void>(builder: (_) => TeamBoard(chat: chat)),
    );
    await t.pumpAndSettle();
  }

  Future<void> press(WidgetTester t, Finder target) async {
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  Future<void> history(WidgetTester t) => press(t, find.byTooltip('协作历史'));
  Future<void> expand(WidgetTester t) => press(t, find.byTooltip('展开记录').first);

  testWidgets('重开时没有活跃成员仍可选择历史，展开和返回不发任何请求', (t) async {
    final data = _history([
      _room(
        'hidden-room',
        [_member('hidden-run')],
        next: [
          _member('hidden-next', host: '手机', agent: 'CLAUDE', state: 'done'),
        ],
      ),
    ]);
    await open(t, data, scale: 1.5);
    await history(t);
    await expand(t);
    expect(find.text('第 1 轮 · 分工'), findsOneWidget);
    expect(find.text('第 2 轮 · 汇总'), findsOneWidget);
    expect(find.text('已中断'), findsOneWidget);
    expect(find.text('已完成'), findsOneWidget);
    expect(find.text('打开原会话'), findsNWidgets(2));
    expect(find.textContaining('hidden-'), findsNothing);
    expect(find.text('预览委派'), findsNothing);
    expect(find.text('继续分工'), findsNothing);
    expect(t.takeException(), isNull);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await history(t);
    expect(calls, isEmpty);
  });

  testWidgets('同名设备和助手按房间及轮次定位，连点不会重复打开或发任务', (t) async {
    await open(
      t,
      _history([
        _room('old', [_member('old-run')]),
        _room(
          'chosen',
          [_member('one'), _member('different')],
          next: [_member('two')],
        ),
      ], revision: 29),
    );
    await history(t);
    await press(t, find.byTooltip('展开记录').last);
    expect(find.text('Codex #1'), findsOneWidget);
    expect(find.text('Codex #2'), findsOneWidget);
    final button = find.text('打开原会话').last;
    await t.ensureVisible(button);
    await t.pumpAndSettle();
    final release = Completer<void>();
    action = () => release.future;
    await t.tap(button);
    await t.tap(button);
    await t.pump();
    expect(calls, hasLength(1));
    expect(calls.single.$1, 'team');
    expect(calls.single.$2, {
      'id': 'current-page',
      'op': 'locateHistory',
      'roomId': 'chosen',
      'runId': 'two',
      'historyRevision': 29,
    });
    release.complete();
    await t.pumpAndSettle();
    expect(find.text('聊天页'), findsOneWidget);
    expect(calls, hasLength(1));
  });

  testWidgets('离线、丢失、原配对不可用、重复标识和未知状态仅展示可核实内容', (t) async {
    final bad = _room('collision', [_member('hidden', host: 'hidden-device')]);
    await open(
      t,
      _history([
        bad,
        bad,
        _room(
          'hidden-room',
          [
            _member('offline', state: 'offline'),
            _member('missing', state: 'unavailable'),
            _member('revoked', state: 'revoked', host: 'hidden-revoked'),
            _member('ambiguous', state: 'done'),
            _member('err', state: 'hidden-state', host: 'Bearer hidden-secret'),
          ],
          next: [
            _member('ambiguous', state: 'done'),
            _member(
              'unknown',
              agent: 'hidden-agent',
              host: 'https://hidden.example/',
            ),
            _member('blocked', state: 'missing', open: false),
          ],
        ),
      ]),
      scale: 1.5,
    );
    await history(t);
    expect(find.byTooltip('展开记录'), findsOneWidget);
    await expand(t);
    for (final state in ['设备离线', '找不到原会话', '原配对不可用', '未能读取完整答复']) {
      expect(find.text(state), findsOneWidget);
    }
    expect(find.text('已完成'), findsNothing);
    expect(find.text('打开原会话'), findsNothing);
    expect(find.textContaining('hidden'), findsNothing);
    expect(t.takeException(), isNull);
    expect(calls, isEmpty);
  });

  testWidgets('删除只移除选中的房间，取消或确认期间版本变化都不提交', (t) async {
    final data = [
      _room('selected', [_member('first')]),
      _room('untouched', [_member('other', agent: 'GOOSE')]),
    ];
    await open(t, _history(data, revision: 4));
    await history(t);
    await expand(t);
    final remove = find.text('移除这条记录');
    await press(t, remove);
    await press(t, find.text('取消'));
    await press(t, remove);
    chat.apply({'team': _history(data, revision: 5)});
    await press(t, find.text('确认移除'));
    expect(calls, isEmpty);
    action = () async {
      chat.apply({
        'team': _history([data.last], revision: 6),
      });
    };
    await press(t, remove);
    await press(t, find.text('确认移除'));
    expect(calls, hasLength(1));
    expect(calls.single.$1, 'team');
    expect(calls.single.$2, {
      'id': 'current-page',
      'op': 'forgetHistory',
      'roomId': 'selected',
      'historyRevision': 5,
    });
    expect(find.textContaining('Goose'), findsOneWidget);
    expect(find.textContaining('Codex'), findsNothing);
  });

  testWidgets('旧按钮不能越过权限撤销或主机变化，恢复页不接收旧回复', (t) async {
    await open(
      t,
      _history([
        _room('a', [_member('b')]),
      ]),
    );
    await history(t);
    await expand(t);
    final old = t
        .widget<TextButton>(find.widgetWithText(TextButton, '打开原会话'))
        .onPressed!;
    chat.apply({
      'team': _history([
        _room('a', [_member('b', state: 'revoked', host: 'hidden-device')]),
      ], revision: 2),
    });
    old();
    await t.pumpAndSettle();
    expect(find.text('打开原会话'), findsNothing);
    expect(find.text('原配对不可用'), findsOneWidget);
    expect(find.textContaining('hidden-device'), findsNothing);
    chat.apply({'host': 'different-host'});
    old();
    await t.pumpAndSettle();
    expect(find.text('原配对不可用'), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('定位失败留在历史页，退出后迟到的定位回执不关闭当前页', (t) async {
    await open(
      t,
      _history([
        _room('a', [_member('b')]),
      ]),
    );
    await history(t);
    await expand(t);
    final target = find.text('打开原会话');
    action = () async =>
        throw PlatformException(code: 'team', message: '设备已断开');
    await press(t, target);
    expect(find.text('协作历史'), findsOneWidget);
    expect(calls, hasLength(1));
    final waiter = Completer<void>();
    action = () => waiter.future;
    await t.tap(target);
    await t.pump();
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    waiter.complete();
    await t.pumpAndSettle();
    expect(find.byType(TeamBoard), findsOneWidget);
    expect(calls, hasLength(2));
  });

  testWidgets('旧宿主不显示历史，历史异步到达不改当前协作版本或派发', (t) async {
    final initial = _history([])
      ..remove('historyRevision')
      ..remove('history');
    await open(t, initial);
    expect(find.byTooltip('协作历史'), findsNothing);
    chat.apply({'team': _history([])});
    await t.pumpAndSettle();
    await history(t);
    expect(find.text('暂无协作历史'), findsOneWidget);
    chat.apply({
      'team': _history([
        _room('a', [_member('b', agent: 'CLAUDE')]),
      ], revision: 2),
    });
    await t.pumpAndSettle();
    await expand(t);
    expect(find.textContaining('Claude Code'), findsWidgets);
    chat.apply({
      'team': {'active': false},
    });
    await t.pumpAndSettle();
    expect(find.textContaining('Claude Code'), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('尚未打开任何会话时，原生确认定位后回到恢复的第一条会话', (t) async {
    await open(
      t,
      _history([
        _room('a', [_member('b')]),
      ]),
      current: '',
    );
    await history(t);
    await expand(t);
    action = () async {
      chat.apply({
        'id': 'restored',
        'host': 'phone',
        'team': {'active': false},
      });
    };
    await press(t, find.text('打开原会话'));
    expect(chat.id, 'restored');
    expect(find.text('聊天页'), findsOneWidget);
    expect(calls.single.$2['id'], '');
  });

  testWidgets('有当前成员时从标题栏查看历史，返回保留当前目标且不会提交', (t) async {
    final frame = _history([
      _room('a', [_member('b')]),
    ]);
    frame['peers'] = [
      {
        'id': 'active',
        'title': '当前成员',
        'agent': 'CODEX',
        'host': 'phone',
        'session': 'here',
        'model': 'local',
        'cwd': '/workspace',
        'ready': true,
        'busy': false,
      },
    ];
    await open(t, frame);
    final goal = find.byType(TextField).first;
    await t.enterText(goal, '暂不发送的协作目标');
    await t.pump();
    await history(t);
    expect(find.text('暂不发送的协作目标'), findsNothing);
    await expand(t);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(find.text('暂不发送的协作目标'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('加密历史暂时不可用会隐藏旧记录，正常协作不被禁用', (t) async {
    final visible = _history([
      _room('a', [_member('b')]),
    ]);
    await open(t, visible);
    await history(t);
    await expand(t);
    final old = t
        .widget<TextButton>(find.widgetWithText(TextButton, '打开原会话'))
        .onPressed!;
    final broken = {
      ...visible,
      'historyUnavailable': true,
      'peers': [
        {
          'id': 'active',
          'agent': 'CODEX',
          'host': 'phone',
          'session': 'here',
          'model': 'model',
          'cwd': '/work',
          'ready': true,
          'busy': false,
        },
      ],
    };
    chat.apply({'team': broken});
    await t.pumpAndSettle();
    old();
    await t.pumpAndSettle();
    expect(find.textContaining('协作历史暂时无法读写'), findsOneWidget);
    expect(find.text('暂无协作历史'), findsNothing);
    expect(find.text('打开原会话'), findsNothing);
    expect(find.text('移除这条记录'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(find.byTooltip('协作历史'), findsNothing);
    expect(find.textContaining('请稍后重新打开协作'), findsOneWidget);
    await t.enterText(find.byType(TextField).first, '继续编辑');
    await t.pumpAndSettle();
    expect(find.text('继续编辑'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('清空当前协作与移除往期记录分开确认，动作不混用', (t) async {
    final current = _history([
      _room('archived', [_member('old')]),
    ]);
    current['goal'] = '当前目标';
    current['phases'] = [
      {
        'id': 'live',
        'phase': 'work',
        'entries': [
          {
            'id': 'member',
            'runId': 'current',
            'state': 'done',
            'agent': 'CODEX',
            'role': 'executor',
            'answer': '当前结果',
          },
        ],
      },
    ];
    await open(t, current, scale: 1.4);
    await press(t, find.byTooltip('清空当前协作'));
    expect(find.textContaining('协作历史和原会话会保留'), findsOneWidget);
    await press(t, find.text('确认清空'));
    expect(calls.single.$2, {
      'id': 'current-page',
      'op': 'reset',
      'revision': 17,
    });
    expect(t.takeException(), isNull);
  });
}
