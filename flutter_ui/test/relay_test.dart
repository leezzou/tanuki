import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  final calls = <String>[];
  Future<void> open(WidgetTester tester, {bool empty = false}) async {
    calls.clear();
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(372, 740);
    addTearDown(tester.view.reset);
    final chat = ChatModel(
      dispatch: (method, _) async {
        calls.add(method);
        if (method == 'hubCatalog') {
          return [
            <String, dynamic>{
              'provider': 'mock',
              'label': '电脑渠道',
              'model': 'test-small',
              'name': '电脑模型',
              'efforts': [],
            },
          ];
        }
        return null;
      },
    );
    chat.apply({
      'id': empty ? '' : 'active',
      'host': '我的测试主机',
      'online': true,
      'customTheme': true,
      'remote': true,
      'relayOnly': true,
      'simple': true,
      'live': true,
      'title': '远程工作',
      'sessions': empty
          ? []
          : [
              {'id': 'active', 'title': '远程工作'},
            ],
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
  }

  testWidgets('电脑模型不请求手机的渠道，不出现本机登录或终端', (tester) async {
    await open(tester);
    expect(find.text('登录 / API Key'), findsNothing);
    expect(find.text('我的电脑'), findsOneWidget);
    await tester.tap(find.text('切换模型'));
    await tester.pumpAndSettle();
    expect(calls, ['hubCatalog']);
    expect(find.text('电脑模型'), findsOneWidget);
    await tester.binding.handlePopRoute();
    await tester.pumpAndSettle();
    await tester.tap(find.byTooltip('更多功能'));
    await tester.pumpAndSettle();
    expect(find.text('断开连接'), findsOneWidget);
    for (final name in [
      '账号与模型',
      '选择 Agent',
      '终端',
      '文件',
      '并行协作',
      '手机协助',
      '设置',
    ]) {
      expect(find.text(name), findsNothing);
    }
    await tester.tap(find.text('断开连接'));
    await tester.pumpAndSettle();
    expect(calls.last, 'hosts');
    expect(tester.takeException(), isNull);
  });

  testWidgets('电脑没有对话时可以直接创建或返回，侧栏不会误跳本机页面', (tester) async {
    await open(tester, empty: true);
    expect(find.text('选择 Agent'), findsNothing);
    await tester.tap(find.text('新建对话'));
    await tester.pumpAndSettle();
    expect(calls, ['create']);
    await tester.tap(find.byTooltip('对话列表'));
    await tester.pumpAndSettle();
    expect(find.text('文件'), findsNothing);
    await tester.tap(find.text('断开'));
    await tester.pumpAndSettle();
    expect(calls, ['create', 'hosts']);
    expect(tester.takeException(), isNull);
  });
}
