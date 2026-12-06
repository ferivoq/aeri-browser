// Copyright 2026 The Aeri Browser Authors
// SPDX-License-Identifier: BSD-3-Clause

package org.chromium.chrome.browser.aeri

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One account boundary and conversation per native AI tab, with optional review before sending. */
internal class AeriChatConversation(
    private val summary: Boolean,
    private val scope: CoroutineScope,
    private val result: MutableStateFlow<AeriAiTabs.Result>,
    private val isEnabled: () -> Boolean,
    private val currentAccount: () -> String?,
    private val generate: suspend (String, String, List<Pair<String, String>>, String?, (String) -> Unit) -> Unit,
    private val findSources: suspend (String, List<AeriResearch.Source>) -> List<AeriResearch.Source> = AeriResearch::find,
    private val reviewBeforeSending: () -> Boolean = { true },
) {
    constructor(context: Context, summary: Boolean, scope: CoroutineScope, result: MutableStateFlow<AeriAiTabs.Result>) :
        this(summary, scope, result, {
            val preferences = AeriPreferences(context)
            preferences.aiProvider == AeriPreferences.AiProvider.CHATGPT &&
                (if (summary) preferences.summarizePages else preferences.searchForMe)
        }, { AeriChatAuth.sessionId(context) }, { session, payload, turns, question, onText ->
            AeriChatClient.write(context, session, payload, turns, question, onText)
        }, reviewBeforeSending = { AeriPreferences(context).reviewChatRequests })

    private var account = currentAccount()
    private var evidence: String? = null
    private var expanded: Pair<String, List<AeriResearch.Source>>? = null
    private var job: Job? = null
    private var invalidated = false
    private var resumed = false
    var onCompleted: ((AeriAiTabs.Result, Boolean) -> Unit)? = null

    fun enabled() = isEnabled()

    fun checkAccess(): Boolean {
        if (invalidated) return false
        val error = when {
            !enabled() -> R.string.aeri_chat_disabled
            account != null && account != currentAccount() -> R.string.aeri_chat_account_changed
            else -> return true
        }
        invalidated = true
        job?.cancel()
        evidence = null
        expanded = null
        result.update { it.copy(review = null, pendingQuestion = null, followUpText = "", canAsk = false,
            status = error, finished = true, failed = true) }
        return false
    }

    fun prepare(payload: String) {
        if (!checkAccess()) return
        evidence = payload
        presentOrSend(result.value.copy(review = payload, finished = true, status = R.string.aeri_chat_review_status))
    }

    fun resume(talk: AeriAiHistory.Talk): Boolean {
        if (!result.value.external || !talk.item.external || summary != talk.item.summary ||
            talk.answer.isBlank() || evidence != null || job != null || !checkAccess()) return false
        account = currentAccount() ?: return false
        evidence = AeriChatContext.saved(talk)
        resumed = true
        result.value = AeriAiTabs.Result(R.string.aeri_chat_complete, text = talk.answer,
            sources = talk.sources.take(15).map { it.copy(excerpt = "", iconUrl = null) },
            finished = true, external = true, canAsk = true, history = talk.turns.takeLast(12))
        return true
    }

    private fun history(): List<Pair<String, String>> = buildList {
        val state = result.value
        fun addTurn(role: String, text: String) {
            add(role to if (resumed) AeriChatContext.savedTurn(text, role == "assistant") else text)
        }
        if (state.text.isNotBlank()) addTurn("assistant", state.text)
        for ((prompt, answer) in state.history.takeLast(4)) {
            addTurn("user", prompt)
            addTurn("assistant", answer)
        }
    }

    private fun canAsk(question: String) = checkAccess() && result.value.canAsk &&
        question.isNotBlank() && question.length <= AeriChatContext.MAX_QUESTION && job?.isActive != true

    fun ask(question: String) {
        if (!canAsk(question)) return
        questionRequest(question)?.let(::presentOrSend)
    }

    private fun questionRequest(question: String): AeriAiTabs.Result? {
        val payload = expanded?.first ?: evidence ?: return null
        val review = AeriChatClient.messages(payload, history(), question).toString()
        return result.value.copy(status = R.string.aeri_chat_review_status, review = review,
            pendingQuestion = question, finished = true, failed = false, canAsk = false)
    }

    fun searchMore(question: String) {
        if (summary || !canAsk(question)) return
        val payload = evidence ?: return
        val previous = result.value.sources
        result.update { it.copy(status = R.string.aeri_ai_researching, pendingQuestion = question,
            followUpText = "", finished = false, failed = false, canAsk = false) }
        var request: AeriAiTabs.Result? = null
        job = scope.launch {
            try {
                val found = findSources(question, previous)
                if (!checkAccess()) return@launch
                expanded = AeriChatContext.addResearchSources(payload, previous, found)
                if (expanded == null) throw AeriAi.Failure(R.string.aeri_chat_no_more_sources)
                request = questionRequest(question)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val label = (error as? AeriAi.Failure)?.label ?: R.string.aeri_chat_no_more_sources
                result.update { it.copy(status = label, pendingQuestion = null,
                    finished = true, failed = true, canAsk = true) }
            }
        }
        // The source lookup must finish before send() starts and owns the generation job.
        job?.invokeOnCompletion { error -> if (error == null) request?.let(::presentOrSend) }
    }

    private fun presentOrSend(request: AeriAiTabs.Result) {
        if (!checkAccess()) return
        if (reviewBeforeSending()) result.value = request else send(request)
    }

    fun cancelReview() {
        if (result.value.review == null || result.value.pendingQuestion == null) return
        expanded = null
        result.update { it.copy(review = null, status = R.string.aeri_chat_complete,
            pendingQuestion = null, canAsk = true, failed = false, finished = true) }
    }

    fun send() = send(result.value)

    private fun send(snapshot: AeriAiTabs.Result) {
        if (!checkAccess() || job?.isActive == true) return
        val review = snapshot.review ?: return
        val session = currentAccount()
        if (session == null) {
            result.value = snapshot.copy(status = R.string.aeri_chat_auth_required, finished = true, failed = true)
            return
        }
        account = session
        val payload = expanded?.first ?: evidence ?: return
        val question = snapshot.pendingQuestion
        val prior = if (question == null) emptyList() else history()
        val sources = expanded?.second ?: snapshot.sources
        // Keep the submitted inputs immutable until success or an explicit retry.
        result.value = snapshot.copy(review = null, canAsk = false, finished = false, failed = false,
            status = R.string.aeri_chat_writing, sources = sources, diagnostic = null)
        job = scope.launch {
            try {
                var response = ""
                generate(session, payload, prior, question) { text ->
                    response = text
                    result.update { state ->
                        if (state.finished) state else if (question == null) state.copy(text = text)
                        else state.copy(followUpText = text)
                    }
                }
                if (!checkAccess()) return@launch
                evidence = payload
                expanded = null
                val turns = if (question == null) snapshot.history
                    else (snapshot.history + (question to response)).takeLast(12)
                result.update { it.copy(finished = true, failed = false, status = R.string.aeri_chat_complete,
                    canAsk = true, pendingQuestion = null, followUpText = "", history = turns) }
                onCompleted?.invoke(result.value, question != null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!checkAccess()) return@launch
                val label = (error as? AeriAi.Failure)?.label ?: R.string.aeri_chat_request_failed
                val diagnostic = (error as? AeriAi.Failure)?.diagnostic
                diagnostic?.let { android.util.Log.w("AeriChatRequest", it) }
                result.value = snapshot.copy(review = review, status = label, diagnostic = diagnostic,
                    finished = true, failed = true)
            }
        }
    }
}
