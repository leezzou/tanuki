// ignore: deprecated_member_use
import 'package:flutter/material.dart';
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
            'accessClients': ['DSH', 'CODEX', 'CLAUDE'],
            'deepSeekState': state,
            'compatible': {
              'deepseek-login': ['CODEX', 'CLAUDE'],
            },
          };
        }
        if (method == 'hubDeepSeekStart') {
          state = {'stage': 'pending', 'canCancel': true};
          return state;
        }
        if (method == 'hubDeepSeekState') return state;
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
      'id': 'fixture-session',
      'agentScope': 'phone',
      'agentReady': codex,
      'installed': false,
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
