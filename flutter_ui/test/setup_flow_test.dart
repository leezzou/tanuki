import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final calls = <String>[];
  final runtime = <String>[];
  Completer<Wire>? loading;
  const installed = <String, dynamic>{
    'id': '',
    'agentScope': 'phone',
    'guideStep': 'ENVIRONMENT',
    'baseReady': true,
    'agentReady': true,
    'online': false,
    'runtimeControls': true,
    'engine': 'DIRECT',
    'engines': [
      {'name': 'DIRECT', 'label': 'Direct'},
    ],
    'prepare': 'CHOOSE_AGENT',
    'agentSetup': [
      {'program': 'CODEX', 'state': 'INSTALLED'},
    ],
  };
  Future<void> tap(WidgetTester tester, String text) async {
    final item = find.text(text).last;
    await tester.ensureVisible(item);
    await tester.pumpAndSettle();
    await tester.tap(item);
    await tester.pumpAndSettle();
  }

  Future<void> show(WidgetTester tester, Wire state) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 720);
    addTearDown(tester.view.reset);
    calls.clear();
    runtime.clear();
    loading = null;
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'hubLaunchOptions') {
          if (loading != null) return loading!.future;
          return {'profiles': []};
        }
        if (method == 'hubRuntime') {
          final op = args['action'] as String;
          runtime.add(op);
          if (op == 'start') chat.apply({'runtimeStopped': false});
          if (op == 'automatic')
            chat.apply({'engineFallback': false, 'engineManual': false});
          final unavailable = chat.has('engineUnavailable');
          return {
            'ready': true,
            'stopped': chat.has('runtimeStopped'),
            'active': unavailable ? null : 'DIRECT',
            'requested': chat.has('engineFallback') ? 'DROIDSPACES' : null,
            'title': unavailable ? '无可用方式' : 'Direct',
            'engines': [
              {'id': 'DIRECT', 'label': 'Direct', 'available': true},
            ],
            'canAskRoot': true,
            'rootEnabled': false,
            'rootStatus': 'REVOKED',
            'root': '授权失效',
          };
        }
        if (method == 'hubProfiles')
          return {'profiles': [], 'defaults': {}, 'compatible': {}};
        return null;
      },
    );
    chat.apply({'needsGuide': true, ...state});
    await tester.pumpWidget(DouyaApp(chat: chat));
  }

  for (final (field, message) in [
    ('engineFallback', '已选运行方式不可用'),
    ('runtimeStopped', '本机环境已停止'),
    ('engineUnavailable', '重新检测运行方式'),
    ('npmMissing', 'npm 需要修复'),
  ]) {
    testWidgets('重开引导时从设备页直达运行环境，不发起授权或自动继续 $field', (tester) async {
      await show(tester, {...installed, 'guideStep': 'DEVICE', field: true});
      expect(find.text(message), findsOneWidget);
      expect(find.textContaining('本机已就绪'), findsNothing);
      expect(find.textContaining('暂用 Direct'), findsNothing);
      await tap(tester, '使用本机');
      expect(find.text('运行环境'), findsOneWidget);
      expect(runtime, ['read']);
      expect(calls, ['hubRuntime']);
      await tester.pageBack();
      await tester.pumpAndSettle();
      expect(find.text(message), findsOneWidget);
      await tap(tester, '连接电脑');
      expect(calls.last, 'hubRemote');
      expect(calls, isNot(contains('hubNext')));
    });

    testWidgets('已安装后从中间步骤继续时保留账号和电脑入口 $field', (tester) async {
      await show(tester, {...installed, field: true});
      expect(find.text(message), findsOneWidget);
      expect(find.text('安装或选择 Agent'), findsNothing);
      expect(find.text('准备就绪'), findsNothing);
      expect(find.text('下载并安装'), findsNothing);
      await tap(tester, '登录 / API Key');
      expect(find.text('填写 API Key'), findsOneWidget);
      await tester.pageBack();
      await tester.pumpAndSettle();
      await tap(tester, '运行环境');
      if (field == 'engineFallback') {
        expect(find.text('自动选择免 Root 方式'), findsOneWidget);
        expect(find.text('检测 Root 环境'), findsOneWidget);
      }
      if (field == 'engineUnavailable')
        expect(find.text('重新检测'), findsOneWidget);
      if (field == 'runtimeStopped') expect(find.text('启动环境'), findsOneWidget);
      expect(find.text('选择 Agent'), findsNothing);
      expect(runtime, ['read']);
      await tester.pageBack();
      await tester.pumpAndSettle();
      await tap(tester, '连接电脑');
      expect(calls.last, 'hubRemote');
      expect(calls, isNot(contains('agentInventory')));
      expect(calls, isNot(contains('hubPrepare')));
    });
  }

  testWidgets('重新选型和手动启动均回到原步骤，保留助手且只在用户再次点击时发出请求', (tester) async {
    await show(tester, installed);
    await tap(tester, '安装或选择 Agent');
    await tap(tester, '选用');
    expect(find.text('分配模型'), findsOneWidget);
    chat.apply({
      'engineFallback': true,
      'engineUnavailable': false,
      'engineManual': false,
    });
    await tester.pumpAndSettle();
    expect(find.text('分配模型'), findsNothing);
    await tap(tester, '运行环境');
    expect(runtime, ['read']);
    await tap(tester, '自动选择免 Root 方式');
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('分配模型'), findsOneWidget);
    expect(find.text('Codex'), findsOneWidget);
    await tap(tester, '下一步');
    chat.apply({'runtimeStopped': true});
    await tester.pumpAndSettle();
    expect(find.text('开始对话'), findsNothing);
    await tap(tester, '运行环境');
    await tap(tester, '启动环境');
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(runtime, ['read', 'automatic', 'read', 'start']);
    expect(find.text('准备就绪'), findsOneWidget);
    expect(find.text('Codex'), findsOneWidget);
    expect(calls, isNot(contains('agent')));
    await tap(tester, '开始对话');
    expect(calls.where((method) => method == 'agent'), hasLength(1));
  });

  testWidgets('引导不会因旧 DSH 的绑定自动启动服务或回退到个人账号', (tester) async {
    await show(tester, installed);
    await tap(tester, '安装或选择 Agent');
    await tap(tester, '选用');
    await tap(tester, '下一步');
    loading = Completer<Wire>();
    await tap(tester, '开始对话');
    loading!.complete({
      'profiles': [
        {
          'id': 'account-deepseek-account',
          'provider': 'deepseek-account',
          'name': 'DeepSeek 账号',
          'revision': 'dsh-version',
          'shared': true,
          'account': true,
          'agents': ['CODEX'],
          'visible': ['CODEX'],
          'model': 'flash',
          'models': ['flash'],
        },
      ],
      'compatible': {
        'deepseek-account': ['CODEX'],
      },
    });
    await tester.pumpAndSettle();
    expect(find.text('Codex · 选择模型'), findsNothing);
    expect(find.text('开始对话'), findsOneWidget);
    expect(calls, isNot(contains('agent')));
    expect(calls, isNot(contains('start')));
    expect(calls, isNot(contains('hubInstallDsh')));
  });

  testWidgets('读取账号期间环境停止又恢复，迟到回执不再创建会话', (tester) async {
    await show(tester, installed);
    await tap(tester, '安装或选择 Agent');
    await tap(tester, '选用');
    await tap(tester, '下一步');
    loading = Completer<Wire>();
    await tap(tester, '开始对话');
    expect(calls.last, 'hubLaunchOptions');
    chat.apply({'runtimeStopped': true});
    chat.apply({'runtimeStopped': false});
    loading!.complete({'profiles': []});
    await tester.pumpAndSettle();
    expect(calls, isNot(contains('agent')));
    expect(find.text('开始对话'), findsOneWidget);
    loading = null;
    await tap(tester, '开始对话');
    expect(calls.where((e) => e == 'agent'), hasLength(1));
  });

  testWidgets('自动免 Root 已选出可用方式时和手选可用时均可直接继续', (tester) async {
    await show(tester, {
      ...installed,
      'engineFallback': false,
      'engineManual': false,
      'engineRecommended': false,
    });
    expect(find.text('安装或选择 Agent'), findsOneWidget);
    chat.apply({'engineManual': true});
    await tester.pumpAndSettle();
    expect(find.text('安装或选择 Agent'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('在线时保留助手入口，完整检查前不显示基础环境已就绪', (tester) async {
    await show(tester, {
      ...installed,
      'baseReady': false,
      'online': true,
      'prepare': 'OPEN_CHAT',
    });
    expect(find.textContaining('基础环境已就绪'), findsNothing);
    expect(find.textContaining('本机服务已连接'), findsOneWidget);
    expect(find.text('安装或选择 Agent'), findsOneWidget);
    chat.apply({'baseReady': true});
    await tester.pumpAndSettle();
    expect(find.textContaining('基础环境已就绪'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('在线或仅有组件已安装信号也不能跳过被停止的环境', (tester) async {
    await show(tester, {
      ...installed,
      'baseReady': false,
      'runtimeStopped': true,
    });
    expect(find.text('本机环境已停止'), findsOneWidget);
    chat.apply({'online': true, 'prepare': 'OPEN_CHAT'});
    await tester.pumpAndSettle();
    expect(find.text('本机环境已停止'), findsOneWidget);
    expect(find.text('开始对话'), findsNothing);
    expect(calls, isEmpty);
  });

  for (final stopped in [false, true]) {
    testWidgets('运行方式失效时仅允许先选型或停止已有环境，已停止 $stopped', (tester) async {
      await show(tester, {
        ...installed,
        'engineFallback': true,
        'runtimeStopped': stopped,
      });
      tester.view.physicalSize = const Size(420, 1600);
      await tester.pumpAndSettle();
      await tap(tester, '运行环境');
      expect(find.text('终端'), findsNothing);
      expect(find.text('重启'), findsNothing);
      expect(find.text('启动环境'), findsNothing);
      expect(find.text('选择 Agent'), findsNothing);
      expect(find.text('停止'), stopped ? findsNothing : findsOneWidget);
      await tap(tester, '自动选择免 Root 方式');
      expect(runtime, ['read', 'automatic']);
      expect(find.text(stopped ? '启动环境' : '重启'), findsOneWidget);
      if (!stopped) expect(find.text('选择 Agent'), findsOneWidget);
      await tester.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('已选方式失效时禁止重试启动 DSH，但可主动停止仍在运行的服务', (tester) async {
    await show(tester, {
      ...installed,
      'installed': true,
      'prepare': 'START',
      'engineFallback': true,
      'serviceFailed': true,
    });
    tester.view.physicalSize = const Size(420, 1600);
    await tester.pumpAndSettle();
    await tap(tester, '运行环境');
    expect(find.text('启动 DSH'), findsNothing);
    expect(find.text('点此重试'), findsNothing);
    chat.apply({'online': true, 'serviceFailed': false});
    await tester.pumpAndSettle();
    await tap(tester, '停止本机服务');
    expect(calls.last, 'hubStop');
    expect(calls, isNot(contains('hubPrepare')));
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('安装仍在进行时即使保留旧环境标记，也能看见进度和取消', (tester) async {
    await show(tester, {
      ...installed,
      'runtimeStopped': true,
      'busy': true,
      'preparingComponents': true,
      'stage': '安装合成组件',
      'prepare': 'BUSY',
    });
    expect(find.text('安装合成组件'), findsOneWidget);
    await tester.tap(find.text('取消准备'));
    expect(calls.last, 'hubCancel');
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('本机下载中仍能设置密钥，返回后进度和取消操作保留', (tester) async {
    await show(tester, {
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'stage': '准备工具',
      'elapsed': 25,
      'received': 4096,
      'total': 8192,
    });
    expect(find.text('准备工具'), findsOneWidget);
    expect(find.textContaining('50%'), findsOneWidget);
    expect(find.textContaining('25 秒'), findsOneWidget);
    expect(find.text('切换模型').hitTestable(), findsOneWidget);
    await tester.tap(find.text('登录 / API Key'));
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('准备工具'), findsOneWidget);
    await tester.tap(find.text('取消准备'));
    expect(calls.last, 'hubCancel');
    await tester.pumpWidget(const SizedBox.shrink());
  });
  testWidgets('系统组件阶段进度可见，字节数优先，百分比不向上取整', (tester) async {
    await show(tester, {
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'stage': '安装系统组件',
      'phasePercent': 57,
      'elapsed': 35,
    });
    expect(find.textContaining('当前阶段 57%'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    chat.apply({'received': 29, 'total': 100, 'phasePercent': 72});
    await tester.pump();
    expect(find.textContaining('29%'), findsOneWidget);
    expect(find.textContaining('29 B / 100 B'), findsOneWidget);
    chat.apply({
      'received': 0,
      'total': 0,
      'elapsed': 125,
      'stage': '离线解包 DSH（150/200）',
      'phasePercent': 75,
    });
    await tester.pump();
    expect(find.textContaining('离线解包 DSH（150/200）'), findsOneWidget);
    expect(find.textContaining('当前阶段 75%'), findsOneWidget);
    expect(find.textContaining('2 分 5 秒'), findsOneWidget);
    chat.apply({'total': 0, 'phasePercent': null});
    await tester.pump();
    expect(find.textContaining('%'), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });
  testWidgets('无总量时不显示百分比，短屏可切换模型和返回', (tester) async {
    await show(tester, {
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'stage': '解压中',
      'total': -1,
    });
    expect(find.textContaining('%'), findsNothing);
    for (final size in [
      const Size(240, 142),
      const Size(320, 184),
      const Size(360, 320),
      const Size(800, 180),
    ]) {
      tester.view.physicalSize = size;
      await tester.pump();
      expect(find.text('登录 / API Key').hitTestable(), findsOneWidget);
      expect(find.text('切换模型').hitTestable(), findsOneWidget);
      expect(tester.takeException(), isNull);
    }
    await tester.tap(find.byType(BackButton));
    expect(calls.last, 'hubBack');
    await tester.pumpWidget(const SizedBox.shrink());
  });
  testWidgets('远程选项不进入本机安装，允许跳过引导', (tester) async {
    await show(tester, {});
    await tester.tap(find.text('连接电脑'));
    expect(calls.single, 'hubRemote');
    await tester.tap(find.text('稍后设置'));
    expect(calls.last, 'hubSkip');
  });
}
