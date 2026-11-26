import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:media_kit/media_kit.dart';
import 'package:reelbox/data/models.dart';
import 'package:reelbox/media/player_page.dart';
import 'package:reelbox/media/media_platform.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:shared_preferences/shared_preferences.dart';

class _Streams implements PlayerStream {
  final positions = StreamController<Duration>.broadcast();
  final durations = StreamController<Duration>.broadcast();
  final playingEvents = StreamController<bool>.broadcast();
  final completedEvents = StreamController<bool>.broadcast();
  @override
  Stream<Duration> get position => positions.stream;
  @override
  Stream<Duration> get duration => durations.stream;
  @override
  Stream<bool> get playing => playingEvents.stream;
  @override
  Stream<bool> get completed => completedEvents.stream;
  @override
  Stream<bool> get buffering => const Stream.empty();
  @override
  Stream<Tracks> get tracks => const Stream.empty();
  @override
  Stream<String> get error => const Stream.empty();
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
  Future<void> close() async {
    await positions.close();
    await durations.close();
    await playingEvents.close();
    await completedEvents.close();
  }
}

class _Engine implements Player {
  @override
  final _Streams stream = _Streams();
  @override
  PlayerState get state =>
      PlayerState(tracks: Tracks(subtitle: subtitleTracks));
  List<SubtitleTrack> subtitleTracks = const [
    SubtitleTrack('auto', null, null),
    SubtitleTrack('no', null, null),
  ];
  final calls = <String>[];
  final opens = <Media>[];
  Completer<void>? pendingSeek;
  @override
  PlatformPlayer? platform;
  @override
  Future<void> open(Playable playable, {bool play = true}) async {
    final m = playable as Media;
    opens.add(m);
    calls.add('open:$play');
  }

  @override
  Future<void> play() async {
    calls.add('play');
    stream.playingEvents.add(true);
  }

  @override
  Future<void> pause() async {
    calls.add('pause');
    stream.playingEvents.add(false);
  }

  @override
  Future<void> seek(Duration position) async {
    calls.add('seek:${position.inSeconds}');
    stream.positions.add(position);
    await pendingSeek?.future;
  }

  @override
  Future<void> setRate(double value) async {
    calls.add('rate:$value');
  }

  @override
  Future<void> setVolume(double value) async {
    calls.add('volume:$value');
  }

  @override
  Future<void> setVideoTrack(VideoTrack value) async {
    calls.add('video:${value.id}');
  }

  @override
  Future<void> setSubtitleTrack(SubtitleTrack value) async {
    calls.add('subtitle:${value.id}');
  }

  @override
  Future<void> dispose() async {
    calls.add('dispose');
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _HeldCompletionState extends AppState {
  final completionSaved = Completer<void>();
  final release = Completer<void>();
  @override
  Future<void> recordWatch(
    TitleRecord title, {
    int? episodeId,
    String episodeTitle = '',
    String sourceUrl = '',
    double positionSeconds = 0,
    double durationSeconds = 0,
    bool completed = false,
  }) async {
    await super.recordWatch(
      title,
      episodeId: episodeId,
      episodeTitle: episodeTitle,
      sourceUrl: sourceUrl,
      positionSeconds: positionSeconds,
      durationSeconds: durationSeconds,
      completed: completed,
    );
    if (completed) {
      if (!completionSaved.isCompleted) completionSaved.complete();
      await release.future;
    }
  }
}

class _HeldSourceSaveState extends _HeldCompletionState {
  bool holdSourceSave = false;
  final sourceSaveStarted = Completer<void>();
  final releaseSourceSave = Completer<void>();
  Completer<void>? laterSourceSave;

  @override
  Future<void> recordWatch(
    TitleRecord title, {
    int? episodeId,
    String episodeTitle = '',
    String sourceUrl = '',
    double positionSeconds = 0,
    double durationSeconds = 0,
    bool completed = false,
  }) async {
    final hold = holdSourceSave && !completed;
    final later = !completed ? laterSourceSave : null;
    if (hold) holdSourceSave = false;
    await super.recordWatch(
      title,
      episodeId: episodeId,
      episodeTitle: episodeTitle,
      sourceUrl: sourceUrl,
      positionSeconds: positionSeconds,
      durationSeconds: durationSeconds,
      completed: completed,
    );
    if (hold) {
      sourceSaveStarted.complete();
      await releaseSourceSave.future;
    }
    await later?.future;
  }
}

void main() {
  for (final transition in ['dispatch', 'save failure', 'overlapping selection']) {
    testWidgets(
      'old EOF during manual source-save wait cannot skip the requested episode: $transition',
      (tester) async {
        final app = _HeldSourceSaveState();
        final engine = _Engine();
        const one = EpisodeRecord(
          id: 11,
          title: 'First',
          sources: [MediaSource(url: 'https://media.test/1.mp4')],
        );
        const two = EpisodeRecord(
          id: 12,
          title: 'Second',
          sources: [MediaSource(url: 'https://media.test/2.mp4')],
        );
        const three = EpisodeRecord(
          id: 13,
          title: 'Third',
          sources: [MediaSource(url: 'https://media.test/3.mp4')],
        );
        addTearDown(() async {
          if (!app.releaseSourceSave.isCompleted) app.releaseSourceSave.complete();
          if (app.laterSourceSave?.isCompleted == false) {
            app.laterSourceSave!.complete();
          }
          if (!app.release.isCompleted) app.release.complete();
          await tester.pumpWidget(const SizedBox());
          await tester.pumpAndSettle();
          await engine.stream.close();
          app.dispose();
        });
        await app.updateSettings(AppSettings());
        await tester.pumpWidget(
          AppScope(
            state: app,
            child: MaterialApp(
              home: PlayerPage(
                title: const TitleRecord(id: 2, title: 'Series'),
                source: one.sources.single,
                episode: one,
                playlist: const [one, two, three],
                playerFactory: () => engine,
                videoControllerFactory: (_) => null,
              ),
            ),
          ),
        );
        await tester.pump(const Duration(milliseconds: 100));
        engine.stream.durations.add(const Duration(seconds: 600));
        engine.stream.positions.add(const Duration(seconds: 599));
        await tester.pump();
        app.holdSourceSave = true;
        await tester.tap(find.byTooltip('Next episode'));
        await tester.pump();
        expect(app.sourceSaveStarted.isCompleted, isTrue);
        expect(engine.opens, hasLength(1));

        // The old decoder finishes AFTER selection begins, while its checkpoint
        // still belongs to episode one and the requested open cannot dispatch.
        engine.stream.completedEvents.add(true);
        await tester.pump();
        if (transition == 'overlapping selection') {
          app.laterSourceSave = Completer<void>();
          await tester.tap(find.byTooltip('Next episode'));
          await tester.pump();
        }
        if (transition == 'save failure') {
          app.releaseSourceSave.completeError(StateError('Fixture save failure'));
        } else {
          app.releaseSourceSave.complete();
        }
        await tester.pump(const Duration(milliseconds: 100));
        if (transition == 'overlapping selection') {
          expect(engine.opens, hasLength(1));
          // The superseded open's finally must not clear the newer open's gate.
          engine.stream.completedEvents.add(true);
          await tester.pump();
          app.laterSourceSave!.complete();
          await tester.pump(const Duration(milliseconds: 100));
        }
        if (transition != 'save failure') {
          expect(engine.opens.last.uri, two.sources.single.url);
        } else {
          expect(engine.opens, hasLength(1));
        }
        app.release.complete();
        await tester.pump(const Duration(milliseconds: 100));
        expect(app.isEpisodeWatched(2, one.id), isFalse);
        if (transition == 'save failure') {
          // A rejected transition leaves episode one active, not permanently
          // completion-blocked: its next genuine EOF must still advance normally.
          engine.stream.completedEvents.add(true);
          await tester.pump(const Duration(milliseconds: 100));
        }
        expect(
          engine.opens.map((media) => media.uri),
          [one.sources.single.url, two.sources.single.url],
          reason: 'Old EOF must not advance from the newly selected episode',
        );
        expect(find.text('Second'), findsOneWidget);
        expect(app.isEpisodeWatched(2, one.id), transition == 'save failure');
        expect(app.isEpisodeWatched(2, two.id), isFalse);
      },
    );
  }

  testWidgets('fallback pending seek to 100 percent is not a genuine EOF', (
    tester,
  ) async {
    final app = AppState();
    final engine = _Engine();
    addTearDown(() async {
      if (engine.pendingSeek?.isCompleted == false) {
        engine.pendingSeek!.complete();
      }
      await tester.pumpWidget(const SizedBox());
      await tester.pumpAndSettle();
      await engine.stream.close();
      app.dispose();
    });
    await app.updateSettings(AppSettings(closeOnCompletion: false));
    await tester.pumpWidget(
      AppScope(
        state: app,
        child: MaterialApp(
          home: PlayerPage(
            title: const TitleRecord(id: 2, title: 'Movie'),
            source: const MediaSource(url: 'https://media.test/film.mp4'),
            playerFactory: () => engine,
            videoControllerFactory: (_) => null,
          ),
        ),
      ),
    );
    await tester.pump(const Duration(milliseconds: 100));
    engine.stream.durations.add(const Duration(seconds: 600));
    engine.stream.positions.add(const Duration(seconds: 590));
    await tester.pump();
    engine.pendingSeek = Completer<void>();
    await tester.sendKeyEvent(LogicalKeyboardKey.arrowRight);
    await tester.pump();
    expect(engine.calls, contains('seek:600'));
    engine.stream.completedEvents.add(true);
    await tester.pump(const Duration(milliseconds: 100));
    expect(app.isEpisodeWatched(2, null), isFalse);
  });

  for (final timing in [(180, 600), (600, 0), (601, 600)]) {
    testWidgets('fallback rejects unconfirmed EOF ${timing.$1}/${timing.$2}', (
      tester,
    ) async {
      final app = AppState();
      final engine = _Engine();
      const one = EpisodeRecord(
        id: 11,
        title: 'First',
        sources: [MediaSource(url: 'https://media.test/1.mp4')],
      );
      const two = EpisodeRecord(
        id: 12,
        title: 'Second',
        sources: [MediaSource(url: 'https://media.test/2.mp4')],
      );
      addTearDown(() async {
        await tester.pumpWidget(const SizedBox());
        await tester.pumpAndSettle();
        await engine.stream.close();
        app.dispose();
      });
      await app.updateSettings(AppSettings());
      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            home: PlayerPage(
              title: const TitleRecord(id: 2, title: 'Series'),
              source: one.sources.single,
              episode: one,
              playlist: const [one, two],
              playerFactory: () => engine,
              videoControllerFactory: (_) => null,
            ),
          ),
        ),
      );
      await tester.pump(const Duration(milliseconds: 100));
      engine.stream.durations.add(Duration(seconds: timing.$2));
      engine.stream.positions.add(Duration(seconds: timing.$1));
      await tester.pump();
      engine.stream.completedEvents.add(true);
      await tester.pump(const Duration(milliseconds: 100));
      expect(engine.opens, hasLength(1));
      expect(app.isEpisodeWatched(2, one.id), isFalse);
      expect(app.history.single.positionSeconds, timing.$1);
    });
  }

  testWidgets(
    'fallback movie marks only explicit near-end EOF and retains raw checkpoint',
    (tester) async {
      final app = AppState();
      final engine = _Engine();
      addTearDown(() async {
        await tester.pumpWidget(const SizedBox());
        await tester.pumpAndSettle();
        await engine.stream.close();
        app.dispose();
      });
      await app.updateSettings(AppSettings(closeOnCompletion: false));
      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            home: PlayerPage(
              title: const TitleRecord(id: 2, title: 'Movie'),
              source: const MediaSource(url: 'https://media.test/film.mp4'),
              playerFactory: () => engine,
              videoControllerFactory: (_) => null,
            ),
          ),
        ),
      );
      await tester.pump(const Duration(milliseconds: 100));
      engine.stream.durations.add(const Duration(seconds: 600));
      engine.stream.positions.add(const Duration(seconds: 600));
      await tester.pump();
      await tester.pump(const Duration(seconds: 10));
      expect(app.isEpisodeWatched(2, null), isFalse);
      engine.stream.positions.add(const Duration(milliseconds: 599250));
      await tester.pump();
      engine.stream.completedEvents.add(true);
      await tester.pump(const Duration(milliseconds: 100));
      expect(app.isEpisodeWatched(2, null), isTrue);
      expect(app.history.single.positionSeconds, 599.25);
    },
  );

  testWidgets(
    'held completion save cannot auto-next over a manually selected episode',
    (tester) async {
      final app = _HeldCompletionState();
      final engine = _Engine();
      const one = EpisodeRecord(
        id: 11,
        title: 'First',
        sources: [MediaSource(url: 'https://media.test/1.mp4')],
      );
      const two = EpisodeRecord(
        id: 12,
        title: 'Second',
        sources: [MediaSource(url: 'https://media.test/2.mp4')],
      );
      const three = EpisodeRecord(
        id: 13,
        title: 'Third',
        sources: [MediaSource(url: 'https://media.test/3.mp4')],
      );
      addTearDown(() async {
        if (!app.release.isCompleted) app.release.complete();
        await tester.pumpWidget(const SizedBox());
        await tester.pumpAndSettle();
        await engine.stream.close();
        app.dispose();
      });
      await app.updateSettings(AppSettings());
      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            home: PlayerPage(
              title: const TitleRecord(id: 2, title: 'Series'),
              source: one.sources.single,
              episode: one,
              playlist: const [one, two, three],
              playerFactory: () => engine,
              videoControllerFactory: (_) => null,
            ),
          ),
        ),
      );
      await tester.pump(const Duration(milliseconds: 100));
      engine.stream.durations.add(const Duration(seconds: 600));
      engine.stream.positions.add(const Duration(seconds: 599));
      await tester.pump();
      engine.stream.completedEvents.add(true);
      await tester.pump(const Duration(milliseconds: 100));
      expect(app.completionSaved.isCompleted, isTrue);
      expect(
        engine.opens,
        hasLength(1),
        reason: 'Must await durable completion save',
      );
      await tester.tap(find.byTooltip('Next episode'));
      await tester.pump(const Duration(milliseconds: 100));
      expect(engine.opens.last.uri, two.sources.single.url);
      app.release.complete();
      await tester.pump(const Duration(milliseconds: 100));
      expect(
        engine.opens,
        hasLength(2),
        reason: 'Stale completion must not skip to episode three',
      );
      expect(app.isEpisodeWatched(2, one.id), isTrue);
      expect(app.isEpisodeWatched(2, two.id), isFalse);
    },
  );

  testWidgets(
    'persisted Stretch dispatches actual fill geometry instead of contain',
    (tester) async {
      final app = AppState();
      final engine = _Engine();
      final fits = <BoxFit>[];
      addTearDown(() async {
        await tester.pumpWidget(const SizedBox());
        await tester.pumpAndSettle();
        await engine.stream.close();
        app.dispose();
      });
      await app.updateSettings(AppSettings(videoFit: 'fill'));
      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            home: PlayerPage(
              title: const TitleRecord(id: 82, title: 'Film'),
              source: const MediaSource(url: 'https://media.test/film.mp4'),
              playerFactory: () => engine,
              videoControllerFactory: (_) => null,
              videoSurfaceBuilder: (fit) {
                fits.add(fit);
                return const SizedBox.expand();
              },
            ),
          ),
        ),
      );
      await tester.pump(const Duration(milliseconds: 100));
      expect(fits.last, BoxFit.fill);
      await tester.tap(find.byTooltip('Fit or fill'));
      await tester.pump();
      expect(fits.last, BoxFit.cover);
      await tester.tap(find.byTooltip('Fit or fill'));
      await tester.pump();
      expect(fits.last, BoxFit.contain);
    },
  );
  setUp(() {
    SharedPreferences.setMockInitialValues({});
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(SystemChannels.platform, (_) async => null);
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(MediaPlatform.channel, (call) async {
          return switch (call.method) {
            'getBrightness' => -1.0,
            'getEffectiveBrightness' => 0.6,
            'getVolume' => 0.5,
            'castGetState' => <String, dynamic>{'connected': false},
            _ => null,
          };
        });
  });
  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(MediaPlatform.channel, null);
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(SystemChannels.platform, null);
  });
  testWidgets(
    'real player controls dispatch to engine and persist fit/subtitle options',
    (tester) async {
      final app = AppState();
      final engine = _Engine();
      addTearDown(() async {
        await tester.pumpWidget(const SizedBox());
        await tester.pumpAndSettle();
        await engine.stream.close();
        app.dispose();
      });
      await app.updateSettings(AppSettings(playbackSpeed: 1.75));
      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            home: PlayerPage(
              title: const TitleRecord(id: 1, title: 'Film'),
              source: const MediaSource(url: 'https://media.test/film.mp4'),
              playerFactory: () => engine,
              videoControllerFactory: (_) => null,
            ),
          ),
        ),
      );
      await tester.pump(const Duration(milliseconds: 100));
      // The native decoder is replaced, not the actual player control dispatch.
      expect(
        find.byType(CircularProgressIndicator),
        findsNothing,
        reason:
            'engine calls: ${engine.calls}; text: ${tester.widgetList<Text>(find.byType(Text)).map((e) => e.data).toList()}',
      );
      expect(engine.calls, containsAllInOrder(['open:false', 'rate:1.75']));
      engine.stream.positions.add(const Duration(seconds: 30));
      engine.stream.durations.add(const Duration(seconds: 600));
      await tester.pump();
      await tester.sendKeyEvent(LogicalKeyboardKey.arrowRight);
      await tester.sendKeyEvent(LogicalKeyboardKey.keyM);
      await tester.pump();
      expect(engine.calls, contains('seek:40'));
      expect(engine.calls, contains('volume:0.0'));
      await tester.tap(find.byTooltip('Fit or fill'));
      await tester.pump(const Duration(milliseconds: 100));
      // The native decoder is replaced, not the actual player control dispatch.
      expect(
        find.byType(CircularProgressIndicator),
        findsNothing,
        reason:
            'engine calls: ${engine.calls}; text: ${tester.widgetList<Text>(find.byType(Text)).map((e) => e.data).toList()}',
      );
      expect(app.prefs.videoFit, 'cover');
      await tester.sendKeyEvent(LogicalKeyboardKey.keyS);
      await tester.pump(const Duration(milliseconds: 100));
      // The native decoder is replaced, not the actual player control dispatch.
      expect(
        find.byType(CircularProgressIndicator),
        findsNothing,
        reason:
            'engine calls: ${engine.calls}; text: ${tester.widgetList<Text>(find.byType(Text)).map((e) => e.data).toList()}',
      );
      expect(app.prefs.subtitleEnabled, false);
      await tester.sendKeyEvent(LogicalKeyboardKey.space);
      await tester.pump();
      await tester.pump(const Duration(seconds: 5));
      expect(find.byTooltip('Player settings'), findsNothing);
      await tester.sendKeyEvent(LogicalKeyboardKey.space);
      await tester.pump();
      expect(engine.calls, containsAllInOrder(['play', 'pause']));
      expect(find.byTooltip('Player settings'), findsOneWidget);
    },
  );
  testWidgets(
    'resume retains history, rewinds dispatch, and next updates episode context',
    (tester) async {
      final app = AppState();
      final engine = _Engine();
      addTearDown(() async {
        await tester.pumpWidget(const SizedBox());
        await tester.pumpAndSettle();
        await engine.stream.close();
        app.dispose();
      });
      const title = TitleRecord(id: 2, title: 'Series');
      const one = EpisodeRecord(
        id: 11,
        title: 'Episode one',
        sources: [MediaSource(url: 'https://media.test/1.mp4')],
      );
      const two = EpisodeRecord(
        id: 12,
        title: 'Episode two',
        sources: [MediaSource(url: 'https://media.test/2.mp4')],
      );
      await app.updateSettings(AppSettings(resumeRewindSeconds: 5));
      await app.recordWatch(
        title,
        episodeId: 11,
        episodeTitle: one.title,
        positionSeconds: 60,
        durationSeconds: 600,
        sourceUrl: one.sources.single.url,
      );
      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            home: PlayerPage(
              title: title,
              source: one.sources.single,
              episode: one,
              playlist: const [one, two],
              playerFactory: () => engine,
              videoControllerFactory: (_) => null,
            ),
          ),
        ),
      );
      await tester.pump(const Duration(milliseconds: 100));
      // The native decoder is replaced, not the actual player control dispatch.
      expect(
        find.byType(CircularProgressIndicator),
        findsNothing,
        reason:
            'engine calls: ${engine.calls}; text: ${tester.widgetList<Text>(find.byType(Text)).map((e) => e.data).toList()}',
      );
      expect(engine.opens.single.start, const Duration(seconds: 55));
      expect(app.history.single.positionSeconds, 60);
      engine.stream.durations.add(const Duration(seconds: 600));
      engine.stream.positions.add(const Duration(seconds: 600));
      await tester.pump();
      engine.stream.completedEvents.add(true);
      await tester.pump(const Duration(milliseconds: 100));
      // The native decoder is replaced, not the actual player control dispatch.
      expect(
        find.byType(CircularProgressIndicator),
        findsNothing,
        reason:
            'engine calls: ${engine.calls}; text: ${tester.widgetList<Text>(find.byType(Text)).map((e) => e.data).toList()}',
      );
      expect(engine.opens.last.uri, two.sources.single.url);
      expect(find.text('Episode two'), findsOneWidget);
      expect(app.history.single.positionSeconds, 600);
      expect(app.isEpisodeWatched(title.id, one.id), isTrue);
      expect(app.isEpisodeWatched(title.id, two.id), isFalse);
    },
  );
}
