import 'dart:async';
import 'dart:collection';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:reelbox/app.dart';
import 'package:reelbox/data/api_service.dart';
import 'package:reelbox/data/models.dart';
import 'package:reelbox/state/app_state.dart';
import 'package:reelbox/ui/catalog.dart';
import 'package:reelbox/ui/common.dart';
import 'package:shared_preferences/shared_preferences.dart';

/// Counts actual visits to raw response rows, not elapsed host/device time.
/// The home widget must still use its real policy/model/rendering pipeline.
class _TrackedRows extends ListBase<Map<String, dynamic>> {
  _TrackedRows(this._rows);
  final List<Map<String, dynamic>> _rows;
  int reads = 0;

  @override
  int get length => _rows.length;
  @override
  set length(int value) => throw UnsupportedError('Read-only fixture');
  @override
  Map<String, dynamic> operator [](int index) {
    reads++;
    return _rows[index];
  }

  @override
  void operator []=(int index, Map<String, dynamic> value) =>
      throw UnsupportedError('Read-only fixture');
}

class _HomeWorkApi extends ApiService {
  _HomeWorkApi({this.shelfCount = 3}) : super(baseUrl: 'http://localhost/api/');
  final int shelfCount;
  final responses = <List<_TrackedRows>>[];
  int get homeCalls => responses.length;
  int get rowReads => responses
      .expand((shelves) => shelves)
      .fold<int>(0, (total, rows) => total + rows.reads);

  @override
  Future<void> initialize({bool discover = true}) async {}

  @override
  Future<dynamic> appUpdate() async => null;

  @override
  Future<Map<String, dynamic>> home() async {
    final revision = homeCalls + 1;
    // Matches server/catalog_api.py:home: three full, 30-title shelves.
    final shelves = List.generate(
      shelfCount,
      (shelf) => _TrackedRows(
        List.generate(
          30,
          (index) => <String, dynamic>{
            'id': revision * 1000 + shelf * 30 + index + 1,
            'type': 'movie',
            'title': 'Release $revision title ${shelf * 30 + index + 1}',
            'description': 'A normal catalogue description.',
            'genres': [
              <String, dynamic>{'id': 1, 'title': 'Drama'},
            ],
          },
        ),
      ),
    );
    responses.add(shelves);
    return <String, dynamic>{
      'genres': List.generate(
        shelfCount,
        (index) => <String, dynamic>{
          'id': -index - 2,
          'title': 'Shelf ${index + 1}',
          'posters': shelves[index],
        },
      ),
      'slides': <dynamic>[],
    };
  }

  @override
  Future<dynamic> get(String path, {Map<String, dynamic>? query}) async =>
      path == 'banners/' ? <String, dynamic>{'banners': []} : [];
  @override
  Future<List<Map<String, dynamic>>> actors({
    int page = 1,
    String search = '',
  }) async => [];
  @override
  Future<List<Tag>> countries() async => [];
}

class _HomeBoundaryApi extends _HomeWorkApi {
  _HomeBoundaryApi(this.load);
  final Future<Map<String, dynamic>> Function() load;
  @override
  Future<Map<String, dynamic>> home() => load();
  @override
  Future<TitleRecord> poster(int id) async =>
      TitleRecord(id: id, title: 'Current detail');
  @override
  Future<List<Tag>> genres() async => [];
  @override
  Future<List<TitleRecord>> catalog({
    String kind = 'movie',
    int genre = 0,
    int country = 0,
    String order = 'created',
    int page = 0,
  }) async => [];
}

void main() {
  testWidgets(
    'home visits response title rows once, reuses them on local changes, and refreshes freshly',
    (tester) async {
      tester.view.physicalSize = const Size(390, 844);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      SharedPreferences.setMockInitialValues({});
      final api = _HomeWorkApi();
      final state = AppState(api: api);
      addTearDown(state.dispose);
      await state.initialize(discover: false);
      await state.updateSettings(
        state.prefs.copyWith(introCompleted: true, dataSaver: true),
      );
      await tester.pumpWidget(MyApp(state: state));
      await tester.pumpAndSettle();
      expect(find.byType(DiscoverPage), findsOneWidget);
      expect(find.text('Release 1 title 1'), findsWidgets);
      expect(api.homeCalls, 1);
      final initialReads = api.rowReads;
      debugPrint('HOME_WORK initial raw-row visits=$initialReads rows=90');
      expect(initialReads, greaterThan(0));
      expect(
        initialReads,
        lessThanOrEqualTo(90),
        reason: 'hero selection, nonempty checks and rail items must not each reparse the same rows',
      );

      await state.toggleSaved(const TitleRecord(id: 9001, title: 'Local save'));
      await tester.pumpAndSettle();
      expect(
        api.rowReads,
        initialReads,
        reason:
            'a local watchlist notification must not traverse home JSON again',
      );
      expect(api.homeCalls, 1);
      expect(state.saved.single.id, 9001);
      await state.updateSettings(
        state.prefs.copyWith(theme: 'light', locale: 'fa'),
      );
      await tester.pumpAndSettle();
      expect(
        api.rowReads,
        initialReads,
        reason: 'theme/locale changes must reuse the prepared home response',
      );
      expect(api.homeCalls, 1);
      expect(
        tester.widget<MaterialApp>(find.byType(MaterialApp)).themeMode,
        ThemeMode.light,
      );
      expect(find.text('داستان بعدی‌ات را پیدا کن.'), findsOneWidget);

      // Exercise the route's real refresh callback without gesture thresholds.
      // No persistent home cache: a deliberate refresh must fetch a new response.
      await tester
          .widget<RefreshIndicator>(
            find
                .descendant(
                  of: find.byType(DiscoverPage),
                  matching: find.byType(RefreshIndicator),
                )
                .first,
          )
          .onRefresh();
      await tester.pumpAndSettle();
      expect(api.homeCalls, 2);
      expect(find.text('Release 2 title 1'), findsWidgets);
      expect(find.text('Release 1 title 1'), findsNothing);
      expect(api.rowReads - initialReads, lessThanOrEqualTo(90));
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox());
    },
  );

  testWidgets('home builds only viewport shelves and reaches its last shelf', (
    tester,
  ) async {
    tester.view.physicalSize = const Size(390, 844);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.resetPhysicalSize);
    addTearDown(tester.view.resetDevicePixelRatio);
    SharedPreferences.setMockInitialValues({});
    final api = _HomeWorkApi(shelfCount: 40);
    final state = AppState(api: api);
    addTearDown(state.dispose);
    await state.initialize(discover: false);
    await state.updateSettings(
      state.prefs.copyWith(introCompleted: true, dataSaver: true),
    );
    await tester.pumpWidget(MyApp(state: state));
    await tester.pumpAndSettle();
    final initialMounted = find.byType(PosterRail).evaluate().length;
    debugPrint('HOME_WORK initial mounted shelves=$initialMounted total=40');
    expect(
      initialMounted,
      inInclusiveRange(1, 5),
      reason: 'vertical rails must build at the owning viewport, not inside one eager Column',
    );
    expect(find.text('Shelf 40'), findsNothing);
    final preparedReads = api.rowReads;
    expect(preparedReads, 1200);
    final scrollable = find
        .descendant(
          of: find.byType(DiscoverPage),
          matching: find.byType(Scrollable),
        )
        .first;
    await tester.scrollUntilVisible(
      find.text('Shelf 1'),
      250,
      scrollable: scrollable,
    );
    await tester.ensureVisible(find.text('Shelf 1'));
    await tester.pumpAndSettle();
    final firstRail = find.byWidgetPredicate(
      (widget) => widget is PosterRail && widget.title == 'Shelf 1',
    );
    final firstHorizontal = find.descendant(
      of: firstRail,
      matching: find.byType(Scrollable),
    );
    await tester.drag(firstHorizontal, const Offset(-650, 0));
    await tester.pumpAndSettle();
    final horizontalOffset = tester
        .state<ScrollableState>(firstHorizontal)
        .position
        .pixels;
    expect(horizontalOffset, greaterThan(0));
    await tester.scrollUntilVisible(
      find.text('Shelf 40'),
      600,
      scrollable: scrollable,
      maxScrolls: 60,
    );
    await tester.ensureVisible(find.text('Shelf 40'));
    await tester.pumpAndSettle();
    expect(find.text('Shelf 40'), findsOneWidget);
    expect(find.text('Release 1 title 1171'), findsOneWidget);
    final endMounted = find.byType(PosterRail).evaluate().length;
    debugPrint('HOME_WORK final mounted shelves=$endMounted total=40');
    expect(endMounted, lessThanOrEqualTo(5));
    expect(api.homeCalls, 1);
    expect(
      api.rowReads,
      preparedReads,
      reason: 'scrolling builds typed shelves without visiting raw JSON again',
    );
    expect(find.text('Shelf 1'), findsNothing);
    await tester.scrollUntilVisible(
      find.text('Shelf 1'),
      -600,
      scrollable: scrollable,
      maxScrolls: 60,
    );
    await tester.ensureVisible(find.text('Shelf 1'));
    await tester.pumpAndSettle();
    expect(
      tester.state<ScrollableState>(firstHorizontal).position.pixels,
      closeTo(horizontalOffset, 1),
    );
    expect(api.rowReads, preparedReads);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });

  testWidgets(
    'prepared home keeps policy, slides, hero precedence and shelf navigation',
    (tester) async {
      tester.view.physicalSize = const Size(390, 844);
      tester.view.devicePixelRatio = 1;
      addTearDown(tester.view.resetPhysicalSize);
      addTearDown(tester.view.resetDevicePixelRatio);
      SharedPreferences.setMockInitialValues({});
      final payload = <String, dynamic>{
        'posters': [
          {'id': 1, 'title': 'Hidden top', 'type': 'channel'},
          {'id': 2, 'title': 'Top spotlight', 'type': 'movie'},
        ],
        'genres': [
          {
            'id': 8,
            'title': 'Telegram vendor',
            'posters': [
              {'id': 3, 'title': 'Hidden shelf title'},
            ],
          },
          {
            'id': 9,
            'title': 'Visible shelf',
            'posters': [
              {'id': 4, 'title': 'Hidden channel', 'type': 'channel'},
              {'id': 5, 'title': 'Telegram promotion'},
              {'id': 6, 'title': 'Visible film', 'type': 'movie'},
            ],
          },
          {'id': 10, 'title': 'Empty shelf', 'posters': []},
        ],
        'slides': [
          {
            'title': 'Safe slide',
            'url': 'https://example.test/story',
            'image': '',
          },
          {
            'title': 'Unsafe destination',
            'url': 'https://t.me/vendor',
            'image': '',
          },
          {
            'title': 'Unsafe artwork',
            'url': 'https://example.test/other',
            'image': 'https://t.me/vendor/art.jpg',
          },
        ],
      };
      final api = _HomeBoundaryApi(() async => payload);
      final state = AppState(api: api);
      addTearDown(state.dispose);
      await state.initialize(discover: false);
      await state.updateSettings(
        state.prefs.copyWith(introCompleted: true, dataSaver: true),
      );
      await tester.pumpWidget(MyApp(state: state));
      await tester.pumpAndSettle();
      expect(find.text('Top spotlight'), findsOneWidget);
      final scrollable = find
          .descendant(
            of: find.byType(DiscoverPage),
            matching: find.byType(Scrollable),
          )
          .first;
      await tester.scrollUntilVisible(
        find.text('Visible shelf'),
        250,
        scrollable: scrollable,
      );
      await tester.ensureVisible(find.text('Visible shelf'));
      await tester.pumpAndSettle();
      final rail = tester.widget<PosterRail>(find.byType(PosterRail));
      expect(rail.title, 'Visible shelf');
      expect(rail.items.map((title) => title.id), [6]);
      expect(rail.onMore, isNotNull);
      expect(find.text('Empty shelf'), findsNothing);
      expect(find.text('Hidden shelf title'), findsNothing);
      expect(find.text('Telegram promotion'), findsNothing);
      final pager = tester.widget<PageView>(find.byType(PageView));
      expect(pager.childrenDelegate.estimatedChildCount, 1);
      final launches = <String>[];
      const channel = MethodChannel('plugins.flutter.io/url_launcher');
      tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(channel, (
        call,
      ) async {
        launches.add(call.arguments['url'] as String);
        return true;
      });
      addTearDown(
        () => tester.binding.defaultBinaryMessenger.setMockMethodCallHandler(
          channel,
          null,
        ),
      );
      final slide = find.descendant(
        of: find.byType(PageView),
        matching: find.byType(InkWell),
      );
      await tester.ensureVisible(slide);
      await tester.tap(slide);
      await tester.pumpAndSettle();
      expect(launches, ['https://example.test/story']);
      // Exercise the exact existing navigation callback with the prepared shelf.
      rail.onMore!();
      await tester.pumpAndSettle();
      final browse = tester.widget<BrowsePage>(find.byType(BrowsePage));
      expect(browse.initialKind, 'mixed');
      expect(browse.initialGenre, 9);
      expect(browse.heading, 'Visible shelf');
      await tester.pageBack();
      await tester.pumpAndSettle();
      // Without top-level posters the first permitted shelf supplies the hero.
      payload.remove('posters');
      await tester
          .widget<RefreshIndicator>(
            find
                .descendant(
                  of: find.byType(DiscoverPage),
                  matching: find.byType(RefreshIndicator),
                )
                .first,
          )
          .onRefresh();
      await tester.pumpAndSettle();
      final vertical = tester.state<ScrollableState>(scrollable);
      vertical.position.jumpTo(0);
      await tester.pumpAndSettle();
      expect(find.text('Top spotlight'), findsNothing);
      await tester.ensureVisible(find.text('Explore title'));
      await tester.tap(find.text('Explore title'));
      await tester.pumpAndSettle();
      expect(tester.widget<TitlePage>(find.byType(TitlePage)).title.id, 6);
      expect(tester.takeException(), isNull);
      await tester.pumpWidget(const SizedBox());
    },
  );

  testWidgets('official home banner stays available while home is pending', (
    tester,
  ) async {
    SharedPreferences.setMockInitialValues({});
    final pending = Completer<Map<String, dynamic>>();
    final api = _HomeBoundaryApi(() => pending.future);
    final state = AppState(api: api);
    addTearDown(state.dispose);
    await state.initialize(discover: false);
    await state.updateSettings(
      state.prefs.copyWith(introCompleted: true, dataSaver: true),
    );
    await tester.pumpWidget(MyApp(state: state));
    await tester.pump();
    expect(find.text('ReelBox updates'), findsOneWidget);
    expect(find.byKey(const Key('home-banner-telegram')), findsOneWidget);
    expect(find.text('Movies'), findsWidgets);
    pending.complete({'genres': []});
    await tester.pumpAndSettle();
    expect(find.text('ReelBox updates'), findsOneWidget);
    expect(tester.takeException(), isNull);
    await tester.pumpWidget(const SizedBox());
  });
}
