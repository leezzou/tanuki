import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

const _session = <String, dynamic>{
  'id': 'one',
  'host': '手机',
  'agent': 'Codex',
  'program': 'CODEX',
  'cli': true,
  'localExtensions': true,
  'agentToolsAvailable': true,
};

const _request = <String, dynamic>{
  'request': 'action-1',
  'title': '新建项目文件',
  'target': '示例 / test.py',
  'detail': 'print(1)',
  'extra': '不可展示的附加字段',
};

void main() {
  test('审批只暴露明确字段，离开本机上下文后旧审批不能复活', () {
    for (final change in <Wire>[
      {'remote': true},
      {'relayOnly': true},
      {'sshOnly': true},
      {'archived': true},
      {'cli': false},
      {'agentToolsAvailable': false},
      {'localExtensions': false},
      {'program': 'CLAUDE'},
      {'host': '另一台手机'},
      {'id': 'two'},
    ]) {
      final chat = ChatModel();
      chat.apply({..._session, 'localToolRequest': _request});
      expect(chat.localToolRequest?['request'], 'action-1');
      chat.apply(change);
      expect(chat.localToolRequest, isNull, reason: change.toString());
      chat.apply({
        ..._session,
        'remote': false,
        'relayOnly': false,
        'sshOnly': false,
        'archived': false,
      });
      expect(chat.localToolRequest, isNull, reason: change.toString());
      chat.apply({'localToolRequest': _request});
      expect(
        chat.localToolRequest?.keys,
        unorderedEquals(['request', 'title', 'target', 'detail']),
      );
      chat.dispose();
    }
  });

  test('合法快照不可变，重复通知复用原身份，已处理编号不会覆盖后续新请求', () {
    final chat = ChatModel();
    chat.apply({..._session, 'localToolRequest': _request});
    final original = chat.localToolRequest!;
    expect(() => original['detail'] = 'tamper', throwsUnsupportedError);
    chat.apply({
      'localToolRequest': {..._request, 'extra': '新的隐藏字段'},
    });
    expect(chat.localToolRequest, same(original));
    chat.finishLocalRequest(original);
    chat.apply({'localToolRequest': _request});
    expect(chat.localToolRequest, isNull);
    chat.apply({
      'localToolRequest': {..._request, 'request': 'action-2'},
    });
    final next = chat.localToolRequest;
    chat.finishLocalRequest(original);
    chat.apply({'localToolRequest': _request});
    expect(chat.localToolRequest, same(next));
    expect(next?['request'], 'action-2');
    chat.apply({
      'localToolRequest': {..._request, 'request': ' '},
    });
    expect(chat.localToolRequest, isNull);
    chat.dispose();
  });

  late ChatModel chat;
  late List<(String, Wire)> calls;

  Future<void> open(
    WidgetTester tester, {
    bool tools = false,
    bool empty = false,
    String program = 'CODEX',
    double scale = 1.5,
    Completer<bool>? delayed,
    bool longList = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 624);
    addTearDown(tester.view.reset);
    tester.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    calls = [];
    final items = <Wire>[
      for (final (code, name) in [
        ('CLAUDE', 'Claude Code'),
        ('CODEX', 'Codex'),
        ('OPENCODE', 'OpenCode'),
        ('GEMINI', 'Gemini CLI'),
        ('GOOSE', 'Goose'),
        ('QWEN', 'Qwen Code'),
        ('PI', 'Pi'),
      ])
        {
          'program': code,
          'title': name,
          'browser': 'off',
          'files': 'off',
          'runtime': 'off',
          'phone': 'off',
          'revision': 3,
          'projectRevision': 4,
        },
    ];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubExtDecision' && delayed != null)
          return delayed.future;
        if (method == 'hubExtDevices') return {'items': items};
        if (method == 'hubExtAccess') {
          final row = items.singleWhere(
            (item) => item['program'] == args['program'],
          );
          expect(args['revision'], row['revision']);
          row[args['kind'] as String] = args['mode'];
          row['revision'] = (row['revision'] as int) + 1;
          return {'items': items};
        }
        if (method == 'hubExtLocalProjects') {
          final item = items.singleWhere(
            (it) => it['program'] == args['program'],
          );
          return {
            'projectRevision': item['projectRevision'],
            'project': item['project'],
            'projects': empty
                ? <String>[]
                : [
                    '关闭',
                    '示例',
                    '另一个项目',
                    if (longList)
                      for (var i = 0; i < 85; i++) '项目-$i',
                  ],
          };
        }
        if (method == 'hubExtLocalProject') {
          final item = items.singleWhere(
            (it) => it['program'] == args['program'],
          );
          item['projectRevision']++;
          item['project'] = args['project'];
          return {
            'projectRevision': item['projectRevision'],
            'project': item['project'],
            'projects': ['示例'],
          };
        }
        return true;
      },
    );
    chat.apply({..._session, 'program': program});
    await tester.pumpWidget(DouyaApp(chat: chat));
    if (tools) showAgentTools(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
  }

  Iterable<Wire> sent(String method) =>
      calls.where((e) => e.$1 == method).map((e) => e.$2);
  Future<void> tap(WidgetTester t, String label) async {
    final f = find.text(label).last;
    await t.ensureVisible(f);
    await t.pumpAndSettle();
    await t.tap(f);
    await t.pumpAndSettle();
  }

  testWidgets('本机版本查询默认关闭，按助手单独确认，可立即撤销', (t) async {
    await open(t, tools: true);
    await tap(t, '版本查询');
    expect(find.text('允许 Codex 查询开发工具版本？'), findsOneWidget);
    expect(find.textContaining('每次都要你确认'), findsOneWidget);
    await tap(t, '取消');
    expect(sent('hubExtAccess'), isEmpty);
    await tap(t, '版本查询');
    await tap(t, '允许');
    expect(sent('hubExtAccess').single, {
      'id': 'one',
      'program': 'CODEX',
      'revision': 3,
      'kind': 'runtime',
      'mode': 'confirm',
    });
    await tap(t, '版本查询');
    expect(sent('hubExtAccess').last, {
      'id': 'one',
      'program': 'CODEX',
      'revision': 4,
      'kind': 'runtime',
      'mode': 'off',
    });
    expect(t.takeException(), isNull);
  });

  testWidgets('窄屏直接找到项目，切换授权对象后须明确确认，撤销只影响指定助手', (t) async {
    await open(t, tools: true);
    expect(find.text('项目文件').hitTestable(), findsOneWidget);
    await tap(t, 'Codex');
    await tap(t, 'Claude Code');
    await tap(t, '项目文件');
    await tap(t, '示例');
    expect(sent('hubExtLocalProject'), isEmpty);
    expect(find.textContaining('Claude Code'), findsWidgets);
    await tap(t, '取消');
    expect(sent('hubExtLocalProject'), isEmpty);
    await tap(t, '项目文件');
    await tap(t, '示例');
    await tap(t, '确认授权');
    expect(sent('hubExtLocalProject').single, {
      'id': 'one',
      'program': 'CLAUDE',
      'revision': 4,
      'project': '示例',
    });
    await tap(t, '撤销');
    expect(sent('hubExtLocalProject').last, {
      'id': 'one',
      'program': 'CLAUDE',
      'revision': 5,
      'project': null,
    });
    expect(t.takeException(), isNull);
  });

  testWidgets('项目列表为空时可直接进入文件管理器，不产生授权', (t) async {
    await open(t, tools: true, empty: true);
    await tap(t, '项目文件');
    await tap(t, '打开文件管理器');
    expect(sent('files'), hasLength(1));
    expect(sent('hubExtLocalProject'), isEmpty);
  });

  testWidgets('助手不在可用列表时不会默认为其他助手管理权限', (t) async {
    await open(t, tools: true, program: 'OTHER');
    expect(find.text('选择助手'), findsOneWidget);
    expect(find.text('项目文件'), findsNothing);
    await tap(t, 'Claude Code');
    expect(find.text('项目文件'), findsOneWidget);
  });

  testWidgets('项目确认期间切换程序，撤下旧项目内容且禁止提交', (t) async {
    await open(t, tools: true);
    await tap(t, '项目文件');
    await tap(t, '示例');
    chat.apply({'program': 'GOOSE', 'agent': 'Goose'});
    await t.pumpAndSettle();
    expect(find.text('确认授权'), findsNothing);
    expect(find.text('示例'), findsNothing);
    expect(sent('hubExtLocalProject'), isEmpty);
  });

  testWidgets('键盘收起后保留草稿，审批完成与宿主回包之间不能重复提交', (t) async {
    await open(t);
    await t.enterText(find.byType(TextField), '未发送的草稿');
    chat.keyboardPixels.value = 330;
    chat.apply({'localToolRequest': _request});
    await t.pumpAndSettle();
    expect(t.testTextInput.isVisible, isFalse);
    chat.keyboardPixels.value = 0;
    await t.pumpAndSettle();
    expect(find.text('不可展示的附加字段'), findsNothing);
    await tap(t, '查看并确认');
    expect(find.text('print(1)'), findsOneWidget);
    expect(sent('hubExtDecision'), isEmpty);
    await tap(t, '仅允许这一次');
    expect(sent('hubExtDecision').single, {
      'id': 'one',
      'request': 'action-1',
      'allow': true,
    });
    expect(find.text('查看并确认').hitTestable(), findsNothing);
    expect(find.text('拒绝').hitTestable(), findsNothing);
    chat.apply({'localToolRequest': null});
    await t.pumpAndSettle();
    expect(chat.input.text, '未发送的草稿');
    expect(t.takeException(), isNull);
  });

  testWidgets('审批能直达工具权限，撤权后不再展示或提交旧请求', (t) async {
    await open(t);
    chat.apply({'localToolRequest': _request});
    await t.pumpAndSettle();
    await tap(t, '工具权限');
    expect(find.text('项目文件'), findsOneWidget);
    chat.apply({'localToolRequest': null});
    await t.pumpAndSettle();
    chat.navigator.currentState!.pop();
    await t.pumpAndSettle();
    expect(find.text('查看并确认'), findsNothing);
    expect(sent('hubExtDecision'), isEmpty);
  });

  testWidgets('预览中撤权或同编号请求正文更换时隐藏详情，不向新请求传递同意', (t) async {
    await open(t);
    for (final next in [
      null,
      {..._request, 'detail': 'print(2)'},
    ]) {
      chat.apply({'localToolRequest': _request});
      await t.pumpAndSettle();
      await tap(t, '查看并确认');
      chat.apply({'localToolRequest': next});
      await t.pumpAndSettle();
      expect(find.text('仅允许这一次'), findsNothing);
      expect(find.text('print(1)'), findsNothing);
      expect(find.text('print(2)'), findsNothing);
      await tap(t, '关闭');
      expect(sent('hubExtDecision'), isEmpty);
      chat.apply({'localToolRequest': null});
      await t.pumpAndSettle();
    }
  });

  testWidgets('审批期间切换会话，不能把旧决定提交给新助手', (t) async {
    await open(t);
    chat.apply({'localToolRequest': _request});
    await t.pumpAndSettle();
    await tap(t, '查看并确认');
    chat.apply({
      ..._session,
      'id': 'two',
      'program': 'GOOSE',
      'agent': 'Goose',
    });
    await t.pumpAndSettle();
    expect(find.text('仅允许这一次'), findsNothing);
    expect(find.text('print(1)'), findsNothing);
    expect(sent('hubExtDecision'), isEmpty);
    chat.apply({
      'localToolRequest': {..._request, 'request': 'action-2'},
    });
    await t.pumpAndSettle();
    await tap(t, '拒绝');
    expect(sent('hubExtDecision').single, {
      'id': 'two',
      'request': 'action-2',
      'allow': false,
    });
  });

  testWidgets('大量项目可搜索，名为关闭的项目也必须完整确认', (t) async {
    await open(t, tools: true, longList: true, scale: 1.75);
    await tap(t, '项目文件');
    await t.enterText(find.byType(TextField), '关闭');
    chat.keyboardPixels.value = 320;
    await t.pumpAndSettle();
    expect(find.text('示例'), findsNothing);
    await tap(t, '关闭');
    chat.keyboardPixels.value = 0;
    await t.pumpAndSettle();
    expect(sent('hubExtLocalProject'), isEmpty);
    await tap(t, '确认授权');
    expect(sent('hubExtLocalProject').single['project'], '关闭');
    expect(t.takeException(), isNull);
  });

  testWidgets('审批尚未提交时新请求到达，旧回执不能关闭新卡', (t) async {
    final pending = Completer<bool>();
    await open(t, delayed: pending);
    chat.apply({'localToolRequest': _request});
    await t.pumpAndSettle();
    await tap(t, '拒绝');
    chat.apply({
      'localToolRequest': {
        ..._request,
        'request': 'action-2',
        'title': '读取项目文件',
      },
    });
    await t.pumpAndSettle();
    pending.complete(true);
    await t.pumpAndSettle();
    expect(find.text('读取项目文件'), findsOneWidget);
    expect(sent('hubExtDecision').single['request'], 'action-1');
    await tap(t, '查看并确认');
    await tap(t, '仅允许这一次');
    expect(sent('hubExtDecision').last['request'], 'action-2');
    expect(sent('hubExtDecision').last['allow'], isTrue);
  });

  testWidgets('大字号键盘切换时仍可审阅长文本，撤权及时收起内容', (t) async {
    await open(t, scale: 1.9);
    chat.apply({
      'localToolRequest': {..._request, 'detail': 'print(1)\n' * 100},
    });
    await t.pumpAndSettle();
    await tap(t, '查看并确认');
    for (final height in [260, 350, 430, 250, 0]) {
      chat.keyboardPixels.value = height;
      await t.pump();
      expect(t.takeException(), isNull);
    }
    chat.apply({'agentToolsAvailable': false});
    await t.pumpAndSettle();
    expect(find.text('仅允许这一次'), findsNothing);
    expect(find.byType(SelectableText), findsNothing);
    expect(sent('hubExtDecision'), isEmpty);
  });

  testWidgets('预览弹出时连续点击和取消都不等于同意', (t) async {
    await open(t);
    chat.apply({'localToolRequest': _request});
    await t.pumpAndSettle();
    await t.tap(find.text('查看并确认'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 50));
    await t.tap(find.text('仅允许这一次'), warnIfMissed: false);
    await t.pumpAndSettle();
    expect(sent('hubExtDecision'), isEmpty);
    chat.navigator.currentState!.pop();
    await t.pumpAndSettle();
    expect(sent('hubExtDecision'), isEmpty);
    expect(find.text('查看并确认'), findsOneWidget);
  });

  testWidgets('从聊天页更多功能直达项目权限，减少动画时仍能逐次确认', (t) async {
    await open(t);
    chat.apply({'reduceMotion': true});
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('更多功能'));
    await t.pumpAndSettle();
    expect(find.text('工具权限').hitTestable(), findsOneWidget);
    await tap(t, '工具权限');
    expect(find.text('项目文件').hitTestable(), findsOneWidget);
    await tap(t, '项目文件');
    await tap(t, '示例');
    expect(sent('hubExtLocalProject'), isEmpty);
    await tap(t, '确认授权');
    expect(sent('hubExtLocalProject').single['project'], '示例');
    chat.navigator.currentState!.pop();
    await t.pumpAndSettle();
    chat.apply({'localToolRequest': _request});
    await t.pumpAndSettle();
    await tap(t, '查看并确认');
    await tap(t, '仅允许这一次');
    expect(sent('hubExtDecision').single['allow'], isTrue);
  });

  testWidgets('审批显示方向控制符，不解析参数中的富文本或隐藏元数据', (t) async {
    await open(t);
    chat.apply({
      'localToolRequest': {
        ..._request,
        'target': '示例 / test\u202Etxt',
        'detail': '[确认](custom://url)\u2067',
      },
    });
    await t.pumpAndSettle();
    await tap(t, '查看并确认');
    expect(find.text(r'示例 / test\u202etxt'), findsWidgets);
    expect(find.text(r'[确认](custom://url)\u2067'), findsOneWidget);
    expect(find.text('不可展示的附加字段'), findsNothing);
    expect(sent('hubExtDecision'), isEmpty);
  });
}
