import 'dart:async';

import 'package:dio/dio.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';

import 'api_service_test.dart' show StubAdapter, jsonBody;

void main() {
  test('unknown queries routes search and POST never share pending work', () async {
    final gate = Completer<void>();
    final adapter = StubAdapter((_) async {
      await gate.future;
      return jsonBody([]);
    });
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    final reads = <Future<dynamic>>[];
    for (var i = 0; i < 2; i++) {
      reads.add(api.get('movie/by/1/public/', query: {'q': 'private'}));
      reads.add(api.get('unknown/public/'));
      reads.add(api.get('movie/by/filtres/private/public/'));
      reads.add(api.search('private'));
      reads.add(api.post('/api-user/newapi/like.php', {'q': 'private'}));
    }
    await Future<void>.delayed(Duration.zero);
    gate.complete();
    await Future.wait(reads);
    expect(adapter.requests, hasLength(10));
  });

  test('failed shared reads are removed and later reads retry normally', () async {
    final gate = Completer<void>();
    var fail = true;
    final adapter = StubAdapter((_) async {
      await gate.future;
      return jsonBody({'id': 1}, status: fail ? 403 : 200);
    });
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    final checks = List.generate(8, (_) => expectLater(
        api.get('movie/by/1/public/'), throwsA(isA<ApiException>())));
    await Future<void>.delayed(Duration.zero);
    gate.complete();
    await Future.wait(checks);
    expect(adapter.requests, hasLength(1));
    fail = false;
    expect((await api.get('movie/by/1/public/'))['id'], 1);
    expect(adapter.requests, hasLength(2));
  });

  test('pending bound bypasses overflow and keeps origins and pages separate', () async {
    final gate = Completer<void>();
    final adapter = StubAdapter((_) async {
      await gate.future;
      return jsonBody([]);
    });
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    final reads = [for (var i = 0; i < 64; i++)
      api.get('movie/by/filtres/0/created/$i/public/')];
    reads.add(api.get('movie/by/filtres/0/created/0/public/'));
    reads.add(api.get('movie/by/filtres/0/created/64/public/'));
    reads.add(api.get('movie/by/filtres/0/created/64/public/'));
    await Future<void>.delayed(Duration.zero);
    await api.setBaseUrl('http://127.0.0.1/api/');
    reads.add(api.get('movie/by/filtres/0/created/0/public/'));
    await Future<void>.delayed(Duration.zero);
    gate.complete();
    await Future.wait(reads);
    expect(adapter.requests, hasLength(67));
    expect(adapter.requests.where((r) => r.uri.host == '127.0.0.1'), hasLength(1));
    await api.get('movie/by/filtres/0/created/0/public/');
    expect(adapter.requests, hasLength(68));
  });

  test('validation still rejects blocked requests while a valid read is pending', () async {
    final gate = Completer<void>();
    final adapter = StubAdapter((_) async {
      await gate.future;
      return jsonBody({'id': 1});
    });
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    final valid = api.get('movie/by/1/public/');
    await expectLater(api.get('movie/by/1/public/', query: {'action': 'comments'}),
        throwsA(isA<ApiException>()));
    await expectLater(api.get('http://evil.test/api/movie/by/1/public/'),
        throwsA(isA<ApiException>()));
    gate.complete();
    await valid;
    expect(adapter.requests, hasLength(1));
  });

  test('tag cache can be disabled for fresh reads and origin changes invalidate it', () async {
    var revision = 1;
    final adapter = StubAdapter((_) => jsonBody([{'id': revision, 'title': 'Tag'}]));
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/', tagCacheMaxAge: Duration.zero);
    expect((await api.genres()).single.id, 1);
    revision = 2;
    expect((await api.genres()).single.id, 2);
    final cached = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    await cached.genres();
    revision = 3;
    await cached.setBaseUrl('http://127.0.0.1/api/');
    expect((await cached.genres()).single.id, 3);
    expect(adapter.requests, hasLength(4));
  });

  test('tag menus expire and stale pending reads cannot repopulate a new origin', () async {
    var revision = 1;
    final adapter = StubAdapter((_) => jsonBody([{'id': revision, 'title': 'Tag'}]));
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/',
        tagCacheMaxAge: const Duration(milliseconds: 1));
    await api.genres();
    revision = 2;
    await Future<void>.delayed(const Duration(milliseconds: 10));
    expect((await api.genres()).single.id, 2);
    final gate = Completer<void>();
    final entered = Completer<void>();
    final pendingAdapter = StubAdapter((request) async {
      if (request.uri.host == 'localhost') {
        entered.complete();
        await gate.future;
        return jsonBody([{'id': 1, 'title': 'Old'}]);
      }
      return jsonBody([{'id': 2, 'title': 'New'}]);
    });
    final switched = ApiService(dio: Dio()..httpClientAdapter = pendingAdapter,
        baseUrl: 'http://localhost/api/');
    final old = switched.genres();
    await entered.future;
    await switched.setBaseUrl('http://127.0.0.1/api/');
    expect((await switched.genres()).single.id, 2);
    gate.complete();
    await old;
    expect((await switched.genres()).single.id, 2);
    expect(pendingAdapter.requests, hasLength(2));
  });

  test('failed and oversized tag lists are not retained', () async {
    var fail = true;
    var large = false;
    final adapter = StubAdapter((_) => jsonBody(large
        ? [{'id': 1, 'title': 'T' * 100000}]
        : [{'id': 1, 'title': 'Tag'}], status: fail ? 403 : 200));
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    await expectLater(api.genres(), throwsA(isA<ApiException>()));
    fail = false;
    await api.genres();
    await api.genres();
    expect(adapter.requests, hasLength(2));
    large = true;
    await api.countries();
    await api.countries();
    expect(adapter.requests, hasLength(4));
  });

  test('reopening genre and country menus reuses only those successful lists', () async {
    final adapter = StubAdapter((_) => jsonBody([{'id': 1, 'title': 'Tag'}]));
    final api = ApiService(dio: Dio()..httpClientAdapter = adapter,
        baseUrl: 'http://localhost/api/');
    final first = await api.genres();
    first.clear();
    for (var i = 0; i < 8; i++) {
      expect((await api.genres()).single.id, 1);
      expect((await api.countries()).single.id, 1);
    }
    expect(adapter.requests, hasLength(2));
  });
  test('concurrent identical metadata reads perform one transport operation', () async {
    final gate = Completer<void>();
    final entered = Completer<void>();
    final adapter = StubAdapter((request) async {
      if (!entered.isCompleted) entered.complete();
      await gate.future;
      return jsonBody({'id': 1, 'title': 'Film', 'nested': {'items': [1]}});
    });
    final api = ApiService(
      dio: Dio()..httpClientAdapter = adapter,
      baseUrl: 'http://localhost/api/',
    );
    final reads = List.generate(12, (_) => api.get('movie/by/1/public/'));
    await entered.future;
    // Drain dispatch microtasks while all response bodies remain gated.
    await Future<void>.delayed(Duration.zero);
    gate.complete();
    final results = await Future.wait(reads);
    expect(adapter.requests, hasLength(1));
    results.first['nested']['items'].add(2);
    expect(results.last['nested']['items'], [1]);
    await api.get('movie/by/1/public/');
    expect(adapter.requests, hasLength(2), reason: 'completed detail reads stay fresh');
  });
}
