import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

const installed = {
  'program': 'CODEX',
  'state': 'INSTALLED',
  'version': '1.2.3',
};
final inventory = <Wire>[
  installed,
  for (final name in [
    'CLAUDE',
    'GEMINI',
    'OPENCODE',
    'QWEN',
    'GOOSE',
    'PI',
    'ANTIGRAVITY',
    'CUSTOM',
  ])
    {'program': name, 'state': 'MISSING'},
];
final phone = <String, dynamic>{
  'id': '',
  'agent': 'DSH',
  'host': '手机',
  'agentScope': 'phone',
  'agentReady': true,
  'baseReady': true,
  'installed': false,
  'online': false,
  'cli': false,
  'remote': false,
  'sshOnly': false,
  'relayOnly': false,
  'localExtensions': true,
  'agentSetup': inventory,
};
const account = <String, dynamic>{
  'id': 'fixture-deepseek',
  'name': '个人账号',
  'revision': 'version-1',
  'editRevision': 'edit-1',
  'provider': 'deepseek-login',
  'shared': true,
  'account': true,
  'visible': ['CODEX'],
  'agents': ['CODEX'],
  'enabled': true,
  'available': true,
  'signedIn': true,
  'model': 'pro',
  'models': ['pro', 'flash'],
  'modelNames': {'flash': 'DeepSeek Flash'},
  'choices': {'CODEX': 'flash'},
  'modelAccess': {
    'CODEX': ['flash'],
  },
};

Wire catalog([List<dynamic> rows = const [account]]) => {
  'profiles': rows,
  'customCli': {'enabled': true, 'installed': false},
  'compatible': {
    'deepseek-login': ['CODEX'],
    'openai': ['CODEX'],
  },
};

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  late Future<dynamic> Function() options;
  late List<String> opened;
  PlatformException? launchFailure;
  setUp(() {
    calls = [];
    launchFailure = null;
    opened = [];
    options = () async => catalog();
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubLaunchOptions') return options();
        if (method == 'hubProfiles') return {...catalog(), 'defaults': {}};
        if (method == 'agent' && launchFailure != null) throw launchFailure!;
        return null;
      },
    )..apply(phone);
  });
  tearDown(() => chat.dispose());

  Future<void> mount(WidgetTester tester) async {
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: ListenableBuilder(
          listenable: chat,
          builder: (context, _) => Scaffold(
            body: Conversation(chat: chat, open: opened.add),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  testWidgets('冷启动只检测一次本机程序，清单完整后显示快捷入口，不代发消息', (tester) async {
    chat.apply({
      ...phone,
      'agentSetup': [],
      'engine': 'test',
      'phoneInventory': true,
    });
    await mount(tester);
    expect(calls.single.$1, 'agentInventory');
    expect(calls.single.$2, {'id': '', 'scope': 'phone', 'engine': 'test'});
    for (final loading in [true, false, false]) {
      chat.apply({'checkingAgents': loading});
      await tester.pumpAndSettle();
    }
    expect(calls, hasLength(1));
    expect(find.text('选择 Agent'), findsWidgets);
    chat.apply({'agentSetup': inventory});
    await tester.pumpAndSettle();
    expect(find.text('个人账号 · DeepSeek Flash'), findsOneWidget);
    expect(calls.map((c) => c.$1), ['agentInventory', 'hubLaunchOptions']);
  });

  testWidgets('切到电脑、手动停止、已有草稿或未授权时不自动读清单', (tester) async {
    for (final changes in <Wire>[
      {'remote': true},
      {'runtimeStopped': true},
      {'needsGuide': true},
      {'checkingAgents': true},
      {'engineFallback': true},
      {'phoneInventory': false},
      {'agentScope': ''},
      {'engine': ''},
      {
        'agentSetup': [installed],
      },
      {
        'sessions': [
          {'id': 'task', 'running': true},
        ],
      },
    ]) {
      chat.apply({
        ...phone,
        'agentSetup': [],
        'checkingAgents': false,
        'engine': 'test',
        'engineFallback': false,
        'runtimeStopped': false,
        'phoneInventory': true,
        'needsGuide': false,
        'sessions': [],
        ...changes,
      });
      await mount(tester);
      expect(calls, isEmpty, reason: changes.keys.join(','));
    }
    chat.input.text = '草稿';
    chat.apply({'sessions': []});
    await mount(tester);
    expect(calls, isEmpty);
  });

  testWidgets('关闭本机助手后显示默认账号和模型，仅点按后按所见渠道新建', (tester) async {
    chat.apply({
      'id': 'previous',
      'program': 'CODEX',
      'cli': true,
      'live': true,
    });
    await mount(tester);
    expect(calls, isEmpty);
    chat.apply({
      ...phone,
      'live': false,
      'sessions': [
        {
          'id': 'previous',
          'external': true,
          'program': 'CODEX',
          'model': 'not-selected',
          'archived': true,
        },
      ],
    });
    await tester.pumpAndSettle();
    expect(find.text('Codex'), findsOneWidget);
    expect(find.text('个人账号 · DeepSeek Flash'), findsOneWidget);
    expect(find.textContaining('not-selected'), findsNothing);
    expect(calls.map((c) => c.$1), ['hubLaunchOptions']);
    chat.apply({'readingSeq': 4});
    await tester.pumpAndSettle();
    expect(calls, hasLength(1));
    await tester.tap(find.text('开始对话'));
    await tester.pumpAndSettle();
    expect(calls.map((c) => c.$1), [
      'hubLaunchOptions',
      'hubLaunchOptions',
      'agent',
    ]);
    expect(calls.last.$2, {
      'id': '',
      'program': 'CODEX',
      'scope': 'phone',
      'profileId': 'fixture-deepseek',
      'revision': 'version-1',
      'model': 'flash',
    });
  });

  testWidgets('已配密钥按明确默认模型显示，保留其他助手和电脑入口', (tester) async {
    options = () async => catalog([
      {
        ...account,
        'provider': 'openai',
        'account': false,
        'name': '工作密钥',
        'hasKey': true,
        'choices': {},
        'model': 'flash',
      },
    ]);
    await mount(tester);
    expect(find.text('工作密钥 · DeepSeek Flash'), findsOneWidget);
    await tester.tap(find.text('选择 Agent'));
    await tester.tap(find.text('连接电脑'));
    expect(opened, ['agents', 'hosts']);
    expect(calls.map((c) => c.$1), ['hubLaunchOptions']);
  });

  testWidgets('无本机有效安装清单、会话非空或主机忙时不读取选项', (tester) async {
    await tester.pumpWidget(DouyaApp(chat: chat..apply({'agentSetup': []})));
    for (final change in <Wire>[
      {'agentSetup': []},
      {
        'agentSetup': [installed],
      },
      {
        'agentSetup': [
          {...installed, 'state': 'AVAILABLE'},
          ...inventory.skip(1),
        ],
      },
      {
        'agentSetup': [
          installed,
          {...installed, 'program': 'CLAUDE'},
          ...inventory.skip(2),
        ],
      },
      {
        'agentSetup': [
          installed,
          {'state': 'FAILED', 'program': 'CLAUDE'},
          ...inventory.skip(2),
        ],
      },
      {
        'agentSetup': [installed, installed, ...inventory.skip(2)],
      },
      {'localExtensions': false},
      {
        'agentSetup': [
          {...installed, 'version': 42},
          ...inventory.skip(1),
        ],
      },
      {'agentRuntimeIssue': 'UNKNOWN'},
      {'modelIssue': '请重新选择模型'},
      {'serviceFailed': true},
      {'agentScope': ' '},
      {'codexInUse': true},
      {
        'agentSetup': [
          {...installed, 'state': 'FAILED'},
        ],
      },
      {
        'agentSetup': [
          installed,
          {...installed, 'program': 'CLAUDE'},
        ],
      },
      {
        'agentSetup': [
          {...installed, 'program': 'CUSTOM'},
        ],
      },
      {'agentScope': ''},
      {'runtimeStopped': true},
      {'engineFallback': true},
      {'engineUnavailable': true},
      {'agentRuntimeIssue': 'PROJECT'},
      {'agentBusy': true},
      {'checkingAgents': true},
      {'checkingUpdates': true},
      {'agentMaintenanceBlocked': 'CODEX'},
      {'codexLogin': 'pending'},
      {
        'sessions': [
          {'id': 'open', 'external': true, 'live': true},
        ],
      },
      {'id': 'another'},
      {'error': '出了点问题'},
      {'busy': true},
      {'remote': true},
      {'relayOnly': true},
      {'sshOnly': true},
      {'installed': true},
      {'online': true},
    ]) {
      chat.apply({...phone, ...change});
      await tester.pump();
      expect(calls, isEmpty, reason: '$change');
      expect(find.text('个人账号 · DeepSeek Flash'), findsNothing);
      chat.apply({
        for (final key in change.keys) key: phone[key],
        'agentSetup': [],
      });
      await tester.pump();
    }
  });

  testWidgets('无默认、多个默认、授权不明或读取失败均保留原选择器', (tester) async {
    var revision = 0;
    for (final response in [
      null,
      {},
      catalog([]),
      catalog([null]),
      {
        ...catalog(),
        'customCli': {'error': '未确认'},
      },
      {
        ...catalog(),
        'compatible': {
          'deepseek-login': ['CLAUDE'],
        },
      },
      catalog([
        account,
        {
          ...account,
          'agents': ['CLAUDE'],
        },
      ]),
      catalog([
        {
          ...account,
          'agents': ['CODEX', 'CODEX'],
        },
      ]),
      {
        ...catalog(),
        'customCli': {'enabled': true, 'installed': true},
      },
      catalog([
        account,
        {...account, 'id': 'other'},
      ]),
      for (final delta in <Wire>[
        {'agents': []},
        {'revision': ''},
        {'visible': []},
        {'enabled': false},
        {'signedIn': false},
        {'shared': false},
        {'available': false},
        {'provider': 'deepseek-account'},
        {
          'modelAccess': {
            'CODEX': ['pro'],
          },
        },
        {
          'needsChoice': ['CODEX'],
          'choices': {},
          'modelAccess': {},
        },
        {
          'choices': {'CODEX': 'gone'},
        },
        {
          'modelAccess': {'CODEX': false},
        },
      ])
        catalog([
          {...account, ...delta},
        ]),
      PlatformException(code: 'unavailable'),
    ]) {
      options = () async {
        if (response is PlatformException) throw response;
        return response;
      };
      chat.apply({'channelRevision': ++revision});
      if (revision == 1) await mount(tester);
      await tester.pumpAndSettle();
      expect(find.text('选择 Agent'), findsOneWidget);
      expect(find.text('开始对话'), findsNothing, reason: '$response');
    }
    expect(calls.map((c) => c.$1), everyElement('hubLaunchOptions'));
  });

  testWidgets('计费渠道、模型或编辑版本变化时不代选，重复点击只复核一次', (tester) async {
    await mount(tester);
    var revision = 0;
    for (final change in <Wire>[
      {'id': 'new'},
      {'revision': 'new'},
      {'editRevision': 'new'},
      {
        'modelAccess': {},
        'choices': {'CODEX': 'pro'},
      },
      {'enabled': false},
    ]) {
      calls.clear();
      final gate = Completer<Wire>();
      options = () => gate.future;
      await tester.tap(find.text('开始对话'));
      await tester.tap(find.text('开始对话'));
      await tester.pump();
      gate.complete(
        catalog([
          {...account, ...change},
        ]),
      );
      await tester.pumpAndSettle();
      expect(calls.map((c) => c.$1), ['hubLaunchOptions']);
      expect(find.text('选择 Agent'), findsOneWidget);
      expect(find.text('开始对话'), findsNothing);
      options = () async => catalog();
      chat.apply({'channelRevision': ++revision});
      await tester.pumpAndSettle();
    }
  });

  testWidgets('窄屏大字仍能登录和选模，回到首页时重新读取明确绑定', (tester) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 650);
    addTearDown(tester.view.reset);
    tester.platformDispatcher.textScaleFactorTestValue = 1.6;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    expect(find.text('Codex'), findsOneWidget);
    expect(find.text('开始对话').hitTestable(), findsOneWidget);
    expect(find.text('登录 / API Key').hitTestable(), findsOneWidget);
    expect(find.text('切换模型').hitTestable(), findsOneWidget);
    await tester.tap(find.text('切换模型'));
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.$1 == 'hubProfiles'), hasLength(1));
    options = () async => catalog([
      {...account, 'name': '更新后的账号'},
    ]);
    chat.navigator.currentState!.pop();
    await tester.pumpAndSettle();
    expect(find.text('更新后的账号 · DeepSeek Flash'), findsOneWidget);
    expect(calls.where((c) => c.$1 == 'agent'), isEmpty);
    expect(tester.takeException(), isNull);
  });

  testWidgets('复核期间短暂切到其他运行环境，旧请求作废', (tester) async {
    await mount(tester);
    final gate = Completer<Wire>();
    options = () => gate.future;
    await tester.tap(find.text('开始对话'));
    chat.apply({'engine': 'another'});
    chat.apply({'engine': ''});
    gate.complete(catalog());
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.$1 == 'agent'), isEmpty);
    expect(find.text('选择 Agent'), findsOneWidget);
    expect(find.text('开始对话'), findsNothing);
  });

  testWidgets('复核期间进入其他页面时不在后台启动', (tester) async {
    await mount(tester);
    final gate = Completer<Wire>();
    options = () => gate.future;
    await tester.tap(find.text('开始对话'));
    unawaited(
      chat.navigator.currentState!.push<void>(
        MaterialPageRoute(builder: (_) => const Scaffold()),
      ),
    );
    gate.complete(catalog());
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.$1 == 'agent'), isEmpty);
    chat.navigator.currentState!.pop();
    await tester.pumpAndSettle();
    expect(find.text('开始对话'), findsOneWidget);
  });

  testWidgets('复核超时或宿主拒绝后保留选择入口，不重试和切换计费渠道', (tester) async {
    await mount(tester);
    final gate = Completer<Wire>();
    options = () => gate.future;
    await tester.tap(find.text('开始对话'));
    await tester.pump(const Duration(seconds: 6));
    gate.complete(catalog());
    await tester.pumpAndSettle();
    expect(find.text('开始对话'), findsNothing);
    expect(calls.where((c) => c.$1 == 'agent'), isEmpty);
    options = () async => catalog();
    chat.apply({'channelRevision': 1});
    await tester.pumpAndSettle();
    launchFailure = PlatformException(code: 'channel_unavailable');
    await tester.tap(find.text('开始对话'));
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.$1 == 'agent'), hasLength(1));
    expect(find.text('选择 Agent'), findsOneWidget);
    expect(find.text('开始对话'), findsNothing);
  });

  testWidgets('旧手机的查询与点击回执不能越过会话变更', (tester) async {
    final old = Completer<Wire>();
    options = () => old.future;
    await mount(tester);
    chat.apply({'agentScope': 'another'});
    options = () async => catalog([
      {...account, 'name': '当前账号'},
    ]);
    await tester.pumpAndSettle();
    old.complete(catalog());
    await tester.pumpAndSettle();
    expect(find.text('当前账号 · DeepSeek Flash'), findsOneWidget);
    final gate = Completer<Wire>();
    options = () => gate.future;
    await tester.tap(find.text('开始对话'));
    chat.apply({'id': 'session'});
    gate.complete(
      catalog([
        {...account, 'name': '当前账号'},
      ]),
    );
    await tester.pumpAndSettle();
    expect(calls.where((c) => c.$1 == 'agent'), isEmpty);
  });
}
