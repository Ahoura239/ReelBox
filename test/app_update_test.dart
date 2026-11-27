import 'dart:convert';
import 'dart:io';

import 'package:dio/dio.dart';

import 'api_service_test.dart' show StubAdapter, jsonBody;

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/app_update.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  SharedPreferences.setMockInitialValues({});
  final bytes = utf8.encode('fixture APK bytes; not an installable APK');
  Map<String, dynamic> manifest() => {
    'version_code': 10,
    'version_name': '0.4.6',
    'apk_url':
        '${ApiService.iranBaseUrl.replaceFirst('/api/', '/downloads/')}reelbox-0.4.6.apk',
    'sha256': sha256.convert(bytes).toString(),
    'size_bytes': bytes.length,
    'notes_en': 'Playback fixes',
    'notes_fa': 'رفع اشکال پخش',
  };

  test('accepts only newer valid first-party APK manifests', () {
    final release = AppUpdateRelease.parse(manifest(), installedBuild: 9)!;
    expect(release.versionCode, 10);
    expect(release.notes('fa'), 'رفع اشکال پخش');
    expect(AppUpdateRelease.parse(manifest(), installedBuild: 10), isNull);
    expect(AppUpdateRelease.parse(manifest(), installedBuild: 11), isNull);
    for (final url in [
      'http://reelbox.dartty.top/downloads/a.apk',
      'https://evil.example/downloads/a.apk',
      'https://reelbox.dartty.top:444/downloads/a.apk',
      'https://user@reelbox.dartty.top/downloads/a.apk',
      'https://reelbox.dartty.top/downloads/a.apk?token=x',
      'https://reelbox.dartty.top/downloads/a.apk#frag',
      'https://reelbox.dartty.top/downloads/../a.apk',
      'https://reelbox.dartty.top/downloads/%61.apk',
    ]) {
      expect(
        AppUpdateRelease.parse({
          ...manifest(),
          'apk_url': url,
        }, installedBuild: 9),
        isNull,
        reason: url,
      );
    }
    for (final entry in <MapEntry<String, dynamic>>[
      const MapEntry('version_code', true),
      const MapEntry('version_code', 10.5),
      const MapEntry('version_code', 2100000001),
      const MapEntry('version_name', ''),
      const MapEntry('sha256', 'bad'),
      const MapEntry('size_bytes', 0),
      const MapEntry('size_bytes', 268435457),
      MapEntry('notes_en', 'x' * 1501),
    ]) {
      expect(
        AppUpdateRelease.parse({
          ...manifest(),
          entry.key: entry.value,
        }, installedBuild: 9),
        isNull,
        reason: entry.key,
      );
    }
  });

  test('real API client preserves first-party manifest while content links stay blocked', () async {
    final adapter = StubAdapter((_) => jsonBody({'update': manifest()}));
    final api = ApiService(
      dio: Dio()..httpClientAdapter = adapter,
      baseUrl: 'http://localhost/api/',
    );
    final release = await AppUpdateService(api: api).check(installedBuild: 9);
    expect(release?.apkUrl.toString(), manifest()['apk_url']);
    expect(adapter.requests.single.uri.path, '/api/app-update/');
    await expectLater(api.get('app-update/'), throwsA(isA<ApiException>()));
    await expectLater(
      api.get('${Uri.parse(ApiService.iranBaseUrl).origin}/downloads/evil.apk'),
      throwsA(isA<ApiException>()),
    );
  });

  test('approved download prunes only expired updater-owned files', () async {
    final dir = await Directory.systemTemp.createTemp('reelbox-update-prune-');
    addTearDown(() => dir.delete(recursive: true));
    final updates = await Directory('${dir.path}/updates').create();
    final old = await File('${updates.path}/reelbox-update-8.apk')
        .writeAsBytes(bytes);
    final abandoned = await File('${updates.path}/reelbox-update-7.apk.part')
        .writeAsBytes(bytes);
    final fresh = await File('${updates.path}/reelbox-update-9.apk')
        .writeAsBytes(bytes);
    final unrelated = await File('${updates.path}/unrelated.mp4')
        .writeAsBytes(bytes);
    for (final f in [old, abandoned, unrelated]) {
      await f.setLastModified(DateTime.utc(2000));
    }
    final service = AppUpdateService(
      api: _UpdateApi({}),
      directory: () async => dir,
      body: (_) async => Stream.value(bytes),
    );
    final release = AppUpdateRelease.parse(manifest(), installedBuild: 9)!;
    await service.download(release);
    expect(await old.exists(), isFalse);
    expect(await abandoned.exists(), isFalse);
    expect(
      await fresh.exists(),
      isTrue,
      reason: 'do not revoke a recent installer lease',
    );
    expect(await unrelated.exists(), isTrue);
  });

  test('server-valid multiline unicode notes and long APK basenames remain usable', () {
    final row = {
      ...manifest(),
      'notes_en': 'First fix\nSecond fix\tMore',
      'notes_fa': '🎬' * 1000,
      'apk_url':
          '${Uri.parse(ApiService.iranBaseUrl).origin}/downloads/${'a' * 170}.apk',
    };
    expect(AppUpdateRelease.parse(row, installedBuild: 9), isNotNull);
  });

  test(
    'API manifest transport rejects oversized responses before parsing',
    () async {
      final adapter = StubAdapter(
        (_) => ResponseBody.fromString(
          '{"update":null,"extra":"${'x' * (70 * 1024)}"}',
          200,
          headers: {
            Headers.contentTypeHeader: ['application/json'],
          },
        ),
      );
      final api = ApiService(
        dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/',
      );
      await expectLater(api.appUpdate(), throwsA(isA<ApiException>()));
    },
  );

  test(
    'checks the API route and tolerates absence without a download',
    () async {
      final api = _UpdateApi({'update': manifest()});
      final service = AppUpdateService(api: api);
      expect((await service.check(installedBuild: 9))!.versionCode, 10);
      expect(api.paths, ['app-update/']);
      api.response = {'update': null};
      expect(await service.check(installedBuild: 9), isNull);
      api.response = {'update': 'invalid'};
      expect(await service.check(installedBuild: 9), isNull);
    },
  );

  test(
    'streams exact bytes then verifies size and SHA before installer handoff',
    () async {
      final dir = await Directory.systemTemp.createTemp('reelbox-update-test-');
      addTearDown(() => dir.delete(recursive: true));
      final release = AppUpdateRelease.parse(manifest(), installedBuild: 9)!;
      final service = AppUpdateService(
        api: _UpdateApi({}),
        directory: () async => dir,
        body: (_) async =>
            Stream.fromIterable([bytes.sublist(0, 8), bytes.sublist(8)]),
      );
      final progress = <int>[];
      final file = await service.download(
        release,
        onProgress: (received, total) => progress.add(received),
      );
      expect(await file.readAsBytes(), bytes);
      expect(progress.last, bytes.length);
      expect(await File('${file.path}.part').exists(), isFalse);
      MethodCall? installed;
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(const MethodChannel('org.reelbox/update'), (
            call,
          ) async {
            installed = call;
            return 'installer_opened';
          });
      addTearDown(
        () => TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
            .setMockMethodCallHandler(
              const MethodChannel('org.reelbox/update'),
              null,
            ),
      );
      expect(await service.install(file, release), 'installer_opened');
      expect(installed!.method, 'installUpdate');
      expect((installed!.arguments as Map)['sha256'], release.sha256Hex);
      expect((installed!.arguments as Map)['versionCode'], 10);
    },
  );

  test('real HTTP streams exact bytes and refuses redirects', () async {
    await HttpOverrides.runWithHttpOverrides(() async {
      final dir = await Directory.systemTemp.createTemp('reelbox-update-http-');
      final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
      var redirect = false;
      var hits = 0;
      final worker = server.listen((request) async {
        hits++;
        if (redirect) {
          request.response.statusCode = 302;
          request.response.headers.set(
            'location',
            'http://127.0.0.1:${server.port}/redirected.apk',
          );
        } else {
          request.response.headers.contentType = ContentType.binary;
          request.response.add(bytes.sublist(0, 8));
          await request.response.flush();
          request.response.add(bytes.sublist(8));
        }
        await request.response.close();
      });
      final dio = Dio();
      dio.interceptors.add(
        InterceptorsWrapper(
          onRequest: (options, handler) {
            // Test-only transport rewrite; production still dispatches the validated HTTPS URL.
            expect(options.uri.toString(), manifest()['apk_url']);
            expect(options.followRedirects, isFalse);
            options.path = 'http://127.0.0.1:${server.port}/fixture.apk';
            handler.next(options);
          },
        ),
      );
      try {
        final service = AppUpdateService(
          api: _UpdateApi({}),
          dio: dio,
          directory: () async => dir,
        );
        final release = AppUpdateRelease.parse(manifest(), installedBuild: 9)!;
        final file = await service.download(release);
        expect(await file.readAsBytes(), bytes);
        redirect = true;
        await expectLater(
          service.download(release),
          throwsA(isA<AppUpdateException>()),
        );
        expect(hits, 2, reason: 'the redirect must never be followed');
        expect(
          await dir.list(recursive: true).where((e) => e is File).toList(),
          isEmpty,
        );
      } finally {
        dio.close(force: true);
        await server.close(force: true);
        await worker.cancel();
        await dir.delete(recursive: true);
      }
    }, _RealHttp());
  });

  test(
    'wrong digest, short and oversized streams remove partial and final APKs',
    () async {
      final dir = await Directory.systemTemp.createTemp('reelbox-update-test-');
      addTearDown(() => dir.delete(recursive: true));
      final release = AppUpdateRelease.parse(manifest(), installedBuild: 9)!;
      for (final chunks in [
        [List<int>.filled(bytes.length, 0)],
        [bytes.sublist(0, 3)],
        [
          bytes,
          [1],
        ],
      ]) {
        final service = AppUpdateService(
          api: _UpdateApi({}),
          directory: () async => dir,
          body: (_) async => Stream.fromIterable(chunks),
        );
        await expectLater(
          service.download(release),
          throwsA(isA<AppUpdateException>()),
        );
        expect(
          await dir.list(recursive: true).where((e) => e is File).toList(),
          isEmpty,
        );
      }
    },
  );
}

class _RealHttp extends HttpOverrides {}

class _UpdateApi extends ApiService {
  _UpdateApi(this.response);
  dynamic response;
  final paths = <String>[];
  @override
  Future<dynamic> appUpdate() async {
    paths.add('app-update/');
    return response;
  }
}
