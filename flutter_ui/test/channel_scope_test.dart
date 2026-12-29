import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> writes;
  late List<Wire> rows;
  Future<void> tap(WidgetTester tester, String label) async {
    final target = find.text(label);
    await tester.ensureVisible(target.first);
    await tester.pumpAndSettle();
    await tester.tap(target.first);
    await tester.pumpAndSettle();
  }

  Future<void> mount(
    WidgetTester tester, {
    bool cli = false,
    bool emptyCatalog = false,
    bool rejectSend = false,
    Future<Wire> Function(Wire)? testModel,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(352, 780);
    addTearDown(tester.view.reset);
    rows = [
      {
        'id': 'account-deepseek-account',
        'revision': 'old-login',
        'provider': 'deepseek-account',
        'account': true,
        'shared': true,
        'name': 'DeepSeek 账号',
        'model': 'local/fast',
        'models': ['local/fast', 'local/pro', 'local/extra'],
        'visible': ['DSH', 'CODEX'],
        'modelAccess': {
          'CODEX': ['local/pro'],
          'DSH': ['local/fast', 'local/extra'],
        },
      },
      {
        'id': 'x',
        'provider': 'openai',
        'hasKey': true,
        'shared': true,
        'name': '已隐藏的测试渠道',
        'model': 'x/hide',
        'models': ['x/hide'],
        'visible': ['CLAUDE'],
      },
      {
        'id': 'off',
        'provider': 'openai',
        'hasKey': true,
        'shared': true,
        'enabled': false,
        'name': '已停用的测试渠道',
        'model': 'x/pause',
        'models': ['x/pause'],
      },
    ];
    writes = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubProfiles')
          return {
            'profiles': rows,
            'accessClients': ['DSH', 'CODEX', 'CLAUDE', 'ANTIGRAVITY'],
            'compatible': {
              'deepseek-account': ['CODEX', 'CLAUDE'],
              'openai': ['CLAUDE', 'CODEX'],
            },
          };
        if (method == 'hubSavedModels') {
          final row = rows.singleWhere((r) => r['id'] == args['profileId']);
          expect(args['program'], cli ? 'CODEX' : 'DSH');
          expect(args['revision'], row['revision']);
          return row['models'];
        }
        if (rejectSend && method == 'send') {
          chat.apply({'modelIssue': '渠道已暂停，请切换模型', 'modelBlocked': true});
          throw PlatformException(code: 'channel_unavailable', message: '重复提示');
        }
        if (emptyCatalog && method == 'hubCatalog')
          return {'models': <Wire>[], 'failures': <Wire>[]};
        if (method == 'hubCatalog')
          return {
            'models': [
              {
                'provider': 'deepseek-account',
                'name': '来自目录的副本',
                'label': 'DeepSeek',
                'model': 'local/fast',
              },
            ],
            'failures': [
              {'provider': 'other', 'label': '备用', 'issue': '额度不足或请求过于频繁'},
            ],
          };
        if (method == 'hubAccountState')
          return {'status': 'signedIn', 'modelCount': 3, 'modelIssue': ''};
        if (method == 'hubAccess') {
          final row = rows.firstWhere((r) => r['id'] == args['profileId']);
          row.addAll(Wire.from(args['access']));
        }
        writes.add((method, args));
        if (method == 'hubTestModel' && testModel != null)
          return testModel(args);
        return null;
      },
    );
    chat.apply({
      'id': 's',
      'agentScope': 'phone',
      'cli': cli,
      if (cli) 'modelTicket': 'scope-turn',
      'online': true,
      if (cli) ...{'program': 'CODEX', 'agent': 'Codex'},
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
  }

  Future<void> openTest(WidgetTester tester) async {
    showAccounts(tester.element(find.byType(Scaffold).first), chat);
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('渠道操作'));
    await tester.pumpAndSettle();
  }

  testWidgets('未安装助手时可选择已存模型，只有确认后发一次测试', (tester) async {
    await mount(
      tester,
      testModel: (_) async => {'ok': true, 'message': '测试成功，模型已返回文字。'},
    );
    rows = [
      rows[1]..addAll({
        'revision': 'auth',
        'editRevision': 'saved',
        'models': ['x/hide', 'x/second'],
        'agents': [],
        'visible': [],
      }),
    ];
    await openTest(tester);
    await tap(tester, '测试模型');
    expect(find.textContaining('可能消耗额度'), findsOneWidget);
    await tap(tester, 'x/hide');
    await tap(tester, 'x/second');
    expect(writes.where((w) => w.$1 == 'hubTestModel'), isEmpty);
    await tap(tester, '发送测试');
    final request = writes.singleWhere((w) => w.$1 == 'hubTestModel').$2;
    expect(request['model'], 'x/second');
    expect(request['profileId'], 'x');
    expect(request['scope'], 'phone');
    expect(request['agent'], '');
    expect(request['editRevision'], 'saved');
    expect(request['confirmed'], true);
    expect(request, isNot(contains('apiKey')));
    expect(find.textContaining('测试成功'), findsOneWidget);
    expect(
      writes.where(
        (w) => w.$1 == 'hubBindAgent' || w.$1 == 'hubSave' || w.$1 == 'send',
      ),
      isEmpty,
    );
  });

  testWidgets('测试支持中途取消，晚到的回复不再上屏', (tester) async {
    final pending = Completer<Wire>();
    await mount(tester, testModel: (_) => pending.future);
    rows = [
      rows[1]..addAll({'revision': 'r', 'noAuth': true, 'hasKey': false}),
    ];
    await openTest(tester);
    await tap(tester, '测试模型');
    await tester.tap(find.text('发送测试'));
    await tester.pump();
    await tester.tap(find.text('取消测试'));
    await tester.pumpAndSettle();
    final request = writes.singleWhere((w) => w.$1 == 'hubTestModel').$2;
    final cancel = writes.singleWhere((w) => w.$1 == 'hubCancelModelTest').$2;
    expect(cancel['lookup'], request['lookup']);
    pending.complete({'ok': true, 'message': '迟到的结果'});
    await tester.pumpAndSettle();
    expect(find.text('迟到的结果'), findsNothing);
  });

  testWidgets('未装助手也能测试已登录 DeepSeek 的模型，变更主机后不能继续', (tester) async {
    await mount(tester);
    rows = [
      rows.first..addAll({
        'provider': 'deepseek-login',
        'signedIn': true,
        'agents': [],
        'visible': [],
      }),
    ];
    await openTest(tester);
    await tap(tester, '测试模型');
    expect(find.textContaining('已有的渠道授权'), findsNothing);
    expect(find.text('发送测试'), findsOneWidget);
    chat.apply({'agentScope': 'new'});
    await tester.pumpAndSettle();
    expect(find.text('发送测试'), findsNothing);
    expect(writes.where((w) => w.$1 == 'hubTestModel'), isEmpty);
  });

  testWidgets('本机账号测试中 ChatGPT 只展示已分配的助手和模型，变更主机后不能继续', (tester) async {
    await mount(tester);
    rows = [
      rows.first..addAll({
        'provider': 'chatgpt',
        'signedIn': true,
        'agents': ['CODEX'],
      }),
    ];
    await openTest(tester);
    await tap(tester, '测试模型');
    expect(find.text('local/pro'), findsOneWidget);
    expect(find.textContaining('已有的渠道授权'), findsOneWidget);
    chat.apply({'agentScope': 'new'});
    await tester.pumpAndSettle();
    expect(find.text('发送测试'), findsNothing);
    expect(writes.where((w) => w.$1 == 'hubTestModel'), isEmpty);
  });

  for (final linked in [false, true]) {
    for (final changed in [false, true]) {
      final menu = linked ? '从本机 DSH 移除' : '删除渠道';
      final action = linked ? 'hubRemoveDsh' : 'hubDelete';
      testWidgets('$menu 核对表单版本，主机变更 $changed', (tester) async {
        await mount(tester);
        rows = [
          rows[1]..addAll({
            'linked': linked,
            'revision': 'auth',
            'editRevision': 'saved',
          }),
        ];
        showAccounts(tester.element(find.byType(Scaffold).first), chat);
        await tester.pumpAndSettle();
        await tester.tap(find.byTooltip('渠道操作'));
        await tester.pumpAndSettle();
        await tap(tester, menu);
        if (changed) {
          chat.apply({'agentScope': 'changed'});
          await tester.pumpAndSettle();
        }
        await tap(tester, linked ? '移除' : '删除');
        final calls = writes.where((call) => call.$1 == action).toList();
        if (changed) {
          expect(calls, isEmpty);
        } else {
          expect(calls.single.$2, {
            'id': 's',
            'profileId': 'x',
            'scope': 'phone',
            'revision': 'saved',
          });
        }
      });
    }
  }

  testWidgets('恢复草稿早于会话模型时禁用提交，阻断与恢复分别进入选模和发送', (tester) async {
    await mount(tester, emptyCatalog: true);
    chat.apply({
      'online': true,
      'draftReady': true,
      'loading': true,
      'checkingModel': true,
      'draft': '重启前的草稿',
    });
    await tester.pump();
    for (final patch in <Wire>[
      {},
      {'loading': false},
      {'checkingModel': false, 'draftReady': false},
    ]) {
      chat.apply(patch);
      await tester.pump();
      expect(find.byTooltip('发送'), findsNothing);
      final wait = find.byWidgetPredicate(
        (w) => w is IconButton && w.tooltip == '等待连接',
      );
      expect(tester.widget<IconButton>(wait).onPressed, isNull);
      expect(await chat.tryAction('send', {'text': chat.input.text}), isFalse);
      expect(chat.input.text, '重启前的草稿');
      expect(writes, isEmpty);
    }
    chat.apply({
      'draftReady': true,
      'checkingModel': false,
      'modelBlocked': true,
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('选择可用模型'), findsOneWidget);
    chat.apply({'modelBlocked': false, 'currentModel': 'local/fast'});
    await tester.pumpAndSettle();
    expect(find.byTooltip('发送'), findsOneWidget);
    expect(writes, isEmpty);
  });
  testWidgets('本机绑定过程不影响外部 CLI 或远程', (tester) async {
    await mount(tester);
    chat.apply({
      'checkingModel': true,
      'draftReady': false,
      'remote': true,
      'draft': '远程输入',
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('发送'), findsOneWidget);
    chat.apply({
      'remote': false,
      'cli': true,
      'program': 'CODEX',
      'live': true,
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('发送'), findsOneWidget);
  });

  testWidgets('已打开的 Agent 暂停渠道后可以直接管理，恢复后只在手动发送时提交', (tester) async {
    await mount(tester, cli: true, emptyCatalog: true);
    rows.removeWhere((row) => row['id'] != 'off');
    chat.apply({
      'live': true,
      'currentChannelId': 'off',
      'currentModel': '',
      'modelStatus': '渠道已暂停',
      'agentChannelBlocked': true,
      'draft': '继续编辑',
    });
    await tester.pumpAndSettle();
    expect(find.text('渠道已暂停'), findsOneWidget);
    expect(find.byTooltip('选择可用模型'), findsOneWidget);
    expect(await chat.tryAction('send', {'text': chat.input.text}), isFalse);
    expect(writes, isEmpty);
    await tester.tap(find.byTooltip('选择可用模型'));
    await tester.pumpAndSettle();
    await tap(tester, '管理渠道');
    expect(find.text('已停用的测试渠道'), findsOneWidget);
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(writes.single.$1, 'hubAccess');
    chat.apply({
      'currentModel': 'x/pause',
      'modelStatus': '',
      'agentChannelBlocked': false,
    });
    await tester.pageBack();
    await tester.pumpAndSettle();
    if (find.byTooltip('发送').evaluate().isEmpty) {
      await tester.pageBack();
      await tester.pumpAndSettle();
    }
    expect(chat.input.text, '继续编辑');
    expect(writes.where((item) => item.$1 == 'send'), isEmpty);
    await tester.tap(find.byTooltip('发送'));
    await tester.pumpAndSettle();
    expect(writes.last.$1, 'send');
  });

  testWidgets('当前渠道暂停时转到模型选择，恢复后仍由用户发送草稿', (tester) async {
    await mount(tester, emptyCatalog: true);
    rows.removeWhere((row) => row['id'] != 'off');
    chat.apply({
      'currentModel': '',
      'modelStatus': '渠道已暂停',
      'modelBlocked': true,
      'draft': '先保留这段文字',
    });
    await tester.pumpAndSettle();
    expect(await chat.tryAction('send', {'text': chat.input.text}), isFalse);
    await tester.tap(find.byTooltip('选择可用模型'));
    await tester.pumpAndSettle();
    expect(find.text('渠道已暂停'), findsOneWidget);
    expect(find.text('已停用的测试渠道'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    expect(find.text('主机暂未返回可选模型'), findsNothing);
    expect(find.text('填写 API Key'), findsOneWidget);
    expect(chat.input.text, '先保留这段文字');
    expect(writes, isEmpty);
    await tap(tester, '管理渠道');
    expect(find.text('已停用的测试渠道'), findsOneWidget);
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['access'], {'enabled': true});
    chat.apply({
      'currentModel': 'x/pause',
      'modelStatus': '',
      'modelBlocked': false,
    });
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(chat.input.text, '先保留这段文字');
    expect(find.byTooltip('发送'), findsOneWidget);
    expect(writes.length, 1);
    await tester.tap(find.byTooltip('发送'));
    await tester.pump();
    expect(writes.last.$1, 'send');
    expect(writes.last.$2['text'], '先保留这段文字');
  });

  testWidgets('缺少可用模型时键盘选模可进入账号登录，不先发消息', (tester) async {
    await mount(tester, emptyCatalog: true);
    rows.clear();
    chat.apply({
      'modelStatus': '模型不可用',
      'modelBlocked': true,
      'draft': '等待我确认',
    });
    await tester.pumpAndSettle();
    await tester.showKeyboard(find.byType(TextField).first);
    await tester.sendKeyDownEvent(LogicalKeyboardKey.controlLeft);
    await tester.sendKeyEvent(LogicalKeyboardKey.enter);
    await tester.sendKeyUpEvent(LogicalKeyboardKey.controlLeft);
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
    expect(find.text('主机暂未返回可选模型'), findsNothing);
    await tap(tester, '账号登录');
    expect(find.text('账号与模型'), findsOneWidget);
    expect(chat.input.text, '等待我确认');
    expect(writes.where((item) => item.$1 == 'send'), isEmpty);
  });

  testWidgets('渠道在提交时才失效时只显示宿主的恢复提示', (tester) async {
    await mount(tester, rejectSend: true);
    chat.apply({'draft': '保留内容'});
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('发送'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 240));
    expect(find.text('渠道已暂停，请切换模型'), findsOneWidget);
    expect(find.text('重复提示'), findsNothing);
    expect(chat.input.text, '保留内容');
    await tester.pumpAndSettle();
  });

  testWidgets('本机渠道状态不阻断远程主机或其他 CLI', (tester) async {
    await mount(tester);
    chat.apply({'modelBlocked': true, 'remote': true, 'draft': '远程'});
    await tester.pumpAndSettle();
    expect(find.byTooltip('发送'), findsOneWidget);
    await tap(tester, '切换模型');
    expect(find.text('管理渠道'), findsNothing);
    expect(find.text('账号登录'), findsNothing);
    expect(find.text('填写 API Key'), findsNothing);
    await tester.pageBack();
    await tester.pumpAndSettle();
    chat.apply({
      'cli': true,
      'live': true,
      'remote': false,
      'program': 'CODEX',
      'draft': '另一个助手',
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('发送'), findsOneWidget);
    expect(await chat.tryAction('send', {'text': chat.input.text}), isTrue);
    expect(writes.last.$1, 'send');
  });

  testWidgets('暂停渠道后选模页不再显示当前模型，恢复时显示渠道和同名模型', (tester) async {
    await mount(tester);
    chat.apply({
      'modelStatus': '渠道已暂停',
      'currentModel': '',
      'currentProvider': '',
    });
    await tester.pumpAndSettle();
    await tap(tester, '切换模型');
    expect(find.text('渠道已暂停'), findsOneWidget);
    expect(find.textContaining('当前模型'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    await tester.pageBack();
    await tester.pumpAndSettle();
    chat.apply({
      'modelStatus': '',
      'currentProvider': 'deepseek-account',
      'currentModel': 'local/fast',
    });
    await tester.pumpAndSettle();
    await tap(tester, 'local/fast');
    expect(find.text('当前模型  local/fast'), findsOneWidget);
    expect(find.text('当前渠道  DeepSeek 账号'), findsOneWidget);
    expect(find.text('渠道已暂停'), findsNothing);
  });

  testWidgets('账号分配页可直接重选下架的默认模型，选定后才提交', (tester) async {
    await mount(tester, cli: true);
    rows
      ..clear()
      ..add({
        'id': 'key',
        'revision': 'new',
        'provider': 'openai',
        'name': '个人渠道',
        'agents': ['CODEX'],
        'visible': ['CODEX'],
        'needsChoice': ['CODEX'],
        'shared': true,
        'model': 'local/basic',
        'models': ['local/basic', 'local/better'],
      });
    await tap(tester, '登录 / API Key');
    await tap(tester, '按 Agent');
    await tap(tester, '重新选择模型');
    await tester.tap(find.widgetWithText(ListTile, '个人渠道'));
    await tester.pumpAndSettle();
    expect(writes.where((w) => w.$1 == 'hubBindAgent'), isEmpty);
    await tap(tester, 'local/better');
    expect(writes.singleWhere((w) => w.$1 == 'hubBindAgent').$2, {
      'id': 's',
      'program': 'CODEX',
      'scope': 'phone',
      'profileId': 'key',
      'revision': 'new',
      'model': 'local/better',
    });
  });

  testWidgets('账号页内选模直接切回渠道页，不再压入第二个账号页面', (tester) async {
    await mount(tester, emptyCatalog: true);
    rows.removeWhere((row) => row['id'] != 'off');
    chat.apply({'modelStatus': '未向 DSH 开放', 'modelBlocked': true});
    await tester.pumpAndSettle();
    await tap(tester, '登录 / API Key');
    await tap(tester, '按 Agent');
    await tap(tester, '切换模型');
    await tap(tester, '管理渠道');
    expect(find.text('已停用的测试渠道'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('账号与模型'), findsNothing);
    expect(find.text('登录 / API Key'), findsOneWidget);
  });
  testWidgets('重答与分支先选可用模型，分享仍可直接使用', (tester) async {
    await mount(tester, emptyCatalog: true);
    rows.clear();
    chat.apply({
      'modelStatus': '请选择模型',
      'modelBlocked': true,
      'draft': '不替我发送',
      'history': [
        {'seq': 1, 'user': true, 'text': '你好'},
        {'seq': 4, 'text': '你好呀'},
      ],
    });
    await tester.pumpAndSettle();
    for (final name in ['重新回答', '从这里继续']) {
      await tester.tap(find.byTooltip('回答操作'));
      await tester.pumpAndSettle();
      await tap(tester, name);
      expect(find.text('请选择模型'), findsOneWidget);
      expect(find.text('账号登录'), findsOneWidget);
      await tester.pageBack();
      await tester.pumpAndSettle();
    }
    expect(chat.input.text, '不替我发送');
    expect(writes, isEmpty);
    await tester.tap(find.byTooltip('回答操作'));
    await tester.pumpAndSettle();
    await tap(tester, '分享文字');
    expect(writes.single.$1, 'shareReply');
  });
  testWidgets('两个渠道使用同一模型时只标明当前渠道，不猜测来源', (tester) async {
    await mount(tester);
    rows.insert(0, {
      'id': 'another',
      'provider': 'openai',
      'hasKey': true,
      'shared': true,
      'name': '另一个渠道',
      'model': 'local/fast',
      'models': ['local/fast'],
      'visible': ['DSH'],
    });
    chat.apply({
      'currentProvider': 'douya-another',
      'currentModel': 'local/fast',
    });
    await tester.pumpAndSettle();
    await tap(tester, 'local/fast');
    expect(find.text('当前渠道  另一个渠道'), findsOneWidget);
    expect(find.text('当前渠道  DeepSeek 账号'), findsNothing);
  });

  testWidgets('助手会话仍按实际渠道打勾，修改新会话默认项不会挪动已有会话的勾选', (tester) async {
    await mount(tester, cli: true);
    rows.add({
      'id': 'next',
      'name': '下次使用',
      'provider': 'openai',
      'hasKey': true,
      'model': 'local/pro',
      'models': ['local/pro'],
      'shared': true,
      'agents': ['CODEX'],
      'visible': ['CODEX'],
    });
    chat.apply({
      'currentModel': 'local/pro',
      'currentChannelId': 'account-deepseek-account',
    });
    await tester.pumpAndSettle();
    await tap(tester, 'local/pro');
    expect(find.text('当前渠道  DeepSeek 账号'), findsOneWidget);
    expect(find.text('当前渠道  下次使用'), findsNothing);
    expect(find.byIcon(Icons.check_circle_rounded), findsOneWidget);
  });
  for (final useCli in [true, false]) {
    testWidgets('全部模型按当前会话和渠道打勾，未选择的同名渠道不打勾，CLI $useCli', (t) async {
      await mount(t, cli: useCli, emptyCatalog: true);
      final models = List.generate(8, (i) => 'test/model-$i');
      rows = [
        for (final id in ['a', 'b'])
          {
            'id': id,
            'revision': 'rev-$id',
            'provider': 'openai',
            'hasKey': true,
            'shared': true,
            'name': '测试渠道$id',
            'model': models.first,
            'models': models,
            'visible': ['DSH', 'CODEX'],
          },
      ];
      chat.apply({
        'currentModel': models.last,
        if (useCli) 'currentChannelId': 'a' else 'currentProvider': 'douya-a',
      });
      await t.pumpAndSettle();
      await tap(t, models.last);
      for (final id in ['a', 'b']) {
        final open = find.byTooltip('获取测试渠道${id}的更多模型');
        await t.ensureVisible(open);
        await t.pumpAndSettle();
        await t.tap(open);
        await t.pumpAndSettle();
        final panel = find.byType(BottomSheet).last;
        final search = find.descendant(
          of: panel,
          matching: find.byType(TextField),
        );
        for (final model in [models.first, models.last]) {
          await t.enterText(search, model);
          await t.pumpAndSettle();
          final tile = find.descendant(
            of: panel,
            matching: find.widgetWithText(ListTile, model),
          );
          expect(
            t.widget<ListTile>(tile).selected,
            id == 'a' && model == models.last,
          );
        }
        await t.binding.handlePopRoute();
        await t.pumpAndSettle();
      }
      expect(writes, isEmpty);
    });
  }

  testWidgets('无来源时同名模型不冒充已选择', (tester) async {
    await mount(tester);
    chat.apply({'currentModel': 'local/fast', 'currentProvider': ''});
    await tester.pumpAndSettle();
    await tap(tester, 'local/fast');
    expect(find.byIcon(Icons.check_circle_rounded), findsNothing);
    expect(find.textContaining('当前渠道'), findsNothing);
  });
  testWidgets('账号登录后主会话只展示授权的模型，同名主机副本只保留一份并展示取模错误', (tester) async {
    await mount(tester);
    await tap(tester, '切换模型');
    expect(find.text('来自目录的副本'), findsNothing);
    expect(find.text('local/fast'), findsOneWidget);
    expect(find.text('local/extra'), findsOneWidget);
    expect(find.text('local/pro'), findsNothing);
    expect(find.text('x/hide'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    expect(find.text('额度不足或请求过于频繁'), findsOneWidget);
    await tap(tester, 'local/extra');
    expect(writes.single.$1, 'hubApplyDsh');
    expect(writes.single.$2['model'], 'local/extra');
    expect(writes.single.$2['profileId'], 'account-deepseek-account');
    expect(writes.single.$2['scope'], 'phone');
    expect(writes.single.$2['revision'], 'old-login');
  });
  testWidgets('可用模型少于渠道模型时从选模页直接调整范围，保留草稿和当前选择', (tester) async {
    await mount(tester, cli: true);
    chat.apply({'draft': '保留问题'});
    await tester.pumpAndSettle();
    await tap(tester, '切换模型');
    expect(find.text('local/extra'), findsNothing);
    expect(find.text('管理渠道'), findsOneWidget);
    await tap(tester, '可选 1 / 3');
    expect(find.text('可见范围'), findsOneWidget);
    await tap(tester, 'Codex');
    await tap(tester, 'local/extra');
    await tap(tester, '确定（2）');
    await tap(tester, '保存');
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['scope'], 'phone');
    expect(writes.single.$2['revision'], 'old-login');
    expect(writes.single.$2['access']['modelAccess']['CODEX'], [
      'local/pro',
      'local/extra',
    ]);
    expect(find.text('local/extra'), findsOneWidget);
    expect(find.text('local/fast'), findsNothing);
    expect(chat.input.text, '保留问题');
  });

  testWidgets('按助手只看已选可叠加搜索，保留筛选外的模型和其他助手的范围', (tester) async {
    await mount(tester, cli: true);
    tester.view.physicalSize = const Size(320, 568);
    rows.first['modelNames'] = {'local/extra': '推理模型'};
    await tester.pumpAndSettle();
    await tap(tester, '切换模型');
    await tap(tester, '可选 1 / 3');
    await tap(tester, 'Codex');
    expect(find.text('已选 1 / 3'), findsOneWidget);
    await tap(tester, '只看已选');
    expect(find.text('清空已选'), findsOneWidget);
    expect(find.text('取消全选'), findsNothing);
    expect(find.text('local/pro'), findsOneWidget);
    expect(find.text('local/fast'), findsNothing);
    expect(find.text('推理模型'), findsNothing);
    expect(find.text('x/hide'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    final search = find.widgetWithText(TextField, '搜索模型');
    await tester.enterText(search, '推理');
    await tester.pumpAndSettle();
    expect(find.text('已选模型中没有匹配项'), findsOneWidget);
    tester.view.physicalSize = const Size(320, 235);
    await tester.pumpAndSettle();
    expect(find.text('推理'), findsOneWidget);
    expect(find.text('已选模型中没有匹配项'), findsOneWidget);
    tester.view.physicalSize = const Size(320, 568);
    await tester.pumpAndSettle();
    expect(find.text('推理'), findsOneWidget);
    await tap(tester, '只看已选');
    await tap(tester, '推理模型');
    await tap(tester, '只看已选');
    expect(find.text('推理模型'), findsOneWidget);
    expect(find.text('local/pro'), findsNothing);
    expect(find.text('已选 2 / 3'), findsOneWidget);
    await tap(tester, '确定（2）');
    expect(writes, isEmpty);
    await tap(tester, '保存');
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['access'], {
      'visible': ['DSH', 'CODEX'],
      'modelAccess': {
        'DSH': ['local/fast', 'local/extra'],
        'CODEX': ['local/pro', 'local/extra'],
      },
    });
    expect(tester.takeException(), isNull);
  });

  testWidgets('在已选视图取消最后一个模型后可退出且不改授权，重新打开重置筛选', (tester) async {
    await mount(tester, cli: true);
    await tap(tester, '切换模型');
    await tap(tester, '可选 1 / 3');
    await tap(tester, 'Codex');
    await tap(tester, '只看已选');
    await tap(tester, 'local/pro');
    expect(find.text('尚未选择模型'), findsOneWidget);
    expect(find.text('已选 0 / 3'), findsOneWidget);
    await tap(tester, '重置筛选');
    expect(find.text('local/fast'), findsOneWidget);
    expect(find.text('已选 0 / 3'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    await tap(tester, 'Codex');
    expect(find.text('已选 1 / 3'), findsOneWidget);
    expect(find.text('local/fast'), findsOneWidget);
    expect(writes, isEmpty);
  });

  testWidgets('调整渠道范围时切换主机不得把旧表单写入新主机', (tester) async {
    await mount(tester, cli: true);
    await tap(tester, '切换模型');
    await tap(tester, '可选 1 / 3');
    chat.apply({'agentScope': 'another'});
    await tester.pumpAndSettle();
    await tap(tester, '保存');
    expect(writes, isEmpty);
  });

  testWidgets('选择离线本机账号不提交换模、不清草稿', (tester) async {
    await mount(tester, cli: true);
    chat.apply({'online': false, 'installed': true});
    await tester.pumpAndSettle();
    chat.input.text = '未发送';
    await tap(tester, '切换模型');
    await tap(tester, 'local/pro');
    expect(find.text('本机 DSH 尚未运行'), findsOneWidget);
    expect(find.text('独立登录'), findsOneWidget);
    expect(find.text('选择 Agent'), findsOneWidget);
    await tap(tester, '取消');
    expect(writes, isEmpty);
    expect(chat.input.text, '未发送');
    expect(chat.id, 's');
  });

  testWidgets('Codex 只显示已开放的账号模型，不会回退到默认或其他助手的选择', (tester) async {
    await mount(tester, cli: true);
    await tap(tester, '切换模型');
    expect(find.text('local/pro'), findsOneWidget);
    expect(find.text('local/extra'), findsNothing);
    expect(find.text('local/fast'), findsNothing);
    expect(find.text('x/hide'), findsNothing);
    expect(find.text('x/pause'), findsNothing);
    await tap(tester, 'local/pro');
    await tap(tester, '确认切换');
    expect(writes.single.$1, 'hubSelectCli');
    expect(writes.single.$2['model'], 'local/pro');
    expect(writes.single.$2['revision'], 'old-login');
    expect(writes.single.$2['scope'], 'phone');
  });
  testWidgets('离线暂停已关联的渠道时显示待同步，仍不出现在可选列表', (tester) async {
    await mount(tester);
    rows[2]['linked'] = true;
    rows[2]['awaitingDsh'] = true;
    chat.apply({'online': false});
    await tester.pumpAndSettle();
    await tap(tester, '登录 / API Key');
    expect(find.text('待同步 DSH · 已暂停'), findsOneWidget);
    await tap(tester, '切换模型');
    expect(find.text('x/pause'), findsNothing);
  });
  testWidgets('停留在账号页重连时等待真实的同步回执，原位清除待同步提示', (tester) async {
    await mount(tester);
    rows[2]['linked'] = true;
    rows[2]['awaitingDsh'] = true;
    chat.apply({'online': false, 'channelRevision': 0});
    await tester.pumpAndSettle();
    await tap(tester, '登录 / API Key');
    expect(find.text('待同步 DSH · 已暂停'), findsOneWidget);
    chat.apply({'online': true});
    await tester.pumpAndSettle();
    expect(find.text('待同步 DSH · 已暂停'), findsOneWidget);
    rows = [
      rows[0],
      rows[1],
      {...rows[2], 'awaitingDsh': false},
    ];
    chat.apply({'channelRevision': 1});
    await tester.pumpAndSettle();
    expect(find.text('待同步 DSH · 已暂停'), findsNothing);
    expect(find.text('已暂停'), findsOneWidget);
    expect(find.text('账号与模型'), findsOneWidget);
    expect(writes, isEmpty);
  });

  testWidgets('编辑授权使用最新表单版本，启动助手仍固定凭据版本', (tester) async {
    await mount(tester, cli: true);
    rows.first['editRevision'] = 'fresh-editor';
    await tap(tester, '切换模型');
    await tap(tester, '可选 1 / 3');
    await tap(tester, 'Codex');
    await tap(tester, 'local/extra');
    await tap(tester, '确定（2）');
    await tap(tester, '保存');
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['revision'], 'fresh-editor');
    expect(rows.first['revision'], 'old-login');
  });

  testWidgets('Antigravity 默认关闭，批量切换保留现状，单独开放须绑定版本和主机', (tester) async {
    await mount(tester);
    rows.first.addAll({
      'id': 'new-test',
      'revision': 'current-r',
      'provider': 'deepseek-login',
      'name': '合成账号',
      'signedIn': true,
      'canGrantAntigravity': true,
      'antigravity': false,
      'visible': ['DSH', 'CODEX', 'CLAUDE', 'ANTIGRAVITY'],
    });
    await tap(tester, '登录 / API Key');
    await tap(tester, '合成账号');
    final control = find.byType(Switch).last;
    await tester.ensureVisible(control);
    expect(tester.widget<Switch>(control).value, false);
    await tap(tester, '其他所有助手');
    await tap(tester, '其他所有助手');
    expect(tester.widget<Switch>(control).value, false);
    await tester.ensureVisible(control);
    await tester.tap(control);
    await tester.pumpAndSettle();
    await tap(tester, '保存');
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['scope'], 'phone');
    expect(writes.single.$2['revision'], 'current-r');
    expect(writes.single.$2['access']['antigravity'], true);
    expect(writes.single.$2['access']['visible'], contains('ANTIGRAVITY'));
  });

  testWidgets('当前目录只剩授权的模型时原样确认仍保留范围', (tester) async {
    await mount(tester);
    rows.first.addAll({
      'model': 'local/pro',
      'models': ['local/pro'],
      'modelAccess': {
        'CODEX': ['local/pro'],
      },
    });
    await tap(tester, '登录 / API Key');
    await tap(tester, 'DeepSeek 账号');
    await tap(tester, 'Codex');
    await tap(tester, '确定（1）');
    await tap(tester, '保存');
    final access = writes.last.$2['access'] as Map;
    expect(access['modelAccess']['CODEX'], ['local/pro']);
    expect(access, isNot(contains('editedLimits')));
  });

  testWidgets('未开放助手的模型选择从零开始，只有明确选中的模型才对它可见', (tester) async {
    await mount(tester);
    rows.first.addAll({
      'visible': ['DSH'],
      'modelAccess': <String, List<String>>{},
    });
    await tap(tester, '登录 / API Key');
    await tap(tester, 'DeepSeek 账号');
    await tap(tester, 'Codex');
    expect(find.text('已选 0 / 3'), findsOneWidget);
    await tap(tester, 'local/pro');
    await tap(tester, '确定（1）');
    expect(writes, isEmpty);
    await tap(tester, '保存');
    final access = writes.single.$2['access'] as Map;
    expect(access['visible'], ['DSH', 'CODEX']);
    expect(access['modelAccess']['CODEX'], ['local/pro']);
  });

  testWidgets('隐藏的助手不预选以前的授权，退出选择不更改记录', (tester) async {
    await mount(tester);
    rows.first['visible'] = ['DSH'];
    await tap(tester, '登录 / API Key');
    await tap(tester, 'DeepSeek 账号');
    await tap(tester, 'Codex');
    expect(find.text('已选 0 / 3'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    await tap(tester, '保存');
    final access = writes.single.$2['access'] as Map;
    expect(access['visible'], ['DSH']);
    expect(access['modelAccess']['CODEX'], ['local/pro']);
  });

  for (final hidden in [true, false]) {
    testWidgets('分两次勾满当前模型仍保留白名单，起初隐藏为 $hidden', (tester) async {
      await mount(tester);
      if (hidden) rows.first['visible'] = ['DSH'];
      await tap(tester, '登录 / API Key');
      await tap(tester, 'DeepSeek 账号');
      await tap(tester, 'Codex');
      if (hidden) await tap(tester, 'local/pro');
      await tap(tester, 'local/fast');
      await tap(tester, '确定（2）');
      await tap(tester, 'Codex');
      await tap(tester, 'local/extra');
      await tap(tester, '确定（3）');
      await tap(tester, '保存');
      final access = writes.single.$2['access'] as Map;
      expect(
        access['modelAccess']['CODEX'],
        unorderedEquals(['local/pro', 'local/fast', 'local/extra']),
      );
      expect(access['modelAccess']['DSH'], ['local/fast', 'local/extra']);
    });
  }

  testWidgets('原模型暂时下架后再次开启可见性不自动开放其他模型', (tester) async {
    await mount(tester);
    rows.first.addAll({
      'visible': ['DSH'],
      'modelAccess': {'CODEX': <String>[]},
    });
    await tap(tester, '登录 / API Key');
    await tap(tester, 'DeepSeek 账号');
    await tap(tester, '全部助手');
    await tap(tester, '保存');
    expect(writes.last.$2['access']['modelAccess']['CODEX'], isEmpty);
  });

  testWidgets('总开关不改变模型范围，按助手设置可见范围后持久化', (tester) async {
    await mount(tester);
    await tap(tester, '登录 / API Key');
    await tester.tap(find.byType(Switch).first);
    await tester.pumpAndSettle();
    expect(writes.single.$1, 'hubAccess');
    expect(writes.single.$2['access'], {'enabled': false});
    await tap(tester, 'DeepSeek 账号');
    await tap(tester, 'Codex');
    await tap(tester, 'local/extra');
    await tap(tester, '确定（2）');
    await tap(tester, '保存');
    expect(writes.last.$2['access'], {
      'visible': ['DSH', 'CODEX'],
      'modelAccess': {
        'DSH': ['local/fast', 'local/extra'],
        'CODEX': ['local/pro', 'local/extra'],
      },
    });
    expect(rows.first['enabled'], false);
    expect(tester.takeException(), isNull);
  });
}
