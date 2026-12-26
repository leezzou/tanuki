// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final calls = <String>[];
  final update = find.text('应用更新');
  final dot = find.byKey(const ValueKey('app-update-dot'));
  final bar = find.byType(SliverAppBar);

  Future<ScrollPosition> open(
    WidgetTester t, {
    Size size = const Size(375, 792),
    double scale = 1,
    bool settings = true,
    bool dark = false,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = size;
    t.platformDispatcher.textScaleFactorTestValue = scale;
    addTearDown(t.view.reset);
    addTearDown(t.platformDispatcher.clearTextScaleFactorTestValue);
    calls.clear();
    chat = ChatModel(
      dispatch: (method, _) async {
        calls.add(method);
      },
    );
    chat.apply({
      'id': 'test',
      'agent': 'DSH',
      'online': true,
      'appVersion': '0.1.51',
      'theme': dark ? 'dark' : 'light',
    });
    await t.pumpWidget(DouyaApp(chat: chat, startPage: const Scaffold()));
    final context = chat.navigator.currentContext!;
    (settings ? showDouyaSettings : showDouyaWorkspace)(context, chat);
    await t.pumpAndSettle();
    return Scrollable.of(t.element(bar)).position;
  }

  testWidgets('设置滚动到底后收到更新或完成升级，原有项目与更新入口均不跳动', (t) async {
    final scroll = await open(t);
    expect(find.text('账号与模型').hitTestable(), findsOneWidget);
    expect(find.text('连接电脑').hitTestable(), findsOneWidget);
    await t.scrollUntilVisible(
      find.text('开源许可'),
      300,
      scrollable: find.byType(Scrollable).first,
    );
    await t.pumpAndSettle();
    final previous = scroll.pixels;
    final before = t.getRect(find.text('关于与诊断'));
    final entry = t.getRect(update);
    expect(update.hitTestable(), findsOneWidget);
    expect(dot, findsNothing);
    for (final available in [true, false]) {
      chat.apply({
        'appUpdateVersion': available ? '0.1.52' : '',
        'appVersion': available ? '0.1.51' : '0.1.52',
      });
      await t.pumpAndSettle();
      expect(scroll.pixels, previous);
      expect(t.getRect(find.text('关于与诊断')), before);
      expect(update.hitTestable(), findsOneWidget);
      expect(t.getRect(update), entry);
      expect(dot, available ? findsOneWidget : findsNothing);
      expect(
        find.text(available ? '发现新版本 0.1.52' : '当前版本 0.1.52'),
        findsOneWidget,
      );
      await t.tap(update);
      await t.pumpAndSettle();
    }
    expect(calls.where((m) => m == 'appUpdate'), hasLength(2));
  });

  testWidgets('标题收起途中不经过返回按钮', (t) async {
    final scroll = await open(t, size: const Size(360, 700), scale: 1.4);
    scroll.jumpTo(17);
    await t.pumpAndSettle();
    final title = find.descendant(of: bar, matching: find.text('设置'));
    final back = t.getRect(find.byType(BackButton));
    expect(t.getRect(title).overlaps(back), isFalse);
    expect(find.byType(BackButton).hitTestable(), findsOneWidget);
  });

  for (final (size, scale, settings) in [
    (const Size(375, 792), 1.0, true),
    (const Size(320, 620), 1.55, true),
    (const Size(620, 320), 1.0, false),
    (const Size(320, 388), 2.0, true),
  ]) {
    final title = settings ? '设置' : '工作台';
    testWidgets('$title $size × $scale 滚动后标题背景完全不透字', (t) async {
      final scroll = await open(
        t,
        size: size,
        scale: scale,
        settings: settings,
        dark: scale > 1,
      );
      scroll.jumpTo(90);
      await t.pumpAndSettle();
      expect(scroll.pixels, greaterThan(52));
      final heading = find.descendant(of: bar, matching: find.text(title));
      final surface = find
          .ancestor(of: heading, matching: find.byType(ColoredBox))
          .first;
      expect(t.widget<ColoredBox>(surface).color.a, 1);
      expect(find.byType(BackButton).hitTestable(), findsOneWidget);
      if (settings) {
        chat.apply({'appUpdateVersion': '0.1.100'});
        await t.pumpAndSettle();
        expect(update.hitTestable(), findsOneWidget);
        expect(find.text('发现新版本 0.1.100'), findsOneWidget);
        expect(dot, findsOneWidget);
        expect(t.getRect(heading).overlaps(t.getRect(update)), isFalse);
      } else {
        expect(find.byTooltip('设置').hitTestable(), findsOneWidget);
      }
      expect(t.takeException(), isNull);
    });
  }

  for (final settings in [true, false]) {
    testWidgets('${settings ? "设置" : "工作台"}搜索更新只有一处，更新到达或清空查询时保持可达', (t) async {
      await open(t, settings: settings);
      await t.enterText(find.byType(TextField), '升级豆芽');
      await t.pumpAndSettle();
      expect(update, findsOneWidget);
      expect(find.text('当前版本 0.1.51'), findsOneWidget);
      chat.apply({'appUpdateVersion': '0.1.52'});
      await t.pumpAndSettle();
      expect(update, findsOneWidget);
      expect(dot, findsOneWidget);
      expect(find.text('发现新版本 0.1.52'), findsOneWidget);
      await t.tap(update);
      expect(calls.where((m) => m == 'appUpdate'), hasLength(1));
      await t.tap(find.byTooltip('清空搜索'));
      await t.pumpAndSettle();
      expect(update, settings ? findsOneWidget : findsNothing);
      if (settings) {
        expect(dot, findsOneWidget);
        await t.enterText(find.byType(TextField), '主机');
        await t.pumpAndSettle();
        expect(update, findsNothing);
      }
    });
  }
}
