package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import com.github.dimzon.rutorushka.tv.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/**
 * Diagnostics journal with the app version in its header. The plain text is exported through
 * ACTION_SEND; the same text is sent to the crash-report channel as a gzip+Base64 blob.
 */
public final class DiagnosticLog implements LogSink {
    private static final String TAG = "RutorushkaDiagnostics";
    private static final String EXPORT_DIR = "diagnostics";
    private static final int MAX_CHARS = 120_000;

    private final Object lock = new Object();
    private final StringBuilder text = new StringBuilder();
    private final long startedAt = SystemClock.elapsedRealtime();
    private boolean truncated;

    public DiagnosticLog(Context context, String title) {
        line(title);
        line("Application: " + context.getPackageName());
        line("Version: " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")");
        line("Android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        line("Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")");
        line("Locale: " + Locale.getDefault());
        line("Time: " + timestamp());
        line("");
    }

    /** Appends one line prefixed with the milliseconds elapsed since the log was created. */
    @Override
    public void line(String message) {
        synchronized (lock) {
            if (truncated) {
                return;
            }
            if (text.length() >= MAX_CHARS) {
                text.append("\n...[log truncated]\n");
                truncated = true;
                return;
            }
            text.append(String.format(Locale.US, "[%7d ms] %s\n",
                    SystemClock.elapsedRealtime() - startedAt, message));
        }
    }

    /** Appends an exception with its cause chain and stack trace. */
    public void throwable(String label, Throwable throwable) {
        if (throwable == null) {
            return;
        }
        StringWriter writer = new StringWriter();
        PrintWriter printWriter = new PrintWriter(writer);
        throwable.printStackTrace(printWriter);
        printWriter.flush();
        String[] lines = writer.toString().split("\\r?\\n");
        line(label + ": " + throwable.getClass().getName()
                + (throwable.getMessage() == null ? "" : ": " + throwable.getMessage()));
        for (int index = 1; index < lines.length; index++) {
            line("  at " + lines[index].trim());
        }
    }

    public boolean isTruncated() {
        synchronized (lock) {
            return truncated;
        }
    }

    public String text() {
        synchronized (lock) {
            return text.toString();
        }
    }

    /** gzip+Base64 transfer form used by the crash-report channel. */
    public String encoded() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(text().getBytes(StandardCharsets.UTF_8));
        }
        return Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
    }

    /** Writes the plain-text log to the FileProvider cache area and returns the file. */
    public File export(Context context) throws IOException {
        File dir = new File(context.getCacheDir(), EXPORT_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("Cannot create " + dir);
        }
        File file = new File(dir, "rutorushka-diagnostics-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date())
                + ".txt");
        try (FileOutputStream stream = new FileOutputStream(file);
             Writer writer = new OutputStreamWriter(stream, StandardCharsets.UTF_8)) {
            writer.write(text());
        }
        Log.i(TAG, "Diagnostics exported to " + file);
        return file;
    }

    private static String timestamp() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date());
    }
}
