package com.github.dimzon.rutorushka.tv.data;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.github.dimzon.rutorushka.tv.BuildConfig;

import org.json.JSONObject;

import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Stores the last uncaught exception and sends it through FormSubmit on the next launch. */
public final class CrashReporter {
    private static final String TAG = "RutorushkaCrashReporter";
    // rot13-scrambled so a plain strings dump of the APK does not reveal the form-to-mail URL
    private static final String ENDPOINT = rot13("uggcf://sbezfhozvg.pb/nwnk/44r36q25sp0o0n147876q92q6807267s");
    private static final String DIR = "crash";
    private static final String FILE = "last_crash.txt";
    private static final String ATTEMPTS_FILE = FILE + ".attempts";
    /** One report must not be retried forever: slow TV networks re-mailed a single report 5 times. */
    private static final int MAX_SEND_ATTEMPTS = 3;
    private static final int MAX_REPORT_CHARS = 14_000;
    private static final int TIMEOUT_MS = 5_000;

    private CrashReporter() {
    }

    public static void save(Context context, Thread thread, Throwable throwable) {
        try {
            String report = buildReport(context, thread, throwable);
            File dir = new File(context.getFilesDir(), DIR);
            if (!dir.exists() && !dir.mkdirs()) {
                return;
            }
            try (FileOutputStream stream = new FileOutputStream(new File(dir, FILE))) {
                stream.write(report.getBytes("UTF-8"));
            }
            // A fresh report gets a fresh send budget (see MAX_SEND_ATTEMPTS).
            attemptsFile(context).delete();
        } catch (Throwable exception) {
            Log.e(TAG, "save failed", exception);
        }
    }

    /** Sends a report from the previous run without blocking application startup. */
    public static void uploadPendingAsync(Context context) {
        try {
            Context appContext = context.getApplicationContext();
            final Context uploadContext = appContext != null ? appContext : context;
            Thread worker = new Thread(() -> {
                try {
                    String report = readPending(uploadContext);
                    if (report != null) {
                        sendBlocking(uploadContext, report);
                    }
                } catch (Throwable exception) {
                    Log.e(TAG, "upload failed", exception);
                }
            }, "crash-upload");
            worker.setDaemon(true);
            worker.start();
        } catch (Throwable exception) {
            Log.e(TAG, "upload start failed", exception);
        }
    }

    private static boolean sendBlocking(Context context, String report) {
        return sendBlocking(context, subject(appLabel(context), appVersion(),
                BuildConfig.VERSION_CODE, signatureFromReport(report)), report);
    }

    /** Sends a diagnostics log through the same channel used for crash reports. */
    public static boolean sendDiagnosticLog(Context context, String encodedLog) {
        Context appContext = context.getApplicationContext();
        Context sendContext = appContext != null ? appContext : context;
        String subject = appLabel(sendContext) + " " + appVersion()
                + " (" + BuildConfig.VERSION_CODE + ") diagnostic";
        return sendBlocking(sendContext, subject, "diagnostic gzip+base64\n" + encodedLog);
    }

    private static boolean sendBlocking(Context context, String subject, String report) {
        Response response = null;
        try {
            JSONObject json = new JSONObject();
            json.put("_subject", subject);
            json.put("_captcha", "false");
            json.put("_template", "table");
            json.put("report", report);

            RequestBody body = RequestBody.create(
                    MediaType.parse("application/json; charset=utf-8"),
                    json.toString().getBytes("UTF-8"));
            Request request = new Request.Builder()
                    .url(ENDPOINT)
                    .post(body)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Accept", "application/json")
                    .header("Origin", "https://github.com")
                    .header("Referer", "https://github.com/dimzon/Rutorushka")
                    .header("User-Agent", "Rutorushka/" + appVersion())
                    .build();

            response = NetworkClient.getInstance(context).newCall(request, TIMEOUT_MS).execute();

            // execute() returned: the POST is fully out. FormSubmit delivers the mail even
            // when reading its JSON reply times out on a slow TV network, so a failure past
            // this point still counts as delivered (one report used to be mailed 5 times
            // through such retries).
            int code = response.code();
            ResponseBody responseBody = response.body();
            String responseText = responseBody == null ? "" : responseBody.string();

            if (code == 200
                    && "true".equals(new JSONObject(responseText).optString("success"))) {
                clearIfUnchanged(context, report);
                return true;
            }

            Log.e(TAG, "send failed: " + code + " " + responseText);
        } catch (Throwable exception) {
            Log.e(TAG, "send failed", exception);

            if (response != null) {
                clearIfUnchanged(context, report);
                return true;
            }
        } finally {
            if (response != null) {
                response.close();
            }
        }

        noteSendFailure(context);
        return false;
    }

    private static String buildReport(Context context, Thread thread, Throwable throwable) {
        StringWriter writer = new StringWriter();
        PrintWriter printWriter = new PrintWriter(writer);

        printWriter.println("Rutorushka crash report");
        printWriter.println("Application: " + context.getPackageName());
        printWriter.println("Version: " + appVersion() + " (" + BuildConfig.VERSION_CODE + ")");
        printWriter.println("Android: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        printWriter.println("Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")");
        printWriter.println("Locale: " + Locale.getDefault());
        printWriter.println("Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(new Date()));
        printWriter.println("Thread: " + thread.getName() + " (" + thread.getId() + ")");
        printWriter.println("signature " + signature(throwable));
        printWriter.println("Exception: " + throwable.getClass().getName());
        printWriter.println("Message: " + throwable.getMessage());
        printWriter.println();
        throwable.printStackTrace(printWriter);
        printWriter.flush();

        String report = writer.toString();
        if (report.length() > MAX_REPORT_CHARS) {
            report = report.substring(0, MAX_REPORT_CHARS) + "\n...[truncated]";
        }
        return report;
    }

    static String subject(String appName, String versionName, int versionCode, String signature) {
        return appName + " " + versionName + " (" + versionCode + ") crash " + signature;
    }

    /** rot13: shifts letters by 13 and back; digits and separators pass through. */
    private static String rot13(String value) {
        char[] chars = value.toCharArray();
        for (int i = 0; i < chars.length; i++) {
            char c = chars[i];
            if (c >= 'a' && c <= 'z') {
                c = (char) ('a' + (c - 'a' + 13) % 26);
            } else if (c >= 'A' && c <= 'Z') {
                c = (char) ('A' + (c - 'A' + 13) % 26);
            }
            chars[i] = c;
        }
        return new String(chars);
    }

    /** SHA-256 of the root exception class and its first 8 frames, shortened to 8 hex digits. */
    static String signature(Throwable throwable) {
        Throwable root = throwable;
        for (int depth = 0; root.getCause() != null && root.getCause() != root && depth < 10; depth++) {
            root = root.getCause();
        }
        return signature(root.getClass().getName(), root.getStackTrace());
    }

    static String signature(String rootClassName, StackTraceElement[] frames) {
        try {
            StringBuilder key = new StringBuilder(rootClassName);
            for (int index = 0; index < Math.min(8, frames.length); index++) {
                key.append('|').append(frames[index].getClassName())
                        .append('#').append(frames[index].getMethodName());
            }

            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(key.toString().getBytes("UTF-8"));
            String hex = new BigInteger(1, digest).toString(16);
            while (hex.length() < 64) {
                hex = "0" + hex;
            }
            return hex.substring(0, 8);
        } catch (Throwable exception) {
            return "unknown";
        }
    }

    static String signatureFromReport(String report) {
        if (report == null) {
            return "unknown";
        }
        for (String line : report.split("\\r?\\n")) {
            if (line.startsWith("signature ")) {
                String signature = line.substring("signature ".length()).trim();
                return signature.isEmpty() ? "unknown" : signature;
            }
        }
        return "unknown";
    }

    private static String appLabel(Context context) {
        try {
            return context.getString(com.github.dimzon.rutorushka.tv.R.string.app_name);
        } catch (Throwable exception) {
            return "Rutorushka";
        }
    }

    private static String appVersion() {
        return BuildConfig.VERSION_NAME;
    }

    private static File crashFile(Context context) {
        return new File(new File(context.getFilesDir(), DIR), FILE);
    }

    private static String readPending(Context context) {
        try {
            File file = crashFile(context);
            String report = readFile(file);
            if (report == null) {
                return null;
            }
            String reason = CrashBlacklist.reasonFor(report);
            if (reason != null) {
                Log.i(TAG, "crash upload suppressed: " + reason);
                clear(context);
                return null;
            }
            if (sendAttempts(context) >= MAX_SEND_ATTEMPTS) {
                Log.i(TAG, "crash upload dropped: too many send attempts");
                clear(context);
                return null;
            }
            return report;
        } catch (Throwable exception) {
            Log.e(TAG, "read failed", exception);
            return null;
        }
    }

    private static String readFile(File file) throws Exception {
        if (!file.isFile()) {
            return null;
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), "UTF-8"))) {
            StringBuilder result = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                result.append(line).append('\n');
            }
            return result.toString();
        }
    }

    /** Deletes the uploaded report only if a newer crash has not replaced it. */
    private static void clearIfUnchanged(Context context, String sentReport) {
        try {
            File file = crashFile(context);
            String current = readFile(file);
            if (sentReport.equals(current)) {
                file.delete();
                attemptsFile(context).delete();
            }
        } catch (Throwable exception) {
            Log.e(TAG, "clear failed", exception);
        }
    }

    private static void clear(Context context) {
        crashFile(context).delete();
        attemptsFile(context).delete();
    }

    private static File attemptsFile(Context context) {
        return new File(new File(context.getFilesDir(), DIR), ATTEMPTS_FILE);
    }

    private static int sendAttempts(Context context) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(attemptsFile(context)), "UTF-8"))) {
            String line = reader.readLine();
            return line == null ? 0 : Integer.parseInt(line.trim());
        } catch (Throwable exception) {
            return 0;
        }
    }

    private static void noteSendFailure(Context context) {
        try {
            File file = attemptsFile(context);
            if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
                return;
            }
            try (FileOutputStream stream = new FileOutputStream(file)) {
                stream.write(Integer.toString(sendAttempts(context) + 1).getBytes("UTF-8"));
            }
        } catch (Throwable exception) {
            Log.e(TAG, "attempts write failed", exception);
        }
    }
}
