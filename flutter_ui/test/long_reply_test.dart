// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter/foundation.dart' show FlutterTimeline;
import 'package:flutter_test/flutter_test.dart';
import 'package:gpt_markdown/gpt_markdown.dart';
import 'package:tanuki_ui/chat.dart';
import 'package:tanuki_ui/main.dart';
import 'package:val_highlight_flutter/val_highlight_flutter.dart' as syntax;

void main() {
  const question = {'seq': 1, 'user': true, 'text': '解释一下'};
  final body = find.descendant(
    of: find.byType(Conversation),
    matching: find.byType(GptMarkdown),
  );
  final list = find.descendant(
    of: find.byType(Conversation),
    matching: find.byWidgetPredicate((w) => w is ListView),
  );
  String content(WidgetTester t) =>
      t.widgetList<GptMarkdown>(body).map((w) => w.data).join();
  Future<ChatModel> open(
    WidgetTester t,
    String text, {
    bool reduced = false,
    Dispatch? dispatch,
  }) async {
    t.view.devicePixelRatio = 1;
    t.view.physicalSize = const Size(390, 710);
    addTearDown(t.view.reset);
    final chat = ChatModel(dispatch: dispatch ?? (_, _) async {});
    chat.apply({
      'id': 'first',
      'history': [question],
      'running': true,
      'stream': text,
      'reduceMotion': reduced,
    });
    await t.pumpWidget(DouyaApp(chat: chat));
    await t.pump(const Duration(milliseconds: 350));
    return chat;
  }

  testWidgets('长回复持续追加只重绘末段，前文不重复送入 Markdown', (t) async {
    final prefix = List.generate(
      160,
      (i) => '前文第 $i 段 **已确认**。下面是说明和检查过程，逐项核对。\n\n',
    ).join();
    var text = '${prefix}正在输出';
    final chat = await open(t, text);
    final prior = t
        .renderObjectList<RenderParagraph>(
          find.descendant(of: body, matching: find.byType(RichText)),
        )
        .where((p) => p.text.toPlainText().startsWith('前文第 '))
        .take(100)
        .toSet();
    expect(prior, hasLength(100));
    var builds = 0;
    var input = 0;
    var paints = 0;
    final onBuild = debugOnRebuildDirtyWidget;
    final profiling = debugProfileLayoutsEnabled;
    final collection = FlutterTimeline.debugCollectionEnabled;
    debugProfileLayoutsEnabled = true;
    FlutterTimeline.debugCollectionEnabled = true;
    final onPaint = debugOnProfilePaint;
    debugOnRebuildDirtyWidget = (e, wasBuilt) {
      onBuild?.call(e, wasBuilt);
      if (e.widget case final GptMarkdown document) {
        builds++;
        input += document.data.length;
      }
    };
    debugOnProfilePaint = (object) {
      onPaint?.call(object);
      if (prior.contains(object)) paints++;
    };
    try {
      for (var i = 0; i < 72; i++) {
        text += '文';
        chat.apply({'stream': text});
        await t.pump(const Duration(milliseconds: 8));
      }
      await t.pump(const Duration(milliseconds: 48));
    } finally {
      final calls = FlutterTimeline.debugCollect().getAggregated(
        'RenderParagraph',
      );
      debugProfileLayoutsEnabled = profiling;
      FlutterTimeline.debugCollectionEnabled = collection;
      debugPrint('全界面段落布局入口 ${calls.count} 次，含无需重新排版的快速返回');
      debugOnRebuildDirtyWidget = onBuild;
      debugOnProfilePaint = onPaint;
    }
    debugPrint('长文 ${text.length}，构建 $builds，累计输入 $input，前 100 段绘制 $paints');
    expect(content(t), text);
    expect(prior.every((p) => p.attached), isTrue);
    expect(find.bySemanticsLabel(RegExp('前文第 0 段')), findsWidgets);
    expect(find.bySemanticsLabel(RegExp('正在输出')), findsWidgets);
    expect(builds, inInclusiveRange(1, 24));
    expect(paints, 0);
    expect(input, lessThan(text.length * builds ~/ 2));
  });

  testWidgets('从一段增长到多块，选区、上滑阅读位置和停止后全文都保留', (t) async {
    final copied = <String>[];
    final messenger = t.binding.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData')
        copied.add(call.arguments['text'] as String);
      return null;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
    );

    final prefix = '开头标记${'正文' * 550}';
    var text = prefix;
    final chat = await open(t, text, reduced: true);
    final first = t.element(body);
    final area = find.ancestor(
      of: body.last,
      matching: find.byType(SelectableRegion),
    );
    final state = t.state<SelectableRegionState>(area);
    void copy() => state.contextMenuButtonItems
        .firstWhere((button) => button.kind == ContextMenuButtonKind.copy)
        .onPressed!();
    final controller = t.widget<ListView>(list).controller!;
    state.selectAll();
    await t.pump();
    text += '\n\n阅读标记\n\n继续${'阅读' * 130}';
    chat.apply({'stream': text});
    await t.pump();
    expect(t.element(body.first), same(first));
    expect(t.widgetList<GptMarkdown>(body).length, greaterThan(1));
    expect(t.state<SelectableRegionState>(area), same(state));
    copy();
    await t.pump();
    expect(copied.single.length, prefix.length);
    expect(copied.single, prefix);
    controller.jumpTo(120);
    await t.pump();
    final anchor = find.text('阅读标记', findRichText: true);
    final before = t.getTopLeft(anchor).dy;
    expect(before, inInclusiveRange(0, 710));
    for (var i = 0; i < 4; i++) {
      text += '\n\n新段 $i ${'内容' * 180}';
      chat.apply({'stream': text});
      await t.pump();
      expect(t.getTopLeft(anchor).dy, closeTo(before, 1));
    }
    chat.apply({
      'running': false,
      'stream': '',
      'history': [
        question,
        {'seq': 2, 'text': text},
      ],
    });
    await t.pump();
    expect(content(t), text);
    expect(t.getTopLeft(anchor).dy, closeTo(before, 1));
    expect(t.element(body.first), same(first));
    expect(
      t.widgetList<GptMarkdown>(body).every((page) => !page.isStreaming),
      isTrue,
    );
    state.selectAll();
    await t.pump();
    copy();
    await t.pump();
    expect(copied.last, contains('开头标记'));
    expect(copied.last, contains('新段 3'));
  });

  testWidgets('代码内部空行、列表续行、表格和公式不误切，后置定义仍能点开', (t) async {
    final calls = <Wire>[];
    final code = "printf '${'a' * 1050}'\n\nprintf 'complete'";
    final first = '~~~sh\n$code\n~~~\n\n';
    final after =
        '说明段落\n\n- 项目\n\n  缩进续行\n\n> 引用\n\n'
        '| 字段 | 值 |\n| --- | --- |\n| 结果 | 已完成 |\n\n'
        '\\[\nx^2+1\n\\]\n\n[查看文档][site]';
    var text = '$first$after';
    final chat = await open(
      t,
      text,
      reduced: true,
      dispatch: (method, args) async {
        if (method == 'link') calls.add(args);
      },
    );
    expect(t.widget<GptMarkdown>(body.first).data, first);
    final card = t.element(find.byTooltip('复制代码'));
    text +=
        '\n\n${'补充说明' * 300}\n\n[site]: https://example.org/help\n\n[查看文档][site]';
    chat.apply({'stream': text});
    await t.pump();
    expect(content(t), text);
    expect(t.element(find.byTooltip('复制代码')), same(card));
    final link = find.text('查看文档', findRichText: true);
    expect(link, findsNWidgets(2));
    await t.tap(link.last);
    await t.pump();
    expect(calls.single['url'], 'https://example.org/help');
    chat.apply({'stream': '重新生成这段文字。'});
    await t.pump();
    expect(content(t), '重新生成这段文字。');
    expect(find.byTooltip('复制代码'), findsNothing);
  });

  testWidgets('低动态下代码卡切换窄屏和大字号仍可换行、复制', (t) async {
    const code = "print('检查文件变更');\n\nprint('保留原有配置');";
    final chat = await open(t, '~~~dart\n$code\n~~~', reduced: true);
    final messenger = t.binding.defaultBinaryMessenger;
    String? copied;
    messenger.setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData')
        copied = call.arguments['text'] as String;
      return null;
    });
    addTearDown(
      () => messenger.setMockMethodCallHandler(SystemChannels.platform, null),
    );
    t.view.physicalSize = const Size(320, 700);
    chat.apply({'textPercent': 125});
    await t.pump();
    await t.pump(const Duration(milliseconds: 350));
    expect(t.takeException(), isNull);
    await t.tap(find.byTooltip('关闭自动换行'));
    await t.pump();
    await t.tap(find.byTooltip('复制代码'));
    await t.pump();
    expect(copied, code);
  });

  testWidgets('切换深色主题后，已完成段和正在追加的代码与表头同步换色', (t) async {
    final text =
        '${'前文' * 520}\n\n下一段\n\n~~~dart\nprint(1);\n~~~\n\n| 名称 | 值 |\n|---|---|\n| 数值 | 1 |';
    final chat = await open(t, text, reduced: true);
    chat.apply({'theme': 'dark'});
    await t.pump();
    await t.pump(const Duration(milliseconds: 450));
    final ink = Theme.of(t.element(body.last)).colorScheme;
    expect(ink.brightness, Brightness.dark);
    for (final page in t.widgetList<GptMarkdown>(body)) {
      expect(page.style?.color, ink.onSurface);
      expect(
        page.styleSheet?.table?.headerBackground,
        ink.surfaceContainerHighest,
      );
    }
    expect(
      syntax.CodeTheme.brightnessOf(t.element(find.byType(syntax.CodeView))),
      Brightness.dark,
    );
  });

  testWidgets('成批到达的长文不提前显示结论，也不重播已展开的代码卡', (t) async {
    final chat = await open(t, '开始核对');
    final prefix = List.generate(
      42,
      (i) => '前面第 $i 段正文说明内容，补充相关内容帮助理解。\n\n',
    ).join();
    final text = '开始核对\n\n${prefix}核对完毕';
    chat.apply({'stream': text});
    await t.pump(const Duration(milliseconds: 40));
    final lines = t
        .renderObjectList<RenderParagraph>(
          find.descendant(of: body, matching: find.byType(RichText)),
        )
        .map((p) => p.text.toPlainText())
        .join();
    if (lines.contains('核对完毕')) expect(lines, contains('前面第 20 段'));
    expect(content(t), text);
    final code = '~~~dart\n${'print(1);\n' * 16}~~~';
    chat.apply({'stream': code});
    await t.pump(const Duration(milliseconds: 40));
    await t.pump(const Duration(seconds: 1));
    await t.pump(const Duration(seconds: 1));
    await t.tap(find.text('展开代码'));
    await t.pump(const Duration(milliseconds: 260));
    final close = t.element(find.text('收起代码'));
    chat.apply({'stream': '$code\n\n${prefix}核对完毕'});
    await t.pump(const Duration(milliseconds: 40));
    expect(t.element(find.text('收起代码')), same(close));
  });
}
