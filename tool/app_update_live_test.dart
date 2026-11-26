// Explicit opt-in release test: downloads only the first-party APK, never media.
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/app_update.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _LiveUpdateNetwork extends HttpOverrides {}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  test('published update downloads through the real app updater', () async {
    // Explicit opt-in host harness; remote responses are never mocked.
    // ignore: invalid_use_of_visible_for_testing_member
    SharedPreferences.setMockInitialValues({});
    final source = await File('pubspec.yaml').readAsString();
    final version = RegExp(
      r'^version:\s*([^+\s]+)\+(\d+)',
      multiLine: true,
    ).firstMatch(source)!;
    final code = int.parse(version[2]!);
    await HttpOverrides.runWithHttpOverrides(() async {
      final directory = await Directory.systemTemp.createTemp(
        'reelbox-live-update-',
      );
      try {
        final service = AppUpdateService(
          api: ApiService(),
          directory: () async => directory,
        );
        final release = await service.check(installedBuild: code - 1);
        expect(release, isNotNull);
        expect(release!.versionCode, code);
        expect(release.versionName, version[1]);
        final file = await service.download(release);
        expect(await file.length(), release.sizeBytes);
        expect(await service.check(installedBuild: code), isNull);
        stdout.writeln(
          jsonEncode({
            'version_code': release.versionCode,
            'version_name': release.versionName,
            'downloaded_bytes': await file.length(),
            'verified_sha256': release.sha256Hex,
            'normal_https': true,
            'installed_version_has_no_notice': true,
            'installer_invoked': false,
            'media_downloaded': false,
          }),
        );
      } finally {
        await directory.delete(recursive: true);
      }
    }, _LiveUpdateNetwork());
  }, timeout: const Timeout(Duration(minutes: 5)));
}
