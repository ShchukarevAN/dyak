package io.github.dyak;

import android.content.Context;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

final class ModelManager {
    static final long TOTAL_BYTES = 892_652_679L;
    private static final String BASE_URL =
            "https://github.com/kpoxo6op/gigatype/releases/download/model-v3-e2e-rnnt/";
    private static final Object DOWNLOAD_LOCK = new Object();
    private static final Spec[] FILES = {
            new Spec("v3_e2e_rnnt_encoder.onnx", 885_084_535L,
                    "e265db8db466e687685f46e173e8fc322e2fcc6c9892886be13fe1c95037b33a"),
            new Spec("v3_e2e_rnnt_decoder.onnx", 4_599_911L,
                    "80c6882a28ae03542c80435937e49a141a35358ba8db595392b3e834198a2853"),
            new Spec("v3_e2e_rnnt_joint.onnx", 2_712_897L,
                    "2695f02389cd3f13b00384fa234b86bf7ac35ff9ed9da4f9bedb908a309839b3"),
            new Spec("tokenizer.model", 255_336L,
                    "828c12c991019eef952a960661f25a92d6ad279591e2ea466b4aeddf1d20a18a"),
    };

    interface ProgressListener {
        void onProgress(int percent, long downloaded, long total);
    }

    private ModelManager() {}

    static File directory(Context context) {
        return new File(context.getFilesDir(), "models/gigaam-v3-e2e-rnnt");
    }

    static File file(Context context, String name) {
        return new File(directory(context), name);
    }

    static boolean isComplete(Context context) {
        for (Spec spec : FILES) {
            if (file(context, spec.name).length() != spec.size) return false;
        }
        return true;
    }

    static void ensureDownloaded(Context context, ProgressListener listener) throws Exception {
        synchronized (DOWNLOAD_LOCK) {
            File directory = directory(context);
            if (!directory.isDirectory() && !directory.mkdirs()) {
                throw new IOException("не удалось создать папку модели");
            }
            long completed = 0;
            for (Spec spec : FILES) {
                File destination = file(context, spec.name);
                if (destination.length() == spec.size && sha256(destination).equals(spec.sha256)) {
                    completed += spec.size;
                    report(listener, completed);
                    continue;
                }
                if (destination.exists() && !destination.delete()) {
                    throw new IOException("не удалось заменить " + spec.name);
                }
                completed = download(spec, directory, completed, listener);
                if (!sha256(destination).equals(spec.sha256)) {
                    destination.delete();
                    throw new IOException("не совпала SHA-256 для " + spec.name);
                }
            }
            report(listener, TOTAL_BYTES);
        }
    }

    private static long download(
            Spec spec, File directory, long completed, ProgressListener listener) throws Exception {
        File part = new File(directory, spec.name + ".part");
        if (part.length() == spec.size) {
            if (sha256(part).equals(spec.sha256)) {
                File destination = new File(directory, spec.name);
                if (!part.renameTo(destination)) {
                    throw new IOException("не удалось сохранить " + spec.name);
                }
                report(listener, completed + spec.size);
                return completed + spec.size;
            }
            if (!part.delete()) throw new IOException("не удалось сбросить " + spec.name);
        }
        long offset = Math.min(part.length(), spec.size);
        if (part.length() > spec.size && !part.delete()) {
            throw new IOException("не удалось сбросить неполную загрузку");
        }
        if (!part.exists()) offset = 0;
        HttpURLConnection connection = (HttpURLConnection) new URL(BASE_URL + spec.name).openConnection();
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(60_000);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "Dyak-Android/0.3.0");
        if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-");
        int status = connection.getResponseCode();
        if (offset > 0 && status == HttpURLConnection.HTTP_OK) {
            offset = 0;
        } else if (status != HttpURLConnection.HTTP_OK
                && status != HttpURLConnection.HTTP_PARTIAL) {
            throw new IOException("HTTP " + status + " для " + spec.name);
        }
        try (BufferedInputStream input = new BufferedInputStream(connection.getInputStream());
             FileOutputStream output = new FileOutputStream(part, offset > 0)) {
            byte[] buffer = new byte[256 * 1024];
            long received = offset;
            long lastReported = -1;
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count == 0) continue;
                output.write(buffer, 0, count);
                received += count;
                long overall = completed + received;
                if (overall - lastReported >= 1024 * 1024 || overall == TOTAL_BYTES) {
                    report(listener, overall);
                    lastReported = overall;
                }
            }
            output.getFD().sync();
        } finally {
            connection.disconnect();
        }
        if (part.length() != spec.size) {
            throw new IOException(String.format(
                    Locale.US, "неверный размер %s: %d вместо %d",
                    spec.name, part.length(), spec.size));
        }
        File destination = new File(directory, spec.name);
        if (!part.renameTo(destination)) {
            throw new IOException("не удалось сохранить " + spec.name);
        }
        return completed + spec.size;
    }

    private static void report(ProgressListener listener, long downloaded) {
        if (listener != null) {
            long safe = Math.min(downloaded, TOTAL_BYTES);
            listener.onProgress((int) (safe * 100 / TOTAL_BYTES), safe, TOTAL_BYTES);
        }
    }

    private static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[1024 * 1024];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                if (count > 0) digest.update(buffer, 0, count);
            }
        }
        StringBuilder result = new StringBuilder(64);
        for (byte value : digest.digest()) result.append(String.format(Locale.US, "%02x", value));
        return result.toString();
    }

    private static final class Spec {
        final String name;
        final long size;
        final String sha256;

        Spec(String name, long size, String sha256) {
            this.name = name;
            this.size = size;
            this.sha256 = sha256;
        }
    }
}
