// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final calls = <String>[];
  final runtime = <String>[];
  const installed = [
    {
      'program': 'CODEX',
      'state': 'INSTALLED',
      'version': '1.0.0',
      'targetVersion': '1.1.0',
      'source': 'ONLINE',
    },
    {'program': 'CLAUDE', 'state': 'MISSING'},
  ];
  Future<void> tap(WidgetTester tester, Finder item) async {
    await tester.ensureVisible(item);
    await tester.pumpAndSettle();
    await tester.tap(item);
    await tester.pumpAndSettle();
  }

  Future<void> open(
    WidgetTester tester,
    Wire extra, {
    String? login,
    String? update,
  }) async {
    calls.clear();
    runtime.clear();
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 740);
    addTearDown(tester.view.reset);
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'hubRuntime') {
          final op = args['action'] as String;
          runtime.add(op);
          if (op == 'start') chat.apply({'runtimeStopped': false});
          if (op == 'automatic') chat.apply({'engineFallback': false});
          final unavailable = chat.has('engineUnavailable');
          return {
            'active': unavailable ? null : 'DIRECT',
            'ready': true,
            'stopped': chat.has('runtimeStopped'),
            'requested': chat.has('engineFallback') ? 'DROIDSPACES' : null,
            'title': unavailable ? '无可用方式' : 'Direct',
            'engines': [
              {'id': 'DIRECT', 'label': 'Direct', 'available': true},
            ],
            'canAskRoot': true,
            'rootEnabled': false,
            'root': '授权失效',
          };
        }
        if (method == 'hubLaunchOptions' || method == 'hubProfiles') {
          return {'profiles': [], 'defaults': {}, 'compatible': {}};
        }
        return null;
      },
    );
    chat.apply({
      'id': 'a',
      'host': '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'agentSetup': installed,
      'runtimeControls': true,
      ...extra,
    });
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () => chooseAgent(
                context,
                chat,
                loginProgram: login,
                updateProgram: update,
              ),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tap(tester, find.text('打开'));
  }

  for (final (flag, title) in [
    ('runtimeStopped', '本机环境已停止'),
    ('engineFallback', '已选运行方式不可用'),
    ('engineUnavailable', '重新检测运行方式'),
  ]) {
    testWidgets('本机 $flag 不误报安装失败，进入运行环境返回后只做一次清单检测', (tester) async {
      await open(tester, {flag: true});
      expect(calls, isEmpty);
      expect(find.text(title), findsOneWidget);
      expect(find.text('上次检测到 Codex 已安装'), findsOneWidget);
      expect(find.text('账号与渠道'), findsOneWidget);
      expect(find.text('连接电脑'), findsOneWidget);
      expect(find.byTooltip('安装 Claude Code'), findsNothing);
      expect(find.text('检查更新'), findsNothing);
      expect(find.byTooltip('重新检测全部 Agent'), findsNothing);
      await tap(tester, find.text('前往运行环境'));
      expect(runtime, ['read']);
      expect(find.text('运行环境'), findsOneWidget);
      await tester.pageBack();
      await tester.pumpAndSettle();
      expect(calls, ['hubRuntime']);
      await tap(tester, find.text('前往运行环境'));
      if (flag == 'runtimeStopped') {
        await tap(tester, find.text('启动环境'));
        expect(runtime.last, 'start');
      } else {
        chat.apply({flag: false});
        await tester.pumpAndSettle();
      }
      expect(calls, everyElement('hubRuntime'));
      await tester.pageBack();
      await tester.pumpAndSettle();
      expect(find.text(title), findsNothing);
      expect(find.byTooltip('安装 Codex'), findsNothing);
      expect(find.byTooltip('安装 Claude Code'), findsOneWidget);
      chat.apply({'running': true});
      await tester.pumpAndSettle();
      expect(calls.where((c) => c != 'hubRuntime'), [
        'agentInventory',
        'hubLaunchOptions',
      ]);
    });
  }

  testWidgets('更新入口恢复后只读取本机清单，不重发更新或聊天', (tester) async {
    await open(tester, {'engineFallback': true}, update: 'CODEX');
    expect(calls, isEmpty);
    expect(find.text('已选运行方式不可用'), findsOneWidget);
    await tap(tester, find.text('前往运行环境'));
    chat.apply({'engineFallback': false});
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(calls, ['hubRuntime', 'agentInventory']);
  });

  testWidgets('系统回执先到时保留现有会话，允许用户关掉并重新检测', (tester) async {
    await open(tester, {
      'cli': true,
      'program': 'CODEX',
      'live': true,
      'sessions': [
        {
          'id': 'a',
          'cwd': 'Codex',
          'program': 'CODEX',
          'external': true,
          'connection': 'a:2',
          'live': true,
          'title': '之前的对话',
        },
      ],
    });
    chat.apply({'agentRuntimeIssue': 'SELECTION'});
    await tester.pumpAndSettle();
    expect(find.text('已选运行方式不可用'), findsOneWidget);
    expect(find.byTooltip('关闭 Codex'), findsOneWidget);
    expect(find.text('重试'), findsNothing);
    await tap(tester, find.byTooltip('关闭 Codex'));
    await tap(tester, find.text('确认关闭'));
    expect(calls.last, 'archiveAgent');
    chat.apply({'agentRuntimeIssue': '', 'runtimeStopped': true});
    await tester.pumpAndSettle();
    expect(find.text('本机环境已停止'), findsOneWidget);
    chat.apply({'runtimeStopped': false});
    await tester.pumpAndSettle();
    expect(calls.where((c) => c == 'agentInventory'), hasLength(2));
    expect(calls, isNot(contains('agent')));
  });

  testWidgets('账号入口不要求运行环境，已有登录仍可取消', (tester) async {
    await open(tester, {'runtimeStopped': true});
    await tap(tester, find.text('账号与渠道'));
    expect(calls, ['hubProfiles']);
    expect(find.text('填写 API Key'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await open(tester, {
      'runtimeStopped': true,
      'codexLogin': 'pending',
    }, login: 'CODEX');
    await tap(tester, find.text('取消登录'));
    expect(calls, ['cancelCodexLogin']);
  });

  testWidgets('本机未恢复时登录不会转为安装，切换主机使旧回程无效', (tester) async {
    await open(tester, {'runtimeStopped': true}, login: 'CLAUDE');
    expect(calls, isEmpty);
    expect(find.byTooltip('安装 Claude Code'), findsNothing);
    await tap(tester, find.text('前往运行环境'));
    chat.apply({
      'runtimeStopped': false,
      'agentScope': 'computer',
      'sshOnly': true,
    });
    await tester.pumpAndSettle();
    if (find.text('运行环境').evaluate().isNotEmpty) await tester.pageBack();
    await tester.pumpAndSettle();
    expect(calls, ['hubRuntime']);
    expect(find.textContaining('已切换'), findsOneWidget);
  });

  testWidgets('SSH 电脑忽略手机停用、手选失败和旧回执', (tester) async {
    await open(tester, {
      'host': '开发机',
      'agentMaintenanceBlocked': 'CODEX',
      'sshOnly': true,
      'runtimeStopped': true,
      'engineFallback': true,
      'engineUnavailable': true,
      'agentRuntimeIssue': 'SELECTION',
    });
    expect(calls, ['agentInventory']);
    expect(find.textContaining('请先关闭本机终端'), findsNothing);
    expect(find.text('前往运行环境'), findsNothing);
    expect(find.byTooltip('安装 Claude Code'), findsOneWidget);
    await tap(tester, find.text('检查更新'));
    expect(calls, ['agentInventory', 'agentUpdates']);
  });

  testWidgets('确认安装过程中停机，不能在恢复后采用旧确认', (tester) async {
    await open(tester, {});
    await tap(tester, find.byTooltip('安装 Claude Code'));
    chat.apply({'runtimeStopped': true});
    await tester.pumpAndSettle();
    chat.apply({'runtimeStopped': false});
    await tester.pumpAndSettle();
    await tap(tester, find.text('确认安装'));
    expect(calls, isNot(contains('installAgent')));
    expect(calls, isNot(contains('agent')));
  });

  testWidgets('准入回执比全局状态先到，不能在许可恢复后安装原先确认的程序', (tester) async {
    await open(tester, {});
    await tap(tester, find.byTooltip('安装 Claude Code'));
    chat.apply({'agentRuntimeIssue': 'SELECTION'});
    await tester.pumpAndSettle();
    chat.apply({'agentRuntimeIssue': ''});
    await tester.pumpAndSettle();
    await tap(tester, find.text('确认安装'));
    expect(calls, ['agentInventory', 'hubLaunchOptions']);
  });

  testWidgets('Codex 登录页恢复后必须再次点击才启动，不代发、不安装', (tester) async {
    await open(tester, {'engineUnavailable': true}, login: 'CODEX');
    await tap(tester, find.text('前往运行环境'));
    chat.apply({'engineUnavailable': false});
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(calls, ['hubRuntime', 'agentInventory']);
    expect(find.byTooltip('安装 Codex'), findsNothing);
    await tap(tester, find.text('用 ChatGPT 登录'));
    expect(calls, ['hubRuntime', 'agentInventory', 'loginCodex']);
  });

  testWidgets('本机安装因占用未开始，清单和独立账号仍可用', (tester) async {
    await open(tester, {});
    await tap(tester, find.byTooltip('安装 Claude Code'));
    await tap(tester, find.text('确认安装'));
    chat.apply({'agentMaintenanceBlocked': 'CLAUDE'});
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsOneWidget);
    expect(find.byTooltip('安装 Claude Code'), findsOneWidget);
    expect(find.textContaining('安装目录和权限'), findsNothing);
    expect(find.text('前往运行环境'), findsNothing);
    expect(find.text('账号与渠道'), findsOneWidget);
    chat.apply({'agentMaintenanceBlocked': ''});
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsNothing);
    await tap(tester, find.text('账号与渠道'));
    expect(find.text('填写 API Key'), findsOneWidget);
    expect(calls, [
      'agentInventory',
      'hubLaunchOptions',
      'installAgent',
      'hubProfiles',
    ]);
  });

  testWidgets('本机更新遇到占用可手动重试，不关闭会话也不自动重发', (tester) async {
    await open(tester, {}, update: 'CODEX');
    await tap(tester, find.byTooltip('更新 Codex'));
    await tap(tester, find.text('确认更新'));
    chat.apply({'agentMaintenanceBlocked': 'CODEX'});
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsOneWidget);
    expect(find.textContaining('1.0.0 → 1.1.0'), findsOneWidget);
    expect(find.byTooltip('更新 Codex'), findsOneWidget);
    expect(calls, ['agentUpdates', 'updateAgent']);
    await tap(tester, find.byTooltip('更新 Codex'));
    expect(find.text('确认更新'), findsOneWidget);
    await tap(tester, find.text('取消'));
    expect(calls, ['agentUpdates', 'updateAgent']);
  });

  testWidgets('设备码因维护冲突未获取，不误报授权失败或展示旧码', (tester) async {
    await open(tester, {'agentMaintenanceBlocked': 'CODEX'}, login: 'CODEX');
    expect(find.textContaining('更新未开始'), findsNothing);
    await tap(tester, find.text('用 ChatGPT 登录'));
    chat.apply({
      'codexLogin': 'maintenanceBusy',
      'codexDeviceCode': 'DEMO-1234',
    });
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsOneWidget);
    expect(find.text('登录未完成'), findsNothing);
    expect(find.text('DEMO-1234'), findsNothing);
    expect(calls, ['loginCodex']);
    await tap(tester, find.text('重试登录'));
    expect(calls, ['loginCodex', 'loginCodex']);
    chat.apply({'codexLogin': 'failed'});
    await tester.pumpAndSettle();
    expect(find.textContaining('请先关闭本机终端'), findsNothing);
    expect(find.text('登录未完成'), findsOneWidget);
  });

  testWidgets('已托管的电脑会话不消费本机运行状态', (tester) async {
    await open(tester, {
      'host': '开发机',
      'remote': true,
      'online': true,
      'runtimeStopped': true,
      'engineFallback': true,
      'engineUnavailable': true,
      'agentRuntimeIssue': 'SELECTION',
    });
    expect(calls, ['agentInventory']);
    expect(find.text('前往运行环境'), findsNothing);
    await tap(tester, find.text('Codex'));
    expect(calls, ['agentInventory', 'agent']);
  });

  testWidgets('只有切换后端的回执时允许进环境页并重查，重复帧不产生重复请求', (tester) async {
    await open(tester, {});
    chat.apply({'agentRuntimeIssue': 'SELECTION'});
    await tester.pumpAndSettle();
    expect(find.text('已选运行方式不可用'), findsOneWidget);
    await tap(tester, find.text('前往运行环境'));
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(calls.where((value) => value == 'agentInventory'), hasLength(2));
    chat.apply({'agentRuntimeIssue': '', 'running': true});
    await tester.pumpAndSettle();
    expect(calls.where((value) => value == 'agentInventory'), hasLength(2));
    expect(find.text('已选运行方式不可用'), findsNothing);
  });

  testWidgets('只剩旧准入回执时可以直接重读清单，无需在线检查', (tester) async {
    await open(tester, {});
    chat.apply({'agentRuntimeIssue': 'SELECTION'});
    await tester.pumpAndSettle();
    await tap(tester, find.byTooltip('重新检测全部 Agent'));
    expect(calls, [
      'agentInventory',
      'hubLaunchOptions',
      'agentInventory',
      'hubLaunchOptions',
    ]);
    chat.apply({'agentRuntimeIssue': ''});
    await tester.pumpAndSettle();
    expect(find.text('前往运行环境'), findsNothing);
    expect(find.byTooltip('安装 Codex'), findsNothing);
  });
}
