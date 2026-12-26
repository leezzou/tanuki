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
          case 'hubAccess':
            final index = profiles.indexWhere(
              (row) => row['id'] == args['profileId'],
            );
            profiles[index] = {
              ...profiles[index],
              ...Wire.from(args['access'] as Map),
            };
            return true;
          case 'hubPlanStart':
            state = {'stage': 'pending', 'canCancel': true};
          case 'hubPlanCancel':
            state = {'stage': 'idle'};
          case 'hubPlanWelcomed':
            state = {...state, 'welcome': false};
          case 'hubPlanRefresh':
            final index = profiles.indexWhere(
              (row) => row['id'] == args['profileId'],
            );
            profiles[index] = listed().singleWhere(
              (row) => row['id'] == args['profileId'],
            );
            state = {'stage': 'connected', 'profileId': args['profileId']};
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
      if (cli) 'modelTicket': 'scope-turn',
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

  Future<void> newPlan(
    WidgetTester t, {
    bool welcome = true,
    bool another = false,
  }) async {
    await mount(t);
    await tap(t, '登录 / API Key');
    chat.apply({'installed': false, 'online': false, 'agentReady': false});
    await t.pumpAndSettle();
    await tap(t, 'Continue with ChatGPT');
    state = {'stage': 'connected', 'profileId': id, 'welcome': welcome};
    if (another) {
      profiles.add({
        ...profile(),
        'id': 'plan-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
        'name': '另一个账号',
        'visible': <String>[],
        'modelAccess': {},
      });
    }
    profiles.add({...profile(), 'visible': <String>[], 'modelAccess': {}});
    await t.pump(const Duration(seconds: 2));
    await t.pumpAndSettle();
  }

  testWidgets('ChatGPT 首次授权后可直接选择助手，未安装环境也能只开放给 Codex', (t) async {
    await newPlan(t, another: true);
    expect(find.text('已连接 ChatGPT 方案'), findsOneWidget);
    expect(find.textContaining('方案额度'), findsOneWidget);
    expect(find.textContaining('「工作账号」尚未开放'), findsOneWidget);
    await tap(t, '选择助手');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    expect(actions.where((a) => a.$1 == 'hubAccess'), isEmpty);
    final toggle = find.descendant(
      of: find.widgetWithText(ListTile, 'Codex'),
      matching: find.byType(Switch),
    );
    await t.tap(toggle);
    await t.pumpAndSettle();
    await tap(t, '保存');
    final request = actions.singleWhere((a) => a.$1 == 'hubAccess').$2;
    expect(request['profileId'], id);
    expect(request['access']['visible'], ['CODEX']);
    expect(
      actions.where(
        (a) => {
          'hubApplyDsh',
          'hubSelectCli',
          'hubBindAgent',
          'start',
          'agent',
        }.contains(a.$1),
      ),
      isEmpty,
    );
  });

  testWidgets('选择稍后设置或退出范围页都不共享，账号页和渠道页能重新选择助手', (t) async {
    await newPlan(t);
    await tap(t, '稍后设置');
    expect(actions.last.$1, 'hubPlanWelcomed');
    expect(find.text('2 个模型 · 点此选择助手'), findsOneWidget);
    await tap(t, '工作账号');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    await t.pageBack();
    await t.pumpAndSettle();
    await tap(t, '按渠道');
    expect(find.text('2 个模型 · 点此选择助手'), findsOneWidget);
    expect(actions.where((a) => a.$1 == 'hubAccess'), isEmpty);
    expect(refreshes, isEmpty);
  });

  testWidgets('非首次添加的 ChatGPT 账号也直接提供选择助手入口', (t) async {
    await newPlan(t, welcome: false);
    expect(find.text('已连接 ChatGPT 方案'), findsNothing);
    expect(find.text('2 个模型 · 点此选择助手'), findsOneWidget);
    await tap(t, '工作账号');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsOneWidget);
    expect(actions.where((a) => a.$1 == 'hubAccess'), isEmpty);
    expect(refreshes, isEmpty);
  });

  testWidgets('授权提示停留时若账号已更新，不用旧提示继续分配', (t) async {
    await newPlan(t);
    profiles[0] = {...profiles[0], 'revision': 'newer'};
    await tap(t, '选择助手');
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsNothing);
    expect(find.text('2 个模型 · 点此选择助手'), findsOneWidget);
    expect(actions.where((a) => a.$1 == 'hubAccess'), isEmpty);
  });

  testWidgets('授权提示期间切到其他主机不继续旧账号分配', (t) async {
    await newPlan(t);
    chat.apply({'remote': true, 'agentScope': 'new-host'});
    await tap(t, '选择助手');
    expect(actions.where((a) => a.$1 == 'hubAccess'), isEmpty);
    expect(actions.where((a) => a.$1 == 'hubPlanWelcomed'), isEmpty);
    expect(find.text('2 个模型 · 已开放给 0 个助手'), findsNothing);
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

  for (final specific in [true, false]) {
    testWidgets('未安装助手时可主动刷新 ChatGPT 分配列表，仅刷新目标和已开放账号，指定账号 $specific', (
      t,
    ) async {
      await mount(t, connected: true);
      chat.apply({
        'id': '',
        'online': false,
        'installed': false,
        'agentReady': false,
      });
      await t.pumpAndSettle();
      profiles = [
        profile(),
        {...profile(), 'id': 'other', 'name': '其他账号', 'enabled': specific},
        {...profile(), 'id': 'hidden', 'name': '未开放', 'visible': <String>[]},
        {...profile(), 'id': 'out', 'name': '已退出', 'signedIn': false},
      ];
      listed = () => [
        for (final row in profiles)
          if (row['id'] == id)
            {
              ...row,
              'modelNames': {'gpt-demo-a': '更新后的甲'},
            }
          else
            row,
      ];
      if (specific) {
        await tap(t, '登录 / API Key');
        await tap(t, '账号登录');
        await tap(t, '工作账号');
      } else {
        await tap(t, '切换模型');
      }
      expect(find.text('测试模型甲'), findsOneWidget);
      expect(actions, isEmpty);
      await t.tap(find.byTooltip('刷新模型'));
      await t.pumpAndSettle();
      expect(actions.single.$1, 'hubPlanRefresh');
      expect(actions.single.$2['profileId'], id);
      expect(refreshes, isEmpty);
      expect(find.text('更新后的甲'), findsOneWidget);
      expect(find.text('测试模型甲'), findsNothing);
      expect(find.text('测试模型乙'), findsNothing);
    });
  }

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
    expect(actions.last.$2['revision'], 'plan-revision');
    expect(actions.last.$2['scope'], 'phone');
  });

  testWidgets('CLI 可见范围独立，选择需要确认，不携带凭据', (tester) async {
    await mount(tester, connected: true, cli: true);
    await tap(tester, '切换模型');
    expect(find.text('测试模型乙'), findsNothing);
    await tap(tester, '测试模型甲');
    await tap(tester, '确认切换');
    expect(actions.last.$1, 'hubSelectCli');
    expect(actions.last.$2, {
      'modelTicket': 'scope-turn',
      'keepConversation': false,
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
