// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  final calls = <String>[];
  Future<void> show(WidgetTester tester, Wire state) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(360, 720);
    addTearDown(tester.view.reset);
    calls.clear();
    chat = ChatModel(
      dispatch: (method, args) async {
        calls.add(method);
        if (method == 'hubProfiles')
          return {'profiles': [], 'defaults': {}, 'compatible': {}};
        return null;
      },
    );
    chat.apply({'needsGuide': true, ...state});
    await tester.pumpWidget(DouyaApp(chat: chat));
  }

  testWidgets('本机下载中仍能设置密钥，返回后进度和取消操作保留', (tester) async {
    await show(tester, {
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'stage': '准备工具',
      'elapsed': 25,
      'received': 4096,
      'total': 8192,
    });
    expect(find.text('准备工具'), findsOneWidget);
    expect(find.textContaining('50%'), findsOneWidget);
    expect(find.textContaining('25 秒'), findsOneWidget);
    expect(find.text('切换模型').hitTestable(), findsOneWidget);
    await tester.tap(find.text('登录 / API Key'));
    await tester.pumpAndSettle();
    expect(find.text('填写 API Key'), findsOneWidget);
    await tester.pageBack();
    await tester.pumpAndSettle();
    expect(find.text('准备工具'), findsOneWidget);
    await tester.tap(find.text('取消准备'));
    expect(calls.last, 'hubCancel');
    await tester.pumpWidget(const SizedBox.shrink());
  });
  testWidgets('系统组件阶段进度可见，字节数优先，百分比不向上取整', (tester) async {
    await show(tester, {
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'stage': '安装系统组件',
      'phasePercent': 57,
      'elapsed': 35,
    });
    expect(find.textContaining('当前阶段 57%'), findsOneWidget);
    expect(find.byType(LinearProgressIndicator), findsOneWidget);
    chat.apply({'received': 29, 'total': 100, 'phasePercent': 72});
    await tester.pump();
    expect(find.textContaining('29%'), findsOneWidget);
    expect(find.textContaining('29 B / 100 B'), findsOneWidget);
    chat.apply({
      'received': 0,
      'total': 0,
      'elapsed': 125,
      'stage': '离线解包 DSH（150/200）',
      'phasePercent': 75,
    });
    await tester.pump();
    expect(find.textContaining('离线解包 DSH（150/200）'), findsOneWidget);
    expect(find.textContaining('当前阶段 75%'), findsOneWidget);
    expect(find.textContaining('2 分 5 秒'), findsOneWidget);
    chat.apply({'total': 0, 'phasePercent': null});
    await tester.pump();
    expect(find.textContaining('%'), findsNothing);
    await tester.pumpWidget(const SizedBox.shrink());
  });
  testWidgets('无总量时不显示百分比，短屏可切换模型和返回', (tester) async {
    await show(tester, {
      'guideStep': 'ENVIRONMENT',
      'busy': true,
      'stage': '解压中',
      'total': -1,
    });
    expect(find.textContaining('%'), findsNothing);
    for (final size in [
      const Size(240, 142),
      const Size(320, 184),
      const Size(360, 320),
      const Size(800, 180),
    ]) {
      tester.view.physicalSize = size;
      await tester.pump();
      expect(find.text('登录 / API Key').hitTestable(), findsOneWidget);
      expect(find.text('切换模型').hitTestable(), findsOneWidget);
      expect(tester.takeException(), isNull);
    }
    await tester.tap(find.byType(BackButton));
    expect(calls.last, 'hubBack');
    await tester.pumpWidget(const SizedBox.shrink());
  });
  testWidgets('远程选项不进入本机安装，允许跳过引导', (tester) async {
    await show(tester, {});
    await tester.tap(find.text('连接远程主机'));
    expect(calls.single, 'hubRemote');
    await tester.tap(find.text('稍后设置'));
    expect(calls.last, 'hubSkip');
  });
}
