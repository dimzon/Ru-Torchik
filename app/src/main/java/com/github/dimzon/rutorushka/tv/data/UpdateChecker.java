package com.github.dimzon.rutorushka.tv.data;

import androidx.annotation.Keep;
import androidx.annotation.Nullable;

import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GitHub release logic: API first, Atom/HTML fallback, and an ordered list of download
 * candidates. All network access goes through {@link UpdateAccess}; tests inject a fake.
 */
public final class UpdateChecker {
    public static final String REPOSITORY_URL = "https://github.com/dimzon/Ru-Torchik";

    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/dimzon/Ru-Torchik/releases/latest";
    private static final String RELEASES_ATOM =
            "https://github.com/dimzon/Ru-Torchik/releases.atom";
    private static final String RELEASES_LATEST =
            "https://github.com/dimzon/Ru-Torchik/releases/latest";
    private static final String ASSET_API_PREFIX =
            "https://api.github.com/repos/dimzon/Ru-Torchik/releases/assets/";
    private static final int CHECK_TIMEOUT_MS = 30_000;
    private static final int DOWNLOAD_TIMEOUT_MS = 180_000;
    private static final Pattern VERSION_PATTERN =
            Pattern.compile("v?\\d+(?:\\.\\d+)+");
    private static final Gson GSON = new Gson();

    public enum Phase { LOCATING, FETCHING, DOWNLOADING }

    public interface PhaseListener {
        void onPhase(Phase phase);
    }

    public interface ProgressListener {
        void onProgress(int percent);
    }

    public static final class UpdateInfo {
        private final String versionName;
        private final String apkUrl;
        private final String releaseUrl;
        private final long sizeBytes;
        private final String tagName;
        private final String assetName;
        private final String assetApiUrl;

        UpdateInfo(String versionName, String apkUrl, String releaseUrl, long sizeBytes,
                   String tagName, String assetName, String assetApiUrl) {
            this.versionName = versionName;
            this.apkUrl = apkUrl;
            this.releaseUrl = releaseUrl;
            this.sizeBytes = sizeBytes;
            this.tagName = tagName;
            this.assetName = assetName;
            this.assetApiUrl = assetApiUrl;
        }

        public String getVersionName() {
            return versionName;
        }

        public String getApkUrl() {
            return apkUrl;
        }

        public String getReleaseUrl() {
            return releaseUrl;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }

        public String getTagName() {
            return tagName;
        }

        public String getAssetName() {
            return assetName;
        }

        @Nullable
        public String getAssetApiUrl() {
            return assetApiUrl;
        }

        @Nullable
        public String getConstructedApkUrl() {
            if (tagName == null || tagName.trim().isEmpty()
                    || assetName == null || assetName.trim().isEmpty()) {
                return null;
            }
            return REPOSITORY_URL + "/releases/download/" + tagName.trim()
                    + "/" + assetName.trim();
        }
    }

    @Keep
    static final class GitHubRelease {
        @SerializedName("tag_name")
        String tagName;
        @SerializedName("html_url")
        String releaseUrl;
        @SerializedName("assets")
        List<GitHubAsset> assets;
    }

    @Keep
    static final class GitHubAsset {
        @SerializedName("id")
        long id;
        @SerializedName("name")
        String name;
        @SerializedName("browser_download_url")
        String downloadUrl;
        @SerializedName("size")
        long size;
    }

    private UpdateChecker() {
    }

    /** Returns the newer release or {@code null} when the installed version is up to date. */
    @Nullable
    public static UpdateInfo check(String currentVersion, UpdateAccess access,
                                   LogSink log, PhaseListener phase) throws IOException {
        if (access == null) {
            throw new IOException("no update access");
        }
        LogSink sink = log == null ? LogSink.NONE : log;
        phase(phase, Phase.LOCATING);
        IOException last = null;

        try {
            UpdateAccess.FetchResult result = access.fetch(LATEST_RELEASE_API,
                    apiHeaders(currentVersion), CHECK_TIMEOUT_MS);
            sink.line("github: api -> HTTP " + result.code);
            if (result.code == 200) {
                phase(phase, Phase.FETCHING);
                UpdateInfo info = parseRelease(result.body, currentVersion);
                if (info != null) {
                    sink.line("github: api release " + info.getVersionName());
                }
                return info;
            }
            last = new IOException("HTTP " + result.code);
        } catch (Exception exception) {
            last = asIOException(exception);
            sink.line("github: api failed: " + describe(exception));
        }

        try {
            UpdateAccess.FetchResult result = access.fetch(RELEASES_ATOM,
                    userAgent(currentVersion), CHECK_TIMEOUT_MS);
            sink.line("github: atom -> HTTP " + result.code);
            if (result.code == 200) {
                phase(phase, Phase.FETCHING);
                UpdateInfo info = parseAtom(result.body, currentVersion);
                if (info != null) {
                    sink.line("github: atom release " + info.getVersionName());
                }
                return info;
            }
            last = new IOException("HTTP " + result.code);
        } catch (Exception exception) {
            last = asIOException(exception);
            sink.line("github: atom failed: " + describe(exception));
        }

        try {
            UpdateAccess.FetchResult result = access.fetch(RELEASES_LATEST,
                    userAgent(currentVersion), CHECK_TIMEOUT_MS);
            sink.line("github: html -> HTTP " + result.code);
            if (result.code == 200) {
                phase(phase, Phase.FETCHING);
                UpdateInfo info = parseHtml(result.body, currentVersion);
                if (info != null) {
                    sink.line("github: html release " + info.getVersionName());
                }
                return info;
            }
            last = new IOException("HTTP " + result.code);
        } catch (Exception exception) {
            last = asIOException(exception);
            sink.line("github: html failed: " + describe(exception));
        }

        throw last == null ? new IOException("no GitHub access") : last;
    }

    /** Downloads the update APK into the given directory, trying every candidate URL. */
    public static File download(File directory, UpdateInfo info, UpdateAccess access,
                                LogSink log, PhaseListener phase,
                                ProgressListener listener) throws IOException {
        if (directory == null || info == null || access == null) {
            throw new IOException("invalid download");
        }
        LogSink sink = log == null ? LogSink.NONE : log;
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IOException("cannot create update directory");
        }
        String safeVersion = info.getVersionName().replaceAll("[^A-Za-z0-9._-]", "_");
        File target = new File(directory, "Ru-Torchik-" + safeVersion + ".apk");
        File temporary = new File(directory, target.getName() + ".part");
        if (temporary.exists() && !temporary.delete()) {
            throw new IOException("cannot reset update file");
        }

        List<String> candidates = new ArrayList<>();
        addCandidate(candidates, info.getApkUrl());
        addCandidate(candidates, info.getAssetApiUrl());
        addCandidate(candidates, info.getConstructedApkUrl());

        IOException last = null;
        phase(phase, Phase.LOCATING);
        for (String url : candidates) {
            sink.line("github: download candidate " + url);
            if (temporary.exists() && !temporary.delete()) {
                last = new IOException("cannot reset update file");
                continue;
            }
            try {
                access.download(url, downloadHeaders(info.getVersionName(), url),
                        DOWNLOAD_TIMEOUT_MS, temporary,
                        () -> phase(phase, Phase.DOWNLOADING), listener);
                if (temporary.length() == 0) {
                    throw new IOException("downloaded APK is empty");
                }
                if (info.getSizeBytes() > 0 && temporary.length() != info.getSizeBytes()) {
                    throw new IOException("size mismatch: " + temporary.length()
                            + " != " + info.getSizeBytes());
                }
                if (target.exists() && !target.delete()) {
                    throw new IOException("cannot replace update file");
                }
                if (!temporary.renameTo(target)) {
                    throw new IOException("cannot finalize update file");
                }
                sink.line("github: downloaded " + target.length() + " bytes");
                return target;
            } catch (IOException exception) {
                last = exception;
                if (temporary.exists()) {
                    temporary.delete();
                }
                sink.line("github: download failed: " + describe(exception));
            }
        }
        throw last == null ? new IOException("no download access") : last;
    }

    @Nullable
    private static UpdateInfo parseRelease(String json, String currentVersion)
            throws IOException {
        GitHubRelease release = GSON.fromJson(json, GitHubRelease.class);
        if (release == null || release.tagName == null || release.assets == null) {
            throw new IOException("invalid release");
        }
        String remoteVersion = normalizeVersion(release.tagName);
        if (!isNewerVersion(remoteVersion, currentVersion)) {
            return null;
        }
        GitHubAsset apk = findApk(release.assets);
        if (apk == null || apk.downloadUrl == null) {
            throw new IOException("APK asset is missing");
        }
        String releaseUrl = release.releaseUrl == null
                ? REPOSITORY_URL : release.releaseUrl;
        String assetApiUrl = apk.id > 0 ? ASSET_API_PREFIX + apk.id : null;
        return new UpdateInfo(remoteVersion, apk.downloadUrl, releaseUrl, apk.size,
                release.tagName, apk.name, assetApiUrl);
    }

    @Nullable
    private static UpdateInfo parseAtom(String xml, String currentVersion)
            throws IOException {
        Document document = Jsoup.parse(xml, "", Parser.xmlParser());
        Element entry = document.selectFirst("entry");
        if (entry == null) {
            throw new IOException("empty atom feed");
        }
        Element title = entry.selectFirst("title");
        if (title == null || title.text().trim().isEmpty()) {
            throw new IOException("atom tag is missing");
        }
        String tag = title.text().trim();
        String version = normalizeVersion(tag);
        if (!isNewerVersion(version, currentVersion)) {
            return null;
        }
        Element link = entry.selectFirst("link[rel=alternate]");
        if (link == null) {
            link = entry.selectFirst("link");
        }
        String releaseUrl = link == null ? "" : link.attr("href");
        if (releaseUrl.isEmpty()) {
            releaseUrl = REPOSITORY_URL + "/releases/tag/" + tag;
        }
        String assetName = assetName(version);
        String apkUrl = REPOSITORY_URL + "/releases/download/" + tag + "/" + assetName;
        return new UpdateInfo(version, apkUrl, releaseUrl, 0, tag, assetName, null);
    }

    @Nullable
    private static UpdateInfo parseHtml(String html, String currentVersion)
            throws IOException {
        Document document = Jsoup.parse(html);
        Matcher matcher = VERSION_PATTERN.matcher(document.title());
        if (!matcher.find()) {
            throw new IOException("release tag is missing");
        }
        String tag = matcher.group();
        String version = normalizeVersion(tag);
        if (!isNewerVersion(version, currentVersion)) {
            return null;
        }
        String assetName = assetName(version);
        String apkUrl = REPOSITORY_URL + "/releases/download/" + tag + "/" + assetName;
        String releaseUrl = REPOSITORY_URL + "/releases/tag/" + tag;
        return new UpdateInfo(version, apkUrl, releaseUrl, 0, tag, assetName, null);
    }

    private static String assetName(String version) {
        return "Ru-Torchik-" + version + ".apk";
    }

    private static Map<String, String> apiHeaders(String currentVersion) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/vnd.github+json");
        headers.put("X-GitHub-Api-Version", "2022-11-28");
        headers.put("User-Agent", "Ru-Torchik/" + currentVersion);
        return headers;
    }

    private static Map<String, String> userAgent(String currentVersion) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", "Ru-Torchik/" + currentVersion);
        return headers;
    }

    private static Map<String, String> downloadHeaders(String currentVersion, String url) {
        Map<String, String> headers = userAgent(currentVersion);
        if (url != null && url.startsWith(ASSET_API_PREFIX)) {
            headers.put("Accept", "application/octet-stream");
        }
        return headers;
    }

    private static void addCandidate(List<String> candidates, @Nullable String url) {
        if (url == null) {
            return;
        }
        String value = url.trim();
        if (!value.isEmpty() && !candidates.contains(value)) {
            candidates.add(value);
        }
    }

    @Nullable
    private static GitHubAsset findApk(List<GitHubAsset> assets) {
        for (GitHubAsset asset : assets) {
            if (asset != null && asset.name != null
                    && asset.name.toLowerCase(Locale.US).endsWith(".apk")) {
                return asset;
            }
        }
        return null;
    }

    /** Compares dotted numeric versions; pre-release suffixes are ignored. */
    static boolean isNewerVersion(@Nullable String remoteVersion,
                                  @Nullable String currentVersion) {
        String remote = normalizeVersion(remoteVersion);
        String current = normalizeVersion(currentVersion);
        if (remote.isEmpty()) {
            return false;
        }
        if (current.isEmpty()) {
            return true;
        }
        String[] remoteParts = remote.split("[.-]");
        String[] currentParts = current.split("[.-]");
        int count = Math.max(remoteParts.length, currentParts.length);
        for (int index = 0; index < count; index++) {
            long remotePart = index < remoteParts.length
                    ? numericPrefix(remoteParts[index]) : 0;
            long currentPart = index < currentParts.length
                    ? numericPrefix(currentParts[index]) : 0;
            if (remotePart != currentPart) {
                return remotePart > currentPart;
            }
        }
        return false;
    }

    private static String normalizeVersion(@Nullable String version) {
        if (version == null) {
            return "";
        }
        String normalized = version.trim();
        if (normalized.startsWith("v") || normalized.startsWith("V")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private static long numericPrefix(String value) {
        long result = 0;
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < '0' || character > '9') {
                break;
            }
            result = result * 10 + (character - '0');
        }
        return result;
    }

    private static void phase(PhaseListener listener, Phase phase) {
        if (listener != null) {
            listener.onPhase(phase);
        }
    }

    private static IOException asIOException(Exception exception) {
        return exception instanceof IOException
                ? (IOException) exception : new IOException(exception.getMessage(), exception);
    }

    private static String describe(Exception exception) {
        String message = exception.getMessage();
        return exception.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : ": " + message);
    }
}
