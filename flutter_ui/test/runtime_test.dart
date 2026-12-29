import 'dart:async';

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
  Wire? stopPlan;
  String? closeFailure;
  Completer<void>? finishing;
  const batch = {
    'ticket': 'single-use',
    'terminals': 2,
    'agents': 3,
    'running': 1,
  };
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
    bool extraBackend = false,
    bool privateProc = false,
    bool? ptyCheck,
    bool fallback = false,
    bool unavailable = false,
    bool bootEnabled = false,
    bool ready = true,
    String? baseStatus = 'VERIFIED',
    bool? repairable,
    bool ubuntuReinstall = false,
    bool missingNpm = false,
    bool clientOnly = false,
    bool damageBeforeRepair = false,
    Completer<void>? openingMaintenance,
    bool staleMapping = false,
    bool rejectMapping = false,
    bool replacedOnOpen = false,
    bool failRestart = false,
    bool revokeOnRestart = false,
    bool stoppedElsewhere = false,
    bool changedPreference = false,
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
    String? bootTarget;
    String? mapped = staleMapping || replacedOnOpen ? '示例' : null;
    var mappingRevision = 0;
    refuse = false;
    blocker = null;
    serviceStopRequests = 0;
    stopPlan = null;
    closeFailure = null;
    finishing = null;
    recoveryCalls.clear();
    saveStatus = 'saved';
    listStatus = 'ok';
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'maintenance') {
          calls.add({'action': method});
          await openingMaintenance?.future;
          return null;
        }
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
        if (action == 'repair' && damageBeforeRepair) {
          ubuntuReinstall = true;
          repairable = false;
          return {'error': 'Ubuntu 安装记录已变化', 'ubuntuReinstall': true};
        }
        if (action == 'discardStop' || action == 'confirmStop') {
          expect(args.keys, unorderedEquals(['id', 'action', 'ticket']));
          expect(args['ticket'], 'single-use');
          if (action == 'discardStop') return <String, dynamic>{};
          await finishing?.future;
          if (closeFailure != null) return {'error': closeFailure};
          stopped = true;
          blocker = null;
        }
        if (blocker != null && (action == 'stop' || action == 'sample')) {
          final reason = blocker == 'DSH' ? '本机 DSH 正在运行。' : '终端正在使用此环境。';
          return {
            'occupied': true,
            'blocker': blocker,
            'blockerText': reason,
            if (action == 'stop') 'error': reason,
            if (action == 'stop' && stopPlan != null) 'stopPlan': stopPlan,
          };
        }
        if (action == 'automatic') {
          if (refuse) return {'error': '请先关闭本机 Agent 和终端'};
          requested = null;
          engine = 'DIRECT';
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
        if (action == 'restart' && (failRestart || revokeOnRestart)) {
          stopped = true;
          if (revokeOnRestart) {
            root = 'REVOKED';
            engine = 'TAWCROOT';
          }
          return {
            'error': '重启未完成，环境已停止。请检查运行方式后再启动。',
            'stopped': stopped,
            'rootStatus': root,
          };
        }
        if (action == 'sample' && (stoppedElsewhere || changedPreference)) {
          if (stoppedElsewhere) stopped = true;
          if (changedPreference) requested = 'PROOT';
          return {
            'stopped': true,
            'active': engine,
            'rootStatus': root,
            'requested': requested,
          };
        }
        if (action == 'stop') stopped = true;
        if (action == 'start') stopped = false;
        if (action == 'boot') {
          boot = args['enabled'] as bool;
          if (!boot) bootTarget = null;
        }
        if (action == 'bootStart') {
          bootTarget = args['enabled'] == true ? args['value'] as String : null;
        }
        if (action == 'background') background = args['enabled'] as bool;
        if (action == 'projects') {
          mappingRevision++;
          if (replacedOnOpen) staleMapping = true;
          return {
            'mapped': mapped,
            'mappedExists': mapped != null && !staleMapping,
            'projects': [
              {'name': '示例', 'ticket': 'select-$mappingRevision'},
            ],
            'remove': 'remove-$mappingRevision',
          };
        }
        if (action == 'mount') {
          if (rejectMapping ||
              ![
                'select-$mappingRevision',
                'remove-$mappingRevision',
              ].contains(args['value'])) {
            return {'error': '项目已变化，请重新选择。'};
          }
          mapped = args['value'] == 'remove-$mappingRevision' ? null : '示例';
          staleMapping = false;
        }
        final options = [
          if (root == 'AVAILABLE') ...[
            if (full)
              {
                'id': 'DROIDSPACES',
                'label': 'DroidSpaces',
                'privileged': true,
                'available': true,
                'description': '容器命名空间已核验',
                'ms': 86,
              },
            {
              'id': 'CHROOT',
              'label': 'chroot',
              'privileged': true,
              'available': true,
              'ms': 61,
            },
            if (extraBackend) ...[
              // 刻意和面板的授权操作重名，验证点选后端不会执行其他动作。
              {
                'id': 'root',
                'label': '实测容器',
                'privileged': true,
                'available': true,
                'description': '由运行时提供的说明',
                'ms': 19,
              },
              {
                'id': 'BROKEN',
                'label': '不可用容器',
                'privileged': true,
                'available': false,
                'detail': '运行检查失败',
                'description': '该说明应被失败原因替代',
              },
            ],
          ],
          ...engines,
        ];
        return {
          'ready': ready,
          if (baseStatus != null) 'baseStatus': baseStatus,
          if (repairable != null) 'repairable': repairable,
          'ubuntuReinstall': ubuntuReinstall,
          'npmMissing': missingNpm,
          'clientOnly': clientOnly,
          'occupied': false,
          'stopped': stopped,
          'title': options.firstWhere((e) => e['id'] == engine)['label'],
          'engines': options,
          'active': unavailable ? null : engine,
          'requested': requested,
          'recommended': unavailable
              ? null
              : extraBackend && root == 'AVAILABLE'
              ? 'root'
              : 'DIRECT',
          'recommendationVerified': !fallback,
          'online': true,
          'verified': !unavailable,
          'hasChecks': true,
          'pty': 'PRoot',
          'ptyChecked': ptyCheck,
          if (root == 'AVAILABLE')
            'rootNamespaces': ['mnt', 'pid', 'uts', 'ipc', 'net'],
          if (engine == 'DROIDSPACES')
            'requiredNamespaces': ['mnt', 'pid', 'uts', 'ipc'],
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
          if (root == 'AVAILABLE' &&
              ['DROIDSPACES', 'CHROOT', 'root'].contains(engine))
            'activePrivateProc': full || privateProc,
          'cgroups': 'v2',
          'selinux': 'Enforcing',
          'kernel': '6.1',
          'boot': boot,
          'bootStart': bootTarget != null,
          'bootTarget': bootTarget,
          'canBootStart': ready && !stopped && !unavailable,
          if (boot)
            'bootResult': bootTarget == null
                ? 'tawcroot 检查通过'
                : 'tawcroot 已启动，按需运行',
          'background': background,
          'mapped': mapped,
          'mappedExists': mapped != null && !staleMapping,
        };
      },
    );
    chat.apply({
      'id': '',
      'agent': '',
      'baseReady': !ubuntuReinstall && !missingNpm,
      'agentReady': !ubuntuReinstall,
      'ubuntuIncomplete': ubuntuReinstall,
      'npmMissing': missingNpm,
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
    if (ubuntuReinstall) expect(find.text('Ubuntu 待修复'), findsOneWidget);
    await tap(t, '运行环境');
    expect(
      find.text(
        !ready
            ? (ubuntuReinstall
                  ? 'tawcroot · 需重装 Ubuntu'
                  : repairable == true
                  ? 'tawcroot · 待修复'
                  : 'tawcroot · 未安装')
            : unavailable
            ? 'tawcroot · 需重新检测'
            : fallback || staleMapping
            ? 'tawcroot · 待确认'
            : switch (baseStatus) {
                'VERIFIED' => 'tawcroot · 已就绪',
                'CHECKING' => 'tawcroot · 检查中',
                'FAILED' => 'tawcroot · 检查未通过',
                _ => 'tawcroot · 待检查',
              },
      ),
      findsOneWidget,
    );
    expect(find.text('高级与诊断'), findsOneWidget);
    expect(find.text('后台运行'), findsNothing);
  }

  for (final state in [true, false, null]) {
    testWidgets('终端检查与 Node 探测分别呈现 $state', (t) async {
      await show(t, ptyCheck: state);
      await tap(t, '高级与诊断');
      final expected = state == true
          ? '收发与窗口调整正常'
          : state == false
          ? '终端检查未通过'
          : '终端待检测';
      await t.scrollUntilVisible(
        find.textContaining(expected),
        280,
        scrollable: find.byType(Scrollable).last,
      );
      await t.pumpAndSettle();
      expect(find.textContaining(expected), findsOneWidget);
    });
  }

  for (final status in [null, 'PENDING', 'CHECKING', 'FAILED', 'VERIFIED']) {
    testWidgets('已装组件的完整检查状态单独显示 · $status', (t) async {
      await show(t, baseStatus: status);
      if (status != 'VERIFIED') {
        expect(find.textContaining('已就绪'), findsNothing);
      }
    });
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

  testWidgets('只从本机停止受阻提示确认，取消与返回均不关闭', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t, scale: 1.35);
    blocker = 'TERMINAL';
    stopPlan = batch;
    expect(find.text('结束占用并停止'), findsNothing);
    for (final back in [false, true]) {
      await tap(t, '停止');
      expect(find.text('查看终端'), findsOneWidget);
      await tap(t, '结束占用并停止');
      expect(find.textContaining('2 个终端、3 个本机助手会话'), findsOneWidget);
      expect(find.textContaining('前台和后台进程'), findsOneWidget);
      expect(find.textContaining('1 个正在回答'), findsOneWidget);
      expect(find.textContaining('未保存的工作可能丢失'), findsOneWidget);
      if (back) {
        await t.binding.handlePopRoute();
        await t.pumpAndSettle();
      } else {
        await tap(t, '取消');
      }
      expect(find.text('结束占用并停止'), findsNothing);
      expect(find.text('查看终端'), findsOneWidget);
    }
    expect(calls.where((r) => r['action'] == 'discardStop'), hasLength(2));
    expect(calls.where((r) => r['action'] == 'confirmStop'), isEmpty);
    expect(serviceStopRequests, 0);
  });

  testWidgets('确认仅传一次票据，等进程回收后才显示环境已停止', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t);
    blocker = 'CLIENTS';
    stopPlan = {...batch, 'terminals': 0};
    finishing = Completer<void>();
    await tap(t, '停止');
    await tap(t, '结束占用并停止');
    expect(find.textContaining('终端内'), findsNothing);
    await t.tap(find.text('确认停止'));
    await t.pump();
    await t.pump(const Duration(milliseconds: 500));
    expect(find.text('正在等待本机进程退出…'), findsOneWidget);
    expect(find.text('tawcroot · 已停止'), findsNothing);
    await t.pump(const Duration(seconds: 4));
    expect(calls.where((r) => r['action'] == 'confirmStop'), hasLength(1));
    finishing!.complete();
    await t.pumpAndSettle();
    expect(find.text('tawcroot · 已停止'), findsOneWidget);
    expect(calls.where((r) => r['action'] == 'read'), hasLength(1));
    expect(calls.where((r) => r['action'] == 'stop'), hasLength(1));
    expect(calls.where((r) => r['action'] == 'confirmStop'), hasLength(1));
    expect(serviceStopRequests, 0);
  });

  testWidgets('停止票据失效不会自动重试或沿用原票据', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t);
    blocker = 'TERMINAL';
    closeFailure = '占用或页面状态已变化。请重新查看本机任务。';
    stopPlan = batch;
    await tap(t, '停止');
    await tap(t, '结束占用并停止');
    await tap(t, '确认停止');
    await t.pump(const Duration(seconds: 7));
    await t.pumpAndSettle();
    expect(find.text(closeFailure!), findsOneWidget);
    expect(find.text('tawcroot · 已停止'), findsNothing);
    expect(find.text('结束占用并停止'), findsNothing);
    expect(calls.where((r) => r['action'] == 'stop'), hasLength(1));
    expect(calls.where((r) => r['action'] == 'confirmStop'), hasLength(1));
  });

  testWidgets('切到后台收回确认，返回后只保留单独管理入口', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t);
    blocker = 'TERMINAL';
    stopPlan = batch;
    await tap(t, '停止');
    await tap(t, '结束占用并停止');
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    await t.pump();
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await t.pumpAndSettle();
    expect(find.text('确认停止'), findsNothing);
    expect(find.text('结束占用并停止'), findsNothing);
    expect(find.text('查看终端'), findsOneWidget);
    expect(calls.where((r) => r['action'] == 'discardStop'), hasLength(1));
    expect(calls.where((r) => r['action'] == 'confirmStop'), isEmpty);
  });

  testWidgets('文件、服务、无效数量和远程环境均不提供批量停止', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t);
    for (final reason in [
      'FILES',
      'MAINTENANCE',
      'DSH',
      'CLIENTS',
      'TERMINAL',
    ]) {
      blocker = reason;
      stopPlan = switch (reason) {
        'CLIENTS' => {...batch, 'running': 4},
        'TERMINAL' => {...batch, 'terminals': 7},
        _ => batch,
      };
      await tap(t, '停止');
      expect(find.text('结束占用并停止'), findsNothing);
    }
    blocker = 'TERMINAL';
    stopPlan = batch;
    chat.apply({'remote': true});
    await t.pumpAndSettle();
    if (find.text('停止').evaluate().isNotEmpty) await tap(t, '停止');
    expect(find.text('结束占用并停止'), findsNothing);
    expect(calls.where((r) => r['action'] == 'confirmStop'), isEmpty);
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

  testWidgets('开机启动单独授权给当前免 Root 方式，关闭检查一并撤销', (t) async {
    await show(t);
    await tap(t, '高级与诊断');
    expect(find.text('开启开机检查后，可启动指定的免 Root 环境'), findsOneWidget);
    await tap(t, '开机检查环境');
    expect(calls.where((e) => e['action'] == 'bootStart'), isEmpty);
    expect(find.textContaining('启动 tawcroot 并检查开发工具'), findsOneWidget);
    await tap(t, '开机启动环境');
    final auth = calls.where((e) => e['action'] == 'bootStart').single;
    expect(auth['value'], 'TAWCROOT');
    expect(auth['enabled'], isTrue);
    expect(find.text('上次启动 · tawcroot 已启动，按需运行'), findsOneWidget);
    await tap(t, '开机检查环境');
    expect(find.text('开启开机检查后，可启动指定的免 Root 环境'), findsOneWidget);
    await tap(t, '开机检查环境');
    expect(find.textContaining('上次启动'), findsNothing);
    expect(
      calls.where((r) => ['root', 'start', 'automatic'].contains(r['action'])),
      isEmpty,
    );
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('已停机时不能新增开机启动授权', (t) async {
    await show(t, bootEnabled: true);
    await tap(t, '停止');
    await tap(t, '高级与诊断');
    expect(find.text('已手动停止，开机将跳过启动'), findsOneWidget);
    await tap(t, '开机启动环境');
    expect(calls.where((e) => e['action'] == 'bootStart'), isEmpty);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('选中的 Root 后端不会触发开机提权或替换为其他方式', (t) async {
    await show(t, bootEnabled: true, su: true, allow: true);
    await tap(t, '检测 Root 环境');
    await tap(t, '继续检测');
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, 'chroot');
    await tap(t, '高级与诊断');
    expect(find.text('请先选择已就绪的免 Root 方式'), findsOneWidget);
    await tap(t, '开机启动环境');
    expect(calls.where((e) => e['action'] == 'bootStart'), isEmpty);
    expect(calls.where((e) => e['action'] == 'root'), hasLength(1));
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('授权后修改运行方式不自动授权新后端，仍可撤销旧授权', (t) async {
    await show(t, bootEnabled: true);
    await tap(t, '高级与诊断');
    await tap(t, '开机启动环境');
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, '自动选择');
    expect(find.text('启动方式已变化，关闭后可重新选择'), findsOneWidget);
    await tap(t, '开机启动环境');
    final requests = calls.where((e) => e['action'] == 'bootStart');
    expect(requests.map((e) => e['value']), ['TAWCROOT', null]);
    expect(requests.last['enabled'], isFalse);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('取消开机启动不影响原本的检查开关', (t) async {
    await show(t, bootEnabled: true);
    await tap(t, '高级与诊断');
    await tap(t, '开机启动环境');
    await tap(t, '开机启动环境');
    final request = calls.where((e) => e['action'] == 'bootStart').last;
    expect(request['enabled'], isFalse);
    expect(request.containsKey('value'), isFalse);
    expect(find.text('上次检查 · tawcroot 检查通过'), findsOneWidget);
    expect(calls.where((e) => e['action'] == 'boot'), isEmpty);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('可固定当前方式，恢复自动选择会单独实测', (t) async {
    await show(t);
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, 'tawcroot');
    expect(
      calls.where((e) => e['action'] == 'select').single['value'],
      'TAWCROOT',
    );
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, '自动选择');
    expect(find.text('Direct · 已就绪'), findsOneWidget);
    expect(calls.where((e) => e['action'] == 'automatic'), hasLength(1));
    expect(calls.where((e) => e['action'] == 'root'), isEmpty);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('停用手选的 Root 后，自动改用免 Root 必须实测成功，不再次申请权限', (t) async {
    await show(t, su: true, allow: true);
    await tap(t, '检测 Root 环境');
    await tap(t, '继续检测');
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, 'chroot');
    await tap(t, '停用 Root 环境');
    refuse = true;
    await tap(t, '自动选择免 Root 方式');
    expect(find.text('tawcroot · 待确认'), findsOneWidget);
    expect(find.text('请先关闭本机 Agent 和终端'), findsOneWidget);
    refuse = false;
    await tap(t, '自动选择免 Root 方式');
    expect(find.text('Direct · 已就绪'), findsOneWidget);
    expect(find.text('自动选择免 Root 方式'), findsNothing);
    expect(calls.where((e) => e['action'] == 'automatic'), hasLength(2));
    expect(calls.where((e) => e['action'] == 'root'), hasLength(2));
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

  for (final missingNpm in [false, true]) {
    testWidgets('Ubuntu 安装记录损坏只前往组件维护，等待用户确认 · npm 缺失 $missingNpm', (t) async {
      await show(
        t,
        ready: false,
        repairable: false,
        ubuntuReinstall: true,
        missingNpm: missingNpm,
      );
      expect(find.text('检查并修复环境'), findsNothing);
      expect(find.text('确认修复'), findsNothing);
      expect(find.text('下载并安装'), findsNothing);
      expect(find.textContaining('npm 需要修复'), findsNothing);
      expect(find.textContaining('Ubuntu 内的软件和改动'), findsOneWidget);
      expect(calls.map((e) => e['action']), ['read']);
      await tap(t, '前往重装 Ubuntu');
      expect(calls.map((e) => e['action']), ['read', 'maintenance']);
      await t.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('等待原生组件页打开时，重复点击只导航一次', (t) async {
    final opening = Completer<void>();
    await show(
      t,
      ready: false,
      ubuntuReinstall: true,
      openingMaintenance: opening,
    );
    final entry = find.text('前往重装 Ubuntu');
    await t.tap(entry);
    await t.pump();
    await t.tap(entry);
    opening.complete();
    await t.pumpAndSettle();
    expect(calls.map((e) => e['action']), ['read', 'maintenance']);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('修复确认已过期时重新读取状态，不把旧确认当作重装同意', (t) async {
    await show(t, ready: false, repairable: true, damageBeforeRepair: true);
    await tap(t, '检查并修复环境');
    await tap(t, '确认修复');
    expect(calls.map((e) => e['action']), ['read', 'repair', 'read']);
    expect(find.text('检查并修复环境'), findsNothing);
    expect(find.text('前往重装 Ubuntu'), findsOneWidget);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('仅缺 npm 时可停止和恢复已有客户端，保留待修复并且不启动安装', (t) async {
    await show(
      t,
      ready: false,
      repairable: true,
      missingNpm: true,
      clientOnly: true,
    );
    expect(find.text('终端'), findsOneWidget);
    expect(find.text('重启'), findsNothing);
    await tap(t, '停止');
    expect(find.text('tawcroot · 已停止'), findsOneWidget);
    expect(find.text('终端'), findsNothing);
    expect(find.text('检查并修复环境'), findsOneWidget);
    await tap(t, '启动环境');
    expect(find.text('tawcroot · 待修复'), findsOneWidget);
    expect(find.text('tawcroot · 已就绪'), findsNothing);
    expect(find.text('终端'), findsOneWidget);
    expect(find.text('检查并修复环境'), findsOneWidget);
    expect(
      calls.map((e) => e['action']).where((s) => s != 'read' && s != 'sample'),
      ['stop', 'start'],
    );
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('只有 npm 缺失提示但未核实客户端时保留修复入口', (t) async {
    await show(t, ready: false, repairable: true, missingNpm: true);
    expect(find.text('检查并修复环境'), findsOneWidget);
    expect(find.text('启动环境'), findsNothing);
    expect(find.text('停止'), findsNothing);
    expect(find.text('终端'), findsNothing);
    await t.pumpWidget(const SizedBox.shrink());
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
      expect(find.text('前往重装 Ubuntu'), findsNothing);
      expect(calls.where((e) => e['action'] == 'repair'), isEmpty);
      await t.pumpWidget(const SizedBox.shrink());
    });
  }

  testWidgets('重启中途失败保留错误并立即允许启动已停止的环境', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t, failRestart: true);
    await tap(t, '重启');
    expect(find.text('tawcroot · 已停止'), findsOneWidget);
    expect(find.text('启动环境'), findsOneWidget);
    expect(find.text('重启'), findsNothing);
    expect(find.textContaining('重启未完成'), findsOneWidget);
    await t.pump(const Duration(seconds: 4));
    await t.pumpAndSettle();
    expect(find.textContaining('重启未完成'), findsOneWidget);
    expect(calls.where((e) => e['action'] == 'read'), hasLength(1));
    await tap(t, '启动环境');
    expect(find.text('tawcroot · 已就绪'), findsOneWidget);
    expect(find.textContaining('重启未完成'), findsNothing);
    expect(calls.where((e) => e['action'] == 'root'), isEmpty);
    expect(calls.where((e) => e['action'] == 'restart'), hasLength(1));
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('重启时撤销 Root 同步更新候选，不自动授权或切换', (t) async {
    await show(t, su: true, allow: true, revokeOnRestart: true);
    await tap(t, '检测 Root 环境');
    await tap(t, '继续检测');
    await tap(t, 'tawcroot · 已就绪');
    await tap(t, 'chroot');
    await tap(t, '重启');
    expect(find.text('tawcroot · 已停止'), findsOneWidget);
    expect(find.text('自动选择免 Root 方式'), findsOneWidget);
    expect(find.text('启动环境'), findsNothing);
    expect(find.text('停用 Root 环境'), findsNothing);
    expect(find.textContaining('重启未完成'), findsOneWidget);
    expect(calls.where((e) => e['action'] == 'root'), hasLength(1));
    expect(calls.where((e) => e['action'] == 'automatic'), isEmpty);
    expect(calls.where((e) => e['action'] == 'read').last['enabled'], isNull);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('其他页面停止了环境，同一运行方式的定时采样更新启停状态', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t, stoppedElsewhere: true);
    expect(find.text('tawcroot · 已就绪'), findsOneWidget);
    await t.pump(const Duration(seconds: 4));
    await t.pumpAndSettle();
    expect(find.text('tawcroot · 已停止'), findsOneWidget);
    expect(find.text('启动环境'), findsOneWidget);
    expect(find.text('重启'), findsNothing);
    expect(calls.where((e) => e['action'] == 'stop'), isEmpty);
    expect(calls.where((e) => e['action'] == 'read'), hasLength(1));
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('当前方式不变但手选失效，重新读取列表并等待用户确认', (t) async {
    t.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await show(t, changedPreference: true);
    await t.pump(const Duration(seconds: 4));
    await t.pumpAndSettle();
    expect(find.text('tawcroot · 待确认'), findsOneWidget);
    expect(find.text('自动选择免 Root 方式'), findsOneWidget);
    expect(find.text('重启'), findsNothing);
    expect(calls.where((e) => e['action'] == 'read'), hasLength(2));
    expect(calls.where((e) => e['action'] == 'automatic'), isEmpty);
    await t.pumpWidget(const SizedBox.shrink());
  });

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

  testWidgets('新后端的说明、可用状态和推荐来自本次探测', (t) async {
    await show(t, su: true, allow: true, full: true, extraBackend: true);
    expect(find.textContaining('实测容器'), findsNothing);
    await tap(t, '检测 Root 环境');
    await tap(t, '继续检测');
    expect(find.text('本次已授权 · DroidSpaces · chroot · 实测容器'), findsOneWidget);
    expect(find.textContaining('推荐 实测容器'), findsOneWidget);
    expect(find.textContaining('不可用容器'), findsNothing);
    await tap(t, 'tawcroot · 已就绪');
    expect(find.text('容器命名空间已核验 · 自检 86 ms'), findsOneWidget);
    expect(find.text('由运行时提供的说明 · 自检 19 ms'), findsOneWidget);
    expect(find.text('运行检查失败'), findsOneWidget);
    expect(find.textContaining('该说明应被失败原因替代'), findsNothing);
    await tap(t, '实测容器 · 推荐');
    expect(calls.where((e) => e['action'] == 'root'), hasLength(1));
    expect(calls.where((e) => e['action'] == 'select').single['value'], 'root');
    expect(find.text('实测容器 · 已就绪'), findsOneWidget);
    await tap(t, '高级与诊断');
    expect(find.text('已验证独立 PID 和私有 /proc'), findsOneWidget);
    await tap(t, '停用 Root 环境');
    expect(find.text('进程目录'), findsNothing);
    expect(find.textContaining('实测容器'), findsNothing);
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox.shrink());
  });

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

  testWidgets('列表打开时重新核对，刚被替换的同名项目不能沿用三秒前的勾选', (t) async {
    await show(t, replacedOnOpen: true);
    expect(find.text('示例 → /mnt/project'), findsOneWidget);
    await tap(t, '项目映射');
    expect(find.textContaining('同名目录'), findsOneWidget);
    await tap(t, '取消映射');
    expect(
      calls.where((e) => e['action'] == 'mount').single['value'],
      'remove-1',
    );
    expect(find.text('项目目录 · /workspaces'), findsOneWidget);
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('同名目录替换后旧项目不能打勾，选择与取消都只传本次凭据', (t) async {
    await show(t, staleMapping: true, scale: 1.3);
    expect(find.textContaining('已失效'), findsOneWidget);
    await tap(t, '项目映射');
    expect(find.textContaining('同名目录'), findsOneWidget);
    await tap(t, '示例');
    expect(find.text('示例 → /mnt/project'), findsOneWidget);
    await tap(t, '项目映射');
    await tap(t, '取消映射');
    expect(find.text('项目目录 · /workspaces'), findsOneWidget);
    expect(calls.where((e) => e['action'] == 'mount').map((e) => e['value']), [
      'select-1',
      'remove-2',
    ]);
    expect(t.takeException(), isNull);
    await t.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('过期项目凭据只拒绝一次，保留原映射提示，不自动发送名称', (t) async {
    await show(t, staleMapping: true, rejectMapping: true);
    await tap(t, '项目映射');
    await tap(t, '示例');
    expect(find.textContaining('项目已变化'), findsOneWidget);
    expect(find.textContaining('已失效'), findsOneWidget);
    expect(
      calls.where((e) => e['action'] == 'mount').single['value'],
      'select-1',
    );
    expect(t.takeException(), isNull);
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
