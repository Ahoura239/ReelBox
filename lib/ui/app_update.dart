import 'dart:io';

import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:package_info_plus/package_info_plus.dart';

import '../data/app_update.dart';
import '../state/app_state.dart';

class AppUpdateTile extends StatefulWidget {
  const AppUpdateTile({super.key, this.service, this.installedBuild});
  final AppUpdateService? service;
  final Future<int> Function()? installedBuild;
  @override
  State<AppUpdateTile> createState() => _AppUpdateTileState();
}

class _AppUpdateTileState extends State<AppUpdateTile> {
  bool _busy = false;

  bool get _visible => mounted && ModalRoute.of(context)?.isCurrent == true;

  void _message(String en, String fa) {
    if (!_visible) return;
    final messenger = ScaffoldMessenger.of(context);
    messenger.hideCurrentSnackBar();
    messenger.showSnackBar(SnackBar(content: Text(tr(context, en, fa))));
  }

  Future<void> _check() async {
    if (_busy) return;
    setState(() => _busy = true);
    final service =
        widget.service ?? AppUpdateService(api: AppScope.read(context).api);
    try {
      if (!await service.canUseWebsiteUpdates()) {
        if (!_visible) return;
        final open = await showDialog<bool>(
          context: context,
          useRootNavigator: false,
          builder: (context) => AlertDialog(
            title: Text(
              tr(context, 'Updates from F-Droid', 'به‌روزرسانی از F-Droid'),
            ),
            content: Text(
              tr(
                context,
                'Use the F-Droid app to check for updates. The website APK uses a different signing key.',
                'در برنامهٔ F-Droid به‌روزرسانی‌ها را بررسی کنید. بستهٔ وب‌سایت کلید امضای دیگری دارد.',
              ),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.of(context).pop(),
                child: Text(tr(context, 'Close', 'بستن')),
              ),
              FilledButton(
                onPressed: () => Navigator.of(context).pop(true),
                child: Text(tr(context, 'Open F-Droid', 'باز کردن F-Droid')),
              ),
            ],
          ),
        );
        if (open == true && _visible && !await service.openFDroid()) {
          _message(
            'F-Droid could not be opened.',
            'باز کردن F-Droid ممکن نبود.',
          );
        }
        return;
      }
      if (!_visible) return;
      final build = widget.installedBuild != null
          ? await widget.installedBuild!()
          : int.tryParse((await PackageInfo.fromPlatform()).buildNumber) ?? 0;
      if (build <= 0) throw const AppUpdateException('Invalid build number');
      if (!_visible) return;
      final release = await service.check(installedBuild: build);
      if (!_visible) return;
      if (release == null) {
        _message('No update available', 'به‌روزرسانی موجود نیست');
        return;
      }
      await showDialog<void>(
        context: context,
        useRootNavigator: false,
        barrierDismissible: false,
        builder: (_) => _UpdateDialog(service: service, release: release),
      );
    } catch (_) {
      _message(
        'Could not check for updates. Try again later.',
        'بررسی به‌روزرسانی انجام نشد. بعداً دوباره تلاش کنید.',
      );
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    if (kIsWeb || defaultTargetPlatform != TargetPlatform.android) {
      return const SizedBox.shrink();
    }
    return ListTile(
      leading: const Icon(Icons.system_update_outlined),
      title: Text(tr(context, 'Check for updates', 'بررسی به‌روزرسانی')),
      onTap: _busy ? null : _check,
    );
  }
}

class _UpdateDialog extends StatefulWidget {
  const _UpdateDialog({required this.service, required this.release});
  final AppUpdateService service;
  final AppUpdateRelease release;
  @override
  State<_UpdateDialog> createState() => _UpdateDialogState();
}

class _UpdateDialogState extends State<_UpdateDialog> {
  CancelToken? _cancel;
  File? _file;
  double _progress = 0;
  bool _busy = false;
  bool _dismissed = false;
  String? _message;
  @override
  void dispose() {
    _dismissed = true;
    _cancel?.cancel();
    super.dispose();
  }

  Future<void> _update() async {
    setState(() {
      _busy = true;
      _message = null;
    });
    try {
      if (_file == null) {
        _cancel = CancelToken();
        _file = await widget.service.download(
          widget.release,
          cancelToken: _cancel,
          onProgress: (received, total) {
            final progress = received / total;
            if (mounted && (progress - _progress >= .01 || received == total)) {
              setState(() {
                _progress = progress;
              });
            }
          },
        );
      }
      if (!mounted || _dismissed || _cancel?.isCancelled == true) return;
      final result = await widget.service.install(_file!, widget.release);
      if (!mounted) return;
      if (result == 'installer_opened') {
        Navigator.of(context).pop();
        return;
      }
      setState(() {
        if (result != 'permission_required') {
          _file = null;
          _progress = 0;
        }
        _message = result == 'permission_required'
            ? tr(
                context,
                'Allow updates from Reelbox in Android settings, then return and tap Install update.',
                'در تنظیمات اندروید نصب از Reelbox را مجاز کنید، سپس برگردید و «نصب به‌روزرسانی» را بزنید.',
              )
            : tr(
                context,
                'Android could not verify or install this update.',
                'اندروید نتوانست این به‌روزرسانی را تأیید یا نصب کند.',
              );
      });
    } catch (_) {
      if (mounted) {
        setState(() {
          // A cache eviction or failed native verification needs a fresh
          // download, not an endless retry of the same unusable File handle.
          _file = null;
          _progress = 0;
          _message = tr(
            context,
            'The update could not be downloaded or verified. Try again.',
            'دانلود یا تأیید به‌روزرسانی انجام نشد. دوباره تلاش کنید.',
          );
        });
      }
    } finally {
      if (mounted) {
        setState(() {
          _busy = false;
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final release = widget.release;
    final notes = release.notes(AppScope.of(context).locale);
    return PopScope(
      canPop: !_busy,
      child: AlertDialog(
        title: Text(
          tr(
            context,
            'Reelbox ${release.versionName} is available',
            'نسخهٔ ${release.versionName} آماده است',
          ),
        ),
        content: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(
                tr(
                  context,
                  'This downloads the website edition of ReelBox and bypasses F-Droid’s checks. Android will ask before installing it.',
                  'این گزینه نسخهٔ وب‌سایت ریل‌باکس را دانلود می‌کند و بررسی‌های F-Droid را دور می‌زند. اندروید پیش از نصب از شما اجازه می‌گیرد.',
                ),
              ),
              if (notes.isNotEmpty) ...[
                const SizedBox(height: 16),
                Text(notes),
              ],
              if (_busy) ...[
                const SizedBox(height: 16),
                LinearProgressIndicator(
                  value: _progress == 0 || _progress == 1 ? null : _progress,
                ),
                const SizedBox(height: 8),
                Text(
                  _progress == 1
                      ? tr(
                          context,
                          'Verifying update…',
                          'در حال تأیید به‌روزرسانی…',
                        )
                      : '${(_progress * 100).floor()}%',
                ),
              ],
              if (_message != null) ...[
                const SizedBox(height: 16),
                Text(_message!),
              ],
            ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: _busy && _file != null
                ? null
                : () {
                    _dismissed = true;
                    _cancel?.cancel();
                    Navigator.of(context).pop();
                  },
            child: Text(
              _busy
                  ? tr(context, 'Cancel', 'لغو')
                  : tr(context, 'Not now', 'فعلاً نه'),
            ),
          ),
          TextButton(
            onPressed: _busy ? null : _update,
            child: Text(
              _file != null
                  ? tr(context, 'Install update', 'نصب به‌روزرسانی')
                  : tr(context, 'Download update', 'دانلود به‌روزرسانی'),
            ),
          ),
        ],
      ),
    );
  }
}
