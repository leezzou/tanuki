// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<Wire> calls;
  setUp(() {
    calls = [];
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method == 'hubAppearance') calls.add(args);
      },
    );
    chat.apply({
      'customTheme': true,
      'appearanceMode': 'system',
      'accent': 'sprout',
      'textPercent': 100,
      'dsh': '未安装',
      'simple': true,
      'accents': [
        for (final (id, title, light, dark) in [
          ('sprout', '豆芽绿', 0xff09654e, 0xff79ddbb),
          ('sea', '海蓝', 0xff285798, 0xffa6ccff),
          ('iris', '鸢尾紫', 0xff634299, 0xffcfbaff),
          ('rose', '蔷薇粉', 0xff943b60, 0xffffb1cd),
          ('amber', '琥珀橙', 0xff91460c, 0xffffbb85),
          ('slate', '石墨灰', 0xff414e62, 0xffc0cbdc),
        ])
          {
            'id': id,
            'title': title,
            'light': {
              'primary': light,
              'tint': 0xffe5efff,
              'stops': [0xffd5e6fc, 0xfff3f6fc, 0xffe3edf7],
            },
            'dark': {
              'primary': dark,
              'tint': 0xff183353,
              'stops': [0xff162942, 0xff191e28, 0xff192733],
            },
          },
      ],
    });
  });

  Future<void> open(WidgetTester tester) async {
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    showDouyaSettings(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
    final row = find.text('外观与字号');
    await tester.dragUntilVisible(
      row,
      find.byType(CustomScrollView).last,
      const Offset(0, -160),
    );
    await tester.ensureVisible(row);
    await tester.pumpAndSettle();
    await tester.tap(row);
    await tester.pumpAndSettle();
  }

  testWidgets('首页引导可打开外观，返回原步骤', (tester) async {
    chat.apply({'needsGuide': true});
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('调整外观'));
    await tester.pumpAndSettle();
    expect(find.text('主题色'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('欢迎使用豆芽'), findsOneWidget);
    expect(calls, isEmpty);
  });

  testWidgets('颜色与字号等宿主确认后应用，界面保留当前层级', (tester) async {
    await open(tester);
    final page = find.text('主题色');
    ThemeData theme() => Theme.of(tester.element(page));
    expect(theme().colorScheme.primary, const Color(0xff09654e));
    await tester.tap(find.text('海蓝'));
    await tester.pumpAndSettle();
    expect(calls.single, {'id': '', 'key': 'accent', 'value': 'sea'});
    expect(theme().colorScheme.primary, const Color(0xff09654e));
    chat.apply({'accent': 'sea'});
    await tester.pumpAndSettle();
    expect(theme().colorScheme.primary, const Color(0xff285798));
    await tester.tap(find.text('深色'));
    await tester.pumpAndSettle();
    expect(calls.last, {'id': '', 'key': 'mode', 'value': 'dark'});
    chat.apply({'appearanceMode': 'dark', 'dark': true});
    await tester.pumpAndSettle();
    expect(theme().colorScheme.primary, const Color(0xffa6ccff));
    await tester.ensureVisible(find.text('大号'));
    await tester.tap(find.text('大号'));
    await tester.pumpAndSettle();
    expect(calls.last, {'id': '', 'key': 'text', 'value': '110'});
    chat.apply({'textPercent': 110});
    await tester.pumpAndSettle();
    expect(
      MediaQuery.textScalerOf(tester.element(page)).scale(20),
      closeTo(22, .001),
    );
    await tester.tap(find.byTooltip('恢复默认外观'));
    await tester.pumpAndSettle();
    expect(calls.last, {'id': '', 'key': 'reset'});
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('外观与字号'), findsOneWidget);
    await tester.dragUntilVisible(
      find.text('Agent 管理'),
      find.byType(CustomScrollView).last,
      const Offset(0, 160),
    );
    await tester.pumpAndSettle();
    expect(find.text('Agent 管理'), findsOneWidget);
    expect(
      Theme.of(
        tester.element(find.byType(Workbench, skipOffstage: false)),
      ).colorScheme.primary,
      const Color(0xffa6ccff),
    );
  });

  testWidgets('小屏大字和读写失败保留有效值，可重试，未知颜色回落', (tester) async {
    tester.view.physicalSize = const Size(320, 550);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    tester.platformDispatcher.textScaleFactorTestValue = 1.5;
    addTearDown(tester.platformDispatcher.clearTextScaleFactorTestValue);
    chat.apply({
      'appearanceError': 'LOAD',
      'accent': 'missing',
      'textPercent': 120,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    showDouyaAppearance(tester.element(find.byType(Workbench)), chat);
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
    await tester.tap(find.text('重新读取'));
    await tester.pumpAndSettle();
    expect(calls.single, {'id': '', 'key': 'reload'});
    chat.apply({'appearanceError': 'SAVE'});
    await tester.pumpAndSettle();
    expect(find.text('未能保存，请重试'), findsOneWidget);
    final page = find.text('主题色');
    expect(
      Theme.of(tester.element(page)).colorScheme.primary,
      const Color(0xff09654e),
    );
    expect(
      MediaQuery.textScalerOf(tester.element(page)).scale(20),
      closeTo(36, .001),
    );
    await tester.ensureVisible(find.text('石墨灰'));
    await tester.pumpAndSettle();
    expect(tester.takeException(), isNull);
  });
}
