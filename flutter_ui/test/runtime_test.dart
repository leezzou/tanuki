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
  String? blocker;
  int serviceStopRequests = 0;
  final recoveryCalls = <String>[];
  String saveStatus = 'saved';
  String listStatus = 'ok';

  Future<void> tap(WidgetTester t, String text) async {
    final target = find.text(text).first;
    await t.ensureVisible(target);
    await t.pumpAndSettle();
    await t.tap(target);
    await t.pumpAndSettle();
  }

  Future<void> show(
    WidgetTester t, {
    double scale = 1,
    bool su = false,
    bool allow = false,
    bool full = false,
    bool privateProc = false,
    bool fallback = false,
    bool unavailable = false,
    bool bootEnabled = false,
    bool ready = true,
    bool? repairable,
  }) async {
    t.view.physicalSize = const Size(360, 780);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.reset);
    calls.clear();
    var engine = 'TAWCROOT';
    String? requested = fallback ? 'PROOT' : null;
    var root = 'UNASKED';
    var stopped = false;
    var background = false;
    var boot = bootEnabled;
    String? mapped;
    refuse = false;
    blocker = null;
    serviceStopRequests = 0;
    recoveryCalls.clear();
    saveStatus = 'saved';
    listStatus = 'ok';
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubStop') {
          serviceStopRequests++;
          return null;
        }
        if (method == 'hubRecovery') {
          final action = args['action'] as String;
          recoveryCalls.add(action);
          expect(
            args.keys,
            unorderedEquals([
              'id',
              'action',
              if (action == 'preview') 'item',
              if (action == 'save') 'ticket',
            ]),
          );
          if (action == 'list')
            return {
              'status': listStatus,
              'items': [
                {
                  'id': 'opaque1',
                  'project': '样例',
                  'path': 'start.js',
                  'kind': 'original',
                  'bytes': 65,
                  'modifiedMs': 0,
                },
                {
                  'id': 'opaque2',
                  'kind': 'unknown',
                  'bytes': 31,
                  'modifiedMs': 0,
                },
              ],
            };
          if (action == 'preview')
            return {
              'status': 'ok',
              'name': '恢复副本-6aa11.txt',
              'text': args['item'] == 'opaque1' ? '仅用户可见' : '未知内容',
              'ticket': 'once',
            };
          if (action == 'dismiss') return {'status': 'ok'};
          if (action == 'save') {
            expect(args['ticket'], 'once');
            return {'status': saveStatus, 'name': '恢复副本-6aa11.txt'};
          }
        }
        if (method != 'hubRuntime') throw StateError('非运行环境请求');
        calls.add(args);
        final action = args['action'];
        if (blocker != null && (action == 'stop' || action == 'sample')) {
          final reason = blocker == 'DSH' ? '本机 DSH 正在运行。' : '终端正在使用此环境。';
          return {
            'occupied': true,
            'blocker': blocker,
            'blockerText': reason,
            if (action == 'stop') 'error': reason,
          };
        }
        if (action == 'select' && refuse) return {'error': '请先关闭本机 Agent 和终端'};
        if (action == 'select') {
          engine = args['value'] as String;
          requested = engine;
        }
        if (action == 'root') {
          root = args['enabled'] != true
              ? 'DISABLED'
              : allow
              ? 'AVAILABLE'
              : 'DENIED';
          if (root != 'AVAILABLE') engine = 'TAWCROOT';
        }
        if (action == 'stop') stopped = true;
        if (action == 'start') stopped = false;
        if (action == 'boot') boot = args['enabled'] as bool;
        if (action == 'background') background = args['enabled'] as bool;
        if (action == 'projects')
          return {
            'projects': ['示例'],
          };
        if (action == 'mount') mapped = args['value'] as String?;
        final options = [
          if (root == 'AVAILABLE') ...[
            if (full)
              {
                'id': 'DROIDSPACES',
                'label': 'DroidSpaces',
                'available': true,
                'ms': 86,
              },
            {'id': 'CHROOT', 'label': 'chroot', 'available': true, 'ms': 61},
          ],
          ...engines,
        ];
        return {
          'ready': ready,
          if (repairable != null) 'repairable': repairable,
          'occupied': false,
          'stopped': stopped,
          'title': options.firstWhere((e) => e['id'] == engine)['label'],
          'engines': options,
          'active': unavailable ? null : engine,
          'requested': requested,
          'recommended': unavailable ? null : 'DIRECT',
          'recommendationVerified': !fallback,
          'online': true,
          'verified': !unavailable,
          'hasChecks': true,
          'pty': 'PRoot',
          'tools': 'PRoot',
          'cpu': 4.1,
          'free': 5386952354,
          'android': 'Android 14',
          'ns': ['mnt', 'uts'],
          'abi': 'arm64-v8a',
          'root': root == 'DENIED' ? '未获授权，已使用免 Root' : '未申请',
          'canAskRoot': su,
          'rootStatus': root,
          'rootEnabled': root == 'AVAILABLE',
          'rootContainer': root == 'AVAILABLE' && full,
          'rootPrivateProc': root == 'AVAILABLE' && (full || privateProc),
          'cgroups': 'v2',
          'selinux': 'Enforcing',
          'kernel': '6.1',
          'boot': boot,
          if (boot) 'bootResult': 'tawcroot 检查通过',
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
    expect(
      find.text(
        !ready
            ? (repairable == true ? 'tawcroot · 待修复' : 'tawcroot · 未安装')
            : unavailable
            ? 'tawcroot · 需重新检测'
            : fallback
            ? 'tawcroot · 待确认'
            : 'tawcroot · 已就绪',
      ),
      findsOneWidget,
    );
    expect(find.text('高级与诊断'), findsOneWidget);
    expect(find.text('后台运行'), findsNothing);
  }

  testWidgets('恢复在明确查看后才可另存，新文件名由本机决定', (t) async {
    await show(t, scale: 1.25);
    await tap(t, '高级与诊断');
    expect(recoveryCalls, isEmpty);
    await tap(t, '恢复项目文件');
    expect(recoveryCalls, ['list']);
    expect(find.text('仅用户可见'), findsNothing);
    await tap(t, '样例/start.js');
    expect(find.text('仅用户可见'), findsOneWidget);
    expect(find.textContaining('恢复副本-6aa11.txt'), findsOneWidget);
    expect(recoveryCalls, ['list', 'preview']);
    await tap(t, '另存副本');
    expect(recoveryCalls.where((op) => op == 'save'), hasLength(1));
    expect(find.text('仅用户可见'), findsNothing);
    expect(find.textContaining('已另存'), findsOneWidget);
    expect(find.text('另存副本'), findsNothing);
  });

  testWidgets('来源未确认时不猜文件名，离开提醒并清除预览', (t) async {
    await show(t);
    await tap(t, '高级与诊断');
    await tap(t, '恢复项目文件');
    await tap(t, '来源未确认');
    expect(find.text('未知内容'), findsOneWidget);
    for (final phase in [
      AppLifecycleState.inactive,
      AppLifecycleState.hidden,
      AppLifecycleState.paused,
      AppLifecycleState.hidden,
      AppLifecycleState.inactive,
      AppLifecycleState.resumed,
    ]) {
      t.binding.handleAppLifecycleStateChanged(phase);
      await t.pump();
    }
    await t.pumpAndSettle();
    expect(find.text('未知内容'), findsNothing);
    expect(find.text('另存副本'), findsNothing);
    expect(recoveryCalls, contains('dismiss'));
    expect(recoveryCalls, isNot(contains('save')));
  });

  testWidgets('保存结果不确定时引导核对，不能重复提交', (t) async {
    await show(t);
    saveStatus = 'uncertain';
    await tap(t, '高级与诊断');
    await tap(t, '恢复项目文件');
    await tap(t, '样例/start.js');
    await tap(t, '另存副本');
    expect(find.textContaining('先核对'), findsOneWidget);
    expect(find.textContaining('恢复副本-6aa11.txt'), findsOneWidget);
    expect(find.text('另存副本'), findsNothing);
    expect(recoveryCalls.where((op) => op == 'save'), hasLength(1));
    expect(recoveryCalls.where((op) => op == 'preview'), hasLength(1));
  });

  testWidgets('恢复目录被占用不显示上轮的列表也不自动重试', (t) async {
    await show(t);
    listStatus = 'busy';
    await tap(t, '高级与诊断');
    await tap(t, '恢复项目文件');
    expect(find.text('样例/start.js'), findsNothing);
    expect(find.textContaining('工作区正被使用'), findsOneWidget);
    await t.pump(const Duration(seconds: 6));
    expect(recoveryCalls, ['list']);
    listStatus = 'ok';
    await tap(t, '重新检查');
    expect(find.text('样例/start.js'), findsOneWidget);
  });

  testWidgets('停止受阻时指明本机服务，选择后才请求关闭且不自动重试', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pump();
    await show(t, scale: 1.3);
    chat.apply({'online': true, 'dshInstalled': true});
    blocker = 'DSH';
    await tap(t, '停止');
    expect(find.text('本机 DSH 正在运行。'), findsOneWidget);
    expect(serviceStopRequests, 0);
    await tap(t, '停止 DSH');
    expect(serviceStopRequests, 1);
    blocker = 'TERMINAL';
    await t.pump(const Duration(seconds: 4));
    await t.pumpAndSettle();
    expect(calls.any((request) => request['action'] == 'sample'), isTrue);
    expect(find.text('本机 DSH 正在运行。'), findsNothing);
    expect(find.text('查看终端'), findsOneWidget);
    blocker = null;
    await t.pump(const Duration(seconds: 4));
    await t.pumpAndSettle();
    expect(find.text('查看终端'), findsNothing);
    expect(calls.where((row) => row['action'] == 'stop'), hasLength(1));
    await tap(t, '停止');
    expect(find.text('tawcroot · 已停止'), findsOneWidget);
  });

  testWidgets('开机检查显示结果，关闭后不再显示旧结果或启动 Agent', (t) async {
    await show(t, bootEnabled: true);
    await tap(t, '高级与诊断');
    expect(find.text('上次检查 · tawcroot 检查通过'), findsOneWidget);
    await tap(t, '开机检查环境');
    expect(find.text('上次检查 · tawcroot 检查通过'), findsNothing);
    expect(find.text('仅检查免 Root 基础环境，不启动 Agent'), findsOneWidget);
    expect(
      calls.where((e) => e['action'] == 'boot').single['enabled'],
      isFalse,
    );
    expect(
      calls.where((e) => ['start', 'root'].contains(e['action'])),
      isEmpty,
    );
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('当前方式与手动选择、初步推荐单独展示', (t) async {
    await show(t, fallback: true);
    expect(find.textContaining('手选 PRoot 暂不可用'), findsOneWidget);
    expect(find.textContaining('初步推荐 Direct'), findsOneWidget);
    await tap(t, 'tawcroot · 待确认');
    expect(find.text('Direct · 初步推荐'), findsOneWidget);
    expect(calls.any((e) => e['action'] == 'select'), isFalse);
    await tap(t, 'tawcroot');
    expect(
      calls.where((e) => e['action'] == 'select').single['value'],
      'TAWCROOT',
    );
    expect(find.text('tawcroot · 已就绪'), findsOneWidget);
    expect(find.textContaining('手选 PRoot 暂不可用'), findsNothing);
    expect(calls.any((e) => e['action'] == 'root'), isFalse);
  });

  testWidgets('无可用方式时保留检测入口，不能误报已就绪或启动', (t) async {
    await show(t, unavailable: true);
    expect(find.text('启动环境'), findsNothing);
    expect(find.text('重启'), findsNothing);
    await tap(t, '重新检测');
    expect(calls.any((e) => e['action'] == 'inspect'), isTrue);
  });

  testWidgets('组件不完整时可直接确认修复，不提供启动或停止', (t) async {
    await show(t, ready: false, repairable: true);
    expect(find.text('tawcroot · 待修复'), findsOneWidget);
    expect(find.text('启动环境'), findsNothing);
    expect(find.text('停止'), findsNothing);
    await tap(t, '检查并修复环境');
    await tap(t, '取消');
    expect(calls.where((e) => e['action'] == 'repair'), isEmpty);
    await tap(t, '检查并修复环境');
    await tap(t, '确认修复');
    expect(calls.where((e) => e['action'] == 'repair'), hasLength(1));
    await t.pumpWidget(const SizedBox.shrink());
  });

  for (final ready in [true, false]) {
    testWidgets('初次安装或需恢复数据时不提供修复操作 · $ready', (t) async {
      await show(t, ready: ready, repairable: false);
      await tap(t, '高级与诊断');
      expect(find.text('检查并修复环境'), findsNothing);
      expect(calls.where((e) => e['action'] == 'repair'), isEmpty);
      await t.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('不安装 DSH 可以检测、切换、停止和启动，失败保留原选择', (t) async {
    await show(t);
    expect(find.text('检测 Root 环境'), findsNothing);
    await tap(t, 'tawcroot · 已就绪');
    expect(find.text('检测 Root 环境'), findsNothing);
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

  testWidgets('Root 检测必须用户主动确认，拒绝后不重试', (t) async {
    await show(t, su: true, scale: 1.25);
    await tap(t, '检测 Root 环境');
    await tap(t, '取消');
    expect(calls.where((e) => e['action'] == 'root'), isEmpty);
    await tap(t, '检测 Root 环境');
    await tap(t, '继续检测');
    expect(find.text('未获授权，已使用免 Root'), findsOneWidget);
    await t.pump(const Duration(seconds: 5));
    await tap(t, 'tawcroot · 已就绪');
    expect(find.text('chroot'), findsNothing);
    await tap(t, '重新检测');
    expect(calls.where((e) => e['action'] == 'root').single['enabled'], isTrue);
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox.shrink());
  });

  for (final full in [false, true]) {
    testWidgets('Root 只显示通过内核检查的方式并可停用 · 完整容器 $full', (t) async {
      await show(t, su: true, allow: true, full: full);
      await tap(t, '检测 Root 环境');
      await tap(t, '继续检测');
      await tap(t, 'tawcroot · 已就绪');
      expect(find.text('DroidSpaces'), full ? findsOneWidget : findsNothing);
      expect(find.text('chroot'), findsOneWidget);
      final label = full ? 'DroidSpaces' : 'chroot';
      await tap(t, label);
      expect(find.text('$label · 已就绪'), findsOneWidget);
      await tap(t, '停用 Root 环境');
      expect(
        calls.where((e) => e['action'] == 'root').last['enabled'],
        isFalse,
      );
      expect(find.text('tawcroot · 待确认'), findsOneWidget);
      await tap(t, 'tawcroot · 待确认');
      expect(find.text('DroidSpaces'), findsNothing);
      expect(find.text('chroot'), findsNothing);
      await tap(t, full ? 'Direct · 推荐' : 'tawcroot');
      final expected = full ? 'DIRECT' : 'TAWCROOT';
      expect(
        calls.where((e) => e['action'] == 'select').last['value'],
        expected,
      );
      expect(calls.where((e) => e['action'] == 'root'), hasLength(2));
      expect(find.textContaining('待确认'), findsNothing);
      expect(t.takeException(), isNull);
      await t.pumpWidget(const SizedBox.shrink());
    });
  }

  for (final isolated in [false, true]) {
    testWidgets('chroot 独立进程目录单独检测 · 私有目录 $isolated', (t) async {
      await show(t, su: true, allow: true, privateProc: isolated, scale: 1.25);
      await tap(t, '检测 Root 环境');
      await tap(t, '继续检测');
      await tap(t, 'tawcroot · 已就绪');
      expect(find.text('DroidSpaces'), findsNothing);
      await tap(t, 'chroot');
      expect(find.text('进程目录'), findsNothing);
      await tap(t, '高级与诊断');
      expect(find.text('进程目录'), findsOneWidget);
      expect(
        find.text(isolated ? '已验证独立 PID 和私有 /proc' : '进程目录受限，部分 CLI 可能无法打开项目'),
        findsOneWidget,
      );
      await tap(t, '停用 Root 环境');
      expect(find.text('进程目录'), findsNothing);
      expect(t.takeException(), isNull);
      await t.pumpWidget(const SizedBox.shrink());
    });
  }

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
