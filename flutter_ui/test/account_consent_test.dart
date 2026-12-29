import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  late List<Wire> rows;
  late Wire state;

  Wire account({
    String id = 'fixture-entry',
    bool active = true,
    bool renew = true,
    bool assigned = false,
    bool ready = true,
  }) => {
    'id': id,
    'revision': 'checked-version',
    'name': '本机测试账号',
    'model': 'example/model',
    'models': ready ? ['example/model', 'example/another'] : <String>[],
    'provider': 'deepseek-login',
    'account': true,
    'signedIn': active,
    'available': active && ready,
    'shared': true,
    'enabled': true,
    'visible': [if (assigned) 'CODEX'],
    'agents': [if (assigned) 'CODEX'],
    'canRenew': renew,
  };

  Future<void> mount(
    WidgetTester tester, {
    Wire? row,
    bool codex = false,
    Completer<void>? linked,
    bool idle = false,
    Future<Wire> Function(Wire)? retryDeepSeek,
  }) async {
    tester.view.physicalSize = const Size(320, 620);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    rows = [if (row != null) row];
    calls = [];
    state = {'stage': 'idle'};
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubProfiles' || method == 'hubLaunchOptions') {
          return {
            'profiles': rows,
            if (linked != null) 'refreshDshAccount': true,
            'accessClients': ['DSH', 'CODEX', 'CLAUDE'],
            'deepSeekState': state,
            'compatible': {
              'deepseek-login': ['CODEX', 'CLAUDE'],
            },
          };
        }
        if (method == 'hubAccountState') {
          await linked!.future;
          return {'status': 'signedIn'};
        }
        if (method == 'hubDeepSeekStart') {
          state = {'stage': 'pending', 'canCancel': true};
          return state;
        }
        if (method == 'hubDeepSeekState') return state;
        if (method == 'hubTestModel') return {'ok': true, 'message': '测试成功'};
        if (method == 'hubDeepSeekRefresh' && retryDeepSeek != null) {
          return retryDeepSeek(args);
        }
        if (method == 'hubAccess') {
          final index = rows.indexWhere(
            (row) => row['id'] == args['profileId'],
          );
          rows[index] = {...rows[index], ...Wire.from(args['access'] as Map)};
          return true;
        }
        return null;
      },
    );
    chat.apply({
      'id': idle ? '' : 'fixture-session',
      if (idle) 'agent': 'DSH',
      'agentScope': 'phone',
      'agentReady': codex,
      'installed': idle,
      'online': false,
      'agentSetup': [
        if (codex) {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: Scaffold(
          body: Builder(
            builder: (ctx) => TextButton(
              onPressed: () =>
                  codex ? showCodexLogin(ctx, chat) : showAccounts(ctx, chat),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tap(tester, '打开');
    if (!codex && row != null) await tap(tester, '账号登录');
  }

  testWidgets('未安装助手或 DSH 时可单独重试取模，之后仍需授权和选择默认', (t) async {
    final gate = Completer<Wire>();
    await mount(
      t,
      idle: true,
      row: account(ready: false),
      retryDeepSeek: (_) => gate.future,
    );
    chat.apply({'installed': false});
    rows.add({...account(id: 'second', ready: false), 'name': '另一个账号'});
    await t.pumpAndSettle();
    calls.clear();
    await tap(t, '切换模型');
    expect(calls.map((c) => c.$1), ['hubProfiles']);
    await t.tap(find.byTooltip('刷新模型'));
    await t.pumpAndSettle();
    expect(calls.map((c) => c.$1), everyElement('hubProfiles'));
    final retry = find.descendant(
      of: find.widgetWithText(ListTile, '本机测试账号'),
      matching: find.text('重新获取模型'),
    );
    expect(retry, findsOneWidget);
    await t.ensureVisible(retry);
    await t.pumpAndSettle();
    await t.tap(retry);
    await t.tap(retry);
    await t.pump();
    expect(calls.where((c) => c.$1 == 'hubDeepSeekRefresh').single.$2, {
      'id': '',
      'profileId': 'fixture-entry',
    });
    rows[0] = account();
    gate.complete({
      'stage': 'connected',
      'profileId': 'fixture-entry',
      'issue': '',
    });
    await t.pumpAndSettle();
    expect(find.text('选择助手'), findsOneWidget);
    expect(find.text('example/model'), findsNothing);
    expect(find.text('重新获取模型'), findsOneWidget);
    expect(
      calls.map((c) => c.$1),
      everyElement(isIn(['hubProfiles', 'hubDeepSeekRefresh'])),
    );
    await tap(t, '选择助手');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    expect(calls.where((c) => c.$1 == 'hubAccess'), isEmpty);
  });

  testWidgets('未授权账号重试只针对当前版本，停用、退出、切换会话后不发请求', (t) async {
    await mount(t, idle: true, row: account(ready: false));
    calls.clear();
    await tap(t, '切换模型');
    for (final delta in <Wire>[
      {'revision': 'changed'},
      {'editRevision': 'updated'},
      {'enabled': false},
      {'signedIn': false},
      {
        'visible': ['CLAUDE'],
      },
    ]) {
      rows[0] = {...account(ready: false), ...delta};
      await tap(t, '重新获取模型');
      expect(calls.map((c) => c.$1), everyElement('hubProfiles'));
      rows[0] = account(ready: false);
      await t.tap(find.byTooltip('刷新模型'));
      await t.pumpAndSettle();
    }
    chat.apply({'cli': true, 'program': 'CODEX'});
    await t.pumpAndSettle();
    expect(find.text('重新获取模型'), findsNothing);
    expect(calls.map((c) => c.$1), everyElement('hubProfiles'));
  });

  testWidgets('登录尚未返回和助手会话均不显示未授权账号的取模入口', (t) async {
    await mount(t, idle: true, row: account(ready: false));
    state = {'stage': 'listing'};
    calls.clear();
    await tap(t, '切换模型');
    expect(find.text('重新获取模型'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    state = {'stage': 'idle'};
    chat.apply({'cli': true, 'program': 'CODEX', 'agent': 'Codex'});
    await t.pumpAndSettle();
    await tap(t, '切换模型');
    expect(find.text('重新获取模型'), findsNothing);
    // 登录页可以继续读取本机状态，不能另行触发取模或授权。
    expect(
      calls.map((c) => c.$1),
      everyElement(isIn(['hubProfiles', 'hubDeepSeekState'])),
    );
  });

  testWidgets('账号列表同时有 ChatGPT 方案和已授权 DeepSeek，只重试所点的账号', (t) async {
    await mount(t, idle: true, row: account(assigned: true));
    rows.add({
      ...account(id: 'plan-fixture', ready: false),
      'name': '个人方案',
      'provider': 'chatgpt',
    });
    calls.clear();
    await tap(t, '切换模型');
    await tap(t, '重新获取模型');
    expect(calls.where((c) => c.$1 == 'hubPlanRefresh').single.$2, {
      'id': '',
      'profileId': 'plan-fixture',
    });
    expect(
      calls.map((c) => c.$1),
      everyElement(isIn(['hubProfiles', 'hubPlanRefresh'])),
    );
  });

  testWidgets('未授权账号取模失败可以再试，不引导重登或展示未授权模型', (t) async {
    await mount(
      t,
      idle: true,
      row: account(ready: false),
      retryDeepSeek: (_) async {
        throw PlatformException(code: 'unavailable');
      },
    );
    rows.addAll([
      {...account(id: 'paused', ready: false), 'enabled': false, 'name': '已暂停'},
      {...account(id: 'out', active: false, ready: false), 'name': '已退出'},
    ]);
    calls.clear();
    await tap(t, '切换模型');
    expect(find.text('重新获取模型'), findsOneWidget);
    await tap(t, '重新获取模型');
    expect(find.textContaining('模型获取失败'), findsOneWidget);
    expect(find.text('重新获取模型'), findsOneWidget);
    expect(find.text('example/model'), findsNothing);
    expect(calls.where((c) => c.$1 == 'hubDeepSeekRefresh'), hasLength(1));
    expect(
      calls.map((c) => c.$1),
      everyElement(isIn(['hubProfiles', 'hubDeepSeekRefresh'])),
    );
  });

  testWidgets('已有本机账号先显示，DSH 目录迟到或失败不会挡住编辑', (t) async {
    final linked = Completer<void>();
    await mount(t, row: account(), linked: linked);
    expect(find.text('本机测试账号'), findsOneWidget);
    expect(calls.where((c) => c.$1 == 'hubAccountState'), hasLength(1));
    linked.completeError(PlatformException(code: 'catalog'));
    await t.pumpAndSettle();
    expect(find.text('本机测试账号'), findsOneWidget);
    expect(find.textContaining('读取失败'), findsNothing);
  });

  testWidgets('DSH 只补一次目录，现有账号没有因此被改绑', (t) async {
    final linked = Completer<void>();
    await mount(t, row: account(), linked: linked);
    expect(calls.where((c) => c.$1 == 'hubAccountState'), hasLength(1));
    rows = [
      {...account(), 'name': '目录已更新'},
    ];
    linked.complete();
    await t.pumpAndSettle();
    expect(find.text('目录已更新'), findsOneWidget);
    expect(calls.where((c) => c.$1 == 'hubProfiles'), hasLength(2));
    expect(calls.where((c) => c.$1 == 'hubAccountState'), hasLength(1));
    expect(
      calls.where(
        (c) => {'hubAccess', 'agent', 'hubSave', 'start'}.contains(c.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('没有 DSH 时账号列表只读手机目录', (t) async {
    await mount(t, row: account());
    expect(find.text('本机测试账号'), findsOneWidget);
    expect(calls.map((c) => c.$1), ['hubProfiles']);
  });

  testWidgets('仅登录 Codex 后回到助手列表，渠道仍以已有分配为准', (t) async {
    await mount(t, codex: true, row: account(assigned: true));
    await tap(t, '用 ChatGPT 登录');
    chat.apply({'codexLogin': 'pending'});
    await t.pumpAndSettle();
    chat.apply({'codexLogin': 'success'});
    await t.pumpAndSettle();
    expect(find.text('启动'), findsNothing);
    await tap(t, 'Codex');
    expect(calls.map((item) => item.$1), ['loginCodex']);
    await tap(t, '完成');
    expect(find.textContaining('本机测试账号 · '), findsOneWidget);
    expect(calls.map((item) => item.$1), contains('hubLaunchOptions'));
    expect(calls.map((item) => item.$1), isNot(contains('agent')));
    await tap(t, 'Codex');
    expect(calls.last.$1, 'agent');
    expect(calls.last.$2['profileId'], 'fixture-entry');
    expect(calls.last.$2['model'], 'example/model');
    expect(calls.last.$2['revision'], 'checked-version');
  });

  testWidgets('专用登录后无分配时明示 CLI 授权，启动时禁止临时改绑', (t) async {
    await mount(t, codex: true);
    chat.apply({'codexLogin': 'success'});
    await t.pumpAndSettle();
    await tap(t, '完成');
    expect(find.text('ChatGPT · Codex 专用'), findsOneWidget);
    await tap(t, 'Codex');
    expect(calls.last.$1, 'agent');
    expect(calls.last.$2['useDefault'], true);
    expect(calls.last.$2['scope'], 'phone');
    expect(calls.last.$2.containsKey('profileId'), false);
  });

  testWidgets('先测试 DeepSeek 再只给 Codex 分配模型，空会话内仅确认后发送一次', (t) async {
    await mount(t, idle: true);
    chat.apply({'installed': false});
    await tap(t, '登录 DeepSeek');
    rows = [account()];
    state = {'stage': 'connected', 'profileId': 'fixture-entry'};
    await t.pump(const Duration(milliseconds: 900));
    await t.pumpAndSettle();
    await tap(t, '测试');
    expect(find.textContaining('可能消耗额度'), findsOneWidget);
    expect(find.textContaining('不更改助手授权'), findsOneWidget);
    await tap(t, 'example/model');
    await tap(t, 'example/another');
    expect(calls.where((item) => item.$1 == 'hubTestModel'), isEmpty);
    await tap(t, '发送测试');
    expect(find.text('测试成功'), findsOneWidget);
    final args = calls.singleWhere((item) => item.$1 == 'hubTestModel').$2;
    expect(args['confirmed'], true);
    expect(args['id'], '');
    expect(args['agent'], '');
    expect(args['scope'], 'phone');
    expect(args['profileId'], 'fixture-entry');
    expect(args['model'], 'example/another');
    expect(args['revision'], 'checked-version');
    await tap(t, '关闭');
    expect(rows.single['visible'], isEmpty);
    expect(rows.single['agents'], isEmpty);
    expect(
      calls.map((item) => item.$1),
      everyElement(
        isIn([
          'hubProfiles',
          'hubDeepSeekStart',
          'hubDeepSeekState',
          'hubTestModel',
        ]),
      ),
    );
    // 模拟之后只安装 Codex。账号仍需独立开放、选模和确认助手。
    chat.apply({
      'agentReady': true,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    await t.pumpAndSettle();
    await tap(t, '本机测试账号');
    await t.tap(
      find.descendant(
        of: find.widgetWithText(ListTile, 'Codex'),
        matching: find.byType(Switch),
      ),
    );
    await t.pumpAndSettle();
    await tap(t, '保存');
    expect(
      calls.singleWhere((e) => e.$1 == 'hubAccess').$2['access']['visible'],
      ['CODEX'],
    );
    await tap(t, '本机测试账号');
    await tap(t, 'example/another');
    expect(calls.where((e) => e.$1 == 'hubBindAgent'), isEmpty);
    await tap(t, 'Codex');
    final choice = calls.singleWhere((e) => e.$1 == 'hubBindAgent').$2;
    expect(choice['program'], 'CODEX');
    expect(choice['profileId'], args['profileId']);
    expect(choice['model'], args['model']);
    expect(calls.where((e) => e.$1 == 'hubTestModel'), hasLength(1));
    expect(
      calls.where((e) => {'start', 'loginCodex', 'hubApplyDsh'}.contains(e.$1)),
      isEmpty,
    );
    expect(t.takeException(), isNull);
  });

  for (final state in ['登录', '取到模型', '启用']) {
    testWidgets('DeepSeek 未$state时隐藏测试', (t) async {
      final row = account(active: state != '登录', ready: state != '取到模型');
      if (state == '启用') row['enabled'] = false;
      await mount(t, row: row);
      expect(find.text('测试'), findsNothing);
    });
  }

  testWidgets('首次登录后未授权任何助手，手动选择 Codex 可见不会绑定或启动', (t) async {
    await mount(t);
    await tap(t, '登录 DeepSeek');
    rows = [account()];
    state = {'stage': 'connected', 'profileId': 'fixture-entry'};
    await t.pump(const Duration(milliseconds: 900));
    await t.pumpAndSettle();
    expect(find.textContaining('选择助手'), findsWidgets);
    await tap(t, '本机测试账号');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    expect(calls.where((item) => item.$1 == 'hubAccess'), isEmpty);
    final toggle = find.descendant(
      of: find.widgetWithText(ListTile, 'Codex'),
      matching: find.byType(Switch),
    );
    await t.tap(toggle);
    await t.pumpAndSettle();
    await tap(t, '保存');
    final write = calls.singleWhere((item) => item.$1 == 'hubAccess').$2;
    expect(write['profileId'], 'fixture-entry');
    expect(write['access']['visible'], ['CODEX']);
    expect(
      calls.where(
        (item) =>
            {'hubBindAgent', 'start', 'agent', 'hubApplyDsh'}.contains(item.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('空会话已装 DSH，登录后只给 Codex 授权再单独设为新对话默认模型', (t) async {
    await mount(t, idle: true);
    await tap(t, '登录 DeepSeek');
    rows = [
      {...account(), 'editRevision': 'access-v2'},
    ];
    state = {'stage': 'connected', 'profileId': 'fixture-entry'};
    await t.pump(const Duration(milliseconds: 900));
    await t.pumpAndSettle();
    await tap(t, '本机测试账号');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    await t.tap(
      find.descendant(
        of: find.widgetWithText(ListTile, 'Codex'),
        matching: find.byType(Switch),
      ),
    );
    await t.pumpAndSettle();
    await tap(t, '保存');
    final access = calls.singleWhere((item) => item.$1 == 'hubAccess').$2;
    expect(access['revision'], 'access-v2');
    expect(access['access']['visible'], ['CODEX']);
    await tap(t, '本机测试账号');
    expect(find.text('example/another'), findsOneWidget);
    await tap(t, 'example/another');
    expect(find.text('Claude Code'), findsNothing);
    expect(calls.where((e) => e.$1 == 'hubBindAgent'), isEmpty);
    await tap(t, 'Codex');
    expect(calls.singleWhere((e) => e.$1 == 'hubBindAgent').$2, {
      'id': '',
      'program': 'CODEX',
      'scope': 'phone',
      'profileId': 'fixture-entry',
      'model': 'example/another',
      'revision': 'checked-version',
    });
    expect(
      calls.where(
        (e) => {
          'agent',
          'create',
          'start',
          'hubApplyDsh',
          'hubSelectCli',
        }.contains(e.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('空会话内给未授权账号选择助手，只写可见范围，保留当前渠道', (t) async {
    await mount(
      t,
      idle: true,
      row: {...account(), 'editRevision': 'scope-only'},
    );
    await tap(t, '切换模型');
    expect(find.text('example/model'), findsNothing);
    await tap(t, '选择助手');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    await t.tap(
      find.descendant(
        of: find.widgetWithText(ListTile, 'Claude Code'),
        matching: find.byType(Switch),
      ),
    );
    await t.pumpAndSettle();
    await tap(t, '保存');
    final access = calls.singleWhere((e) => e.$1 == 'hubAccess').$2;
    expect(access['access']['visible'], ['CLAUDE']);
    expect(access['revision'], 'scope-only');
    await tap(t, 'example/another');
    expect(find.text('Claude Code'), findsOneWidget);
    expect(find.text('Codex'), findsNothing);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(
      calls.where(
        (e) => {
          'hubApplyDsh',
          'hubSelectCli',
          'agent',
          'hubBindAgent',
        }.contains(e.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('使用 Codex 点开仅 Claude 可见的登录账号，不会改用其他助手或账号', (t) async {
    await mount(
      t,
      row: {
        ...account(),
        'visible': ['CLAUDE'],
      },
    );
    chat.apply({
      'program': 'CODEX',
      'agent': 'Codex',
      'cli': true,
      'installed': true,
    });
    await t.pumpAndSettle();
    await tap(t, '本机测试账号');
    expect(find.text('2 个模型 · 已开放给 1 个助手'), findsOneWidget);
    expect(find.text('example/model'), findsNothing);
    await t.pageBack();
    await t.pumpAndSettle();
    expect(
      calls.where(
        (e) => {
          'hubAccess',
          'hubApplyDsh',
          'hubSelectCli',
          'hubBindAgent',
        }.contains(e.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('空会话从仅 DSH 可见账号选模，不能展示其他渠道或自动切换', (t) async {
    await mount(
      t,
      idle: true,
      row: {
        ...account(),
        'visible': ['DSH'],
      },
    );
    rows.add({
      ...account(id: 'other', assigned: true),
      'name': '其他账号',
      'model': 'wrong-model',
      'models': ['wrong-model'],
    });
    await tap(t, '本机测试账号');
    expect(find.text('wrong-model'), findsNothing);
    expect(find.text('example/another'), findsNothing);
    await tap(t, '为 DSH 选择模型');
    expect(find.text('example/another'), findsOneWidget);
    expect(find.text('wrong-model'), findsNothing);
    expect(
      calls.where(
        (e) => {
          'hubApplyDsh',
          'hubSelectCli',
          'hubAccess',
          'hubBindAgent',
        }.contains(e.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('已退出且可核对身份时携带所选记录和版本，绝不发起无目标授权', (t) async {
    await mount(t, row: account(active: false, assigned: true));
    await tap(t, '本机测试账号');
    final request = calls.singleWhere((c) => c.$1 == 'hubDeepSeekStart').$2;
    expect(request['profileId'], 'fixture-entry');
    expect(request['revision'], 'checked-version');
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('旧授权无法核对时先解释新增，取消无副作用，继续不覆盖旧记录', (t) async {
    await mount(t, row: account(active: false, renew: false, assigned: true));
    expect(find.text('已退出 · 点此重新登录'), findsNothing);
    await tap(t, '本机测试账号');
    expect(find.text('添加新的 DeepSeek 账号？'), findsOneWidget);
    expect(calls.where((c) => c.$1 == 'hubDeepSeekStart'), isEmpty);
    await tap(t, '取消');
    await tap(t, '本机测试账号');
    await tap(t, '添加新账号');
    final request = calls.singleWhere((c) => c.$1 == 'hubDeepSeekStart').$2;
    expect(request.containsKey('profileId'), isFalse);
    expect(request.containsKey('revision'), isFalse);
    expect(
      calls.where(
        (c) =>
            {'hubAccess', 'hubBindAgent', 'hubDeepSeekRemove'}.contains(c.$1),
      ),
      isEmpty,
    );
    await t.pumpWidget(const SizedBox.shrink());
  });
}

Future<void> tap(WidgetTester tester, String label) async {
  final control = find.text(label).first;
  await tester.ensureVisible(control);
  await tester.pumpAndSettle();
  await tester.tap(control);
  await tester.pumpAndSettle();
}
