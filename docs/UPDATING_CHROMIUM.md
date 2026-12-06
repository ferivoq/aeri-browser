# Updating Chromium

1. Record the working Chromium and depot_tools commits, product patch revision, GN arguments, APK digest, and device test results. Retain the working APK and checkout until the update passes device testing.
2. Confirm the next general Android Stable milestone in the [Chrome Releases blog](https://chromereleases.googleblog.com/search/label/Chrome%20for%20Android) and choose its latest patch in [Chromium Dash](https://chromiumdash.appspot.com/releases?platform=Android). Verify the Git tag against the feed commit.
3. Stop active build commands. Move `.aeri/upstream` aside within `.aeri/` before editing [the lock file](../chromium.lock). Move aside the depot_tools checkout too if its pin changes. Keep previous GN outputs with the previous checkout.
4. Run `tools/chromium sync` and `tools/chromium hooks`. Check the pinned revision and build the upstream Android baseline before applying Aeri changes.
5. Reapply the product patches in order. Review changes to the Android lifecycle, tab model, browser controls, omnibox, manifest, and signing rules. Resolve patch failures against the new upstream contracts and build the Aeri APK.
6. Run affected automated tests and verify the APK on Android. Cover URL and search submission, HTTPS interstitials, tab restoration, incognito, downloads, permissions, external intents, fullscreen, edge-to-edge, and activity recreation. Check startup, tab switching, frames, and memory against the prior build.
7. Merge the pin and patch updates after validation. Archive the new APK and its build inputs. For a build rollback, restore the known-good lock and return the prior checkout to `.aeri/upstream`. Check profile compatibility with the older revision before distributing a rollback.
