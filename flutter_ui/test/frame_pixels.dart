import 'dart:ui' as ui;
import 'package:flutter/rendering.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_test/flutter_test.dart';

/// 直接读取绘制结果，即使元素仍在树中，透明或被裁剪的文字也不计数。
Future<int> textInk(WidgetTester tester, GlobalKey screen, Rect bounds) async {
  final boundary =
      screen.currentContext!.findRenderObject()! as RenderRepaintBoundary;
  return (await tester.runAsync(() async {
    final image = await boundary.toImage(pixelRatio: 1);
    try {
      final bytes = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
      final rect = bounds.intersect(
        Offset.zero & Size(image.width.toDouble(), image.height.toDouble()),
      );
      var count = 0;
      for (var y = rect.top.ceil(); y < rect.bottom.floor(); y++) {
        for (var x = rect.left.ceil(); x < rect.right.floor(); x++) {
          final i = (y * image.width + x) * 4;
          if (bytes!.getUint8(i + 3) > 200 && bytes.getUint8(i + 1) < 130) {
            count++;
          }
        }
      }
      return count;
    } finally {
      image.dispose();
    }
  }))!;
}
