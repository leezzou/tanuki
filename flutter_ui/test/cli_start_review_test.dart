// ignore: deprecated_member_use
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late ChatModel chat;
  late List<Wire> calls;
  Future<void> open(WidgetTester t, {bool dsh = false, bool ask = true}) async {
    calls = [];
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(360, 720);
    addTearDown(t.view.reset);
    chat = ChatModel(
      dispatch: (method, args) async {
        if (method != 'create') return null;
        calls.add(args);
        if (ask && !args.containsKey('review')) {
          throw PlatformException(
            code: 'confirm_cli_channel',
            details: {
              'review': 'test-request',
              'label': '测试渠道二',
              'model': 'flash',
              'startDsh': dsh,
            },
          );
        }
        return null;
      },
    );
    chat.apply({
      'id': 'cli-source',
      'host': '本机',
      'agentScope': 'local',
      'cli': true,
      'program': 'CODEX',
      'agent': 'Codex',
      'agentReady': true,
      'installed': true,
      'online': false,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pumpAndSettle();
    await t.tap(find.byTooltip('新对话').last);
    await t.pumpAndSettle();
  }

  testWidgets('新建对话需换渠道时取消原会话和草稿不动', (t) async {
    await open(t);
    expect(find.text('测试渠道二'), findsOneWidget);
    expect(find.text('flash'), findsOneWidget);
    chat.input.text = '未发草稿';
    await t.tap(find.text('取消'));
    await t.pumpAndSettle();
    expect(calls, [
      {'id': 'cli-source'},
    ]);
    expect(chat.id, 'cli-source');
    expect(chat.input.text, '未发草稿');
  });

  testWidgets('新对话在旧账号启动前明确提醒且只交回本次确认', (t) async {
    await open(t, dsh: true);
    expect(find.textContaining('本机 DSH'), findsOneWidget);
    expect(calls, hasLength(1));
    await t.tap(find.text('启动并新建'));
    await t.pumpAndSettle();
    expect(calls, [
      {'id': 'cli-source'},
      {'id': 'cli-source', 'review': 'test-request'},
    ]);
  });

  testWidgets('确认期间切换主机不为原主机新建会话', (t) async {
    await open(t);
    chat.apply({'agentScope': 'other'});
    await t.pump();
    await t.tap(find.text('确认新建'));
    await t.pumpAndSettle();
    expect(calls, hasLength(1));
  });

  testWidgets('相同授权新建会话无需额外确认', (t) async {
    await open(t, ask: false);
    expect(calls, [
      {'id': 'cli-source'},
    ]);
    expect(find.text('确认新建'), findsNothing);
  });
}
