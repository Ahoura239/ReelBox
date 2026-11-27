import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:dio/dio.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';

import 'api_service.dart';

class AppUpdateException implements Exception {
  const AppUpdateException(this.message);
  final String message;
  @override
  String toString() => message;
}

/// First-party, bounded metadata. An API response is never permission to install.
class AppUpdateRelease {
  const AppUpdateRelease._(
    this.versionCode,
    this.versionName,
    this.apkUrl,
    this.sha256Hex,
    this.sizeBytes,
    this.notesEn,
    this.notesFa,
  );
  final int versionCode;
  final String versionName;
  final Uri apkUrl;
  final String sha256Hex;
  final int sizeBytes;
  final String notesEn;
  final String notesFa;
  String notes(String locale) =>
      locale == 'fa' && notesFa.isNotEmpty ? notesFa : notesEn;

  static AppUpdateRelease? parse(dynamic raw, {required int installedBuild}) {
    if (raw is! Map) return null;
    final code = raw['version_code'];
    final name = raw['version_name'];
    final url = raw['apk_url'];
    final digest = raw['sha256'];
    final size = raw['size_bytes'];
    final en = raw['notes_en'] ?? '';
    final fa = raw['notes_fa'] ?? '';
    bool text(dynamic value, int limit, {bool multiline = false}) =>
        value is String &&
        value.runes.length <= limit &&
        !RegExp(
          multiline
              ? r'[\x00-\x08\x0b\x0c\x0e-\x1f\x7f\u202a-\u202e\u2066-\u2069]'
              : r'[\x00-\x1f\x7f\u202a-\u202e\u2066-\u2069]',
        ).hasMatch(value);
    final origin = Uri.parse(ApiService.iranBaseUrl).origin;
    if (code is! int ||
        code <= installedBuild ||
        code > 2100000000 ||
        code <= 0 ||
        !text(name, 40) ||
        (name as String).trim().isEmpty ||
        url is! String ||
        !RegExp(
          '^${RegExp.escape(origin)}/downloads/[A-Za-z0-9][A-Za-z0-9._-]*\\.apk\$',
        ).hasMatch(url) ||
        url.split('/').last.length > 200 ||
        url.split('/').last.contains('..') ||
        digest is! String ||
        !RegExp(r'^[0-9a-f]{64}$').hasMatch(digest) ||
        size is! int ||
        size <= 0 ||
        size > 268435456 ||
        !text(en, 1500, multiline: true) ||
        !text(fa, 1500, multiline: true)) {
      return null;
    }
    return AppUpdateRelease._(
      code,
      name,
      Uri.parse(url),
      digest,
      size,
      en as String,
      fa as String,
    );
  }
}

class AppUpdateService {
  AppUpdateService({
    required this.api,
    Future<Directory> Function()? directory,
    this.body,
    Dio? dio,
  }) : _directory = directory ?? getTemporaryDirectory,
       _dio =
           dio ??
           Dio(
             BaseOptions(
               connectTimeout: const Duration(seconds: 12),
               receiveTimeout: const Duration(seconds: 30),
               followRedirects: false,
               maxRedirects: 0,
             ),
           );
  final ApiService api;
  final Future<Directory> Function() _directory;
  final Future<Stream<List<int>>> Function(AppUpdateRelease)? body;
  final Dio _dio;
  bool _downloading = false;
  static const _channel = MethodChannel('org.reelbox/update');

  Future<bool> canUseWebsiteUpdates() async =>
      await _channel.invokeMethod<bool>('canUseWebsiteUpdates') == true;

  Future<bool> openFDroid() async =>
      await _channel.invokeMethod<bool>('openFDroid') == true;

  Future<AppUpdateRelease?> check({required int installedBuild}) async {
    final value = await api.appUpdate();
    return AppUpdateRelease.parse(
      value is Map ? value['update'] : null,
      installedBuild: installedBuild,
    );
  }

  Future<File> download(
    AppUpdateRelease release, {
    CancelToken? cancelToken,
    void Function(int received, int total)? onProgress,
  }) async {
    if (_downloading) {
      throw const AppUpdateException('An update download is already running.');
    }
    _downloading = true;
    File? partial;
    File? complete;
    RandomAccessFile? output;
    try {
      final root = await _directory();
      final directory = await Directory('${root.path}/updates')
          .create(recursive: true);
      final cutoff = DateTime.now().subtract(const Duration(days: 1));
      await for (final entry in directory.list(followLinks: false)) {
        final name = entry.uri.pathSegments.last;
        if (entry is File &&
            RegExp(r'^reelbox-update-[0-9]{1,10}\.apk(?:\.part)?$')
                .hasMatch(name) &&
            (await entry.stat()).modified.isBefore(cutoff)) {
          await entry.delete();
        }
      }
      complete = File(
        '${directory.path}/reelbox-update-${release.versionCode}.apk',
      );
      partial = File('${complete.path}.part');
      if (await complete.exists()) await complete.delete();
      if (await partial.exists()) await partial.delete();
      Stream<List<int>> stream;
      if (body != null) {
        stream = await body!(release);
      } else {
        final response = await _dio.get<ResponseBody>(
          release.apkUrl.toString(),
          options: Options(
            responseType: ResponseType.stream,
            followRedirects: false,
            maxRedirects: 0,
            headers: {'Accept': 'application/vnd.android.package-archive'},
          ),
          cancelToken: cancelToken,
        );
        if (response.statusCode != 200 || response.data == null) {
          throw const AppUpdateException('The update could not be downloaded.');
        }
        stream = response.data!.stream;
      }
      output = await partial.open(mode: FileMode.write);
      var received = 0;
      await for (final chunk in stream.timeout(const Duration(seconds: 30))) {
        if (cancelToken?.isCancelled == true) throw cancelToken!.cancelError!;
        received += chunk.length;
        if (received > release.sizeBytes) {
          throw const AppUpdateException('The update size does not match.');
        }
        await output.writeFrom(chunk);
        onProgress?.call(received, release.sizeBytes);
      }
      await output.close();
      output = null;
      if (cancelToken?.isCancelled == true) throw cancelToken!.cancelError!;
      if (received != release.sizeBytes ||
          (await sha256.bind(partial.openRead()).first).toString() !=
              release.sha256Hex) {
        throw const AppUpdateException(
          'The update did not pass verification. Please try again.',
        );
      }
      if (cancelToken?.isCancelled == true) throw cancelToken!.cancelError!;
      final ready = await partial.rename(complete.path);
      if (cancelToken?.isCancelled == true) throw cancelToken!.cancelError!;
      return ready;
    } catch (_) {
      await output?.close();
      if (partial != null && await partial.exists()) await partial.delete();
      if (complete != null && await complete.exists()) await complete.delete();
      throw const AppUpdateException(
        'The update download failed or was cancelled. Please try again.',
      );
    } finally {
      _downloading = false;
    }
  }

  /// Android rechecks hash, package, increasing version and the installed signer.
  Future<String> install(File file, AppUpdateRelease release) async {
    try {
      return await _channel.invokeMethod<String>('installUpdate', {
            'path': file.path,
            'sha256': release.sha256Hex,
            'versionCode': release.versionCode,
            'sizeBytes': release.sizeBytes,
          }) ??
          'failed';
    } on PlatformException {
      throw const AppUpdateException(
        'Android could not open the update installer.',
      );
    }
  }
}
