import 'dart:async';
import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/api_json.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'api_service_test.dart' show StubAdapter, jsonBody;

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUp(() => SharedPreferences.setMockInitialValues({}));

  test(
    'large payload parser yields pending UI events before completing',
    () async {
      var heartbeat = false;
      final payload = {
        'description': 'A cinema description ' * 20000,
        'value': 7,
      };
      final text = jsonEncode(payload);
      Timer.run(() {
        heartbeat = true;
      });
      final result = await decodeApiJson(text);
      expect(
        heartbeat,
        isTrue,
        reason:
            'large JSON must not be decoded synchronously on the UI isolate',
      );
      expect(result, payload);
    },
  );

  test(
    'small responses preserve BOM/whitespace support and malformed JSON errors',
    () async {
      expect(await decodeApiJson('\uFEFF {"value":7} '), {'value': 7});
      await expectLater(decodeApiJson('{bad'), throwsFormatException);
    },
  );

  test('large response still traverses the real API content policy', () async {
    final payload = {
      'description': 'A cinema description ' * 5000,
      'value': 7,
      'comments': ['hidden'],
      'download': 'https://evil.example/a.apk',
    };
    final adapter = StubAdapter((_) => jsonBody(payload));
    final api = ApiService(
      dio: Dio()..httpClientAdapter = adapter,
      baseUrl: 'http://localhost/api/',
    );
    final result = await api.get('movie/by/1/public/');
    expect(result['value'], 7);
    expect(result['description'], payload['description']);
    expect(result.containsKey('comments'), isFalse);
    expect(result['download'], isNot('https://evil.example/a.apk'));
  });

  test('large malformed JSON is still a safe API error', () async {
    final adapter = StubAdapter(
      (_) => ResponseBody.fromString(
        '{"value":${'x' * (60 * 1024)}}',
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
    await expectLater(
      api.get('movie/by/1/public/'),
      throwsA(isA<ApiException>()),
    );
  });
}
