package com.prostosok.kadr;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Checks the GitHub release feed for a newer build and installs it from inside the app.
 *
 * <p>The app keeps working fully offline: the check is one small HTTPS request to the public
 * release feed, it sends no personal data, and it can be skipped. The download goes to the app
 * cache and the system installer asks the user for permission, as with any APK.
 */
public final class UpdateChecker {

    private static final String RELEASE_API =
            "https://api.github.com/repos/prostosok35-cmd/kadr-crop/releases/latest";
    private static final String USER_AGENT = "Kadr-Android";
    private static final int TIMEOUT_MS = 12_000;

    /** One published release with an APK asset. */
    public static final class Release {
        public final String versionName;
        public final String notes;
        public final String apkUrl;
        public final long sizeBytes;

        Release(String versionName, String notes, String apkUrl, long sizeBytes) {
            this.versionName = versionName;
            this.notes = notes;
            this.apkUrl = apkUrl;
            this.sizeBytes = sizeBytes;
        }
    }

    public interface CheckCallback {
        void onResult(@Nullable Release release, @Nullable String error);
    }

    public interface DownloadCallback {
        void onProgress(int percent);

        void onDone(@Nullable File apk, @Nullable String error);
    }

    private final Context context;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    public UpdateChecker(Context context) {
        this.context = context.getApplicationContext();
    }

    public String currentVersionName() {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "0" : info.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "0";
        }
    }

    /** Asks the release feed for the newest version on a background thread. */
    public void check(final CheckCallback callback) {
        executor.execute(() -> {
            Release release = null;
            String error = null;
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(RELEASE_API).openConnection();
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(TIMEOUT_MS);
                connection.setRequestProperty("User-Agent", USER_AGENT);
                connection.setRequestProperty("Accept", "application/vnd.github+json");
                int code = connection.getResponseCode();
                if (code != 200) {
                    error = "Сервер ответил " + code;
                } else {
                    String body = readAll(connection.getInputStream());
                    release = parse(body);
                    if (release == null) {
                        error = "В релизе нет установочного файла";
                    }
                }
            } catch (Exception e) {
                error = e.getMessage() == null ? "Нет связи" : e.getMessage();
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
            final Release found = release;
            final String failure = error;
            main.post(() -> callback.onResult(found, failure));
        });
    }

    /** True when {@code remote} is a newer version than the one installed. */
    public boolean isNewer(String remote) {
        return compareVersions(remote, currentVersionName()) > 0;
    }

    static int compareVersions(String a, String b) {
        int[] left = versionParts(a);
        int[] right = versionParts(b);
        int size = Math.max(left.length, right.length);
        for (int i = 0; i < size; i++) {
            int l = i < left.length ? left[i] : 0;
            int r = i < right.length ? right[i] : 0;
            if (l != r) {
                return l > r ? 1 : -1;
            }
        }
        return 0;
    }

    /** Reads the digits of a tag like {@code v1.6.0} into version parts. */
    static int[] versionParts(String value) {
        if (value == null) {
            return new int[0];
        }
        String digits = value.replaceAll("[^0-9.]", " ");
        String[] pieces = digits.trim().split("\\.");
        int[] parts = new int[Math.min(3, pieces.length)];
        for (int i = 0; i < parts.length; i++) {
            try {
                parts[i] = Integer.parseInt(pieces[i].trim());
            } catch (NumberFormatException ignored) {
                parts[i] = 0;
            }
        }
        return parts;
    }

    @Nullable
    private static Release parse(String json) throws Exception {
        JSONObject root = new JSONObject(json);
        String tag = root.optString("tag_name", "");
        if (tag.isEmpty()) {
            return null;
        }
        String notes = root.optString("body", "");
        JSONArray assets = root.optJSONArray("assets");
        if (assets == null) {
            return null;
        }
        String apkUrl = null;
        long size = 0L;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            String name = asset.optString("name", "");
            if (name.endsWith(".apk")) {
                apkUrl = asset.optString("browser_download_url", null);
                size = asset.optLong("size", 0L);
                break;
            }
        }
        if (apkUrl == null) {
            return null;
        }
        String version = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        return new Release(version, notes, apkUrl, size);
    }

    /** Downloads the APK into the app cache on a background thread. */
    public void download(final Release release, final DownloadCallback callback) {
        executor.execute(() -> {
            File apk = null;
            String error = null;
            HttpURLConnection connection = null;
            File folder = new File(context.getCacheDir(), "updates");
            try {
                if (!folder.exists() && !folder.mkdirs()) {
                    throw new IllegalStateException("Нет места для загрузки");
                }
                File target = new File(folder, "kadr-" + release.versionName + ".apk");
                if (target.exists() && !target.delete()) {
                    throw new IllegalStateException("Не удалось заменить старый файл");
                }
                connection = (HttpURLConnection) new URL(release.apkUrl).openConnection();
                connection.setConnectTimeout(TIMEOUT_MS);
                connection.setReadTimeout(30_000);
                connection.setRequestProperty("User-Agent", USER_AGENT);
                connection.setInstanceFollowRedirects(true);
                int code = connection.getResponseCode();
                if (code != 200) {
                    throw new IllegalStateException("Сервер ответил " + code);
                }
                long total = release.sizeBytes > 0 ? release.sizeBytes : connection.getContentLength();
                long copied = 0L;
                int lastPercent = -1;
                try (InputStream in = connection.getInputStream();
                     OutputStream out = new FileOutputStream(target)) {
                    byte[] buffer = new byte[32 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        copied += read;
                        if (total > 0) {
                            int percent = (int) Math.min(100, copied * 100 / total);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                final int shown = percent;
                                main.post(() -> callback.onProgress(shown));
                            }
                        }
                    }
                }
                // A truncated or HTML error page must never reach the installer.
                if (total > 0 && copied != total) {
                    throw new IllegalStateException("Файл скачался не полностью");
                }
                if (!isZip(target)) {
                    throw new IllegalStateException("Скачался не установочный файл");
                }
                apk = target;
            } catch (Exception e) {
                error = e.getMessage() == null ? "Ошибка загрузки" : e.getMessage();
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
            final File done = apk;
            final String failure = error;
            main.post(() -> callback.onDone(done, failure));
        });
    }

    /** Hands the downloaded APK to the system installer. */
    public boolean install(File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(context,
                    context.getPackageName() + ".updates", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            }
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** True when the system allows this app to install packages. */
    public boolean canRequestInstall() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return context.getPackageManager().canRequestPackageInstalls();
        }
        return true;
    }

    public void openInstallSettings() {
        try {
            Intent intent = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Exception ignored) {
            // Nothing else to open on this device.
        }
    }

    private static boolean isZip(File file) {
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] head = new byte[2];
            if (in.read(head) != 2) {
                return false;
            }
            return head[0] == 'P' && head[1] == 'K';
        } catch (Exception e) {
            return false;
        }
    }

    private static String readAll(InputStream in) throws Exception {
        try (InputStream input = in) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return out.toString("UTF-8");
        }
    }
}
