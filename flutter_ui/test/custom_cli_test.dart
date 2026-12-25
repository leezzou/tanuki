// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<(String, Wire)> calls;
  late Wire state;
  late String? importError;
  late Wire? chosen;
  bool denied = false;
  const body = "print('只来自本机预览')";

  Future<void> open(
    WidgetTester tester, {
    bool remote = false,
    bool parallel = false,
    bool narrow = false,
    bool installed = false,
    bool path = false,
    bool preparing = false,
    bool bound = false,
  }) async {
    calls = [];
    denied = false;
    importError = null;
    chosen = null;
    state = {
      'enabled': true,
      'installed': installed,
      'revision': installed ? 'r1' : 'path',
      if (installed) 'name': 'hello.py',
      if (installed) 'kind': 'python',
      if (installed) 'bytes': 27,
      if (installed) 'sha256': 'b' * 64,
    };
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubLaunchOptions')
          return {
            'profiles': [
              if (bound)
                {
                  'name': '共享模型',
                  'id': 'synthetic',
                  'revision': 'paid1',
                  'provider': 'openai',
                  'shared': true,
                  'model': 'm1',
                  'models': ['m1', 'm2'],
                  'visible': ['CUSTOM'],
                  'agents': ['CUSTOM'],
                  'modelAccess': {
                    'CUSTOM': ['m1'],
                  },
                },
            ],
            'customCli': state,
            'compatible': {
              'openai': ['CUSTOM'],
            },
          };
        if (method == 'agentInventory') return null;
        calls.add((method, args));
        if (method != 'hubCustomCli') return null;
        expectSync(args['scope'], 'phone');
        expectSync(args['id'], 'local');
        expectSync(args.containsKey('body'), isFalse);
        switch (args['op']) {
          case 'state':
            return state;
          case 'projects':
            return {
              'projects': ['Demo'],
            };
          case 'list':
            if (denied) return {'error': '项目已变化'};
            expectSync(args['project'], 'Demo');
            return {
              'entries': [
                if (args['path'] == '')
                  {'name': 'bin', 'folder': true}
                else
                  {'name': 'hello.py', 'folder': false},
              ],
            };
          case 'preview':
            expectSync(args['path'], 'bin/hello.py');
            return {
              'name': 'hello.py',
              'kind': 'python',
              'bytes': 27,
              'body': body,
              'sha256': 'a' * 64,
              'ticket': 'one-use',
            };
          case 'discard':
            expectSync(args['ticket'], 'one-use');
            return {};
          case 'import':
            expectSync(args.keys.toSet(), {
              'op',
              'id',
              'scope',
              'revision',
              'ticket',
            });
            expectSync(args['ticket'], 'one-use');
            if (importError != null) return {'error': importError};
            state = {
              ...state,
              'name': 'hello.py',
              'kind': 'python',
              'bytes': 27,
              'sha256': 'a' * 64,
              'enabled': true,
              'installed': true,
              'revision': 'r2',
            };
            return state;
          case 'disable':
            return state = {...state, 'enabled': false, 'revision': 'r3'};
          case 'enable':
            return state = {...state, 'enabled': true, 'revision': 'r4'};
          case 'remove':
            return state = {
              'enabled': false,
              'installed': false,
              'revision': 'r5',
            };
        }
        fail('unexpected operation');
      },
    );
    chat.apply({
      'id': 'local',
      'host': remote ? '电脑' : '本机',
      'agentReady': true,
      'agentScope': 'phone',
      'remote': remote,
      'sshOnly': remote,
      'agentSetup': [
        {'program': 'CUSTOM', 'state': path ? 'AVAILABLE' : 'MISSING'},
      ],
    });
    if (narrow) {
      tester.view.physicalSize = const Size(320, 660);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
    }
    await tester.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        builder: (context, child) => MediaQuery(
          data: MediaQuery.of(
            context,
          ).copyWith(textScaler: TextScaler.linear(narrow ? 1.35 : 1)),
          child: child!,
        ),
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () => chooseAgent(
                context,
                chat,
                forParallel: parallel,
                onPrepared: preparing
                    ? (program, revision) =>
                          chosen = {'program': program, 'revision': revision}
                    : null,
              ),
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
    expect(calls, isEmpty);
  }

  Future<void> tap(WidgetTester tester, Finder target) async {
    expect(target, findsOneWidget);
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> preview(WidgetTester tester) async {
    await tap(tester, find.byTooltip('管理自定义 CLI'));
    await tap(tester, find.text('从项目导入'));
    for (final label in ['Demo', 'bin', 'hello.py']) {
      await tap(tester, find.text(label));
    }
    expect(find.text(body), findsNothing);
    expect(find.text('a' * 64), findsOneWidget);
    expect(find.textContaining('27 字节'), findsOneWidget);
    expect(
      tester
          .widget<FilledButton>(find.widgetWithText(FilledButton, '确认导入'))
          .onPressed,
      isNull,
    );
  }

  testWidgets('本机单文件预览需主动确认。导入后仍需亲自启动，传递受审阅的版本', (tester) async {
    await open(tester, narrow: true);
    await preview(tester);
    await tap(tester, find.text('查看完整脚本'));
    expect(find.text(body), findsOneWidget);
    await tap(tester, find.text('我信任这份脚本'));
    await tap(tester, find.text('确认导入'));
    expect(calls.where((pair) => pair.$2['op'] == 'import'), hasLength(1));
    expect(calls.any((pair) => pair.$1 == 'agent'), isFalse);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tap(tester, find.text('自定义 CLI'));
    expect(calls.last, isA<(String, Wire)>());
    expect(calls.last.$1, 'agent');
    expect(calls.last.$2, {
      'id': 'local',
      'scope': 'phone',
      'program': 'CUSTOM',
      'customRevision': 'r2',
      'useDefault': true,
    });
    expect(tester.takeException(), isNull);
  });

  testWidgets('文件被替换后无法重复使用确认票据，切换主机不再允许导入', (tester) async {
    await open(tester);
    await preview(tester);
    importError = '文件已变化';
    await tap(tester, find.text('我信任这份脚本'));
    await tap(tester, find.text('确认导入'));
    expect(find.textContaining('文件已变化'), findsOneWidget);
    expect(find.text('确认导入'), findsNothing);
    chat.apply({'agentScope': 'new'});
    await tester.pumpAndSettle();
    expect(find.textContaining('已切换'), findsWidgets);
    expect(find.text('确认导入'), findsNothing);
    expect(calls.where((pair) => pair.$2['op'] == 'import'), hasLength(1));
  });

  testWidgets('停用与移除保留历史，打开 PATH 需显式选择，不能把存在旧命令当成授权', (tester) async {
    await open(tester, installed: true, path: true);
    await tap(tester, find.byTooltip('管理自定义 CLI'));
    await tap(tester, find.text('停用'));
    await tap(tester, find.text('确认停用'));
    expect(state['enabled'], isFalse);
    await tap(tester, find.text('移除副本'));
    await tap(tester, find.text('取消'));
    expect(state['installed'], isTrue);
    await tap(tester, find.text('移除副本'));
    await tap(tester, find.text('确认移除'));
    expect(state['installed'], isFalse);
    expect(state['enabled'], isFalse);
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tap(tester, find.text('自定义 CLI'));
    expect(calls.any((pair) => pair.$1 == 'agent'), isFalse);
    await tap(tester, find.text('启用 PATH 命令'));
    await tap(tester, find.text('确认启用'));
    expect(calls.last.$2['op'], 'enable');
    expect(calls.last.$2['revision'], 'r5');
  });
  testWidgets('首次准备和并行协作都带脚本版本，不自动启动', (tester) async {
    await open(tester, installed: true, preparing: true);
    await tap(tester, find.text('自定义 CLI'));
    expect(chosen, {'program': 'CUSTOM', 'revision': 'r1'});
    expect(calls, isEmpty);
    await open(tester, installed: true, parallel: true);
    await tap(tester, find.text('自定义 CLI'));
    expect(calls.single.$1, 'parallelAdd');
    expect(calls.single.$2['customRevision'], 'r1');
  });
  testWidgets('SSH 连接保留远端检测，不展示或读取手机脚本', (tester) async {
    await open(tester, remote: true);
    expect(find.byTooltip('管理自定义 CLI'), findsNothing);
    await tap(tester, find.byTooltip('检测 自定义 CLI'));
    expect(calls.single.$1, 'checkAgent');
    expect(calls.single.$2['program'], 'CUSTOM');
  });

  testWidgets('重新导入会更换身份。渠道与脚本各自带当前版本，窄屏也能切换模型', (tester) async {
    await open(tester, installed: true, bound: true, narrow: true);
    expect(find.text('hello.py'), findsOneWidget);
    expect(find.textContaining('共享模型'), findsOneWidget);
    await tap(tester, find.byTooltip('管理自定义 CLI'));
    await tap(tester, find.text('更新或更换脚本'));
    for (final label in ['Demo', 'bin', 'hello.py']) {
      await tap(tester, find.text(label));
    }
    expect(find.textContaining('新建对话'), findsOneWidget);
    await tap(tester, find.text('我信任这份脚本'));
    await tap(tester, find.text('确认更换'));
    expect(calls.last.$2['revision'], 'r1');
    await tester.pageBack();
    await tester.pumpAndSettle();
    await tap(tester, find.byTooltip('切换 自定义 CLI 模型'));
    expect(find.text('m2'), findsNothing);
    await tap(tester, find.text('m1'));
    expect(calls.last.$1, 'agent');
    expect(calls.last.$2, {
      'id': 'local',
      'scope': 'phone',
      'program': 'CUSTOM',
      'customRevision': 'r2',
      'profileId': 'synthetic',
      'revision': 'paid1',
      'model': 'm1',
    });
    expect(tester.takeException(), isNull);
  });

  testWidgets('上级目录已失效时系统返回键仍可回到管理页', (tester) async {
    await open(tester);
    await preview(tester);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(calls.last.$2['op'], 'discard');
    denied = true;
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(find.text('从项目导入'), findsOneWidget);
    expect(calls.any((entry) => entry.$2['op'] == 'import'), isFalse);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(find.byTooltip('管理自定义 CLI'), findsOneWidget);
  });
}
