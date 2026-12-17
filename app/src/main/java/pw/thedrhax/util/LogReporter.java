/**
 * Wi-Fi в метро (pw.thedrhax.mosmetro, Moscow Wi-Fi autologin)
 */

package pw.thedrhax.util;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import org.json.simple.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import pw.thedrhax.mosmetro.BuildConfig;

/**
 * Uploads debug logs and crash traces for QA/tester builds only.
 * Completely disabled in normal release and debug builds.
 */
public final class LogReporter {
    private static final String WORK_NAME = "WifiMetroLogReport";
    private static final String CRASH_FILE = "crash-pending.txt";
    private static final int MAX_LOG_LINES = 1000;

    private LogReporter() {}

    public static boolean isEnabled() {
        return BuildConfig.LOG_REPORT_ENABLED
                && BuildConfig.LOG_REPORT_URL != null
                && !BuildConfig.LOG_REPORT_URL.isEmpty();
    }

    public static void installCrashHandler(@NonNull Context context) {
        if (!isEnabled()) return;
        final Context app = context.getApplicationContext();

        // Flush any crash saved from a previous run
        File pending = new File(app.getFilesDir(), CRASH_FILE);
        if (pending.exists()) {
            enqueue(app, "CRASH", "UncaughtException", "CRASH_PENDING");
        }

        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            String trace = Log.getStackTraceString(throwable);
            try {
                try (FileWriter fw = new FileWriter(new File(app.getFilesDir(), CRASH_FILE), false)) {
                    fw.write("Thread: " + thread.getName() + "\n" + trace);
                }
            } catch (Throwable ignored) {}

            // Best-effort immediate upload (up to 1.5s) in case the app crashes before WorkManager runs
            Thread uploader = new Thread(() -> {
                try {
                    sendNow(app, "CRASH", throwable.getClass().getSimpleName(), "CRASH",
                            "Thread: " + thread.getName() + "\n" + trace);
                    new File(app.getFilesDir(), CRASH_FILE).delete();
                } catch (Throwable ignored) {}
            });
            uploader.start();
            try {
                uploader.join(1500);
            } catch (InterruptedException ignored) {}

            if (prev != null) {
                prev.uncaughtException(thread, throwable);
            }
        });
    }

    public static void enqueue(@NonNull Context context, String ssid, String provider, String result) {
        if (!isEnabled()) return;
        final Context app = context.getApplicationContext();
        final String s = ssid != null ? ssid : "";
        final String p = provider != null ? provider : "";
        final String r = result != null ? result : "";

        // Try immediate background upload first (after unbinding from unauthenticated Wi-Fi),
        // and fall back to WorkManager when the device is offline.
        new Thread(() -> {
            try {
                new WifiUtils(app).unbind();
                if (sendNow(app, s, p, r, readPendingCrash(app))) {
                    new File(app.getFilesDir(), CRASH_FILE).delete();
                    return;
                }
            } catch (Throwable ignored) {}
            enqueueWork(app, s, p, r);
        }, "WifiMetro-LogReporter").start();
    }

    private static void enqueueWork(@NonNull Context app, String ssid, String provider, String result) {
        try {
            Data input = new Data.Builder()
                    .putString("ssid", ssid)
                    .putString("provider", provider)
                    .putString("result", result)
                    .build();

            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();

            OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(ReportWorker.class)
                    .setConstraints(constraints)
                    .setInputData(input)
                    .build();

            WorkManager.getInstance(app)
                    .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request);
        } catch (Exception ex) {
            Logger.log(Logger.LEVEL.DEBUG, ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean sendNow(@NonNull Context context, String ssid, String provider,
                                   String result, String extraCrash) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (extraCrash != null && !extraCrash.isEmpty()) {
            sb.append("=== CRASH ===\n").append(extraCrash).append("\n=== LOG ===\n");
        }

        List<CharSequence> lines = Logger.read(Logger.LEVEL.DEBUG);
        int start = Math.max(0, lines.size() - MAX_LOG_LINES);
        for (int i = start; i < lines.size(); i++) {
            sb.append(lines.get(i)).append('\n');
        }

        JSONObject payload = new JSONObject();
        payload.put("ts", System.currentTimeMillis());
        payload.put("uuid", UUID.get(context));
        payload.put("appVersion", Version.getFormattedVersion());
        payload.put("manufacturer", Build.MANUFACTURER);
        payload.put("model", Build.MODEL);
        payload.put("androidRelease", Build.VERSION.RELEASE);
        payload.put("androidSdk", Build.VERSION.SDK_INT);
        payload.put("ssid", ssid);
        payload.put("provider", provider);
        payload.put("result", result);
        payload.put("log", sb.toString());

        try {
            new WifiUtils(context).unbind();
        } catch (Throwable ignored) {}

        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build();

        Request.Builder req = new Request.Builder()
                .url(BuildConfig.LOG_REPORT_URL)
                .post(RequestBody.create(
                        MediaType.parse("application/json; charset=utf-8"),
                        payload.toJSONString()
                ));

        if (BuildConfig.LOG_REPORT_TOKEN != null && !BuildConfig.LOG_REPORT_TOKEN.isEmpty()) {
            req.header("Authorization", "Bearer " + BuildConfig.LOG_REPORT_TOKEN);
        }

        try (Response resp = client.newCall(req.build()).execute()) {
            if (resp.isSuccessful()) return true;
            if (resp.code() >= 500 || resp.code() == 429) {
                throw new IOException("HTTP " + resp.code());
            }
            return false;
        }
    }

    private static String readPendingCrash(@NonNull Context context) {
        File f = new File(context.getFilesDir(), CRASH_FILE);
        if (!f.exists()) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
        } catch (IOException ignored) {}
        return sb.toString();
    }

    public static final class ReportWorker extends Worker {
        public ReportWorker(@NonNull Context context, @NonNull WorkerParameters params) {
            super(context, params);
        }

        @NonNull
        @Override
        public Result doWork() {
            if (!isEnabled()) return Result.success();
            Context app = getApplicationContext();
            String pending = readPendingCrash(app);
            try {
                boolean ok = sendNow(
                        app,
                        getInputData().getString("ssid"),
                        getInputData().getString("provider"),
                        getInputData().getString("result"),
                        pending
                );
                if (ok) {
                    new File(app.getFilesDir(), CRASH_FILE).delete();
                    return Result.success();
                }
                return Result.failure();
            } catch (IOException ex) {
                Logger.log(Logger.LEVEL.DEBUG, ex);
                return Result.retry();
            }
        }
    }
}
