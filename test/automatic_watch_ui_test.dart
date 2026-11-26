import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/models.dart';
import 'package:reelbox/ui/library.dart';
import 'package:reelbox/ui/catalog.dart';

import 'catalog_widget_test.dart' show CatalogApi, mountCatalog;

void main() {
  for (final locale in ['en', 'fa']) {
    testWidgets(
      'automatic episode status retains manual watched controls in $locale',
      (tester) async {
        final state = await mountCatalog(
          tester,
          CatalogApi()..series = true,
          const TitlePage(
            title: TitleRecord(id: 7, title: 'Series', type: 'serie'),
          ),
        );
        addTearDown(state.dispose);
        await state.updateSettings(state.prefs.copyWith(locale: locale));
        await state.recordWatch(
          const TitleRecord(id: 7, title: 'Series', type: 'serie'),
          episodeId: 51,
          episodeTitle: 'Episode 1',
          positionSeconds: 599,
          durationSeconds: 600,
          completed: true,
        );
        await tester.pumpAndSettle();
        await tester.ensureVisible(find.text('Season 1'));
        await tester.tap(find.text('Season 1'));
        await tester.pumpAndSettle();
        final markUnwatched = locale == 'fa'
            ? 'علامت ناتماشاشده'
            : 'Mark unwatched';
        final markWatched = locale == 'fa' ? 'علامت تماشاشده' : 'Mark watched';
        expect(find.byTooltip(markUnwatched), findsOneWidget);
        expect(find.byTooltip(markWatched), findsOneWidget);
        await tester.ensureVisible(find.byTooltip(markUnwatched));
        await tester.tap(find.byTooltip(markUnwatched));
        await tester.pumpAndSettle();
        expect(state.isEpisodeWatched(7, 51), isFalse);
        expect(find.byTooltip(markUnwatched), findsNothing);
        expect(find.byTooltip(markWatched), findsNWidgets(2));
      },
    );
    testWidgets('movie detail displays automatic durable watched in $locale', (
      tester,
    ) async {
      final state = await mountCatalog(
        tester,
        CatalogApi(),
        const TitlePage(
          title: TitleRecord(id: 7, title: 'Movie', type: 'movie'),
        ),
      );
      addTearDown(state.dispose);
      await state.updateSettings(state.prefs.copyWith(locale: locale));
      await state.recordWatch(
        const TitleRecord(id: 7, title: 'Movie', type: 'movie'),
        positionSeconds: 599,
        durationSeconds: 600,
        completed: true,
      );
      await tester.pumpAndSettle();
      expect(find.byKey(const Key('movie-watched-status')), findsOneWidget);
      expect(
        find.text(locale == 'fa' ? 'تماشاشده' : 'Watched'),
        findsOneWidget,
      );
    });

    testWidgets(
      'library movie history displays automatic durable watched in $locale',
      (tester) async {
        final state = await mountCatalog(
          tester,
          CatalogApi(),
          const LibraryPage(),
        );
        addTearDown(state.dispose);
        await state.updateSettings(state.prefs.copyWith(locale: locale));
        await state.recordWatch(
          const TitleRecord(id: 7, title: 'Movie', type: 'movie'),
          positionSeconds: 599,
          durationSeconds: 600,
          completed: true,
        );
        await tester.pumpAndSettle();
        await tester.tap(
          find.textContaining(locale == 'fa' ? 'ادامه تماشا (' : 'Continue ('),
        );
        await tester.pumpAndSettle();
        expect(
          find.text(locale == 'fa' ? 'تماشاشده' : 'Watched'),
          findsOneWidget,
        );
      },
    );

    testWidgets('library episode history labels durable watched in $locale', (
      tester,
    ) async {
      final state = await mountCatalog(
        tester,
        CatalogApi(),
        const LibraryPage(),
      );
      addTearDown(state.dispose);
      await state.updateSettings(state.prefs.copyWith(locale: locale));
      const title = TitleRecord(id: 7, title: 'Series', type: 'serie');
      const episode = EpisodeRecord(id: 51, title: 'First');
      await state.setEpisodeWatched(title, episode, true);
      await state.recordWatch(
        title,
        episodeId: episode.id,
        episodeTitle: episode.title,
        positionSeconds: 599,
        durationSeconds: 600,
      );
      await tester.pumpAndSettle();
      await tester.tap(
        find.textContaining(locale == 'fa' ? 'ادامه تماشا (' : 'Continue ('),
      );
      await tester.pumpAndSettle();
      expect(
        find.text(locale == 'fa' ? 'تماشاشده' : 'Watched'),
        findsOneWidget,
      );
    });
  }
}
