// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> actions;
  late List<Wire> profiles;
  late Wire state;
  late List<Wire> refreshes;
  late List<Wire> Function() listed;
  const id = 'plan-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa';
  const route = 'douya-$id';
  Wire profile() => {
    'id': id,
    'revision': 'plan-revision',
    'provider': 'chatgpt',
    'name': '工作账号',
    'model': 'gpt-demo-a',
    'models': ['gpt-demo-a', 'gpt-demo-b'],
    'modelNames': {'gpt-demo-a': '测试模型甲', 'gpt-demo-b': '测试模型乙'},
    'shared': true,
    'account': true,
    'visible': ['DSH', 'CODEX'],
    'enabled': true,
    'signedIn': true,
    'available': true,
    'modelAccess': {
      'DSH': ['gpt-demo-b'],
      'CODEX': ['gpt-demo-a'],
    },
  };

  Future<void> tap(WidgetTester tester, String label) async {
    final target = find.text(label).first;
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> mount(
    WidgetTester tester, {
    bool connected = false,
    bool cli = false,
    bool remote = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(355, 793);
    addTearDown(tester.view.reset);
    profiles = [if (connected) profile()];
    state = {'stage': connected ? 'connected' : 'idle'};
    actions = [];
    refreshes = [];
    listed = () => profiles;
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubProfiles')
          return {
            'profiles': profiles,
            'planState': state,
            'accessClients': ['DSH', 'CODEX', 'PI'],
            'compatible': {
              'chatgpt': ['CODEX', 'PI'],
            },
          };
        if (method == 'hubPlanCatalog') {
          refreshes.add(args);
          return {'profiles': listed()};
        }
        if (method == 'hubCatalog')
          return {
            'models': [
              if (connected)
                {
                  'provider': route,
                  'model': 'gpt-demo-b',
                  'name': '不应重复',
                  'label': '来自主机',
                },
            ],
          };
        if (method == 'hubAccountState') return {'status': 'signedOut'};
        if (method == 'hubPlanState') return state;
        actions.add((method, args));
        switch (method) {
          case 'hubPlanStart':
            state = {'stage': 'pending', 'canCancel': true};
          case 'hubPlanCancel':
            state = {'stage': 'idle'};
          case 'hubPlanWelcomed':
            state = {'stage': 'connected', 'welcome': false};
          case 'hubPlanLogout':
            profiles[0] = {
              ...profiles[0],
              'available': false,
              'signedIn': false,
              'issue': '已退出，请重新登录',
            };
            state = {'stage': 'idle'};
          case 'hubPlanRename':
            profiles[0] = {...profiles[0], 'name': args['name']};
        }
        return state;
      },
    );
    chat.apply({
      'id': 's',
      'agentScope': 'phone',
      'online': true,
      'cli': cli,
      'remote': remote,
      if (cli) ...{'program': 'CODEX', 'agent': 'Codex'},
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
  }

  testWidgets('共享方案与仅登录 Codex 分开，授权可取消，首次完成明确告知用量', (tester) async {
    await mount(tester);
    await tap(tester, '登录 / API Key');
    expect(find.text('Continue with ChatGPT'), findsOneWidget);
    expect(find.text('CLI 专用登录'), findsOneWidget);
    expect(find.text('仅登录 Codex'), findsNothing);
    expect(actions.where((a) => a.$1.startsWith('hubPlan')), isEmpty);
    await tap(tester, 'Continue with ChatGPT');
    expect(actions.last.$1, 'hubPlanStart');
    expect(actions.last.$2.keys, unorderedEquals(['id']));
    await tap(tester, '取消授权');
    expect(actions.last.$1, 'hubPlanCancel');
    await tap(tester, 'Continue with ChatGPT');
    state = {'stage': 'connected', 'profileId': id, 'welcome': true};
    profiles.add(profile());
    await tester.pump(const Duration(seconds: 2));
    await tester.pumpAndSettle();
    expect(find.text('已连接 ChatGPT 方案'), findsOneWidget);
    await tap(tester, '知道了');
    expect(actions.last.$1, 'hubPlanWelcomed');
    expect(find.text('工作账号'), findsOneWidget);
    await tap(tester, '管理用量');
    expect(actions.last.$1, 'hubPlanUsage');
    await tester.drag(find.byType(ListView).last, const Offset(0, 600));
    await tester.pumpAndSettle();
    await tap(tester, '按渠道');
    await tap(tester, '账号登录');
    expect(find.text('已连接 ChatGPT 方案'), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('方案按账号管理，更新、改名和登出只操作所选记录', (tester) async {
    await mount(tester, connected: true);
    await tap(tester, '登录 / API Key');
    await tap(tester, '账号登录');
    Future<void> menu(String label) async {
      final target = find.byTooltip('管理 ChatGPT 账号').first;
      await tester.ensureVisible(target);
      await tester.pumpAndSettle();
      await tester.tap(target);
      await tester.pumpAndSettle();
      await tap(tester, label);
    }

    await menu('刷新模型');
    expect(actions.last.$1, 'hubPlanRefresh');
    expect(actions.last.$2['profileId'], id);
    await menu('修改名称');
    await tester.enterText(find.byType(TextField).last, '新名称');
    await tap(tester, '保存');
    expect(actions.last.$1, 'hubPlanRename');
    expect(actions.last.$2['profileId'], id);
    expect(find.text('新名称'), findsOneWidget);
    await menu('退出登录');
    expect(actions.last.$1, 'hubPlanRename');
    await tap(tester, '退出');
    expect(actions.last.$1, 'hubPlanLogout');
    expect(actions.last.$2['profileId'], id);
    await tap(tester, '新名称');
    expect(actions.last.$1, 'hubPlanStart');
    expect(actions.last.$2['profileId'], id);
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('模型弹窗先刷新账号目录，覆盖旧名称，暂停后不请求', (t) async {
    await mount(t, connected: true);
    listed = () => [
      {
        ...profile(),
        'modelNames': {'gpt-demo-b': '更新后的乙'},
      },
    ];
    await tap(t, '切换模型');
    expect(refreshes.single['program'], 'DSH');
    expect(find.text('更新后的乙'), findsOneWidget);
    expect(find.text('测试模型乙'), findsNothing);
    await t.pageBack();
    await t.pumpAndSettle();
    profiles[0] = {...profile(), 'enabled': false};
    await tap(t, '切换模型');
    expect(refreshes, hasLength(1));
    expect(find.text('更新后的乙'), findsNothing);
    expect(find.text('不应重复'), findsNothing);
  });

  testWidgets('DSH 方案用账号标识去重，显示官方名称，实际选择只用授权的模型 ID', (tester) async {
    await mount(tester, connected: true);
    await tap(tester, '切换模型');
    expect(find.text('不应重复'), findsNothing);
    expect(find.text('测试模型甲'), findsNothing);
    expect(find.text('测试模型乙'), findsOneWidget);
    expect(find.text('gpt-demo-b'), findsOneWidget);
    await tap(tester, '测试模型乙');
    expect(actions.last.$1, 'hubApplyDsh');
    expect(actions.last.$2['profileId'], id);
    expect(actions.last.$2['model'], 'gpt-demo-b');
  });

  testWidgets('CLI 可见范围独立，选择需要确认，不携带凭据', (tester) async {
    await mount(tester, connected: true, cli: true);
    await tap(tester, '切换模型');
    expect(find.text('测试模型乙'), findsNothing);
    await tap(tester, '测试模型甲');
    await tap(tester, '确认切换');
    expect(actions.last.$1, 'hubSelectCli');
    expect(actions.last.$2, {
      'id': 's',
      'profileId': id,
      'model': 'gpt-demo-a',
      'revision': 'plan-revision',
      'scope': 'phone',
    });
  });

  testWidgets('使用方案的会话显示用量入口，其他渠道和远程主机不展示', (tester) async {
    await mount(tester, connected: true);
    expect(find.text('管理用量'), findsNothing);
    chat.apply({'currentProvider': route, 'currentModel': 'gpt-demo-b'});
    await tester.pumpAndSettle();
    expect(find.text('正在使用 ChatGPT 方案'), findsOneWidget);
    chat.apply({'planLimited': true});
    await tester.pumpAndSettle();
    expect(find.text('ChatGPT 方案暂时受限'), findsOneWidget);
    await tap(tester, '管理用量');
    expect(actions.last.$1, 'hubPlanUsage');
    chat.apply({'currentProvider': 'another'});
    await tester.pumpAndSettle();
    expect(find.text('管理用量'), findsNothing);
    chat.apply({
      'cli': true,
      'usingPlan': true,
      'program': 'CODEX',
      'agent': 'Codex',
    });
    await tester.pumpAndSettle();
    expect(find.text('管理用量'), findsOneWidget);
    chat.apply({'remote': true});
    await tester.pumpAndSettle();
    expect(find.text('管理用量'), findsNothing);
  });
}
