// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import android.content.pm.PackageInfo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class AeriUpdatesTest {
    private static final AeriUpdates UPDATES = AeriUpdates.INSTANCE;
    private static final String APK = "Aeri-0.10.0-arm64.apk";
    private static final String URL = "https://github.com/ferivoq/aeri-browser/releases/download/v0.10.0/" + APK;

    private JSONObject release() throws JSONException {
        JSONObject asset = new JSONObject().put("name", APK).put("state", "uploaded")
                .put("size", 321000123).put("digest", "sha256:" + "ab".repeat(32))
                .put("browser_download_url", URL);
        return new JSONObject().put("tag_name", "v0.10.0").put("draft", false)
                .put("prerelease", false).put("published_at", "2026-12-06T09:00:00Z")
                .put("assets", new JSONArray().put(asset));
    }

    @Test
    public void updatesOnlyFromOlderProductVersions() {
        assertTrue(UPDATES.isNewer("0.10.0", "0.9.9"));
        assertTrue(UPDATES.isNewer("1.0.0", "0.12.31"));
        assertFalse(UPDATES.isNewer("0.10.0", "0.10.0"));
        assertFalse(UPDATES.isNewer("0.10.0", "1.0.0"));
        assertFalse(UPDATES.isStableVersion("159.0.8154.58"));
        assertFalse(UPDATES.isStableVersion("1.0.0-beta.1"));
    }

    @Test
    public void readsOfficialVersionedArm64AssetAndIgnoresLinksInReleaseNotes() throws Exception {
        var release = UPDATES.parseRelease(release().put("body", "https://unrelated.example/download.apk"));
        assertEquals("0.10.0", release.getVersion());
        assertEquals(APK, release.getFilename());
        assertEquals(URL, release.getUrl());
        assertEquals(321000123L, release.getSize());
        assertEquals("ab".repeat(32), release.getSha256());
    }

    @Test
    public void onlyInstallsNewerVersionOfTheSamePackageAsAdvertised() {
        var installed = new PackageInfo();
        installed.packageName = "org.aeribrowser";
        installed.versionName = "0.9.9";
        installed.setLongVersionCode(7);

        var candidate = new PackageInfo();
        candidate.packageName = installed.packageName;
        candidate.versionName = "0.10.0";
        candidate.setLongVersionCode(8);
        var download = AeriUpdateDownload.Companion;
        assertTrue(download.isUpgrade(installed, candidate, "0.10.0"));
        assertFalse(download.isUpgrade(installed, candidate, "0.10.1"));
        candidate.packageName = "org.aeribrowser.dev";
        assertFalse(download.isUpgrade(installed, candidate, "0.10.0"));
        candidate.packageName = installed.packageName;
        candidate.setLongVersionCode(7);
        assertFalse(download.isUpgrade(installed, candidate, "0.10.0"));
        candidate.setLongVersionCode(6);
        assertFalse(download.isUpgrade(installed, candidate, "0.10.0"));
    }

    @Test
    public void selectsNativeX86AssetWithoutAcceptingArm64AsAReplacement() throws Exception {
        JSONObject data = release();
        var files = data.getJSONArray("assets");
        var architecture = AeriUpdates.Architecture.X86_64;
        assertThrows(JSONException.class, () -> UPDATES.parseRelease(data, architecture));

        String x86Apk = APK.replace("arm64", "x86_64");
        String x86Url = URL.replace(APK, x86Apk);
        files.put(new JSONObject(files.getJSONObject(0).toString())
                .put("name", x86Apk).put("browser_download_url", x86Url));
        assertEquals(x86Url, UPDATES.parseRelease(data, architecture).getUrl());
        assertEquals(URL, UPDATES.parseRelease(data).getUrl());
    }

    @Test
    public void foregroundPromptRequiresNewReleaseAndAnEngineUpdateOrImportantFix() throws Exception {
        var engine = UPDATES.parseRelease(release().put("body", "Notes\n\nChromium engine: 159.0.8154.100"));
        assertTrue(UPDATES.shouldPrompt(engine, "0.9.9", "159.0.8154.99"));
        assertFalse(UPDATES.shouldPrompt(engine, "0.9.9", "159.0.8154.100"));
        assertFalse(UPDATES.shouldPrompt(engine, "0.10.0", "159.0.8154.99"));
        assertFalse(UPDATES.shouldPrompt(engine, "0.11.0", "159.0.8154.99"));
        assertFalse(UPDATES.shouldPrompt(UPDATES.parseRelease(release()), "0.9.9", "159.0.8154.99"));

        var important = UPDATES.parseRelease(release().put("body", "<!-- aeri:update-important -->"));
        assertTrue(UPDATES.shouldPrompt(important, "0.9.9", "159.0.8154.100"));
        assertFalse(UPDATES.shouldPrompt(important, "0.10.0", "159.0.8154.100"));
    }

    @Test
    public void incidentalTextAndAmbiguousEngineNotesDoNotTriggerPrompts() throws Exception {
        for (String notes : new String[] {
                "See Chromium engine: 159.0.8154.100",
                "Chromium engine: 159.0.8154.100-beta",
                "Chromium engine: 159.0.8154.100\nChromium engine: 159.0.8154.101",
                "Mentioned <!-- aeri:update-important --> in this paragraph."
        }) {
            var parsed = UPDATES.parseRelease(release().put("body", notes));
            assertFalse(UPDATES.shouldPrompt(parsed, "0.9.9", "159.0.8154.99"));
        }
    }

    @Test
    public void updateCheckCooldownHandlesClockChangesAndExpiry() {
        var prompt = AeriUpdatePrompt.Companion;
        assertTrue(prompt.recentlyChecked(1000, 1999, 1000));
        assertFalse(prompt.recentlyChecked(1000, 2000, 1000));
        assertFalse(prompt.recentlyChecked(1000, 999, 1000));
        assertFalse(prompt.recentlyChecked(0, 999, 1000));
    }

    @Test
    public void rejectsDraftsPrereleasesAndInvalidTags() throws Exception {
        JSONObject draft = release().put("draft", true);
        JSONObject prerelease = release().put("prerelease", true);
        assertThrows(JSONException.class, () -> UPDATES.parseRelease(draft));
        assertThrows(JSONException.class, () -> UPDATES.parseRelease(prerelease));
        for (String tag : new String[] {"v0.10.0-beta", "0.10.0", "v00.10.0", "v159.0.8154.58"}) {
            JSONObject data = release().put("tag_name", tag);
            assertThrows(JSONException.class, () -> UPDATES.parseRelease(data));
        }
    }

    @Test
    public void rejectsWrongIncompleteOrAmbiguousDownloads() throws Exception {
        for (String[] change : new String[][] {
            {"browser_download_url", URL + "?other=1"},
            {"browser_download_url", URL.replace("github.com", "github.com.example.org")},
            {"browser_download_url", URL.replace("/ferivoq/", "/unrelated/")},
            {"name", APK.replace("arm64", "x86_64")}, {"state", "new"}, {"digest", ""}, {"size", "-1"}
        }) {
            JSONObject data = release();
            data.getJSONArray("assets").getJSONObject(0).put(change[0], change[1]);
            assertThrows(JSONException.class, () -> UPDATES.parseRelease(data));
        }
        JSONObject data = release();
        JSONArray files = data.getJSONArray("assets");
        files.put(files.getJSONObject(0));
        assertThrows(JSONException.class, () -> UPDATES.parseRelease(data));
    }
}
