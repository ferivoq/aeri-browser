// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import kotlin.Unit;
import kotlin.Pair;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlinx.coroutines.CoroutineScopeKt;
import kotlinx.coroutines.Dispatchers;
import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.coroutines.flow.FlowKt;
import kotlinx.coroutines.flow.StateFlowKt;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35)
public class AeriChatConversationTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private static final String PAGE = "{\"task\":\"summary\",\"sources\":[{\"id\":1,\"site\":\"example.org\",\"excerpt\":\"Test article\"}]}";
    private final MutableStateFlow<AeriAiTabs.Result> result = StateFlowKt.MutableStateFlow(
            new AeriAiTabs.Result(0, "", List.of(), false, false, true, null, false, List.of(), null, "", null));
    private String account = "first-session";
    private final List<String> sent = new ArrayList<>();
    private boolean fail;
    private boolean hold;
    private boolean enabled = true;
    private boolean review = true;
    private String reply = "Answer";
    private Continuation<? super Unit> paused;
    private List<AeriResearch.Source> found = List.of();
    private List<AeriResearch.Source> previousSources = List.of();
    private int searches;
    private boolean holdSources;
    private Continuation<? super List<AeriResearch.Source>> pausedSources;

    private AeriChatConversation chat(boolean summary) {
        return new AeriChatConversation(summary, CoroutineScopeKt.CoroutineScope(Dispatchers.getUnconfined()), result,
                () -> enabled, () -> account, (session, evidence, history, question, onText, continuation) -> {
                    sent.add(AeriChatClient.INSTANCE.messages(evidence, history, question).toString());
                    if (fail) throw new IllegalStateException("Interrupted test transport");
                    onText.invoke(reply);
                    if (hold) {
                        paused = continuation;
                        return IntrinsicsKt.getCOROUTINE_SUSPENDED();
                    }
                    return Unit.INSTANCE;
                }, (question, previous, continuation) -> {
                    searches++;
                    previousSources = List.copyOf(previous);
                    if (holdSources) {
                        pausedSources = continuation;
                        return IntrinsicsKt.getCOROUTINE_SUSPENDED();
                    }
                    return found;
                }, () -> review);
    }

    @Test
    public void searchMorePublishesTheQuestionWhileSourcesAreStillLoading() {
        review = false;
        var first = new AeriResearch.Source("One", "https://example.org/a", "First excerpt", null);
        var second = new AeriResearch.Source("Two", "https://example.net/b", "Additional excerpt", null);
        result.setValue(new AeriAiTabs.Result(0, "", List.of(first), false, false, true, null, false, List.of(), null, "", null));
        var chat = chat(false);
        chat.prepare(AeriChatContext.INSTANCE.research("Original question", List.of(first)));
        holdSources = true;
        chat.searchMore("Find a second source");
        assertEquals("Find a second source", result.getValue().getPendingQuestion());
        assertEquals(R.string.aeri_ai_researching, result.getValue().getStatus());
        assertFalse(result.getValue().getFinished());
        assertFalse(result.getValue().getCanAsk());
        assertNull(result.getValue().getReview());
        assertEquals(1, sent.size());
        chat.ask("Repeated tap");
        assertEquals(1, sent.size());
        pausedSources.resumeWith(List.of(second));
        assertEquals(2, sent.size());
        assertTrue(result.getValue().getFinished());
        assertEquals("Find a second source", result.getValue().getHistory().get(0).getFirst());
    }

    @Test
    public void reviewCanBeSkippedForSummariesAndFollowUpsWithoutRetryingFailures() {
        review = false;
        var reviews = new ArrayList<String>();
        var observer = FlowKt.launchIn(FlowKt.onEach(result, (state, continuation) -> {
            if (state.getReview() != null) reviews.add(state.getReview());
            return Unit.INSTANCE;
        }), CoroutineScopeKt.CoroutineScope(Dispatchers.getUnconfined()));
        var chat = chat(true);
        chat.prepare(PAGE);
        assertEquals(1, sent.size());
        assertTrue(result.getValue().getCanAsk());
        assertNull(result.getValue().getReview());
        chat.ask("Explain the article");
        assertEquals(2, sent.size());
        assertEquals("Explain the article", result.getValue().getHistory().get(0).getFirst());
        assertTrue(reviews.isEmpty());
        fail = true;
        chat.ask("Which source?");
        assertEquals(3, sent.size());
        assertTrue(result.getValue().getFailed());
        assertNotNull(result.getValue().getReview());
        assertEquals(1, reviews.size());
        assertEquals(1, result.getValue().getHistory().size());
        fail = false;
        chat.send();
        assertEquals(4, sent.size());
        assertEquals(2, result.getValue().getHistory().size());
        observer.cancel(null);
    }

    @Test
    public void searchMoreWithoutReviewSendsFreshSourcesAfterTheLookupFinishes() throws Exception {
        review = false;
        var first = new AeriResearch.Source("One", "https://example.org/a", "First excerpt", null);
        var second = new AeriResearch.Source("Two", "https://example.org/b", "Additional excerpt", null);
        result.setValue(new AeriAiTabs.Result(0, "", List.of(first), false, false, true, null, false, List.of(), null, "", null));
        var chat = chat(false);
        chat.prepare(AeriChatContext.INSTANCE.research("Question", List.of(first)));
        assertEquals(1, sent.size());
        found = List.of(second);
        hold = true;
        chat.searchMore("Find another source");
        assertEquals(1, searches);
        assertEquals(2, sent.size());
        assertTrue(sent.get(1).contains("Additional excerpt"));
        assertEquals(List.of(first, second), result.getValue().getSources());
        chat.send();
        chat.ask("Double tap");
        assertEquals(2, sent.size());
        paused.resumeWith(Unit.INSTANCE);
        assertEquals("Find another source", result.getValue().getHistory().get(0).getFirst());
        assertTrue(result.getValue().getCanAsk());
        assertNull(result.getValue().getReview());
    }

    @Test
    public void savedChatUsesTheCurrentReviewSettingAndDoesNotSendOnOpen() {
        review = false;
        var chat = chat(false);
        assertTrue(chat.resume(saved(true)));
        assertTrue(sent.isEmpty());
        chat.ask("Explain the saved answer");
        assertEquals(1, sent.size());
        review = true;
        chat.ask("Show your sources");
        assertEquals(1, sent.size());
        assertNotNull(result.getValue().getReview());
        chat.send();
        assertEquals(2, sent.size());
        review = false;
        account = "another-account";
        chat.ask("Should not send");
        assertEquals(2, sent.size());
        assertTrue(result.getValue().getFailed());
    }

    @Test
    public void everyTurnRequiresApprovalOfTheSameTextThatIsSent() throws Exception {
        var chat = chat(true);
        chat.prepare(PAGE);
        assertTrue(sent.isEmpty());
        chat.send();
        chat.ask("What happened next?");
        String preview = result.getValue().getReview();
        assertEquals(1, sent.size());
        chat.cancelReview();
        chat.send();
        assertEquals(1, sent.size());
        chat.ask("What happened next?");
        chat.send();
        assertEquals(preview, sent.get(1));
        chat.ask("Which source?");
        preview = result.getValue().getReview();
        assertEquals("What happened next?", new JSONArray(preview).getJSONObject(2).getString("content"));
        chat.send();
        assertEquals(preview, sent.get(2));
        assertEquals(2, result.getValue().getHistory().size());
        assertEquals(0, searches);
    }

    @Test
    public void disconnectOrSwitchCannotReuseAnApprovedConversation() {
        account = null;
        var chat = chat(true);
        chat.prepare(PAGE);
        chat.send();
        assertTrue(result.getValue().getFailed());
        assertTrue(sent.isEmpty());
        account = "connected";
        chat.send();
        chat.ask("What happened?");
        account = "another-session";
        chat.send();
        assertEquals(1, sent.size());
        assertNull(result.getValue().getReview());
        assertFalse(result.getValue().getCanAsk());
    }

    @Test
    public void failedTurnWaitsForExplicitRetryAndPreservesPreviousAnswer() {
        var chat = chat(true);
        var completed = new ArrayList<Boolean>();
        chat.setOnCompleted((saved, followUp) -> {
            assertTrue(saved.getFinished());
            assertFalse(saved.getFailed());
            assertNull(saved.getReview());
            completed.add(followUp);
            return Unit.INSTANCE;
        });
        chat.prepare(PAGE);
        chat.send();
        fail = true;
        chat.ask("Explain");
        chat.send();
        assertTrue(result.getValue().getFailed());
        assertNotNull(result.getValue().getReview());
        assertTrue(result.getValue().getHistory().isEmpty());
        assertEquals("Answer", result.getValue().getText());
        assertEquals(2, sent.size());
        assertEquals(List.of(false), completed);
        fail = false;
        chat.send();
        assertEquals(List.of(false, true), completed);
    }

    @Test
    public void doubleTapCannotStartTwoRequests() {
        var chat = chat(true);
        hold = true;
        chat.prepare(PAGE);
        chat.send();
        chat.send();
        assertEquals(1, sent.size());
        paused.resumeWith(Unit.INSTANCE);
        assertTrue(result.getValue().getFinished());
        assertTrue(result.getValue().getCanAsk());
    }

    @Test
    public void additionalSourcesAreReviewedBeforeTheyReachTheProvider() {
        var first = new AeriResearch.Source("One", "https://example.org/a", "First excerpt", null);
        var second = new AeriResearch.Source("Two", "https://example.org/b", "Additional excerpt", null);
        result.setValue(new AeriAiTabs.Result(0, "", List.of(first), false, false, true, null, false, List.of(), null, "", null));
        found = List.of(second);
        var chat = chat(false);
        chat.prepare(AeriChatContext.INSTANCE.research("Question", List.of(first)));
        chat.send();
        chat.searchMore("More sources?");
        String preview = result.getValue().getReview();
        assertTrue(preview.contains("Additional excerpt"));
        assertEquals(1, searches);
        assertEquals(1, sent.size());
        assertEquals(List.of(first), result.getValue().getSources());
        chat.send();
        assertEquals(preview, sent.get(1));
        assertEquals(List.of(first, second), result.getValue().getSources());
    }

    private AeriAiHistory.Talk saved(boolean external) {
        var turns = new ArrayList<Pair<String, String>>();
        for (int i = 1; i <= 16; i++) turns.add(new Pair<>("Earlier " + i, "Reply number " + i));
        var sources = List.of(new AeriResearch.Source("Private source", "file:///private", "OLD_EXCERPT", null),
                new AeriResearch.Source("Article", "https://example.org/article?key=SENSITIVE", "OLD_EXCERPT", null));
        return new AeriAiHistory.Talk(new AeriAiHistory.Item("uuid", "Original question", 123, false, external),
                "A saved answer with https://example.net/private?token=SENSITIVE", turns, sources);
    }

    @Test
    public void savedConversationsOnlySendAfterReviewAndKeepTheirSourceNumbers() throws Exception {
        var chat = chat(false);
        var completions = new ArrayList<Boolean>();
        chat.setOnCompleted((saved, followUp) -> { completions.add(followUp); return Unit.INSTANCE; });
        assertTrue(chat.resume(saved(true)));
        assertFalse(chat.resume(saved(true)));
        assertTrue(result.getValue().getCanAsk());
        assertEquals(12, result.getValue().getHistory().size());
        assertNull(result.getValue().getReview());
        chat.send();
        assertTrue(sent.isEmpty());
        assertTrue(completions.isEmpty());
        assertEquals(0, searches);

        chat.ask("Explain the answer");
        String review = result.getValue().getReview();
        JSONArray messages = new JSONArray(review);
        assertEquals(11, messages.length());
        JSONObject evidence = new JSONObject(messages.getJSONObject(0).getString("content"));
        assertEquals("saved_conversation", evidence.getString("basis"));
        assertEquals("research", evidence.getString("task"));
        JSONArray displayedSources = evidence.getJSONArray("sources");
        assertEquals(1, displayedSources.length());
        assertEquals(2, displayedSources.getJSONObject(0).getInt("id"));
        assertEquals("example.org", displayedSources.getJSONObject(0).getString("site"));
        assertFalse(review.contains("SENSITIVE") || review.contains("OLD_EXCERPT") || review.contains("Earlier 12"));
        assertTrue(review.contains("Earlier 13") && review.contains("Earlier 16"));
        assertTrue(sent.isEmpty());
        chat.send();
        assertEquals(List.of(review), sent);
        assertEquals(List.of(true), completions);
        assertEquals("Explain the answer", result.getValue().getHistory().get(11).getFirst());
        found = List.of(new AeriResearch.Source("New", "https://example.com/new", "Fresh excerpt", null));
        chat.searchMore("Find another source");
        assertEquals(1, searches);
        assertTrue(result.getValue().getReview().contains("Fresh excerpt"));
        assertEquals(1, sent.size());
    }

    @Test
    public void resumingRequiresEnabledChatGptAndAConsistentAccount() {
        assertFalse(chat(false).resume(saved(false)));
        assertFalse(chat(true).resume(saved(true)));
        account = null;
        assertFalse(chat(false).resume(saved(true)));
        enabled = false;
        account = "first";
        assertFalse(chat(false).resume(saved(true)));
        enabled = true;
        var chat = chat(false);
        assertTrue(chat.resume(saved(true)));
        chat.ask("More");
        account = "different";
        chat.send();
        assertTrue(sent.isEmpty());
        assertFalse(result.getValue().getCanAsk());
        assertNull(result.getValue().getReview());
    }

    @Test
    public void searchMoreSkipsAlreadyReadPagesBeforeLimitingSearchResults() {
        var known = new AeriResearch.Source("Introduction", "https://example.org/article", "", null);
        var results = new ArrayList<AeriResearch.Source>();
        for (int i = 0; i < 6; i++) {
            results.add(new AeriResearch.Source("Same article", known.getUrl() + "?utm_source=" + i + "#part", "Duplicate", null));
        }
        var firstNew = new AeriResearch.Source("Part one", known.getUrl() + "?part=1", "New", null);
        var secondNew = new AeriResearch.Source("Part two", known.getUrl() + "?part=2", "New", null);
        results.add(firstNew);
        results.add(secondNew);
        assertEquals(List.of(firstNew, secondNew), AeriResearch.INSTANCE.selectSources(results,
                Set.of(AeriResearch.INSTANCE.sourceKey(known.getUrl()))));
    }

    @Test
    public void reopenedResearchAddsANewCitedSourceAndReplyToTheSameArchive() throws Exception {
        var archive = new AeriAiHistory.Archive(temporary.newFolder());
        var id = UUID.randomUUID().toString();
        var item = new AeriAiHistory.Item(id, "How are comets tracked?", 1000, false, true);
        var original = new AeriResearch.Source("Ephemeris", "https://example.org/orbits", "Original excerpt", null);
        assertTrue(archive.record(new AeriAiHistory.Talk(item, "Original answer [1]", List.of(), List.of(original)), false));

        var chat = chat(false);
        assertTrue(chat.resume(archive.read(id)));
        reply = "The new observatory tracks them [2].";
        var existing = new AeriResearch.Source("Same link", original.getUrl() + "?utm_campaign=tracking", "Duplicate excerpt", null);
        var additional = new AeriResearch.Source("Tracking", "https://example.net/tracking", "Fresh excerpt", null);
        found = List.of(existing, additional);
        String question = "Which new observatory tracks comets?";
        chat.searchMore(question);
        assertEquals(1, previousSources.size());
        assertEquals(original.getUrl(), previousSources.get(0).getUrl());
        String review = result.getValue().getReview();
        assertFalse(review.contains("Original excerpt") || review.contains("Duplicate excerpt"));
        var sources = new JSONObject(new JSONArray(review).getJSONObject(0).getString("content")).getJSONArray("sources");
        assertEquals(2, sources.length());
        assertEquals(2, sources.getJSONObject(1).getInt("id"));
        assertEquals("Fresh excerpt", sources.getJSONObject(1).getString("excerpt"));
        assertTrue(sent.isEmpty());
        assertTrue(archive.read(id).getTurns().isEmpty());

        chat.setOnCompleted((answer, followUp) -> {
            assertTrue(followUp);
            assertTrue(archive.record(new AeriAiHistory.Talk(item, answer.getText(), answer.getHistory(), answer.getSources()), true));
            return Unit.INSTANCE;
        });
        chat.send();
        assertEquals(List.of(review), sent);
        var reopened = archive.read(id);
        assertEquals(1, archive.recent().size());
        assertEquals("Original answer [1]", reopened.getAnswer());
        assertEquals(List.of(new Pair<>(question, reply)), reopened.getTurns());
        assertEquals(original.getUrl(), reopened.getSources().get(0).getUrl());
        assertEquals(additional.getUrl(), reopened.getSources().get(1).getUrl());
        assertEquals("", reopened.getSources().get(1).getExcerpt());
    }
}
