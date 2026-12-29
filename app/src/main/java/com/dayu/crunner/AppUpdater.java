package com.dayu.crunner;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AppUpdater {
    static final String OWNER = "gg18228392653-sudo";
    static final String REPOSITORY = "feiyu-c-runner";
    static final String RELEASES_URL = "https://api.github.com/repos/" + OWNER + "/" + REPOSITORY + "/releases/latest";
    static final String DOWNLOAD_PREFIX = "https://github.com/" + OWNER + "/" + REPOSITORY + "/releases/download/";
    static final String APK_NAME = "feiyu-c.apk";
    static final String CHECKSUM_NAME = "sha256.txt";
    static final String ACTION_SHOW_UPDATE = "com.dayu.crunner.action.SHOW_UPDATE";
    static final String ACTION_INSTALL_UPDATE = "com.dayu.crunner.action.INSTALL_UPDATE";
    static final String EXTRA_VERSION = "update_version";
    static final String EXTRA_CODE = "update_code";
    static final String EXTRA_URL = "update_url";
    static final String EXTRA_SHA256 = "update_sha256";
    static final String EXTRA_BYTES = "update_bytes";
    static final String PREF_PENDING = "update_install_pending";
    private static final String PREF_CODE = "update_install_pending_code";
    private static final String CHANNEL_ID = "app_updates";
    private static final int AVAILABLE_ID = 10413;
    private static final int DOWNLOADED_ID = 10414;
    private static final int CONNECT_TIMEOUT_MS = 12000;
    private static final int READ_TIMEOUT_MS = 20000;
    private static final long MAX_APK_BYTES = 100L * 1024L * 1024L;
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // Overridable only from package-private instrumentation tests.
    static String releaseEndpoint = RELEASES_URL;
    static String downloadPrefix = DOWNLOAD_PREFIX;

    static final class Release {
        final String tag, version, url, sha256;
        final int code;
        final long bytes;

        Release(String tag, String version, int code, String url, String sha256, long bytes) {
            this.tag = tag;
            this.version = version;
            this.code = code;
            this.url = url;
            this.sha256 = sha256.toLowerCase(Locale.ROOT);
            this.bytes = bytes;
        }
    }

    interface Result {
        void complete(Release release, String error);
    }

    interface DownloadProgress {
        void onProgress(String phase, long downloaded, long total, int attempt);
    }

    static final String PHASE_CONNECTING = "connecting";
    static final String PHASE_DOWNLOADING = "downloading";
    static final String PHASE_RETRYING = "retrying";
    static final String PHASE_VERIFYING = "verifying";
    private static final long PROGRESS_BYTE_STEP = 65_536L;
    private static final long PROGRESS_TIME_STEP_NS = 64_000_000L;

    private AppUpdater() {}

    static int currentVersionCode(Context context) {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return versionCode(info);
        } catch (Exception ignored) {
            return 0;
        }
    }

    static String currentVersionName(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
            return "";
        }
    }

    private static int versionCode(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? (int) info.getLongVersionCode() : info.versionCode;
    }

    static void check(Result callback) {
        final String endpoint = releaseEndpoint;
        IO.execute(() -> {
            Release release = null;
            String error = null;
            try {
                release = parseRelease(getJson(endpoint));
            } catch (Exception failure) {
                error = safeError(failure);
            }
            Release result = release;
            String failure = error;
            MAIN.post(() -> callback.complete(result, failure));
        });
    }

    static void downloadAndInstall(Activity activity, Release release, Result callback) {
        downloadAndInstall(activity, release, null, callback);
    }

    static void downloadAndInstall(Activity activity, Release release, DownloadProgress progress, Result callback) {
        final Context appContext = activity.getApplicationContext();
        IO.execute(() -> {
            File apk = null;
            String error = null;
            try {
                if (release.code <= currentVersionCode(appContext)) throw new IllegalStateException("当前已是最新版本");
                apk = download(appContext, release, progress);
                verifyDownloadedPackage(appContext, apk, release.code);
            } catch (Exception failure) {
                error = safeError(failure);
            }
            File downloaded = apk;
            String failure = error;
            MAIN.post(() -> {
                if (failure != null) {
                    callback.complete(release, failure);
                    return;
                }
                SharedPreferences prefs = installPrefs(appContext);
                prefs.edit().putBoolean(PREF_PENDING, true).putInt(PREF_CODE, release.code).commit();
                notifyDownloaded(appContext, release);
                if (!canRequestInstall(appContext)) {
                    openInstallPermission(activity);
                    callback.complete(release, null);
                    return;
                }
                String installError = launchInstaller(appContext);
                callback.complete(release, installError);
            });
        });
    }

    static void resumePendingInstall(Activity activity) {
        SharedPreferences prefs = installPrefs(activity);
        if (!prefs.getBoolean(PREF_PENDING, false) || !canRequestInstall(activity)) return;
        int expected = prefs.getInt(PREF_CODE, 0);
        File apk = cachedApk(activity);
        if (!apk.isFile()) {
            clearPending(activity);
            return;
        }
        try {
            verifyDownloadedPackage(activity, apk, expected);
            String error = launchInstaller(activity);
            if (error != null) android.widget.Toast.makeText(activity, error, android.widget.Toast.LENGTH_SHORT).show();
        } catch (Exception failure) {
            clearPending(activity);
            android.widget.Toast.makeText(activity, safeError(failure), android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    static String installCached(Activity activity) {
        File apk = cachedApk(activity);
        if (!apk.isFile()) return "没有已下载的更新包";
        if (!canRequestInstall(activity)) {
            openInstallPermission(activity);
            return "请允许安装未知应用，返回后继续安装";
        }
        try {
            int expected = installPrefs(activity).getInt(PREF_CODE, 0);
            verifyDownloadedPackage(activity, apk, expected);
            return launchInstaller(activity);
        } catch (Exception failure) {
            clearPending(activity);
            return safeError(failure);
        }
    }

    private static String launchInstaller(Context context) {
        Intent install = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("content://" + context.getPackageName() + ".updates/apk"),
                        "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(install);
            clearPending(context);
            cancelDownloadedNotification(context);
            return null;
        } catch (Exception failure) {
            return "无法打开系统安装器：" + safeError(failure);
        }
    }

    static boolean canRequestInstall(Context context) {
        return Build.VERSION.SDK_INT < 26 || context.getPackageManager().canRequestPackageInstalls();
    }

    static void openInstallPermission(Activity activity) {
        if (Build.VERSION.SDK_INT < 26) return;
        activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.getPackageName())));
    }

    private static SharedPreferences installPrefs(Context context) {
        return context.getSharedPreferences("app_updates", Context.MODE_PRIVATE);
    }

    private static void clearPending(Context context) {
        installPrefs(context).edit().remove(PREF_PENDING).remove(PREF_CODE).apply();
    }

    static boolean hasPendingDownload(Context context) {
        return installPrefs(context).getBoolean(PREF_PENDING, false) && cachedApk(context).isFile();
    }

    static File cachedApk(Context context) {
        return new File(new File(context.getCacheDir(), "updates"), APK_NAME);
    }

    private static JSONObject getJson(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setRequestMethod("GET");
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        connection.setRequestProperty("User-Agent", "FeiyuC-Android-Updater");
        try {
            int status = connection.getResponseCode();
            if (status != HttpURLConnection.HTTP_OK) throw new IllegalStateException("GitHub 返回 HTTP " + status);
            try (InputStream input = connection.getInputStream()) {
                return new JSONObject(readBounded(input, 1024 * 1024));
            }
        } finally {
            connection.disconnect();
        }
    }

    static Release parseRelease(JSONObject release) throws Exception {
        if (release.optBoolean("draft") || release.optBoolean("prerelease")) {
            throw new IllegalStateException("发布尚未生效");
        }
        String tag = release.optString("tag_name", "");
        int code = parseVersionCode(tag);
        if (code <= 0) throw new IllegalStateException("发布版本号缺少 versionCode");
        JSONObject asset = findAsset(release, APK_NAME);
        if (asset == null) throw new IllegalStateException("发布中缺少 " + APK_NAME);
        String url = asset.optString("browser_download_url", "");
        if (!url.startsWith(downloadPrefix) || !url.toLowerCase(Locale.ROOT).startsWith("https://")) {
            throw new IllegalStateException("更新包下载地址无效");
        }
        long bytes = asset.optLong("size", 0);
        if (bytes <= 0 || bytes > MAX_APK_BYTES) throw new IllegalStateException("更新包大小无效");
        String digest = asset.optString("digest", "").toLowerCase(Locale.ROOT);
        String sha = digest.startsWith("sha256:") ? digest.substring(7) : "";
        if (!isSha256(sha)) {
            JSONObject sums = findAsset(release, CHECKSUM_NAME);
            if (sums == null) throw new IllegalStateException("发布中缺少 SHA-256 校验");
            String sumUrl = sums.optString("browser_download_url", "");
            if (!sumUrl.startsWith(downloadPrefix) || !sumUrl.toLowerCase(Locale.ROOT).startsWith("https://")) {
                throw new IllegalStateException("校验文件地址无效");
            }
            String contents = getText(sumUrl);
            Matcher matcher = Pattern.compile("(?i)([0-9a-f]{64})\\s+\\*?" + Pattern.quote(APK_NAME) + "(?:\\s|$)")
                    .matcher(contents);
            if (!matcher.find()) throw new IllegalStateException("更新包校验格式无效");
            sha = matcher.group(1);
        }
        return new Release(tag, displayVersion(tag), code, url, sha, bytes);
    }

    private static boolean isSha256(String value) {
        return value != null && value.matches("[0-9a-f]{64}");
    }

    private static JSONObject findAsset(JSONObject release, String expectedName) {
        JSONArray assets = release.optJSONArray("assets");
        if (assets == null) return null;
        for (int i = 0; i < assets.length(); i++) {
            JSONObject item = assets.optJSONObject(i);
            if (item != null && expectedName.equals(item.optString("name"))) return item;
        }
        return null;
    }

    static int parseVersionCode(String tag) {
        Matcher matcher = Pattern.compile("(?:^|[^0-9])code[-_ ]?(\\d+)(?:$|[^0-9])", Pattern.CASE_INSENSITIVE).matcher(tag);
        boolean found = matcher.find();
        if (!found) {
            matcher = Pattern.compile("(?:^|[^0-9])v?\\d+\\.\\d+\\.\\d+\\+(\\d+)(?:$|[^0-9])").matcher(tag);
            found = matcher.find();
        }
        if (!found) return 0;
        try {
            int code = Integer.parseInt(matcher.group(1));
            return code > 0 ? code : 0;
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    static String displayVersion(String tag) {
        String value = tag.startsWith("v") || tag.startsWith("V") ? tag.substring(1) : tag;
        value = value.replaceFirst("(?i)[-_ ]?code[-_ ]?\\d+$", "").replaceFirst("\\+\\d+$", "");
        return value.isEmpty() ? tag : value;
    }

    private static String getText(String address) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("User-Agent", "FeiyuC-Android-Updater");
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return "";
            try (InputStream input = connection.getInputStream()) {
                return readBounded(input, 8192);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static File download(Context context, Release release, DownloadProgress progress) throws Exception {
        File directory = new File(context.getCacheDir(), "updates");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("无法创建更新缓存目录");
        File temporary = new File(directory, APK_NAME + ".part");
        File completed = new File(directory, APK_NAME);
        if (temporary.exists()) temporary.delete();
        long expectedBytes = release.bytes;
        Exception lastFailure = null;
        long received = 0;
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        final int maxAttempts = 6;
        for (int attempt = 0; attempt < maxAttempts && (expectedBytes <= 0 || received < expectedBytes); attempt++) {
            if (attempt > 0) {
                reportProgress(progress, PHASE_RETRYING, received, expectedBytes, attempt + 1);
                try { Thread.sleep(400L * attempt); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            digest.reset();
            received = temporary.isFile() ? temporary.length() : 0;
            if (received > 0) {
                try (InputStream prior = new FileInputStream(temporary)) {
                    byte[] saved = new byte[32768];
                    for (int count; (count = prior.read(saved)) != -1;) digest.update(saved, 0, count);
                }
            }
            HttpURLConnection connection = null;
            InputStream input = null;
            FileOutputStream output = null;
            boolean attemptComplete = false;
            try {
                if (attempt == 0) reportProgress(progress, PHASE_CONNECTING, received, expectedBytes, 1);
                connection = openReleaseDownload(release.url, received);
                int status = connection.getResponseCode();
                if (status == 416 && received > 0) {
                    connection.disconnect();
                    connection = null;
                    if (expectedBytes > 0 && received == expectedBytes) break;
                    temporary.delete();
                    received = 0;
                    digest.reset();
                    continue;
                }
                boolean partial = received > 0 && status == HttpURLConnection.HTTP_PARTIAL;
                if (status != HttpURLConnection.HTTP_OK && !partial) {
                    throw new IllegalStateException("下载更新失败 HTTP " + status);
                }
                if (!partial) {
                    received = 0;
                    digest.reset();
                    output = new FileOutputStream(temporary, false);
                } else {
                    String contentRange = connection.getHeaderField("Content-Range");
                    if (contentRange != null && !contentRange.startsWith("bytes " + received + "-")) {
                        throw new IOException("更新服务返回的范围不一致");
                    }
                    output = new FileOutputStream(temporary, true);
                }
                long declared = partial ? -1 : connection.getContentLengthLong();
                if (declared > MAX_APK_BYTES || received + Math.max(0, declared) > MAX_APK_BYTES) {
                    throw new IllegalStateException("更新包超过 100 MB");
                }
                if (expectedBytes <= 0 && declared > 0) expectedBytes = declared;
                input = connection.getInputStream();
                received = copyPackage(input, output, digest, received, expectedBytes, attempt + 1, progress);
                output.getFD().sync();
                if (expectedBytes > 0 && received != expectedBytes) throw new IOException("下载提前结束");
                attemptComplete = true;
            } catch (Exception failure) {
                lastFailure = failure;
                if (failure instanceof SecurityException || failure instanceof IllegalArgumentException) break;
            } finally {
                if (input != null) try { input.close(); } catch (Exception ignored) {}
                if (output != null) try { output.close(); } catch (Exception ignored) {}
                if (connection != null) connection.disconnect();
            }
            if (attemptComplete) break;
        }
        if (expectedBytes > 0 && received != expectedBytes) {
            throw new IllegalStateException("更新包下载不完整，已下载 " + received + "/" + expectedBytes + " 字节"
                    + (lastFailure == null || lastFailure.getMessage() == null ? "" : "（" + lastFailure.getMessage() + "）"));
        }
        reportProgress(progress, PHASE_VERIFYING, received, expectedBytes, maxAttempts);
        String actual = hex(digest.digest());
        if (!actual.equalsIgnoreCase(release.sha256)) {
            temporary.delete();
            throw new SecurityException("更新包 SHA-256 校验失败");
        }
        if (completed.exists() && !completed.delete()) throw new IllegalStateException("无法替换旧的更新缓存");
        if (!temporary.renameTo(completed)) throw new IllegalStateException("无法保存更新包");
        return completed;
    }

    static long copyPackage(InputStream input, OutputStream output, MessageDigest digest, long received,
                            long expectedBytes, int attempt, DownloadProgress progress) throws IOException {
        reportProgress(progress, PHASE_DOWNLOADING, received, expectedBytes, attempt);
        long lastReported = received;
        long lastReportNs = System.nanoTime();
        byte[] buffer = new byte[16384];
        for (int count; (count = input.read(buffer)) != -1;) {
            received += count;
            if (received > MAX_APK_BYTES) throw new IllegalStateException("更新包超过 100 MB");
            digest.update(buffer, 0, count);
            output.write(buffer, 0, count);
            long now = System.nanoTime();
            if (received == expectedBytes || received - lastReported >= PROGRESS_BYTE_STEP
                    || now - lastReportNs >= PROGRESS_TIME_STEP_NS) {
                reportProgress(progress, PHASE_DOWNLOADING, received, expectedBytes, attempt);
                lastReported = received;
                lastReportNs = now;
            }
        }
        if (received != lastReported) reportProgress(progress, PHASE_DOWNLOADING, received, expectedBytes, attempt);
        return received;
    }

    private static void reportProgress(DownloadProgress progress, String phase, long downloaded,
                                       long total, int attempt) {
        if (progress == null) return;
        final long done = Math.max(0, downloaded);
        final long size = Math.max(0, total);
        MAIN.post(() -> progress.onProgress(phase, done, size, Math.max(1, attempt)));
    }

    private static HttpURLConnection openReleaseDownload(String address, long offset) throws Exception {
        URL current = new URL(address);
        for (int redirects = 0; redirects <= 5; redirects++) {
            if (!"https".equalsIgnoreCase(current.getProtocol()) || !isTrustedDownloadHost(current.getHost())) {
                throw new SecurityException("更新包下载地址不可信");
            }
            HttpURLConnection connection = (HttpURLConnection) current.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", "FeiyuC-Android-Updater");
            connection.setRequestProperty("Accept", "application/octet-stream");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (offset > 0) connection.setRequestProperty("Range", "bytes=" + offset + "-");
            try {
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    connection.disconnect();
                    if (location == null || redirects == 5) throw new IOException("更新下载重定向无效");
                    current = new URL(current, location);
                    continue;
                }
                return connection;
            } catch (Exception failure) {
                connection.disconnect();
                throw failure;
            }
        }
        throw new IOException("更新下载重定向过多");
    }

    private static boolean isTrustedDownloadHost(String host) {
        if (host == null) return false;
        String value = host.toLowerCase(Locale.ROOT);
        return "github.com".equals(value) || value.endsWith(".githubusercontent.com");
    }

    private static void verifyDownloadedPackage(Context context, File apk, int expectedCode) throws Exception {
        PackageManager manager = context.getPackageManager();
        PackageInfo archive;
        PackageInfo installed;
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                archive = manager.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
                installed = manager.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            } else {
                archive = manager.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
                installed = manager.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNATURES);
            }
        } catch (Exception failure) {
            throw new SecurityException("更新包无法解析");
        }
        if (archive == null || installed == null || !context.getPackageName().equals(archive.packageName)) {
            throw new SecurityException("更新包不是肥鱼C");
        }
        if (expectedCode > 0 && versionCode(archive) != expectedCode) throw new SecurityException("更新包版本与发布不一致");
        if (versionCode(archive) <= versionCode(installed)) throw new SecurityException("更新包版本未高于当前版本");
        byte[][] archiveCerts;
        byte[][] installedCerts;
        if (Build.VERSION.SDK_INT >= 28) {
            Signature[] next = archive.signingInfo == null ? null : archive.signingInfo.getApkContentsSigners();
            Signature[] current = installed.signingInfo == null ? null : installed.signingInfo.getApkContentsSigners();
            archiveCerts = certificateDigests(next);
            installedCerts = certificateDigests(current);
        } else {
            archiveCerts = certificateDigests(archive.signatures);
            installedCerts = certificateDigests(installed.signatures);
        }
        if (archiveCerts.length == 0 || installedCerts.length == 0 || archiveCerts.length != installedCerts.length) {
            throw new SecurityException("更新包签名无效");
        }
        Arrays.sort(archiveCerts, AppUpdater::compareBytes);
        Arrays.sort(installedCerts, AppUpdater::compareBytes);
        for (int i = 0; i < archiveCerts.length; i++) {
            if (!MessageDigest.isEqual(archiveCerts[i], installedCerts[i])) throw new SecurityException("更新包签名与已安装应用不一致");
        }
    }

    private static byte[][] certificateDigests(Signature[] signatures) throws Exception {
        if (signatures == null) return new byte[0][];
        byte[][] result = new byte[signatures.length][];
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < signatures.length; i++) result[i] = sha.digest(signatures[i].toByteArray());
        return result;
    }

    private static int compareBytes(byte[] left, byte[] right) {
        int count = Math.min(left.length, right.length);
        for (int i = 0; i < count; i++) {
            int difference = (left[i] & 255) - (right[i] & 255);
            if (difference != 0) return difference;
        }
        return Integer.compare(left.length, right.length);
    }

    private static String readBounded(InputStream input, int maxBytes) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            total += count;
            if (total > maxBytes) throw new IllegalStateException("更新服务响应过大");
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String hex(byte[] digest) {
        StringBuilder result = new StringBuilder(digest.length * 2);
        for (byte value : digest) result.append(String.format(Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }

    private static NotificationManager notifications(Context context) {
        return (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
    }

    private static boolean canNotify(Context context) {
        return Build.VERSION.SDK_INT < 33 || context.checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                == PackageManager.PERMISSION_GRANTED;
    }

    private static void ensureChannel(NotificationManager manager, Context context) {
        if (manager != null && Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "应用更新", NotificationManager.IMPORTANCE_DEFAULT));
        }
    }

    private static Intent showUpdateIntent(Context context, Release release) {
        return new Intent(context, MainActivity.class).setAction(ACTION_SHOW_UPDATE)
                .putExtra(EXTRA_VERSION, release.tag).putExtra(EXTRA_CODE, release.code)
                .putExtra(EXTRA_URL, release.url).putExtra(EXTRA_SHA256, release.sha256)
                .putExtra(EXTRA_BYTES, release.bytes)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    }

    static void notifyUpdateAvailable(Context context, Release release) {
        NotificationManager manager = notifications(context);
        if (manager == null || !canNotify(context)) return;
        ensureChannel(manager, context);
        PendingIntent pending = PendingIntent.getActivity(context, AVAILABLE_ID, showUpdateIntent(context, release),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = builder(context);
        Notification notification = builder.setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("肥鱼C " + release.version + " 可用")
                .setContentText("点击查看并下载更新")
                .setContentIntent(pending).setAutoCancel(true).build();
        manager.notify(AVAILABLE_ID, notification);
    }

    static void cancelAvailableNotification(Context context) {
        NotificationManager manager = notifications(context);
        if (manager != null) manager.cancel(AVAILABLE_ID);
    }

    private static void cancelDownloadedNotification(Context context) {
        NotificationManager manager = notifications(context);
        if (manager != null) manager.cancel(DOWNLOADED_ID);
    }

    private static void notifyDownloaded(Context context, Release release) {
        NotificationManager manager = notifications(context);
        if (manager == null || !canNotify(context)) return;
        ensureChannel(manager, context);
        Intent open = new Intent(context, MainActivity.class).setAction(ACTION_INSTALL_UPDATE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pending = PendingIntent.getActivity(context, DOWNLOADED_ID, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notification = builder(context).setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("肥鱼C " + release.version + " 更新已下载")
                .setContentText("点击安装新版本")
                .setContentIntent(pending).setAutoCancel(true).build();
        manager.notify(DOWNLOADED_ID, notification);
    }

    @SuppressWarnings("deprecation")
    private static Notification.Builder builder(Context context) {
        return Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(context, CHANNEL_ID) : new Notification.Builder(context);
    }

    static Release releaseFromIntent(Intent intent) {
        if (intent == null || !ACTION_SHOW_UPDATE.equals(intent.getAction())) return null;
        String tag = intent.getStringExtra(EXTRA_VERSION);
        String url = intent.getStringExtra(EXTRA_URL);
        String sha = intent.getStringExtra(EXTRA_SHA256);
        int code = intent.getIntExtra(EXTRA_CODE, 0);
        long bytes = intent.getLongExtra(EXTRA_BYTES, 0);
        if (tag == null || url == null || sha == null || code <= 0 || !url.startsWith(downloadPrefix)
                || !isSha256(sha.toLowerCase(Locale.ROOT))) return null;
        if (bytes < 0 || bytes > MAX_APK_BYTES) bytes = 0;
        return new Release(tag, displayVersion(tag), code, url, sha, bytes);
    }

    private static String safeError(Exception error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) return "更新服务暂时不可用";
        return message.length() > 180 ? message.substring(0, 180) : message;
    }
}
