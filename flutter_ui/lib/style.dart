// 与 Android 宿主共用色值、字号和转场时长。
// ignore: deprecated_member_use
import 'package:flutter/material.dart';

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

ThemeData douyaTheme(Brightness brightness) {
  final dark = brightness == Brightness.dark;
  final canvas = dark ? const Color(0xff111416) : const Color(0xfff7f8fa);
  final surface = dark ? const Color(0xff1b2023) : Colors.white;
  final ink = dark ? const Color(0xffeef2f4) : const Color(0xff171c22);
  final muted = dark ? const Color(0xffa9b3ba) : const Color(0xff636c77);
  final green = dark ? const Color(0xff79ddbb) : const Color(0xff09654e);
  final line = dark ? const Color(0xff333b40) : const Color(0xffe2e6ea);
  final tint = Color.alphaBlend(
    green.withValues(alpha: dark ? .13 : .08),
    surface,
  );
  final colors = ColorScheme.fromSeed(seedColor: green, brightness: brightness)
      .copyWith(
        surface: surface,
        surfaceContainerLowest: canvas,
        surfaceContainerLow: canvas,
        surfaceContainer: Color.alphaBlend(
          ink.withValues(alpha: .055),
          surface,
        ),
        surfaceContainerHigh: surface,
        surfaceContainerHighest: line,
        onSurface: ink,
        onSurfaceVariant: muted,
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
    borderRadius: BorderRadius.all(Radius.circular(12)),
  );
  const card = RoundedRectangleBorder(
    borderRadius: BorderRadius.all(Radius.circular(16)),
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
      subtitleTextStyle: detail,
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
        borderRadius: BorderRadius.vertical(top: Radius.circular(16)),
      ),
    ),
    inputDecorationTheme: InputDecorationThemeData(
      hintStyle: TextStyle(color: muted, fontSize: 16),
      border: OutlineInputBorder(
        borderRadius: control.borderRadius.resolve(TextDirection.ltr),
      ),
    ),
    dividerTheme: DividerThemeData(color: line, thickness: 1, space: 1),
    snackBarTheme: const SnackBarThemeData(
      behavior: SnackBarBehavior.floating,
      shape: control,
    ),
  );
}
