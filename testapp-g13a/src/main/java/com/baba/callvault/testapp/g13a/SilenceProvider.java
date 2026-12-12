/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testapp.g13a;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.OutputStream;

/** PIN-7: one second of 16 kHz mono silence as a WAV, behind a read permission CallVault does not hold. */
public class SilenceProvider extends ContentProvider {
    private static final int RATE = 16000;

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        Log.i(G13aActivity.TAG, "provider queried by uid " + android.os.Binder.getCallingUid());
        MatrixCursor c = new MatrixCursor(new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[] {"g13a-silence.wav", (long) wav().length});
        return c;
    }

    @Override public String getType(Uri uri) { return "audio/wav"; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Log.i(G13aActivity.TAG, "provider opened by uid " + android.os.Binder.getCallingUid());
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            byte[] bytes = wav();
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    out.write(bytes);
                } catch (IOException ignored) {
                    // the reader went away
                }
            }, "g13a-pipe").start();
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getClass().getName());
        }
    }

    private static byte[] wav() {
        int data = RATE * 2;
        byte[] b = new byte[44 + data];
        put(b, 0, "RIFF"); le32(b, 4, 36 + data); put(b, 8, "WAVEfmt "); le32(b, 16, 16); le16(b, 20, 1); le16(b, 22, 1);
        le32(b, 24, RATE); le32(b, 28, RATE * 2); le16(b, 32, 2); le16(b, 34, 16); put(b, 36, "data"); le32(b, 40, data);
        return b;
    }

    private static void put(byte[] b, int at, String s) { for (int i = 0; i < s.length(); i++) b[at + i] = (byte) s.charAt(i); }
    private static void le16(byte[] b, int at, int v) { b[at] = (byte) v; b[at + 1] = (byte) (v >> 8); }
    private static void le32(byte[] b, int at, int v) { le16(b, at, v); le16(b, at + 2, v >> 16); }

    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}
