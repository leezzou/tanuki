// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

const _one = {
  'id': 'a',
  'cwd': 'Qwen Code',
  'program': 'QWEN',
  'title': '检查代码',
  'external': true,
  'archived': false,
  'connection': 'A:1',
  'live': true,
  'running': true,
};
const _two = {
  'id': 'b',
  'cwd': 'Codex',
  'program': 'CODEX',
  'title': '检查代码',
  'external': true,
  'archived': false,
  'connection': 'B:2',
  'live': true,
};
const _update = {
  'program': 'QWEN',
  'state': 'INSTALLED',
  'version': '0.9.8',
  'targetVersion': '0.10.0',
  'source': 'ONLINE',
};
const _base = {
  'id': 'a',
  'cli': true,
  'live': true,
  'running': true,
  'program': 'QWEN',
  'host': '本机',
  'online': true,
  'agentScope': 'pool',
  'agent': 'Qwen Code',
  'title': '检查代码',
  'agentSetup': [_update],
  'sessions': [_one, _two],
};

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  Future<void> mount(
    WidgetTester tester, {
    Wire extras = const {},
    double width = 375,
    double scale = 1,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = Size(width, 812);
    addTearDown(tester.view.reset);
    calls = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
      },
    );
    chat.apply({..._base, ...extras});
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpWidget(DouyaApp(chat: chat));
    if (extras['loading'] == true) {
      await tester.pump(const Duration(milliseconds: 420));
    } else {
      await tester.pumpAndSettle();
    }
  }

  Future<void> tap(WidgetTester t, Finder f) async {
    await t.ensureVisible(f);
    await t.pumpAndSettle();
    await t.tap(f);
    await t.pumpAndSettle();
  }

  List<(String, Wire)> lifecycle() => calls
      .where(
        (c) => const {
          'agentUpdates',
          'installAgent',
          'updateAgent',
          'archiveAgent',
          'archiveAgents',
          'closeAgent',
          'stop',
          'agent',
          'hubStop',
          'hubCheck',
        }.contains(c.$1),
      )
      .toList();

  testWidgets('运行中包括等待输入的 Agent，直接关闭这一行不会误删归档', (t) async {
    await mount(
      t,
      extras: {
        'running': false,
        'sessions': [
          {..._two, 'title': '空闲的 Codex'},
          {
            ..._one,
            'title': '已关闭的助手',
            'live': false,
            'running': false,
            'archived': true,
          },
        ],
      },
    );
    chat.openDrawer();
    await t.pumpAndSettle();
    await tap(t, find.text('运行中'));
    expect(find.text('空闲的 Codex'), findsOneWidget);
    expect(find.textContaining('已打开'), findsOneWidget);
    expect(find.text('已关闭的助手'), findsNothing);
    await tap(t, find.byTooltip('关闭此 Agent'));
    await tap(t, find.text('确认关闭'));
    expect(lifecycle().single.$1, 'archiveAgent');
    expect(lifecycle().single.$2['target'], 'b');
    expect(lifecycle().single.$2['connection'], 'B:2');
  });

  testWidgets('同名草稿显示摘要和归档入口，搜索后恢复正确的会话', (t) async {
    final saved = {
      ..._two,
      'live': false,
      'archived': true,
      'title': 'Codex',
      'hasDraft': true,
    };
    await mount(
      t,
      width: 320,
      extras: {
        'running': false,
        'sessions': [
          {...saved, 'id': 'first', 'draftHint': '核对订单'},
          {...saved, 'id': 'second', 'draftHint': '整理计划'},
        ],
      },
    );
    chat.openDrawer();
    await t.pumpAndSettle();
    await tap(t, find.text('已归档'));
    expect(find.textContaining('核对订单'), findsOneWidget);
    expect(find.textContaining('整理计划'), findsOneWidget);
    final input = find.descendant(
      of: find.byType(Drawer),
      matching: find.byType(TextField),
    );
    await t.enterText(input, '计划');
    await t.pumpAndSettle();
    expect(find.textContaining('核对订单'), findsNothing);
    await tap(t, find.textContaining('整理计划'));
    final pick = calls.singleWhere((c) => c.$1 == 'resumeAgent');
    expect(pick.$2['target'], 'second');
    expect(pick.$2.containsKey('draftHint'), isFalse);
    expect(t.takeException(), isNull);
  });

  testWidgets('启动等待也可被取消，确认后只关闭所选的连接', (t) async {
    await mount(
      t,
      extras: {
        'running': false,
        'loading': true,
        'live': false,
        'sessions': [
          {..._one, 'loading': true, 'live': false, 'running': false},
        ],
      },
    );
    await t.tap(find.byTooltip('关闭 Agent'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 420));
    await t.tap(find.text('确认关闭'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 420));
    expect(lifecycle().single.$1, 'archiveAgent');
    expect(lifecycle().single.$2['connection'], 'A:1');
  });

  testWidgets('本机关闭提示使用助手名，不能拿项目路径当助手名', (t) async {
    await mount(
      t,
      extras: {
        'sessions': [
          {..._one, 'cwd': '/workspaces'},
          {..._two, 'cwd': '/workspaces/sample'},
        ],
      },
    );
    await tap(t, find.byTooltip('关闭 Agent'));
    expect(find.text('关闭 Qwen Code？'), findsOneWidget);
    expect(find.text('关闭 /workspaces？'), findsNothing);
    await tap(t, find.text('取消'));
    expect(lifecycle(), isEmpty);
  });

  testWidgets('当前 Agent 可关闭，二次确认中断回复，绝不顺带删除历史或关闭同名成员', (t) async {
    await mount(t);
    await tap(t, find.byTooltip('关闭 Agent'));
    expect(find.textContaining('当前回复'), findsOneWidget);
    expect(find.text('彻底删除'), findsNothing);
    await tap(t, find.text('取消'));
    expect(lifecycle(), isEmpty);
    await tap(t, find.byTooltip('更多功能'));
    await tap(t, find.text('关闭 Agent'));
    await tap(t, find.text('确认关闭'));
    expect(lifecycle().single.$1, 'archiveAgent');
    expect(lifecycle().single.$2, {
      'id': 'a',
      'target': 'a',
      'scope': 'pool',
      'connection': 'A:1',
    });
  });

  testWidgets('对话工具可联网检查并直接更新正在回答的程序，只发确认的两个版本号', (t) async {
    await mount(t);
    await tap(t, find.byTooltip('更多功能'));
    await tap(t, find.text('更新 Agent'));
    expect(lifecycle().single.$1, 'agentUpdates');
    expect(lifecycle().single.$2['program'], 'QWEN');
    expect(find.textContaining('0.9.8 → 0.10.0'), findsOneWidget);
    await tap(t, find.byTooltip('更新 Qwen Code'));
    expect(find.textContaining('下一条消息'), findsOneWidget);
    expect(lifecycle(), hasLength(1));
    await tap(t, find.text('确认更新'));
    expect(lifecycle().map((e) => e.$1), ['agentUpdates', 'updateAgent']);
    expect(lifecycle().last.$2, {
      'id': 'a',
      'scope': 'pool',
      'program': 'QWEN',
      'version': '0.9.8',
      'targetVersion': '0.10.0',
    });
    chat.apply({
      'agentSetup': [
        {
          ..._update,
          'state': 'DOWNLOAD',
          'received': 6,
          'total': 10,
          'elapsed': 2,
        },
      ],
    });
    await t.pump();
    expect(find.textContaining('60%'), findsOneWidget);
    expect(find.byTooltip('更新 Qwen Code'), findsNothing);
    chat.apply({
      'agentSetup': [
        {..._update, 'version': '0.10.0', 'updated': true},
      ],
    });
    await t.pumpAndSettle();
    expect(find.textContaining('已更新'), findsOneWidget);
    expect(find.byTooltip('更新 Qwen Code'), findsNothing);
  });

  testWidgets('运行列表可单独关后台与全部关闭，旧确认不能中断新一轮', (t) async {
    await mount(t);
    await tap(t, find.byTooltip('切换 Agent'));
    expect(find.text('关闭'), findsNWidgets(2));
    await tap(t, find.text('关闭').last);
    await tap(t, find.text('确认关闭'));
    expect(lifecycle().single.$2['target'], 'b');
    await tap(t, find.text('关闭全部'));
    chat.apply({
      'sessions': [
        _one,
        {..._two, 'connection': 'B:3'},
      ],
    });
    await t.pump();
    await tap(t, find.text('确认关闭'));
    expect(lifecycle(), hasLength(1));
    await tap(t, find.text('关闭全部'));
    await tap(t, find.text('确认关闭'));
    expect(lifecycle().last.$1, 'archiveAgents');
    expect(lifecycle().last.$2['connections'], {'a': 'A:1', 'b': 'B:3'});
  });

  testWidgets('相同名字的主机重连后不执行旧更新确认，远端不提供本机停止操作', (t) async {
    await mount(t, extras: {'remote': true, 'sshOnly': true, 'online': false});
    await tap(t, find.byTooltip('切换 Agent'));
    expect(find.text('关闭 DSH'), findsNothing);
    await tap(t, find.byTooltip('更新 Qwen Code'));
    chat.apply({'agentScope': 'replacement'});
    await t.pump();
    await tap(t, find.text('确认更新'));
    expect(lifecycle(), isEmpty);
  });

  testWidgets('检查失败保留启动，不把网络不可用显示为最新，窄屏可检查和关闭', (t) async {
    await mount(
      t,
      width: 320,
      scale: 1.45,
      extras: {
        'agentSetup': [
          {..._update, 'source': 'OFFLINE', 'targetVersion': '0.9.8'},
          {'program': 'CUSTOM', 'state': 'AVAILABLE'},
        ],
      },
    );
    await tap(t, find.byTooltip('切换 Agent'));
    expect(find.textContaining('未能检查更新'), findsOneWidget);
    expect(find.textContaining('已是最新'), findsNothing);
    expect(find.byTooltip('更新 自定义 CLI'), findsNothing);
    await tap(t, find.text('检查更新'));
    expect(lifecycle().single.$1, 'agentUpdates');
    expect(t.takeException(), isNull);
  });

  testWidgets('本机 DSH 提供检查和停止入口，停止服务和关闭外部 Agent 分开', (t) async {
    await mount(
      t,
      extras: {
        'id': 'dsh',
        'cli': false,
        'agent': 'DSH',
        'program': '',
        'running': false,
        'dsh': '0.3.0',
        'installed': true,
      },
    );
    await tap(t, find.byTooltip('更多功能'));
    await tap(t, find.text('更新 DSH'));
    expect(find.text('运行环境'), findsOneWidget);
    expect(find.text('关闭全部'), findsOneWidget);
    expect(lifecycle().single.$1, 'hubCheck');
    await tap(t, find.text('停止本机服务'));
    expect(lifecycle().last.$1, 'hubStop');
    expect(lifecycle().length, 2);
  });
}
