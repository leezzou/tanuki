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
            'profiles': [],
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
    await tap(tester, find.text('登录 / API Key'));
    await tap(tester, find.text('填写 API Key'));
  }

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
