import 'dart:async';
import 'dart:io';

import 'package:dio/dio.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart';
import 'package:package_info_plus/package_info_plus.dart';

import '../data/app_update.dart';
import '../state/app_state.dart';

/// Lives above home/reloads. One check per application launch, never on resume.
class LaunchUpdatePrompt extends StatefulWidget {
  const LaunchUpdatePrompt({
    super.key,
    required this.child,
    this.service,
    this.installedBuild,
  });
  final Widget child;
  final AppUpdateService? service;
  final Future<int> Function()? installedBuild;
  @override
  State<LaunchUpdatePrompt> createState() => _LaunchUpdatePromptState();
}

class _LaunchUpdatePromptState extends State<LaunchUpdatePrompt> {
  bool _checked = false;
  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    if (_checked || kIsWeb || defaultTargetPlatform != TargetPlatform.android) {
      return;
    }
    _checked = true;
    final service =
        widget.service ?? AppUpdateService(api: AppScope.of(context).api);
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted) unawaited(_check(service));
    });
  }

  Future<void> _check(AppUpdateService service) async {
    try {
      final build = widget.installedBuild != null
          ? await widget.installedBuild!()
          : int.tryParse((await PackageInfo.fromPlatform()).buildNumber) ?? 0;
      if (build <= 0) return;
      final release = await service.check(installedBuild: build);
      if (!mounted || release == null) return;
      // Don't interrupt a player/detail route opened while the check was pending.
      if (ModalRoute.of(context)?.isCurrent != true) return;
      await showDialog<void>(
        context: context,
        barrierDismissible: false,
        builder: (_) => _UpdateDialog(service: service, release: release),
      );
    } catch (_) {
      // Offline/old API/unsupported platform must never obstruct launching.
    }
  }

  @override
  Widget build(BuildContext context) => widget.child;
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
              if (notes.isNotEmpty) ...[
                Text(notes),
                const SizedBox(height: 16),
              ],
              Text(
                tr(
                  context,
                  'Download and install the update? Your library and settings will be kept.',
                  'به‌روزرسانی دانلود و نصب شود؟ کتابخانه و تنظیمات شما حفظ می‌شود.',
                ),
              ),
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
          FilledButton(
            onPressed: _busy ? null : _update,
            child: Text(
              _file != null
                  ? tr(context, 'Install update', 'نصب به‌روزرسانی')
                  : tr(context, 'Update', 'به‌روزرسانی'),
            ),
          ),
        ],
      ),
    );
  }
}
