import 'dart:async';
import 'dart:convert';

// Exercise the real SharedPreferences durable-write boundary without a plugin.
// ignore: depend_on_referenced_packages
import 'package:shared_preferences_platform_interface/shared_preferences_platform_interface.dart';

class WatchTestStore extends InMemorySharedPreferencesStore {
  WatchTestStore() : super.empty();
  bool holdNextWrite = false;
  bool failNextWrite = false;
  final entered = Completer<void>();
  final release = Completer<void>();
  final writes = <Map<String, dynamic>>[];

  @override
  Future<bool> setValue(String type, String key, Object value) async {
    if (key.endsWith('reelbox.local.library.v1')) {
      writes.add(jsonDecode(value as String) as Map<String, dynamic>);
      if (holdNextWrite) {
        holdNextWrite = false;
        entered.complete();
        await release.future;
      }
      if (failNextWrite) {
        failNextWrite = false;
        return false;
      }
    }
    return super.setValue(type, key, value);
  }
}
