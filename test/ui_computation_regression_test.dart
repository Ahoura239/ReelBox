import 'dart:convert';

import 'package:dio/dio.dart';
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/app.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/catalog_discovery.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:reelbox/ui/catalog.dart';
import 'package:reelbox/ui/common.dart';
import 'package:reelbox/ui/library.dart';
import 'package:reelbox/data/models.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'api_service_test.dart' show StubAdapter, jsonBody;

class _LocaleWorkState extends AppState {
  int localeReads = 0;
  @override
  String get locale {
    localeReads++;
    return super.locale;
  }
}

void main() {
  testWidgets('fixed app themes survive library changes while theme mode and locale react', (tester) async {
    SharedPreferences.setMockInitialValues({});
    final state = AppState();
    addTearDown(state.dispose);
    await tester.pumpWidget(MyApp(state: state));
    await tester.pumpAndSettle();
    final original = tester.widget<MaterialApp>(find.byType(MaterialApp));
    await state.toggleSaved(const TitleRecord(id: 812, title: 'Theme fixture'));
    await tester.pumpAndSettle();
    final afterLibrary = tester.widget<MaterialApp>(find.byType(MaterialApp));
    debugPrint('UI_WORK themes after library lightRecreated=${!identical(original.theme, afterLibrary.theme)} darkRecreated=${!identical(original.darkTheme, afterLibrary.darkTheme)}');
    expect(afterLibrary.theme, same(original.theme));
    expect(afterLibrary.darkTheme, same(original.darkTheme));
    expect(state.saved.single.id, 812);
    await state.updateSettings(state.prefs.copyWith(theme: 'light', locale: 'fa'));
    await tester.pumpAndSettle();
    final afterSettings = tester.widget<MaterialApp>(find.byType(MaterialApp));
    expect(afterSettings.theme, same(original.theme));
    expect(afterSettings.darkTheme, same(original.darkTheme));
    expect(afterSettings.themeMode, ThemeMode.light);
    expect(afterSettings.locale, const Locale('fa'));
    expect(find.text('رد شدن'), findsOneWidget);
    expect(find.text('Skip'), findsNothing);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('settings defer offscreen menu choices until scrolled into view', (tester) async {
    tester.view.physicalSize = const Size(390, 844);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    SharedPreferences.setMockInitialValues({});
    final state = _LocaleWorkState();
    addTearDown(state.dispose);
    await tester.pumpWidget(AppScope(state: state, child: const MaterialApp(home: SettingsPage())));
    await tester.pumpAndSettle();
    debugPrint('UI_WORK settings initial localeReads=${state.localeReads}');
    expect(state.localeReads, lessThan(35), reason: 'offscreen dropdown labels must not be computed on menu opening');
    await tester.tap(find.text('Data saver artwork'));
    await tester.pumpAndSettle();
    expect(state.prefs.dataSaver, isTrue);
    await tester.scrollUntilVisible(find.text('Import local library'), 400, scrollable: find.byType(Scrollable).first, maxScrolls: 40);
    await tester.ensureVisible(find.text('Import local library'));
    await tester.pumpAndSettle();
    final importTile = tester.widget<ListTile>(find.ancestor(of: find.text('Import local library'), matching: find.byType(ListTile)));
    expect(importTile.onTap, isNotNull);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });
  testWidgets('artwork decodes at constrained thumbnail width, not fallback width', (tester) async {
    await tester.pumpWidget(const MaterialApp(home: MediaQuery(
      data: MediaQueryData(devicePixelRatio: 2),
      child: Center(child: SizedBox(width: 62, height: 88,
        child: MediaArtwork(url: 'https://example.test/poster.jpg'),
      )),
    )));
    final image = tester.widget<Image>(find.byType(Image));
    final provider = image.image as ResizeImage;
    debugPrint('UI_WORK artwork decodeWidth=${provider.width} target=124');
    expect(provider.width, 124);
    expect(tester.getSize(find.byType(MediaArtwork)), const Size(62, 88));
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets('artwork respects tight slots smaller than its requested width', (tester) async {
    await tester.pumpWidget(const MaterialApp(home: MediaQuery(
      data: MediaQueryData(devicePixelRatio: 2),
      child: Center(child: SizedBox(width: 62, height: 88,
        child: MediaArtwork(url: 'https://example.test/poster.jpg', width: 132),
      )),
    )));
    final provider = tester.widget<Image>(find.byType(Image)).image as ResizeImage;
    debugPrint('UI_WORK artwork requested=132 slot=62 decodeWidth=${provider.width} target=124');
    expect(provider.width, 124);
    expect(tester.getSize(find.byType(MediaArtwork)), const Size(62, 88));
    await tester.pumpWidget(const SizedBox());
  });

  for (final actors in [true, false]) {
    testWidgets('paged ${actors ? 'actors' : 'subjects'} build only nearby entries', (tester) async {
      tester.view.physicalSize = const Size(390, 844);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      SharedPreferences.setMockInitialValues({});
      final pages = <int>[];
      final adapter = StubAdapter((request) {
        final page = int.parse(request.uri.queryParameters['pageno']!);
        pages.add(page);
        return jsonBody(page == 1 ? List.generate(160, (i) => {
          'id': i + 1, 'name': 'Person ${i + 1}', 'title': 'Subject ${i + 1}',
        }) : []);
      });
      final state = AppState(api: ApiService(dio: Dio()..httpClientAdapter = adapter));
      addTearDown(state.dispose);
      final page = actors ? const ActorsPage() : const SubjectDirectoryPage(kind: DiscoveryDirectory.themes);
      await tester.pumpWidget(AppScope(state: state, child: MaterialApp(home: page)));
      await tester.pumpAndSettle();
      final prefix = actors ? 'Person ' : 'Subject ';
      final entries = find.byWidgetPredicate((w) => w is Text && (w.data?.startsWith(prefix) ?? false));
      debugPrint('UI_WORK directory actors=$actors initial=${entries.evaluate().length} total=160');
      expect(entries.evaluate().length, greaterThan(0));
      expect(entries.evaluate().length, lessThan(28));
      expect(pages, [1]);
      await tester.scrollUntilVisible(find.text('${prefix}160'), 650, scrollable: find.byType(Scrollable).last, maxScrolls: 100);
      await tester.ensureVisible(find.text('${prefix}160'));
      await tester.pumpAndSettle();
      expect(find.text('${prefix}160'), findsOneWidget);
      // Themes are a single complete directory; actors expose raw paging.
      expect(pages, actors ? [1, 2] : [1]);
      expect(entries.evaluate().length, lessThan(28));
      await tester.pumpWidget(const SizedBox());
    });
  }

  for (final compact in [false, true]) {
    testWidgets('watchlist builds only nearby ${compact ? 'rows' : 'posters'}', (tester) async {
      tester.view.physicalSize = const Size(390, 844);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      SharedPreferences.setMockInitialValues({});
      final state = AppState();
      addTearDown(state.dispose);
      await state.updateSettings(state.prefs.copyWith(compactCatalog: compact));
      final backup = jsonDecode(state.exportLibrary()) as Map<String, dynamic>;
      backup['saved'] = List.generate(160, (i) => TitleRecord.fromJson({
        'id': 160 - i, 'type': 'movie', 'title': 'Saved ${160 - i}',
      }).toJson());
      await state.importLibrary(jsonEncode(backup));
      await tester.pumpWidget(AppScope(state: state, child: const MaterialApp(home: LibraryPage())));
      await tester.pumpAndSettle();
      final rows = compact
          ? find.byWidgetPredicate((w) => w.key is ValueKey<String> && (w.key! as ValueKey<String>).value.startsWith('compact-title-row:'))
          : find.byType(PosterCard);
      debugPrint('UI_WORK watchlist compact=$compact initial=${rows.evaluate().length} total=160');
      expect(rows.evaluate().length, greaterThan(0));
      expect(rows.evaluate().length, lessThan(24));
      expect(find.text('Saved 1'), findsNothing);
      await tester.scrollUntilVisible(find.text('Saved 1'), 650, scrollable: find.descendant(of: find.byType(CustomScrollView).first, matching: find.byType(Scrollable)).first, maxScrolls: 100);
      await tester.ensureVisible(find.text('Saved 1'));
      await tester.pumpAndSettle();
      expect(find.text('Saved 1'), findsOneWidget);
      expect(rows.evaluate().length, lessThan(24));
      await tester.pumpWidget(const SizedBox());
    });

    testWidgets('paged catalogue builds only nearby ${compact ? 'rows' : 'posters'}', (tester) async {
      tester.view.physicalSize = const Size(390, 844);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      SharedPreferences.setMockInitialValues({});
      final pages = <int>[];
      final adapter = StubAdapter((request) {
        if (request.uri.path.contains('/all/')) return jsonBody([]);
        final page = int.parse(request.uri.pathSegments[7]);
        pages.add(page);
        return jsonBody(page == 0 ? List.generate(160, (i) => {
          'id': i + 1, 'type': 'movie', 'title': 'Fixture ${i + 1}',
        }) : []);
      });
      final state = AppState(api: ApiService(dio: Dio()..httpClientAdapter = adapter));
      await state.updateSettings(state.prefs.copyWith(compactCatalog: compact));
      addTearDown(state.dispose);
      await tester.pumpWidget(AppScope(state: state, child: const MaterialApp(home: BrowsePage(initialCountry: 9))));
      await tester.pumpAndSettle();
      final visibleRows = compact
          ? find.byWidgetPredicate((w) => w.key is ValueKey<String> && (w.key! as ValueKey<String>).value.startsWith('compact-title-row:'))
          : find.byType(PosterCard);
      final initialCount = visibleRows.evaluate().length;
      debugPrint('UI_WORK paged compact=$compact initial=$initialCount total=160');
      expect(initialCount, greaterThan(0));
      expect(initialCount, lessThan(24), reason: 'offscreen titles must not be laid out eagerly');
      expect(find.text('Fixture 160'), findsNothing);
      expect(pages, [0]);
      final scrollable = find.byType(Scrollable).last;
      await tester.scrollUntilVisible(find.text('Fixture 160'), 650, scrollable: scrollable, maxScrolls: 100);
      await tester.ensureVisible(find.text('Fixture 160'));
      await tester.pumpAndSettle();
      expect(find.text('Fixture 160'), findsOneWidget);
      expect(pages, [0, 1]);
      debugPrint('UI_WORK paged compact=$compact end=${visibleRows.evaluate().length} pages=$pages');
      expect(visibleRows.evaluate().length, lessThan(24));
      await tester.pumpWidget(const SizedBox());
    });
  }
}
