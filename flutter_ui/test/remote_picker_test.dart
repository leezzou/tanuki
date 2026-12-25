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
  Future<void> mount(WidgetTester t, Wire initial) async {
    calls = [];
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(340, 690);
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (name, values) async {
        calls.add(name);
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

  testWidgets('远程连接只展示手机渠道的有效操作，手机密钥无需切换或启动环境', (t) async {
    await mount(t, ssh);
    await tap(t, '手机 API Key');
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
    await tap(t, '手机 API Key');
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

  testWidgets('远程 CLI 模型页可进入同一电脑终端，不读取手机渠道', (t) async {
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
    await mount(t, {
      ...ssh,
      'id': 'one',
      'agent': 'Codex',
      'program': 'CODEX',
      'cli': true,
      'live': true,
    });
    await tap(t, '切换模型');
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
    await tap(t, '切换模型');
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
