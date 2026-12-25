// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final calls = <Wire>[];
  final engines = [
    {'id': 'TAWCROOT', 'label': 'tawcroot', 'available': true, 'ms': 55},
    {'id': 'DIRECT', 'label': 'Direct', 'available': true, 'ms': 30},
    {'id': 'PROOT', 'label': 'PRoot', 'available': false, 'detail': '未通过检查'},
  ];
  var refuse = false;

  Future<void> tap(WidgetTester t, String text) async {
    final target = find.text(text).first;
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  Future<void> show(WidgetTester t, {double scale = 1}) async {
    t.view.physicalSize = const Size(360, 780);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.reset);
    calls.clear();
    var engine = 'TAWCROOT';
    var stopped = false;
    var background = false;
    String? mapped;
    refuse = false;
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method != 'hubRuntime') throw StateError('非运行环境请求');
        calls.add(args);
        final action = args['action'];
        if (action == 'select' && refuse) return {'error': '请先关闭本机 Agent 和终端'};
        if (action == 'select') engine = args['value'] as String;
        if (action == 'stop') stopped = true;
        if (action == 'start') stopped = false;
        if (action == 'background') background = args['enabled'] as bool;
        if (action == 'projects')
          return {
            'projects': ['示例'],
          };
        if (action == 'mount') mapped = args['value'] as String?;
        return {
          'ready': true,
          'stopped': stopped,
          'title': engines.firstWhere((e) => e['id'] == engine)['label'],
          'engines': engines,
          'active': engine,
          'recommended': 'DIRECT',
          'online': true,
          'verified': true,
          'pty': 'PRoot',
          'tools': 'PRoot',
          'cpu': 4.1,
          'free': 5386952354,
          'android': 'Android 14',
          'ns': ['mnt', 'uts'],
          'abi': 'arm64-v8a',
          'root': '未申请',
          'cgroups': 'v2',
          'selinux': 'Enforcing',
          'kernel': '6.1',
          'boot': false,
          'background': background,
          'mapped': mapped,
          'mappedExists': mapped != null,
        };
      },
    );
    chat.apply({
      'id': '',
      'agent': '',
      'baseReady': true,
      'agentReady': true,
      'runtimeControls': true,
      'engine': 'TAWCROOT',
      'ubuntu': '24.04.5',
      'node': '24.24.0',
      'needsGuide': false,
    });
    addTearDown(chat.dispose);
    await t.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        builder: (context, child) => MediaQuery(
          data: MediaQuery.of(
            context,
          ).copyWith(textScaler: TextScaler.linear(scale)),
          child: child!,
        ),
        home: Builder(
          builder: (context) => Scaffold(
            body: TextButton(
              onPressed: () => showDouyaWorkspace(context, chat),
              child: const Text('进入'),
            ),
          ),
        ),
      ),
    );
    await tap(t, '进入');
    await tap(t, '运行环境');
    expect(find.text('tawcroot · 已就绪'), findsOneWidget);
    expect(find.text('高级与诊断'), findsOneWidget);
    expect(find.text('后台运行'), findsNothing);
  }

  testWidgets('不安装 DSH 可以检测、切换、停止和启动，失败保留原选择', (t) async {
    await show(t);
    await tap(t, 'tawcroot · 已就绪');
    expect(find.text('未通过检查'), findsOneWidget);
    await tap(t, '重新检测');
    expect(calls.any((e) => e['action'] == 'inspect'), isTrue);
    refuse = true;
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, 'Direct · 推荐');
    expect(find.textContaining('请先关闭'), findsOneWidget);
    expect(find.text('tawcroot · 已就绪'), findsOneWidget);
    refuse = false;
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, 'Direct · 推荐');
    expect(find.text('Direct · 已就绪'), findsOneWidget);
    await tap(t, '停止');
    expect(find.text('Direct · 已停止'), findsOneWidget);
    await tap(t, '启动环境');
    expect(find.text('Direct · 已就绪'), findsOneWidget);
    expect(find.text('打开豆芽时启动 DSH'), findsNothing);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('窄屏大字号下映射已授权项目和后台开关互不影响', (t) async {
    await show(t, scale: 1.38);
    await tap(t, '项目映射');
    await tap(t, '示例');
    expect(find.text('示例 → /mnt/project'), findsOneWidget);
    await tap(t, '高级与诊断');
    await tap(t, '后台运行');
    final toggles = calls.where((e) => e['action'] == 'background');
    expect(toggles.single['enabled'], true);
    expect(calls.where((e) => e['action'] == 'boot'), isEmpty);
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox.shrink());
  });
}
