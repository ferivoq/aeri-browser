// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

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
    }

    @Test
    public void rejectsDraftsPrereleasesAndInvalidTags() throws Exception {
        assertThrows(JSONException.class, () -> UPDATES.parseRelease(release().put("draft", true)));
        assertThrows(JSONException.class, () -> UPDATES.parseRelease(release().put("prerelease", true)));
        for (String tag : new String[] {"v0.10.0-beta", "0.10.0", "v00.10.0", "v159.0.8154.58"}) {
            assertThrows(JSONException.class, () -> UPDATES.parseRelease(release().put("tag_name", tag)));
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
