// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<String> calls;
  late Wire saved;
  const ssh = <String, dynamic>{
    'id': '',
    'remote': true,
    'sshOnly': true,
    'host': '开发电脑',
    'agentScope': 'computer-one',
    'agent': 'DSH',
    'online': false,
  };
  final tunnelDsh = <String, dynamic>{
    ...ssh,
    'sshOnly': false,
    'relayOnly': false,
    'online': true,
    'agentReady': true,
    'cli': false,
  };
  final tunnelCli = <String, dynamic>{
    ...tunnelDsh,
    'id': 'external-one',
    'agent': 'Codex',
    'program': 'CODEX',
    'cli': true,
    'live': true,
  };
  Future<void> mount(
    WidgetTester t,
    Wire initial, {
    bool rejectFirst = false,
  }) async {
    calls = [];
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(340, 690);
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (name, values) async {
        calls.add(name);
        if (name == 'agent') {
          saved = values;
          if (rejectFirst && calls.length == 1)
            throw PlatformException(code: 'agent', message: '电脑暂时繁忙');
        }
        if (name == 'hubSave') {
          saved = values;
          return 'ok';
        }
        if (name == 'hubCatalog') {
          return {
            'models': [
              {
                'model': 'remote/choice',
                'provider': 'remote',
                'label': '电脑渠道',
                'name': '远程模型',
              },
            ],
          };
        }
        if (name == 'hubProfiles')
          return {
            'profiles': [
              {
                'name': '手机渠道 A',
                'id': 'mobile',
                'provider': 'openai',
                'hasKey': true,
                'model': 'local/model',
                'agents': <String>[],
              },
              {
                'name': '手机账号 B',
                'id': 'deepseek',
                'provider': 'deepseek-account',
                'model': 'private/model',
                'account': true,
                'signedIn': true,
              },
            ],
            'defaults': {'openai': 'https://example.invalid/v1'},
            'accessClients': ['CODEX', 'DSH'],
            'compatible': {
              'openai': ['CODEX'],
            },
          };
        return null;
      },
    );
    chat.apply(initial);
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
  }

  Future<void> tap(WidgetTester t, String text) async {
    final target = find.text(text).last;
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  VoidCallback previousTap(WidgetTester t, String text) => t
      .widget<ListTile>(
        find.ancestor(of: find.text(text), matching: find.byType(ListTile)),
      )
      .onTap!;

  List<MethodCall> listenToTerminals() {
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    const methods = MethodChannel('tanuki/tools');
    const events = MethodChannel('tanuki/tools/events');
    final requests = <MethodCall>[];
    messenger.setMockMethodCallHandler(events, (call) async => null);
    messenger.setMockMethodCallHandler(methods, (call) async {
      requests.add(call);
      return call.method == 'terminals' ? [] : null;
    });
    addTearDown(() {
      messenger.setMockMethodCallHandler(events, null);
      messenger.setMockMethodCallHandler(methods, null);
    });
    return requests;
  }

  void checkRemote() {
    expect(find.text('准备本机环境'), findsNothing);
    expect(find.text('启动 DSH'), findsNothing);
    expect(
      calls.where(
        {
          'start',
          'hubInstallDsh',
          'hubPrepare',
          'hubSave',
          'hubSelectCli',
          'hubBindAgent',
          'hubSelectModel',
          'hubDelete',
          'hubApplyDsh',
        }.contains,
      ),
      isEmpty,
    );
  }

  for (final installed in [false, true]) {
    testWidgets('SSH 空会话直接选电脑助手，不启动本机环境或 DSH（已安装 $installed）', (t) async {
      await mount(t, {...ssh, 'installed': installed});
      expect(find.textContaining('DSH ·'), findsNothing);
      expect(find.textContaining('SSH ·'), findsOneWidget);
      expect(find.text('电脑终端'), findsOneWidget);
      expect(find.text('选择 Agent'), findsOneWidget);
      await tap(t, '电脑助手');
      expect(find.text('Codex'), findsOneWidget);
      expect(find.textContaining('助手使用电脑上的账号'), findsOneWidget);
      expect(calls, isNot(contains('hubProfiles')));
      expect(calls, isNot(contains('hubCatalog')));
      checkRemote();
    });
  }

  testWidgets('空 SSH 电脑页优先显示电脑名、计费主体与实测可用的助手', (t) async {
    await mount(t, {
      ...ssh,
      'agentSetup': [
        {'program': 'CODEX', 'state': 'AVAILABLE'},
        {'program': 'CLAUDE', 'state': 'INSTALLED'},
        {'program': 'PI', 'state': 'MISSING'},
        {'program': 'UNKNOWN', 'state': 'AVAILABLE'},
      ],
    });
    await tap(t, '当前电脑');
    expect(find.text('开发电脑'), findsOneWidget);
    expect(find.text('使用电脑上的账号和额度'), findsOneWidget);
    expect(find.text('已检测到 Codex、Claude Code'), findsOneWidget);
    expect(find.text('打开电脑终端'), findsOneWidget);
    expect(find.text('切换模型'), findsNothing);
    expect(find.text('填写 API Key'), findsNothing);
    expect(calls, isEmpty);
    await tap(t, '选择电脑助手');
    expect(find.text('手机 API Key'), findsNothing);
    expect(find.text('电脑终端'), findsOneWidget);
    expect(calls, ['agentInventory']);
    checkRemote();
  });

  testWidgets('更多功能中的账号与模型直达同一电脑，断开和切换后旧控制不可再用', (t) async {
    await mount(t, {
      ...ssh,
      'id': 'one',
      'agent': 'Codex',
      'program': 'CODEX',
      'cli': true,
      'live': true,
    });
    await t.tap(find.byTooltip('更多功能'));
    await t.pumpAndSettle();
    await tap(t, '账号与模型');
    expect(find.text('Codex · 使用电脑上的账号和额度'), findsOneWidget);
    final old = t
        .widget<ListTile>(
          find.ancestor(
            of: find.text('选择电脑助手'),
            matching: find.byType(ListTile),
          ),
        )
        .onTap!;
    chat.apply({'agentScope': 'computer-two'});
    old();
    await t.pumpAndSettle();
    expect(find.text('连接已更改，请重新打开'), findsOneWidget);
    expect(find.text('手机账号与渠道'), findsNothing);
    expect(calls, isEmpty);
    chat.apply({'remote': false, 'sshOnly': false, 'agentScope': 'local'});
    await t.pumpAndSettle();
    expect(find.text('登录 / API Key'), findsNothing);
    expect(calls, isEmpty);
    checkRemote();
  });

  testWidgets('电脑 DSH 只在已连接时允许选择主机模型，无 SSH 终端', (t) async {
    await mount(t, {...ssh, 'sshOnly': false, 'online': true});
    await tap(t, '当前电脑');
    expect(find.text('打开电脑终端'), findsNothing);
    await tap(t, '切换模型');
    expect(find.text('远程模型'), findsOneWidget);
    expect(calls, ['hubCatalog']);
    checkRemote();
  });

  testWidgets('SSH 缺失连接代次时不显示终端或发起助手检测', (t) async {
    await mount(t, {...ssh, 'agentScope': ''});
    await tap(t, '当前电脑');
    expect(find.text('打开电脑终端'), findsNothing);
    expect(find.text('选择电脑助手'), findsNothing);
    expect(calls, isEmpty);
    await tap(t, '管理连接');
    expect(calls, ['hosts']);
  });

  testWidgets('远程连接只展示手机渠道的有效操作，手机密钥无需切换或启动环境', (t) async {
    await mount(t, ssh);
    await tap(t, '当前电脑');
    expect(find.text('填写 API Key'), findsNothing);
    expect(find.text('手机渠道 A'), findsNothing);
    expect(calls, isEmpty);
    await tap(t, '手机账号与渠道');
    expect(find.text('手机渠道 A'), findsOneWidget);
    expect(find.text('手机账号 B'), findsOneWidget);
    expect(find.byTooltip('渠道关联图'), findsNothing);
    expect(find.byTooltip('渠道操作'), findsNothing);
    expect(find.text('按 Agent'), findsNothing);
    final row = t.widget<ListTile>(
      find.ancestor(of: find.text('手机账号 B'), matching: find.byType(ListTile)),
    );
    expect(row.onTap, isNull);
    await tap(t, '手机渠道 A');
    expect(find.text('编辑渠道'), findsOneWidget);
    expect(find.text('用于本机 DSH'), findsNothing);
    await t.pageBack();
    await t.pumpAndSettle();
    await tap(t, '填写 API Key');
    expect(find.text('自定义 API 地址'), findsOneWidget);
    expect(find.text('用于本机 DSH'), findsNothing);
    expect(calls, ['hubProfiles']);
    checkRemote();
  });

  testWidgets('连接电脑时保存的手机渠道不上传给电脑，不默认分配给任何助手', (t) async {
    await mount(t, {
      ...ssh,
      'installed': true,
      'online': true,
      'sshOnly': false,
    });
    await tap(t, '当前电脑');
    expect(find.text('填写 API Key'), findsNothing);
    expect(find.text('手机渠道 A'), findsNothing);
    expect(calls, isEmpty);
    await tap(t, '手机账号与渠道');
    await tap(t, '填写 API Key');
    Finder input(String label) => find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.labelText == label,
    );
    expect(find.text('允许使用的手机助手'), findsOneWidget);
    await t.enterText(input('API Key'), 'test-only');
    await t.enterText(input('模型 ID'), 'local/choice');
    await tap(t, '保存');
    expect(calls, ['hubProfiles', 'hubSave', 'hubProfiles']);
    expect(saved['useDsh'], isFalse);
    expect(saved['profile']['model'], 'local/choice');
    expect(saved['profile']['visible'], isEmpty);
    expect(saved['profile']['agents'], isEmpty);
  });

  testWidgets('在线电脑 DSH 保留主机选模，不请求手机渠道', (t) async {
    await mount(t, {...ssh, 'online': true, 'sshOnly': false});
    await tap(t, '切换模型');
    expect(find.text('主机模型'), findsOneWidget);
    expect(find.text('远程模型'), findsOneWidget);
    expect(find.byTooltip('刷新模型'), findsOneWidget);
    expect(calls, ['hubCatalog']);
    checkRemote();
  });

  testWidgets('SSH 空会话重试重新检测电脑助手，不触发本机 refresh', (t) async {
    await mount(t, {...ssh, 'error': '合成错误'});
    await tap(t, '重试');
    expect(find.text('Codex'), findsOneWidget);
    expect(calls, ['agentInventory']);
    checkRemote();
  });

  testWidgets('电脑 DSH 尚未就绪时仍可检测电脑 CLI，但不展示启动手机服务', (t) async {
    await mount(t, {
      ...ssh,
      'sshOnly': false,
      'agentReady': true,
      'installed': true,
    });
    await tap(t, '选择 Agent');
    expect(find.text('Codex'), findsOneWidget);
    expect(find.text('DSH'), findsNothing);
    expect(find.text('启动本机服务'), findsNothing);
    expect(calls, ['agentInventory']);
    checkRemote();
  });

  testWidgets('电脑 DSH 未就绪时新建与重连都回到主机管理', (t) async {
    await mount(t, {...ssh, 'sshOnly': false});
    await t.tap(find.byTooltip('新对话'));
    await t.pumpAndSettle();
    expect(calls, ['hosts']);
    await t.tap(find.byTooltip('更多功能'));
    await t.pumpAndSettle();
    await tap(t, '重新连接');
    expect(calls, ['hosts', 'hosts']);
    checkRemote();
  });

  for (final viaSettings in [true, false]) {
    testWidgets('电脑终端始终在同一 SSH 上打开（设置入口 $viaSettings）', (t) async {
      final requests = listenToTerminals();
      await mount(t, ssh);
      if (viaSettings) {
        await t.tap(find.byTooltip('更多功能'));
        await t.pumpAndSettle();
        await tap(t, '设置');
        await tap(t, '账号与模型');
        expect(find.text('使用电脑上的账号和额度'), findsOneWidget);
        await tap(t, '打开电脑终端');
      } else {
        await tap(t, '电脑助手');
        await tap(t, '电脑终端');
      }
      expect(find.text('电脑终端'), findsOneWidget);
      expect(requests.single.method, 'terminals');
      expect(requests.single.arguments['session'], 'ssh');
      expect(requests.single.arguments['sshScope'], 'computer-one');
      expect(calls, viaSettings ? isEmpty : ['agentInventory']);
      chat.apply({'agentScope': 'computer-two'});
      await t.pumpAndSettle();
      expect(find.text('连接已更改，请重新打开终端'), findsOneWidget);
      expect(requests.where((r) => r.method == 'terminals'), hasLength(1));
      checkRemote();
    });
  }

  testWidgets('切换同名主机后，旧菜单不能打开新电脑的设置', (t) async {
    await mount(t, ssh);
    await t.tap(find.byTooltip('更多功能'));
    await t.pumpAndSettle();
    chat.apply({'agentScope': 'computer-two'});
    await t.pumpAndSettle();
    await tap(t, '账号与模型');
    expect(find.text('选择电脑助手'), findsNothing);
    expect(find.text('手机账号与渠道'), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('断连撤回手机渠道编辑页，保留空会话也不能沿用旧的保存动作', (t) async {
    await mount(t, ssh);
    await tap(t, '当前电脑');
    await tap(t, '手机账号与渠道');
    await tap(t, '填写 API Key');
    Finder input(String label) => find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.labelText == label,
    );
    await t.enterText(input('API Key'), 'synthetic-only');
    await t.enterText(input('模型 ID'), 'mock/test');
    chat.apply({'sshOnly': false, 'remote': false, 'agentScope': 'phone'});
    await t.pumpAndSettle();
    expect(find.text('连接已更改，请重新打开'), findsOneWidget);
    expect(input('API Key'), findsNothing);
    expect(find.text('保存'), findsNothing);
    expect(calls, ['hubProfiles']);
    checkRemote();
  });

  testWidgets('远程 CLI 模型页可进入同一电脑终端，不读取手机渠道', (t) async {
    final requests = listenToTerminals();
    await mount(t, {
      ...ssh,
      'id': 'one',
      'agent': 'Codex',
      'program': 'CODEX',
      'cli': true,
      'live': true,
    });
    await tap(t, '电脑助手');
    expect(find.text('选择电脑助手'), findsOneWidget);
    expect(find.byTooltip('刷新模型'), findsNothing);
    await tap(t, '打开电脑终端');
    expect(find.text('电脑终端'), findsOneWidget);
    expect(requests.single.method, 'terminals');
    expect(requests.single.arguments['session'], 'ssh');
    expect(calls, isNot(contains('hubProfiles')));
    expect(calls, isNot(contains('hubCatalog')));
    checkRemote();
  });

  for (final source in ['当前电脑', '电脑助手', '更多功能']) {
    testWidgets('电脑 DSH 连接里的 CLI 从$source 切换后只打开确认的 DSH 会话终端', (t) async {
      final requests = listenToTerminals();
      await mount(t, tunnelCli);
      if (source == '更多功能') {
        await t.tap(find.byTooltip(source));
        await t.pumpAndSettle();
        await tap(t, '终端');
      } else {
        await tap(t, source);
        expect(find.text('打开电脑终端'), findsNothing);
        await tap(t, '电脑 DSH 终端');
      }
      expect(calls, isEmpty);
      expect(requests, isEmpty);
      expect(find.text('保留 Codex 对话'), findsOneWidget);
      await tap(t, '切换到 DSH');
      expect(calls, ['agent']);
      expect(saved['program'], 'DSH');
      expect(saved['id'], 'external-one');
      chat.apply({...tunnelDsh, 'id': 'dsh-one', 'title': '电脑项目'});
      await t.pumpAndSettle();
      expect(requests, isEmpty);
      expect(find.textContaining('电脑项目'), findsWidgets);
      await tap(t, '打开交互式终端');
      expect(requests.single.method, 'terminals');
      expect(requests.single.arguments['session'], 'dsh-one');
      expect(requests.single.arguments['sshScope'], isNull);
      expect(requests.single.arguments['local'], isNull);
      expect(calls, ['agent']);
      chat.apply({'agentScope': 'computer-two'});
      await t.pumpAndSettle();
      expect(requests.map((e) => e.method), ['terminals', 'dispose']);
      expect(find.textContaining('连接已更改'), findsOneWidget);
      checkRemote();
    });
  }

  testWidgets('电脑终端引导只在主动新建后显示新会话，取消不自动打开', (t) async {
    final requests = listenToTerminals();
    await mount(t, tunnelCli);
    await tap(t, '当前电脑');
    await tap(t, '电脑 DSH 终端');
    await tap(t, '切换到 DSH');
    chat.apply(tunnelDsh);
    await t.pumpAndSettle();
    expect(calls, ['agent']);
    await tap(t, '新建 DSH 对话');
    expect(calls, ['agent', 'create']);
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    chat.apply({...tunnelDsh, 'id': 'late-session'});
    await t.pumpAndSettle();
    expect(find.text('打开交互式终端'), findsNothing);
    expect(requests, isEmpty);
    checkRemote();
  });

  testWidgets('取消或同名电脑重连时，过期的 DSH 终端按钮不切换助手或投递请求', (t) async {
    final requests = listenToTerminals();
    await mount(t, tunnelCli);
    await tap(t, '当前电脑');
    await tap(t, '电脑 DSH 终端');
    await t.binding.handlePopRoute();
    await t.pumpAndSettle();
    expect(calls, isEmpty);
    await tap(t, '电脑 DSH 终端');
    final previous = previousTap(t, '切换到 DSH');
    chat.apply({'agentScope': 'computer-two'});
    previous();
    await t.pumpAndSettle();
    expect(find.text('主机已切换，请重新打开'), findsOneWidget);
    expect(calls, isEmpty);
    expect(requests, isEmpty);
  });

  testWidgets('电脑切换失败可重试，确认后等待会话期间拒绝重复切换', (t) async {
    final requests = listenToTerminals();
    await mount(t, tunnelCli, rejectFirst: true);
    await tap(t, '电脑助手');
    await tap(t, '电脑 DSH 终端');
    await tap(t, '切换到 DSH');
    expect(calls, ['agent']);
    final previous = previousTap(t, '切换到 DSH');
    await tap(t, '切换到 DSH');
    previous();
    await t.pumpAndSettle();
    expect(calls, ['agent', 'agent']);
    chat.apply({...tunnelDsh, 'id': 'dsh-one'});
    await t.pumpAndSettle();
    expect(find.text('打开交互式终端'), findsOneWidget);
    expect(requests, isEmpty);
    checkRemote();
  });

  for (final change in ['尚未确认', '中途取消', '重连', '断线', '中继']) {
    testWidgets('电脑终端引导在${change}时不保留，也不自动连接', (t) async {
      final requests = listenToTerminals();
      await mount(t, tunnelCli);
      await tap(t, '当前电脑');
      await tap(t, '电脑 DSH 终端');
      if (change != '尚未确认') await tap(t, '切换到 DSH');
      if (change == '中途取消') {
        await t.binding.handlePopRoute();
        await t.pumpAndSettle();
      }
      chat.apply({
        ...tunnelDsh,
        'id': 'dsh-one',
        if (change == '重连') 'agentScope': 'computer-two',
        if (change == '断线') 'online': false,
        if (change == '中继') 'relayOnly': true,
      });
      await t.pumpAndSettle();
      expect(find.text('打开交互式终端'), findsNothing);
      expect(find.text('切换到 DSH'), findsNothing);
      expect(find.text('新建 DSH 对话'), findsNothing);
      expect(chat.navigator.currentState!.canPop(), isFalse);
      expect(calls, [if (change != '尚未确认') 'agent']);
      expect(requests, isEmpty);
      checkRemote();
    });
  }

  testWidgets('确认后的旧终端按钮在新会话或电脑变化后失效', (t) async {
    final requests = listenToTerminals();
    await mount(t, tunnelCli);
    await tap(t, '当前电脑');
    await tap(t, '电脑 DSH 终端');
    await tap(t, '切换到 DSH');
    chat.apply({...tunnelDsh, 'id': 'dsh-one'});
    await t.pumpAndSettle();
    final previous = previousTap(t, '打开交互式终端');
    chat.apply({...tunnelDsh, 'id': 'dsh-two'});
    previous();
    await t.pumpAndSettle();
    expect(calls, ['agent']);
    expect(requests, isEmpty);
    expect(chat.navigator.currentState!.canPop(), isFalse);
    checkRemote();
  });

  for (final relay in [false, true]) {
    testWidgets('电脑 DSH 离线只提供管理连接，不误启动本机（中继 $relay）', (t) async {
      await mount(t, {...ssh, 'sshOnly': false, 'relayOnly': relay});
      checkRemote();
      expect(find.text('电脑上的 DSH 尚未连接'), findsOneWidget);
      await tap(t, '切换模型');
      expect(find.text('打开电脑终端'), findsNothing);
      expect(find.byTooltip('刷新模型'), findsNothing);
      await tap(t, relay ? '返回我的电脑' : '管理连接');
      expect(calls, ['hosts']);
      checkRemote();
      await tap(t, relay ? '返回我的电脑' : '管理连接');
      expect(calls, ['hosts', 'hosts']);
    });
  }

  testWidgets('正在切换远程连接时，错误页只提供管理连接', (t) async {
    await mount(t, {
      ...ssh,
      'sshOnly': false,
      'busy': true,
      'error': '暂未连接',
      'installed': true,
    });
    expect(find.text('重试'), findsNothing);
    expect(find.text('查看准备进度'), findsNothing);
    expect(find.text('管理连接'), findsOneWidget);
    await tap(t, '管理连接');
    expect(calls, ['hosts']);
    checkRemote();
  });

  testWidgets('同名 SSH 主机重连期间，旧模型面板不能切换新的电脑终端', (t) async {
    await mount(t, {
      ...ssh,
      'id': 'one',
      'agent': 'Codex',
      'program': 'CODEX',
      'cli': true,
      'live': true,
    });
    await tap(t, '电脑助手');
    expect(find.text('打开电脑终端'), findsOneWidget);
    final stale = t
        .widget<ListTile>(
          find.ancestor(
            of: find.text('打开电脑终端'),
            matching: find.byType(ListTile),
          ),
        )
        .onTap!;
    chat.apply({'agentScope': 'computer-two'});
    stale();
    await t.pumpAndSettle();
    expect(find.text('打开电脑终端'), findsNothing);
    expect(find.textContaining('会话已变化'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('已安装 DSH 但尚未启动时不假设手机选了 DSH', (t) async {
    await mount(t, {
      'id': '',
      'online': false,
      'installed': true,
      'agent': 'DSH',
      'host': '本机',
    });
    expect(find.textContaining('DSH ·'), findsNothing);
    await tap(t, '切换模型');
    expect(find.text('分配模型'), findsOneWidget);
    expect(calls, isNot(contains('start')));
    expect(calls, isNot(contains('hubCatalog')));
  });

  testWidgets('未准备本机环境也可添加手机密钥，空会话不默认启动 DSH', (t) async {
    await mount(t, {
      'id': '',
      'online': false,
      'installed': false,
      'agent': 'DSH',
      'host': '本机',
    });
    await tap(t, '登录 / API Key');
    await tap(t, '填写 API Key');
    expect(find.text('自定义 API 地址'), findsOneWidget);
    expect(find.text('用于本机 DSH'), findsNothing);
    expect(calls, ['hubProfiles']);
  });
}
