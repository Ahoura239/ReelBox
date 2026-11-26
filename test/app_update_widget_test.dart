import 'dart:async';
import 'dart:io';

import 'package:dio/dio.dart';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/app_update.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:reelbox/ui/app_update.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _Api extends ApiService {
  int checks = 0;
  Completer<dynamic> response = Completer<dynamic>();
  @override
  Future<dynamic> appUpdate() {
    checks++;
    return response.future;
  }
}

class _ConsentUpdateService extends AppUpdateService {
  _ConsentUpdateService(ApiService api) : super(api: api);
  int downloads = 0;
  int installs = 0;
  String? nextInstallResult;
  CancelToken? token;
  Completer<File>? pendingDownload;
  @override
  Future<File> download(
    AppUpdateRelease release, {
    CancelToken? cancelToken,
    void Function(int, int)? onProgress,
  }) async {
    downloads++;
    token = cancelToken;
    return pendingDownload?.future ?? File('/fixture/reelbox-update-10.apk');
  }

  @override
  Future<String> install(File file, AppUpdateRelease release) async {
    installs++;
    if (nextInstallResult != null) return nextInstallResult!;
    return installs == 1 ? 'permission_required' : 'installer_opened';
  }
}

Map<String, dynamic> _manifest() => {
  'update': {
    'version_code': 10,
    'version_name': '0.4.6',
    'apk_url':
        '${Uri.parse(ApiService.iranBaseUrl).origin}/downloads/reelbox-0.4.6.apk',
    'sha256': 'a' * 64,
    'size_bytes': 100,
  },
};

void main() {
  setUp(() {
    SharedPreferences.setMockInitialValues({});
  });
  testWidgets(
    'launch check is nonblocking and notice never repeats on rebuild or resume',
    (tester) async {
      final api = _Api();
      final state = AppState(api: api);
      addTearDown(state.dispose);
      final service = AppUpdateService(api: api);
      Widget tree() => AppScope(
        notifier: state,
        child: MaterialApp(
          home: LaunchUpdatePrompt(
            service: service,
            installedBuild: () async => 9,
            child: const Scaffold(body: Text('Home content')),
          ),
        ),
      );
      await tester.pumpWidget(tree());
      await tester.pump();
      expect(find.text('Home content'), findsOneWidget);
      expect(api.checks, 1);
      api.response.complete({
        'update': {
          'version_code': 10,
          'version_name': '0.4.6',
          'apk_url':
              '${Uri.parse(ApiService.iranBaseUrl).origin}/downloads/reelbox-0.4.6.apk',
          'sha256': 'a' * 64,
          'size_bytes': 100,
          'notes_en': 'Playback fixes',
        },
      });
      await tester.pumpAndSettle();
      expect(find.text('Reelbox 0.4.6 is available'), findsOneWidget);
      await tester.tap(find.text('Not now'));
      await tester.pumpAndSettle();
      await tester.pumpWidget(tree());
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(api.checks, 1);
      expect(find.text('Reelbox 0.4.6 is available'), findsNothing);
    },
    variant: TargetPlatformVariant.only(TargetPlatform.android),
  );
  testWidgets(
    'download requires consent and permission return reuses the verified file',
    (tester) async {
      final api = _Api()..response.complete(_manifest());
      final state = AppState(api: api);
      addTearDown(state.dispose);
      final service = _ConsentUpdateService(api);
      await tester.pumpWidget(
        AppScope(
          notifier: state,
          child: MaterialApp(
            home: LaunchUpdatePrompt(
              service: service,
              installedBuild: () async => 9,
              child: const Text('Home'),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      expect(service.downloads, 0);
      expect(service.installs, 0);
      await tester.tap(find.text('Update'));
      await tester.pumpAndSettle();
      expect(service.downloads, 1);
      expect(service.installs, 1);
      expect(find.textContaining('Allow updates from Reelbox'), findsOneWidget);
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pumpAndSettle();
      expect(api.checks, 1);
      expect(service.installs, 1);
      await tester.tap(find.text('Install update'));
      await tester.pumpAndSettle();
      expect(service.downloads, 1);
      expect(service.installs, 2);
      expect(find.byType(AlertDialog), findsNothing);
    },
    variant: TargetPlatformVariant.only(TargetPlatform.android),
  );

  testWidgets(
    'failed installer verification offers a fresh download instead of a stale file',
    (tester) async {
      final api = _Api()..response.complete(_manifest());
      final state = AppState(api: api);
      addTearDown(state.dispose);
      final service = _ConsentUpdateService(api);
      await tester.pumpWidget(
        AppScope(
          notifier: state,
          child: MaterialApp(
            home: LaunchUpdatePrompt(
              service: service,
              installedBuild: () async => 9,
              child: const Text('Home'),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Update'));
      await tester.pumpAndSettle();
      service.nextInstallResult = 'failed';
      await tester.tap(find.text('Install update'));
      await tester.pumpAndSettle();
      expect(find.text('Update'), findsOneWidget);
      service.nextInstallResult = 'installer_opened';
      await tester.tap(find.text('Update'));
      await tester.pumpAndSettle();
      expect(service.downloads, 2);
    },
    variant: TargetPlatformVariant.only(TargetPlatform.android),
  );

  testWidgets(
    'cancelled download cannot open installer when completion arrives late',
    (tester) async {
      final api = _Api()..response.complete(_manifest());
      final state = AppState(api: api);
      addTearDown(state.dispose);
      final service = _ConsentUpdateService(api)
        ..pendingDownload = Completer<File>();
      await tester.pumpWidget(
        AppScope(
          notifier: state,
          child: MaterialApp(
            home: LaunchUpdatePrompt(
              service: service,
              installedBuild: () async => 9,
              child: const Text('Home'),
            ),
          ),
        ),
      );
      await tester.pumpAndSettle();
      await tester.tap(find.text('Update'));
      await tester.pump();
      await tester.tap(find.text('Cancel'));
      // Complete before the closing animation disposes the still-mounted dialog.
      service.pendingDownload!.complete(File('/fixture/unused.apk'));
      await tester.pumpAndSettle();
      expect(service.token!.isCancelled, isTrue);
      expect(service.installs, 0);
      expect(tester.takeException(), isNull);
    },
    variant: TargetPlatformVariant.only(TargetPlatform.android),
  );

  testWidgets('failed launch check stays silent and does not block home', (
    tester,
  ) async {
    final api = _Api();
    final state = AppState(api: api);
    addTearDown(state.dispose);
    await tester.pumpWidget(
      AppScope(
        notifier: state,
        child: MaterialApp(
          home: LaunchUpdatePrompt(
            service: AppUpdateService(api: api),
            installedBuild: () async => 9,
            child: const Text('Home content'),
          ),
        ),
      ),
    );
    await tester.pump();
    api.response.completeError(const ApiException('Service unavailable'));
    await tester.pumpAndSettle();
    expect(find.text('Home content'), findsOneWidget);
    expect(find.byType(AlertDialog), findsNothing);
    expect(tester.takeException(), isNull);
  }, variant: TargetPlatformVariant.only(TargetPlatform.android));
}
