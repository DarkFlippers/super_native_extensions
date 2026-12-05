import 'dart:typed_data';

import 'package:flutter_test/flutter_test.dart';
import 'package:super_clipboard/src/reader_internal.dart';
import 'package:super_native_extensions/raw_clipboard.dart' as raw;

// What getFile hands on when the platform answers a read with no data.
//
// Android's ClipDataHelper answers null when a dropped file's content could
// not be opened or read - a file too large to load, among others - and an
// empty array for an empty file. getFile turned null into an empty file, so a
// read that failed was saved as a zero-byte copy of the file.

class _Progress implements raw.ReadProgress {
  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Item implements raw.DataReaderItem {
  _Item(this.data);

  final Object? data;

  @override
  (Future<Object?>, raw.ReadProgress) getDataForFormat(String format) =>
      (Future.value(data), _Progress());

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Info implements raw.DataReaderItemInfo {
  _Info(this.item);

  @override
  final raw.DataReaderItem item;

  @override
  List<String> get formats => const ['application/octet-stream'];

  @override
  List<String> get synthesizedFormats => const [];

  @override
  List<raw.VirtualFileReceiver> get virtualReceivers => const [];

  @override
  String? get suggestedName => null;

  @override
  String? get synthesizedFromURIFormat => null;

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

/// Reads [data] through getFile and returns what each callback received.
Future<({List<Uint8List> files, List<Object> errors})> _read(
  Object? data,
) async {
  final files = <Uint8List>[];
  final errors = <Object>[];
  final reader = ItemDataReader.fromItemInfo(_Info(_Item(data)));
  final progress = reader.getFile(
    null,
    (file) async => files.add(await file.readAll()),
    onError: errors.add,
  );
  expect(progress, isNotNull);
  await pumpEventQueue();
  return (files: files, errors: errors);
}

void main() {
  test('no data is a failed read, not an empty file', () async {
    final (:files, :errors) = await _read(null);

    expect(files, isEmpty);
    expect(errors.single, isA<StateError>());
  });

  test('an empty file is still a file', () async {
    final (:files, :errors) = await _read(Uint8List(0));

    expect(errors, isEmpty);
    expect(files.single, isEmpty);
  });

  test('data of a type nobody expects is reported, not thrown', () async {
    final (:files, :errors) = await _read(42);

    expect(files, isEmpty);
    expect(errors.single, isA<StateError>());
  });
}
