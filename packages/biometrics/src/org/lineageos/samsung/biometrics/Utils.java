/*
 * Copyright (C) 2025 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.samsung.biometrics;

import android.util.Slog;

import java.io.File;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
public class Utils {
    private static final String TAG = "SB_Utils";

    public static byte[] readFile(File file) throws IOException {
        if (!file.exists()) {
            Slog.i(TAG, "Invalid file info, " + file);
            return null;
        }
        try (FileInputStream fileInputStream = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[256];
            int read;
            while ((read = fileInputStream.read(buf)) != -1) {
                if (read > 0) {
                    out.write(buf, 0, read);
                }
            }
            return out.toByteArray();
        } catch (IOException e) {
            Slog.w(TAG, "failed to read file", e);
            return null;
        }
    }

    public static void writeFile(File file, byte[] bArr) {
        if (bArr == null) {
            return;
        }
        try (FileOutputStream fileOutputStream = new FileOutputStream(file)) {
            fileOutputStream.write(bArr);
            fileOutputStream.close();
        } catch (IOException e) {
            Slog.w(TAG, "failed to write file", e);
        }
    }
}
