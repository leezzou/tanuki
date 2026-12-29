import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

Wire _device(
  String id,
  String name, {
  String kind = 'ssh',
  bool current = false,
  bool online = true,
  bool busy = false,
  int running = 0,
  int attention = 0,
  String? ticket,
  List<Wire> agents = const [],
}) => {
  'id': id,
  'token': ticket ?? 'ticket-$id',
  'name': name,
  'kind': kind,
  'current': current,
  'online': online,
  'busy': busy,
  'running': running,
  'attention': attention,
  'agents': agents,
};

Wire _phone({bool current = true}) =>
    _device('mobile', '这台手机', kind: 'phone', current: current);

Wire _office({
  int running = 2,
  String? ticket,
  bool busy = false,
  bool current = false,
  String name = '办公室',
}) => _device(
  'office',
  name,
  ticket: ticket,
  busy: busy,
  current: current,
  running: running,
  attention: 1,
  agents: [
    {
      'id': 'c',
      'name': 'Codex',
      'sessions': [
        {
          'id': 'compile',
          'title': '编译项目',
          'running': true,
          'attention': true,
          'cwd': '/code/tulip',
          'model': 'pro-A',
        },
        {'id': 'old', 'title': '上周计划', 'archived': true},
      ],
    },
    {
      'id': 'claude',
      'name': 'Claude Code',
      'sessions': [
        {'id': 'notes', 'title': '会议摘要'},
      ],
    },
  ],
);

final _saved = _device(
  'saved',
  '家里的电脑',
  kind: 'desktop',
  online: false,
  agents: [
    {
      'id': 'stale',
      'name': '下线助手',
      'sessions': [
        {'id': 'stale', 'title': '下线对话'},
      ],
    },
  ],
);

void main() {
  final calls = <(String, Wire)>[];
  late ChatModel chat;
  Future<void> open(
    WidgetTester t,
    List<Wire> devices, {
    Wire state = const {},
    Size size = const Size(390, 850),
    Completer<void>? hold,
  }) async {
    calls.clear();
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (name, args) async {
        calls.add((name, args));
        if (name == 'hostPick' && hold != null) await hold.future;
      },
    );
    chat.apply({
      'id': 'here',
      'agent': 'DSH',
      'online': true,
      'live': true,
      'sessions': [
        {'id': 'here', 'title': '当前对话'},
        {
          'id': 'local',
          'title': '手机清单',
          'cwd': '/workspaces',
          'program': 'PI',
          'name': 'Pi',
          'external': true,
        },
      ],
      'hosts': devices,
      ...state,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
    if (size.width < 840) {
      chat.openDrawer();
      await t.pumpAndSettle();
    }
  }

  Future<void> tap(WidgetTester t, Finder target) async {
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  Future<void> expand(WidgetTester t) => tap(t, find.byTooltip('展开设备'));
  Future<void> office(WidgetTester t) => tap(t, find.byTooltip('展开办公室的对话'));

  void expectOnly(String method, Wire args) {
    expect(calls, hasLength(1));
    expect(calls.single.$1, method);
    expect(calls.single.$2, {'id': 'here', ...args});
    calls.clear();
  }

  testWidgets('设备时延仅属于在线电脑，离线和旧 SSH 不显示', (t) async {
    final local = _device('pc', '书房', kind: 'desktop')
      ..['phase'] = 'online'
      ..['connectMs'] = 28;
    final ssh = _device('ssh', '服务器')
      ..['phase'] = 'online'
      ..['connectMs'] = 19;
    await open(t, [_phone(), local, ssh]);
    await expand(t);
    expect(find.textContaining('上次核验 28 ms'), findsOneWidget);
    expect(find.textContaining('19 ms'), findsNothing);
    chat.apply({
      'hosts': [
        _phone(),
        {...local, 'online': false, 'phase': 'paused'},
        ssh,
      ],
    });
    await t.pumpAndSettle();
    expect(find.textContaining('上次核验'), findsNothing);
    expect(find.text('已断开'), findsOneWidget);
  });

  testWidgets('只有手机直接连接电脑，桌面中继不显示多设备操作', (t) async {
    await open(t, [_phone()]);
    expect(find.byTooltip('展开设备'), findsNothing);
    final drawer = find.byType(Drawer);
    await tap(t, find.descendant(of: drawer, matching: find.text('连接电脑')));
    expectOnly('hosts', {});
    chat.apply({
      'relayOnly': true,
      'remote': true,
      'hosts': [_phone(), _office()],
    });
    chat.openDrawer();
    await t.pumpAndSettle();
    expect(find.byTooltip('展开设备'), findsNothing);
    expect(find.text('办公室'), findsNothing);
    await tap(t, find.text('断开'));
    expectOnly('hosts', {});
  });

  testWidgets('当前表保持原入口，其余设备按票据切换或重连，不展示过期会话', (t) async {
    await open(t, [_phone(), _office(), _saved]);
    for (final label in ['工作台', '文件', '浏览器', '设置', '手机清单']) {
      expect(find.text(label).hitTestable(), findsOneWidget);
    }
    expect(find.text('办公室'), findsNothing);
    await expand(t);
    expect(find.text('下线助手'), findsNothing);
    expect(find.widgetWithText(ListTile, '下线对话'), findsNothing);
    await tap(t, find.text('家里的电脑'));
    expectOnly('hostPick', {'token': 'ticket-saved'});
    expect(chat.id, 'here');
    chat.openDrawer();
    await t.pumpAndSettle();
    await expand(t);
    await tap(t, find.text('办公室'));
    expectOnly('hostPick', {'token': 'ticket-office'});
    chat.openDrawer();
    await t.pumpAndSettle();
    await tap(t, find.text('手机清单'));
    expectOnly('select', {'target': 'local'});
  });

  for (final multiple in [false, true]) {
    testWidgets('当前设备用助手全名搜索，不依赖工作目录（多设备 $multiple）', (t) async {
      await open(
        t,
        [_phone(), if (multiple) _office()],
        state: {
          'sessions': [
            {
              'id': 'a',
              'title': '修复构建',
              'cwd': '/workspaces',
              'program': 'CLAUDE',
              'name': 'Claude Code',
              'external': true,
            },
            {'id': 'b', 'title': '写文档'},
          ],
        },
      );
      final field = find.descendant(
        of: find.byType(Drawer),
        matching: find.byType(TextField),
      );
      await t.enterText(field, 'claude code');
      await t.pumpAndSettle();
      expect(find.text('修复构建'), findsOneWidget);
      expect(find.text('写文档'), findsNothing);
    });
  }

  testWidgets('按设备、助手、标题、路径和模型过滤，叠加任务状态并直达目标', (t) async {
    await open(t, [_phone(), _office(), _saved]);
    final field = find.descendant(
      of: find.byType(Drawer),
      matching: find.byType(TextField),
    );
    Future<void> search(String term) async {
      await t.enterText(field, term);
      await t.pumpAndSettle();
    }

    await search('下线对话');
    expect(find.text('家里的电脑'), findsNothing);
    expect(find.widgetWithText(ListTile, '下线对话'), findsNothing);
    await search('家里');
    expect(find.text('家里的电脑'), findsOneWidget);
    expect(find.text('办公室'), findsNothing);
    await search('claude code');
    expect(find.text('会议摘要'), findsOneWidget);
    expect(find.text('上周计划'), findsNothing);
    await search('Pi');
    expect(find.text('手机清单'), findsOneWidget);
    await search('摘要');
    expect(find.text('会议摘要'), findsOneWidget);
    await search('TULIP');
    expect(find.text('编译项目'), findsOneWidget);
    await search('pro-a');
    expect(find.text('编译项目'), findsOneWidget);
    await search('办公室');
    await tap(t, find.widgetWithText(TextButton, '已归档'));
    expect(find.text('上周计划'), findsOneWidget);
    expect(find.text('编译项目'), findsNothing);
    await tap(t, find.widgetWithText(TextButton, '待确认'));
    expect(find.text('上周计划'), findsNothing);
    await tap(t, find.text('编译项目'));
    expectOnly('hostPick', {'token': 'ticket-office', 'session': 'compile'});
  });

  testWidgets('展开助手后可折叠和新建，长列表按需构建，宿主未回执时忽略二次点击', (t) async {
    final gate = Completer<void>();
    addTearDown(() {
      if (!gate.isCompleted) gate.complete();
    });
    final host = _office();
    host['agents'] = [
      {
        'id': 'c',
        'name': 'Codex',
        'sessions': List.generate(500, (i) => {'id': 'id$i', 'title': '任务$i'}),
      },
    ];
    await open(t, [_phone(), host], size: const Size(980, 820), hold: gate);
    await expand(t);
    await office(t);
    expect(find.text('任务0'), findsOneWidget);
    expect(find.text('任务499'), findsNothing);
    await tap(t, find.text('Codex'));
    expect(find.text('任务0'), findsNothing);
    await tap(t, find.text('Codex'));
    expect(find.text('任务0'), findsOneWidget);
    await tap(t, find.byTooltip('在办公室新建对话'));
    await t.tap(find.byTooltip('在办公室新建对话'));
    await t.pump();
    expectOnly('hostPick', {'token': 'ticket-office', 'newChat': true});
    gate.complete();
    await t.pumpAndSettle();
    expect(chat.id, 'here');
    await tap(t, find.byTooltip('收起设备'));
    expect(find.text('办公室'), findsNothing);
  });

  testWidgets('断开目标电脑需核对运行和待确认数量，任务变化后旧确认失效', (t) async {
    await open(t, [_phone(), _office()]);
    await expand(t);
    await office(t);
    final disconnect = find.byTooltip('断开办公室的连接');
    await tap(t, disconnect);
    expect(find.text('断开与办公室的连接？'), findsOneWidget);
    expect(find.text('运行中 2 · 待确认 1'), findsOneWidget);
    await tap(t, find.text('取消'));
    expect(calls, isEmpty);
    await tap(t, disconnect);
    chat.apply({
      'hosts': [_phone(), _office(running: 3)],
    });
    await t.pumpAndSettle();
    expect(find.textContaining('请重新确认'), findsOneWidget);
    await tap(t, find.text('取消'));
    expect(calls, isEmpty);
    await tap(t, disconnect);
    expect(find.text('运行中 3 · 待确认 1'), findsOneWidget);
    await tap(t, find.text('断开连接'));
    expectOnly('hostDisconnect', {'token': 'ticket-office'});
  });

  testWidgets('当前电脑可以断开，重连更换票据后旧确认无效，手机不能断开', (t) async {
    await open(
      t,
      [_phone(current: false), _office(current: true)],
      state: {'remote': true, 'host': '办公室'},
    );
    await expand(t);
    await tap(t, find.byTooltip('展开这台手机的对话'));
    expect(find.byTooltip('断开这台手机的连接'), findsNothing);
    await tap(t, find.byTooltip('断开办公室的连接'));
    final stale = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '断开连接'))
        .onPressed!;
    chat.apply({
      'hosts': [_phone(current: false), _office(current: true, ticket: 'new')],
    });
    stale();
    await t.pumpAndSettle();
    expect(calls, isEmpty);
  });

  testWidgets('手指按下后设备更替、设备忙碌、当前页未确定均不能误切换', (t) async {
    await open(t, [_phone(), _office()]);
    await expand(t);
    final old = await t.startGesture(t.getCenter(find.text('办公室')));
    chat.apply({
      'hosts': [_phone(), _office(ticket: 'other')],
    });
    await t.pump();
    await old.up();
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    chat.apply({
      'hosts': [_phone(), _office(busy: true)],
    });
    await t.pumpAndSettle();
    await t.tap(find.text('办公室'));
    expect(calls, isEmpty);
    chat.apply({
      'hosts': [_phone(current: false), _office()],
    });
    await t.pumpAndSettle();
    expect(find.text('办公室'), findsNothing);
    expect(
      t.widget<ListTile>(find.widgetWithText(ListTile, '手机清单')).enabled,
      isFalse,
    );
    await tap(t, find.text('管理设备'));
    expectOnly('hosts', {});
  });

  testWidgets('窄屏大字与深色无动画下，设备操作保持可见和可点击', (t) async {
    t.platformDispatcher.textScaleFactorTestValue = 1.7;
    t.platformDispatcher.accessibilityFeaturesTestValue =
        const FakeAccessibilityFeatures(disableAnimations: true);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    addTearDown(t.platformDispatcher.clearAccessibilityFeaturesTestValue);
    const name = '创作办公室的这台电脑显示名称特别长';
    await open(
      t,
      [_phone(), _office(name: name)],
      size: const Size(300, 530),
      state: {'customTheme': true, 'dark': true},
    );
    final toggle = find.byTooltip('展开设备');
    expect(t.getSize(toggle).height, greaterThanOrEqualTo(48));
    await expand(t);
    final more = find.byTooltip('展开${name}的对话');
    expect(t.getSize(more).shortestSide, greaterThanOrEqualTo(48));
    await tap(t, more);
    await tap(t, find.byTooltip('断开${name}的连接'));
    expect(
      ModalRoute.of(t.element(find.text('断开连接')))?.transitionDuration,
      Duration.zero,
    );
    await tap(t, find.text('取消'));
    expect(t.takeException(), isNull);
    expect(calls, isEmpty);
  });

  testWidgets('跨机新建只按宿主通知打开一次选择器，普通帧刷新和往返不自动创建', (t) async {
    await open(
      t,
      [_phone(), _office()],
      size: const Size(920, 760),
      state: {'hostCompose': 'request-a', 'agentScope': 'home'},
    );
    expect(find.byType(BottomSheet), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    chat.apply({'hostCompose': 'request-a', 'draft': '继续写'});
    await t.pumpAndSettle();
    expect(find.byType(BottomSheet), findsNothing);
    chat.apply({'hostCompose': 'request-b'});
    await t.pumpAndSettle();
    expect(find.byType(BottomSheet), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    chat.apply({'hostCompose': 'request-a'});
    await t.pumpAndSettle();
    expect(find.byType(BottomSheet), findsNothing);
    expect(
      calls
          .map((e) => e.$1)
          .where({'create', 'agent', 'send', 'start'}.contains),
      isEmpty,
    );
  });

  testWidgets('新建票据到达后若下一帧前已换窗，即使返回原主机也不能补开选择器', (t) async {
    await open(t, [_phone(), _office()], size: const Size(920, 760));
    chat.apply({'hostCompose': 'request-old'});
    WidgetsBinding.instance.addPostFrameCallback((_) {
      chat.apply({
        'hosts': [_phone(current: false), _office(current: true)],
      });
    });
    await t.pumpAndSettle();
    expect(find.byType(BottomSheet), findsNothing);
    chat.apply({
      'hosts': [_phone(), _office()],
    });
    await t.pumpAndSettle();
    expect(find.byType(BottomSheet), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('会话移除后即使在下一次重绘前释放点击，也不向别的助手发送会话编号', (t) async {
    await open(t, [_phone(), _office()]);
    await expand(t);
    await office(t);
    final pick = t
        .widget<ListTile>(find.widgetWithText(ListTile, '编译项目'))
        .onTap!;
    chat.apply({
      'hosts': [
        _phone(),
        _device(
          'office',
          '办公室',
          agents: [
            {
              'id': 'other',
              'name': '其他助手',
              'sessions': [
                {'id': 'compile', 'title': '同编号'},
              ],
            },
          ],
        ),
      ],
    });
    pick();
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    await tap(t, find.text('同编号'));
    expectOnly('hostPick', {'token': 'ticket-office', 'session': 'compile'});
  });

  testWidgets('重命名期间切换同会话编号的主机，原弹窗不允许改写目标', (t) async {
    await open(t, [_phone(), _office()]);
    await t.longPress(find.text('手机清单'));
    await t.pumpAndSettle();
    await t.enterText(find.byType(TextFormField), '旧草稿');
    chat.apply({
      'hosts': [_phone(current: false), _office(current: true)],
    });
    await t.pumpAndSettle();
    await tap(t, find.text('保存'));
    expect(calls, isEmpty);
  });

  testWidgets('搜索后清空仍能回到展开位置，缩小高度不丢输入焦点', (t) async {
    await open(t, [_phone(), _office()]);
    await expand(t);
    await office(t);
    final field = find.descendant(
      of: find.byType(Drawer),
      matching: find.byType(TextField),
    );
    await t.enterText(field, '会议');
    await t.pumpAndSettle();
    final focus = FocusManager.instance.primaryFocus;
    t.view.physicalSize = const Size(390, 300);
    await t.pumpAndSettle();
    expect(FocusManager.instance.primaryFocus, same(focus));
    t.view.physicalSize = const Size(390, 850);
    await t.pumpAndSettle();
    await tap(t, find.byTooltip('清空搜索'));
    expect(find.text('编译项目'), findsOneWidget);
    await tap(t, find.text('连接或管理电脑'));
    expectOnly('hosts', {});
  });

  testWidgets('本机和电脑的任务状态更新时保留搜索和原先展开的会话', (t) async {
    await open(t, [_phone(), _office()]);
    await expand(t);
    await office(t);
    final field = find.descendant(
      of: find.byType(Drawer),
      matching: find.byType(TextField),
    );
    await t.enterText(field, '会议');
    await t.pumpAndSettle();
    chat.apply({
      'hosts': [
        {..._phone(), 'token': 'new-phone'},
        _office(running: 0, ticket: 'new-office'),
      ],
    });
    await t.pumpAndSettle();
    expect(t.widget<TextField>(field).controller!.text, '会议');
    expect(find.text('会议摘要'), findsOneWidget);
    await tap(t, find.byTooltip('清空搜索'));
    expect(find.text('编译项目'), findsOneWidget);
    await tap(t, find.text('会议摘要'));
    expectOnly('hostPick', {'token': 'new-office', 'session': 'notes'});
  });

  testWidgets('同名设备和同名对话只向手动展开的目标发送票据，当前设备列表不重复', (t) async {
    final second = {
      ..._office(),
      'kind': 'dsh',
      'id': 'second',
      'token': 'ticket-second',
    };
    final phone = _phone()..['agents'] = _office()['agents'];
    await open(t, [phone, _office(), second]);
    await expand(t);
    expect(find.text('办公室'), findsNWidgets(2));
    expect(find.text('ticket-second'), findsNothing);
    expect(find.text('编译项目'), findsNothing);
    await tap(t, find.byTooltip('展开办公室的对话').last);
    expect(find.text('编译项目'), findsOneWidget);
    await tap(t, find.text('编译项目'));
    expectOnly('hostPick', {'token': 'ticket-second', 'session': 'compile'});
  });

  testWidgets('选择设备后不会自动创建，当前设备的新对话仍走原入口', (t) async {
    await open(t, [_phone(), _office()], size: const Size(900, 750));
    await expand(t);
    await tap(t, find.text('办公室'));
    expectOnly('hostPick', {'token': 'ticket-office'});
    chat.apply({
      'remote': true,
      'host': '办公室',
      'hosts': [_phone(current: false), _office(current: true)],
    });
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    expect(find.byType(BottomSheet), findsNothing);
    await tap(t, find.byTooltip('新对话').first);
    expectOnly('create', {});
  });
}
