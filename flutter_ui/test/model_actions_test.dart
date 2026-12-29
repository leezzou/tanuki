// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  const account = '登录 / API Key';
  const picker = '切换模型';
  const name = 'example/specialized-long-provider-name/preview-model';
  const warning = '尚未设置可用的模型，请先添加渠道';
  const sizes = [
    Size(320, 640),
    Size(390, 760),
    Size(240, 180),
    Size(320, 142),
    Size(920, 150),
  ];
  late ChatModel chat;
  final calls = <String>[];
  final writes = <Wire>[];
  final modelReads = <Wire>[];

  Future<void> mount(
    WidgetTester tester,
    Wire values, {
    bool hasProfiles = false,
    bool gateway = false,
    bool twoChannels = false,
    bool overrideModel = false,
    bool foreignAuthorization = false,
    bool switchToCli = false,
    bool signedIn = false,
    bool reviewDsh = false,
    bool independent = false,
    bool agy = false,
    bool emptyDeepSeek = false,
    bool failedListing = false,
    bool pausedListing = false,
    bool anotherDeepSeek = false,
    bool rejectListing = false,
    bool rejectFirstListing = false,
    bool restrictCodex = false,
    bool rejectDsh = false,
    bool missingRevision = false,
    List<Wire>? models,
    List<String>? discovered,
    bool partial = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = sizes.first;
    addTearDown(tester.view.reset);
    calls.clear();
    modelReads.clear();
    bool authorizing = false;
    bool refreshed = false;
    writes.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'create') {
          Future<void>.delayed(const Duration(milliseconds: 50), () {
            chat.apply({'creating': true});
          });
          Future<void>.delayed(const Duration(milliseconds: 100), () {
            chat.apply({
              'id': 's-first',
              'agentScope': chat.text('agentScope'),
              'creating': false,
              'online': true,
              'cli': switchToCli,
            });
          });
          return null;
        }
        if (method == 'agent') writes.add(args);
        if (method == 'hubDeepSeekState' &&
            (authorizing || foreignAuthorization)) {
          return {'stage': 'pending', 'canCancel': authorizing};
        }
        if (method == 'hubDeepSeekStart') authorizing = true;
        if (method == 'hubDeepSeekCancel') authorizing = false;
        if (method == 'hubDeepSeekState' || method == 'hubDeepSeekCancel') {
          return {'stage': 'idle'};
        }
        if (method == 'hubDeepSeekStart')
          return {'stage': 'pending', 'canCancel': true};
        if (method == 'hubDeepSeekRefresh') {
          expect(args['profileId'], 'deepseek-independent');
          if (rejectListing ||
              (rejectFirstListing &&
                  calls.where((call) => call == 'hubDeepSeekRefresh').length ==
                      1)) {
            throw PlatformException(code: 'fixture-refresh');
          }
          refreshed = true;
          return {'stage': 'connected', 'issue': ''};
        }
        if (method == 'hubSavedModels') modelReads.add(args);
        if (method == 'hubSavedModels' && partial) {
          return {'models': discovered, 'complete': false};
        }
        if (method == 'hubSavedModels')
          return discovered ?? ['local/demo', 'local/second'];
        if (method == 'hubProfiles') {
          return {
            if (agy) 'managedAntigravity': true,
            if (failedListing) ...{
              'accessClients': ['CODEX', 'CLAUDE'],
              'deepSeekState': {
                'stage': 'connected',
                'profileId': 'deepseek-independent',
                'issue': refreshed ? '' : '模型获取失败，点此刷新',
              },
            },
            if (foreignAuthorization)
              'deepSeekState': {'stage': 'pending', 'canCancel': false},
            'profiles': [
              if (anotherDeepSeek)
                {
                  'id': 'deepseek-other',
                  'revision': 'other-1',
                  'provider': 'deepseek-login',
                  'name': '其他 DeepSeek',
                  'account': true,
                  'shared': true,
                  'signedIn': true,
                  'enabled': true,
                  'available': true,
                  'models': ['other-chat'],
                  'model': 'other-chat',
                  'visible': <String>[],
                },
              if (independent)
                {
                  'id': 'deepseek-independent',
                  'revision': 'local-revision',
                  'provider': 'deepseek-login',
                  'name': 'DeepSeek',
                  'account': true,
                  'shared': true,
                  'enabled': !pausedListing,
                  if (failedListing && !refreshed) 'issue': '模型获取失败，点此刷新',
                  'available': !emptyDeepSeek || refreshed,
                  'signedIn': true,
                  'models': emptyDeepSeek && !refreshed
                      ? <String>[]
                      : ['ds-coding', 'ds-other', 'ds-hidden'],
                  'model': 'ds-coding',
                  if (agy) ...{
                    'antigravity': true,
                    'canGrantAntigravity': true,
                  },
                  'visible': ['CLAUDE', 'CODEX', if (agy) 'ANTIGRAVITY'],
                  'modelAccess': {
                    'CLAUDE': ['ds-other'],
                    'CODEX': ['ds-coding'],
                    if (agy) 'ANTIGRAVITY': ['ds-coding'],
                  },
                },
              if (signedIn)
                {
                  'id': 'account-deepseek-account',
                  if (reviewDsh) ...{
                    'agents': ['CODEX', 'QWEN'],
                    'reviewDsh': ['CODEX'],
                    'revision': 'restored-login',
                  },
                  'provider': 'deepseek-account',
                  'account': true,
                  'signedIn': true,
                  'available': true,
                  'enabled': true,
                  'shared': true,
                  'name': 'DeepSeek 账号',
                  'model': 'deepseek-fixture',
                  'models': ['deepseek-fixture'],
                },
              if (hasProfiles) ...[
                {
                  'id': 'channel-one',
                  if (!missingRevision) 'revision': 'first-revision',
                  'editRevision': 'form-version',
                  'provider': gateway ? 'magpie' : 'openai',
                  if (gateway) 'baseUrl': 'http://127.0.0.1:3425/v1',
                  'model': 'local/demo',
                  'name': '本地渠道',
                  if (restrictCodex) 'visible': ['QWEN'],
                  if (overrideModel) ...{
                    'agents': ['CODEX'],
                    'choices': {'CODEX': 'local/second'},
                  },
                  'hasKey': true,
                },
                {
                  'id': 'channel-two',
                  'revision': 'second-revision',
                  'provider': twoChannels ? 'openai' : 'google',
                  'model': twoChannels ? 'local/demo' : 'google/demo',
                  'name': '另一渠道',
                  'noAuth': twoChannels,
                  'hasKey': !twoChannels,
                },
              ],
            ],
            'compatible': {
              'deepseek-account': ['QWEN', 'CODEX'],
              'deepseek-login': [
                'CLAUDE',
                'CODEX',
                'QWEN',
                if (agy) 'ANTIGRAVITY',
              ],
              'openai': ['CODEX'],
              'magpie': ['PI', 'OPENCODE', 'CLAUDE', 'GEMINI'],
              'google': ['GEMINI'],
              'anthropic': ['CLAUDE'],
            },
            'defaults': {},
          };
        }
        if (method == 'hubCatalog') {
          return models ??
              [
                {
                  'provider': 'demo',
                  'model': 'demo/fast',
                  'name': '快速模型',
                  'label': '测试主机',
                },
              ];
        }
        if ([
          'hubSave',
          'hubApplyDsh',
          'hubSelectModel',
          'hubSelectCli',
          'hubCancelCliModel',
          'hubBindAgent',
        ].contains(method)) {
          writes.add(args);
          if (method == 'hubApplyDsh' && rejectDsh) {
            throw PlatformException(
              code: 'channel_changed',
              message: '渠道已变更，请重新选择模型',
            );
          }
        }
        return null;
      },
    );
    chat.apply({'agentScope': 'phone', 'modelTicket': 'turn-A', ...values});
    await tester.pumpWidget(DouyaApp(chat: chat));
  }

  Future<void> tap(WidgetTester tester, String text) async {
    final target = find.text(text).first;
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> check(WidgetTester tester, String model) async {
    for (final size in sizes) {
      tester.view.physicalSize = size;
      await tester.pump();
      expect(tester.takeException(), isNull);
      expect(find.text(account).hitTestable(), findsOneWidget);
      expect(find.text(model).hitTestable(), findsOneWidget);
    }
    tester.view.physicalSize = sizes.first;
    await tester.pump();
  }

  testWidgets('未安装环境时，标题下直接进入登录与密钥页和模型选择页', (tester) async {
    await mount(tester, {'installed': false, 'online': false, 'id': ''});
    await check(tester, picker);
    expect(
      tester.getBottomLeft(find.text(account)).dy,
      lessThan(tester.getTopLeft(find.byType(Conversation)).dy),
    );
    await tester.tap(find.text(account));
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tester.tap(find.text(picker));
    await tester.pumpAndSettle();
    expect(find.byTooltip('刷新模型'), findsOneWidget);
    expect(calls, ['hubProfiles', 'hubProfiles']);
  });

  testWidgets('环境安装前查看账号模型并指定给 Codex，不能把分配误写成 DSH 配置', (tester) async {
    await mount(tester, {
      'id': '',
      'agentScope': 'phone',
      'online': false,
      'installed': false,
    }, independent: true);
    await tap(tester, picker);
    expect(find.text('ds-other'), findsOneWidget);
    expect(find.text('ds-hidden'), findsNothing);
    expect(find.text('启动 DSH'), findsNothing);
    await tap(tester, 'ds-coding');
    expect(find.text('Claude Code'), findsNothing);
    expect(writes, isEmpty);
    await tap(tester, 'Codex');
    expect(calls, ['hubProfiles', 'hubBindAgent']);
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'program': 'CODEX',
      'profileId': 'deepseek-independent',
      'revision': 'local-revision',
      'model': 'ds-coding',
    });
  });

  for (final status in [
    {'installed': true},
    {'installed': false, 'dsh': '0.4.1'},
  ]) {
    testWidgets('空会话选模不收窄到本机 DSH · $status', (t) async {
      // 空会话也会收到 DSH 这个占位名称，不能据此推定用户的选择。
      await mount(t, {
        ...status,
        'id': '',
        'online': false,
        'agent': 'DSH',
      }, independent: true);
      await tap(t, picker);
      expect(find.text('ds-coding'), findsOneWidget);
      expect(find.text('ds-other'), findsOneWidget);
      expect(find.text('ds-hidden'), findsNothing);
      expect(
        find.descendant(
          of: find.byType(BottomSheet),
          matching: find.text('启动 DSH'),
        ),
        findsNothing,
      );
      expect(find.text('选择模型后，再指定使用它的助手。'), findsOneWidget);
      await tap(t, 'ds-coding');
      expect(find.text('Claude Code'), findsNothing);
      expect(find.text('Qwen Code'), findsNothing);
      expect(find.text('设为新对话默认模型'), findsOneWidget);
      expect(writes, isEmpty);
      await tap(t, 'Codex');
      expect(calls, ['hubProfiles', 'hubBindAgent']);
      expect(writes.single, {
        'id': '',
        'scope': 'phone',
        'program': 'CODEX',
        'profileId': 'deepseek-independent',
        'revision': 'local-revision',
        'model': 'ds-coding',
      });
    });
  }

  testWidgets('选模弹窗第一帧前启动 DSH，也不能改变空会话的目标', (t) async {
    await mount(t, {
      'id': '',
      'online': false,
      'installed': true,
    }, independent: true);
    await t.tap(find.text(picker));
    chat.apply({'online': true});
    await t.pumpAndSettle();
    expect(find.text('会话已变化，请重新选择模型'), findsOneWidget);
    expect(calls, isEmpty);
    expect(writes, isEmpty);
  });

  testWidgets('窄屏空会话选择模型时，安装完成不切到 DSH 或更改已有授权', (t) async {
    await mount(t, {
      'id': '',
      'online': false,
      'installed': false,
    }, independent: true);
    await tap(t, picker);
    await tap(t, 'ds-other');
    for (final size in sizes) {
      t.view.physicalSize = size;
      await t.pump();
      expect(t.takeException(), isNull);
    }
    t.view.physicalSize = sizes.first;
    chat.apply({'installed': true, 'agent': 'DSH'});
    await t.pumpAndSettle();
    await tap(t, 'Claude Code');
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'program': 'CLAUDE',
      'profileId': 'deepseek-independent',
      'revision': 'local-revision',
      'model': 'ds-other',
    });
    expect(calls, ['hubProfiles', 'hubBindAgent']);
  });

  testWidgets('空会话选模过程中 DSH 启动，旧选择不能转成 DSH 写入或助手默认值', (t) async {
    await mount(t, {
      'id': '',
      'online': false,
      'installed': true,
    }, independent: true);
    await tap(t, picker);
    await tap(t, 'ds-coding');
    chat.apply({'online': true});
    await tap(t, 'Codex');
    expect(calls, ['hubProfiles']);
    expect(writes, isEmpty);
    expect(find.text('会话已变化，请重新选择模型'), findsOneWidget);
  });

  testWidgets('空会话下显式按 Agent 选择 DSH 才打开预选，不分配到其他助手', (t) async {
    await mount(
      t,
      {'id': '', 'online': false, 'installed': true, 'agent': 'DSH'},
      independent: true,
      hasProfiles: true,
    );
    await tap(t, account);
    expect(find.textContaining('按 Agent 分配'), findsOneWidget);
    await tap(t, '按 Agent');
    await tap(t, 'DSH');
    expect(find.text('为 DSH 选择模型'), findsOneWidget);
    expect(find.text('ds-coding'), findsNothing);
    await tap(t, 'local/demo');
    expect(writes, isEmpty);
    await tap(t, '确认切换');
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'profileId': 'channel-one',
      'revision': 'first-revision',
      'model': 'local/demo',
    });
    expect(calls, contains('hubApplyDsh'));
    expect(calls, isNot(contains('hubBindAgent')));
  });

  testWidgets('未安装环境和 Agent 也能授权 DeepSeek，不启动 DSH 或 Codex', (tester) async {
    await mount(tester, {
      'id': '',
      'online': false,
      'busy': true,
      'installed': false,
      'agentReady': false,
    });
    await tap(tester, account);
    expect(calls, ['hubProfiles']);
    await tap(tester, '登录 DeepSeek');
    expect(
      calls.where((m) => m == 'hubDeepSeekStart'),
      hasLength(1),
      reason: calls.toString(),
    );
    expect(find.text('等待 DeepSeek 授权'), findsOneWidget);
    await tap(tester, '取消授权');
    expect(calls, contains('hubDeepSeekCancel'));
    expect(find.text('等待 DeepSeek 授权'), findsNothing);
    expect(calls, isNot(contains('start')));
    expect(calls, isNot(contains('installAgent')));
    expect(calls, isNot(contains('hubAccountStart')));
  });

  testWidgets('其他窗口发起的浏览器登录只显示等待状态', (tester) async {
    await mount(tester, {
      'id': 'demo',
      'online': true,
    }, foreignAuthorization: true);
    await tap(tester, account);
    expect(find.text('等待 DeepSeek 授权'), findsOneWidget);
    expect(find.text('取消授权'), findsNothing);
    expect(calls, isNot(contains('hubDeepSeekStart')));
    await tester.pageBack();
    await tester.pumpAndSettle();
  });

  testWidgets('从其他 CLI 点击已有 DeepSeek 登录会留在原助手选模型', (tester) async {
    await mount(tester, {
      'id': 'q',
      'agent': 'Qwen Code',
      'online': true,
      'cli': true,
      'program': 'QWEN',
    }, signedIn: true);
    await tap(tester, account);
    await tap(tester, '账号登录');
    expect(find.text('切换到 DSH'), findsNothing);
    await tap(tester, '已登录 DeepSeek');
    expect(calls, isNot(contains('agent')));
    expect(find.text('deepseek-fixture'), findsWidgets);
    expect(writes, isEmpty);
  });

  testWidgets('空主机先浏览目录，仅在选模型时新建会话并写入新会话', (tester) async {
    await mount(tester, {'id': '', 'online': true, 'composeError': '上次失败'});
    await tap(tester, picker);
    expect(find.text('启动 DSH'), findsNothing);
    expect(calls, ['hubProfiles', 'hubCatalog']);
    await tap(tester, '快速模型');
    expect(calls, ['hubProfiles', 'hubCatalog', 'create', 'hubSelectModel']);
    expect(writes.single['id'], 's-first');
  });

  testWidgets('空主机也可从渠道操作直接应用模型', (tester) async {
    await mount(tester, {'id': '', 'online': true}, hasProfiles: true);
    await tap(tester, account);
    final entry = find.byTooltip('渠道操作').first;
    await tester.ensureVisible(entry);
    await tester.pumpAndSettle();
    await tester.tap(entry);
    await tester.pumpAndSettle();
    await tap(tester, '应用到本机 DSH');
    expect(calls, isNot(contains('create')));
    await tap(tester, '应用');
    expect(calls, containsAllInOrder(['create', 'hubApplyDsh']));
    expect(writes.single['profileId'], 'channel-one');
    expect(writes.single['id'], 's-first');
    expect(writes.single['scope'], 'phone');
    expect(writes.single['revision'], 'first-revision');
    expect(writes.single['model'], 'local/demo');
  });

  testWidgets('从账号页选模返回时刷新关联状态', (tester) async {
    await mount(tester, {'id': 's1', 'online': true}, hasProfiles: true);
    await tap(tester, account);
    await tap(tester, picker);
    final option = find.descendant(
      of: find.byType(BottomSheet),
      matching: find.text('local/demo'),
    );
    await tester.ensureVisible(option);
    await tester.pumpAndSettle();
    await tester.tap(option);
    await tester.pumpAndSettle();
    await tap(tester, '确认切换');
    expect(calls, containsAllInOrder(['hubApplyDsh', 'hubProfiles']));
    expect(find.text('账号与模型'), findsOneWidget);
  });

  testWidgets('新建会话中切到 CLI 时放弃切换 DSH 模型', (tester) async {
    await mount(tester, {'id': '', 'online': true}, switchToCli: true);
    await tap(tester, picker);
    await tap(tester, '快速模型');
    expect(calls, contains('create'));
    expect(writes, isEmpty);
  });

  testWidgets('Codex 登录先检测内置命令，明确点击后才进行授权', (tester) async {
    await mount(tester, {'id': 'demo', 'agentReady': true});
    await tap(tester, account);
    await tap(tester, 'CLI 专用登录');
    await tap(tester, '仅登录 Codex');
    expect(calls.last, 'checkAgent');
    expect(calls, isNot(contains('loginCodex')));
    chat.apply({
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    await tester.pumpAndSettle();
    await tap(tester, '用 ChatGPT 登录');
    expect(calls.last, 'loginCodex');
  });

  testWidgets('已有模型仍能看到登录和密钥，与模型入口分别可点', (tester) async {
    await mount(tester, {
      'id': 'a',
      'online': true,
      'currentModel': 'sample-model',
    });
    await tester.pumpAndSettle();
    for (final size in [sizes[0], sizes[1], const Size(412, 780)]) {
      tester.view.physicalSize = size;
      await tester.pump();
      final signIn = find.text(account).hitTestable();
      final model = find.text('sample-model').hitTestable();
      expect(signIn, findsOneWidget);
      expect(model, findsOneWidget);
      expect(
        tester.getTopRight(signIn).dx,
        lessThan(tester.getTopLeft(model).dx),
      );
      expect(tester.getSize(model).width, greaterThan(55));
      expect(tester.takeException(), isNull);
    }
    await tap(tester, account);
    expect(find.text('填写 API Key'), findsOneWidget);
    expect(calls, isNot(contains('hubSelectModel')));
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tap(tester, 'sample-model');
    expect(calls, contains('hubCatalog'));
  });

  testWidgets('已有会话的模型入口跟随输入框，长名称、提示和键盘缩放不遮住操作', (tester) async {
    await mount(tester, {
      'id': 'a',
      'online': true,
      'currentModel': name,
      'modelIssue': warning,
      'draft': '草稿\n第二行\n第三行\n第四行\n第五行',
    });
    expect(
      find.descendant(of: find.byType(Composer), matching: find.text(account)),
      findsOneWidget,
    );
    expect(
      tester.getBottomLeft(find.text(warning)).dy,
      lessThanOrEqualTo(tester.getTopLeft(find.byType(Conversation)).dy),
    );
    expect(
      tester.getTopLeft(find.text(account)).dy,
      greaterThanOrEqualTo(tester.getBottomLeft(find.byType(Conversation)).dy),
    );
    expect(find.text(warning), findsOneWidget);
    await tester.tap(find.byType(TextField));
    await tester.pump();
    final focus = FocusManager.instance.primaryFocus;
    await check(tester, name);
    expect(FocusManager.instance.primaryFocus, same(focus));
    await tester.tap(find.text(name));
    await tester.pumpAndSettle();
    expect(calls, contains('hubCatalog'));
    await tester.pageBack();
    await tester.pumpAndSettle();
    chat.apply({
      'id': 'cli',
      'online': true,
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    });
    await tester.pumpAndSettle();
    await check(tester, picker);
    await tester.tap(find.text(picker));
    await tester.pumpAndSettle();
    expect(find.text('使用 CLI 自带设置'), findsOneWidget);
  });

  testWidgets('首次欢迎和准备就绪都直显两个操作名', (tester) async {
    await mount(tester, {'needsGuide': true, 'currentModel': name});
    expect(find.text('欢迎使用豆芽'), findsOneWidget);
    await check(tester, picker);
    chat.apply({'guideStep': 'ENVIRONMENT', 'online': true});
    await tester.pumpAndSettle();
    expect(find.text('选择你的助手'), findsOneWidget);
    await check(tester, picker);
    await tester.tap(find.text(account));
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
  });

  testWidgets('同一渠道的已同步模型只出现一次，保留推理强度和其他渠道同名模型', (tester) async {
    await mount(
      tester,
      {
        'id': 'a',
        'online': true,
        'currentModel': 'local/demo',
        'currentProvider': 'douya-channel-one',
      },
      hasProfiles: true,
      models: [
        {
          'provider': 'douya-channel-one',
          'profileId': 'channel-one',
          'revision': 'first-revision',
          'model': 'local/demo',
          'name': '同步的副本',
          'label': '本地渠道',
          'efforts': [
            {'id': 'high', 'name': '高'},
          ],
        },
        {
          'provider': 'other',
          'model': 'local/demo',
          'name': '同名备用',
          'label': '备用渠道',
        },
      ],
    );
    await tap(tester, 'local/demo');
    expect(find.text('同步的副本'), findsNothing);
    expect(find.text('同名备用'), findsOneWidget);
    expect(find.byIcon(Icons.check_circle_rounded), findsOneWidget);
    await tap(tester, '推理强度');
    await tap(tester, '高');
    expect(writes.single, {
      'id': 'a',
      'provider': 'douya-channel-one',
      'scope': 'phone',
      'profileId': 'channel-one',
      'revision': 'first-revision',
      'model': 'local/demo',
      'effort': 'high',
    });
  });

  testWidgets('本机模型目录中的旧授权不可借当前渠道重新选择推理强度', (t) async {
    await mount(
      t,
      {'id': 'a', 'online': true},
      hasProfiles: true,
      models: [
        {
          'provider': 'douya-channel-one',
          'profileId': 'channel-one',
          'revision': 'stale',
          'model': 'local/demo',
          'name': '旧授权',
          'label': '本机',
          'efforts': [
            {'id': 'high', 'name': '高'},
          ],
        },
      ],
    );
    await tap(t, picker);
    expect(find.text('旧授权'), findsNothing);
    expect(find.text('local/demo'), findsOneWidget);
    expect(find.text('推理强度'), findsNothing);
    expect(writes, isEmpty);
  });

  testWidgets('远程模型即使与本机同名也不传手机的渠道身份', (t) async {
    await mount(
      t,
      {'id': 'remote', 'online': true, 'remote': true},
      hasProfiles: true,
      models: [
        {
          'provider': 'douya-channel-one',
          'profileId': 'channel-one',
          'revision': 'remote',
          'model': 'local/demo',
          'name': '远程模型',
          'label': '另一台主机',
        },
      ],
    );
    await tap(t, picker);
    await tap(t, '远程模型');
    expect(calls, ['hubCatalog', 'hubSelectModel']);
    expect(writes.single, {
      'id': 'remote',
      'provider': 'douya-channel-one',
      'model': 'local/demo',
    });
  });

  testWidgets('从已保存渠道获取部分模型时显示范围，取消后不写入渠道', (tester) async {
    await mount(
      tester,
      {'id': 'a', 'online': true},
      hasProfiles: true,
      twoChannels: true,
      discovered: ['local/partial'],
      partial: true,
    );
    await tap(tester, picker);
    final target = find.byTooltip('获取另一渠道的更多模型');
    await tester.ensureVisible(target);
    await tester.tap(target);
    await tester.pumpAndSettle();
    expect(find.text('local/partial'), findsOneWidget);
    expect(find.textContaining('仅获取部分模型'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(writes, isEmpty);
    expect(modelReads.single['profileId'], 'channel-two');
  });

  testWidgets('同名模型按渠道分组，免密渠道确认不声称同步凭据', (tester) async {
    await mount(
      tester,
      {'id': 'a', 'online': true, 'textPercent': 120},
      hasProfiles: true,
      twoChannels: true,
    );
    await tap(tester, picker);
    expect(find.byTooltip('获取本地渠道的更多模型'), findsOneWidget);
    expect(find.byTooltip('获取另一渠道的更多模型'), findsOneWidget);
    final target = find.byTooltip('获取另一渠道的更多模型');
    await tester.ensureVisible(target);
    await tester.tap(target);
    await tester.pumpAndSettle();
    await tap(tester, 'local/second');
    expect(find.textContaining('另一渠道'), findsWidgets);
    expect(find.textContaining('凭据'), findsNothing);
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(modelReads.single, {
      'id': 'a',
      'profileId': 'channel-two',
      'scope': 'phone',
      'revision': 'second-revision',
      'program': 'DSH',
    });
    expect(writes.single['profileId'], 'channel-two');
    expect(writes.single['revision'], 'second-revision');
    expect(writes.single['model'], 'local/second');
    expect(tester.takeException(), isNull);
  });

  testWidgets('主机目录只有已保存渠道时不重复显示或误报空目录', (tester) async {
    await mount(
      tester,
      {'id': 'a', 'online': true},
      hasProfiles: true,
      models: [
        {
          'provider': 'douya-channel-one',
          'model': 'local/demo',
          'name': '同步的副本',
          'label': '本地渠道',
        },
      ],
    );
    await tap(tester, picker);
    expect(find.text('已保存的渠道'), findsOneWidget);
    expect(find.text('主机模型'), findsNothing);
    expect(find.text('主机暂未返回可选模型'), findsNothing);
    expect(find.byTooltip('获取本地渠道的更多模型'), findsOneWidget);
    expect(find.text('google/demo'), findsOneWidget);
    await tap(tester, 'local/demo');
    await tap(tester, '确认切换');
    expect(writes.single['profileId'], 'channel-one');
  });

  testWidgets('从当前模型切换到主机模型时按会话发送供应商和模型 ID', (tester) async {
    await mount(tester, {
      'id': 's1',
      'online': true,
      'currentModel': 'demo/basic',
    });
    await tap(tester, 'demo/basic');
    await tap(tester, '快速模型');
    expect(calls, ['hubProfiles', 'hubCatalog', 'hubSelectModel']);
    expect(writes.single, {
      'id': 's1',
      'provider': 'demo',
      'model': 'demo/fast',
    });
    expect(find.byType(Composer), findsOneWidget);
  });

  testWidgets('本机 DSH 渠道缺失连接版本时不借编辑版本创建或同步会话', (t) async {
    await mount(
      t,
      {'id': '', 'online': true},
      hasProfiles: true,
      missingRevision: true,
    );
    await tap(t, picker);
    await tap(t, 'local/demo');
    if (find.text('确认切换').evaluate().isNotEmpty) await tap(t, '确认切换');
    expect(calls, isNot(contains('create')));
    expect(writes, isEmpty);
  });

  testWidgets('本机 DSH 账号页的同步确认跨主机后失效', (t) async {
    await mount(t, {'id': 'demo', 'online': true}, hasProfiles: true);
    await tap(t, account);
    final menu = find.byTooltip('渠道操作').first;
    await t.ensureVisible(menu);
    await t.pumpAndSettle();
    await t.tap(menu);
    await t.pumpAndSettle();
    await tap(t, '应用到本机 DSH');
    chat.apply({'agentScope': 'other'});
    await tap(t, '应用');
    expect(writes, isEmpty);
  });

  testWidgets('本机 DSH 预选提交遇到凭据变化，保留选择页且不自动切换渠道', (t) async {
    await mount(
      t,
      {'id': '', 'online': false, 'installed': true},
      hasProfiles: true,
      rejectDsh: true,
    );
    await tap(t, picker);
    await tap(t, '为 DSH 选择模型');
    await tap(t, 'local/demo');
    await tap(t, '确认切换');
    expect(writes.single, {
      'id': '',
      'profileId': 'channel-one',
      'model': 'local/demo',
      'scope': 'phone',
      'revision': 'first-revision',
    });
    expect(find.text('为 DSH 选择模型'), findsOneWidget);
    expect(
      calls.where(
        (m) => {
          'agent',
          'create',
          'hubSelectModel',
          'hubBindAgent',
          'start',
        }.contains(m),
      ),
      isEmpty,
    );
  });

  testWidgets('未启动 DSH 可预选已保存的渠道，只有确认后才提交', (tester) async {
    await mount(tester, {
      'id': '',
      'online': false,
      'installed': true,
    }, hasProfiles: true);
    await tap(tester, picker);
    expect(find.text('local/demo'), findsNothing);
    await tap(tester, '为 DSH 选择模型');
    await tap(tester, 'local/demo');
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubProfiles', 'hubApplyDsh']);
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'profileId': 'channel-one',
      'revision': 'first-revision',
      'model': 'local/demo',
    });
  });

  const runningCodex = {
    'id': 'cli-live',
    'program': 'CODEX',
    'agent': 'Codex',
    'cli': true,
    'live': true,
    'running': true,
    'currentModel': 'local/first',
    'currentChannelId': 'channel-one',
    'carryRevision': 'first-revision',
  };

  testWidgets('旧版归档说明为什么要新建，取消后保持原会话', (tester) async {
    await mount(tester, {
      ...runningCodex,
      'running': false,
      'carryRevision': '',
      'carryIssue': '旧版归档无法确认文字记录是否完整。',
    }, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    expect(find.text('切换并新建对话？'), findsOneWidget);
    expect(find.textContaining('旧版归档无法确认文字记录是否完整。'), findsOneWidget);
    expect(find.textContaining('原对话和草稿'), findsOneWidget);
    await tap(tester, '取消');
    expect(writes, isEmpty);
    expect(chat.id, 'cli-live');
  });

  testWidgets('换渠道提示不会带入对话，不能凭原因字段复用旧授权', (tester) async {
    await mount(tester, {
      ...runningCodex,
      'currentChannelId': 'channel-other',
      'carryIssue': '旧版归档无法确认文字记录是否完整。',
    }, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    expect(find.textContaining('更换渠道时不会带入原对话内容。'), findsOneWidget);
    expect(find.textContaining('旧版归档'), findsNothing);
    await tap(tester, '确认切换');
    expect(writes.single['keepConversation'], isFalse);
  });

  testWidgets('正在回复时仅预约同一渠道的下一轮，不发送提问或改默认', (tester) async {
    await mount(tester, runningCodex, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    expect(find.text('下一轮切换模型？'), findsOneWidget);
    expect(find.textContaining('可见文字'), findsOneWidget);
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubSelectCli']);
    expect(writes.single, {
      'id': 'cli-live',
      'scope': 'phone',
      'profileId': 'channel-one',
      'revision': 'first-revision',
      'model': 'local/demo',
      'modelTicket': 'turn-A',
      'keepConversation': true,
    });
    expect(find.text('local/first'), findsOneWidget);
  });

  testWidgets('排队提示允许取消，但下一轮尚未核对时不能向旧模型发送', (tester) async {
    await mount(tester, {
      ...runningCodex,
      'modelSwitch': {
        'ticket': 'queue-A',
        'model': 'local/demo',
        'channel': '本地渠道',
        'keep': true,
      },
    });
    expect(find.textContaining('下一轮 · 本地渠道 · local/demo'), findsOneWidget);
    expect(find.byTooltip('停止回复'), findsOneWidget);
    chat.apply({'running': false, 'modelTicket': 'waiting'});
    chat.input.text = '合成草稿';
    await tester.pump();
    expect(await chat.tryAction('send', {'text': chat.input.text}), isFalse);
    expect(chat.input.text, '合成草稿');
    await tap(tester, '取消切换');
    expect(calls, ['hubCancelCliModel']);
    expect(writes.single, {
      'id': 'cli-live',
      'scope': 'phone',
      'ticket': 'queue-A',
    });
    chat.apply({'modelSwitch': null, 'modelTicket': 'ready'});
    await tester.pump();
    expect(await chat.tryAction('send', {'text': chat.input.text}), isTrue);
    expect(calls, ['hubCancelCliModel', 'send']);
  });

  testWidgets('同一回合正常结束后仍可确认保留文字且不能直接发送', (tester) async {
    await mount(tester, runningCodex, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    chat.apply({
      'running': false,
      'modelTicket': 'idle-after-A',
      'completedModelTicket': 'turn-A',
    });
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubSelectCli']);
    expect(writes.single['modelTicket'], 'turn-A');
    expect(writes.single['keepConversation'], isTrue);
  });

  testWidgets('确认期间跨渠道不得借用已结束的回合凭证', (tester) async {
    await mount(tester, {
      ...runningCodex,
      'carryRevision': 'different',
    }, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    chat.apply({
      'running': false,
      'modelTicket': 'idle-after-A',
      'completedModelTicket': 'turn-A',
    });
    await tap(tester, '确认切换');
    expect(writes, isEmpty);
  });

  testWidgets('确认期间同一对话结束回合或更换连接，不使用旧点击', (tester) async {
    await mount(tester, runningCodex, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    chat.apply({'running': false, 'modelTicket': 'next-turn'});
    await tap(tester, '确认切换');
    expect(writes, isEmpty);
  });

  testWidgets('同名渠道轮换密钥或不能完整带入记录时，必须确认新建空白对话', (tester) async {
    await mount(tester, {
      ...runningCodex,
      'carryRevision': 'old',
    }, hasProfiles: true);
    await tap(tester, 'local/first');
    await tap(tester, 'local/demo');
    expect(find.text('本轮结束后新建对话？'), findsOneWidget);
    expect(find.textContaining('渠道授权已变化'), findsOneWidget);
    expect(find.textContaining('原对话和草稿'), findsOneWidget);
    await tap(tester, '确认切换');
    expect(writes.single['keepConversation'], isFalse);
    expect(calls, ['hubProfiles', 'hubSelectCli']);
  });

  testWidgets('中断保留旧模型且不能悄悄发送，确认保留后按新票据操作', (tester) async {
    await mount(tester, {
      ...runningCodex,
      'running': false,
      'modelSwitch': {'ticket': 'paused', 'issue': '上次切换中断，请重新选择模型'},
    });
    expect(find.textContaining('上次切换中断'), findsOneWidget);
    expect(await chat.tryAction('send', {'text': '不应发送'}), isFalse);
    await tap(tester, '保留原模型');
    expect(calls, ['hubCancelCliModel']);
    expect(writes.single['ticket'], 'paused');
    chat.apply({'modelSwitch': null, 'modelTicket': 'new-id'});
    await tester.pump();
    expect(await chat.tryAction('send', {'text': '显式发送'}), isTrue);
    expect(calls, ['hubCancelCliModel', 'send']);
  });

  testWidgets('CLI 仅显示适配的渠道，取消后不写入，确认切换传入会话和渠道 ID', (tester) async {
    await mount(tester, {
      'id': 'cli1',
      'online': true,
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    expect(find.text('google/demo'), findsNothing);
    await tap(tester, 'local/demo');
    await tap(tester, '取消');
    expect(writes, isEmpty);
    await tap(tester, 'local/demo');
    await tap(tester, '确认切换');
    expect(calls, ['hubProfiles', 'hubSelectCli']);
    expect(writes.single, {
      'id': 'cli1',
      'scope': 'phone',
      'modelTicket': 'turn-A',
      'keepConversation': false,
      'profileId': 'channel-one',
      'revision': 'first-revision',
      'model': 'local/demo',
    });
    expect(find.byType(Composer), findsOneWidget);
  });

  testWidgets('模型页确认前主机变更，不能向新主机应用旧渠道', (tester) async {
    await mount(tester, {
      'id': 'cli',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    await tap(tester, 'local/demo');
    chat.apply({'agentScope': 'other'});
    await tap(tester, '确认切换');
    expect(writes, isEmpty);
  });

  testWidgets('只有主动确认才能恢复 CLI 自带设置', (tester) async {
    await mount(tester, {
      'id': 'cli',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    await tap(tester, '使用 CLI 自带设置');
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(writes.single, {
      'id': 'cli',
      'scope': 'phone',
      'modelTicket': 'turn-A',
      'keepConversation': false,
      'profileId': '',
      'useDefault': true,
    });
  });

  testWidgets('独立 DeepSeek 空目录时用户刷新能重新拉取，Codex 只看到授权模型', (tester) async {
    await mount(
      tester,
      {'id': 'cli', 'cli': true, 'program': 'CODEX', 'agent': 'Codex'},
      independent: true,
      emptyDeepSeek: true,
    );
    await tap(tester, picker);
    expect(calls, ['hubProfiles']);
    expect(find.text('ds-coding'), findsNothing);
    await tester.tap(find.byTooltip('刷新模型'));
    await tester.pumpAndSettle();
    expect(calls, [
      'hubProfiles',
      'hubProfiles',
      'hubDeepSeekRefresh',
      'hubProfiles',
    ]);
    expect(find.text('ds-coding'), findsOneWidget);
    expect(find.text('ds-hidden'), findsNothing);
    expect(find.text('ds-other'), findsNothing);
    await tap(tester, 'ds-coding');
    await tap(tester, '确认切换');
    expect(writes.single, {
      'id': 'cli',
      'profileId': 'deepseek-independent',
      'modelTicket': 'turn-A',
      'keepConversation': false,
      'revision': 'local-revision',
      'model': 'ds-coding',
      'scope': 'phone',
    });
  });

  testWidgets('恢复后仅待确认的助手显示重选，直接点原渠道也会提交新版本', (tester) async {
    await mount(tester, {'id': ''}, signedIn: true, reviewDsh: true);
    await tap(tester, account);
    await tap(tester, '按 Agent');
    expect(find.text('恢复后请重选'), findsOneWidget);
    expect(writes, isEmpty);
    await tap(tester, 'Codex');
    expect(find.text('恢复 CLI 自带设置'), findsOneWidget);
    expect(writes, isEmpty);
    await tester.tap(find.text('DeepSeek 账号').last);
    await tester.pumpAndSettle();
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'profileId': 'account-deepseek-account',
      'revision': 'restored-login',
      'program': 'CODEX',
      'model': 'deepseek-fixture',
    });
  });

  testWidgets('按助手开户前可以先选模型账号，不默认登录官方 CLI 或启动助手', (t) async {
    await mount(t, {'id': ''});
    await tap(t, account);
    await tap(t, '按 Agent');
    await tap(t, 'Codex');
    expect(find.text('登录 Codex'), findsOneWidget);
    await tap(t, '登录模型账号');
    expect(find.text('登录 DeepSeek'), findsOneWidget);
    expect(find.text('填写 API Key'), findsOneWidget);
    expect(calls, ['hubProfiles']);
    expect(writes, isEmpty);
  });

  for (final changed in [false, true]) {
    testWidgets('按助手已有渠道未授权时可直达可见范围，主机变化 $changed', (t) async {
      await mount(t, {'id': ''}, hasProfiles: true, restrictCodex: true);
      await tap(t, account);
      await tap(t, '按 Agent');
      await tap(t, 'Codex');
      expect(find.text('本地渠道'), findsNothing);
      expect(find.text('local/demo'), findsNothing);
      expect(find.text('登录模型账号'), findsNothing);
      if (changed) chat.apply({'agentScope': 'different'});
      await tap(t, '设置可用模型');
      expect(find.text('本地渠道'), changed ? findsNothing : findsOneWidget);
      expect(calls, ['hubProfiles']);
      expect(writes, isEmpty);
    });
  }

  for (final tab in ['按渠道', '账号登录']) {
    testWidgets('DeepSeek 获取失败后在$tab原地刷新，新增入口不借用上个账号错误', (t) async {
      await mount(
        t,
        {'id': ''},
        independent: true,
        emptyDeepSeek: true,
        failedListing: true,
      );
      await tap(t, account);
      await tap(t, tab);
      const hint = '模型获取失败，点此刷新';
      expect(find.text(hint), findsOneWidget);
      if (tab == '账号登录') expect(find.text('添加 DeepSeek 账号'), findsOneWidget);
      expect(calls, ['hubProfiles']);
      await tap(t, hint);
      expect(calls, ['hubProfiles', 'hubDeepSeekRefresh', 'hubProfiles']);
      expect(find.text(hint), findsNothing);
      await tap(t, '按 Agent');
      await tap(t, 'Codex');
      expect(find.text('选模型'), findsOneWidget);
      expect(writes, isEmpty);
    });
  }

  testWidgets('DeepSeek 获取失败后暂停渠道优先显示已暂停，点行不能发送模型请求', (t) async {
    await mount(
      t,
      {'id': ''},
      independent: true,
      emptyDeepSeek: true,
      failedListing: true,
      pausedListing: true,
    );
    await tap(t, account);
    await tap(t, '按渠道');
    expect(find.text('模型获取失败，点此刷新'), findsNothing);
    await tap(t, '已暂停');
    expect(calls, ['hubProfiles']);
    expect(writes, isEmpty);
  });

  for (final cached in [true, false]) {
    testWidgets('DeepSeek 多账号刷新只针对失败的那个，仍有缓存 $cached', (t) async {
      await mount(
        t,
        {'id': ''},
        independent: true,
        anotherDeepSeek: true,
        emptyDeepSeek: !cached,
        failedListing: true,
      );
      await tap(t, account);
      await tap(t, '账号登录');
      expect(find.text('其他 DeepSeek'), findsOneWidget);
      expect(find.text('模型获取失败，点此刷新'), findsOneWidget);
      await tap(t, '模型获取失败，点此刷新');
      expect(calls, ['hubProfiles', 'hubDeepSeekRefresh', 'hubProfiles']);
      expect(find.text('模型获取失败，点此刷新'), findsNothing);
      expect(writes, isEmpty);
    });
  }

  testWidgets('DeepSeek 刷新操作失败不把错误挂在另一个账号或重新授权入口', (t) async {
    await mount(
      t,
      {'id': ''},
      independent: true,
      anotherDeepSeek: true,
      emptyDeepSeek: true,
      failedListing: true,
      rejectListing: true,
    );
    await tap(t, account);
    await tap(t, '账号登录');
    await tap(t, '模型获取失败，点此刷新');
    expect(calls, ['hubProfiles', 'hubDeepSeekRefresh']);
    expect(find.text('获取模型失败，请重试'), findsOneWidget);
    expect(
      find.ancestor(
        of: find.text('获取模型失败，请重试'),
        matching: find.byType(TextButton),
      ),
      findsNothing,
    );
    expect(calls, isNot(contains('hubDeepSeekStart')));
    expect(writes, isEmpty);
  });

  testWidgets('多个 DeepSeek 账号有缓存时刷新失败仍能在原账号重试，成功后清除提示', (t) async {
    await mount(
      t,
      {'id': ''},
      independent: true,
      anotherDeepSeek: true,
      failedListing: true,
      rejectFirstListing: true,
    );
    await tap(t, account);
    await tap(t, '账号登录');
    await tap(t, '模型获取失败，点此刷新');
    final retry = find.text('获取模型失败，请重试');
    expect(
      find.ancestor(
        of: retry,
        matching: find.byWidgetPredicate((w) => w is TextButton),
      ),
      findsOneWidget,
    );
    expect(
      t.getTopLeft(retry).dy,
      greaterThan(t.getTopLeft(find.text('DeepSeek')).dy),
    );
    expect(
      t.getTopLeft(retry).dy,
      lessThan(t.getTopLeft(find.text('添加 DeepSeek 账号')).dy),
    );
    await tap(t, '获取模型失败，请重试');
    expect(calls, [
      'hubProfiles',
      'hubDeepSeekRefresh',
      'hubDeepSeekRefresh',
      'hubProfiles',
    ]);
    expect(retry, findsNothing);
    expect(find.text('模型获取失败，点此刷新'), findsNothing);
    expect(writes, isEmpty);
  });

  testWidgets('账号空目录可以从助手分配跳到账户刷新，不主动请求模型或登录 CLI', (t) async {
    await mount(t, {'id': ''}, independent: true, emptyDeepSeek: true);
    await tap(t, account);
    await tap(t, '按 Agent');
    await tap(t, 'Codex');
    expect(find.text('登录 Codex'), findsOneWidget);
    expect(find.text('设置可用模型'), findsNothing);
    await tap(t, '检查账号与模型');
    expect(find.byTooltip('管理 DeepSeek 账号'), findsOneWidget);
    expect(calls, ['hubProfiles']);
    expect(writes, isEmpty);
    await t.tap(find.byTooltip('管理 DeepSeek 账号'));
    await t.pumpAndSettle();
    await tap(t, '刷新模型');
    expect(calls.where((v) => v == 'hubDeepSeekRefresh'), hasLength(1));
    expect(writes, isEmpty);
    await tap(t, '按 Agent');
    await tap(t, 'Codex');
    expect(find.text('选模型'), findsOneWidget);
    expect(find.text('ds-other'), findsNothing);
    expect(find.text('ds-hidden'), findsNothing);
    expect(find.text('检查账号与模型'), findsNothing);
    expect(writes, isEmpty);
  });

  testWidgets('按 Agent 直接点渠道也必须提交展示出的模型和版本', (tester) async {
    await mount(tester, {'id': ''}, hasProfiles: true);
    await tap(tester, account);
    await tap(tester, '按 Agent');
    await tap(tester, 'Codex');
    await tap(tester, '本地渠道');
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'profileId': 'channel-one',
      'revision': 'first-revision',
      'program': 'CODEX',
      'model': 'local/demo',
    });
  });

  testWidgets('渠道撤销可见范围后保留解除入口，隐藏渠道与模型并拦截换主机后的操作', (tester) async {
    await mount(
      tester,
      {'id': ''},
      hasProfiles: true,
      overrideModel: true,
      restrictCodex: true,
    );
    await tap(tester, account);
    await tap(tester, '按 Agent');
    expect(find.text('渠道不可用'), findsOneWidget);
    expect(find.text('本地渠道'), findsNothing);
    expect(find.text('local/second'), findsNothing);
    await tap(tester, 'Codex');
    expect(find.text('恢复 CLI 自带设置'), findsOneWidget);
    chat.apply({'agentScope': 'elsewhere'});
    await tap(tester, '恢复 CLI 自带设置');
    expect(writes, isEmpty);
  });

  testWidgets('按 Agent 恢复 CLI 自带设置须明确解除绑定', (tester) async {
    await mount(tester, {'id': ''}, hasProfiles: true, overrideModel: true);
    await tap(tester, account);
    await tap(tester, '按 Agent');
    await tap(tester, 'Codex');
    await tap(tester, '恢复 CLI 自带设置');
    expect(writes.single, {
      'id': '',
      'scope': 'phone',
      'profileId': '',
      'program': 'CODEX',
      'useDefault': true,
    });
  });

  testWidgets('Antigravity 可在本机渠道与个人账号间明确切换，保留 API Key 入口', (tester) async {
    await mount(
      tester,
      {
        'id': 'agy-thread',
        'program': 'ANTIGRAVITY',
        'agent': 'Antigravity',
        'cli': true,
      },
      independent: true,
      agy: true,
    );
    await tap(tester, picker);
    expect(find.text('Antigravity 官方账号'), findsOneWidget);
    expect(find.text('使用 CLI 自带设置'), findsOneWidget);
    expect(find.text('填写 API Key'), findsOneWidget);
    expect(find.text('ds-other'), findsNothing);
    await tap(tester, 'ds-coding');
    await tap(tester, '确认切换');
    expect(writes.single, {
      'id': 'agy-thread',
      'modelTicket': 'turn-A',
      'keepConversation': false,
      'profileId': 'deepseek-independent',
      'revision': 'local-revision',
      'scope': 'phone',
      'model': 'ds-coding',
    });
  });

  testWidgets('复用已保存凭据只给当前 CLI 选择另一个模型', (tester) async {
    await mount(tester, {
      'id': 'cli1',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    await tap(tester, '获取更多模型');
    await tap(tester, 'local/second');
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(find.text('正在核对模型'), findsOneWidget);
    expect(find.text('已选择，连接本机 DSH 后自动应用'), findsNothing);
    final field = find.descendant(
      of: find.byType(Composer),
      matching: find.byType(TextField),
    );
    expect(
      tester.getBottomLeft(find.text('正在核对模型')).dy,
      lessThan(tester.getTopLeft(field).dy),
    );
    expect(field.hitTestable(), findsOneWidget);
    await tester.tap(field);
    await tester.pump();
    chat.keyboardPixels.value = 320;
    await tester.enterText(field, '可以接着写');
    await tester.pump(const Duration(seconds: 3));
    await tester.pumpAndSettle();
    expect(chat.input.text, '可以接着写');
    expect(find.text('正在核对模型'), findsNothing);
    expect(calls, ['hubProfiles', 'hubSavedModels', 'hubSelectCli', 'edit']);
    expect(writes.single, {
      'id': 'cli1',
      'scope': 'phone',
      'modelTicket': 'turn-A',
      'keepConversation': false,
      'revision': 'first-revision',
      'profileId': 'channel-one',
      'model': 'local/second',
    });
  });

  for (final (program, label, provider, title) in [
    ('GEMINI', 'Gemini CLI', 'google', 'Google Gemini'),
    ('CLAUDE', 'Claude Code', 'anthropic', 'Anthropic'),
    ('CODEX', 'Codex', 'openai', 'OpenAI 兼容'),
  ]) {
    testWidgets('从 $label 添加渠道会带上对应的协议，只分配给目标程序', (tester) async {
      await mount(tester, {'id': '', 'online': false});
      await tap(tester, account);
      await tap(tester, '按 Agent');
      await tap(tester, label);
      await tap(tester, '添加渠道');
      expect(find.text('为 $label 添加渠道'), findsOneWidget);
      expect(find.text(title).hitTestable(), findsOneWidget);
      expect(writes, isEmpty);
      for (final (field, value) in [
        ('API Key', 'test-only'),
        ('模型 ID', 'local/second'),
      ]) {
        final input = find.byWidgetPredicate(
          (w) => w is TextField && w.decoration?.labelText == field,
        );
        await tester.ensureVisible(input);
        await tester.enterText(input, value);
        await tester.pumpAndSettle();
      }
      await tap(tester, '保存并分配给 $label');
      expect(writes.single['profile']['agents'], [program]);
      expect(writes.single['profile']['provider'], provider);
      expect(writes.single['useDsh'], isFalse);
    });
  }

  testWidgets('从 Gemini 进入并共享 Magpie 时显示实际人数和保存范围', (tester) async {
    await mount(tester, {'id': '', 'online': false});
    for (final step in [
      account,
      '按 Agent',
      'Gemini CLI',
      '添加渠道',
      'Google Gemini',
      'Magpie 多协议网关',
      '无鉴权网关',
    ]) {
      await tap(tester, step);
    }
    final input = find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.labelText == '模型 ID',
    );
    await tester.enterText(input, 'vendor/model');
    await tester.pumpAndSettle();
    expect(find.text('保存并分配给 Gemini CLI'), findsOneWidget);
    for (final label in ['Claude Code', 'Pi']) {
      final chip = find.widgetWithText(FilterChip, label);
      await tester.ensureVisible(chip);
      await tester.pumpAndSettle();
      await tester.tap(chip);
      await tester.pumpAndSettle();
    }
    expect(writes, isEmpty);
    await tap(tester, '保存并分配给 3 个 Agent');
    final profile = writes.single['profile'];
    expect(profile['agents'], unorderedEquals(['GEMINI', 'CLAUDE', 'PI']));
    expect(profile['provider'], 'magpie');
    expect(writes.single['useDsh'], isFalse);
  });

  testWidgets('重选当前渠道不改变独立模型，只有显式选择默认值才写回', (tester) async {
    await mount(
      tester,
      {'id': '', 'online': false},
      hasProfiles: true,
      overrideModel: true,
    );
    await tap(tester, account);
    await tap(tester, '按 Agent');
    await tap(tester, 'Codex');
    expect(find.text('使用渠道默认模型'), findsOneWidget);
    final selected = find.widgetWithText(ListTile, 'local/second');
    expect(selected, findsOneWidget);
    await tester.tap(selected);
    await tester.pumpAndSettle();
    expect(writes, isEmpty);
    await tap(tester, 'Codex');
    await tap(tester, '选模型');
    expect(
      tester
          .widget<ListTile>(find.widgetWithText(ListTile, 'local/second'))
          .selected,
      isTrue,
    );
    await tap(tester, 'local/demo');
    expect(writes.single['model'], 'local/demo');
    expect(writes.single['program'], 'CODEX');
  });

  testWidgets('在账号页按 Agent 配置不需要启动对话，也不重填凭据', (tester) async {
    await mount(tester, {'id': '', 'online': false}, hasProfiles: true);
    await tap(tester, account);
    await tap(tester, '按 Agent');
    await tap(tester, 'Codex');
    await tap(tester, '选模型');
    await tap(tester, 'local/second');
    expect(writes.single, {
      'id': '',
      'program': 'CODEX',
      'scope': 'phone',
      'revision': 'first-revision',
      'profileId': 'channel-one',
      'model': 'local/second',
    });
  });

  for (final (program, label) in [('PI', 'Pi'), ('OPENCODE', 'OpenCode')]) {
    testWidgets('$label 可从 Magpie 取模型，确认后才在当前会话切换', (tester) async {
      await mount(
        tester,
        {
          'id': 'active',
          'online': true,
          'cli': true,
          'program': program,
          'agent': label,
        },
        hasProfiles: true,
        gateway: true,
      );
      await tap(tester, picker);
      await tap(tester, '获取更多模型');
      await tap(tester, 'local/second');
      expect(writes, isEmpty);
      await tap(tester, '确认切换');
      expect(calls, ['hubProfiles', 'hubSavedModels', 'hubSelectCli']);
      expect(writes.single, {
        'id': 'active',
        'scope': 'phone',
        'modelTicket': 'turn-A',
        'keepConversation': false,
        'revision': 'first-revision',
        'profileId': 'channel-one',
        'model': 'local/second',
      });
    });

    testWidgets('$label 在账号页能独立分配 Magpie 模型', (tester) async {
      await mount(
        tester,
        {'id': '', 'online': false},
        hasProfiles: true,
        gateway: true,
      );
      await tap(tester, account);
      await tap(tester, '按 Agent');
      await tap(tester, label);
      await tap(tester, '选模型');
      await tap(tester, 'local/second');
      expect(writes.single, {
        'id': '',
        'program': program,
        'scope': 'phone',
        'revision': 'first-revision',
        'profileId': 'channel-one',
        'model': 'local/second',
      });
    });
  }

  testWidgets('自定义地址可同时分享给 Pi 和 OpenCode', (tester) async {
    await mount(tester, {'id': '', 'online': false});
    await tap(tester, account);
    await tap(tester, '填写 API Key');
    await tap(tester, 'OpenAI 兼容');
    await tap(tester, 'Magpie 多协议网关');
    await tap(tester, '无鉴权网关');
    final input = find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.labelText == '模型 ID',
    );
    await tester.enterText(input, 'vendor/model');
    await tester.pumpAndSettle();
    for (final label in ['Pi', 'OpenCode']) {
      await tap(tester, label);
    }
    expect(find.text('用于本机 DSH'), findsNothing);
    await tap(tester, '设为新对话默认渠道');
    await tap(tester, '保存并分配给 2 个 Agent');
    expect(writes.single['useDsh'], false);
    final profile = writes.single['profile'];
    expect(profile['visible'], unorderedEquals(['PI', 'OPENCODE']));
    expect(profile['agents'], unorderedEquals(['PI', 'OPENCODE']));
    expect(profile['baseUrl'], 'http://127.0.0.1:3425/v1');
    expect(profile['model'], 'vendor/model');
    expect(profile['noAuth'], true);
  });

  for (final enabled in [true, false]) {
    testWidgets('已安装 DSH 时填写 API Key，保存时提交用于本机 DSH 的开关值 $enabled', (
      tester,
    ) async {
      await mount(tester, {
        'id': '',
        'installed': true,
        'online': false,
        'needsGuide': true,
      });
      await tap(tester, account);
      await tap(tester, '填写 API Key');
      for (final (label, value) in [
        ('API Key', 'fake-for-widget-test'),
        ('模型 ID', 'example/model'),
      ]) {
        final input = find.byWidgetPredicate(
          (w) => w is TextField && w.decoration?.labelText == label,
        );
        await tester.ensureVisible(input);
        await tester.enterText(input, value);
        await tester.pumpAndSettle();
      }
      if (enabled) await tap(tester, '用于本机 DSH');
      await tap(tester, enabled ? '保存并使用' : '保存');
      expect(calls, ['hubProfiles', 'hubSave', 'hubProfiles']);
      final write = writes.single;
      expect(write['useDsh'], enabled);
      expect(write['profile']['model'], 'example/model');
      expect(write['profile']['apiKey'], 'fake-for-widget-test');
    });
  }
  testWidgets('短模型列表按内容收起，授权和切换前不改配置', (tester) async {
    await mount(tester, {
      'id': 'cli1',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
      'currentModel': 'local/second',
      'currentChannelId': 'channel-one',
    }, hasProfiles: true);
    await tap(tester, 'local/second');
    await tap(tester, '获取更多模型');
    final selected = find.descendant(
      of: find.byType(BottomSheet).last,
      matching: find.widgetWithText(ListTile, 'local/second'),
    );
    expect(tester.getTopLeft(selected).dy, greaterThan(440));
    expect(tester.widget<ListTile>(selected).selected, isTrue);
    expect(find.byIcon(Icons.check_rounded), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(writes, isEmpty);
    expect(find.text('获取更多模型'), findsOneWidget);
  });
  testWidgets('短模型列表无会话来源时不勾选渠道默认模型', (tester) async {
    await mount(tester, {
      'id': 'cli1',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
    }, hasProfiles: true);
    await tap(tester, picker);
    await tap(tester, '获取更多模型');
    expect(find.text('local/second'), findsOneWidget);
    expect(find.byIcon(Icons.check_rounded), findsNothing);
    expect(writes, isEmpty);
  });
  testWidgets('长模型目录支持别名和空结果，键盘收窄可见高度时不溢出', (tester) async {
    await mount(
      tester,
      {'id': 'cli1', 'cli': true, 'program': 'CODEX', 'agent': 'Codex'},
      hasProfiles: true,
      discovered: [
        'deepseek/deepseek-flash',
        for (var i = 0; i < 40; i++) 'models/$i',
      ],
    );
    await tap(tester, picker);
    await tap(tester, '获取更多模型');
    final search = find.widgetWithText(TextField, '搜索模型');
    await tester.enterText(search, 'Missing model');
    await tester.pumpAndSettle();
    expect(find.text('没有找到匹配项'), findsOneWidget);
    await tester.enterText(search, 'DeepSeek Flash');
    await tester.pumpAndSettle();
    expect(find.text('deepseek/deepseek-flash'), findsOneWidget);
    tester.view.physicalSize = const Size(320, 165);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    tester.view.physicalSize = sizes.first;
    await tester.pumpAndSettle();
    await tap(tester, 'deepseek/deepseek-flash');
    expect(writes, isEmpty);
    await tap(tester, '确认切换');
    expect(writes.single['model'], 'deepseek/deepseek-flash');
  });
  testWidgets('已保存渠道时仍能直接进入账号登录与按助手配置，切页不触发授权或写入', (tester) async {
    await mount(tester, {'id': 'demo', 'online': true}, hasProfiles: true);
    await tap(tester, account);
    expect(find.text('本地渠道'), findsOneWidget);
    expect(find.text('账号登录').hitTestable(), findsOneWidget);
    expect(find.text('登录 DeepSeek'), findsNothing);
    await tap(tester, '按 Agent');
    expect(find.text('账号登录').hitTestable(), findsOneWidget);
    await tap(tester, '账号登录');
    expect(find.text('CLI 专用登录'), findsOneWidget);
    expect(find.text('登录 DeepSeek'), findsOneWidget);
    expect(calls, isNot(contains('hubAccountStart')));
    expect(calls, isNot(contains('loginCodex')));
    expect(writes, isEmpty);
  });
  testWidgets('按 Agent 同时列出 DSH 与 Antigravity，选择官方登录不会静默安装', (t) async {
    await mount(t, {
      'id': 's',
      'installed': true,
      'online': true,
      'agentSetup': [
        {'program': 'ANTIGRAVITY', 'state': 'MISSING'},
      ],
    }, hasProfiles: true);
    await tap(t, account);
    await tap(t, '按 Agent');
    expect(find.text('DSH'), findsOneWidget);
    await tap(t, 'DSH');
    expect(calls, contains('hubCatalog'));
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    await tap(t, 'Antigravity');
    expect(find.text('设置渠道可见范围'), findsOneWidget);
    expect(find.text('检测安装版本'), findsOneWidget);
    expect(find.byTooltip('安装 Antigravity'), findsNothing);
    await tap(t, '登录 Antigravity');
    expect(find.byTooltip('安装 Antigravity'), findsOneWidget);
    expect(find.text('登录终端'), findsNothing);
    expect(calls, isNot(contains('installAgent')));
    expect(writes, isEmpty);
  });

  testWidgets('官方 CLI 登录先显示所选程序的可用性，主机切换后旧按钮失效', (t) async {
    await mount(t, {
      'id': 's',
      'installed': true,
      'online': true,
      'agentSetup': [
        {'program': 'QWEN', 'state': 'INSTALLED'},
      ],
    });
    await tap(t, account);
    await tap(t, 'CLI 专用登录');
    expect(find.text('登录 Claude Code'), findsNothing);
    expect(find.text('登录 Gemini CLI'), findsNothing);
    await tap(t, '登录 Qwen Code');
    expect(find.text('登录终端'), findsOneWidget);
    expect(find.text('启动'), findsNothing);
    expect(find.textContaining('/auth'), findsOneWidget);
    expect(calls, isNot(contains('agent')));
    chat.apply({'remote': true, 'host': '远程'});
    await t.pumpAndSettle();
    expect(find.text('登录终端'), findsNothing);
    expect(writes, isEmpty);
  });

  testWidgets('指定助手的渠道面板能直达登录，保留已分配的模型', (t) async {
    await mount(
      t,
      {
        'id': 's',
        'installed': true,
        'agentSetup': [
          {'program': 'CODEX', 'state': 'INSTALLED'},
        ],
      },
      hasProfiles: true,
      overrideModel: true,
    );
    await tap(t, account);
    await tap(t, '按 Agent');
    await tap(t, 'Codex');
    await tap(t, '登录 Codex');
    expect(find.text('用 ChatGPT 登录'), findsOneWidget);
    expect(calls, isNot(contains('loginCodex')));
    expect(writes, isEmpty);
  });

  testWidgets('英文登录搜索直接进入登录分栏，不启动设备授权', (tester) async {
    await mount(tester, {'id': '', 'online': false}, hasProfiles: true);
    showDouyaSettings(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'Codex login');
    await tester.pumpAndSettle();
    await tap(tester, '账号与模型');
    expect(find.text('CLI 专用登录'), findsOneWidget);
    expect(calls, isNot(contains('loginCodex')));
    expect(writes, isEmpty);
  });

  testWidgets('账号搜索可直接打开登录方法，未安装时其他 CLI 登录提供下一步', (tester) async {
    await mount(tester, {
      'id': '',
      'online': false,
      'installed': false,
    }, hasProfiles: true);
    showDouyaSettings(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'Ｃｏｄｅｘ　登陆');
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await tap(tester, '账号与模型');
    expect(find.text('CLI 专用登录'), findsOneWidget);
    await tap(tester, 'CLI 专用登录');
    await tap(tester, '其他 CLI 登录');
    expect(find.text('运行环境'), findsOneWidget);
    expect(calls, isNot(contains('start')));
    expect(writes, isEmpty);
  });
}
