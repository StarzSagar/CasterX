package com.casterx.app.data;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.io.IOException;

public final class PipeVideoProvider extends ContentProvider {
    public static final byte[] TEST_CONTENT = createTestContent();

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        return "video/mp4";
    }

    @Override
    public Cursor query(
            Uri uri,
            String[] projection,
            String selection,
            String[] selectionArgs,
            String sortOrder
    ) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(
            Uri uri,
            ContentValues values,
            String selection,
            String[] selectionArgs
    ) {
        return 0;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("Read-only test video.");
        }
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            Thread writer = new Thread(() -> {
                try (ParcelFileDescriptor.AutoCloseOutputStream output =
                             new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    output.write(TEST_CONTENT);
                } catch (IOException ignored) {
                    // Closing the read end during seekability probing can cancel this write.
                }
            }, "CasterX-TestVideoPipe");
            writer.setDaemon(true);
            writer.start();
            return pipe[0];
        } catch (IOException exception) {
            FileNotFoundException failure =
                    new FileNotFoundException("Unable to create the test video pipe.");
            failure.initCause(exception);
            throw failure;
        }
    }

    private static byte[] createTestContent() {
        byte[] content = new byte[4_096];
        for (int index = 0; index < content.length; index++) {
            content[index] = (byte) (index % 239);
        }
        return content;
    }
}
