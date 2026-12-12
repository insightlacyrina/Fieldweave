package com.fieldweave.android;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.util.Log;

import com.fieldweave.android.dsp.SpatialDsp;
import com.fieldweave.android.dsp.WavRenderer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

final class WavExport {
    enum Status { IDLE, RENDERING, READY, PICKING, SAVING, DONE, ERROR }

    private final Context context;
    private final Runnable onChange;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private Status status = Status.IDLE;
    private Future<?> work;
    private File temporary;
    private long operation;
    private int progress;
    private String error;

    WavExport(Context context, Runnable onChange) {
        this.context = context;
        this.onChange = onChange;
    }

    Status getStatus() { return status; }
    int getProgress() { return progress; }
    String getError() { return error; }

    void savePickerState(Bundle state) {
        if (status != Status.PICKING || temporary == null) return;
        state.putString("renderedWav", temporary.getName());
    }

    void restorePickerState(Bundle state) {
        if (state == null) return;
        String basename = state.getString("renderedWav");
        if (basename == null || !basename.matches("fieldweave-render-[0-9]+\\.wav")) return;
        File candidate = new File(context.getCacheDir(), basename);
        if (candidate.isFile()) {
            temporary = candidate;
            status = Status.PICKING;
        }
    }

    void render(Uri source, SpatialDsp.Settings settings) {
        clear();
        long requested = operation;
        update(Status.RENDERING);
        work = executor.submit(() -> {
            File stage = null;
            try {
                stage = File.createTempFile("fieldweave-render-", ".wav", context.getCacheDir());
                try (InputStream input = context.getContentResolver().openInputStream(source);
                     OutputStream output = new FileOutputStream(stage)) {
                    if (input == null) throw new IOException("Cannot open the selected WAV.");
                    long[] lastUpdate = {0};
                    WavRenderer.render(input, output, new SpatialDsp(context.getAssets()), settings,
                            (completed, total) -> {
                                long now = SystemClock.uptimeMillis();
                                if (now - lastUpdate[0] >= 110 || completed == total) {
                                    lastUpdate[0] = now;
                                    int percent = total > 0 ? (int) Math.min(100, 100 * completed / total) : 0;
                                    main.post(() -> {
                                        if (requested == operation && status == Status.RENDERING) {
                                            progress = percent;
                                            onChange.run();
                                        }
                                    });
                                }
                                return !Thread.currentThread().isInterrupted();
                            });
                }
                File completedFile = stage;
                main.post(() -> {
                    if (requested != operation) {
                        deleteTemporary(completedFile);
                        return;
                    }
                    temporary = completedFile;
                    update(Status.READY);
                });
            } catch (IOException | RuntimeException failure) {
                deleteTemporary(stage);
                fail(requested, failure);
            }
        });
    }

    void chooseDestination() {
        if (status == Status.READY) update(Status.PICKING);
    }

    void save(Uri destination) {
        if (status != Status.PICKING || temporary == null) {
            executor.submit(() -> {
                clearFailedDestination(context.getContentResolver(), destination);
                main.post(() -> {
                    error = null;
                    update(Status.ERROR);
                });
            });
            return;
        }
        final File source = temporary;
        final long requested = operation;
        update(Status.SAVING);
        work = executor.submit(() -> {
            ContentResolver resolver = context.getContentResolver();
            try {
                try (InputStream input = new FileInputStream(source);
                     OutputStream output = resolver.openOutputStream(destination, "w")) {
                    if (output == null) throw new IOException("Cannot open the selected destination.");
                    byte[] buffer = new byte[65536];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                        output.write(buffer, 0, count);
                    }
                }
                main.post(() -> {
                    if (requested == operation) update(Status.DONE);
                });
            } catch (IOException | RuntimeException failure) {
                clearFailedDestination(resolver, destination);
                fail(requested, failure);
            } finally {
                deleteTemporary(source);
            }
        });
    }

    void cancel() {
        clear();
        update(Status.IDLE);
    }

    void close() {
        if (status == Status.SAVING) {
            executor.shutdown();
            return;
        }
        clear();
        executor.shutdownNow();
    }

    private void clear() {
        operation++;
        if (work != null) work.cancel(true);
        work = null;
        deleteTemporary(temporary);
        temporary = null;
        progress = 0;
        error = null;
    }

    private void fail(long requested, Exception failure) {
        Log.w("FieldWeaveExport", "WAV export did not complete", failure);
        main.post(() -> {
            if (requested != operation) return;
            error = failure.getMessage();
            update(Status.ERROR);
        });
    }

    private void update(Status next) {
        status = next;
        onChange.run();
    }

    private static void deleteTemporary(File file) {
        if (file != null && file.exists() && !file.delete()) {
            Log.w("FieldWeaveExport", "Could not delete the temporary WAV");
        }
    }

    private static void clearFailedDestination(ContentResolver resolver, Uri destination) {
        try {
            DocumentsContract.deleteDocument(resolver, destination);
        } catch (RuntimeException | IOException error) {
            Log.w("FieldWeaveExport", "Could not remove the unfinished destination", error);
        }
    }
}
