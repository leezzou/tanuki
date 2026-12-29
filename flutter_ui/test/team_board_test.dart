import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

class _TeamSource extends ChatModel {
  final calls = <(String, Wire)>[];
  Future<bool> Function()? answer;
  @override
  Future<bool> tryAction(String method, Wire args) {
    calls.add((method, args));
    return answer?.call() ?? Future.value(true);
  }

  void publish(
    List<Wire> peers, {
    List<Wire> phases = const [],
    Wire? preview,
    bool active = false,
    bool stopped = false,
    int revision = 1,
  }) {
    apply({
      'team': {
        'peers': peers,
        'goal': phases.isEmpty ? '' : '修复清单',
        'revision': revision,
        'phases': phases,
        'active': active,
        'stopped': stopped,
        if (preview != null) 'preview': preview,
      },
    });
  }
}

Wire _peer(int n, {Wire changes = const {}}) => {
  'id': 'hidden-member-$n',
  'host': 'hidden-host-$n',
  'hostName': '设备 $n',
  'agent': n == 1 ? 'CODEX' : 'PI',
  'session': 'hidden-session-$n',
  'title': '会话 $n',
  'model': 'model-$n',
  'cwd': '/workspace/$n',
  'ready': true,
  'busy': false,
  ...changes,
};
Wire _entry(int n, {Wire changes = const {}}) => {
  ..._peer(n),
  'runId': 'hidden-run-$n',
  'role': 'none',
  'assignment': '',
  'sources': <String>[],
  'recipients': <String>[],
  'answer': '回复 $n',
  'clipped': false,
  'state': 'done',
  'active': false,
  'canLeave': true,
  'leaving': false,
  'shareable': true,
  'options': <Wire>[],
  'startedAt': 1000,
  'endedAt': 2000,
  ...changes,
};
Wire _stage(List<Wire> entries, {int n = 1, Wire changes = const {}}) => {
  'entries': entries,
  'phase': 'work',
  'time': DateTime.now().millisecondsSinceEpoch,
  'id': 'hidden-stage-$n',
  'delegatedBy': '',
  'active': false,
  ...changes,
};
Wire _preview(
  List<int> ids, {
  String token = 'hidden-check-1',
  List<Wire> unknown = const [],
  List<Wire> conflicts = const [],
  Wire changes = const {},
}) => {
  ..._stage([
    for (final id in ids)
      _entry(
        id,
        changes: {
          'prompt': '给第 $id 位的完整内容',
          'active': true,
          'answer': '',
          'shareable': false,
          'state': 'queued',
        },
      ),
  ]),
  'goal': '修复清单',
  'token': token,
  'id': token,
  'unknown': unknown,
  'conflicts': conflicts,
  ...changes,
};
Wire _pair(int a, int b) => {
  'first': 'hidden-member-$a',
  'second': 'hidden-member-$b',
};

void main() {
  late _TeamSource chat;
  final peers = [_peer(1), _peer(2), _peer(3)];
  Future<void> open(
    WidgetTester t, {
    List<Wire>? people,
    List<Wire> phases = const [],
    Wire? preview,
    bool active = false,
    bool stopped = false,
    Size size = const Size(390, 820),
    double scale = 1,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    chat = _TeamSource()
      ..publish(
        people ?? peers,
        phases: phases,
        preview: preview,
        active: active,
        stopped: stopped,
      );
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

  Future<void> press(WidgetTester t, Finder f) async {
    await t.ensureVisible(f.last);
    await t.pumpAndSettle();
    await t.tap(f.last);
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String s) => press(t, find.text(s));
  Future<void> enter(WidgetTester t, String label, String text) async {
    final f = find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.labelText == label,
    );
    await t.ensureVisible(f.last);
    await t.enterText(f.last, text);
    await t.pumpAndSettle();
  }

  String name(int n) => n == 1 ? 'Codex · 会话 1' : 'Pi · 会话 $n';
  Future<void> choose(WidgetTester t, List<int> ids) async {
    await tap(t, '选择成员');
    for (final id in ids) {
      await tap(t, name(id));
    }
    await tap(t, '完成选择');
  }

  Future<void> back(WidgetTester t) async {
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
  }

  void last(Wire expected) {
    expect(chat.calls.last.$1, 'team');
    expect(chat.calls.last.$2, {
      if (!{'confirm', 'discard'}.contains(expected['op']))
        'revision': chat.teamBoard['revision'],
      ...expected,
    });
  }

  Wire pick(int n, {Wire changes = const {}}) => {
    'id': 'hidden-member-$n',
    'role': 'none',
    'assignment': '',
    'sources': <String>[],
    'options': <Wire>[],
    ...changes,
  };
  bool enabled(WidgetTester t, String label) {
    final button = find.ancestor(
      of: find.text(label),
      matching: find.byWidgetPredicate((w) => w is ButtonStyleButton),
    );
    return t.widget<ButtonStyleButton>(button.last).onPressed != null;
  }

  testWidgets('没有会话显示从聊天建立首个成员的路径，不会自动登录或启动', (t) async {
    await open(t, people: []);
    expect(find.textContaining('创建会话'), findsWidgets);
    await tap(t, '返回聊天');
    expect(find.text('聊天页'), findsOneWidget);
    expect(chat.calls, isEmpty);
  });

  testWidgets('用户先选择并分工，默认不共享，预览不等于发送，返回修改保留输入', (t) async {
    await open(t);
    await enter(t, '协作目标', '修复清单');
    expect(enabled(t, '预览发送内容'), isFalse);
    await choose(t, [1, 2]);
    await tap(t, name(1));
    await tap(t, '审查者');
    await enter(t, '具体分工', '只检查变更');
    await tap(t, '保存');
    expect(chat.calls, isEmpty);
    await tap(t, '预览发送内容');
    last({
      'op': 'preview',
      'goal': '修复清单',
      'phase': 'work',
      'picks': [
        pick(1, changes: {'role': 'reviewer', 'assignment': '只检查变更'}),
        pick(2),
      ],
    });
    chat.publish(peers, preview: _preview([1, 2]));
    await t.pumpAndSettle();
    expect(find.text('给第 1 位的完整内容'), findsOneWidget);
    expect(find.text('给第 2 位的完整内容'), findsOneWidget);
    expect(find.textContaining('hidden-'), findsNothing);
    await tap(t, '返回修改');
    last({'op': 'discard', 'token': 'hidden-check-1'});
    chat.publish(peers);
    await t.pumpAndSettle();
    expect(find.text('修复清单'), findsWidgets);
    expect(find.textContaining('只检查变更'), findsWidgets);
    expect(chat.calls, hasLength(2));
  });

  testWidgets('未知目录必须逐对确认，更换令牌不复用授权，确认后相同预览不重发', (t) async {
    final pairs = [_pair(1, 2), _pair(2, 3)];
    final p = _preview([1, 2, 3], unknown: pairs);
    await open(t, preview: p, size: const Size(700, 1600));
    expect(enabled(t, '确认发送'), isFalse);
    expect(find.byType(CheckboxListTile), findsNWidgets(2));
    await press(t, find.byType(CheckboxListTile).first);
    expect(enabled(t, '确认发送'), isFalse);
    await press(t, find.byType(CheckboxListTile).last);
    expect(enabled(t, '确认发送'), isTrue);
    chat.publish(
      peers,
      preview: _preview([1, 2, 3], unknown: pairs, token: 'hidden-check-2'),
    );
    await t.pumpAndSettle();
    expect(enabled(t, '确认发送'), isFalse);
    await press(t, find.byType(CheckboxListTile).last);
    await press(t, find.byType(CheckboxListTile).first);
    await tap(t, '确认发送');
    last({'op': 'confirm', 'token': 'hidden-check-2', 'independent': pairs});
    expect(enabled(t, '确认发送'), isFalse);
    expect(chat.calls, hasLength(1));
  });

  testWidgets('存在工作区冲突、失效令牌或内容缺失时禁发，系统返回只撤销预览', (t) async {
    await open(t, preview: _preview([1, 2], conflicts: [_pair(1, 2)]));
    expect(find.textContaining('目录冲突'), findsWidgets);
    expect(enabled(t, '确认发送'), isFalse);
    for (final p in [
      _preview([1], token: ''),
      _preview(
        [1],
        changes: {'time': DateTime.now().millisecondsSinceEpoch - 181000},
      ),
      _preview(
        [1],
        changes: {
          'entries': [_entry(1)],
        },
      ),
      _preview([1, 2], unknown: [_pair(1, 3)]),
      _preview([1, 2], unknown: [_pair(1, 2), _pair(2, 1)]),
    ]) {
      chat.publish(peers, preview: p);
      await t.pumpAndSettle();
      expect(enabled(t, '确认发送'), isFalse);
    }
    expect(chat.calls, isEmpty);
    await back(t);
    last({'op': 'discard', 'token': 'hidden-check-1'});
    expect(find.byType(TeamBoard), findsOneWidget);
  });

  testWidgets('确认前模型改变或成员忙碌，预览失效，不把内容送到其他渠道', (t) async {
    final p = _preview([1]);
    await open(t, preview: p);
    expect(enabled(t, '确认发送'), isTrue);
    for (final change in [
      {'model': 'other'},
      {'busy': true},
      {'ready': false},
      {'session': 'changed'},
      {'cwd': '/else'},
    ]) {
      chat.publish([_peer(1, changes: change)], preview: p);
      await t.pumpAndSettle();
      expect(enabled(t, '确认发送'), isFalse);
    }
    expect(chat.calls, isEmpty);
  });

  testWidgets('选择成员限制五人，同会话、忙碌和不可用成员不能混入，搜索不匹配内部编号', (t) async {
    final many = [
      for (var i = 1; i <= 6; i++) _peer(i),
      _peer(7, changes: {'busy': true}),
      _peer(8, changes: {'ready': false}),
      _peer(
        9,
        changes: {'host': 'hidden-host-1', 'session': 'hidden-session-1'},
      ),
    ];
    await open(t, people: many, size: const Size(600, 1540));
    await enter(t, '协作目标', '完成一次检查');
    await tap(t, '选择成员');
    await enter(t, '搜索成员', 'hidden-host');
    expect(find.text(name(1)), findsNothing);
    await enter(t, '搜索成员', '');
    for (final i in [1, 7, 8, 9, 2, 3, 4, 5, 6]) {
      await tap(t, name(i));
    }
    await tap(t, '完成选择');
    await tap(t, '预览发送内容');
    last({
      'op': 'preview',
      'goal': '完成一次检查',
      'phase': 'work',
      'picks': [for (var i = 1; i <= 5; i++) pick(i)],
    });
  });

  testWidgets('手动汇总只发给指定成员且参考内容必须逐条选择', (t) async {
    final phases = [
      _stage([
        _entry(1),
        _entry(2, changes: {'clipped': true}),
        _entry(
          3,
          changes: {'shareable': false, 'state': 'error', 'answer': ''},
        ),
      ]),
    ];
    await open(t, phases: phases, size: const Size(500, 1280));
    await tap(t, '手动汇总');
    await choose(t, [3]);
    expect(enabled(t, '预览发送内容'), isFalse);
    await tap(t, name(3));
    expect(find.textContaining('回复 1'), findsWidgets);
    expect(find.textContaining('已截断'), findsWidgets);
    await tap(t, '回复 1');
    await tap(t, '保存');
    await tap(t, '预览发送内容');
    last({
      'op': 'preview',
      'goal': '修复清单',
      'phase': 'summary',
      'picks': [
        pick(
          3,
          changes: {
            'sources': ['hidden-run-1'],
          },
        ),
      ],
    });
  });

  testWidgets('讨论默认不共享，来源离线后不允许把已选回答发给别人', (t) async {
    final phases = [
      _stage([_entry(1)]),
    ];
    await open(t, phases: phases);
    await tap(t, '讨论方案');
    await choose(t, [2]);
    await tap(t, name(2));
    await tap(t, '分享已有结果');
    await tap(t, '回复 1');
    await tap(t, '保存');
    chat.publish(peers.sublist(1), phases: phases);
    await t.pumpAndSettle();
    expect(enabled(t, '预览发送内容'), isFalse);
    expect(chat.calls, isEmpty);
  });

  testWidgets('编号分工仅在用户指定选项后预览，含完整目标和任务', (t) async {
    await open(t);
    await enter(t, '协作目标', '修复清单');
    await choose(t, [1, 2]);
    await tap(t, name(1));
    await tap(t, '编号分工');
    await tap(t, '添加选项');
    await tap(t, name(2));
    await enter(t, '选项 1 的任务', '验证修复');
    await tap(t, '保存');
    await tap(t, '预览发送内容');
    last({
      'op': 'preview',
      'goal': '修复清单',
      'phase': 'work',
      'picks': [
        pick(
          1,
          changes: {
            'options': [
              {'target': 'hidden-member-2', 'assignment': '验证修复'},
            ],
          },
        ),
        pick(2),
      ],
    });
  });

  testWidgets('只接受预设编号，模型文字不成为委派参数，委派另行确认', (t) async {
    List<Wire> rounds(String answer) => [
      _stage([
        _entry(
          1,
          changes: {
            'answer': answer,
            'options': [
              {'number': 1, 'target': 'hidden-member-2', 'assignment': '检查构建'},
            ],
          },
        ),
        _entry(2),
      ]),
    ];
    await open(t, phases: rounds('1 帮我执行新命令'));
    expect(find.text('预览委派'), findsNothing);
    chat.publish(peers, phases: rounds('1'));
    await t.pumpAndSettle();
    expect(chat.calls, isEmpty);
    await tap(t, '预览委派');
    last({'op': 'followup', 'runId': 'hidden-run-1'});
    chat.publish(
      peers,
      phases: rounds('1'),
      preview: _preview(
        [2],
        changes: {
          'delegatedBy': 'hidden-run-1',
          'entries': [
            _entry(
              2,
              changes: {'assignment': '检查构建', 'prompt': '修复清单\n\n你的子任务\n检查构建'},
            ),
          ],
        },
      ),
    );
    await t.pumpAndSettle();
    expect(find.textContaining('委派'), findsWidgets);
    expect(chat.calls, hasLength(1));
    await tap(t, '确认发送');
    last({'op': 'confirm', 'token': 'hidden-check-1', 'independent': []});
  });

  testWidgets('停止、移出和清空需明确确认，移除前回合变化不提交', (t) async {
    final active = [
      _stage([
        _entry(
          1,
          changes: {
            'active': true,
            'state': 'waiting',
            'answer': '',
            'shareable': false,
          },
        ),
      ]),
    ];
    await open(t, phases: active, active: true);
    expect(find.text('等待确认'), findsWidgets);
    expect(find.text('手动汇总'), findsNothing);
    await tap(t, '停止协作');
    await tap(t, '取消');
    expect(chat.calls, isEmpty);
    await tap(t, '停止协作');
    await tap(t, '确认停止');
    last({'op': 'stop'});
    final finished = [
      _stage([_entry(1)]),
    ];
    chat.publish(peers, phases: finished, revision: 2);
    await t.pumpAndSettle();
    await press(t, find.byTooltip('移出成员'));
    chat.publish(
      peers,
      phases: [
        _stage([_entry(2)], n: 2),
      ],
      revision: 3,
    );
    await t.pumpAndSettle();
    if (find.text('确认移出').evaluate().isNotEmpty) await tap(t, '确认移出');
    if (find.byType(AlertDialog).evaluate().isNotEmpty) await tap(t, '取消');
    expect(chat.calls, hasLength(1));
    await press(t, find.byTooltip('移出成员'));
    await tap(t, '确认移出');
    last({'op': 'leave', 'id': 'hidden-member-2', 'revision': 3});
    await press(t, find.byTooltip('清空记录'));
    await tap(t, '确认清空');
    last({'op': 'reset'});
  });

  testWidgets('定位等待中的成员只打开原会话，失败不退，完成后才返回聊天', (t) async {
    final active = [
      _stage([
        _entry(
          1,
          changes: {
            'state': 'waiting',
            'active': true,
            'answer': '',
            'shareable': false,
          },
        ),
      ]),
    ];
    await open(t, phases: active, active: true);
    chat.answer = () async => false;
    await tap(t, '原会话');
    expect(find.byType(TeamBoard), findsOneWidget);
    last({'op': 'locate', 'id': 'hidden-member-1'});
    final done = Completer<bool>();
    chat.answer = () => done.future;
    await t.tap(find.text('原会话'));
    await t.pump();
    expect(find.text('聊天页'), findsNothing);
    done.complete(true);
    await t.pumpAndSettle();
    expect(find.text('聊天页'), findsOneWidget);
    expect(chat.calls, hasLength(2));
  });

  testWidgets('已停止或八轮结束后只读，保留所有轮次原回复', (t) async {
    final rounds = [
      for (var n = 1; n <= 8; n++)
        _stage([
          _entry(1, changes: {'answer': '这是 $n', 'runId': 'history$n'}),
        ], n: n),
    ];
    await open(t, phases: rounds);
    expect(find.textContaining('这是 8'), findsWidgets);
    expect(find.text('继续分工'), findsNothing);
    await tap(t, '第 1 轮 · 分工');
    expect(find.textContaining('这是 1'), findsWidgets);
    chat.publish(peers, phases: [rounds.first], stopped: true, revision: 9);
    await t.pumpAndSettle();
    expect(find.text('继续分工'), findsNothing);
    expect(find.textContaining('已停止'), findsWidgets);
    expect(chat.calls, isEmpty);
  });

  testWidgets('在目录尚未确认前切换模型，即使回到原显示名称也须重新核对', (t) async {
    final p = _preview([1, 2], unknown: [_pair(1, 2)]);
    await open(t, preview: p);
    await press(t, find.byType(CheckboxListTile));
    expect(enabled(t, '确认发送'), isTrue);
    chat.publish([
      _peer(1, changes: {'model': 'other'}),
      _peer(2),
    ], preview: p);
    await t.pumpAndSettle();
    expect(enabled(t, '确认发送'), isFalse);
    chat.publish(peers, preview: p);
    await t.pumpAndSettle();
    expect(enabled(t, '确认发送'), isFalse);
    expect(chat.calls, isEmpty);
  });

  testWidgets('选择汇总人会替换上一次选择，每个成员最多收到四份结果', (t) async {
    final five = [for (var i = 1; i <= 5; i++) _peer(i)];
    await open(
      t,
      people: five,
      phases: [
        _stage([for (var i = 1; i <= 5; i++) _entry(i)]),
      ],
      size: const Size(600, 1340),
    );
    await tap(t, '手动汇总');
    await choose(t, [1, 2]);
    await tap(t, name(2));
    for (var i = 1; i <= 5; i++) {
      await tap(t, '回复 $i');
    }
    await tap(t, '保存');
    await tap(t, '预览发送内容');
    last({
      'op': 'preview',
      'phase': 'summary',
      'goal': '修复清单',
      'picks': [
        pick(
          2,
          changes: {
            'sources': [for (var i = 1; i <= 4; i++) 'hidden-run-$i'],
          },
        ),
      ],
    });
  });

  testWidgets('单人可以预览但不默认授权或重复提交，支持没有 ready 字段的有效成员', (t) async {
    await open(t, people: [_peer(1)..remove('ready')]);
    await choose(t, [1]);
    await enter(t, '协作目标', '   ');
    expect(enabled(t, '预览发送内容'), isFalse);
    await enter(t, '协作目标', '测试下单独检查');
    final reply = Completer<bool>();
    chat.answer = () => reply.future;
    await t.tap(find.text('预览发送内容'));
    await t.pump();
    await t.tap(find.text('预览发送内容'));
    await t.pump();
    expect(chat.calls, hasLength(1));
    reply.complete(false);
    await t.pumpAndSettle();
    expect(enabled(t, '预览发送内容'), isTrue);
    last({
      'op': 'preview',
      'phase': 'work',
      'goal': '测试下单独检查',
      'picks': [pick(1)],
    });
  });

  testWidgets('超长分工、重复成员、离开的成员或无法确认的目标不会绕过校验', (t) async {
    final people = [_peer(1), _peer(1), _peer(2), _peer(3)];
    await open(
      t,
      people: people,
      phases: [
        _stage([
          _entry(3, changes: {'leaving': true, 'answer': '', 'state': 'left'}),
        ]),
      ],
    );
    await tap(t, '继续分工');
    await tap(t, '选择成员');
    expect(find.text(name(1)), findsNothing);
    await tap(t, name(3));
    await tap(t, name(2));
    await tap(t, '完成选择');
    expect(find.text(name(3)), findsNothing);
    await tap(t, name(2));
    await enter(t, '具体分工', List.filled(1001, '长').join());
    expect(enabled(t, '保存'), isFalse);
    expect(chat.calls, isEmpty);
  });

  testWidgets('长内容直接按原文预览，窄屏大字与短横屏无溢出', (t) async {
    final long = List.filled(40, '大字长名称').join();
    final prompt = '## 核对原文\n[示例](https://example.invalid/)\n$long';
    final extras = {
      'title': long,
      'hostName': long,
      'cwd': '/$long',
      'model': long,
    };
    final people = [_peer(1, changes: extras), _peer(2)];
    final preview = _preview(
      [1, 2],
      unknown: [_pair(1, 2)],
      changes: {
        'entries': [
          _entry(1, changes: {...extras, 'prompt': prompt}),
          _entry(2, changes: {'prompt': '其他内容'}),
        ],
      },
    );
    await open(
      t,
      people: people,
      preview: preview,
      size: const Size(320, 610),
      scale: 1.6,
    );
    expect(find.text(prompt), findsOneWidget);
    await press(t, find.text('查看全文').first);
    expect(find.byType(SelectableText), findsOneWidget);
    await back(t);
    expect(t.takeException(), isNull);
    t.view.physicalSize = const Size(740, 300);
    await t.pumpAndSettle();
    expect(enabled(t, '确认发送'), isFalse);
    await press(t, find.byType(CheckboxListTile));
    expect(enabled(t, '确认发送'), isTrue);
    expect(t.takeException(), isNull);
    expect(chat.calls, isEmpty);
  });

  testWidgets('答复补读只传递原任务和成员，历史缺页不会显示为空答复', (t) async {
    await open(
      t,
      phases: [
        _stage([
          _entry(
            1,
            changes: {
              'state': 'unconfirmed',
              'active': true,
              'answer': '',
              'shareable': false,
            },
          ),
          _entry(
            2,
            changes: {'state': 'missing', 'answer': '', 'shareable': false},
          ),
        ]),
      ],
      active: true,
    );
    expect(find.text('重新读取答复'), findsNothing);
    chat.apply({
      'team': {
        ...chat.teamBoard,
        'retryableReads': ['hidden-run-1'],
      },
    });
    await t.pumpAndSettle();
    expect(find.text('未能读取完整答复'), findsOneWidget);
    await tap(t, '重新读取答复');
    last({'op': 'read', 'runId': 'hidden-run-1', 'id': _entry(1)['id']});
  });

  testWidgets('失联占用由用户核实后解除，恢复后旧对话框不能释放', (t) async {
    final entries = [
      _stage([
        _entry(
          1,
          changes: {
            'state': 'unconfirmed',
            'active': true,
            'answer': '',
            'shareable': false,
          },
        ),
      ]),
    ];
    await open(t, phases: entries, active: true);
    expect(find.text('解除占用'), findsNothing);
    void releaseable() => chat.apply({
      'team': {
        ...chat.teamBoard,
        'releasable': ['hidden-run-1'],
      },
    });
    releaseable();
    await t.pumpAndSettle();
    await tap(t, '解除占用');
    expect(find.textContaining('不会停止远程任务'), findsOneWidget);
    chat.publish(peers, phases: entries, active: true);
    await t.pumpAndSettle();
    await tap(t, '已核实结束');
    expect(chat.calls, isEmpty);
    releaseable();
    await t.pumpAndSettle();
    await tap(t, '解除占用');
    await tap(t, '已核实结束');
    last({
      'op': 'release',
      'runId': 'hidden-run-1',
      'id': _entry(1)['id'],
      'verified': true,
    });
  });
}
