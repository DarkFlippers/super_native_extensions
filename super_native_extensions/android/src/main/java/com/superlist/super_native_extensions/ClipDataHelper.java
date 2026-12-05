package com.superlist.super_native_extensions;

import static android.content.ContentResolver.SCHEME_ANDROID_RESOURCE;
import static android.content.ContentResolver.SCHEME_CONTENT;
import static android.content.ContentResolver.SCHEME_FILE;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.Keep;
import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// used from JNI
@Keep
@SuppressWarnings("UnusedDeclaration")
public final class ClipDataHelper {

    static final String typeTextPlain = "text/plain";
    static final String typeTextHtml = "text/html";
    static final String typeUriList = "text/uri-list";

    public String[] getFormats(ClipData data, int index, Context context) {
        if (index < data.getItemCount()) {
            return getFormats(data.getItemAt(index), context);
        } else {
            return null;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());

    public void getData(ClipData data, int index, String type, Context context, int handle) {
        ExecutorService executor = Executors.newSingleThreadExecutor();

        executor.execute(() -> {
            Object res = null;
            try {
                res = _getData(data, index, type, context);
            } catch (Throwable e) {
                // Throwable, not Exception: an Error escaping here kills the
                // process from this worker thread, and onData below never
                // answers the handle either. An OutOfMemoryError reading a
                // large drop is the one seen (QUNLEASHED-48); what was
                // allocated for the read is unreachable once it unwinds.
                try {
                    Log.w("ClipData", "getData failed", e);
                } catch (Throwable ignored) {
                    // Out of memory again, most likely. Answering the handle
                    // below matters more than the log line.
                }
            }
            onData(handle, res);
        });
    }

    native void onData(int handle, Object data);

    public Object _getData(ClipData data, int index, String type, Context context) {
        if (index < data.getItemCount()) {
            ClipData.Item item = data.getItemAt(index);
            switch (type) {
                case typeTextHtml:
                    return getHtml(item, context);
                case typeTextPlain:
                    return getText(item, context);
                case typeUriList:
                    return getUri(item, context);
                default:
                    return getData(item, type, context);
            }
        } else {
            return null;
        }
    }

    String[] getFormats(ClipData.Item item, Context context) {
        ArrayList<String> res = new ArrayList<>();
        if (item.getHtmlText() != null) {
            res.add(typeTextHtml);
        }
        if (item.getText() != null) {
            res.add(typeTextPlain);
        }
        if (item.getUri() != null) {
            String[] types = context.getContentResolver().getStreamTypes(item.getUri(), "*/*");
            if (types != null) {
                for (String type : types) {
                    if (!res.contains(type)) {
                        res.add(type);
                    }
                }
            } else {
                String type = context.getContentResolver().getType(item.getUri());
                if (type != null) {
                    res.add(type);
                } else {
                    res.add(typeUriList);
                }
            }
        }
        return res.toArray(new String[0]);
    }

    CharSequence getText(ClipData.Item item, Context context) {
        return coerceToPlainText(item, context);
    }

    CharSequence getHtml(ClipData.Item item, Context context) {
        Uri uri = item.getUri();
        if (item.getHtmlText() == null && item.getText() == null
                && uri != null && isLocal(uri)) {
            // A file's content asked for as HTML - a dropped .html file, say.
            // coerceToHtmlText answers a failed read with "" or the escaped
            // exception message, as coerceToText does, and the file was then
            // saved as that. Read here as text is, so a failure is null.
            return readText(uri, typeTextHtml, null, context);
        }
        return item.coerceToHtmlText(context);
    }

    CharSequence getUri(ClipData.Item item, Context context) {
        // first try if we can get URI data in case the URI we have (if any) is
        // a content URI
        try {
            byte[] data = getData(item, typeUriList, context);
            if (data != null) {
                return new String(data, StandardCharsets.UTF_8);
            } else {
                Uri uri = item.getUri();
                if (uri != null) {
                    return uri.toString();
                } else {
                    return null;
                }
            }
        } catch (Exception e) {
            Log.w("flutter", "Failed to decode Uri", e);
            return null;
        }
    }

    byte[] getData(ClipData.Item item, String type, Context context) {
        Uri uri = item.getUri();
        if (uri == null) {
            return null;
        }
        if (!SCHEME_CONTENT.equals(uri.getScheme())) {
            return null;
        }
        AssetFileDescriptor descriptor;
        try {
            descriptor = context.getContentResolver().openTypedAssetFileDescriptor(uri, type, null);
            if (descriptor == null) {
                return null;
            }
        } catch (Exception e) {
            Log.w("flutter", "Failed to open resource stream", e);
            return null;
        }
        try {
            FileInputStream stream = descriptor.createInputStream();
            // Sized up front when the provider says how big the content is,
            // and handed back as it is when the content fills it, so the Java
            // heap - whose limit is what QUNLEASHED-48 hit, allocating
            // 256 MiB - holds the content once. Grown by doubling instead, the
            // old array and one twice its size are held together, and
            // toByteArray then copies the result: up to about three times the
            // content at the peak. The native side copies the array once more
            // on its way to Dart, outside that limit. A file too large even
            // so ends in the caller's catch, as a failed read.
            long length = descriptor.getLength();
            ContentBuffer output = length > 0 && length <= Integer.MAX_VALUE - 8
                    ? new ContentBuffer((int) length)
                    : new ContentBuffer(32);

            byte[] buffer = new byte[8192];
            int numRead;
            while ((numRead = stream.read(buffer)) > 0) {
                output.write(buffer, 0, numRead);
            }
            try {
                stream.close();
            } catch (IOException ignored) {
            }
            return output.bytes();
        } catch (IOException e) {
            Log.w("flutter", "Failed loading clip data", e);
            return null;
        } finally {
            try {
                descriptor.close();
            } catch (IOException e) {
                // Java is annoying
            }
        }
    }

    // Similar to item.coerceToText but prefers text/plain
    private CharSequence coerceToPlainText(ClipData.Item item, Context context) {
        // If this Item has an explicit textual value, simply return that.
        CharSequence text = item.getText();
        if (text != null) {
            return text;
        }

        // If this Item has a URI value, try using that.
        Uri uri = item.getUri();
        if (uri != null) {
            // First see if the URI can be opened as a plain text stream
            // (of any sub-type).  If so, this is the best textual
            // representation for it.
            CharSequence read = readText(uri, typeTextPlain, "text/*", context);
            if (read != null) {
                return read;
            }

            // If we couldn't read the URI as a stream, use the URI itself as a textual
            // representation (but not for "content", "android.resource" or "file" schemes).
            // For those, null: their content could not be read. This returned "", as
            // ClipData.Item.coerceToText does, which made a dropped text file that could
            // not be opened indistinguishable from an empty one.
            if (isLocal(uri)) {
                return null;
            }
            return uri.toString();
        }

        // Shouldn't get here, but just in case...
        return "";
    }

    /**
     * The content of uri as text, asked for as type and, when the provider
     * will not serve that, as fallbackType. Null when it could not be opened
     * or read: ClipData.Item's coercions answer those with "" or with the
     * exception's message, and a dropped file was then saved holding that.
     */
    @Nullable
    private static String readText(Uri uri, String type, @Nullable String fallbackType,
            Context context) {
        final ContentResolver resolver = context.getContentResolver();
        AssetFileDescriptor descr = null;
        FileInputStream stream = null;
        InputStreamReader reader = null;
        try {
            try {
                // Ask for a stream of the desired type.
                descr = resolver.openTypedAssetFileDescriptor(uri, type, null);
            } catch (SecurityException e) {
                Log.w("ClipData", "Failure opening stream", e);
            } catch (FileNotFoundException | RuntimeException e) {
                // Unable to open content URI as this type... not really an
                // error, just something to ignore.
                if (fallbackType != null) {
                    try {
                        descr = resolver.openTypedAssetFileDescriptor(uri, fallbackType, null);
                    } catch (SecurityException e_) {
                        Log.w("ClipData", "Failure opening stream", e_);
                    } catch (FileNotFoundException | RuntimeException ignored) {
                    }
                }
            }
            if (descr == null) {
                return null;
            }
            stream = descr.createInputStream();
            reader = new InputStreamReader(stream, StandardCharsets.UTF_8);

            // Got it...  copy the stream into a local string and return it.
            final StringBuilder builder = new StringBuilder(128);
            char[] buffer = new char[8192];
            int len;
            while ((len = reader.read(buffer)) > 0) {
                builder.append(buffer, 0, len);
            }
            return builder.toString();
        } catch (IOException e) {
            Log.w("ClipData", "Failure loading text", e);
            return null;
        } finally {
            closeQuietly(descr);
            closeQuietly(stream);
            closeQuietly(reader);
        }
    }

    /** A scheme whose URI names content on this device, not a link. */
    private static boolean isLocal(Uri uri) {
        final String scheme = uri.getScheme();
        return SCHEME_CONTENT.equals(scheme)
                || SCHEME_ANDROID_RESOURCE.equals(scheme)
                || SCHEME_FILE.equals(scheme);
    }

    /** Hands back its own array, without the copy, when the content fills it exactly. */
    private static final class ContentBuffer extends ByteArrayOutputStream {
        ContentBuffer(int size) {
            super(size);
        }

        byte[] bytes() {
            return count == buf.length ? buf : toByteArray();
        }
    }

    static void closeQuietly(@Nullable Closeable closeable) {
        try {
            if (closeable != null) {
                closeable.close();
            }
        } catch (IOException ignored) {
        }
    }
}
