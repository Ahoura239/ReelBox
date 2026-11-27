import 'dart:async';
import 'dart:io';

import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/app_update.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:reelbox/ui/app_update.dart';

class _Updates extends AppUpdateService {
  _Updates(this.websiteSigned) : super(api: ApiService());
  final bool websiteSigned;
  final response = Completer<AppUpdateRelease?>();
  int checks = 0;
  int downloads = 0;
  int installs = 0;
  int storeOpens = 0;

  @override
  Future<bool> canUseWebsiteUpdates() async => websiteSigned;

  @override
  Future<bool> openFDroid() async {
    storeOpens++;
    return true;
  }

  @override
  Future<AppUpdateRelease?> check({required int installedBuild}) {
    checks++;
    return response.future;
  }

  @override
  Future<File> download(
    AppUpdateRelease release, {
    CancelToken? cancelToken,
    void Function(int, int)? onProgress,
  }) async {
    downloads++;
    return File('/fixture/reelbox-update-22.apk');
  }

  @override
  Future<String> install(File file, AppUpdateRelease release) async {
    installs++;
    return 'installer_opened';
  }
}

final _release = AppUpdateRelease.parse({
  'version_code': 22,
  'version_name': '0.5.6',
  'apk_url': 'https://reelbox.dartty.top/downloads/reelbox-0.5.6.apk',
  'sha256': 'a' * 64,
  'size_bytes': 100,
}, installedBuild: 21)!;

Future<void> _mount(WidgetTester tester, _Updates updates) async {
  final state = AppState(api: updates.api);
  addTearDown(state.dispose);
  await tester.pumpWidget(
    AppScope(
      notifier: state,
      child: MaterialApp(
        home: Scaffold(
          body: AppUpdateTile(service: updates, installedBuild: () async => 21),
        ),
      ),
    ),
  );
  await tester.pumpAndSettle();
}

void main() {
  testWidgets('manual check and separate consent before download', (
    tester,
  ) async {
    final updates = _Updates(true);
    await _mount(tester, updates);
    expect(updates.checks, 0);
    await tester.tap(find.text('Check for updates'));
    await tester.pump();
    expect(updates.checks, 1);
    updates.response.complete(_release);
    await tester.pumpAndSettle();
    expect(updates.downloads, 0);
    expect(find.textContaining('bypasses F-Droid’s checks'), findsOneWidget);
    await tester.tap(find.text('Not now'));
    await tester.pumpAndSettle();
    expect(updates.downloads, 0);
    await tester.tap(find.text('Check for updates'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Download update'));
    await tester.pumpAndSettle();
    expect(updates.downloads, 1);
    expect(updates.installs, 1);
    expect(find.byType(AlertDialog), findsNothing);
  });

  testWidgets('different signing key never contacts the website update feed', (
    tester,
  ) async {
    final updates = _Updates(false);
    await _mount(tester, updates);
    await tester.tap(find.text('Check for updates'));
    await tester.pumpAndSettle();
    expect(updates.checks, 0);
    expect(updates.downloads, 0);
    expect(find.textContaining('F-Droid app'), findsOneWidget);
    expect(updates.storeOpens, 0);
    await tester.tap(find.text('Open F-Droid'));
    await tester.pumpAndSettle();
    expect(updates.storeOpens, 1);
    expect(updates.checks, 0);
  });

  testWidgets('current build gets a result without an install prompt', (
    tester,
  ) async {
    final updates = _Updates(true)..response.complete(null);
    await _mount(tester, updates);
    await tester.tap(find.text('Check for updates'));
    await tester.pumpAndSettle();
    expect(find.text('No update available'), findsOneWidget);
    expect(find.text('Download update'), findsNothing);
  });
}
