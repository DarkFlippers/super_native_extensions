import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:super_clipboard/src/format.dart';
import 'package:super_clipboard/src/format_conversions.dart';

// What the file URI format decodes. Its readers call `toFilePath` on the
// result, and for a file URI with no local path that throws - inside a read
// callback, where the read then never finishes.

class _Provider extends PlatformDataProvider {
  _Provider(this.text);

  final String text;

  @override
  List<PlatformFormat> getAllFormats() => [];

  @override
  Future<Object?> getData(PlatformFormat format) async => utf8.encode(text);
}

Future<Uri?> _decode(String text) =>
    fileUriFromString(_Provider(text), 'text/uri-list');

void main() {
  test('a file URI with a path decodes', () async {
    final uri = await _decode('file:///tmp/notes.txt');

    expect(uri, Uri.parse('file:///tmp/notes.txt'));
  });

  test('a file URI with a query has no path, so decodes to nothing', () async {
    expect(await _decode('file:///tmp/notes.txt?x=1'), isNull);
  });

  test('a percent-escape that is not UTF-8 decodes to nothing', () async {
    // toFilePath throws FormatException for this one, not UnsupportedError.
    expect(await _decode('file:///tmp/caf%E9.txt'), isNull);
  });

  test('a URI that is not a file decodes to nothing', () async {
    expect(await _decode('https://example.com/notes.txt'), isNull);
  });

  // RFC 8089: localhost is this machine. Outside Windows toFilePath takes no
  // host at all, so the decoder drops it rather than the URI.
  test('a file URI on localhost decodes to the local path', () async {
    final uri = await _decode('file://localhost/tmp/notes.txt');

    expect(uri?.toFilePath(), Uri.parse('file:///tmp/notes.txt').toFilePath());
  });
}
