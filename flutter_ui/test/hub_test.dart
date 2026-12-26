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
  late Wire launchOptions;
  setUp(() {
    calls = [];
    launchOptions = {'profiles': []};
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubLaunchOptions') return launchOptions;
        if (method == 'hubProfiles')
          return {
            'profiles': [],
            'defaults': {'openai': 'https://api.openai.com/v1'},
            'compatible': {
              'openai': ['CODEX', 'QWEN', 'CUSTOM'],
            },
          };
        if (method == 'hubModels') return ['local/test'];
        return null;
      },
    );
    chat.apply({
      'id': 'demo',
      'agent': 'DSH',
      'online': true,
      'needsGuide': false,
    });
  });
  Future<void> open(
    WidgetTester tester,
    Future<void> Function(BuildContext, ChatModel) page,
  ) async {
    tester.view.physicalSize = const Size(340, 660);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => page(context, chat),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
  }

  Future<void> tap(WidgetTester tester, String label) async {
    final control = find.text(label).last;
    await tester.ensureVisible(control);
    await tester.pumpAndSettle();
    await tester.tap(control);
    await tester.pumpAndSettle();
  }

  testWidgets('本机启停保留引擎与工作台路径，换主机时返回对话', (tester) async {
    await open(tester, showDouyaWorkspace);
    await tap(tester, '运行环境');
    chat.apply({'id': '', 'online': false, 'host': '本机'}, replace: true);
    await tester.pumpAndSettle();
    expect(find.text('运行环境'), findsOneWidget);
    chat.apply({
      'id': 'reconnected',
      'host': '本机',
      'online': true,
    }, replace: true);
    await tester.pumpAndSettle();
    expect(find.text('运行环境'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(find.text('工作台'), findsOneWidget);
    chat.apply({
      'id': 'remote',
      'online': true,
      'remote': true,
      'host': '远程',
    }, replace: true);
    await tester.pumpAndSettle();
    expect(find.text('打开'), findsOneWidget);
  });

  testWidgets('返回页面时用完整快照清掉未提供的审批和授权状态', (tester) async {
    chat.apply({
      'approval': '待审批',
      'codexDeviceCode': 'TEST',
      'readingSeq': 7,
      'draft': '已保存草稿',
    });
    chat.apply({'id': 'demo', 'draft': '已保存草稿'}, replace: true);
    expect(chat.text('approval'), isEmpty);
    expect(chat.text('codexDeviceCode'), isEmpty);
    expect(chat.optionalNumber('readingSeq'), isNull);
    expect(chat.input.text, '已保存草稿');
  });

  testWidgets('设备检测会区分临时回退、用户选择和推荐运行方式', (tester) async {
    chat.apply({
      'id': '',
      'online': false,
      'installed': false,
      'needsGuide': true,
      'guideStep': 'DEVICE',
      'deviceAbi': 'arm64-v8a',
      'arm64': true,
      'engine': 'TAWCROOT',
      'engineFallback': true,
      'engines': [
        {'name': 'TAWCROOT', 'label': 'tawcroot'},
      ],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    expect(find.textContaining('暂用 tawcroot'), findsOneWidget);
    expect(find.textContaining('已选 tawcroot'), findsNothing);
    chat.apply({'engineFallback': false, 'engineManual': true});
    await tester.pumpAndSettle();
    expect(find.textContaining('已选 tawcroot'), findsOneWidget);
    chat.apply({'engineManual': false, 'engineRecommended': true});
    await tester.pumpAndSettle();
    expect(find.textContaining('初步推荐 tawcroot'), findsOneWidget);
    chat.apply({'engineUnavailable': true, 'baseReady': true});
    await tester.pumpAndSettle();
    expect(find.text('重新检测运行方式'), findsOneWidget);
    expect(find.textContaining('本机已就绪'), findsNothing);
    expect(calls, isEmpty);
  });

  testWidgets('只完成基础环境时可跳过 Agent 和登录，不会隐式安装或启动 DSH', (tester) async {
    chat.apply({
      'id': '',
      'agentScope': 'phone',
      'agentReady': true,
      'baseReady': true,
      'installed': false,
      'needsGuide': true,
      'guideStep': 'ENVIRONMENT',
      'online': false,
      'prepare': 'CHOOSE_AGENT',
      'dsh': '未安装',
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    expect(find.text('选择你的助手'), findsOneWidget);
    expect(find.text('启动 DSH'), findsNothing);
    await tap(tester, '暂不安装');
    expect(find.text('账号与模型'), findsOneWidget);
    await tap(tester, '下一步');
    expect(find.text('准备就绪'), findsOneWidget);
    await tap(tester, '进入工作台');
    expect(calls.map((e) => e.$1), ['hubDone']);
    expect(find.text('工作台'), findsOneWidget);
    expect(find.text('文件管理器'), findsOneWidget);
    expect(find.text('浏览器'), findsOneWidget);
    expect(find.text('交互式终端'), findsOneWidget);
  });

  testWidgets('宿主先结束引导再回执时只打开一次工作台，返回后仍能进入新对话', (tester) async {
    final done = Completer<void>();
    late ChatModel local;
    local = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubDone') {
          local.apply({'needsGuide': false});
          await done.future;
        }
        return null;
      },
    );
    local.apply({
      'id': '',
      'agentScope': 'phone',
      'needsGuide': true,
      'guideStep': 'ENVIRONMENT',
      'online': false,
      'baseReady': true,
      'agentReady': true,
      'prepare': 'CHOOSE_AGENT',
    });
    await tester.pumpWidget(DouyaApp(chat: local));
    await tap(tester, '暂不安装');
    await tap(tester, '下一步');
    await tester.tap(find.text('进入工作台'));
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 400));
    expect(find.text('工作台'), findsNothing);
    done.complete();
    await tester.pumpAndSettle();
    expect(find.text('工作台'), findsOneWidget);
    expect(calls.where((e) => e.$1 == 'hubDone'), hasLength(1));
    local.navigator.currentState!.pop();
    await tester.pumpAndSettle();
    expect(find.text('工作台'), findsNothing);
    expect(find.text('选择 Agent'), findsWidgets);
    await tester.pumpWidget(const SizedBox());
    local.dispose();
  });

  testWidgets('退出引导未成功时保留进入工作台按钮供重试', (tester) async {
    final local = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubDone')
          throw PlatformException(code: 'offline', message: '暂时未能进入工作台');
        return null;
      },
    );
    local.apply({
      'id': '',
      'agentScope': 'phone',
      'needsGuide': true,
      'guideStep': 'ENVIRONMENT',
      'online': false,
      'baseReady': true,
      'agentReady': true,
      'prepare': 'CHOOSE_AGENT',
    });
    await tester.pumpWidget(DouyaApp(chat: local));
    await tap(tester, '暂不安装');
    await tap(tester, '下一步');
    await tap(tester, '进入工作台');
    expect(find.text('工作台'), findsNothing);
    expect(find.text('进入工作台'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
    local.dispose();
  });

  Future<void> prepareCodex(WidgetTester tester) async {
    chat.apply({
      'id': '',
      'agentScope': 'phone',
      'agentReady': true,
      'baseReady': true,
      'installed': false,
      'needsGuide': true,
      'guideStep': 'ENVIRONMENT',
      'online': false,
      'prepare': 'CHOOSE_AGENT',
      'dsh': '未安装',
      'agentSetup': [
        {'program': 'CODEX', 'state': 'INSTALLED'},
      ],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tap(tester, '安装或选择 Agent');
    expect(find.text('用 ChatGPT 登录'), findsNothing);
    await tap(tester, '选用');
    await tap(tester, '下一步');
    expect(calls.where((e) => e.$1 == 'agentInventory'), hasLength(1));
    expect(calls.where((e) => e.$1 == 'agent'), isEmpty);
    calls.clear();
  }

  testWidgets('引导选用 Codex 后同一请求进入新会话，不带旧会话编号二次退出', (tester) async {
    await prepareCodex(tester);
    await tap(tester, '开始对话');
    expect(calls.map((e) => e.$1), ['hubLaunchOptions', 'agent']);
    expect(calls.last.$2, {
      'id': '',
      'program': 'CODEX',
      'finishGuide': true,
      'scope': 'phone',
      'useDefault': true,
    });
  });

  testWidgets('引导遇到已暂停的默认渠道或不完整结果时不启动也不恢复个人计费', (tester) async {
    await prepareCodex(tester);
    for (final result in <Wire>[
      {
        'profiles': [
          {
            'id': 'fixture',
            'enabled': false,
            'agents': ['CODEX'],
          },
        ],
      },
      {},
    ]) {
      launchOptions = result;
      calls.clear();
      await tap(tester, '开始对话');
      expect(calls.map((e) => e.$1), ['hubLaunchOptions']);
      expect(find.text('开始对话'), findsOneWidget);
    }
  });

  testWidgets('引导最后一步选择模型后固定本机、账号、原版本和模型', (tester) async {
    await prepareCodex(tester);
    launchOptions = {
      'profiles': [
        {
          'id': 'fixture',
          'name': '测试渠道',
          'revision': 'fixture-v',
          'provider': 'openai',
          'visible': ['CODEX'],
          'agents': [],
          'model': 'flash',
          'models': ['flash', 'pro'],
          'shared': true,
        },
      ],
      'compatible': {
        'openai': ['CODEX'],
      },
    };
    await tap(tester, '开始对话');
    expect(calls.map((e) => e.$1), ['hubLaunchOptions']);
    await tap(tester, 'pro');
    expect(calls.last.$2, {
      'id': '',
      'program': 'CODEX',
      'scope': 'phone',
      'profileId': 'fixture',
      'model': 'pro',
      'revision': 'fixture-v',
      'finishGuide': true,
    });
  });

  testWidgets('Ubuntu 恢复后仍需修复的 DSH 只打开组件维护', (tester) async {
    chat.apply({
      'id': '',
      'online': false,
      'installed': false,
      'agentReady': true,
      'dsh': '0.3.0-rc.4',
      'dshNeedsRepair': true,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tap(tester, '选择 Agent');
    expect(find.text('Codex'), findsOneWidget);
    expect(find.text('修复 DSH'), findsOneWidget);
    await tap(tester, '修复 DSH');
    expect(calls.map((e) => e.$1), ['agentInventory', 'maintenance']);
    expect(tester.takeException(), isNull);
  });

  testWidgets('无 DSH 的工作台新建入口只打开 Agent 选择器', (tester) async {
    chat.apply({
      'id': '',
      'online': false,
      'installed': false,
      'agentReady': true,
      'dsh': '未安装',
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    expect(find.text('准备本机环境'), findsNothing);
    await tap(tester, '选择 Agent');
    expect(find.text('DeepSeek Harness'), findsOneWidget);
    expect(find.text('Codex'), findsOneWidget);
    expect(calls.map((e) => e.$1), ['agentInventory']);
    await tap(tester, 'DeepSeek Harness');
    expect(calls.last.$1, 'hubInstallDsh');
  });

  testWidgets('引导先选择位置，本机准备独立于远程', (tester) async {
    chat.apply({'needsGuide': true, 'online': false});
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tap(tester, '使用本机');
    expect(calls.single.$1, 'hubNext');
    chat.apply({'guideStep': 'ENVIRONMENT', 'prepare': 'INITIALIZE'});
    await tester.pumpAndSettle();
    await tap(tester, '下载并安装');
    expect(calls.last.$1, 'hubPrepare');
    chat.apply({'online': true});
    await tester.pumpAndSettle();
    await tap(tester, '开始对话');
    expect(calls.last.$1, 'hubDone');
  });
  testWidgets('本机准备好后点击开始对话直接进入首个 DSH 会话，不代发消息', (tester) async {
    late final ChatModel first;
    first = ChatModel(
      dispatch: (action, args) async {
        calls.add((action, args));
        if (action == 'create') {
          first.apply({
            'id': 'first-session',
            'online': true,
            'needsGuide': true,
            'guideStep': 'ENVIRONMENT',
            'agent': 'DSH',
            'draftReady': true,
          });
        }
        if (action == 'hubDone') first.apply({'needsGuide': false});
      },
    );
    first.apply({
      'id': '',
      'online': true,
      'needsGuide': true,
      'guideStep': 'ENVIRONMENT',
    });
    await tester.pumpWidget(DouyaApp(chat: first));
    await tap(tester, '开始对话');
    expect(calls.map((e) => e.$1), ['create', 'hubDone']);
    expect(calls.last.$2['id'], 'first-session');
    expect(find.byKey(first.composerField), findsOneWidget);
  });

  testWidgets('启动期间原位显示状态，下面的启动方式不移位也不重复提交', (tester) async {
    chat.apply({
      'online': false,
      'installed': true,
      'prepare': 'START',
      'engines': [
        {'name': 'DIRECT', 'label': 'Direct'},
      ],
    });
    await open(tester, showDouyaWorkspace);
    await tap(tester, '运行环境');
    final next = find.text('高级');
    final position = tester.getTopLeft(next);
    await tester.tap(find.text('启动 DSH'));
    await tester.pumpAndSettle();
    expect(calls.single.$1, 'hubPrepare');
    chat.apply({'busy': true, 'stage': '正在启动'});
    await tester.pump();
    expect(tester.getTopLeft(next), position);
    await tester.tap(find.text('正在启动'));
    await tester.pump(const Duration(milliseconds: 100));
    expect(calls, hasLength(1));
    chat.apply({'busy': false, 'online': true});
    await tester.pumpAndSettle();
    expect(find.text('停止本机服务'), findsOneWidget);
    expect(tester.getTopLeft(next), position);
    chat.apply({'busy': true, 'serviceStopping': true, 'stage': '正在停止本机服务'});
    await tester.pump();
    expect(find.text('正在停止本机服务'), findsOneWidget);
    expect(tester.getTopLeft(next), position);
    chat.apply({'busy': false, 'online': false, 'serviceStopping': false});
    await tester.pumpAndSettle();
    expect(find.text('启动 DSH'), findsOneWidget);
    expect(tester.getTopLeft(next), position);
  });

  testWidgets('从本机引擎查看真实安装阶段并能取消', (tester) async {
    chat.apply({
      'online': false,
      'busy': true,
      'preparingComponents': true,
      'stage': '安装系统组件',
      'cancelBatch': 17,
      'phasePercent': 34,
    });
    await open(tester, showDouyaWorkspace);
    await tap(tester, '运行环境');
    expect(find.textContaining('34%'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    await tap(tester, '取消准备');
    expect(calls.last.$1, 'hubCancel');
    expect(calls.last.$2, {'id': 'demo', 'batch': 17});
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('运行环境直达项目与备份，恢复入口分开显示且不会启动助手', (tester) async {
    chat.apply({
      'online': false,
      'installed': false,
      'runtimeControls': false,
      'prepare': 'CHOOSE_AGENT',
    });
    await open(tester, showDouyaWorkspace);
    await tap(tester, '运行环境');
    expect(find.text('打开豆芽时启动 DSH'), findsNothing);
    expect(find.text('运行状态与备份'), findsNothing);
    await tap(tester, '项目与备份');
    expect(calls.last.$1, 'backups');
    expect(find.text('运行状态与恢复'), findsNothing);
    chat.apply({'dshUpdate': 'RECOVERY_REQUIRED'});
    await tester.pumpAndSettle();
    await tap(tester, '运行状态与恢复');
    expect(calls.map((e) => e.$1), ['backups', 'workspace']);
  });

  testWidgets('设置搜索直达偏好，工作台保留浏览器和文件', (tester) async {
    await open(tester, showDouyaSettings);
    await tester.enterText(find.byType(TextField), '精简');
    await tester.pumpAndSettle();
    await tap(tester, '精简模式');
    expect(calls.single.$2['enabled'], false);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await open(tester, showDouyaWorkspace);
    await tap(tester, '浏览器');
    expect(calls.last.$1, 'openBrowser');
    await tap(tester, '文件管理器');
    expect(calls.last.$1, 'files');
  });
  testWidgets('自定义渠道仅在主动请求时发现模型，分配给选中的 CLI', (tester) async {
    await open(tester, showAccounts);
    await tap(tester, '填写 API Key');
    expect(calls.map((e) => e.$1), ['hubProfiles']);
    await tester.enterText(
      find.byType(TextField).at(1),
      'http://127.0.0.1:3425/v1',
    );
    await tester.pumpAndSettle();
    await tap(tester, '无鉴权网关');
    await tap(tester, '获取模型');
    await tap(tester, 'local/test');
    await tap(tester, '确定（1）');
    await tap(tester, 'Qwen Code');
    await tap(tester, '设为新对话默认渠道');
    await tap(tester, '保存并分配给 Qwen Code');
    final profile =
        calls.singleWhere((entry) => entry.$1 == 'hubSave').$2['profile']
            as Map;
    expect(profile['model'], 'local/test');
    expect(profile['visible'], ['QWEN']);
    expect(profile['agents'], ['QWEN']);
    expect(profile['noAuth'], true);
    expect(profile['apiKey'], '');
  });
}
