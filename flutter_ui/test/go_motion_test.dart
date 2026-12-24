// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/go_motion.dart';

void main() {
  int count = 0;
  const label = '打开项目';
  Future<void> open(
    WidgetTester tester, {
    bool enabled = true,
    bool reduced = false,
  }) => tester.pumpWidget(
    MaterialApp(
      home: MediaQuery(
        data: MediaQueryData(disableAnimations: reduced),
        child: Scaffold(
          body: ListView(
            children: [
              Pressable(
                enabled: enabled,
                child: ListTile(
                  title: const Text(label),
                  onTap: enabled ? () => count++ : null,
                ),
              ),
              const SizedBox(height: 1800),
            ],
          ),
        ),
      ),
    ),
  );

  AnimatedScale feedback(WidgetTester tester) => tester.widget<AnimatedScale>(
    find.descendant(
      of: find.byType(Pressable),
      matching: find.byType(AnimatedScale),
    ),
  );

  testWidgets('触摸缩小，松手复位，仅由子控件触发一次点击', (tester) async {
    count = 0;
    await open(tester);
    final press = await tester.startGesture(tester.getCenter(find.text(label)));
    await tester.pump();
    expect(feedback(tester).scale, lessThan(1));
    expect(count, 0);
    await press.up();
    await tester.pumpAndSettle();
    expect(feedback(tester).scale, 1);
    expect(count, 1);
  });

  testWidgets('滑动超过阈值后及时复位，列表照常滚动', (tester) async {
    count = 0;
    await open(tester);
    final press = await tester.startGesture(tester.getCenter(find.text(label)));
    await tester.pump();
    await press.moveBy(const Offset(0, -25));
    await tester.pump();
    expect(feedback(tester).scale, 1);
    await press.moveBy(const Offset(0, -60));
    await press.up();
    await tester.pumpAndSettle();
    expect(
      tester.state<ScrollableState>(find.byType(Scrollable)).position.pixels,
      greaterThan(0),
    );
    expect(count, 0);
  });

  testWidgets('禁用动画或禁用按钮时不收缩，触摸取消后恢复', (tester) async {
    for (final settings in [(true, true), (false, false), (true, false)]) {
      await open(tester, enabled: settings.$1, reduced: settings.$2);
      final press = await tester.startGesture(
        tester.getCenter(find.text(label)),
      );
      await tester.pump();
      if (!settings.$1 || settings.$2) expect(feedback(tester).scale, 1);
      if (settings.$2) expect(feedback(tester).duration, Duration.zero);
      await press.cancel();
      await tester.pumpAndSettle();
      expect(feedback(tester).scale, 1);
    }
  });
}
