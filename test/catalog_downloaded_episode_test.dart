import 'dart:io';

import 'package:background_downloader/background_downloader.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/models.dart';
import 'package:reelbox/media/download_service.dart';
import 'package:reelbox/media/media_platform.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:reelbox/ui/catalog.dart';

import 'catalog_widget_test.dart' show CatalogApi, mountCatalog;

class _StoredDownloads implements PersistentStorage {
  final records = <TaskRecord>[];

  @override
  Future<void> initialize() async {}
  @override
  Future<List<TaskRecord>> retrieveAllTaskRecords() async => records;
  @override
  Future<List<Task>> retrieveAllPausedTasks() async => [];
  @override
  Future<void> removeResumeData(String? id) async {}
  @override
  Future<void> removePausedTask(String? id) async {}
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

const _title = TitleRecord(id: 7, title: 'Fixture detail', type: 'serie');

class _SeriesApi extends CatalogApi {
  _SeriesApi() {
    series = true;
  }

  @override
  Future<List<SeasonRecord>> seasons(int id) async {
    final season = (await super.seasons(id)).single;
    return [
      SeasonRecord(
        id: season.id,
        title: season.title,
        episodes: [
          ...season.episodes,
          const EpisodeRecord(
            id: 53,
            title: 'Episode 3',
            sources: [
              MediaSource(quality: '720p', url: 'https://media.example/3.mp4'),
            ],
          ),
          const EpisodeRecord(id: 54, title: 'Episode 4'),
          const EpisodeRecord(
            id: 55,
            title: 'Episode 5',
            sources: [
              MediaSource(quality: '720p', url: 'https://media.example/5.mp4'),
            ],
          ),
        ],
      ),
    ];
  }
}

void main() {
  testWidgets(
    'series playback resumes local episodes and skips unusable downloads',
    (tester) async {
      final messenger = tester.binding.defaultBinaryMessenger;
      const pathProvider = MethodChannel('plugins.flutter.io/path_provider');
      const nativeDownloader = MethodChannel(
        'com.bbflight.background_downloader',
      );
      const connectivity = MethodChannel(
        'dev.fluttercommunity.plus/connectivity',
      );
      const events = MethodChannel(
        'dev.fluttercommunity.plus/connectivity_status',
      );
      final root = Directory.systemTemp.createTempSync('catalog-episode-');
      addTearDown(() => root.deleteSync(recursive: true));
      messenger.setMockMethodCallHandler(pathProvider, (_) async => root.path);
      messenger.setMockMethodCallHandler(connectivity, (_) async => ['wifi']);
      messenger.setMockMethodCallHandler(events, (_) async => null);
      messenger.setMockMethodCallHandler(nativeDownloader, (call) async {
        return switch (call.method) {
          'requireWiFi' => true,
          'popResumeData' || 'popStatusUpdates' || 'popProgressUpdates' => '{}',
          'allTasks' => <String>[],
          _ => null,
        };
      });
      final calls = <Map<dynamic, dynamic>>[];
      var autoNext = true;
      String? rejectedFile;
      messenger.setMockMethodCallHandler(MediaPlatform.channel, (call) async {
        if (call.method != 'openNativePlayer') return null;
        calls.add(call.arguments as Map);
        final completed = autoNext && calls.length < 3;
        return {
          'positionMs': completed ? 1200000 : 0,
          'durationMs': 1200000,
          'opened': calls.last['url'] != rejectedFile,
          'completed': completed,
        };
      });
      final app = await mountCatalog(
        tester,
        _SeriesApi(),
        const TitlePage(title: _title),
      );
      addTearDown(app.dispose);
      await app.recordWatch(
        _title,
        episodeId: 51,
        sourceUrl: 'https://media.example/1.mp4',
        positionSeconds: 60,
        durationSeconds: 1200,
      );
      expect(app.prefs.defaultQuality, 'ask');

      final storage = _StoredDownloads();
      String save(
        int episode, {
        String? url,
        bool missing = false,
        TitleRecord title = _title,
      }) {
        final task = createDirectDownloadTask(
          id: 'saved-${storage.records.length}',
          title: title,
          source: MediaSource(
            url: url ?? 'https://old.example/episode-$episode.mp4',
            quality: '1080p',
            type: 'mp4',
          ),
          preferences: AppSettings(),
          episode: EpisodeRecord(id: episode),
        );
        final file = File('${root.path}/offline/${task.filename}');
        if (!missing) {
          file.parent.createSync(recursive: true);
          file.writeAsBytesSync([1, 2, 3, 4]);
        }
        storage.records.add(TaskRecord(task, TaskStatus.complete, 1, 4));
        return file.path;
      }

      final first = save(51);
      final second = save(52);
      save(52, url: 'https://media.example/2.mp4', missing: true);
      save(53, missing: true);
      save(
        53,
        title: const TitleRecord(id: 8, title: 'Other series', type: 'serie'),
      );
      final fourth = save(54);
      rejectedFile = save(55, url: 'https://media.example/5.mp4');
      final downloader = await tester.runAsync(() async {
        final downloader = FileDownloader(persistentStorage: storage);
        await downloader.ready;
        await DownloadService.instance.initialize();
        return downloader;
      });
      addTearDown(() => downloader?.destroy());
      expect(DownloadService.instance.items, hasLength(storage.records.length));

      await tester.ensureVisible(find.text('Season 1'));
      await tester.tap(find.text('Season 1'));
      await tester.pumpAndSettle();
      await tester.ensureVisible(find.text('Episode 1'));
      await tester.tap(find.text('Episode 1'));
      await tester.pumpAndSettle();
      Finder inEpisode(int id, Finder control) => find.descendant(
        of: find.byKey(ValueKey('episode:$id')),
        matching: control,
      );
      Future<void> tap(Finder finder) async {
        await tester.ensureVisible(finder);
        await tester.tap(finder);
      }

      Future<void> waitForCalls(int count) async {
        for (var attempt = 0; attempt < 50 && calls.length < count; attempt++) {
          await tester.runAsync(
            () => Future<void>.delayed(const Duration(milliseconds: 10)),
          );
          await tester.pump(const Duration(milliseconds: 30));
        }
      }

      await tap(inEpisode(51, find.byKey(const ValueKey('play-preferred'))));
      await waitForCalls(3);
      expect(find.text('Choose a source'), findsNothing);
      expect(calls.map((call) => call['url']), [
        first,
        second,
        'https://media.example/3.mp4',
      ]);
      expect(calls.first['positionMs'], 55000);
      expect(
        app.history.where((entry) => entry.episodeId == 52).single.sourceUrl,
        'https://old.example/episode-52.mp4',
      );
      await tester.pumpAndSettle();

      autoNext = false;
      await tap(inEpisode(51, find.byTooltip('Play')));
      await waitForCalls(4);
      expect(calls.last['url'], first);
      await tester.pumpAndSettle();

      await tap(find.text('Episode 4'));
      await tester.pumpAndSettle();
      await tap(inEpisode(54, find.text('Play offline')));
      await waitForCalls(5);
      expect(calls.last['url'], fourth);
      await tester.pumpAndSettle();

      await tap(find.text('Episode 5'));
      await tester.pumpAndSettle();
      await tap(inEpisode(55, find.byKey(const ValueKey('play-preferred'))));
      await waitForCalls(6);
      await tester.pumpAndSettle();
      expect(calls.last['url'], rejectedFile);
      expect(
        calls,
        hasLength(6),
        reason: 'A decoder rejection must not start streaming by itself',
      );
      await tap(find.text('Stream instead'));
      await waitForCalls(7);
      expect(calls.last['url'], 'https://media.example/5.mp4');
      await tester.pumpAndSettle();
    },
    variant: TargetPlatformVariant.only(TargetPlatform.android),
  );
}
