import 'package:flutter/material.dart';

import '../data/content_policy.dart';
import '../data/models.dart';
import '../state/app_state.dart';

Future<void> promptCreateCollection(
  BuildContext context, {
  TitleRecord? initialTitle,
}) => showDialog<void>(
  context: context,
  builder: (_) => _CreateCollectionDialog(initialTitle: initialTitle),
);

Future<void> editTitleCollections(BuildContext context, TitleRecord title) =>
    showDialog<void>(
      context: context,
      builder: (_) => _TitleCollectionsDialog(title: title),
    );

class _CreateCollectionDialog extends StatefulWidget {
  const _CreateCollectionDialog({this.initialTitle});

  final TitleRecord? initialTitle;

  @override
  State<_CreateCollectionDialog> createState() =>
      _CreateCollectionDialogState();
}

class _CreateCollectionDialogState extends State<_CreateCollectionDialog> {
  String _draft = '';
  String? _error;
  bool _saving = false;

  Future<void> _submit() async {
    if (_saving) return;
    final name = _draft.trim();
    if (name.isEmpty || !ContentPolicy.allowsText(name)) {
      setState(() {
        _error = tr(context, 'Enter a valid name', 'نام معتبری وارد کنید');
      });
      return;
    }
    setState(() {
      _saving = true;
      _error = null;
    });
    try {
      await AppScope.read(context)
          .createCollection(name, initialTitle: widget.initialTitle);
      if (mounted && ModalRoute.isCurrentOf(context) == true) {
        Navigator.pop(context);
      }
    } catch (_) {
      if (mounted) {
        setState(() {
          _error = tr(
            context,
            'Could not create the collection. Try again.',
            'ساخت مجموعه ممکن نشد. دوباره تلاش کنید.',
          );
        });
      }
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  @override
  Widget build(BuildContext context) => PopScope(
    canPop: !_saving,
    child: AlertDialog(
      scrollable: true,
      title: Text(tr(context, 'Name your collection', 'نام مجموعه')),
      content: TextField(
        autofocus: true,
        readOnly: _saving,
        maxLength: 80,
        textInputAction: TextInputAction.done,
        onChanged: (value) {
          _draft = value;
          if (_error != null) setState(() => _error = null);
        },
        onSubmitted: (_) => _submit(),
        decoration: InputDecoration(
          labelText: tr(context, 'Name', 'نام'),
          errorText: _error,
          errorMaxLines: 3,
        ),
      ),
      actions: [
        TextButton(
          onPressed: _saving ? null : () => Navigator.pop(context),
          child: Text(tr(context, 'Cancel', 'انصراف')),
        ),
        FilledButton(
          onPressed: _saving ? null : _submit,
          child: Text(tr(context, 'Create', 'ایجاد')),
        ),
      ],
    ),
  );
}

class _TitleCollectionsDialog extends StatefulWidget {
  const _TitleCollectionsDialog({required this.title});

  final TitleRecord title;

  @override
  State<_TitleCollectionsDialog> createState() =>
      _TitleCollectionsDialogState();
}

class _TitleCollectionsDialogState extends State<_TitleCollectionsDialog> {
  final _saving = <String>{};
  bool _failed = false;

  Future<void> _change(AppState state, String id, bool included) async {
    if (!_saving.add(id)) return;
    setState(() => _failed = false);
    try {
      await state.setCollectionTitle(id, widget.title, included: included);
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      _saving.remove(id);
      if (mounted) setState(() {});
    }
  }

  @override
  Widget build(BuildContext context) {
    final state = AppScope.of(context);
    final key = widget.title.libraryKey;
    final saving = _saving.isNotEmpty;
    return PopScope(
      canPop: !saving,
      child: AlertDialog(
        scrollable: true,
        title: Text(tr(context, 'Add to collection', 'افزودن به مجموعه')),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              state.collections.isEmpty
                  ? tr(
                      context,
                      'Create a collection to add this title',
                      'برای افزودن این عنوان، یک مجموعه بسازید',
                    )
                  : tr(
                      context,
                      'Check to add this title. Uncheck to remove it.',
                      'برای افزودن عنوان تیک بزنید و برای حذف تیک را بردارید.',
                    ),
            ),
            if (_failed)
              Semantics(
                liveRegion: true,
                child: Text(
                  tr(
                    context,
                    'Could not update collections. Please try again.',
                    'به‌روزرسانی مجموعه‌ها ممکن نشد. دوباره تلاش کنید.',
                  ),
                  style: TextStyle(color: Theme.of(context).colorScheme.error),
                ),
              ),
            for (final collection in state.collections)
              CheckboxListTile(
                key: ValueKey(collection.id),
                contentPadding: EdgeInsets.zero,
                title: Text(collection.name),
                value: collection.titles.any((item) => item.libraryKey == key),
                onChanged: (included) =>
                    _change(state, collection.id, included!),
              ),
          ],
        ),
        actions: [
          TextButton.icon(
            onPressed: saving
                ? null
                : () {
                    if (_saving.isEmpty) {
                      promptCreateCollection(
                        context,
                        initialTitle: widget.title,
                      );
                    }
                  },
            icon: const Icon(Icons.add),
            label: Text(tr(context, 'New collection', 'مجموعه جدید')),
          ),
          FilledButton(
            onPressed: saving
                ? null
                : () {
                    if (_saving.isEmpty) Navigator.pop(context);
                  },
            child: Text(tr(context, 'Done', 'تمام')),
          ),
        ],
      ),
    );
  }
}
