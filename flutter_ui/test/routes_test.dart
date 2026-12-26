// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';
import 'package:tanuki_ui/style.dart';

void main() {
  final shared = <String, dynamic>{
    'id': 'p1',
    'name': '渠道一',
    'provider': 'openai',
    'model': 'base',
    'agents': ['CODEX', 'QWEN'],
    'choices': {'QWEN': 'custom-model'},
    'linked': true,
  };
  final other = <String, dynamic>{
    'id': 'p2',
    'name': '渠道二',
    'provider': 'deepseek',
    'model': 'other',
    'agents': [],
    'linked': true,
  };
  Wire? edited;
  bool agents = false;
  Future<void> mount(
    WidgetTester tester,
    List<Wire> profiles, {
    double width = 340,
    double scale = 1,
    Brightness mode = Brightness.light,
  }) async {
    edited = null;
    agents = false;
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = Size(width, 680);
    addTearDown(tester.view.reset);
    await tester.pumpWidget(
      MaterialApp(
        theme: douyaTheme(mode),
        home: Scaffold(
          body: MediaQuery(
            data: MediaQueryData(textScaler: TextScaler.linear(scale)),
            child: ListView(
              padding: const EdgeInsets.all(16),
              children: [
                AgentRoutes(
                  profiles: profiles,
                  onEdit: (item) => edited = item,
                  onAgents: () => agents = true,
                ),
              ],
            ),
          ),
        ),
      ),
    );
    await tester.pumpAndSettle();
  }

  Future<void> tap(WidgetTester tester, String text) async {
    final target = find.text(text);
    await tester.ensureVisible(target);
    await tester.pumpAndSettle();
    await tester.tap(target);
    await tester.pumpAndSettle();
  }

  testWidgets('没有绑定渠道时直接切换 Agent，未选择的模型不显示', (tester) async {
    await mount(tester, [
      {...other, 'linked': false},
    ]);
    expect(find.text('渠道二'), findsNothing);
    await tap(tester, '切换 Agent');
    expect(agents, isTrue);
    expect(edited, isNull);
  });

  testWidgets('分配图对已下架的默认值提示重选，不把新默认误标为已授权', (tester) async {
    await mount(tester, [
      {
        ...shared,
        'needsChoice': ['CODEX'],
      },
    ]);
    expect(find.text('重新选择模型'), findsWidgets);
    expect(find.text('base'), findsNothing);
    await tap(tester, 'Qwen Code');
    expect(find.text('custom-model'), findsWidgets);
  });

  testWidgets('共享渠道按 Agent 使用指定模型，DSH 只列可用，点击修改带回原渠道', (tester) async {
    await mount(tester, [shared, other]);
    expect(find.text('DSH'), findsOneWidget);
    expect(find.text('DSH 仅列出可用渠道'), findsOneWidget);
    expect(find.text('Codex  →  渠道一'), findsOneWidget);
    await tap(tester, 'Qwen Code');
    expect(find.text('custom-model'), findsWidgets);
    expect(find.text('Qwen Code  →  渠道一'), findsOneWidget);
    await tap(tester, '修改');
    expect(edited, same(shared));
    await tap(tester, 'DSH');
    expect(find.text('custom-model'), findsNothing);
    await tap(tester, '渠道二');
    expect(find.text('DSH  →  渠道二'), findsOneWidget);
    await tap(tester, '修改');
    expect(edited, same(other));
    await mount(tester, [shared]);
    expect(find.text('渠道二'), findsNothing);
    await tap(tester, '修改');
    expect(edited, same(shared));
  });

  testWidgets('DSH 读取该渠道独立选择的模型，其他 Agent 与备用渠道使用各自默认值', (tester) async {
    await mount(tester, [
      {
        ...shared,
        'choices': {'DSH': 'dsh-choice'},
      },
      other,
    ]);
    expect(find.text('base'), findsWidgets);
    expect(find.text('dsh-choice'), findsNothing);
    await tap(tester, 'DSH');
    expect(find.text('dsh-choice'), findsNWidgets(2));
    expect(find.text('base'), findsNothing);
    await tap(tester, '渠道二');
    expect(find.text('other'), findsNWidgets(2));
    await tap(tester, '渠道一');
    expect(find.text('dsh-choice'), findsNWidgets(2));
    await tap(tester, 'Codex');
    expect(find.text('base'), findsNWidgets(2));
  });

  testWidgets('深色小窗和大字体能切换渠道分页，更新配置后按 ID 跟随', (tester) async {
    final rows = List<Wire>.generate(
      7,
      (i) => {
        ...other,
        'id': 'id$i',
        'name': '渠道$i',
        'model': 'very-long-name-' * 20,
      },
    );
    await mount(tester, rows, width: 240, scale: 1.5, mode: Brightness.dark);
    expect(tester.takeException(), isNull);
    await tester.tap(find.byTooltip('下一页'));
    await tester.pumpAndSettle();
    expect(find.text('渠道6'), findsOneWidget);
    await tap(tester, '渠道6');
    await mount(
      tester,
      [
        {...rows.last, 'name': '新的渠道名' * 30},
        ...rows.take(6),
      ],
      width: 240,
      scale: 1.5,
      mode: Brightness.dark,
    );
    expect(find.text('新的渠道名' * 30), findsOneWidget);
    expect(tester.takeException(), isNull);
    await tap(tester, '修改');
    expect(edited?['id'], 'id6');
  });
}
