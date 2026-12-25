// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';

void main() {
  final requests = <(String, Wire)>[];
  late ChatModel chat;
  String? revision;
  const endpoint = 'wss://voice.example/team/v1/realtime';

  Future<void> mount(
    WidgetTester tester, {
    bool remote = false,
    bool empty = false,
  }) async {
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(370, 720);
    addTearDown(tester.view.reset);
    requests.clear();
    revision = 'first';
    chat = ChatModel(
      dispatch: (method, args) async {
        requests.add((method, args));
        if (method == 'voiceChannels')
          return [
            if (!empty)
              {
                'id': 'synthetic',
                if (revision != null) 'revision': revision,
                'editRevision': 'edit-$revision',
                'name': '测试渠道',
                'endpoint': endpoint,
                'noAuth': false,
              },
          ];
        return null;
      },
    );
    chat.apply({
      'id': 'current',
      'remote': remote,
      'online': true,
      'agent': 'DSH',
      'live': true,
    });
    await tester.pumpWidget(DouyaApp(chat: chat));
    await tester.tap(find.byTooltip('语音通话'));
    await tester.pumpAndSettle();
    expect(requests, isEmpty);
  }

  Future<void> tap(WidgetTester tester, String text) async {
    final f = find.text(text).last;
    await tester.ensureVisible(f);
    await tester.pumpAndSettle();
    await tester.tap(f);
    await tester.pumpAndSettle();
  }

  testWidgets('必须选择本机渠道并确认音频接收方才请求实时通话', (tester) async {
    await mount(tester);
    await tap(tester, '实时语音');
    expect(requests.single.$1, 'voiceChannels');
    expect(
      tester
          .widget<FilledButton>(find.widgetWithText(FilledButton, '开始实时语音'))
          .onPressed,
      isNull,
    );
    await tap(tester, '选择语音渠道');
    await tap(tester, '测试渠道');
    expect(find.text(endpoint), findsOneWidget);
    await tap(tester, '开始实时语音');
    await tap(tester, '取消');
    expect(requests.length, 1);
    await tap(tester, '开始实时语音');
    await tap(tester, '确认并连接');
    expect(requests.last.$1, 'call');
    expect(requests.last.$2, {
      'id': 'current',
      'realtime': {
        'id': 'synthetic',
        'revision': 'first',
        'editRevision': 'edit-first',
        'name': '测试渠道',
        'endpoint': endpoint,
        'noAuth': false,
        'model': 'gpt-realtime-2.1',
      },
    });
    chat.apply({'voice': 'speaking', 'duplex': true, 'hearing': true});
    await tester.pumpAndSettle();
    expect(find.text('可以直接开口打断'), findsOneWidget);
    await tester.tap(find.byTooltip('打断'));
    await tester.tap(find.byTooltip('静音'));
    await tester.tap(find.byTooltip('挂断'));
    await tester.pumpAndSettle();
    expect(requests.map((e) => e.$1), [
      'voiceChannels',
      'call',
      'interrupt',
      'mute',
      'hangup',
    ]);
  });
  testWidgets('缺失连接版本的渠道不可选，重新选择只传新授权', (tester) async {
    await mount(tester);
    revision = null;
    await tap(tester, '实时语音');
    expect(find.text('选择语音渠道'), findsNothing);
    revision = 'first';
    await tap(tester, '实时语音');
    await tap(tester, '选择语音渠道');
    await tap(tester, '测试渠道');
    revision = 'second';
    await tap(tester, '实时语音');
    expect(find.text(endpoint), findsNothing);
    await tap(tester, '选择语音渠道');
    await tap(tester, '测试渠道');
    await tap(tester, '开始实时语音');
    await tap(tester, '确认并连接');
    final request = requests.singleWhere((e) => e.$1 == 'call').$2;
    expect(request['realtime'], containsPair('revision', 'second'));
    expect(request['realtime'], containsPair('editRevision', 'edit-second'));
  });

  testWidgets('远程对话不读取本机渠道并保留原语音模式', (tester) async {
    await mount(tester, remote: true);
    expect(find.text('实时语音'), findsNothing);
    await tap(tester, '开始通话');
    expect(requests.single.$1, 'call');
    expect(requests.single.$2, {'id': 'current'});
  });
  testWidgets('没有兼容的渠道时显示设置入口，返回原模式不启动录音', (tester) async {
    await mount(tester, empty: true);
    await tap(tester, '实时语音');
    expect(find.text('管理模型渠道'), findsOneWidget);
    await tap(tester, '当前助手');
    expect(requests.single.$1, 'voiceChannels');
  });
}
