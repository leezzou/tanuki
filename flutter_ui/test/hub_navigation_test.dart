// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:flutter/services.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final actions = <String>[];
  Future<void> open(WidgetTester t, {bool settings = false}) async {
    t.view.physicalSize = const Size(360, 740);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.reset);
    actions.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        actions.add(method);
        return null;
      },
    );
    chat.apply({'id': 'demo', 'agent': 'DSH', 'online': true, 'dsh': 'demo'});
    await t.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => (settings
                  ? showDouyaSettings
                  : showDouyaWorkspace)(context, chat),
              child: const Text('进入'),
            ),
          ),
        ),
      ),
    );
    await t.tap(find.text('进入'));
    await t.pumpAndSettle();
  }

  Future<void> query(WidgetTester t, String value) async {
    await t.enterText(find.byType(TextField), value);
    await t.pumpAndSettle();
  }

  testWidgets('工作台显示真实运行主机，切到 SSH 不沿用手机引擎状态', (t) async {
    await open(t);
    expect(find.text('运行环境'), findsOneWidget);
    expect(find.textContaining('DSH demo'), findsOneWidget);
    expect(find.text('账号与模型'), findsNothing);
    expect(find.text('文件管理器').hitTestable(), findsOneWidget);
    expect(find.text('浏览与传输'), findsOneWidget);
    expect(find.text('网页与标签'), findsOneWidget);
    chat.apply({
      'remote': true,
      'sshOnly': true,
      'online': false,
      'agentScope': 'computer-a',
      'host': '开发机',
    });
    await t.pumpAndSettle();
    expect(find.textContaining('开发机'), findsOneWidget);
    expect(find.textContaining('DSH demo'), findsNothing);
    expect(find.text('手机上的文件'), findsOneWidget);
    expect(find.text('手机上的网页'), findsOneWidget);
    expect(find.text('电脑 SSH 终端'), findsOneWidget);
    await t.tap(find.text('远程主机'));
    expect(actions, ['hosts']);
  });
  testWidgets('设置无需搜索就能连接电脑，已连接后原位管理，两处搜索结果唯一', (t) async {
    await open(t, settings: true);
    expect(find.text('连接电脑').hitTestable(), findsOneWidget);
    expect(find.text('运行环境').hitTestable(), findsOneWidget);
    await t.tap(find.text('连接电脑'));
    expect(actions, ['hosts']);
    for (final (keyword, label) in [('SSH', '连接电脑'), ('环境', '运行环境')]) {
      await query(t, keyword);
      expect(find.text(label), findsOneWidget);
    }
    await query(t, '');
    chat.apply({
      'remote': true,
      'host': '测试电脑',
      'sshOnly': true,
      'online': false,
    });
    await t.pumpAndSettle();
    expect(find.text('连接电脑'), findsNothing);
    expect(find.text('远程主机').hitTestable(), findsOneWidget);
    await t.tap(find.text('远程主机'));
    expect(actions, ['hosts', 'hosts']);
  });

  testWidgets('设置直达账号，跨页搜索支持常用别名，清空能回到概览', (t) async {
    await open(t, settings: true);
    expect(find.text('账号与模型').hitTestable(), findsOneWidget);
    expect(find.text('交互式终端'), findsNothing);
    for (final (key, label) in [
      ('API Key', '账号与模型'),
      ('Codex login', '账号与模型'),
      ('ChatGPT sign in', '账号与模型'),
      ('Claude api_key', '账号与模型'),
      ('Qwen install', 'Agent 管理'),
      ('DSH model', '账号与模型'),
      ('Antigravity 登录', '账号与模型'),
      ('Skills', 'MCP 与技能'),
      ('shizuku', '手机控制'),
      ('SSH', '连接电脑'),
      ('terminal', '交互式终端'),
      ('逐个 选模', '账号与模型'),
      ('深色　主题', '外观与字号'),
      ('Ｃｏｄｅｘ　登陆', '账号与模型'),
      ('claude 安装', 'Agent 管理'),
      ('api-key', '账号与模型'),
      ('清除 缓存', '存储与空间'),
    ]) {
      await query(t, key);
      expect(find.text(label), findsOneWidget);
    }
    await query(t, '无结果测试');
    expect(find.text('没有找到匹配项'), findsOneWidget);
    await t.tap(find.byTooltip('清空搜索'));
    await t.pumpAndSettle();
    expect(find.text('账号与模型'), findsOneWidget);
    expect(actions, isEmpty);
  });
  testWidgets('没有运行环境时终端提供本机与远程入口，不擅自安装', (t) async {
    await open(t);
    chat.apply({'online': false, 'dsh': '未安装', 'installed': false});
    await t.pumpAndSettle();
    expect(find.textContaining('未安装 · DSH 未安装'), findsNothing);
    expect(find.text('未安装'), findsOneWidget);
    await t.tap(find.text('交互式终端'));
    await t.pumpAndSettle();
    expect(find.text('准备本机环境'), findsOneWidget);
    expect(actions, isEmpty);
    await t.tap(find.text('连接电脑').hitTestable());
    await t.pumpAndSettle();
    expect(actions, ['hosts']);
  });
  testWidgets('没有 Agent 和 DSH 对话也可直接进本机终端', (t) async {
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
    await open(t);
    chat.apply({
      'id': '',
      'installed': false,
      'dsh': '未安装',
      'online': false,
      'baseReady': true,
    });
    await t.pumpAndSettle();
    await t.tap(find.text('交互式终端'));
    await t.pumpAndSettle();
    expect(find.text('本机终端'), findsOneWidget);
    expect(requests.single.method, 'terminals');
    expect(requests.single.arguments['local'], true);
    expect(requests.single.arguments['session'], 'device');
    expect(find.text('新建 DSH 对话'), findsNothing);
    expect(actions, isEmpty);
  });

  testWidgets('SSH 电脑不需要手机环境、Agent 或 DSH，退出后不串到下一台主机', (t) async {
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
    await open(t);
    chat.apply({
      'id': '',
      'online': false,
      'baseReady': false,
      'host': '测试机',
      'remote': true,
      'sshOnly': true,
      'agentScope': 'computer-a',
    });
    await t.pumpAndSettle();
    // 主机与会话同时切换会退出旧工作台，在新主机上重新进入。
    await t.tap(find.text('进入'));
    await t.pumpAndSettle();
    await t.tap(find.text('交互式终端'));
    await t.pumpAndSettle();
    expect(find.text('电脑终端'), findsOneWidget);
    expect(find.text('准备本机环境'), findsNothing);
    expect(requests.single.method, 'terminals');
    chat.apply({'agentScope': 'computer-b', 'host': '另一台'});
    await t.pumpAndSettle();
    expect(find.text('电脑终端'), findsNothing);
    expect(find.text('连接已更改，请重新打开终端'), findsOneWidget);
    expect(requests.last.method, 'dispose');
    for (final request in requests) {
      expect(request.arguments['local'], isNull);
      expect(request.arguments['session'], 'ssh');
      expect(request.arguments['sshScope'], 'computer-a');
    }
    expect(actions, isEmpty);
  });

  testWidgets('工具引导随准备进度更新，切换主机后不提交旧主机的操作', (t) async {
    await open(t);
    chat.apply({
      'id': '',
      'busy': true,
      'installed': true,
      'host': '本机',
      'online': false,
    });
    await t.pumpAndSettle();
    await t.tap(find.text('交互式终端'));
    await t.pumpAndSettle();
    expect(find.text('查看准备进度'), findsOneWidget);
    chat.apply({'busy': false, 'online': true});
    await t.pumpAndSettle();
    expect(find.text('打开交互式终端'), findsOneWidget);
    chat.apply({'host': '其他设备', 'remote': true});
    await t.pumpAndSettle();
    expect(find.text('新建 DSH 对话'), findsNothing);
    expect(find.text('主机已切换，请重新打开'), findsOneWidget);
    expect(actions, isEmpty);
  });

  testWidgets('服务停止时不会展示就绪状态，工具不可进入旧连接', (t) async {
    await open(t);
    chat.apply({'busy': true, 'serviceStopping': true, 'online': true});
    await t.pumpAndSettle();
    expect(find.textContaining('正在停止'), findsOneWidget);
    await t.ensureVisible(find.text('DSH 团队'));
    await t.tap(find.text('DSH 团队'));
    await t.pumpAndSettle();
    expect(find.text('进入团队'), findsNothing);
    expect(find.text('查看停止进度'), findsOneWidget);
    expect(find.textContaining('团队需要'), findsNothing);
    chat.apply({'busy': false, 'serviceStopping': false, 'online': true});
    await t.pumpAndSettle();
    expect(find.text('进入团队'), findsOneWidget);
    expect(actions, isEmpty);
  });

  testWidgets('CLI 会话进入团队前需明确确认切换，不关闭正在运行的助手', (t) async {
    await open(t);
    chat.apply({
      'online': true,
      'cli': true,
      'agent': 'Codex',
      'currentModel': 'deepseek/deepseek-flash',
    });
    await t.pumpAndSettle();
    await t.ensureVisible(find.text('DSH 团队'));
    await t.tap(find.text('DSH 团队'));
    await t.pumpAndSettle();
    expect(find.text('切换到 DSH'), findsOneWidget);
    expect(actions, isEmpty);
    await t.tap(find.text('切换到 DSH'));
    await t.pumpAndSettle();
    expect(actions, ['agent']);
  });
}
