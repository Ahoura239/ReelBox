import 'dart:convert';

import 'package:flutter/foundation.dart';

// Match Dio's pinned background-transformer threshold. ResponseType.plain is
// needed for the API's BOM/nonstandard content-type compatibility, so parsing
// must explicitly retain that background behavior instead of bypassing it.
const _backgroundJsonThreshold = 50 * 1024;

dynamic _decode(String text) =>
    jsonDecode(text.replaceFirst('\uFEFF', '').trim());

Future<dynamic> decodeApiJson(String text) async {
  if (text.length < _backgroundJsonThreshold) return _decode(text);
  return compute(_decode, text, debugLabel: 'reelbox-api-json');
}
