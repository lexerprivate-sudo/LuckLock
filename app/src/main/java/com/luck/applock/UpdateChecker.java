package com.luck.applock;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Checks the GitHub repo's latest Release for a newer LuckLock build and
 * downloads its APK. This is the "update like a Play Store app" path for a
 * sideloaded F-Droid/GitHub-distributed app:
 *
 *   new release published (tag vX.Y.Z)
 *     -> app checks api.github.com/.../releases/latest on launch
 *     -> user taps "Download & install"
 *     -> APK falls to cache and PackageInstaller installs it
 *        (system confirmation dialog — Android requires the tap for
 *        non-Device-Owner apps; there is no fully silent sideload install)
 *
 * The repo must be PUBLIC for unauthenticated release lookups from phones.
 * Release APKs must all be signed with the same keystore (see
 * app/build.gradle.kts) or Android refuses the in-place update.
 */
public final class UpdateChecker {

    static final String REPO = "lexerprivate-sudo/LuckLock";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/" + REPO + "/releases/latest";
    private static final int TIMEOUT_MS = 15_000;

    private UpdateChecker() {}

    public static final class UpdateInfo {
        public final String tag;          // e.g. "v1.0.1"
        public final String versionName;  // e.g. "1.0.1"
        public final String apkUrl;
        public final String apkName;
        public final String sha256;       // asset digest from the API, may be ""

        UpdateInfo(String tag, String versionName, String apkUrl, String apkName,
                   String sha256) {
            this.tag = tag;
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.apkName = apkName;
            this.sha256 = sha256 == null ? "" : sha256;
        }
    }

    public interface Callback {
        void onUpdateAvailable(UpdateInfo info);
        void onUpToDate();
        void onError(String message);
    }

    /** Current installed versionName (e.g. "1.0.0"), or "0.0.0" on failure. */
    public static String currentVersionName(Context context) {
        try {
            PackageInfo ri = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            return ri.versionName == null ? "0.0.0" : ri.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "0.0.0";
        }
    }

    /** Compare dotted versions; returns >0 if a is newer. Non-numeric parts = 0. */
    static int compareVersions(String a, String b) {
        int[] pa = parseVersion(a);
        int[] pb = parseVersion(b);
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = i < pa.length ? pa[i] : 0;
            int vb = i < pb.length ? pb[i] : 0;
            if (va != vb) return va - vb;
        }
        return 0;
    }

    private static int[] parseVersion(String version) {
        if (version == null) return new int[0];
        String v = version.trim();
        if (v.startsWith("v") || v.startsWith("V")) v = v.substring(1);
        String[] parts = v.split("[^0-9]+");
        java.util.List<Integer> out = new java.util.ArrayList<>();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            try {
                out.add(Integer.parseInt(p));
            } catch (NumberFormatException ignored) {
            }
        }
        int[] result = new int[out.size()];
        for (int i = 0; i < out.size(); i++) result[i] = out.get(i);
        return result;
    }

    /** Blocking network call — call from a background thread. */
    public static void checkForUpdate(Context context, Callback callback) {
        try {
            HttpURLConnection conn = openGet(LATEST_RELEASE_API);
            String body = readFully(conn);
            JSONObject release = new JSONObject(body);
            String tag = release.optString("tag_name", "");
            String version = tag.startsWith("v") ? tag.substring(1) : tag;

            String apkUrl = null;
            String apkName = null;
            String apkDigest = "";
            JSONArray assets = release.optJSONArray("assets");
            if (assets != null) {
                // Prefer the signed release APK if a release ever ships
                // side assets (debug/splits); fall back to the first APK.
                for (int pass = 0; pass < 2 && apkUrl == null; pass++) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject asset = assets.getJSONObject(i);
                        String name = asset.optString("name", "");
                        String lower = name.toLowerCase();
                        boolean prefer = pass == 0 && lower.contains("release");
                        if (lower.endsWith(".apk") && (prefer || pass == 1)) {
                            apkName = name;
                            apkUrl = asset.optString("browser_download_url", "");
                            apkDigest = asset.optString("digest", "");
                            break;
                        }
                    }
                }
            }

            String current = currentVersionName(context);
            if (apkUrl != null && !apkUrl.isEmpty()
                    && compareVersions(version, current) > 0) {
                callback.onUpdateAvailable(
                        new UpdateInfo(tag, version, apkUrl, apkName, apkDigest));
            } else {
                callback.onUpToDate();
            }
        } catch (Exception e) {
            callback.onError(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /** Blocking download to cacheDir/updates/<apkName>. Call off the UI thread. */
    public static File downloadApk(Context context, UpdateInfo info) throws Exception {
        File dir = new File(context.getCacheDir(), "updates");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String safeName = (info.apkName == null || info.apkName.isEmpty())
                ? "LuckLock-update.apk" : info.apkName.replaceAll("[^A-Za-z0-9._-]", "_");
        File dest = new File(dir, safeName);
        HttpURLConnection conn = openGet(info.apkUrl);
        MessageDigest digest = null;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception ignored) {
        }
        try (InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                if (digest != null) digest.update(buffer, 0, read);
            }
            out.flush();
        } finally {
            conn.disconnect();
        }
        // Integrity: verify against the digest GitHub reports for the
        // asset when present; a corrupted/tampered download must never
        // reach the installer.
        String expected = info.sha256 == null ? "" : info.sha256.trim();
        int colon = expected.indexOf(':');
        if (colon >= 0) expected = expected.substring(colon + 1);
        if (digest != null && !expected.isEmpty()) {
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b & 0xff));
            }
            if (!hex.toString().equalsIgnoreCase(expected)) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
                throw new Exception("Download integrity check failed");
            }
        }
        return dest;
    }

    private static HttpURLConnection openGet(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "LuckLock-Updater");
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new Exception("HTTP " + code + " from " + url);
        }
        return conn;
    }

    private static String readFully(HttpURLConnection conn) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = conn.getInputStream();
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        } finally {
            conn.disconnect();
        }
        return sb.toString();
    }
}
