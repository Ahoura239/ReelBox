import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/data/models.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:reelbox/ui/catalog.dart';
import 'package:reelbox/ui/library.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'catalog_widget_test.dart' show CatalogApi, mountCatalog;

class _MisclassifiedCatalog extends CatalogApi {
  @override
  Future<TitleRecord> poster(int id) async => TitleRecord(
    id: id,
    title: 'Fixture detail',
    raw: const {'kind': 'channel'},
  );
}

class _HeldCollectionWrites extends AppState {
  _HeldCollectionWrites() : super(api: CatalogApi());

  Completer<void>? nextWrite;

  @override
  Future<LocalCollection> createCollection(
    String name, {
    TitleRecord? initialTitle,
  }) async {
    await nextWrite?.future;
    return super.createCollection(name, initialTitle: initialTitle);
  }

  @override
  Future<void> setCollectionTitle(
    String collectionId,
    TitleRecord title, {
    required bool included,
  }) async {
    await nextWrite?.future;
    return super.setCollectionTitle(collectionId, title, included: included);
  }
}

Future<_HeldCollectionWrites> _mountHeldWrites(WidgetTester tester) async {
  SharedPreferences.setMockInitialValues({});
  final state = _HeldCollectionWrites();
  addTearDown(state.dispose);
  await state.initialize(discover: false);
  await tester.pumpWidget(
    AppScope(
      state: state,
      child: const MaterialApp(
        home: TitlePage(title: TitleRecord(id: 7, title: 'Fixture')),
      ),
    ),
  );
  await tester.pumpAndSettle();
  await _tap(tester, find.text('Add to collection'));
  return state;
}

Future<void> _tap(WidgetTester tester, Finder finder) async {
  expect(finder, findsOneWidget);
  await tester.ensureVisible(finder);
  await tester.pumpAndSettle();
  await tester.tap(finder);
  await tester.pumpAndSettle();
}

void main() {
  test('published library metadata is deeply immutable across saves', () async {
    SharedPreferences.setMockInitialValues({});
    final state = AppState(api: CatalogApi());
    addTearDown(state.dispose);
    await state.initialize(discover: false);
    await state.toggleSaved(
      const TitleRecord(
        id: 33,
        title: 'Saved film',
        genres: [Tag(id: 1, title: 'Drama')],
        sources: [MediaSource(url: 'https://media.example/saved.mp4')],
        raw: {
          'details': {
            'names': ['Saved film'],
          },
        },
      ),
    );
    final saved = state.saved.single;
    expect(saved.genres.clear, throwsUnsupportedError);
    expect(saved.sources.clear, throwsUnsupportedError);
    expect(
      () => (saved.raw['details']['names'] as List).clear(),
      throwsUnsupportedError,
    );
    await state.createCollection('Weekend');
    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getString(AppState.storageKey), state.exportLibrary());
  });

  for (final kind in ['movie', 'serie']) {
    testWidgets('$kind can be added to existing local collections', (
      tester,
    ) async {
      tester.view.physicalSize = const Size(390, 740);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      final api = CatalogApi()..series = kind == 'serie';
      final state = await mountCatalog(
        tester,
        api,
        TitlePage(
          title: TitleRecord(id: 7, title: 'Fixture', type: kind),
        ),
      );
      addTearDown(state.dispose);
      await state.createCollection('Weekend');
      await state.createCollection('Favorites');
      await state.recordWatch(
        const TitleRecord(id: 8, title: 'Unrelated history'),
        sourceUrl: 'https://media.example/film',
        positionSeconds: 30,
        durationSeconds: 900,
      );
      final history = state.history;
      await tester.pumpAndSettle();

      await _tap(tester, find.text('Add to collection'));
      await _tap(tester, find.text('Weekend'));
      await _tap(tester, find.text('Favorites'));
      expect(
        state.history,
        same(history),
        reason: 'Unchanged history stays canonical',
      );
      expect(
        tester
            .widget<CheckboxListTile>(
              find.widgetWithText(CheckboxListTile, 'Weekend'),
            )
            .value,
        isTrue,
      );
      expect(state.collections.map((c) => c.titles.single.type), [kind, kind]);
      expect(state.saved, isEmpty);
      await _tap(tester, find.text('Done'));

      final restored = AppState(api: api);
      addTearDown(restored.dispose);
      await restored.initialize(discover: false);
      await tester.pumpWidget(
        AppScope(
          state: restored,
          child: const MaterialApp(home: LibraryPage()),
        ),
      );
      await tester.pumpAndSettle();
      await _tap(tester, find.text('Collections (2)'));
      await _tap(tester, find.text('Weekend'));
      expect(find.text('Fixture detail'), findsOneWidget);
      expect(restored.collections.first.titles.single.type, kind);
      await _tap(tester, find.byTooltip('Remove from collection'));
      expect(find.text('No titles yet'), findsOneWidget);
      expect(restored.collections.last.titles.single.id, 7);
    });
  }

  testWidgets('first collection can be created with the title already in it', (
    tester,
  ) async {
    final state = await mountCatalog(
      tester,
      CatalogApi(),
      const TitlePage(title: TitleRecord(id: 7, title: 'Fixture')),
    );
    addTearDown(state.dispose);

    await _tap(tester, find.text('Add to collection'));
    await _tap(tester, find.text('New collection'));
    await _tap(tester, find.text('Cancel'));
    expect(state.collections, isEmpty);

    await _tap(tester, find.text('New collection'));
    await _tap(tester, find.text('Create'));
    expect(find.text('Enter a valid name'), findsOneWidget);
    expect(state.collections, isEmpty);
    await tester.enterText(find.byType(TextField), '  For later  ');
    await _tap(tester, find.text('Create'));
    expect(state.collections.single.name, 'For later');
    expect(state.collections.single.titles.single.id, 7);

    final row = find.widgetWithText(CheckboxListTile, 'For later');
    expect(tester.widget<CheckboxListTile>(row).value, isTrue);
    await _tap(tester, row);
    expect(tester.widget<CheckboxListTile>(row).value, isFalse);
    expect(state.collections.single.titles, isEmpty);
  });

  testWidgets('library can still create a collection without a title', (
    tester,
  ) async {
    final state = await mountCatalog(tester, CatalogApi(), const LibraryPage());
    addTearDown(state.dispose);
    await _tap(tester, find.text('Collections (0)'));
    await _tap(tester, find.text('New collection'));
    await tester.enterText(find.byType(TextField), 'Family night');
    await _tap(tester, find.text('Create'));
    expect(find.text('Collections (1)'), findsOneWidget);
    await _tap(tester, find.text('Family night'));
    expect(find.text('No titles yet'), findsOneWidget);
  });

  testWidgets('Done cannot hide a pending membership error', (tester) async {
    final state = await _mountHeldWrites(tester);
    await state.createCollection('Weekend');
    await tester.pumpAndSettle();
    final write = state.nextWrite = Completer<void>();
    await _tap(tester, find.text('Weekend'));
    await _tap(tester, find.text('Done'));
    expect(find.byType(AlertDialog), findsOneWidget);
    write.completeError(StateError('Storage unavailable'));
    await tester.pumpAndSettle();
    expect(
      find.text('Could not update collections. Please try again.'),
      findsOneWidget,
    );
    expect(state.collections.single.titles, isEmpty);

    state.nextWrite = null;
    await _tap(tester, find.text('Weekend'));
    await _tap(tester, find.text('Done'));
    expect(find.byType(AlertDialog), findsNothing);
    expect(state.collections.single.titles.single.id, 7);
  });

  testWidgets('Back and the barrier cannot hide pending creation', (
    tester,
  ) async {
    final state = await _mountHeldWrites(tester);
    await _tap(tester, find.text('New collection'));
    await tester.enterText(find.byType(TextField), 'Weekend');
    final write = state.nextWrite = Completer<void>();
    await _tap(tester, find.text('Create'));
    await tester.binding.handlePopRoute();
    await tester.tapAt(const Offset(4, 4));
    await tester.pumpAndSettle();
    expect(find.text('Name your collection'), findsOneWidget);
    write.completeError(StateError('Storage unavailable'));
    await tester.pumpAndSettle();
    expect(
      find.text('Could not create the collection. Try again.'),
      findsOneWidget,
    );
    expect(state.collections, isEmpty);
    state.nextWrite = null;
    await _tap(tester, find.text('Create'));
    expect(find.text('Weekend'), findsOneWidget);
    expect(state.collections.single.titles.single.id, 7);
  });

  testWidgets('ineligible titles cannot offer a no-op collection action', (
    tester,
  ) async {
    final state = await mountCatalog(
      tester,
      _MisclassifiedCatalog(),
      const TitlePage(title: TitleRecord(id: 7, title: 'Fixture')),
    );
    addTearDown(state.dispose);
    expect(find.text('Fixture detail'), findsOneWidget);
    expect(find.text('Add to collection'), findsNothing);
  });
}
