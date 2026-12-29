// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter/services.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  late int inspections;
  Wire? launchOptions;
  void Function(String)? refreshAccount;
  bool parallel = false;
  setUp(() {
    launchOptions = null;
    refreshAccount = null;
    parallel = false;
  });

  Future<void> open(WidgetTester tester, [Wire? state]) async {
    calls = [];
    inspections = 0;
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubLaunchOptions') {
          return launchOptions ?? <String, dynamic>{'profiles': []};
        }
        if (method == 'agentInventory') {
          inspections++;
          return null;
        }
        calls.add((method, args));
        if (method == 'hubDeepSeekRefresh' || method == 'hubPlanRefresh') {
          refreshAccount?.call(args['profileId'] as String);
          return {'issue': ''};
        }
        if (method == 'hubRuntime') {
          return {
            'active': 'PROOT',
            'stopped': false,
            'ready': false,
            'npmMissing': true,
            'repairable': true,
          };
        }
        if (method == 'hubProfiles') return launchOptions;
        return null;
      },
    );
    chat.apply(state ?? {'id': 'one', 'host': '开发机', 'sshOnly': true});
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () =>
                  chooseAgent(context, chat, forParallel: parallel),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
  }

  Future<void> tap(WidgetTester tester, Finder control) async {
    await tester.ensureVisible(control);
    await tester.pumpAndSettle();
    await tester.tap(control);
    await tester.pumpAndSettle();
  }

  testWidgets('打开列表只读取一次安装状态，未安装与已安装的操作区分开', (tester) async {
    await open(tester, {
      'id': 'one',
      'agentReady': true,
      'agentScope': 'phone',
    });
    expect(inspections, 1);
    chat.apply({'checkingAgents': true});
    await tester.pump();
    expect(find.text('正在检测'), findsOneWidget);
    expect(find.byTooltip('安装 Qwen Code'), findsNothing);
    chat.apply({
      'checkingAgents': false,
      'agentSetup': [
        {'program': 'QWEN', 'state': 'INSTALLED'},
        {'program': 'GOOSE', 'state': 'MISSING'},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.byTooltip('安装 Qwen Code'), findsNothing);
    expect(find.byTooltip('安装 Goose'), findsOneWidget);
    expect(find.text('已安装'), findsOneWidget);
    expect(find.text('未安装'), findsOneWidget);
    expect(find.byTooltip('检测 Qwen Code'), findsNothing);
    expect(find.byTooltip('检测 Goose'), findsNothing);
    expect(inspections, 1);
    await tap(tester, find.byTooltip('重新检测全部 Agent'));
    expect(inspections, 2);
    await tap(tester, find.text('Qwen Code'));
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2, {
      'id': 'one',
      'program': 'QWEN',
      'scope': 'phone',
      'useDefault': true,
    });
  });

  testWidgets('启动途中打开选择器，首次恢复本机 DSH 对话后自动检测一次', (tester) async {
    await open(tester, {
      'id': '',
      'agentReady': true,
      'host': '本机',
      'agentScope': 'local',
      'serviceStarting': true,
      'agentBusy': true,
    });
    expect(inspections, 0);
    chat.apply({
      'id': 'restored',
      'agentReady': true,
      'online': true,
      'host': '本机',
      'agentScope': 'local',
      'serviceStarting': false,
      'agentBusy': false,
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换'), findsNothing);
    expect(inspections, 1);
    chat.apply({'running': true});
    await tester.pumpAndSettle();
    expect(inspections, 1);
    chat.apply({'agentScope': 'another'});
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换'), findsOneWidget);
  });

  testWidgets('Codex 启动时选可见的 DeepSeek 模型，不要求 ChatGPT 登录', (tester) async {
    final channel = <String, dynamic>{
      'id': 'deepseek-local',
      'provider': 'deepseek-login',
      'name': 'DeepSeek',
      'revision': 'r1',
      'shared': true,
      'account': true,
      'agents': <String>[],
      'visible': ['CODEX'],
      'model': 'ds-a',
      'models': ['ds-a', 'ds-b', 'ds-c'],
      'modelAccess': {
        'CODEX': ['ds-a', 'ds-b'],
      },
    };
    launchOptions = {
      'profiles': [
        channel,
        {...channel, 'id': 'paused', 'name': '已暂停渠道', 'enabled': false},
        {
          ...channel,
          'id': 'hidden',
          'name': '其他用户',
          'visible': ['CLAUDE'],
        },
      ],
      'compatible': {
        'deepseek-login': ['CODEX', 'CLAUDE'],
      },
    };
    await open(tester, {
      'id': '',
      'host': '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'installed': false,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    await tap(tester, find.text('Codex'));
    expect(find.text('已暂停渠道'), findsNothing);
    expect(find.text('其他用户'), findsNothing);
    expect(find.text('ds-c'), findsNothing);
    expect(find.text('ds-a'), findsOneWidget);
    await tap(tester, find.text('ds-b'));
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2, {
      'id': '',
      'program': 'CODEX',
      'scope': 'phone',
      'profileId': 'deepseek-local',
      'revision': 'r1',
      'model': 'ds-b',
    });
  });

  testWidgets('原模型下架时必须重选，不能按剩余目录的第一项启动', (tester) async {
    final channel = <String, dynamic>{
      'id': 'deepseek-local',
      'provider': 'deepseek-login',
      'name': 'DeepSeek',
      'revision': 'r1',
      'shared': true,
      'account': true,
      'agents': ['CODEX'],
      'needsChoice': ['CODEX'],
      'visible': ['CODEX'],
      'model': 'ds-a',
      'models': ['ds-a', 'ds-b', 'ds-c'],
      'modelAccess': {
        'CODEX': ['ds-a', 'ds-b'],
      },
    };
    launchOptions = {
      'profiles': [
        channel,
        {...channel, 'id': 'paused', 'name': '已暂停渠道', 'enabled': false},
        {
          ...channel,
          'id': 'hidden',
          'name': '其他用户',
          'visible': ['CLAUDE'],
        },
      ],
      'compatible': {
        'deepseek-login': ['CODEX', 'CLAUDE'],
      },
    };
    await open(tester, {
      'id': '',
      'host': '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'installed': false,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    expect(find.text('原模型不可用，重新选择'), findsOneWidget);
    await tap(tester, find.text('Codex'));
    expect(calls, isEmpty);
    expect(find.text('ds-c'), findsNothing);
    expect(find.text('ds-a'), findsOneWidget);
    expect(find.byIcon(Icons.check_circle), findsNothing);
    await tap(tester, find.text('ds-b'));
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2['profileId'], 'deepseek-local');
    expect(calls.single.$2['model'], 'ds-b');
  });

  Future<void> legacyBinding(
    WidgetTester t, {
    bool online = false,
    bool installed = true,
  }) async {
    launchOptions = {
      'dshStartId': '7',
      'profiles': [
        {
          'id': 'account-deepseek-account',
          'provider': 'deepseek-account',
          'name': 'DeepSeek 账号',
          'revision': 'dsh-version',
          'shared': true,
          'account': true,
          'signedIn': true,
          'agents': ['CODEX', 'CLAUDE'],
          'visible': ['CODEX', 'CLAUDE'],
          'model': 'flash',
          'models': ['flash', 'pro'],
          'modelAccess': {
            'CODEX': ['pro'],
            'CLAUDE': ['flash'],
          },
        },
      ],
      'compatible': {
        'deepseek-account': ['CODEX', 'CLAUDE'],
      },
    };
    await open(t, {
      'id': '',
      'host': '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'installed': installed,
      'online': online,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
        {'program': 'CLAUDE', 'state': 'INSTALLED'},
      ],
    });
  }

  for (final member in [false, true]) {
    testWidgets('已绑定本机 DSH 账号要先确认，按助手启动原模型 · 协作 $member', (t) async {
      parallel = member;
      await legacyBinding(t);
      await tap(t, find.text('Codex'));
      expect(find.text('使用本机 DSH 账号？'), findsOneWidget);
      expect(find.textContaining('Codex · pro'), findsOneWidget);
      expect(calls, isEmpty);
      await tap(t, find.text('取消'));
      expect(calls, isEmpty);
      await tap(t, find.text('Claude Code'));
      expect(find.textContaining('Claude Code · flash'), findsOneWidget);
      await tap(t, find.text('启动并使用'));
      expect(calls.single.$1, member ? 'parallelAdd' : 'agent');
      expect(calls.single.$2, {
        'id': '',
        'program': 'CLAUDE',
        'scope': 'phone',
        'profileId': 'account-deepseek-account',
        'startBoundDsh': '7',
        'revision': 'dsh-version',
        'model': 'flash',
      });
    });
  }

  testWidgets('选择本机 DSH 时能转到独立登录，不擅自授权、改变分配或启动 DSH', (t) async {
    await legacyBinding(t);
    await tap(t, find.byTooltip('切换 Codex 模型'));
    expect(find.text('flash'), findsNothing);
    await tap(t, find.text('pro'));
    await tap(t, find.text('独立登录'));
    expect(find.text('登录 DeepSeek'), findsOneWidget);
    expect(calls.map((item) => item.$1), ['hubProfiles']);
  });

  testWidgets('未安装 DSH 时保留旧分配，只能转向独立登录或取消', (t) async {
    await legacyBinding(t, installed: false);
    await tap(t, find.text('Codex'));
    expect(find.text('独立登录'), findsOneWidget);
    expect(find.text('启动并使用'), findsNothing);
    expect(find.text('继续使用'), findsNothing);
    await tap(t, find.text('取消'));
    expect(calls, isEmpty);
  });

  testWidgets('继续用在线账号不会授予稍后重新启动的许可', (t) async {
    await legacyBinding(t, online: true);
    await tap(t, find.text('Codex'));
    await tap(t, find.text('继续使用'));
    expect(calls.single.$2.containsKey('startBoundDsh'), isFalse);
  });

  testWidgets('本机 DSH 已在线时切换主机，旧确认不能提交', (t) async {
    await legacyBinding(t, online: true);
    await tap(t, find.text('Codex'));
    expect(find.text('继续使用'), findsOneWidget);
    chat.apply({'agentScope': 'another'});
    await tap(t, find.text('继续使用'));
    expect(calls, isEmpty);
  });

  Wire unavailable({bool assigned = true}) => {
    'id': 'ds-local',
    'provider': 'deepseek-login',
    'revision': 'before',
    'shared': true,
    'account': true,
    'name': 'DeepSeek',
    'agents': [if (assigned) 'CODEX'],
    'enabled': true,
    'signedIn': true,
    'available': false,
    'visible': ['CODEX'],
    'models': <String>[],
    'model': '',
  };

  Future<void> openChannels(WidgetTester tester, List<Wire> profiles) async {
    launchOptions = {
      'profiles': profiles,
      'compatible': {
        'deepseek-login': ['CODEX', 'CLAUDE'],
        'chatgpt': ['CODEX'],
      },
    };
    await open(tester, {
      'id': '',
      'host': '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'installed': false,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
  }

  testWidgets('一个渠道只给指定 Agent，其他助手不会引起全局刷新或自动改用自带账号', (t) async {
    final codex = unavailable()
      ..addAll({
        'available': true,
        'model': 'ds-fast',
        'models': ['ds-fast', 'deepseek-pro'],
      });
    launchOptions = {
      'profiles': [codex],
      'compatible': {
        'deepseek-login': ['CODEX', 'CLAUDE'],
      },
    };
    await open(t, {
      'id': '',
      'agentReady': true,
      'agentScope': 'phone',
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
        {'program': 'CLAUDE', 'state': 'INSTALLED'},
      ],
    });
    expect(find.textContaining('ds-fast'), findsOneWidget);
    expect(find.text('部分渠道暂无可用模型'), findsNothing);
    expect(find.text('刷新模型'), findsNothing);
    await tap(t, find.text('Claude Code'));
    expect(calls.map((item) => item.$1), ['hubProfiles']);
    expect(find.text('按 Agent'), findsOneWidget);
  });

  testWidgets('主动隐藏、暂停或空授权的未分配渠道不引导刷新，也不会擅自登录', (t) async {
    final row = unavailable(assigned: false);
    await openChannels(t, [
      {...row, 'id': 'paused', 'enabled': false},
      {
        ...row,
        'id': 'hidden',
        'visible': ['CLAUDE'],
      },
      {
        ...row,
        'id': 'restricted',
        'modelAccess': {'CODEX': <String>[]},
      },
    ]);
    expect(find.text('刷新模型'), findsNothing);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    await tap(t, find.text('Codex'));
    expect(calls.map((item) => item.$1), ['hubProfiles']);
  });

  testWidgets('空目录直接刷新，跳过暂停、隐藏和已退出账号，点击后仍要选择具体模型', (tester) async {
    final channel = unavailable(assigned: false);
    refreshAccount = (id) {
      expect(id, 'ds-local');
      channel.addAll({
        'available': true,
        'revision': 'fresh',
        'model': 'ds-fast',
        'models': ['ds-fast', 'ds-pro'],
      });
    };
    await openChannels(tester, [
      channel,
      {...channel, 'id': 'paused', 'enabled': false},
      {
        ...channel,
        'id': 'hidden',
        'visible': ['CLAUDE'],
      },
      {...channel, 'id': 'expired', 'signedIn': false},
      {
        ...channel,
        'id': 'denied',
        'modelAccess': {'CODEX': <String>[]},
      },
    ]);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    expect(find.text('账号与模型'), findsOneWidget);
    await tap(tester, find.text('刷新模型'));
    expect(calls.single.$1, 'hubDeepSeekRefresh');
    expect(calls.single.$2['profileId'], 'ds-local');
    expect(find.text('刷新模型'), findsNothing);
    await tap(tester, find.text('Codex'));
    await tap(tester, find.text('ds-pro'));
    expect(calls.last.$1, 'agent');
    expect(calls.last.$2, {
      'id': '',
      'program': 'CODEX',
      'scope': 'phone',
      'profileId': 'ds-local',
      'revision': 'fresh',
      'model': 'ds-pro',
    });
  });

  testWidgets('多个计费账号互相独立，仍能刷新空目录而不覆盖可用账号', (tester) async {
    final current = unavailable()
      ..addAll({
        'id': 'working',
        'available': true,
        'model': 'ds-current',
        'models': ['ds-current'],
      });
    await openChannels(tester, [current, unavailable(assigned: false)]);
    await tap(tester, find.text('刷新模型'));
    expect(calls.single.$2['profileId'], 'ds-local');
    await tap(tester, find.text('Codex'));
    expect(calls.last.$2['profileId'], 'working');
    expect(calls.last.$2['model'], 'ds-current');
  });

  testWidgets('有账号但没有可用模型时，点程序名不会按 CLI 默认账号计费', (tester) async {
    await openChannels(tester, [unavailable(assigned: false)]);
    expect(find.text('自带设置'), findsOneWidget);
    await tap(tester, find.text('Codex'));
    expect(calls.single.$1, 'hubProfiles');
  });

  for (final member in [false, true]) {
    testWidgets('明确选自带设置要锁定主机和空绑定，协作成员 $member', (tester) async {
      parallel = member;
      await openChannels(tester, [unavailable(assigned: false)]);
      await tap(tester, find.text('自带设置'));
      expect(calls.single.$1, member ? 'parallelAdd' : 'agent');
      expect(calls.single.$2, {
        'id': '',
        'program': 'CODEX',
        'scope': 'phone',
        'useDefault': true,
      });
    });
  }

  testWidgets('渠道数据异常时不退回官方登录', (tester) async {
    launchOptions = {'profiles': null};
    await open(tester, {
      'id': '',
      'agentReady': true,
      'agentScope': 'phone',
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
        {'program': 'CLAUDE', 'state': 'INSTALLED'},
        {'program': 'PI', 'state': 'INSTALLED'},
      ],
    });
    expect(find.textContaining('账号读取失败'), findsOneWidget);
    expect(find.text('重试'), findsOneWidget);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    await tap(tester, find.text('Codex'));
    expect(calls, isEmpty);
    launchOptions = {'profiles': <Map<String, dynamic>>[]};
    await tap(tester, find.text('重试'));
    expect(find.textContaining('账号读取失败'), findsNothing);
    expect(find.text('Codex'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('已选账号不可用时点 Agent 直达账号管理，不擅自启动或登录', (tester) async {
    await openChannels(tester, [unavailable()]);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    await tap(tester, find.text('Codex'));
    expect(calls.map((item) => item.$1), ['hubProfiles']);
    expect(find.text('按 Agent'), findsOneWidget);
  });

  testWidgets('刷新途中切换主机时停止后续账号请求', (tester) async {
    final row = unavailable();
    refreshAccount = (id) => chat.apply({'agentScope': 'changed'});
    await openChannels(tester, [
      row,
      {...row, 'id': 'second'},
    ]);
    await tap(tester, find.text('刷新模型'));
    expect(calls.single.$1, 'hubDeepSeekRefresh');
    expect(find.textContaining('已切换'), findsOneWidget);
  });

  testWidgets('已分配渠道重新开放后只重读本机，必须再次点刷新才能访问账号', (tester) async {
    final row = unavailable()..['enabled'] = false;
    await openChannels(tester, [row]);
    expect(find.text('刷新模型'), findsNothing);
    expect(find.text('请检查已选渠道的开关和可见范围'), findsOneWidget);
    // 模拟其他窗口打开渠道。重新检查不应顺便发出新授权下的模型请求。
    row['enabled'] = true;
    await tap(tester, find.text('重新检查'));
    expect(calls, isEmpty);
    expect(find.text('重新检查'), findsNothing);
    await tap(tester, find.text('刷新模型'));
    expect(calls.single.$1, 'hubDeepSeekRefresh');
  });

  testWidgets('已暂停并撤销可见范围后重新检查只读本机列表', (tester) async {
    final row = unavailable()
      ..addAll({
        'enabled': false,
        'visible': ['CLAUDE'],
      });
    await openChannels(tester, [row]);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    expect(find.text('刷新模型'), findsNothing);
    expect(find.text('请检查已选渠道的开关和可见范围'), findsOneWidget);
    await tap(tester, find.text('重新检查'));
    expect(calls, isEmpty);
    await tap(tester, find.text('账号与模型'));
    expect(calls.single.$1, 'hubProfiles');
  });

  Wire agyChannel({bool grant = true}) => {
    'id': 'agy-channel',
    'revision': 'rev-1',
    'provider': 'openai',
    'name': '模型渠道',
    'agents': <String>[],
    'enabled': true,
    'available': true,
    'shared': true,
    'hasKey': true,
    'antigravity': grant,
    'canGrantAntigravity': true,
    'visible': ['CODEX', 'ANTIGRAVITY'],
    'model': 'ds-other',
    'models': ['ds-other', 'vendor/pro'],
    'modelAccess': {
      'ANTIGRAVITY': ['vendor/pro'],
    },
  };

  Future<void> openAgy(
    WidgetTester tester, {
    bool ready = true,
    bool grant = true,
  }) async {
    launchOptions = {
      'managedAntigravity': ready,
      'profiles': [agyChannel(grant: grant)],
      'compatible': {
        'openai': ['CODEX', 'ANTIGRAVITY'],
      },
    };
    await open(tester, {
      'id': '',
      'host': '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'agentSetup': [
        {
          'program': 'ANTIGRAVITY',
          'state': 'INSTALLED',
          'version': ready ? '1.6.4' : '1.6.3',
          'source': 'LOCAL',
        },
      ],
    });
  }

  testWidgets('Antigravity 只发经许可的模型原名、账号、版本与本机标识', (tester) async {
    await openAgy(tester);
    await tap(tester, find.text('Antigravity'));
    expect(find.text('ds-other'), findsNothing);
    await tap(tester, find.text('vendor/pro'));
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2, {
      'id': '',
      'program': 'ANTIGRAVITY',
      'profileId': 'agy-channel',
      'scope': 'phone',
      'revision': 'rev-1',
      'model': 'vendor/pro',
    });
  });

  testWidgets('Antigravity 旧版仍可用个人登录，不显示受管模型', (tester) async {
    await openAgy(tester, ready: false);
    expect(find.textContaining('1.6.4'), findsOneWidget);
    await tap(tester, find.text('Antigravity'));
    expect(find.text('vendor/pro'), findsNothing);
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2, {
      'id': '',
      'program': 'ANTIGRAVITY',
      'scope': 'phone',
      'useDefault': true,
    });
  });

  testWidgets('Antigravity 完成升级后在原面板重新读取授权', (tester) async {
    await openAgy(tester, ready: false);
    launchOptions!['managedAntigravity'] = true;
    chat.apply({
      'agentSetup': [
        {
          'program': 'ANTIGRAVITY',
          'state': 'INSTALLED',
          'version': '1.6.10',
          'source': 'LOCAL',
        },
      ],
    });
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
    await tap(tester, find.text('Antigravity'));
    expect(find.text('vendor/pro'), findsOneWidget);
  });

  testWidgets('Antigravity 旧的全部可见记录缺少单项授权，不展示模型或自动登录', (tester) async {
    await openAgy(tester, grant: false);
    expect(find.textContaining('vendor/pro'), findsNothing);
    await tap(tester, find.text('自带设置'));
    expect(calls.single.$2['useDefault'], true);
    expect(calls.single.$2.containsKey('profileId'), false);
  });

  testWidgets('没有环境或维护中不发起检测', (tester) async {
    await open(tester, {'id': '', 'installed': false});
    expect(inspections, 0);
    await tester.pumpWidget(const SizedBox.shrink());
    await open(tester, {'id': '', 'agentReady': true, 'agentBusy': true});
    expect(inspections, 0);
  });

  testWidgets('归档下载按实测字节显示进度，失败提供具体原因', (tester) async {
    await open(tester);
    chat.apply({
      'agentSetup': [
        {
          'program': 'GOOSE',
          'state': 'DOWNLOAD',
          'received': 25,
          'total': 100,
          'elapsed': 8,
        },
      ],
    });
    await tester.pump();
    expect(
      tester
          .widget<LinearProgressIndicator>(find.byType(LinearProgressIndicator))
          .value,
      .25,
    );
    expect(find.textContaining('25%'), findsOneWidget);
    chat.apply({
      'agentSetup': [
        {'program': 'GOOSE', 'state': 'HASH_MISMATCH'},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('校验不一致'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsNothing);
  });

  testWidgets('本机缺少 npm 时优先打开运行环境，不反复确认失败的安装', (tester) async {
    await open(tester, {
      'id': 'one',
      'agentReady': true,
      'host': '本机',
      'agentScope': 'phone',
      'npmMissing': true,
      'runtimeControls': true,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'MISSING'},
        {'program': 'CLAUDE', 'state': 'INSTALLED'},
      ],
    });
    expect(find.textContaining('npm 需要修复'), findsOneWidget);
    await tap(tester, find.byTooltip('安装 Codex'));
    expect(find.text('运行环境'), findsOneWidget);
    expect(find.text('检查并修复环境'), findsOneWidget);
    expect(find.text('确认安装'), findsNothing);
    expect(calls.map((entry) => entry.$1), ['hubRuntime']);
  });

  testWidgets('安装明确告知主机、来源与登录，确认前不发出安装请求', (tester) async {
    await open(tester);
    await tap(tester, find.byTooltip('安装 Codex'));
    expect(find.textContaining('将在「远程主机 开发机」上'), findsOneWidget);
    expect(find.textContaining('@openai/codex'), findsOneWidget);
    expect(find.textContaining('https://registry.npmjs.org'), findsOneWidget);
    expect(
      find.textContaining(
        '~/.local/share/douya-cli/CODEX/current/node_modules/.bin',
      ),
      findsOneWidget,
    );
    expect(find.textContaining('登录。请勿在对话中发送凭证'), findsOneWidget);
    expect(find.byType(TextField), findsNothing);
    await tap(tester, find.text('取消'));
    expect(calls, isEmpty);
    await tap(tester, find.byTooltip('安装 Codex'));
    await tap(tester, find.text('确认安装'));
    expect(calls.single.$1, 'installAgent');
    expect(calls.single.$2, {'id': 'one', 'program': 'CODEX'});
    expect(find.byType(AlertDialog), findsNothing);
    expect(find.byTooltip('检测 Codex'), findsOneWidget);
  });

  testWidgets('本机确认的软件包与发给宿主的枚举一致', (tester) async {
    await open(tester, {'id': 'one', 'online': true, 'host': '本机'});
    for (final (title, program, package) in [
      ('Claude Code', 'CLAUDE', '@anthropic-ai/claude-code'),
      ('Gemini CLI', 'GEMINI', '@google/gemini-cli'),
      ('OpenCode', 'OPENCODE', 'opencode-ai'),
      ('Qwen Code', 'QWEN', '@qwen-code/qwen-code'),
      ('Pi', 'PI', 'https://github.com/earendil-works/pi/releases'),
      ('Goose', 'GOOSE', 'https://github.com/aaif-goose/goose/releases'),
      (
        'Antigravity',
        'ANTIGRAVITY',
        'https://storage.googleapis.com/antigravity-public/antigravity-cli/',
      ),
    ]) {
      await tap(tester, find.byTooltip('安装 $title'));
      expect(find.textContaining('将在「这台手机」上'), findsOneWidget);
      expect(find.textContaining(package), findsOneWidget);
      expect(find.textContaining('/$program/current/'), findsOneWidget);
      await tap(tester, find.text('确认安装'));
      expect(calls.last.$1, 'installAgent');
      expect(calls.last.$2, {'id': 'one', 'program': program});
    }
    expect(calls, hasLength(7));
  });

  testWidgets('本机无有效作用域时只检测自定义 PATH 命令，不导入脚本', (tester) async {
    await open(tester, {'id': '', 'agentReady': true, 'host': '本机'});
    await tap(tester, find.byTooltip('检测 自定义 CLI'));
    expect(calls.single.$1, 'checkAgent');
    expect(calls.single.$2, {'id': '', 'program': 'CUSTOM'});
    expect(find.byTooltip('安装 自定义 CLI'), findsNothing);
    chat.apply({
      'agentSetup': [
        {'program': 'CUSTOM', 'state': 'MISSING', 'elapsed': 1},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('douya-agent'), findsOneWidget);
    await tap(tester, find.byTooltip('检测 Antigravity'));
    expect(calls.last.$2['program'], 'ANTIGRAVITY');
    await tap(tester, find.text('Gemini CLI'));
    expect(calls.where((call) => call.$1 == 'agent'), isEmpty);
  });

  for (final (program, title) in [
    ('CLAUDE', 'Claude Code'),
    ('GEMINI', 'Gemini CLI'),
  ]) {
    testWidgets('$title SSH 未授权只显示远端配置说明并可重新检测', (tester) async {
      await open(tester, {
        'id': 'one',
        'host': '开发机',
        'sshOnly': true,
        'agentScope': 'ssh-A',
        'agentSetup': [
          {'program': program, 'state': 'AVAILABLE'},
        ],
      });
      final before = inspections;
      await tap(tester, find.text(title));
      expect(find.text('$title · SSH 渠道'), findsOneWidget);
      expect(find.textContaining('~/.douya-ssh/'), findsOneWidget);
      expect(find.text('登录终端'), findsNothing);
      await tap(tester, find.text('重新检测'));
      expect(inspections, before + 1);
      expect(calls, isEmpty);
    });
    for (final member in [true, false]) {
      testWidgets('$title SSH 专用渠道只发送目标主机和修订号，协作成员 $member', (tester) async {
        parallel = member;
        const revision = '0123456789ABCDEF0123456789ABCDEF';
        await open(tester, {
          'id': 'one',
          'host': '开发机',
          'sshOnly': true,
          'agentScope': 'ssh-A',
          'agentSetup': [
            {'program': program, 'state': 'AVAILABLE', 'sshRevision': revision},
          ],
        });
        await tap(tester, find.text(title));
        expect(calls.single.$1, member ? 'parallelAdd' : 'agent');
        expect(calls.single.$2, {
          'id': 'one',
          'program': program,
          'sshScope': 'ssh-A',
          'sshRevision': revision,
        });
      });

      testWidgets('$title 未授权模型时只进入渠道配置，协作成员 $member', (tester) async {
        parallel = member;
        launchOptions = {'profiles': []};
        await open(tester, {
          'id': '',
          'agentReady': true,
          'host': '本机',
          'agentScope': 'phone',
          'agentSetup': [
            {'program': program, 'state': 'INSTALLED'},
          ],
        });
        await tap(tester, find.text(title));
        expect(calls.map((item) => item.$1), ['hubProfiles']);
        expect(calls.any((item) => item.$2.containsKey('useDefault')), isFalse);
      });
    }
  }

  testWidgets('脚本自设地址只展示给自定义 CLI，不影响 Codex 个人登录', (tester) async {
    launchOptions = {
      'profiles': [
        {
          'id': 'private',
          'revision': 'endpoint-1',
          'localCustom': true,
          'provider': 'openai',
          'visible': ['CUSTOM'],
          'agents': ['CUSTOM'],
          'name': '脚本配置',
          'model': 'local-only',
          'models': ['local-only'],
        },
      ],
      'compatible': {
        'openai': ['CODEX', 'CUSTOM'],
      },
      'customCli': {
        'installed': true,
        'enabled': true,
        'name': 'fixture.py',
        'revision': 'script-2',
      },
    };
    await open(tester, {
      'id': 'one',
      'agentReady': true,
      'agentScope': 'phone',
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
        {'program': 'CUSTOM', 'state': 'AVAILABLE'},
      ],
    });
    expect(find.text('用 ChatGPT 登录'), findsOneWidget);
    expect(find.text('脚本配置 · local-only'), findsOneWidget);
    await tap(tester, find.text('自定义 CLI'));
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2, {
      'id': 'one',
      'program': 'CUSTOM',
      'scope': 'phone',
      'profileId': 'private',
      'customRevision': 'script-2',
      'revision': 'endpoint-1',
      'model': 'local-only',
    });
  });

  testWidgets('进度来自宿主，安装过程不可发起第二项操作', (tester) async {
    await open(tester);
    await tap(tester, find.byTooltip('检测 Codex'));
    for (final (state, label, seconds) in [
      ('START', '准备中', 0),
      ('DOWNLOAD', '正在下载', 17),
      ('VERIFY', '正在校验', 28),
    ]) {
      chat.apply({
        'agentSetup': [
          {'program': 'CODEX', 'state': state, 'elapsed': seconds},
        ],
      });
      await tester.pump();
      expect(find.textContaining('$label · $seconds 秒'), findsOneWidget);
      expect(
        tester
            .widget<LinearProgressIndicator>(
              find.byType(LinearProgressIndicator),
            )
            .value,
        isNull,
      );
      await tester.tap(find.byTooltip('检测 Claude Code'));
      await tester.pump();
      expect(calls, hasLength(1));
    }
    chat.apply({
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED', 'elapsed': 32},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('已安装'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsNothing);
    await tap(tester, find.text('Codex'));
    expect(calls.last.$1, 'agent');
  });

  testWidgets('主机或会话变化后旧确认失效', (tester) async {
    for (final changes in [
      [
        {'host': '新主机'},
      ],
      [
        {'id': 'two'},
      ],
      [
        {'host': '本机', 'sshOnly': false},
        {'host': '开发机', 'sshOnly': true},
      ],
    ]) {
      await open(tester);
      await tap(tester, find.byTooltip('安装 Claude Code'));
      for (final change in changes) {
        chat.apply(change);
      }
      await tester.pumpAndSettle();
      final button = find.text('确认安装');
      if (button.evaluate().isNotEmpty) await tap(tester, button);
      expect(calls, isEmpty);
      await tester.pumpWidget(const SizedBox.shrink());
    }
  });

  testWidgets('本机未准备时只能准备环境或选择主机', (tester) async {
    await open(tester, {'id': '', 'host': '本机'});
    expect(find.byTooltip('安装 Codex'), findsNothing);
    await tap(tester, find.text('准备本机环境'));
    expect(calls.single.$1, 'start');
    await tap(tester, find.text('打开'));
    await tap(tester, find.text('连接电脑'));
    expect(calls.last.$1, 'hosts');
  });

  testWidgets('手机安装 Codex 后可发起登录，显示真实进度并可取消、重试和新建', (tester) async {
    await open(tester, {
      'id': 'one',
      'installed': true,
      'remote': false,
      'agentScope': 'phone',
    });
    expect(find.text('这台手机'), findsOneWidget);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    chat.apply({
      'codexLogin': 'idle',
      'codexInUse': true,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('关闭已打开的 Codex'), findsOneWidget);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    chat.apply({'codexInUse': false});
    await tester.pumpAndSettle();
    await tap(tester, find.text('用 ChatGPT 登录'));
    expect(calls.single.$1, 'loginCodex');
    expect(calls.single.$2, {'id': 'one'});
    chat.apply({'codexLogin': 'pending'});
    await tester.pumpAndSettle();
    expect(find.text('正在获取设备码'), findsOneWidget);
    expect(find.text('打开登录页'), findsNothing);
    final copied = <String>[];
    final messenger = tester.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData')
        copied.add(call.arguments['text']);
      return null;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
    );
    chat.apply({'codexDeviceCode': 'DEMO-1234'});
    await tester.pumpAndSettle();
    expect(find.text('等待授权'), findsOneWidget);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    expect(find.text('DEMO-1234'), findsOneWidget);
    expect(copied, isEmpty);
    await tap(tester, find.byTooltip('复制设备码'));
    expect(copied, ['DEMO-1234']);
    await tap(tester, find.text('打开登录页'));
    expect(calls.last.$1, 'openCodexDevice');
    expect(calls.last.$2, {'id': 'one'});
    await tap(tester, find.text('取消登录'));
    expect(calls.last.$1, 'cancelCodexLogin');
    chat.apply({'codexLogin': 'failed'});
    await tester.pumpAndSettle();
    expect(find.text('DEMO-1234'), findsNothing);
    await tap(tester, find.text('重试登录'));
    expect(calls.last.$1, 'loginCodex');
    chat.apply({'codexLogin': 'success'});
    await tester.pumpAndSettle();
    expect(find.text('已登录'), findsOneWidget);
    await tap(tester, find.text('Codex'));
    expect(calls.last.$1, 'agent');
    expect(calls.last.$2, {
      'id': 'one',
      'program': 'CODEX',
      'scope': 'phone',
      'useDefault': true,
    });
  });

  testWidgets('检测到自行安装的 Codex 仍可启动，登录入口只适用于内置版', (tester) async {
    await open(tester, {
      'id': 'one',
      'agentScope': 'phone',
      'installed': true,
      'remote': false,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'AVAILABLE'},
      ],
    });
    expect(find.textContaining('安装内置版后可用 ChatGPT 登录'), findsOneWidget);
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    await tap(tester, find.text('Codex'));
    expect(calls.single.$1, 'agent');
    expect(calls.single.$2, {
      'id': 'one',
      'program': 'CODEX',
      'scope': 'phone',
      'useDefault': true,
    });
  });

  testWidgets('本机作用域未就绪时不能按空渠道启动', (tester) async {
    await open(tester, {
      'id': 'one',
      'agentReady': true,
      'agentSetup': [
        {'program': 'CLAUDE', 'state': 'INSTALLED'},
      ],
    });
    await tap(tester, find.text('Claude Code'));
    expect(calls, isEmpty);
    expect(find.text('Claude Code'), findsOneWidget);
  });

  for (final member in [true, false]) {
    testWidgets('启动已绑定助手固定显示中的模型和渠道版本，协作成员 $member', (tester) async {
      parallel = member;
      await openChannels(tester, [
        {
          ...unavailable(),
          'available': true,
          'models': ['flash', 'pro'],
          'model': 'flash',
          'choices': {'CODEX': 'pro'},
        },
      ]);
      await tap(tester, find.text('Codex'));
      expect(calls.single.$1, member ? 'parallelAdd' : 'agent');
      expect(calls.single.$2, {
        'id': '',
        'program': 'CODEX',
        'scope': 'phone',
        'profileId': 'ds-local',
        'revision': 'before',
        'model': 'pro',
      });
    });
  }

  for (final ssh in [true, false]) {
    testWidgets('远程主机不显示手机上的 Codex 登录入口，SSH 模式 $ssh', (tester) async {
      await open(tester, {
        'id': 'one',
        'host': '开发机',
        'online': true,
        'remote': true,
        'sshOnly': ssh,
        'codexLogin': 'pending',
        'codexDeviceCode': 'DEMO-1234',
        'agentSetup': [
          {'program': 'CODEX', 'state': 'INSTALLED'},
        ],
      });
      expect(find.text('远程主机 开发机'), findsOneWidget);
      expect(find.textContaining('使用电脑上的账号'), findsOneWidget);
      expect(find.text('用 ChatGPT 登录'), findsNothing);
      expect(find.text('取消登录'), findsNothing);
      expect(find.text('DEMO-1234'), findsNothing);
      expect(calls, isEmpty);
    });
  }

  testWidgets('窄屏上检测失败后允许重试', (tester) async {
    tester.view.physicalSize = const Size(320, 640);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);
    await open(tester, {'id': 'one', 'installed': true, 'host': '本机'});
    for (final state in [
      'NO_NODE',
      'NO_NPM',
      'UNSUPPORTED',
      'FAILED',
      'TIMEOUT',
      'BUSY',
      'OLD_NODE',
      'AVAILABLE',
    ]) {
      chat.apply({
        'agentSetup': [
          {'program': 'CLAUDE', 'state': state, 'elapsed': 14},
        ],
      });
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
    }
    await tap(tester, find.byTooltip('检测 Claude Code'));
    expect(calls.single.$1, 'checkAgent');
    expect(calls.single.$2['program'], 'CLAUDE');
  });
}
