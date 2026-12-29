import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

class _InboxSource extends ChatModel {
  final calls = <(String, Wire)>[];
  Future<bool> Function()? pending;

  @override
  Future<bool> tryAction(String method, Wire args) {
    calls.add((method, args));
    return pending?.call() ?? Future.value(true);
  }

  void publish(List<Wire> items, [Wire settings = const {}]) => apply({
    'tasks': {
      'items': items,
      'system': true,
      'watch': false,
      'available': true,
      'starting': false,
      'problem': '',
      ...settings,
    },
  });
}

Wire _job(
  String id,
  String state, {
  int time = 10000,
  bool phone = false,
  Wire extra = const {},
}) => {
  'key': 'private-ticket-$id',
  'host': phone ? 'opaque-phone' : 'opaque-office',
  'device': phone ? '手机' : '书房电脑',
  'title': id,
  'agent': phone ? 'DSH' : 'Codex',
  'state': state,
  'time': time,
  'detail': state == 'waiting' ? '工具权限' : '',
  'online': true,
  'canOpen': true,
  'unread': state == 'waiting',
  'mode': 'inherit',
  'agentMode': 'inherit',
  'hostMode': 'inherit',
  'effective': 'attention',
  ...extra,
};

void main() {
  late _InboxSource chat;
  final wait = _job('整理报告', 'waiting');
  final run = _job('更新索引', 'running', phone: true, time: 60000);

  Future<void> open(
    WidgetTester t,
    List<Wire> items, {
    Wire flags = const {},
    Size size = const Size(390, 820),
    double scale = 1,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    chat = _InboxSource()..publish(items, flags);
    await t.pumpWidget(
      DouyaApp(
        chat: chat,
        startPage: const Scaffold(body: Text('原会话页面')),
      ),
    );
    chat.navigator.currentState!.push(
      MaterialPageRoute<void>(builder: (_) => TaskInbox(chat: chat)),
    );
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, Finder target) async {
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  testWidgets('没有任务时隐藏无效筛选，收到首个审批后可直接定位', (t) async {
    await open(t, []);
    expect(find.text('暂无任务'), findsOneWidget);
    expect(find.byType(TextField), findsNothing);
    expect(find.text('全部设备'), findsNothing);
    expect(find.byTooltip('通知设置'), findsOneWidget);
    chat.publish([wait]);
    await t.pumpAndSettle();
    expect(find.byType(TextField), findsOneWidget);
    await tap(t, find.text('去会话确认'));
    expect(chat.calls.single.$2, {'op': 'open', 'key': wait['key']});
  });

  testWidgets('搜索时任务全部移除仍可清除筛选', (t) async {
    await open(t, [run]);
    await t.enterText(find.byType(TextField), '更新');
    chat.publish([]);
    await t.pumpAndSettle();
    expect(find.text('没有匹配的任务'), findsOneWidget);
    await tap(t, find.text('清除筛选'));
    expect(find.text('暂无任务'), findsOneWidget);
    expect(find.byType(TextField), findsNothing);
  });

  testWidgets('待确认置顶，点击只定位原会话，宿主成功后才关闭', (t) async {
    await open(t, [run, wait]);
    expect(find.text('审批收件箱'), findsOneWidget);
    expect(
      t.getTopLeft(find.text('整理报告')).dy,
      lessThan(t.getTopLeft(find.text('更新索引')).dy),
    );
    expect(find.text('批准'), findsNothing);
    expect(find.text('允许'), findsNothing);
    expect(find.bySemanticsLabel(RegExp('未读')), findsWidgets);
    chat.pending = () async => false;
    await tap(t, find.text('整理报告'));
    expect(find.text('任务中心'), findsOneWidget);
    expect(chat.calls.single.$1, 'tasks');
    expect(chat.calls.single.$2, {'op': 'open', 'key': 'private-ticket-整理报告'});
    final pending = Completer<bool>();
    chat.pending = () => pending.future;
    await t.tap(find.text('整理报告'));
    await t.pump();
    await t.tap(find.text('整理报告'));
    await t.pump();
    expect(chat.calls.length, 2);
    expect(find.text('原会话页面'), findsNothing);
    pending.complete(true);
    await t.pumpAndSettle();
    expect(find.text('原会话页面'), findsOneWidget);
  });

  testWidgets('搜索与设备筛选交集随快照变化，失败包含中断，过滤不泄漏设备编号', (t) async {
    final fail = _job('测试失败', 'failed');
    final stop = _job('流程中断', 'interrupted', phone: true);
    final complete = _job('生成文档', 'completed', phone: true);
    final items = [run, wait, fail, stop, complete];
    await open(t, items, size: const Size(1024, 960));
    await tap(t, find.text('失败').first);
    expect(find.text('流程中断'), findsOneWidget);
    expect(find.text('测试失败'), findsOneWidget);
    expect(find.text('整理报告'), findsNothing);
    await tap(t, find.byTooltip('筛选设备'));
    await tap(t, find.text('手机').last);
    expect(find.text('流程中断'), findsOneWidget);
    expect(find.text('测试失败'), findsNothing);
    await tap(t, find.text('全部').first);
    await t.enterText(find.byType(TextField), '  dSh   索引 ');
    await t.pumpAndSettle();
    expect(find.text('更新索引'), findsOneWidget);
    expect(find.text('生成文档'), findsNothing);
    chat.publish([wait, fail]);
    await t.pumpAndSettle();
    expect(find.text('更新索引'), findsNothing);
    expect(find.text('整理报告'), findsNothing);
    await tap(t, find.text('清除筛选'));
    expect(find.text('整理报告'), findsOneWidget);
    await t.enterText(find.byType(TextField), 'opaque-office');
    await t.pumpAndSettle();
    expect(find.text('整理报告'), findsNothing);
    expect(chat.calls, isEmpty);
  });

  testWidgets('离线不可打开时禁用跳转，允许打开本机历史，隐藏敏感字段及未知状态', (t) async {
    final stale = _job(
      '暂时不可达',
      'waiting',
      extra: {
        'online': false,
        'canOpen': false,
        'detail': 'Bearer synthetic-details',
        'token': 'other-secret',
      },
    );
    final saved = _job(
      '本地记录',
      'completed',
      phone: true,
      extra: {'online': false},
    );
    await open(
      t,
      [saved, stale, _job('不展示', 'future')],
      flags: {'available': false},
    );
    expect(find.textContaining('离线'), findsWidgets);
    expect(find.text('不展示'), findsNothing);
    expect(find.textContaining('private-ticket'), findsNothing);
    expect(find.textContaining('opaque-'), findsNothing);
    expect(find.textContaining('synthetic-details'), findsNothing);
    expect(find.textContaining('other-secret'), findsNothing);
    await t.tap(find.text('暂时不可达'));
    await t.pumpAndSettle();
    expect(chat.calls, isEmpty);
    await tap(t, find.text('本地记录'));
    expect(chat.calls.single.$2, {'op': 'open', 'key': 'private-ticket-本地记录'});
  });

  testWidgets('三级通知按宿主值继承，切换层级不误改其他范围，任务失效后不可继续操作', (t) async {
    await open(t, [wait]);
    await tap(t, find.byTooltip('任务通知'));
    expect(find.textContaining('生效'), findsOneWidget);
    for (final (level, current, next, value) in [
      ('session', '跟随助手', '关闭通知', 'off'),
      ('agent', '跟随设备', '仅待确认', 'attention'),
      ('host', '跟随默认', '待确认和结果', 'results'),
    ]) {
      await tap(t, find.text(current).last);
      await tap(t, find.text(next).last);
      expect(chat.calls.last.$2, {
        'op': 'mode',
        'key': wait['key'],
        'level': level,
        'value': value,
      });
    }
    expect(chat.calls.length, 3);
    chat.publish([
      {...wait, 'mode': 'off', 'effective': 'off'},
    ]);
    await t.pumpAndSettle();
    await tap(t, find.text('关闭通知').last);
    await tap(t, find.text('跟随助手').last);
    expect(chat.calls.last.$2, {
      'op': 'mode',
      'key': wait['key'],
      'level': 'session',
      'value': 'inherit',
    });
    chat.publish([run]);
    await t.pumpAndSettle();
    expect(find.text('任务已失效'), findsOneWidget);
    expect(find.text('跟随设备'), findsNothing);
  });

  testWidgets('后台接收需告知常驻通知，取消无动作，开关只反映宿主回执', (t) async {
    await open(t, []);
    await tap(t, find.byTooltip('通知设置'));
    await tap(t, find.text('后台接收'));
    expect(find.textContaining('常驻通知'), findsWidgets);
    await tap(t, find.text('取消'));
    expect(chat.calls, isEmpty);
    await tap(t, find.text('后台接收'));
    await tap(t, find.text('开启'));
    expect(chat.calls.single.$2, {'op': 'watch', 'value': true});
    expect(
      t.widget<SwitchListTile>(find.byType(SwitchListTile)).value,
      isFalse,
    );
    chat.publish([], {'watch': true});
    await t.pumpAndSettle();
    await tap(t, find.text('后台接收'));
    expect(chat.calls.last.$2, {'op': 'watch', 'value': false});
    chat.publish([], {
      'available': false,
      'system': false,
      'problem': 'Bearer fabricated-value',
    });
    await t.pumpAndSettle();
    expect(
      t.widget<SwitchListTile>(find.byType(SwitchListTile)).onChanged,
      isNull,
    );
    expect(find.textContaining('fabricated-value'), findsNothing);
    await tap(t, find.text('系统通知'));
    expect(chat.calls.last.$2, {'op': 'system'});
  });

  testWidgets('后台接收确认过程中条件失效，不发送过时授权', (t) async {
    await open(t, [run]);
    await tap(t, find.byTooltip('通知设置'));
    await tap(t, find.text('后台接收'));
    chat.publish([run], {'available': false});
    await t.pumpAndSettle();
    await tap(t, find.text('开启'));
    expect(chat.calls, isEmpty);
  });

  testWidgets('极窄大字和短横屏不会溢出，列表状态变动保留搜索', (t) async {
    final title = List.filled(12, '审查报告').join();
    final row = _job(
      title,
      'waiting',
      extra: {'device': title, 'agent': title},
    );
    await open(t, [row], size: const Size(320, 560), scale: 1.6);
    await tap(t, find.byTooltip('任务通知'));
    expect(t.takeException(), isNull);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    t.view.physicalSize = const Size(760, 300);
    await t.pumpAndSettle();
    await t.enterText(find.byType(TextField), '审查');
    chat.publish([
      {...row, 'state': 'completed'},
    ]);
    await t.pumpAndSettle();
    expect(t.takeException(), isNull);
    expect(t.widget<TextField>(find.byType(TextField)).controller!.text, '审查');
  });

  testWidgets('同名设备按编号区分，运行中的任务优先，冲突票据不可操作', (t) async {
    final done = _job(
      '已归档',
      'completed',
      time: 900000,
      extra: {'device': '手机'},
    );
    await open(t, [
      done,
      run,
      wait,
      {...wait, 'host': 'other'},
    ]);
    expect(find.text('整理报告'), findsNothing);
    expect(
      t.getTopLeft(find.text('更新索引')).dy,
      lessThan(t.getTopLeft(find.text('已归档')).dy),
    );
    await tap(t, find.byTooltip('筛选设备'));
    await tap(t, find.text('手机 · 2').last);
    expect(find.text('更新索引'), findsOneWidget);
    expect(find.text('已归档'), findsNothing);
    await tap(t, find.byTooltip('任务通知'));
    expect(find.text('此设备 · 手机 · 2'), findsOneWidget);
    expect(chat.calls, isEmpty);
  });

  testWidgets('新通知重置筛选并置顶目标，刷新和重复通知保留筛选，返回仅清除最新高亮', (t) async {
    final done = _job('汇总完成', 'completed', time: 100);
    final selected = {...done, 'highlight': true};
    await open(t, [wait, run, done]);
    await tap(t, find.byTooltip('筛选设备'));
    await tap(t, find.text('手机').last);
    await tap(t, find.text('运行中').first);
    await t.enterText(find.byType(TextField), '索引');
    await t.pumpAndSettle();
    expect(find.text('汇总完成'), findsNothing);

    chat.publish([wait, run, selected], {'open': 'private-launch-a'});
    await t.pumpAndSettle();
    expect(
      t.widget<TextField>(find.byType(TextField)).controller!.text,
      isEmpty,
    );
    expect(find.textContaining('来自通知'), findsOneWidget);
    expect(find.textContaining('private-launch'), findsNothing);
    expect(
      t.getTopLeft(find.text('汇总完成')).dy,
      lessThan(t.getTopLeft(find.text('审批收件箱')).dy),
    );
    expect(find.text('整理报告'), findsOneWidget);
    expect(find.text('更新索引'), findsOneWidget);
    expect(chat.calls, isEmpty);

    await t.enterText(find.byType(TextField), '汇总');
    for (final event in ['', 'private-launch-a']) {
      chat.publish([wait, run, selected], {'open': event});
      await t.pumpAndSettle();
      expect(find.text('整理报告'), findsNothing);
      expect(
        t.widget<TextField>(find.byType(TextField)).controller!.text,
        '汇总',
      );
    }
    chat.publish(
      [
        {...wait, 'highlight': true},
        run,
        done,
      ],
      {'open': 'private-launch-b'},
    );
    await t.pumpAndSettle();
    expect(find.text('整理报告'), findsOneWidget);
    expect(chat.calls, isEmpty);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(chat.calls.single.$2, {'op': 'dismiss', 'id': 'private-launch-b'});
  });

  testWidgets('收到通知后返回顶部，不自动执行，进入会话时不重复回执', (t) async {
    final history = List.generate(25, (i) => _job('归档 $i', 'completed'));
    final marked = {...wait, 'highlight': true};
    await open(t, [run, ...history], flags: {'open': 'old-event'});
    await t.drag(find.byType(CustomScrollView).first, const Offset(0, -920));
    await t.pumpAndSettle();
    expect(find.text('更新索引').hitTestable(), findsNothing);
    chat.publish([run, ...history, marked], {'open': 'new-event'});
    await t.pumpAndSettle();
    expect(find.text('整理报告').hitTestable(), findsOneWidget);
    expect(chat.calls, isEmpty);
    await tap(t, find.text('整理报告'));
    expect(chat.calls.single.$2, {'op': 'open', 'key': wait['key']});
    expect(find.text('原会话页面'), findsOneWidget);
  });

  testWidgets('通知打开页首后收到 shown 回执，仍能按原事件取消标记', (t) async {
    final marked = {...wait, 'highlight': true};
    await open(t, [marked], flags: {'open': 'initial-event'});
    chat.publish([marked], {'open': ''});
    await t.pumpAndSettle();
    expect(find.textContaining('来自通知'), findsOneWidget);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(chat.calls.single.$2, {'op': 'dismiss', 'id': 'initial-event'});
  });

  testWidgets('迟到的旧定位回执不会关闭新通知所在页面', (t) async {
    final pending = Completer<bool>();
    await open(t, [wait, run], flags: {'open': 'event-a'});
    chat.pending = () => pending.future;
    await t.tap(find.text('整理报告'));
    await t.pump();
    chat.publish(
      [
        wait,
        {...run, 'highlight': true},
      ],
      {'open': 'event-b'},
    );
    await t.pump();
    pending.complete(true);
    await t.pumpAndSettle();
    expect(find.text('任务中心'), findsOneWidget);
    expect(find.textContaining('来自通知'), findsOneWidget);
    expect(chat.calls.single.$2, {'op': 'open', 'key': wait['key']});
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(chat.calls.last.$2, {'op': 'dismiss', 'id': 'event-b'});
  });

  testWidgets('主页通知路径只回执一次 shown，点击同一条通知不叠加路由', (t) async {
    chat = _InboxSource()
      ..apply({
        'id': 'here',
        'agent': 'DSH',
        'online': true,
        'live': true,
        'sessions': [
          {'id': 'here', 'title': '聊天页'},
        ],
      });
    final marked = {...wait, 'highlight': true};
    chat.publish([marked], {'open': 'launch-once'});
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
    expect(find.byType(TaskInbox), findsOneWidget);
    expect(find.text('整理报告'), findsOneWidget);
    final calls = chat.calls.where((call) => call.$1 == 'tasks');
    expect(calls.single.$2, {'op': 'shown', 'id': 'launch-once'});
    chat.publish([marked], {'open': 'launch-once'});
    await t.pumpAndSettle();
    expect(calls, hasLength(1));
    chat.publish([marked], {'open': ''});
    await t.pumpAndSettle();
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(find.byType(TaskInbox), findsNothing);
    expect(calls.last.$2, {'op': 'dismiss', 'id': 'launch-once'});
  });
}
