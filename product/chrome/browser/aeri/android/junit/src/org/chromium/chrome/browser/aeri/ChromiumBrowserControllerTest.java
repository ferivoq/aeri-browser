// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;

import org.chromium.base.supplier.ObservableSuppliers;
import org.chromium.base.supplier.SettableMonotonicObservableSupplier;
import org.chromium.base.supplier.SettableNullableObservableSupplier;
import org.chromium.base.test.BaseRobolectricTestRunner;
import org.chromium.chrome.browser.aeri.BrowserController.ActivePage;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserCommandResult;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserMode;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserState;
import org.chromium.chrome.browser.aeri.BrowserController.BrowserTabId;
import org.chromium.chrome.browser.tab.Tab;
import org.chromium.chrome.browser.tab.TabLaunchType;
import org.chromium.chrome.browser.tab.TabObserver;
import org.chromium.chrome.browser.tab.TabSelectionType;
import org.chromium.chrome.browser.tabmodel.TabClosureParams;
import org.chromium.chrome.browser.tabmodel.TabCreator;
import org.chromium.chrome.browser.tabmodel.TabCreatorManager;
import org.chromium.chrome.browser.tabmodel.TabModel;
import org.chromium.chrome.browser.tabmodel.TabModelObserver;
import org.chromium.chrome.browser.tabmodel.TabModelSelector;
import org.chromium.chrome.browser.tabmodel.TabModelSelectorObserver;
import org.chromium.chrome.browser.tabmodel.TabRemover;
import org.chromium.url.GURL;

import java.util.List;

@RunWith(BaseRobolectricTestRunner.class)
public class ChromiumBrowserControllerTest {
    private static final int REGULAR_ID = 11;
    private static final int PRIVATE_ID = 21;

    private final TabModelSelector mSelector = mock(TabModelSelector.class);
    private final TabCreatorManager mTabCreators = mock(TabCreatorManager.class);
    private final TabModel mRegularModel = mock(TabModel.class);
    private final TabModel mPrivateModel = mock(TabModel.class);
    private final Tab mRegularTab = mock(Tab.class);
    private final Tab mPrivateTab = mock(Tab.class);
    private final SettableMonotonicObservableSupplier<TabModel> mCurrentModel =
            ObservableSuppliers.createMonotonic();
    private final SettableNullableObservableSupplier<Tab> mCurrentTab =
            ObservableSuppliers.createNullable();

    private ChromiumBrowserController mController;

    @Before
    public void setUp() {
        when(mSelector.getModels()).thenReturn(List.of(mRegularModel, mPrivateModel));
        when(mSelector.getModel(false)).thenReturn(mRegularModel);
        when(mSelector.getModel(true)).thenReturn(mPrivateModel);
        when(mSelector.getCurrentTabModelSupplier()).thenReturn(mCurrentModel);
        when(mSelector.getCurrentTabSupplier()).thenReturn(mCurrentTab);
        when(mSelector.getModelForTabId(REGULAR_ID)).thenReturn(mRegularModel);
        when(mSelector.getModelForTabId(PRIVATE_ID)).thenReturn(mPrivateModel);
        setUpModel(mRegularModel, mRegularTab, REGULAR_ID, false);
        setUpModel(mPrivateModel, mPrivateTab, PRIVATE_ID, true);
        mCurrentModel.set(mRegularModel);
        mCurrentTab.set(mRegularTab);
        mController = new ChromiumBrowserController(mSelector, mTabCreators);
    }

    @After
    public void tearDown() {
        mController.destroy();
        mCurrentModel.destroy();
        mCurrentTab.destroy();
    }

    @Test
    public void waitsForRestoreAndPublishesPageChanges() {
        assertSame(BrowserState.Starting.INSTANCE, mController.getState().getValue());
        assertEquals(BrowserCommandResult.STARTING, mController.goBack());
        completeRestore();
        assertEquals(new BrowserTabId(REGULAR_ID), ready().getActivePage().getTabId());

        var observer = registeredTabObserver(mRegularTab);
        GURL loadedUrl =
                new GURL("") {
                    @Override
                    public String getValidSpecOrEmpty() {
                        return "https://example.test/";
                    }
                };
        when(mRegularTab.getUrl()).thenReturn(loadedUrl);
        when(mRegularTab.getTitle()).thenReturn("Loaded page");
        when(mRegularTab.isLoading()).thenReturn(true);
        observer.onUrlUpdated(mRegularTab);
        observer.onTitleUpdated(mRegularTab);
        observer.onLoadStarted(mRegularTab, true);
        drainMainThread();

        assertEquals(
                new ActivePage(
                        new BrowserTabId(REGULAR_ID), "https://example.test/",
                        "Loaded page", true, false, false),
                ready().getActivePage());
    }

    @Test
    public void switchesModelsAndReleasesOldTabObserver() {
        completeRestore();
        TabObserver observer = registeredTabObserver(mRegularTab);
        mCurrentModel.set(mPrivateModel);
        mCurrentTab.set(mPrivateTab);
        drainMainThread();

        assertEquals(BrowserMode.INCOGNITO, ready().getMode());
        assertEquals(List.of(new BrowserTabId(PRIVATE_ID)), ready().getTabs());
        assertEquals(List.of(new BrowserTabId(PRIVATE_ID)), ready().getOverviewTabs());
        assertEquals(new BrowserTabId(PRIVATE_ID), ready().getActivePage().getTabId());
        assertEquals(
                BrowserCommandResult.SUBMITTED,
                mController.selectTab(new BrowserTabId(REGULAR_ID)));
        verify(mSelector).selectModel(false);
        verify(mRegularModel).setIndex(0, TabSelectionType.FROM_USER);
        verify(mRegularTab).removeObserver(observer);
    }

    @Test
    public void closesPrivateOverviewTabInItsOwnModelWithoutUndo() {
        completeRestore();
        var remover = mock(TabRemover.class);
        when(mPrivateModel.getTabRemover()).thenReturn(remover);
        assertEquals(BrowserCommandResult.SUBMITTED, mController.closeTab(new BrowserTabId(PRIVATE_ID)));
        verify(remover).closeTabs(TabClosureParams.closeTab(mPrivateTab).allowUndo(false).build(), true);
        assertEquals(BrowserMode.REGULAR, ready().getMode());
    }

    @Test
    public void dispatchesTabAndNavigationCommandsThroughChromium() {
        completeRestore();
        var creator = mock(TabCreator.class);
        var remover = mock(TabRemover.class);
        when(mTabCreators.getTabCreator(true)).thenReturn(creator);
        when(mRegularModel.getTabRemover()).thenReturn(remover);
        when(mRegularTab.canGoBack()).thenReturn(true);
        var id = new BrowserTabId(REGULAR_ID);

        assertEquals(BrowserCommandResult.SUBMITTED, mController.createTab(BrowserMode.INCOGNITO));
        assertEquals(BrowserCommandResult.SUBMITTED, mController.selectTab(id));
        assertEquals(BrowserCommandResult.SUBMITTED, mController.closeTab(id));
        assertEquals(BrowserCommandResult.SUBMITTED, mController.goBack());
        assertEquals(BrowserCommandResult.NAVIGATION_UNAVAILABLE, mController.goForward());
        assertEquals(BrowserCommandResult.NAVIGATION_UNAVAILABLE, mController.reload());
        verify(creator).launchNtp(TabLaunchType.FROM_CHROME_UI);
        verify(mRegularModel).setIndex(0, TabSelectionType.FROM_USER);
        verify(remover).closeTabs(TabClosureParams.closeTab(mRegularTab).build(), true);
        verify(mRegularTab).goBack();
    }

    @Test
    public void closingLastTabCommitsWithoutUndo() {
        completeRestore();
        var remover = mock(TabRemover.class);
        when(mRegularModel.getTabRemover()).thenReturn(remover);
        when(mSelector.getTotalTabCount()).thenReturn(1);

        assertEquals(
                BrowserCommandResult.SUBMITTED,
                mController.closeTab(new BrowserTabId(REGULAR_ID)));
        verify(remover).closeTabs(
                TabClosureParams.closeTab(mRegularTab).allowUndo(false).build(), true);
    }

    @Test
    public void closeAllTabsOnlyClosesTheSelectedModel() {
        completeRestore();
        var regularRemover = mock(TabRemover.class);
        var privateRemover = mock(TabRemover.class);
        when(mRegularModel.getTabRemover()).thenReturn(regularRemover);
        when(mPrivateModel.getTabRemover()).thenReturn(privateRemover);
        assertEquals(BrowserCommandResult.SUBMITTED, mController.closeAllTabs());
        verify(regularRemover).closeTabs(TabClosureParams.closeAllTabs().build(), true);
        verifyNoInteractions(privateRemover);
        mCurrentModel.set(mPrivateModel);
        mCurrentTab.set(mPrivateTab);
        drainMainThread();
        assertEquals(BrowserCommandResult.SUBMITTED, mController.closeAllTabs());
        verify(privateRemover).closeTabs(
                TabClosureParams.closeAllTabs().allowUndo(false).saveToTabRestoreService(false)
                        .build(), true);
    }

    @Test
    public void leavingPrivateModeDiscardsTheSessionWithoutUndo() {
        completeRestore();
        var privateRemover = mock(TabRemover.class);
        when(mPrivateModel.getTabRemover()).thenReturn(privateRemover);
        mCurrentModel.set(mPrivateModel);
        mCurrentTab.set(mPrivateTab);
        drainMainThread();
        mCurrentModel.set(mRegularModel);
        mCurrentTab.set(mRegularTab);
        drainMainThread();

        assertEquals(List.of(new BrowserTabId(REGULAR_ID)), ready().getOverviewTabs());
        verify(privateRemover).closeTabs(
                TabClosureParams.closeAllTabs().allowUndo(false).saveToTabRestoreService(false)
                        .build(), false);
    }

    @Test
    public void detachesObserversAndCancelsPendingStateOnDestroy() {
        completeRestore();
        TabObserver tabObserver = registeredTabObserver(mRegularTab);
        var modelObserver = ArgumentCaptor.forClass(TabModelObserver.class);
        verify(mRegularModel).addObserver(modelObserver.capture());
        tabObserver.onTitleUpdated(mRegularTab);
        mController.destroy();
        drainMainThread();

        verify(mRegularTab).removeObserver(tabObserver);
        verify(mRegularModel).removeObserver(modelObserver.getValue());
        verify(mPrivateModel).removeObserver(modelObserver.getValue());
        assertSame(BrowserState.Closed.INSTANCE, mController.getState().getValue());
        assertEquals(BrowserCommandResult.CLOSED, mController.stopLoading());
    }

    @Test
    public void clearsPageWhenActiveTabIsClosing() {
        completeRestore();
        when(mRegularTab.isClosing()).thenReturn(true);
        registeredTabObserver(mRegularTab).onClosingStateChanged(mRegularTab, true);
        drainMainThread();

        assertNull(ready().getActivePage());
        assertEquals(List.of(), ready().getTabs());
        assertEquals(BrowserCommandResult.TAB_UNAVAILABLE, mController.goBack());
    }

    private void completeRestore() {
        when(mSelector.isTabStateInitialized()).thenReturn(true);
        var observer = ArgumentCaptor.forClass(TabModelSelectorObserver.class);
        verify(mSelector).addObserver(observer.capture());
        observer.getValue().onTabStateInitialized();
        drainMainThread();
    }

    private static void setUpModel(TabModel model, Tab tab, int id, boolean offTheRecord) {
        when(tab.getId()).thenReturn(id);
        when(tab.getUrl()).thenReturn(GURL.emptyGURL());
        when(tab.getTitle()).thenReturn("Page");
        when(model.getCount()).thenReturn(1);
        when(model.getTabAt(0)).thenReturn(tab);
        when(model.getTabById(id)).thenReturn(tab);
        when(model.isOffTheRecord()).thenReturn(offTheRecord);
        when(model.getCurrentTabSupplier()).thenReturn(ObservableSuppliers.createNullable(tab));
    }

    private static TabObserver registeredTabObserver(Tab tab) {
        var observer = ArgumentCaptor.forClass(TabObserver.class);
        verify(tab).addObserver(observer.capture());
        return observer.getValue();
    }

    private BrowserState.Ready ready() {
        return (BrowserState.Ready) mController.getState().getValue();
    }

    private static void drainMainThread() {
        shadowOf(Looper.getMainLooper()).idle();
    }
}
