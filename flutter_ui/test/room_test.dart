// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  final calls = <(String, Wire)>[];
  late ChatModel chat;
  Future<void> mount(
    WidgetTester tester, {
    bool empty = false,
    List<Wire> history = const [],
  }) async {
    calls.clear();
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(370, 785);
    addTearDown(tester.view.reset);
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubLaunchOptions') return {'profiles': []};
        calls.add((method, args));
        return null;
      },
    );
    chat.apply({
      'id': 'base',
      'host': 'test',
      'parallelToken': 'r1',
      'parallelRounds': history,
      'sessions': [
        if (!empty)
          for (final id in ['Codex', 'Qwen'])
            {
              'id': id,
              'external': true,
              'live': true,
              'cwd': id,
              'title': id,
              'connection': 'pipe-$id',
            },
      ],
    });
    await tester.pumpWidget(MaterialApp(home: PeerPage(chat: chat)));
  }

  Future<void> tap(WidgetTester tester, String label) async {
    final target = find.text(label).last;
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  testWidgets('分工缺失不分发，开启自动汇总仍需确认接收人和范围', (tester) async {
    await mount(tester);
    await tap(tester, '分工做');
    await tap(tester, '全选空闲');
    await tester.enterText(find.byType(TextField).first, '检查模块');
    await tester.pump();
    await tap(tester, '发送给 2 个 Agent');
    expect(calls, isEmpty);
    await tester.enterText(find.byType(TextField).at(1), '看配置');
    await tester.enterText(find.byType(TextField).at(2), '看测试');
    await tester.pump();
    await tap(tester, '自动汇总');
    await tap(tester, 'Codex');
    await tap(tester, '发送给 2 个 Agent');
    expect(calls, isEmpty);
    expect(find.text('等待确认'), findsOneWidget);
    expect(find.text('正在分发…'), findsNothing);
    expect(find.textContaining('6000'), findsOneWidget);
    await tap(tester, '取消');
    expect(calls, isEmpty);
    await tap(tester, '发送给 2 个 Agent');
    await tap(tester, '确认并发送');
    expect(calls.single.$1, 'parallel');
    expect(calls.single.$2['assignments'], {'Codex': '看配置', 'Qwen': '看测试'});
    expect(calls.single.$2['summaryBy'], 'Codex');
    expect(calls.single.$2['shareResults'], true);
  });

  testWidgets('再进入能查看执行状态，停止使用轮次标识', (tester) async {
    await mount(
      tester,
      history: [
        {
          'id': 'r1',
          'active': true,
          'task': '查问题',
          'mode': 'independent',
          'members': [
            {'id': 'Codex', 'name': 'Codex', 'state': 'done', 'answer': '结果甲'},
            {'id': 'Qwen', 'name': 'Qwen', 'state': 'running'},
          ],
        },
      ],
    );
    expect(find.text('查问题'), findsWidgets);
    expect(find.text('结果甲'), findsWidgets);
    await tap(tester, '停止本轮');
    expect(calls.single.$1, 'parallelStop');
    expect(calls.single.$2['roundId'], 'r1');
  });

  testWidgets('无成员引导与窄屏不溢出', (tester) async {
    await mount(tester, empty: true);
    expect(find.text('添加第一个 Agent'), findsOneWidget);
    tester.view.physicalSize = const Size(240, 180);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  });

  testWidgets('没有会话时可就地启动外部 Agent，选择器不切换当前对话', (tester) async {
    await mount(tester, empty: true);
    chat.apply({
      'agentReady': true,
      'agentScope': 'phone',
      'agentSetup': [
        {'program': 'QWEN', 'state': 'INSTALLED'},
      ],
    });
    await tap(tester, '添加第一个 Agent');
    expect(find.text('DSH'), findsNothing);
    await tap(tester, 'Qwen Code');
    expect(calls.map((call) => call.$1), ['agentInventory', 'parallelAdd']);
    expect(calls.last.$2, {
      'id': 'base',
      'program': 'QWEN',
      'scope': 'phone',
      'useDefault': true,
    });
    expect(find.byType(PeerPage), findsOneWidget);
  });

  testWidgets('确认时主机发生变化后又切回也不会转发', (tester) async {
    await mount(tester);
    await tap(tester, '全选空闲');
    await tester.enterText(find.byType(TextField), '计划');
    await tester.pump();
    await tap(tester, '自动汇总');
    await tap(tester, 'Codex');
    await tap(tester, '发送给 2 个 Agent');
    chat.apply({'host': '另一台', 'remote': true});
    chat.apply({'host': 'test', 'remote': false});
    await tester.pumpAndSettle();
    await tap(tester, '确认并发送');
    expect(calls, isEmpty);
  });

  testWidgets('同名成员可分辨，窄屏不溢出，刷新正文不清空分工', (tester) async {
    await mount(tester);
    chat.apply({
      'sessions': [
        for (final s in chat.sessions) {...s, 'cwd': 'Qwen', 'title': 'Qwen'},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.text('Qwen #1'), findsOneWidget);
    expect(find.text('Qwen #2'), findsOneWidget);
    await tap(tester, '分工做');
    await tap(tester, '全选空闲');
    await tester.enterText(find.byType(TextField).at(1), '核对文档');
    chat.apply({'stream': '额外的普通会话正文'});
    tester.view.physicalSize = const Size(240, 180);
    await tester.pumpAndSettle();
    expect(find.text('核对文档'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets('宿主完成一轮后展示答案，新一轮关闭旧汇总授权', (tester) async {
    await mount(tester);
    await tap(tester, '全选空闲');
    await tester.enterText(find.byType(TextField), '写测试');
    await tester.pump();
    await tap(tester, '发送给 2 个 Agent');
    expect(calls.single.$2['shareResults'], false);
    expect(calls.single.$2.containsKey('summaryBy'), false);
    chat.apply({
      'parallelToken': 'r2',
      'parallelRevision': 1,
      'parallelRounds': [
        {
          'id': 'r1',
          'task': '写测试',
          'active': false,
          'members': [
            {'id': 'Codex', 'name': 'Codex', 'state': 'done', 'answer': '新增断言'},
            {'id': 'Qwen', 'name': 'Qwen', 'state': 'error'},
          ],
          'summary': {
            'id': 'Codex',
            'name': 'Codex',
            'state': 'done',
            'answer': '本轮汇总',
          },
        },
      ],
    });
    await tester.pumpAndSettle();
    expect(find.text('本轮汇总'), findsOneWidget);
    await tap(tester, '新一轮');
    expect(find.text('关闭 · 各自保留结果'), findsOneWidget);
    expect(find.text('发送给 0 个 Agent'), findsOneWidget);
  });
}
