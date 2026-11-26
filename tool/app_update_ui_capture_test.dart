// Opt-in host pixels, not Android-device installation evidence.
import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:package_info_plus/package_info_plus.dart';
import 'package:reelbox/app.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _UpdateUiApi extends ApiService {
  @override
  Future<Map<String, dynamic>> home() async => {'genres': [], 'slides': []};
  @override
  Future<dynamic> get(String path, {Map<String, dynamic>? query}) async => {
    'banners': [],
  };
  @override
  Future<dynamic> appUpdate() async => {
    'update': {
      'version_code': 10,
      'version_name': '0.4.6',
      'apk_url':
          '${Uri.parse(ApiService.iranBaseUrl).origin}/downloads/reelbox-0.4.6-arm64.apk',
      'size_bytes': 87000000,
      'sha256': 'a' * 64,
      'notes_en': 'Faster home loading and improved native audio resampling',
      'notes_fa': 'بارگذاری روان‌تر خانه و اصلاح بازنمونه‌برداری صدا',
    },
  };
}

void main() {
  testWidgets('launch updater fits English and Persian phone layouts', (
    tester,
  ) async {
    await tester.runAsync(() async {
      final bytes = await File(
        '/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf',
      ).readAsBytes();
      for (final name in ['Roboto', 'Ahem']) {
        await (FontLoader(
          name,
        )..addFont(Future.value(bytes.buffer.asByteData()))).load();
      }
      final icons = await File(
        '/root/developer-tools/flutter/bin/cache/artifacts/material_fonts/MaterialIcons-Regular.otf',
      ).readAsBytes();
      await (FontLoader(
        'MaterialIcons',
      )..addFont(Future.value(icons.buffer.asByteData()))).load();
    });
    // ignore: invalid_use_of_visible_for_testing_member
    PackageInfo.setMockInitialValues(
      appName: 'Reelbox',
      packageName: 'org.reelbox.app',
      version: '0.4.5',
      buildNumber: '9',
      buildSignature: 'fixture',
    );
    tester.view.devicePixelRatio = 1;
    tester.view.physicalSize = const Size(390, 844);
    addTearDown(tester.view.resetDevicePixelRatio);
    addTearDown(tester.view.resetPhysicalSize);
    final output = Directory(
      Platform.environment['REELBOX_SCREENSHOT_DIR'] ??
          '${Directory.current.path}/build/update-ui-verification',
    );
    await tester.runAsync(() => output.create(recursive: true));
    for (final locale in ['en', 'fa']) {
      // ignore: invalid_use_of_visible_for_testing_member
      SharedPreferences.setMockInitialValues({});
      final state = AppState(
        api: _UpdateUiApi(),
        storage: await SharedPreferences.getInstance(),
      );
      await state.initialize(discover: false);
      await state.updateSettings(
        state.prefs.copyWith(
          locale: locale,
          introCompleted: true,
          dataSaver: true,
        ),
      );
      final key = GlobalKey();
      await tester.pumpWidget(
        RepaintBoundary(
          key: key,
          child: MyApp(state: state),
        ),
      );
      await tester.pumpAndSettle();
      expect(find.byType(AlertDialog), findsOneWidget);
      expect(tester.takeException(), isNull);
      final boundary =
          key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
      await tester.runAsync(() async {
        final image = await boundary.toImage(pixelRatio: 2);
        final data = await image.toByteData(format: ui.ImageByteFormat.png);
        await File('${output.path}/update-$locale.png')
            .writeAsBytes(data!.buffer.asUint8List());
        image.dispose();
      });
      await tester.pumpWidget(const SizedBox());
      state.dispose();
    }
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));
}
