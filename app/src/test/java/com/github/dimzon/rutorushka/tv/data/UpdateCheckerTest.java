package com.github.dimzon.rutorushka.tv.data;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UpdateCheckerTest {
    private static final String API =
            "https://api.github.com/repos/dimzon/Ru-Torchik/releases/latest";
    private static final String ATOM =
            "https://github.com/dimzon/Ru-Torchik/releases.atom";
    private static final String HTML =
            "https://github.com/dimzon/Ru-Torchik/releases/latest";
    private static final String RELEASE_JSON =
            "{\"tag_name\":\"v1.2.0\",\"html_url\":\"https://github.com/dimzon/Ru-Torchik/releases/tag/v1.2.0\","
                    + "\"assets\":[{\"id\":42,\"name\":\"Ru-Torchik-1.2.0.apk\","
                    + "\"browser_download_url\":\"https://github.com/dimzon/Ru-Torchik/releases/download/v1.2.0/Ru-Torchik-1.2.0.apk\","
                    + "\"size\":123}]}";
    private static final String ATOM_XML =
            "<feed><entry><title>v1.3.0</title>"
                    + "<link rel=\"alternate\" href=\"https://github.com/dimzon/Ru-Torchik/releases/tag/v1.3.0\"/>"
                    + "</entry></feed>";
    private static final String HTML_PAGE =
            "<html><head><title>Release v1.4.0 · dimzon/Ru-Torchik</title></head><body/></html>";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void apiReleaseBecomesUpdateInfo() throws Exception {
        FakeAccess access = new FakeAccess();
        access.fetches.put(API, new UpdateAccess.FetchResult(200, RELEASE_JSON));
        List<String> log = new ArrayList<>();
        List<UpdateChecker.Phase> phases = new ArrayList<>();

        UpdateChecker.UpdateInfo info = UpdateChecker.check(
                "1.0.0", access, log::add, phases::add);

        assertNotNull(info);
        assertEquals("1.2.0", info.getVersionName());
        assertEquals("v1.2.0", info.getTagName());
        assertEquals("Ru-Torchik-1.2.0.apk", info.getAssetName());
        assertEquals(123, info.getSizeBytes());
        assertEquals("https://api.github.com/repos/dimzon/Ru-Torchik/releases/assets/42",
                info.getAssetApiUrl());
        assertEquals("https://github.com/dimzon/Ru-Torchik/releases/download/v1.2.0/Ru-Torchik-1.2.0.apk",
                info.getConstructedApkUrl());
        assertEquals(Collections.singletonList(API), access.fetchOrder);
        assertTrue(phases.contains(UpdateChecker.Phase.LOCATING));
        assertTrue(phases.contains(UpdateChecker.Phase.FETCHING));
    }

    @Test
    public void apiFailureFallsBackToAtom() throws Exception {
        FakeAccess access = new FakeAccess();
        access.fetches.put(ATOM, new UpdateAccess.FetchResult(200, ATOM_XML));
        List<String> log = new ArrayList<>();

        UpdateChecker.UpdateInfo info = UpdateChecker.check(
                "1.0.0", access, log::add, null);

        assertNotNull(info);
        assertEquals("1.3.0", info.getVersionName());
        assertEquals("v1.3.0", info.getTagName());
        assertEquals("https://github.com/dimzon/Ru-Torchik/releases/tag/v1.3.0",
                info.getReleaseUrl());
        assertEquals("https://github.com/dimzon/Ru-Torchik/releases/download/v1.3.0/Ru-Torchik-1.3.0.apk",
                info.getApkUrl());
        assertEquals(Arrays.asList(API, ATOM), access.fetchOrder);
    }

    @Test
    public void upToDateApiStopsTheFallbackChain() throws Exception {
        FakeAccess access = new FakeAccess();
        access.fetches.put(API, new UpdateAccess.FetchResult(200,
                RELEASE_JSON.replace("v1.2.0", "v1.0.0")));
        access.fetches.put(ATOM, new UpdateAccess.FetchResult(200, ATOM_XML));

        assertNull(UpdateChecker.check("1.0.0", access, null, null));
        assertEquals(Collections.singletonList(API), access.fetchOrder);
    }

    @Test
    public void htmlFallbackDiscoversTheTag() throws Exception {
        FakeAccess access = new FakeAccess();
        access.fetches.put(HTML, new UpdateAccess.FetchResult(200, HTML_PAGE));

        UpdateChecker.UpdateInfo info = UpdateChecker.check(
                "1.0.0", access, null, null);

        assertNotNull(info);
        assertEquals("1.4.0", info.getVersionName());
        assertEquals("https://github.com/dimzon/Ru-Torchik/releases/download/v1.4.0/Ru-Torchik-1.4.0.apk",
                info.getApkUrl());
        assertEquals(Arrays.asList(API, ATOM, HTML), access.fetchOrder);
    }

    @Test
    public void allAccessFailuresAreReported() {
        FakeAccess access = new FakeAccess();
        try {
            UpdateChecker.check("1.0.0", access, null, null);
            fail("Expected failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("HTTP 503"));
        }
    }

    @Test
    public void downloadTriesTheNextCandidate() throws Exception {
        FakeAccess access = new FakeAccess();
        access.failures.add("https://bad.test/file.apk");
        access.downloads.put("https://api.github.com/repos/dimzon/Ru-Torchik/releases/assets/42",
                "apk".getBytes(StandardCharsets.UTF_8));
        UpdateChecker.UpdateInfo info = new UpdateChecker.UpdateInfo(
                "1.2.0", "https://bad.test/file.apk",
                "https://github.com/dimzon/Ru-Torchik/releases/tag/v1.2.0", 3,
                "v1.2.0", "Ru-Torchik-1.2.0.apk",
                "https://api.github.com/repos/dimzon/Ru-Torchik/releases/assets/42");

        File file = UpdateChecker.download(folder.getRoot(), info, access, null, null, null);

        assertTrue(file.isFile());
        assertEquals("apk", new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        assertEquals(Arrays.asList("https://bad.test/file.apk",
                        "https://api.github.com/repos/dimzon/Ru-Torchik/releases/assets/42"),
                access.downloadOrder);
        assertEquals("application/octet-stream",
                access.lastHeaders.get("Accept"));
    }

    @Test
    public void downloadTriesTheNextCandidateOnSizeMismatch() throws Exception {
        FakeAccess access = new FakeAccess();
        access.downloads.put("https://one.test/file.apk", "bad".getBytes(StandardCharsets.UTF_8));
        access.downloads.put("https://two.test/file.apk", "good!".getBytes(StandardCharsets.UTF_8));
        UpdateChecker.UpdateInfo info = new UpdateChecker.UpdateInfo(
                "1.2.0", "https://one.test/file.apk", null, 5,
                "v1.2.0", "Ru-Torchik-1.2.0.apk", "https://two.test/file.apk");

        File file = UpdateChecker.download(folder.getRoot(), info, access, null, null, null);

        assertEquals("good!", new String(Files.readAllBytes(file.toPath()),
                StandardCharsets.UTF_8));
        assertEquals(Arrays.asList("https://one.test/file.apk", "https://two.test/file.apk"),
                access.downloadOrder);
    }

    @Test
    public void downloadReportsLocatingThenDownloading() throws Exception {
        FakeAccess access = new FakeAccess();
        access.downloads.put("https://one.test/file.apk", "apk".getBytes(StandardCharsets.UTF_8));
        UpdateChecker.UpdateInfo info = new UpdateChecker.UpdateInfo(
                "1.2.0", "https://one.test/file.apk", null, 3,
                "v1.2.0", "Ru-Torchik-1.2.0.apk", null);
        List<UpdateChecker.Phase> phases = new ArrayList<>();
        List<Integer> progress = new ArrayList<>();

        UpdateChecker.download(folder.getRoot(), info, access, null, phases::add,
                progress::add);

        assertTrue(phases.contains(UpdateChecker.Phase.LOCATING));
        assertTrue(phases.contains(UpdateChecker.Phase.DOWNLOADING));
        assertEquals(Arrays.asList(50, 100), progress);
    }

    @Test
    public void emptyDownloadFails() {
        FakeAccess access = new FakeAccess();
        access.downloads.put("https://one.test/file.apk", new byte[0]);
        UpdateChecker.UpdateInfo info = new UpdateChecker.UpdateInfo(
                "1.2.0", "https://one.test/file.apk", null, 0,
                null, null, null);
        try {
            UpdateChecker.download(folder.getRoot(), info, access, null, null, null);
            fail("Expected empty download failure");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("empty"));
        }
    }

    @Test
    public void missingApkAssetFailsParsing() throws Exception {
        FakeAccess access = new FakeAccess();
        access.fetches.put(API, new UpdateAccess.FetchResult(200,
                "{\"tag_name\":\"v1.2.0\",\"assets\":[]}"));
        try {
            UpdateChecker.check("1.0.0", access, null, null);
            fail("Expected missing asset failure");
        } catch (IOException expected) {
            // The invalid API payload falls back to Atom/HTML; both are unavailable here.
            assertNotNull(expected.getMessage());
        }
    }

    private static final class FakeAccess implements UpdateAccess {
        final Map<String, FetchResult> fetches = new HashMap<>();
        final Map<String, byte[]> downloads = new HashMap<>();
        final Set<String> failures = new HashSet<>();
        final List<String> fetchOrder = new ArrayList<>();
        final List<String> downloadOrder = new ArrayList<>();
        Map<String, String> lastHeaders = Collections.emptyMap();

        @Override
        public FetchResult fetch(String url, Map<String, String> headers, int timeoutMs)
                throws IOException {
            fetchOrder.add(url);
            FetchResult result = fetches.get(url);
            if (result == null) {
                throw new IOException("HTTP 503");
            }
            return result;
        }

        @Override
        public void download(String url, Map<String, String> headers, int timeoutMs,
                             File target, Runnable onDownloading,
                             UpdateChecker.ProgressListener listener) throws IOException {
            downloadOrder.add(url);
            lastHeaders = headers;
            if (failures.contains(url)) {
                throw new IOException("blocked");
            }
            byte[] data = downloads.get(url);
            if (data == null) {
                throw new IOException("missing data");
            }
            if (onDownloading != null) {
                onDownloading.run();
            }
            try (FileOutputStream output = new FileOutputStream(target)) {
                output.write(data);
            }
            if (listener != null) {
                listener.onProgress(50);
                listener.onProgress(100);
            }
        }
    }

    @Test
    public void detectsNewerVersions() {
        assertTrue(UpdateChecker.isNewerVersion("0.2.0", "0.1.9"));
        assertTrue(UpdateChecker.isNewerVersion("v1.0.0", "0.9.9"));
        assertTrue(UpdateChecker.isNewerVersion("0.1.10", "0.1.9"));
        assertTrue(UpdateChecker.isNewerVersion("2", "1.9.9"));
    }

    @Test
    public void treatsEqualAndOlderVersionsAsCurrent() {
        assertFalse(UpdateChecker.isNewerVersion("0.1.0", "0.1.0"));
        assertFalse(UpdateChecker.isNewerVersion("v0.1.0", "0.1.0"));
        assertFalse(UpdateChecker.isNewerVersion("0.1.0", "0.2.0"));
        assertFalse(UpdateChecker.isNewerVersion("", "0.1.0"));
        assertFalse(UpdateChecker.isNewerVersion(null, "0.1.0"));
    }

    @Test
    public void ignoresPreReleaseSuffixForComparison() {
        assertFalse(UpdateChecker.isNewerVersion("0.1.0-beta", "0.1.0"));
        assertTrue(UpdateChecker.isNewerVersion("0.2.0-rc1", "0.1.9"));
    }
}
