// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

Wire _tool({String version = '', bool enabled = true, Wire? job}) => {
  'id': 'CODEX',
  'name': 'Codex',
  'available': true,
  'version': '0.9.1',
  'managedVersion': version,
  'maintainable': enabled,
  'maintenance': job,
};

Wire _progress(String state, {String id = 'hidden-job', String code = ''}) => {
  'jobId': id,
  'agentId': 'CODEX',
  'state': state,
  'action': 'install',
  'code': code,
  'elapsedMs': 12500,
  'createdAt': 100,
  'updatedAt': 12600,
  'version': state == 'ready' ? '2.1.0' : '',
  'previousVersion': '',
};

Wire _session(String title, {int seq = 45, String id = 'hidden-row'}) => {
  'id': id,
  'agent': 'CODEX',
  'title': title,
  'seq': seq,
  'closed': true,
  'time': 10000,
};

Wire _snapshot({
  Wire desk = const {},
  Wire care = const {},
  List<Wire>? tools,
}) => {
  'id': 'hidden-computer',
  'ticket': 'hidden-ticket',
  'phase': 'online',
  'name': '书房电脑',
  'cwd': '/workspace/demo',
  'agent': 'CODEX',
  'session': 'hidden-row',
  'task': '',
  'seq': 45,
  'busy': false,
  'draft': '',
  'active': false,
  'approval': <String, dynamic>{},
  'permissions': ['chat', 'install'],
  'tools': tools ?? [_tool()],
  'care': {
    'nonce': 'hidden-nonce',
    'busy': false,
    'problem': '',
    'archive': true,
    'live': [_session('周报整理')],
    'saved': <Wire>[],
    'next': '',
    'loaded': false,
    ...care,
  },
  ...desk,
};

void main() {
  late ChatModel chat;
  final calls = <(String, Wire)>[];
  Future<void> show(
    WidgetTester t,
    Wire desk, {
    Size size = const Size(390, 810),
    double scale = 1,
  }) async {
    calls.clear();
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    chat = ChatModel(
      dispatch: (name, args) async {
        calls.add((name, args));
      },
    );
    chat.apply({'desktop': desk});
    await t.pumpWidget(
      DouyaApp(
        chat: chat,
        startPage: const Scaffold(body: Text('电脑页')),
      ),
    );
    chat.navigator.currentState!.push(
      MaterialPageRoute<void>(
        builder: (_) => DesktopCare(chat: chat, shown: chat.desktop),
      ),
    );
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String text) async {
    final target = find.text(text).last;
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  Future<void> change(WidgetTester t, Wire desk) async {
    chat.apply({'desktop': desk});
    await t.pumpAndSettle();
  }

  void sent(Wire action) {
    expect(calls.last.$1, 'desktop');
    expect(calls.last.$2, {
      'op': 'care',
      'nonce': 'hidden-nonce',
      ...action,
      for (final k in ['id', 'ticket', 'agent', 'session', 'task', 'seq'])
        k: chat.desktop[k],
    });
  }

  testWidgets('申请安装私有副本需电脑批准，取消确认不发送，不将受理当成功', (t) async {
    await show(t, _snapshot());
    expect(find.text('助手与会话'), findsOneWidget);
    expect(find.textContaining('书房电脑'), findsWidgets);
    expect(find.textContaining('/workspace/demo'), findsWidgets);
    expect(find.textContaining('0.9.1'), findsWidgets);
    expect(find.textContaining('hidden-'), findsNothing);
    await tap(t, '申请安装');
    expect(find.textContaining('私有副本'), findsWidgets);
    expect(find.textContaining('电脑上批准'), findsWidgets);
    await tap(t, '取消');
    expect(calls, isEmpty);
    await tap(t, '申请安装');
    await tap(t, '提交申请');
    expect(calls, hasLength(1));
    sent({'action': 'install', 'program': 'CODEX'});
    expect(find.textContaining('已就绪'), findsNothing);
    await change(
      t,
      _snapshot(
        tools: [_tool(job: _progress('ready'), version: '2.1.0')],
      ),
    );
    expect(find.textContaining('2.1.0'), findsWidgets);
    await tap(t, '申请更新');
    await tap(t, '提交申请');
    sent({'action': 'update', 'program': 'CODEX'});
  });

  testWidgets('等待审批可撤回，换申请、助手或权限后旧确认不生效', (t) async {
    await show(t, _snapshot(tools: [_tool(job: _progress('pending'))]));
    expect(find.textContaining('等待电脑确认'), findsWidgets);
    expect(find.textContaining('12 秒'), findsWidgets);
    await tap(t, '撤回申请');
    await change(
      t,
      _snapshot(
        tools: [_tool(job: _progress('pending', id: 'new-job'))],
      ),
    );
    if (find.text('确认撤回').evaluate().isNotEmpty) await tap(t, '确认撤回');
    expect(calls, isEmpty);
    if (find.byType(AlertDialog).evaluate().isNotEmpty) await tap(t, '取消');
    await tap(t, '撤回申请');
    await tap(t, '确认撤回');
    expect(calls, hasLength(1));
    sent({'action': 'cancel', 'program': 'CODEX', 'jobId': 'new-job'});
    await change(
      t,
      _snapshot(
        tools: [
          _tool(job: {..._progress('pending'), 'agentId': 'PI'}),
        ],
      ),
    );
    expect(find.text('撤回申请'), findsNothing);
    expect(find.text('申请安装'), findsNothing);
    await change(
      t,
      _snapshot(tools: [_tool(enabled: false, version: '1.2.3')]),
    );
    expect(find.text('申请更新'), findsNothing);
    expect(find.textContaining('1.2.3'), findsWidgets);
  });

  testWidgets('进度来自电脑，原始错误和票据不展示，失败后仍可重新申请', (t) async {
    await show(
      t,
      _snapshot(
        tools: [_tool(job: _progress('failed', code: 'no_space'))],
      ),
    );
    expect(find.textContaining('空间不足'), findsWidgets);
    expect(find.text('申请安装'), findsOneWidget);
    await change(
      t,
      _snapshot(
        tools: [
          _tool(
            job: _progress('failed', code: 'raw output /private/hidden-detail'),
          ),
        ],
        care: {'problem': 'Bearer hidden-token'},
      ),
    );
    expect(find.textContaining('hidden-'), findsNothing);
    expect(find.textContaining('/private/'), findsNothing);
    expect(calls, isEmpty);
    for (final (phase, label) in [
      ('installing', '安装官方包'),
      ('verifying', '检查版本'),
      ('activating', '切换版本'),
    ]) {
      chat.apply({
        'desktop': _snapshot(tools: [_tool(job: _progress(phase))]),
      });
      await t.pump();
      expect(find.textContaining(label), findsWidgets);
      expect(find.byType(LinearProgressIndicator), findsOneWidget);
      expect(
        t
            .widget<LinearProgressIndicator>(
              find.byType(LinearProgressIndicator),
            )
            .value,
        isNull,
      );
      expect(find.text('申请安装'), findsNothing);
    }
  });

  testWidgets('没有维护开关的电脑不提供操作，旧版本不展示空页面', (t) async {
    await show(
      t,
      _snapshot(
        tools: [
          {'id': 'CODEX', 'name': 'Codex', 'available': true},
        ],
      ),
    );
    expect(find.text('申请安装'), findsNothing);
    expect(find.text('申请更新'), findsNothing);
    expect(find.text('已归档'), findsOneWidget);
    await change(t, _snapshot(desk: {'care': <String, dynamic>{}}));
    expect(find.text('电脑页'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('管理页与确认框只跟随同一电脑和票据，断线自动退出', (t) async {
    await show(t, _snapshot());
    await tap(t, '申请安装');
    await change(t, _snapshot(desk: {'phase': 'offline'}));
    expect(find.byType(AlertDialog), findsNothing);
    expect(find.text('电脑页'), findsOneWidget);
    expect(calls, isEmpty);
    await show(t, _snapshot());
    await tap(t, '申请安装');
    await change(t, _snapshot(desk: {'ticket': 'new-ticket'}));
    expect(find.text('电脑页'), findsOneWidget);
    expect(calls, isEmpty);
    await show(t, _snapshot());
    await change(t, _snapshot(desk: {'id': 'new-id'}));
    expect(find.text('电脑页'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('维护确认时校验 nonce、忙碌状态和版本，页面过期不可提交', (t) async {
    await show(t, _snapshot());
    for (final stale in [
      _snapshot(care: {'nonce': 'rotated'}),
      _snapshot(care: {'busy': true}),
      _snapshot(tools: [_tool(version: '2.0.0')]),
      _snapshot(tools: [_tool(enabled: false)]),
    ]) {
      await tap(t, '申请安装');
      chat.apply({'desktop': stale});
      await t.pump();
      await t.pump(const Duration(milliseconds: 260));
      if (find.text('提交申请').evaluate().isNotEmpty) {
        await t.tap(find.text('提交申请'));
        await t.pump();
      }
      expect(calls, isEmpty);
      if (find.byType(AlertDialog).evaluate().isNotEmpty) {
        await t.binding.handlePopRoute();
      }
      await change(t, _snapshot());
    }
  });

  testWidgets('仅归档已结束无草稿的会话，再次校验版本，无匹配的任务不能提交', (t) async {
    await show(t, _snapshot());
    await tap(t, '可归档');
    expect(find.text('周报整理'), findsOneWidget);
    await tap(t, '归档');
    await change(
      t,
      _snapshot(
        care: {
          'live': [_session('周报整理', seq: 46)],
        },
      ),
    );
    if (find.text('确认归档').evaluate().isNotEmpty) await tap(t, '确认归档');
    expect(calls, isEmpty);
    if (find.byType(AlertDialog).evaluate().isNotEmpty) await tap(t, '取消');
    for (final desk in [
      {'draft': ' '},
      {'active': true},
      {
        'approval': {'id': 'request'},
      },
      {'uncertain': true},
    ]) {
      await change(t, _snapshot(desk: desk));
      expect(find.text('归档'), findsNothing);
    }
    await change(t, _snapshot());
    await tap(t, '归档');
    await tap(t, '确认归档');
    sent({
      'action': 'archive',
      'item': 'hidden-row',
      'program': 'CODEX',
      'expected': 45,
    });
    expect(calls, hasLength(1));
  });

  testWidgets('归档按需分页，刷新从首屏加载，恢复留在原电脑且不发送消息', (t) async {
    await show(t, _snapshot());
    await tap(t, '已归档');
    sent({'action': 'history', 'after': ''});
    expect(calls, hasLength(1));
    final old = _session('旧任务', id: 'saved-id', seq: 89);
    await change(
      t,
      _snapshot(
        care: {
          'loaded': true,
          'saved': [old],
          'next': 'hidden-cursor',
        },
      ),
    );
    expect(find.text('旧任务'), findsOneWidget);
    expect(find.textContaining('hidden-'), findsNothing);
    await tap(t, '加载更多');
    sent({'action': 'history', 'after': 'hidden-cursor'});
    await change(
      t,
      _snapshot(
        care: {
          'loaded': true,
          'saved': [old],
        },
      ),
    );
    expect(find.text('加载更多'), findsNothing);
    await tap(t, '恢复');
    await tap(t, '确认恢复');
    sent({
      'action': 'restore',
      'item': 'saved-id',
      'program': 'CODEX',
      'expected': 89,
    });
    expect(calls, hasLength(3));
    expect(find.text('旧任务'), findsOneWidget);
    await t.tap(find.byTooltip('刷新归档'));
    await t.pumpAndSettle();
    sent({'action': 'history', 'after': ''});
  });

  testWidgets('无归档能力、无请求票据或被撤销权限时不发起请求', (t) async {
    await show(t, _snapshot(care: {'archive': false, 'nonce': ''}));
    expect(find.text('已归档'), findsNothing);
    expect(find.text('可归档'), findsNothing);
    if (find.text('申请安装').evaluate().isNotEmpty) await tap(t, '申请安装');
    expect(find.byType(AlertDialog), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('窄屏大字与宽屏，超长工作区和历史标题不溢出', (t) async {
    final long = List.filled(64, '示例').join();
    await show(
      t,
      _snapshot(
        desk: {'name': long, 'cwd': long},
        care: {
          'loaded': true,
          'saved': [_session(long)],
        },
      ),
      size: const Size(320, 568),
      scale: 1.6,
    );
    await tap(t, '已归档');
    await tap(t, '恢复');
    expect(t.takeException(), isNull);
    await tap(t, '取消');
    t.view.physicalSize = const Size(880, 330);
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    expect(calls, isEmpty);
  });

  testWidgets('从已连接电脑的操作菜单进入，未声明能力的旧服务无入口', (t) async {
    calls.clear();
    chat = ChatModel(
      dispatch: (name, args) async {
        calls.add((name, args));
      },
    );
    final desk = _snapshot(
      desk: {
        'status': 'idle',
        'loaded': true,
        'seq': 0,
        'platform': 'linux',
        'messages': {'latest': true, 'events': <Wire>[], 'seq': 0},
      },
    );
    chat.apply({
      'id': 'phone',
      'agent': 'DSH',
      'online': true,
      'live': true,
      'hosts': [
        {
          'kind': 'desktop',
          'name': '书房电脑',
          'id': desk['id'],
          'anchor': 'synthetic-pair',
          'platform': desk['platform'],
          'phase': desk['phase'],
          'token': 'synthetic',
          'current': true,
          'online': true,
          'agents': <Wire>[],
        },
      ],
      'desktop': desk,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('对话操作'));
    await t.pumpAndSettle();
    await tap(t, '助手与会话');
    expect(find.byType(DesktopCare), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await change(t, {...desk}..remove('care'));
    await t.tap(find.byTooltip('对话操作'));
    await t.pumpAndSettle();
    expect(find.text('助手与会话'), findsNothing);
    expect(calls.where((call) => call.$2['op'] == 'care'), isEmpty);
  });

  testWidgets('目录含重复目标和明确无安装权时不给出错误操作', (t) async {
    await show(t, _snapshot(tools: [_tool(), _tool()]));
    expect(find.text('申请安装'), findsNothing);
    await change(
      t,
      _snapshot(
        desk: {
          'permissions': ['chat'],
        },
        care: {
          'live': [_session('同一条'), _session('另一个')],
        },
      ),
    );
    expect(find.text('申请安装'), findsNothing);
    await tap(t, '可归档');
    expect(find.text('归档'), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('电脑忙时暂缓第一次归档读取，未离开时只读取一次', (t) async {
    await show(t, _snapshot(desk: {'busy': true}));
    await tap(t, '已归档');
    expect(calls, isEmpty);
    await tap(t, '可归档');
    await change(t, _snapshot());
    expect(calls, isEmpty);
    await change(t, _snapshot(desk: {'busy': true}));
    await tap(t, '已归档');
    expect(calls, isEmpty);
    await change(t, _snapshot());
    await change(t, _snapshot());
    expect(calls, hasLength(1));
    sent({'action': 'history', 'after': ''});
  });

  testWidgets('从较早的归档刷新时重新显示第一页顶部', (t) async {
    final saved = List.generate(64, (i) => _session('记录 $i', id: 'saved-$i'));
    await show(t, _snapshot(care: {'loaded': true, 'saved': saved}));
    await tap(t, '已归档');
    await t.drag(find.byType(ListView).first, const Offset(0, -1400));
    await t.pumpAndSettle();
    expect(find.text('记录 0').hitTestable(), findsNothing);
    await t.tap(find.byTooltip('刷新归档'));
    await t.pumpAndSettle();
    sent({'action': 'history', 'after': ''});
    await change(
      t,
      _snapshot(care: {'loaded': true, 'saved': saved.take(32).toList()}),
    );
    expect(find.text('记录 0').hitTestable(), findsOneWidget);
  });

  testWidgets('侧栏显示电脑已结束的会话，已归档只读取原电脑的真实分页', (t) async {
    calls.clear();
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(426, 896);
    addTearDown(t.view.reset);
    final frame = _snapshot(
      desk: {
        'ended': true,
        'closed': true,
        'platform': 'linux',
        'status': 'completed',
        'loaded': true,
        'messages': <String, dynamic>{'events': <Wire>[], 'latest': true},
      },
    );
    chat = ChatModel(
      dispatch: (name, args) async {
        calls.add((name, args));
      },
    );
    chat.apply({
      'id': 'phone-row',
      'agent': 'DSH',
      'online': true,
      'live': true,
      'hosts': [
        {
          'id': 'phone',
          'kind': 'phone',
          'token': 'phone-lease',
          'name': '本机',
          'online': true,
        },
        {
          'id': 'hidden-computer',
          'kind': 'desktop',
          'token': 'computer-lease',
          'anchor': 'synthetic-pair',
          'platform': frame['platform'],
          'phase': frame['phase'],
          'name': '书房电脑',
          'online': true,
          'current': true,
          'agents': [
            {
              'id': 'CODEX',
              'name': 'Codex',
              'sessions': [
                {
                  'id': 'hidden-row',
                  'agentId': 'CODEX',
                  'title': '已结束的回合',
                  'status': 'completed',
                  'closed': true,
                  'archived': false,
                },
              ],
            },
          ],
        },
      ],
      'desktop': frame,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
    chat.openDrawer();
    await t.pumpAndSettle();
    expect(find.text('已结束的回合'), findsOneWidget);
    expect(find.textContaining('Codex · 已结束'), findsOneWidget);
    final archived = find.widgetWithText(TextButton, '已归档');
    await t.ensureVisible(archived);
    await t.pumpAndSettle();
    await t.tap(archived);
    await t.pumpAndSettle();
    expect(find.byType(DesktopCare), findsOneWidget);
    final history = calls
        .where((call) => call.$2['action'] == 'history')
        .single;
    expect(history.$2, containsPair('id', 'hidden-computer'));
    expect(history.$2, containsPair('ticket', 'hidden-ticket'));
    expect(history.$2, containsPair('after', ''));
    await change(
      t,
      _snapshot(
        care: {
          'saved': [_session('真正的归档', id: 'saved-A')],
          'loaded': true,
        },
      ),
    );
    expect(find.text('真正的归档'), findsOneWidget);
    expect(find.text('已结束的回合'), findsNothing);
    expect(calls.where((call) => call.$2['action'] == 'restore'), isEmpty);
  });
}
