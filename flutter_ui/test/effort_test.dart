// ignore: deprecated_member_use
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  late List<(String, Wire)> sent;
  bool reject = false;
  const fields = <String, dynamic>{
    'cli': true,
    'live': true,
    'program': 'CODEX',
    'agent': 'Codex',
    'currentModel': 'deepseek-flash',
    'currentChannelId': 'c',
    'effortAvailable': true,
    'effortMarker': 'token:0',
  };
  Future<ChatModel> open(WidgetTester tester, [Wire change = const {}]) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(320, 630);
    addTearDown(tester.view.reset);
    sent = [];
    reject = false;
    final chat = ChatModel(
      dispatch: (name, data) async {
        if (name == 'send' || name == 'recoverContext') {
          sent.add((name, data));
          if (reject) throw PlatformException(code: 'unavailable');
        }
      },
    );
    chat.apply({'id': 'bean', 'title': '草稿', ...fields, ...change});
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.pumpAndSettle();
    return chat;
  }

  Future<void> choose(WidgetTester tester, String label) async {
    await tester.tap(find.byTooltip('本轮思考强度'));
    await tester.pumpAndSettle();
    final row = find.text(label).last;
    await tester.ensureVisible(row);
    await tester.tap(row);
    await tester.pumpAndSettle();
  }

  testWidgets('思考强度只改变本轮，不改变渠道，发送成功后恢复默认', (tester) async {
    final chat = await open(tester);
    chat.edit('只读检查');
    await tester.pump();
    for (final item in [
      ('关闭', 'none'),
      ('低', 'low'),
      ('高', 'high'),
      ('最高', 'max'),
    ]) {
      await choose(tester, item.$1);
      expect(chat.requestedEffort, item.$2);
      expect(sent, isEmpty);
    }
    await tester.tap(find.byTooltip('发送'));
    await tester.pumpAndSettle();
    expect(sent.single.$2, containsPair('effortMarker', 'token:0'));
    expect(sent.single.$2, containsPair('reasoningEffort', 'max'));
    expect(sent.single.$2['text'], '只读检查');
    expect(chat.requestedEffort, isNull);
    await chat.action('send', {'text': '下一轮'});
    expect(sent.last.$2, isNot(contains('reasoningEffort')));
    expect(sent.last.$2, isNot(contains('effortMarker')));
    expect(tester.takeException(), isNull);
  });
  testWidgets('切换会话或撤销渠道使在途弹层失效，其他模型不显示', (tester) async {
    final chat = await open(tester);
    await tester.tap(find.byTooltip('本轮思考强度'));
    await tester.pumpAndSettle();
    chat.apply({'effortMarker': 'other:1'});
    await tester.pump();
    await tester.tap(find.text('低').last);
    await tester.pumpAndSettle();
    expect(chat.requestedEffort, isNull);
    await choose(tester, '高');
    chat.apply({'agentChannelBlocked': true});
    await tester.pumpAndSettle();
    expect(find.byTooltip('本轮思考强度'), findsNothing);
    expect(chat.requestedEffort, isNull);
    for (final item in <Wire>[
      {'program': 'CLAUDE'},
      {'remote': true},
      {'live': false},
      {'cli': false},
      {'currentModel': 'other'},
      {'effortAvailable': false},
    ]) {
      chat.apply({
        'id': 'bean',
        'agentChannelBlocked': false,
        ...fields,
        ...item,
      }, replace: true);
      await tester.pump();
      expect(find.byTooltip('本轮思考强度'), findsNothing);
    }
    expect(sent, isEmpty);
  });
  testWidgets('发送失败保留本轮选择，续接失败时只打开新对话', (tester) async {
    final chat = await open(tester);
    await choose(tester, '关闭');
    reject = true;
    expect(await chat.tryAction('send', {'text': '你好'}), isFalse);
    expect(chat.requestedEffort, 'none');
    reject = false;
    chat.apply({
      'error': '无法续接',
      'contextMarker': 'token:1',
      'effortMarker': 'token:1',
    });
    await tester.pumpAndSettle();
    expect(chat.requestedEffort, isNull);
    await tester.tap(find.text('新建对话').last);
    await tester.pumpAndSettle();
    expect(sent.last, isA<(String, Wire)>());
    expect(sent.last.$1, 'recoverContext');
    expect(sent.last.$2, {'id': 'bean', 'marker': 'token:1'});
    expect(sent.where((e) => e.$1 == 'send'), hasLength(1));
  });
}
