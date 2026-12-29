import 'dart:async';

// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<String> calls;
  late Map saved;
  Finder input(String label) => find.byWidgetPredicate(
    (w) => w is TextField && w.decoration?.labelText == label,
  );
  Future<void> tap(WidgetTester tester, Finder target) async {
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  Future<void> open(
    WidgetTester tester, {
    bool offline = false,
    Object? Function(String, Wire)? catalog,
    Wire? profile,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(350, 690);
    addTearDown(tester.view.reset);
    calls = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'hubSave') saved = args['profile'] as Map;
        if (method == 'hubProfiles')
          return {
            'profiles': [?profile],
            if (profile != null) 'accessClients': ['CODEX', 'QWEN'],
            'compatible': {
              'openai': ['QWEN', 'CODEX'],
              'magpie': ['QWEN', 'CODEX'],
            },
            'defaults': {'openai': 'https://example.invalid/v1'},
          };
        if (method == 'hubModels' && offline)
          throw PlatformException(code: 'offline');
        if (catalog != null &&
            (method == 'hubModels' || method == 'hubCancelModels')) {
          return catalog(method, args);
        }
        if (method == 'hubModels')
          return List.generate(9, (i) => 'demo/model-$i');
        return null;
      },
    );
    chat.apply({'id': 's', 'online': true});
    await tester.pumpWidget(DouyaApp(chat: chat));
    if (profile != null) {
      showAccounts(tester.element(find.byType(Scaffold).first), chat);
      await tester.pumpAndSettle();
      await tap(tester, find.byTooltip('渠道操作'));
      await tap(tester, find.text('编辑渠道'));
      return;
    }
    await tap(tester, find.text('登录 / API Key'));
    await tap(tester, find.text('填写 API Key'));
  }

  final eight = List.generate(8, (i) => 'demo/model-$i');
  Future<void> selectEight(WidgetTester tester) async {
    await open(tester, catalog: (_, _) => eight);
    await tester.enterText(input('API Key'), 'fake-key');
    await tap(tester, find.text('获取模型'));
    await tap(tester, find.text('全选'));
    await tap(tester, find.text('确定（8）'));
    expect(find.text('管理全部'), findsOneWidget);
  }

  Future<void> search(WidgetTester tester, String query) async {
    await tester.enterText(
      find.byWidgetPredicate(
        (w) => w is TextField && w.decoration?.hintText == '搜索模型',
      ),
      query,
    );
    await tester.pumpAndSettle();
  }

  testWidgets('管理全部可搜索并将第八个模型设为默认，保留所有模型和助手范围', (tester) async {
    await selectEight(tester);
    await tap(tester, find.widgetWithText(FilterChip, 'Codex'));
    await tap(tester, find.text('按助手限制模型'));
    await tap(tester, find.text('全部模型').first);
    expect(find.byTooltip('将 demo/model-1 设为默认'), findsNothing);
    await tap(tester, find.text('取消全选'));
    await tap(tester, find.text(eight.first));
    await tap(tester, find.text('确定（1）'));
    await tap(tester, find.text('保存').last);
    await tap(tester, find.text('管理全部'));
    await search(tester, 'model-7');
    await tap(tester, find.byTooltip('将 demo/model-7 设为默认'));
    expect(find.byTooltip('当前默认模型 demo/model-7'), findsOneWidget);
    await tap(tester, find.text('确定（8）'));
    await tap(tester, find.text('保存'));
    expect(saved['model'], eight.last);
    expect(saved['models'], [eight.last, ...eight.take(7)]);
    expect(saved['visible'], ['CODEX']);
    expect(saved['agents'], isEmpty);
    expect(saved['modelAccess'], {
      'CODEX': [eight.first],
    });
  });

  testWidgets('管理全部切换默认并取消勾选后返回，不修改表单', (tester) async {
    await selectEight(tester);
    await tap(tester, find.text('管理全部'));
    await search(tester, 'model-7');
    await tap(tester, find.byTooltip('将 demo/model-7 设为默认'));
    await search(tester, 'model-0');
    await tap(tester, find.text(eight.first).last);
    expect(find.text('确定（7）'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    await tap(tester, find.text('保存'));
    expect(saved['model'], eight.first);
    expect(saved['models'], eight);
  });

  testWidgets('手填模型 ID 与已有模型相同时仅切换默认，不丢弃旧默认或保存输入片段', (tester) async {
    await open(
      tester,
      profile: {
        'id': 'demo',
        'name': '测试渠道',
        'provider': 'openai',
        'hasKey': true,
        'revision': 'v1',
        'baseUrl': '',
        'model': eight.first,
        'models': eight,
        'agents': ['CODEX'],
        'visible': ['CODEX'],
        'modelAccess': {
          'CODEX': [eight.first],
        },
      },
    );
    await tester.enterText(input('模型 ID'), 'demo/model-');
    await tester.pumpAndSettle();
    await tester.enterText(input('模型 ID'), ' demo/model-7 ');
    await tester.pumpAndSettle();
    await tap(tester, find.text('保存'));
    expect(saved['revision'], 'v1');
    expect(saved['agents'], ['CODEX']);
    expect(saved.containsKey('visible'), isFalse);
    expect(saved.containsKey('modelAccess'), isFalse);
    expect(saved['model'], eight.last);
    expect(saved['models'], [eight.last, ...eight.take(7)]);
  });

  testWidgets('获取模型时可直接设置默认，取消勾选默认时仅移除该模型', (tester) async {
    await open(tester, catalog: (_, _) => eight);
    await tester.enterText(input('API Key'), 'fake-key');
    await tap(tester, find.text('获取模型'));
    await tap(tester, find.text('全选'));
    await search(tester, 'model-7');
    await tap(tester, find.byTooltip('将 demo/model-7 设为默认'));
    await tap(tester, find.text('确定（8）'));
    expect(
      tester.widget<TextField>(input('模型 ID')).controller!.text,
      eight.last,
    );
    await tap(tester, find.text('管理全部'));
    await tap(tester, find.text(eight.last).last);
    expect(find.byTooltip('当前默认模型 demo/model-0'), findsOneWidget);
    await tap(tester, find.text('确定（7）'));
    await tap(tester, find.text('保存'));
    expect(saved['model'], eight.first);
    expect(saved['models'], eight.take(7).toList());
  });

  testWidgets('手填新的模型 ID 仍可改名，不保留输入途中与其他模型相同的前缀', (tester) async {
    await selectEight(tester);
    await tester.enterText(input('模型 ID'), eight.last);
    await tester.pumpAndSettle();
    await tester.enterText(input('模型 ID'), 'demo/model-70');
    await tester.pumpAndSettle();
    await tap(tester, find.text('保存'));
    expect(saved['model'], 'demo/model-70');
    expect(saved['models'], ['demo/model-70', ...eight.skip(1)]);
  });

  testWidgets('部分目录默认保留原选择，取消后可再次确认并追加手填模型', (tester) async {
    await open(
      tester,
      catalog: (_, _) => {
        'complete': false,
        'models': ['fixture/found'],
      },
    );
    await tester.enterText(input('API Key'), 'fake-key');
    await tester.enterText(input('模型 ID'), 'fixture/selected');
    await tap(tester, find.text('获取模型'));
    expect(find.textContaining('仅获取部分模型'), findsOneWidget);
    await tap(tester, find.text('fixture/found'));
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(
      tester.widget<TextField>(input('模型 ID')).controller!.text,
      'fixture/selected',
    );
    expect(find.text('fixture/found'), findsNothing);
    await tap(tester, find.text('获取模型'));
    await tap(tester, find.text('fixture/found'));
    await tap(tester, find.text('确定（2）'));
    await tap(tester, find.byTooltip('添加其他模型'));
    await tester.enterText(input('新模型 ID'), 'fixture/manual');
    await tap(tester, find.text('添加'));
    await tap(tester, find.text('保存'));
    expect(saved['models'], [
      'fixture/selected',
      'fixture/found',
      'fixture/manual',
    ]);
    expect(saved['model'], 'fixture/selected');
  });

  testWidgets('取消请求后原响应迟到不能覆盖下一次获取或手填内容', (tester) async {
    final pending = [Completer<Object>(), Completer<Object>()];
    final ids = <String>[];
    String? cancelled;
    await open(
      tester,
      catalog: (method, args) {
        if (method == 'hubCancelModels') {
          cancelled = args['lookup'] as String;
          return null;
        }
        ids.add(args['lookup'] as String);
        return pending[ids.length - 1].future;
      },
    );
    await tester.enterText(input('API Key'), 'fake-key');
    await tester.enterText(input('模型 ID'), 'fixture/selected');
    Future<void> start() async {
      await tester.ensureVisible(find.text('获取模型'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('获取模型'));
      await tester.pump();
      await tester.pump(const Duration(milliseconds: 300));
    }

    await start();
    await tester.tap(find.text('取消获取'));
    await tester.pumpAndSettle();
    expect(cancelled, ids.single);
    await start();
    expect(ids.toSet().length, 2);
    pending.first.complete(['fixture/late']);
    await tester.pump();
    expect(find.text('取消获取'), findsOneWidget);
    expect(find.text('fixture/late'), findsNothing);
    pending.last.complete(['fixture/actual']);
    await tester.pumpAndSettle();
    expect(find.text('fixture/actual'), findsOneWidget);
    expect(find.text('fixture/selected'), findsWidgets);
    expect(find.textContaining('仅获取部分模型'), findsNothing);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    await tap(tester, find.text('保存'));
    expect(saved['models'], ['fixture/selected']);
  });

  testWidgets('官方地址手填模型后保存仍要求密钥，补填前不提交', (t) async {
    await open(t);
    await t.enterText(input('模型 ID'), 'fixture/model');
    await tap(t, find.text('保存'));
    expect(calls, isNot(contains('hubSave')));
    expect(t.widget<TextField>(input('API Key')).focusNode!.hasFocus, isTrue);
    expect(find.text('请填写 API Key'), findsOneWidget);
    await t.enterText(input('API Key'), 'fixture-only');
    await t.pumpAndSettle();
    expect(find.text('请填写 API Key'), findsNothing);
    await tap(t, find.text('保存'));
    expect(calls.where((m) => m == 'hubSave'), hasLength(1));
    expect(saved['model'], 'fixture/model');
    expect(saved['agents'], isEmpty);
  });

  testWidgets('官方公开目录仍可先获取，保存前补密钥或明确改用无鉴权网关', (t) async {
    await open(t);
    await tap(t, find.text('获取模型'));
    await tap(t, find.text('demo/model-0'));
    await tap(t, find.text('确定（1）'));
    expect(calls, contains('hubModels'));
    await tap(t, find.text('保存'));
    expect(calls, isNot(contains('hubSave')));
    await t.enterText(input('自定义 API 地址'), 'http://127.0.0.1:7088/v1');
    await t.pumpAndSettle();
    await tap(t, find.text('无鉴权网关'));
    await t.enterText(input('模型 ID'), 'fixture/local');
    await tap(t, find.text('保存'));
    expect(saved['noAuth'], isTrue);
    expect(saved['apiKey'], isEmpty);
    expect(saved['model'], 'fixture/local');
  });

  testWidgets('原渠道留空沿用旧密钥，主动清除时必须有替代授权', (t) async {
    await open(
      t,
      profile: {
        'id': 'existing',
        'revision': 'v1',
        'provider': 'openai',
        'name': '已有渠道',
        'hasKey': true,
        'baseUrl': '',
        'model': 'demo/kept',
        'models': ['demo/kept'],
        'visible': ['CODEX'],
        'agents': ['CODEX'],
      },
    );
    await tap(t, find.text('清除原密钥'));
    await tap(t, find.text('保存'));
    expect(calls, isNot(contains('hubSave')));
    expect(find.text('请填写 API Key'), findsOneWidget);
    await tap(t, find.text('清除原密钥'));
    expect(find.text('请填写 API Key'), findsNothing);
    await tap(t, find.text('保存'));
    expect(saved['apiKey'], isEmpty);
    expect(saved['clearKey'], isFalse);
    expect(saved['agents'], ['CODEX']);
  });

  testWidgets('不指定助手时只保存渠道，不开放或替换默认渠道', (tester) async {
    await open(tester);
    await tester.enterText(input('API Key'), 'test-only');
    await tester.enterText(input('模型 ID'), 'fixture');
    await tap(tester, find.text('保存'));
    expect(saved['visible'], isEmpty);
    expect(saved['agents'], isEmpty);
  });

  testWidgets('单独开放给两个助手，无需切换他们的默认渠道', (tester) async {
    await open(tester);
    await tester.enterText(input('API Key'), 'test-only');
    await tester.enterText(input('模型 ID'), 'fixture');
    await tap(tester, find.widgetWithText(FilterChip, 'Codex'));
    await tap(tester, find.widgetWithText(FilterChip, 'Qwen Code'));
    await tap(tester, find.text('保存'));
    expect(saved['visible'], unorderedEquals(['CODEX', 'QWEN']));
    expect(saved['agents'], isEmpty);
  });

  testWidgets('保存前限制某个助手的可用模型，默认分配另需明确选择', (tester) async {
    await open(tester);
    await tester.enterText(input('API Key'), 'test-only');
    await tap(tester, find.text('获取模型'));
    await tap(tester, find.text('demo/model-1'));
    await tap(tester, find.text('demo/model-2'));
    await tap(tester, find.text('确定（2）'));
    await tap(tester, find.widgetWithText(FilterChip, 'Codex'));
    await tap(tester, find.text('设为新对话默认渠道'));
    await tap(tester, find.text('按助手限制模型'));
    await tap(tester, find.text('全部模型').first);
    await tap(tester, find.text('demo/model-2'));
    await tap(tester, find.text('确定（1）'));
    await tap(tester, find.text('保存').last);
    await tap(tester, find.text('保存并分配给 Codex'));
    expect(saved['visible'], ['CODEX']);
    expect(saved['agents'], ['CODEX']);
    expect(saved['modelAccess'], {
      'CODEX': ['demo/model-1'],
    });
  });

  testWidgets('密钥只在点按后粘贴，修改地址时清空，切到后台重新隐藏', (tester) async {
    var reads = 0;
    tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
      SystemChannels.platform,
      (call) async {
        if (call.method == 'Clipboard.getData') {
          reads++;
          return {'text': 'fake-ui-demo'};
        }
        return null;
      },
    );
    addTearDown(
      () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
        SystemChannels.platform,
        null,
      ),
    );
    await open(tester);
    TextField key() => tester.widget<TextField>(input('API Key'));
    expect(reads, 0);
    expect(key().obscureText, isTrue);
    await tap(tester, find.text('粘贴'));
    expect(reads, 1);
    expect(key().controller!.text, 'fake-ui-demo');
    await tap(tester, find.byTooltip('显示密钥'));
    expect(key().obscureText, isFalse);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.inactive);
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pumpAndSettle();
    expect(key().obscureText, isTrue);
    await tester.enterText(input('自定义 API 地址'), 'https://example.invalid');
    await tester.pumpAndSettle();
    expect(key().controller!.text, isEmpty);
    expect(calls, isNot(contains('hubModels')));
    expect(calls, isNot(contains('hubSave')));
  });

  testWidgets('获取后可搜索并选模型，窄屏和键盘压缩后保存保持可点', (tester) async {
    await open(tester);
    await tester.enterText(input('API Key'), 'fake-key');
    await tap(tester, find.text('获取模型'));
    final search = find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.hintText == '搜索模型',
    );
    await tester.enterText(search, 'model-8');
    await tester.pumpAndSettle();
    await tap(tester, find.text('demo/model-8'));
    await tap(tester, find.text('确定（1）'));
    expect(
      tester.widget<TextField>(input('模型 ID')).controller!.text,
      'demo/model-8',
    );
    for (final size in [
      const Size(320, 290),
      const Size(240, 180),
      const Size(680, 360),
    ]) {
      tester.view.physicalSize = size;
      await tester.pumpAndSettle();
      expect(tester.takeException(), isNull);
      expect(find.text('保存').hitTestable(), findsOneWidget);
    }
  });

  testWidgets('同一个 Key 多选模型，搜索后保留已选，可添加手动模型并设为默认', (tester) async {
    await open(tester);
    await tester.enterText(input('API Key'), 'demo-fake');
    await tap(tester, find.text('获取模型'));
    await tap(tester, find.text('demo/model-0'));
    final search = find.byWidgetPredicate(
      (w) => w is TextField && w.decoration?.hintText == '搜索模型',
    );
    await tester.enterText(search, 'model-7');
    await tester.pumpAndSettle();
    await tap(tester, find.text('全选结果'));
    await tap(tester, find.text('确定（2）'));
    await tap(tester, find.byTooltip('添加其他模型'));
    await tester.enterText(input('新模型 ID'), 'local/manual');
    await tap(tester, find.text('添加'));
    await tap(tester, find.text('demo/model-7'));
    await tap(tester, find.text('保存'));
    expect(saved['models'], ['demo/model-7', 'demo/model-0', 'local/manual']);
    expect(saved['model'], 'demo/model-7');
    expect(saved['apiKey'], 'demo-fake');
  });
  testWidgets('选模和取消都不会重新唤起密钥键盘', (tester) async {
    await open(tester);
    final key = input('API Key');
    await tester.enterText(key, 'demo-fixture');
    expect(tester.widget<TextField>(key).focusNode!.hasFocus, isTrue);
    await tap(tester, find.text('获取模型'));
    await tap(tester, find.text('demo/model-0'));
    await tap(tester, find.text('确定（1）'));
    expect(tester.widget<TextField>(key).focusNode!.hasFocus, isFalse);
    expect(tester.testTextInput.isVisible, isFalse);
    await tester.enterText(key, 'new-demo');
    await tap(tester, find.text('获取模型'));
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    expect(tester.widget<TextField>(key).focusNode!.hasFocus, isFalse);
    expect(tester.testTextInput.isVisible, isFalse);
  });

  testWidgets('目录被拒绝时显示宿主提示，保留手动填写入口', (tester) async {
    const reason = '模型目录访问被拒绝（403），请确认渠道权限。';
    await open(
      tester,
      catalog: (_, _) => throw PlatformException(code: 'chat', message: reason),
    );
    await tester.enterText(input('API Key'), 'fake-key');
    await tap(tester, find.text('获取模型'));
    expect(find.text(reason), findsOneWidget);
    await tester.enterText(input('模型 ID'), 'demo/manual');
    await tester.pumpAndSettle();
    expect(find.text(reason), findsNothing);
    await tap(tester, find.text('保存'));
    expect(calls.where((m) => m == 'hubSave').length, 1);
  });

  testWidgets('模型发现失败可以手填继续，首次保存只有一个提交入口', (tester) async {
    await open(tester, offline: true);
    await tester.enterText(input('API Key'), 'fake-key');
    await tap(tester, find.text('获取模型'));
    expect(find.textContaining('获取失败'), findsOneWidget);
    expect(find.text('保存'), findsOneWidget);
    await tester.enterText(input('模型 ID'), 'demo/offline');
    await tester.pumpAndSettle();
    expect(find.textContaining('获取失败'), findsNothing);
    await tap(tester, find.text('保存'));
    expect(calls.where((m) => m == 'hubSave').length, 1);
  });
}
