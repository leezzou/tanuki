// 与 Android 宿主共用色值、字号和转场时长。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

const _pageTime = Duration(milliseconds: 180);
const _panelTime = Duration(milliseconds: 240);

AnimationStyle panelMotion(BuildContext context) =>
    MediaQuery.disableAnimationsOf(context)
    ? AnimationStyle.noAnimation
    : const AnimationStyle(
        duration: _panelTime,
        reverseDuration: _pageTime,
        curve: Curves.easeOutCubic,
        reverseCurve: Curves.easeInCubic,
      );

class _PageMotion extends PageTransitionsBuilder {
  const _PageMotion();

  @override
  Duration get transitionDuration => _pageTime;

  @override
  Widget buildTransitions<T>(
    PageRoute<T> route,
    BuildContext context,
    Animation<double> animation,
    Animation<double> secondaryAnimation,
    Widget child,
  ) {
    if (route.isFirst || MediaQuery.disableAnimationsOf(context)) return child;
    final progress = animation.drive(CurveTween(curve: Curves.easeOutCubic));
    return FadeTransition(
      opacity: progress,
      child: SlideTransition(
        position: progress.drive(
          Tween(begin: const Offset(0, .015), end: Offset.zero),
        ),
        child: child,
      ),
    );
  }
}

// 透明 AppBar 会按透明黑估算图标亮度，统一使用真正承载页面的主题色。
SystemUiOverlayStyle systemBars(Brightness brightness, Color canvas) {
  final icons = brightness == Brightness.dark
      ? Brightness.light
      : Brightness.dark;
  return SystemUiOverlayStyle(
    statusBarColor: canvas,
    statusBarIconBrightness: icons,
    statusBarBrightness: brightness,
    systemNavigationBarColor: canvas,
    systemNavigationBarIconBrightness: icons,
  );
}

ThemeData douyaTheme(Brightness brightness) {
  // 中性色取自 Magpie v0.1.7100 的 app.css（MIT，Copyright (c) 2026 yetone）。
  // 保留豆芽的操作色和选中语义，区分卡片外框与组内分隔线。
  final dark = brightness == Brightness.dark;
  final canvas = dark ? const Color(0xff1a1a1e) : const Color(0xfff4f4f6);
  final surface = dark ? const Color(0xff232327) : Colors.white;
  final inset = dark ? const Color(0xff1f1f23) : const Color(0xfff9f9fb);
  final pill = dark ? const Color(0xff2d2d33) : const Color(0xfff1f1f4);
  final ink = dark ? const Color(0xffededf1) : const Color(0xff1c1c21);
  final secondary = dark ? const Color(0xffb9b9c1) : const Color(0xff4b4b53);
  final muted = dark ? const Color(0xff9c9ca6) : const Color(0xff68686f);
  final green = dark ? const Color(0xff79ddbb) : const Color(0xff09654e);
  final line = dark ? const Color(0xff333339) : const Color(0xffe3e3e8);
  final hairline = dark ? const Color(0xff2c2c32) : const Color(0xffececf0);
  final tint = dark ? const Color(0xff133d31) : const Color(0xffe3f5ed);
  final colors = ColorScheme.fromSeed(seedColor: green, brightness: brightness)
      .copyWith(
        surface: surface,
        surfaceContainerLowest: inset,
        surfaceContainerLow: inset,
        surfaceContainer: pill,
        surfaceContainerHigh: pill,
        surfaceContainerHighest: pill,
        onSurface: ink,
        onSurfaceVariant: secondary,
        primary: green,
        onPrimary: dark ? const Color(0xff08372b) : Colors.white,
        primaryContainer: tint,
        onPrimaryContainer: green,
        secondaryContainer: tint,
        onSecondaryContainer: green,
        outlineVariant: line,
        outline: muted,
      );
  const control = RoundedRectangleBorder(
    borderRadius: BorderRadius.all(Radius.circular(15)),
  );
  const card = RoundedRectangleBorder(
    borderRadius: BorderRadius.all(Radius.circular(20)),
  );
  final title = TextStyle(
    color: ink,
    fontSize: 20,
    fontWeight: FontWeight.w600,
  );
  final body = TextStyle(color: ink, fontSize: 16, height: 1.45);
  final detail = TextStyle(color: muted, fontSize: 13, height: 1.4);
  return ThemeData(
    useMaterial3: true,
    colorScheme: colors,
    scaffoldBackgroundColor: canvas,
    pageTransitionsTheme: PageTransitionsTheme(
      builders: {
        for (final platform in TargetPlatform.values)
          platform: const _PageMotion(),
      },
    ),
    appBarTheme: AppBarThemeData(
      systemOverlayStyle: systemBars(brightness, canvas),
      backgroundColor: surface,
      foregroundColor: ink,
      scrolledUnderElevation: 0,
      toolbarHeight: 56,
      titleTextStyle: title,
      centerTitle: false,
    ),
    textTheme: TextTheme(
      titleLarge: title,
      titleMedium: body.copyWith(fontWeight: FontWeight.w600),
      bodyMedium: body,
      bodySmall: detail,
    ),
    listTileTheme: ListTileThemeData(
      titleTextStyle: body,
      // 深色选中底上的辅助文字需用更亮的次级色。
      subtitleTextStyle: dark ? detail.copyWith(color: secondary) : detail,
      shape: control,
      selectedTileColor: tint,
      selectedColor: green,
      iconColor: muted,
    ),
    drawerTheme: DrawerThemeData(
      backgroundColor: surface,
      shape: const RoundedRectangleBorder(),
    ),
    cardTheme: CardThemeData(color: surface, shape: card, elevation: 0),
    chipTheme: ChipThemeData(
      shape: control,
      side: BorderSide(color: line),
      backgroundColor: surface,
      selectedColor: tint,
    ),
    filledButtonTheme: FilledButtonThemeData(
      style: FilledButton.styleFrom(
        shape: control,
        minimumSize: const Size(48, 44),
      ),
    ),
    textButtonTheme: TextButtonThemeData(
      style: TextButton.styleFrom(shape: control),
    ),
    outlinedButtonTheme: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        shape: control,
        side: BorderSide(color: line),
      ),
    ),
    dialogTheme: DialogThemeData(
      shape: card,
      backgroundColor: surface,
      titleTextStyle: title,
    ),
    bottomSheetTheme: BottomSheetThemeData(
      backgroundColor: surface,
      dragHandleColor: line,
      shape: const RoundedRectangleBorder(
        borderRadius: BorderRadius.vertical(top: Radius.circular(20)),
      ),
    ),
    inputDecorationTheme: InputDecorationThemeData(
      hintStyle: TextStyle(color: muted, fontSize: 16),
      border: OutlineInputBorder(
        borderRadius: control.borderRadius.resolve(TextDirection.ltr),
      ),
    ),
    dividerTheme: DividerThemeData(color: hairline, thickness: 1, space: 1),
    snackBarTheme: const SnackBarThemeData(
      behavior: SnackBarBehavior.floating,
      shape: control,
    ),
  );
}
