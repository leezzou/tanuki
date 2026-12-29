import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<Wire> profiles;
  late List<(String, Wire)> calls;
  const title = '模型详情';
  const fast = 'vendor/flash';
  const pro = 'vendor/pro';
  const initial = {'id': '', 'agentScope': 'local', 'channelRevision': 1};
  const identity = {
    'scope': 'local',
    'profileId': 'entry',
    'revision': 'route-2',
    'editRevision': 'edit-3',
  };
  Wire profile({bool login = false}) => {
    'id': 'entry',
    'revision': 'route-2',
    'editRevision': 'edit-3',
    'name': login ? '个人账号' : '研发渠道',
    'provider': login ? 'deepseek-login' : 'deepseek',
    'account': login,
    'signedIn': login,
    'hasKey': !login,
    'enabled': true,
    'available': true,
    'shared': true,
    'models': [fast, pro],
    'modelNames': {fast: 'Flash', pro: 'Pro'},
    'model': fast,
    'agents': <String>[],
    'visible': <String>[],
    'modelSpecAvailable': true,
    'usageAvailable': true,
  };

  Wire response(Wire args, {int? cap, String version = 'spec-1'}) => {
    'v': 1,
    for (final key in [...identity.keys, 'modelId']) key: args[key],
    'specRevision': version,
    'facts': {
      'context': {'value': 65536, 'source': 'catalog'},
      'outputLimit': {'value': 8192, 'source': 'catalog'},
      'tools': {'value': true, 'source': 'gateway'},
      'imageInput': {'value': false, 'source': 'catalog'},
      'efforts': {
        'value': ['none', 'high'],
        'source': 'gateway',
      },
    },
    'settings': {if (cap != null) 'outputCap': cap},
    'effective': {
      'appliesTo': 'managedLocalCli',
      'outputCapLimit': 8192,
      if (cap != null) 'outputCap': cap,
    },
  };

  Future<void> click(
    WidgetTester t,
    Finder finder, {
    bool pending = false,
  }) async {
    expect(finder, findsWidgets);
    await t.ensureVisible(finder.last);
    await t.pumpAndSettle();
    await t.tap(finder.last);
    if (pending) {
      await t.pump();
      await t.pump(const Duration(milliseconds: 430));
    } else {
      await t.pumpAndSettle();
    }
  }

  Future<void> mount(
    WidgetTester t, {
    bool login = false,
    Wire overrides = const {},
    Wire? second,
    Wire state = const {},
    double scale = 1,
    Future<Object?> Function(String, Wire)? handler,
  }) async {
    t.view.physicalSize = const Size(368, 768);
    t.view.devicePixelRatio = 1;
    addTearDown(t.view.reset);
    calls = [];
    profiles = [
      {...profile(login: login), ...overrides},
      if (second != null) second,
    ];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add((method, args));
        if (method == 'hubProfiles') {
          return {
            'profiles': profiles,
            'accessClients': ['CODEX', 'CLAUDE'],
            'compatible': {
              'deepseek': ['CODEX', 'CLAUDE'],
              'deepseek-login': ['CODEX', 'CLAUDE'],
            },
          };
        }
        if (handler != null) return handler(method, args);
        if (method == 'hubModelSpec') return response(args);
        throw StateError('不应调用 $method');
      },
    );
    chat.apply({...initial, ...state});
    await t.pumpWidget(
      MaterialApp(
        navigatorKey: chat.navigator,
        builder: (context, child) => MediaQuery.withClampedTextScaling(
          minScaleFactor: scale,
          maxScaleFactor: scale,
          child: child!,
        ),
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () => showAccounts(context, chat),
              child: const Text('打开账号'),
            ),
          ),
        ),
      ),
    );
    await click(t, find.text('打开账号'));
    if (login) await click(t, find.text('账号登录'));
  }

  Future<void> menu(WidgetTester t, {bool login = false}) =>
      click(t, find.byTooltip(login ? '管理 DeepSeek 账号' : '渠道操作'));
  Future<void> open(
    WidgetTester t, {
    bool login = false,
    String model = pro,
    bool pending = false,
  }) async {
    await menu(t, login: login);
    await click(t, find.text(title));
    expect(calls.map((c) => c.$1), ['hubProfiles']);
    await click(t, find.text(model), pending: pending);
  }

  Future<void> change(WidgetTester t, String text) async {
    final field = find.byKey(const ValueKey('model-cap'));
    await t.ensureVisible(field);
    await t.enterText(field, text);
    await t.pumpAndSettle();
  }

  testWidgets('从已保存的渠道模型列表读取，单独设置和还原均使用最新修订，不改默认和助手分配', (t) async {
    var revision = 1;
    await mount(
      t,
      handler: (method, args) async {
        if (method == 'hubModelSpec') return response(args);
        return response(
          args,
          cap: args['patch']['outputCap'] as int?,
          version: 'spec-${++revision}',
        );
      },
    );
    await open(t);
    final read = {'id': '', ...identity, 'modelId': pro, 'v': 1};
    expect(calls.last.$1, 'hubModelSpec');
    expect(calls.last.$2, read);
    expect(find.text('Pro'), findsWidgets);
    expect(find.text(pro), findsWidgets);
    expect(find.text('65,536 Token'), findsOneWidget);
    expect(find.text('供应商目录'), findsWidgets);
    expect(find.text('网关声明'), findsWidgets);
    expect(find.text('未知'), findsWidgets);
    expect(find.text('不支持'), findsWidgets);
    await change(t, '4096');
    await click(t, find.text('保存上限'));
    expect(calls.last.$1, 'hubSetModelSpec');
    expect(calls.last.$2, {
      ...read,
      'specRevision': 'spec-1',
      'patch': {'outputCap': 4096},
    });
    expect(find.textContaining('4,096 Token'), findsWidgets);
    await click(t, find.text('恢复默认'));
    expect(calls.last.$2, {
      ...read,
      'specRevision': 'spec-2',
      'patch': {'outputCap': null},
    });
    expect(calls.map((c) => c.$1), [
      'hubProfiles',
      'hubModelSpec',
      'hubSetModelSpec',
      'hubSetModelSpec',
    ]);
    expect(find.textContaining('跟随助手'), findsWidgets);
    expect(profiles.single['model'], fast);
    expect(profiles.single['agents'], isEmpty);
    expect(t.takeException(), isNull);
  });

  testWidgets('未安装任何助手时独立账号也能查看，320dp 大字体与键盘可操作，越界不写入', (t) async {
    await mount(t, login: true, scale: 1.45);
    t.view.physicalSize = const Size(320, 610);
    await t.pumpAndSettle();
    await open(t, login: true, model: fast);
    t.view.viewInsets = const FakeViewPadding(bottom: 220);
    for (final invalid in [
      '0',
      '-2',
      '3.5',
      '1e2',
      '8193',
      '9999999999999999999999999999',
    ]) {
      await change(t, invalid);
      final button = t.widget<FilledButton>(
        find.widgetWithText(FilledButton, '保存上限'),
      );
      expect(button.onPressed, isNull);
      expect(t.takeException(), isNull);
    }
    expect(calls.map((c) => c.$1), ['hubProfiles', 'hubModelSpec']);
    expect(calls.last.$2['modelId'], fast);
  });

  for (final (label, row, state) in <(String, Wire, Wire)>[
    ('宿主未声明', {'modelSpecAvailable': false}, {}),
    ('无完整保存标识', {'editRevision': ''}, {}),
    ('无模型列表', {'models': <String>[]}, {}),
    ('无本机作用域', {}, {'agentScope': ''}),
  ]) {
    testWidgets('$label 时不开放逐模型读写', (t) async {
      await mount(t, overrides: row, state: state);
      await menu(t);
      expect(find.text(title), findsNothing);
      expect(calls.map((c) => c.$1), ['hubProfiles']);
    });
  }

  testWidgets('渠道的模型列表可查看单个已保存模型，不修改可见范围或重新拉取目录', (t) async {
    await mount(
      t,
      overrides: {
        'models': [pro],
        'model': pro,
        'enabled': false,
      },
    );
    await click(t, find.text('研发渠道'));
    expect(find.text('可见范围'), findsWidgets);
    await click(t, find.text(title));
    expect(calls.map((c) => c.$1), ['hubProfiles', 'hubModelSpec']);
    expect(calls.last.$2, {'id': '', ...identity, 'modelId': pro, 'v': 1});
    expect(find.text('Pro'), findsOneWidget);
    expect(t.takeException(), isNull);
  });

  testWidgets('切换详情后旧模型读数迟到也不能覆盖当前上限，同名显示保留完整 ID', (t) async {
    final first = Completer<Object?>();
    await mount(
      t,
      overrides: {
        'modelNames': {fast: '同名', pro: '同名'},
      },
      handler: (method, args) async =>
          args['modelId'] == fast ? first.future : response(args, cap: 512),
    );
    await open(t, model: fast, pending: true);
    final old = calls.last.$2;
    await t.tap(find.text(fast));
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    await t.tap(find.text(pro));
    await t.pumpAndSettle();
    expect(find.textContaining('512 Token'), findsOneWidget);
    first.complete(response(old, cap: 4096));
    await t.pumpAndSettle();
    expect(find.textContaining('4,096 Token'), findsNothing);
    expect(find.textContaining('512 Token'), findsOneWidget);
    expect(calls.skip(1).map((c) => c.$2['modelId']), [fast, pro]);
  });

  testWidgets('缩小可执行上限时保留用户值并明确实际限制，保护值不伪装成模型目录', (t) async {
    await mount(
      t,
      handler: (method, args) async => {
        ...response(args, cap: 4096),
        'facts': {
          'imageInput': {'value': 'yes', 'source': 'gateway'},
          'efforts': {
            'value': ['private-tag'],
            'source': 'catalog',
          },
          'tools': {'value': true, 'source': 'unexpected'},
        },
        'effective': {
          'outputCapLimit': 1024,
          'outputCap': 1024,
          'appliesTo': 'managedLocalCli',
        },
      },
    );
    await open(t);
    expect(find.textContaining('1,024 Token'), findsOneWidget);
    expect(
      t
          .widget<TextField>(find.byKey(const ValueKey('model-cap')))
          .controller!
          .text,
      '4096',
    );
    expect(find.textContaining('private-tag'), findsNothing);
    expect(find.text('供应商目录'), findsNothing);
    expect(find.text('网关声明'), findsNothing);
    expect(find.text('未知'), findsWidgets);
    await change(t, '1025');
    expect(find.textContaining('1 至 1,024'), findsWidgets);
    expect(
      t
          .widget<FilledButton>(find.widgetWithText(FilledButton, '保存上限'))
          .onPressed,
      isNull,
    );
  });

  for (final (reason, changeFrame) in <(String, Wire)>[
    ('切换设备', {'remote': true, 'host': '电脑', 'agentScope': 'pc'}),
    ('换到另一对话', {'id': 'new-session'}),
    ('切换当前模型', {'currentModel': 'different'}),
    ('目录撤销', {'channelRevision': 2}),
  ]) {
    testWidgets('$reason 后旧页和旧按钮无法写入，也无法由切回设备恢复', (t) async {
      await mount(t);
      await open(t);
      await change(t, '1000');
      final callback = t
          .widget<FilledButton>(find.widgetWithText(FilledButton, '保存上限'))
          .onPressed!;
      if (changeFrame['channelRevision'] == 2) profiles = [];
      chat.apply({...initial, ...changeFrame});
      chat.apply(initial);
      await t.pumpAndSettle();
      callback();
      await t.pumpAndSettle();
      // 切回空会话时聊天导航会主动关闭全部详情。
      if (changeFrame.containsKey('id')) {
        expect(find.text('打开账号'), findsOneWidget);
      } else {
        expect(find.textContaining('请返回后重新打开'), findsOneWidget);
      }
      expect(find.text(pro), findsNothing);
      expect(calls.where((c) => c.$1 == 'hubSetModelSpec'), isEmpty);
    });
  }

  testWidgets('应用切后台后使旧表单失效，回前台不自动重读或保存', (t) async {
    await mount(t);
    await open(t);
    await change(t, '2048');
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
    expect(find.text('保存上限'), findsNothing);
    expect(calls.map((c) => c.$1), ['hubProfiles', 'hubModelSpec']);
  });

  testWidgets('写入不重复，提交后退出再打开另一个模型时忽略旧回执', (t) async {
    final saved = Completer<Object?>();
    await mount(
      t,
      handler: (method, args) async =>
          method == 'hubModelSpec' ? response(args) : saved.future,
    );
    await open(t);
    await change(t, '500');
    final action = t
        .widget<FilledButton>(find.widgetWithText(FilledButton, '保存上限'))
        .onPressed!;
    action();
    action();
    await t.pumpAndSettle();
    final previous = calls.last.$2;
    expect(calls.where((c) => c.$1 == 'hubSetModelSpec'), hasLength(1));
    await t.pageBack();
    await t.pumpAndSettle();
    await menu(t);
    await click(t, find.text(title));
    await click(t, find.text(fast));
    saved.complete(response(previous, version: 'v2', cap: 500));
    await t.pumpAndSettle();
    expect(find.textContaining('500 Token'), findsNothing);
    expect(find.text(fast), findsWidgets);
    expect(t.takeException(), isNull);
  });

  testWidgets('响应渠道不符和修改冲突时不展示原始错误，不重放保存，可重新读取', (t) async {
    var reads = 0;
    await mount(
      t,
      handler: (method, args) async {
        if (method == 'hubSetModelSpec')
          throw PlatformException(
            code: 'changed',
            message: 'sensitive-fixture',
          );
        if (++reads == 1)
          return {...response(args, cap: 600), 'profileId': 'other'};
        return response(args);
      },
    );
    await open(t);
    expect(find.textContaining('600 Token'), findsNothing);
    expect(find.text('保存上限'), findsNothing);
    await click(t, find.text('点此重新读取'));
    await change(t, '101');
    await click(t, find.text('保存上限'));
    expect(find.textContaining('sensitive-fixture'), findsNothing);
    expect(find.text('保存上限'), findsNothing);
    await click(t, find.text('点此重新读取'));
    expect(find.text('保存上限'), findsWidgets);
    expect(reads, 3);
    expect(calls.where((c) => c.$1 == 'hubSetModelSpec'), hasLength(1));
  });

  testWidgets('两个渠道保存同名模型时逐模型限制只发给点选的渠道', (t) async {
    await mount(
      t,
      second: {
        ...profile(),
        'name': '第二渠道',
        'id': 'second',
        'revision': 'second-route',
        'editRevision': 'second-edit',
      },
      handler: (method, args) async => response(
        args,
        cap: method == 'hubModelSpec' ? null : 1,
        version: method == 'hubModelSpec' ? 'first' : 'saved',
      ),
    );
    await open(t);
    await change(t, '1');
    await click(t, find.text('保存上限'));
    for (final (_, data) in calls.skip(1)) {
      expect(data['profileId'], 'second');
      expect(data['revision'], 'second-route');
      expect(data['editRevision'], 'second-edit');
      expect(data['modelId'], pro);
    }
    expect(calls.last.$2['patch'], {'outputCap': 1});
    expect(find.textContaining('已保存'), findsWidgets);
  });

  testWidgets('大目录仅筛选本机已保存的完整 ID，不额外查询其他模型', (t) async {
    final ids = [for (var i = 0; i < 40; i++) 'vendor/saved-${100 + i}'];
    await mount(t, overrides: {'models': ids, 'model': ids.first});
    await menu(t);
    await click(t, find.text(title));
    await t.enterText(find.byType(TextField).last, 'saved-139');
    await t.pumpAndSettle();
    expect(calls, hasLength(1));
    await click(t, find.text(ids.last));
    expect(calls, hasLength(2));
    expect(calls.last.$2, {'id': '', ...identity, 'modelId': ids.last, 'v': 1});
  });

  testWidgets('渠道变更时旧菜单不能查询替换后的同名模型', (t) async {
    await mount(t);
    await menu(t);
    final action = t
        .widget<PopupMenuItem<String>>(
          find.widgetWithText(PopupMenuItem<String>, title),
        )
        .onTap!;
    profiles = [
      {...profile(), 'revision': 'replacement'},
    ];
    chat.apply({...initial, 'channelRevision': 2});
    await t.pumpAndSettle();
    chat.navigator.currentState!.pop();
    await t.pumpAndSettle();
    action();
    await t.pumpAndSettle();
    expect(find.text(pro), findsNothing);
    expect(calls.map((c) => c.$1), everyElement('hubProfiles'));
  });
}
