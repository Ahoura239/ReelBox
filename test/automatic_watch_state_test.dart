import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/models.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:shared_preferences/shared_preferences.dart';
// ignore: depend_on_referenced_packages
import 'package:shared_preferences_platform_interface/shared_preferences_platform_interface.dart';

import 'watch_test_store.dart';

class _LocalApi extends ApiService {
  @override
  Future<void> initialize({bool discover = true}) async {}
}

const _film = TitleRecord(id: 71, title: 'Film');

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  setUp(() => SharedPreferences.setMockInitialValues({}));

  test('failed completion write publishes neither history nor marker and queue recovers', () async {
    final store = WatchTestStore();
    SharedPreferencesStorePlatform.instance = store;
    final state = AppState(api: _LocalApi());
    addTearDown(state.dispose);
    await state.initialize(discover: false);
    var notifications = 0;
    state.addListener(() => notifications++);
    store.failNextWrite = true;
    await expectLater(
      state.recordWatch(
        _film,
        positionSeconds: 599.25,
        durationSeconds: 600,
        completed: true,
      ),
      throwsStateError,
    );
    expect(state.history, isEmpty);
    expect(state.watchedEpisodes, isEmpty);
    expect(notifications, 0);
    expect(store.writes.single['watchedEpisodes'], hasLength(1));
    expect(store.writes.single['history'], hasLength(1));
    expect(await store.getAll(), isEmpty);
    await state.recordWatch(
      _film,
      positionSeconds: 599.25,
      durationSeconds: 600,
      completed: true,
    );
    expect(state.isEpisodeWatched(_film.id, null), isTrue);
    expect(notifications, 1);
    final storage = await SharedPreferences.getInstance();
    await storage.reload();
    final restored = AppState(api: _LocalApi());
    addTearDown(restored.dispose);
    await restored.initialize(discover: false);
    expect(restored.history.single.positionSeconds, 599.25);
    expect(restored.isEpisodeWatched(_film.id, null), isTrue);
  });

  test(
    'confirmed movie completion atomically publishes marker and raw history',
    () async {
      final state = AppState(api: _LocalApi());
      addTearDown(state.dispose);
      await state.updateSettings(AppSettings());
      var notifications = 0;
      state.addListener(() {
        notifications++;
        expect(state.isEpisodeWatched(_film.id, null), isTrue);
        expect(state.history.single.positionSeconds, 599.25);
      });
      await state.recordWatch(
        _film,
        positionSeconds: 599.25,
        durationSeconds: 600,
        completed: true,
      );
      expect(notifications, 1);
      final restored = AppState(api: _LocalApi());
      addTearDown(restored.dispose);
      await restored.initialize(discover: false);
      expect(restored.isEpisodeWatched(_film.id, null), isTrue);
      expect(restored.history.single.positionSeconds, 599.25);
    },
  );

  test(
    'ordinary 100 percent checkpoints do not create watched markers',
    () async {
      final state = AppState(api: _LocalApi());
      addTearDown(state.dispose);
      await state.recordWatch(
        _film,
        positionSeconds: 600,
        durationSeconds: 600,
      );
      expect(state.isEpisodeWatched(_film.id, null), isFalse);
    },
  );

  test(
    'completion is conservative for early unknown and overrun checkpoints',
    () async {
      final state = AppState(api: _LocalApi());
      addTearDown(state.dispose);
      for (final timing in [
        (180.0, 600.0),
        (600.0, 0.0),
        (601.0, 600.0),
        (0.0, 600.0),
      ]) {
        await state.recordWatch(
          _film,
          positionSeconds: timing.$1,
          durationSeconds: timing.$2,
          completed: true,
        );
        expect(state.isEpisodeWatched(_film.id, null), isFalse);
        expect(state.history.single.positionSeconds, timing.$1);
      }
    },
  );

  test('completion isolates episode identity and preserves build10 channel exclusion through import', () async {
    final state = AppState(api: _LocalApi());
    addTearDown(state.dispose);
    const channel = TitleRecord(id: 71, title: 'Channel', type: 'channel');
    await state.recordWatch(
      _film,
      positionSeconds: 599,
      durationSeconds: 600,
      episodeId: 51,
      episodeTitle: 'First',
      completed: true,
    );
    expect(state.isEpisodeWatched(_film.id, null), isFalse);
    expect(state.isEpisodeWatched(_film.id, 52), isFalse);
    expect(state.isEpisodeWatched(_film.id, 51, kind: 'channel'), isFalse);
    await state.recordWatch(
      _film,
      positionSeconds: 599.25,
      durationSeconds: 600,
      completed: true,
    );
    await state.recordWatch(
      channel,
      positionSeconds: 599,
      durationSeconds: 600,
      completed: true,
    );
    await state.recordWatch(
      _film,
      positionSeconds: 10,
      durationSeconds: 600,
      episodeId: 51,
    );
    expect(state.isEpisodeWatched(_film.id, 51), isTrue);
    final exported = state.exportLibrary();
    await state.clearLocalData();
    await state.importLibrary(exported);
    final restored = AppState(api: _LocalApi());
    addTearDown(restored.dispose);
    await restored.initialize(discover: false);
    expect(restored.isEpisodeWatched(_film.id, 51), isTrue);
    expect(restored.isEpisodeWatched(_film.id, null, kind: 'channel'), isFalse);
    expect(restored.isEpisodeWatched(_film.id, null), isTrue);
    expect(restored.isEpisodeWatched(_film.id, 52), isFalse);
    expect(restored.watchedEpisodes, hasLength(2));
  });

  test(
    'movie null-episode watched identity survives import and reload',
    () async {
      final state = AppState(api: _LocalApi());
      addTearDown(state.dispose);
      await state.updateSettings(AppSettings());
      final library = jsonDecode(state.exportLibrary()) as Map<String, dynamic>;
      library['watchedEpisodes'] = [
        {'title': _film.toJson(), 'episodeId': null, 'episodeTitle': ''},
      ];
      await state.importLibrary(jsonEncode(library));
      expect(state.watchedEpisodes.single.episodeId, isNull);
      final restored = AppState(api: _LocalApi());
      addTearDown(restored.dispose);
      await restored.initialize(discover: false);
      expect(restored.watchedEpisodes.single.episodeId, isNull);
    },
  );
}
