# Aeri Browser architecture

Aeri is an independently branded browser built inside Chromium's Android application. The [Android shell](design/SHELL.md) supports one-handed navigation between browsing, tab cards, page actions, and search.

```mermaid
flowchart TD
    UI[Aeri Android controls] --> Presenter[Per-window presenter]
    Presenter --> Controller[Browser state and commands]
    Controller --> Adapter[Chromium adapter]
    Adapter --> Chromium[Chromium tabs, profiles and navigation]
    Chromium -->|Observers| Adapter
    Chromium --> Compositor[Chromium content view and compositor]
```

Chromium owns tab IDs, session restoration, profiles, rendering, permissions, history, bookmarks, and downloads. Aeri's per-window controller observes Chromium on the UI thread and publishes immutable snapshots to the presenter. Commands resolve against the live model. The controller can report that Chromium is still starting, a tab disappeared, navigation is unavailable, or a request was submitted. Observer events supply the eventual state.

## M158 integration

| Concern | Verified upstream entry point | Aeri integration |
| --- | --- | --- |
| Window lifecycle | `ChromeTabbedActivity.initializeCompositor()` connects the tab orchestrator to native startup. `ChromeActivity.onDestroy()` calls `onDestroyInternal()` before destroying the tab models. | Create a controller per tabbed window after native initialization and dispose it in `onDestroyInternal()`. |
| Restoration | `ChromeActivity.getTabModelSelectorSupplier()` supplies the selector. `TabModelSelector.isTabStateInitialized()` reports Chromium's separate restore milestone. | Render a starting state until the models are ready. Allow Chromium to restore the regular session. |
| Selection | `TabModelSelector.getCurrentTabSupplier()` observes the selected model's tab. `ActivityTabProvider` also tracks when the browsing layout is visible. | Use the selected model for browser state and the visible activity tab for showing browsing controls. |
| Tab commands | `TabCreator`, `TabModel.getTabById()`, `TabModel.setIndex()`, and `TabRemover.closeTabs()`. | Use Chromium's foreground launch and user-selection types. Let Chromium handle close dialogs, groups, and undo. |
| Page state | `TabObserver` exposes navigation, title, URL, loading, and content changes. `Tab` exposes back, forward, reload, and stop loading. `WebContents` exposes `NavigationController`. | Swap the active-tab observer on selection and detach on destroy. Handle missing live content when an operation requires it. |
| Address entry | `AutocompleteCoordinator.classify()` classifies submitted text for the active profile. `LocationBarCoordinator.loadUrl()` routes the result through Chromium's omnibox navigator. | Create the first tab on submission from Empty. Replace a restored New Tab Page's initial entry when it has no history. |
| Incognito | `TabModelSelector.getModel(true)` supplies the incognito model. Chromium maintains its off-the-record profile. | Search and the carousel switch between the two models. The carousel displays the active model, and leaving Incognito closes its tabs without Undo or session restore. Private cards omit page images. Incognito Search omits history, pins, and remote autocomplete. Android hides the private view in Recents and blocks screenshots during the session. |

The entry points were read against the pinned release. [ChromeTabbedActivity](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/android/java/src/org/chromium/chrome/browser/ChromeTabbedActivity.java) · [TabbedRootUiCoordinator](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/android/java/src/org/chromium/chrome/browser/tabbed_mode/TabbedRootUiCoordinator.java) · [TabModelSelector](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/browser/tabmodel/android/java/src/org/chromium/chrome/browser/tabmodel/TabModelSelector.java) · [AutocompleteCoordinator](https://chromium.googlesource.com/chromium/src/+/bc66a537281f6ac92d4e5c46fb087b6179f7ccba/chrome/browser/ui/android/omnibox/java/src/org/chromium/chrome/browser/omnibox/suggestions/AutocompleteCoordinator.java)

## Browser controls and shell

Aeri registers its compact strip with `BottomControlsCoordinator`, so Chromium sizes the viewport and manages the strip through fullscreen, visibility, and system insets. Aeri hides the legacy top toolbar's Android view, compositor overlay, and `TopControlsStacker` layer together before Chromium’s first frame. The Aeri startup surface covers native restoration until the shell is ready. Find in page uses Chromium’s find controller in a floating bar above the browsing controls or keyboard. The development fallback is `--disable-aeri-toolbar`. [Toolbar integration patch](../patches/0004-integrate-aeri-toolbar.patch)

The shell's primary state resolves to Empty, Tabs, or Page. Empty keeps the window open with zero tabs and also covers restored Chromium New Tab Pages with no history. The carousel displays a window's current tab model. Chromium's `TabContentManager` supplies bounded disk previews and captures live compositor frames in memory for current pages. The carousel transition uses a live frame when available. A bottom-bar drag advances the neighboring tab's preview while the activity keeps its current tab selected until the gesture commits. The activity saves whether Tabs was open and the centered tab ID in its instance-state bundle. Aeri reads the bundle during tab initialization because Chromium can release it before the shell attaches. [Activity wiring patch](../patches/0002-wire-aeri-controller.patch)

Page info and Search are transient surfaces over the same Chromium tab. Page info uses Chromium's modal `BottomSheetController` and delegates to the existing page actions for Find, Share, Translate, zoom, desktop site mode, and site permissions. Pin uses Chromium’s bookmark model and Search reads saved pages into its Pinned section. Search focuses a native text field above the Android keyboard. Canceling Search leaves the current tab and history as they were.

## Product files

The ignored Chromium checkout lives at `.aeri/upstream/src`. The build wrapper links the [product library](../product/chrome/browser/aeri/android/BUILD.gn) into the checkout and applies the small patch series. Aeri owns the Kotlin shell, its shared design tokens, resources, and UI tests. [Kotlin allowlist patch](../patches/0001-allow-aeri-kotlin.patch) · [Design decisions](design/SHELL.md)
