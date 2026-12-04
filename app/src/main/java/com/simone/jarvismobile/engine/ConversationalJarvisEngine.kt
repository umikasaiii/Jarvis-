package com.simone.jarvismobile.engine

import android.util.Log
import com.simone.jarvismobile.ai.RemoteChatState
import com.simone.jarvismobile.context.ContextEngine
import com.simone.jarvismobile.core.agenda.ItalianDateTimeParser
import com.simone.jarvismobile.core.engine.BrainReply
import com.simone.jarvismobile.core.engine.EngineTurnDiagnostics
import com.simone.jarvismobile.core.engine.EpochScoped
import com.simone.jarvismobile.core.tools.PendingToolConfirmation
import com.simone.jarvismobile.core.tools.PendingToolDecision
import com.simone.jarvismobile.core.engine.GroundingGate
import com.simone.jarvismobile.core.engine.JarvisEngineMode
import com.simone.jarvismobile.core.engine.ParseOutcome
import com.simone.jarvismobile.core.engine.PresentationGuard
import com.simone.jarvismobile.core.engine.ToolCallBudget
import com.simone.jarvismobile.core.engine.ToolLoopEvidence
import com.simone.jarvismobile.core.health.HealthAggregation
import com.simone.jarvismobile.core.health.HealthMetric
import com.simone.jarvismobile.core.health.HealthQueryParser
import com.simone.jarvismobile.core.health.HealthRange
import com.simone.jarvismobile.core.intent.IntentAliases
import com.simone.jarvismobile.core.protocol.ToolCall
import com.simone.jarvismobile.core.agenda.TemporalScope
import com.simone.jarvismobile.core.agenda.TemporalScopeResolver
import com.simone.jarvismobile.core.semantic.SemanticDialogueContext
import com.simone.jarvismobile.core.semantic.SemanticFrame
import com.simone.jarvismobile.core.semantic.SemanticFrameMerger
import com.simone.jarvismobile.core.semantic.SemanticInterpretation
import com.simone.jarvismobile.core.semantic.SemanticInterpreter
import com.simone.jarvismobile.core.semantic.SemanticIntent
import com.simone.jarvismobile.core.semantic.SemanticRoutingOutcome
import com.simone.jarvismobile.core.semantic.SemanticRouter
import com.simone.jarvismobile.core.semantic.SemanticSource
import com.simone.jarvismobile.core.semantic.embedding.HasSemanticTiming
import com.simone.jarvismobile.core.tools.DeviceInfoFollowUp
import com.simone.jarvismobile.core.tools.GROUNDED_FAMILIES
import com.simone.jarvismobile.core.tools.HomeControlDetector
import com.simone.jarvismobile.core.tools.RelevantToolSelector
import com.simone.jarvismobile.core.tools.ToolFamily
import com.simone.jarvismobile.core.tools.ToolOutcomeStatus
import com.simone.jarvismobile.core.tools.ToolOutcomeTier
import com.simone.jarvismobile.core.tools.tier
import com.simone.jarvismobile.core.weather.WeatherDaysAhead
import com.simone.jarvismobile.data.SettingsRepository
import com.simone.jarvismobile.llm.DEFAULT_GENERATION_TIMEOUT_SECONDS
import com.simone.jarvismobile.tools.AgendaIntentRouter
import com.simone.jarvismobile.util.runCancellable
import com.simone.jarvismobile.tools.AgendaRouting
import com.simone.jarvismobile.tools.CommandMatcher
import com.simone.jarvismobile.tools.Match
import com.simone.jarvismobile.tools.ToolOutcome
import com.simone.jarvismobile.tools.statusOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The LLM-first orchestrator (spec's central request). Owns exactly one
 * thing new — turning a transcript into a reply by reasoning first, tools
 * second — and delegates everything it reuses: [FastPathRouter] for
 * high-confidence commands, [AgendaIntentRouter] for the deterministic
 * planner CRUD Classic mode already has (delete/move/rename/complete/query,
 * fuzzy-resolved with disambiguation), [ContextAssembler] for what to tell
 * the model, [JarvisBrain] for the actual reasoning, [ToolRouter] for
 * execution, [ConversationManager] for cross-turn state.
 *
 * Deliberately holds NO reference to `ClassicJarvisEngine`/Modalità Pro:
 * that boundary is enforced one layer up, in [JarvisEngineRouter] (which
 * refuses to call this class at all when the local model isn't loaded,
 * falling back to Classic instead — see that class). Every failure this
 * class can hit on its own (timeout, malformed model output, the tool-call
 * cap) resolves to a safe canned message, never a crash and never silence —
 * except cancellation, which is deliberately NOT swallowed here (see
 * [handle]'s doc comment) so a user-initiated stop is reported as a stop,
 * not disguised as a completed answer.
 */
@Singleton
class ConversationalJarvisEngine @Inject constructor(
    private val settings: SettingsRepository,
    private val fastPath: FastPathRouter,
    private val agendaIntents: AgendaIntentRouter,
    private val contextAssembler: ContextAssembler,
    private val brain: JarvisBrain,
    private val toolRouter: ToolRouter,
    private val conversationManager: ConversationManager,
    private val remoteChatState: RemoteChatState,
    private val contextEngine: ContextEngine,
    private val semanticInterpreter: SemanticInterpreter,
) : JarvisEngine {

    /**
     * § FASE 2A.5-bis root cause (audit "AUDIT TOOL DISPONIBILI" — why a
     * network-requiring tool like `get_weather` could never succeed even
     * with real connectivity): every call site in this engine used to pass
     * the `online` parameter's default, `false`, to `ToolRouter.execute`/
     * `ToolRunner.run` — a network-requiring [com.simone.jarvismobile.core.tools.Tool]
     * (`ToolRegistry.resolve`) is rejected outright whenever `online` is
     * false, regardless of whether the device is actually connected. No
     * tool in the registry needed network before this phase (an offline-
     * first, deliberate choice — see `CLAUDE.md`), so the bug was latent:
     * adding a real weather tool would have made it always fail, online or
     * not. [ContextEngine.state]'s `networkAvailable` is the same live
     * signal `WeatherManager`/other providers already read (§ one-shot,
     * already-existing state, no new polling) — `== true` so an unknown
     * network state (`null`) is treated as offline, not silently assumed
     * connected.
     */
    private fun isOnline(): Boolean = contextEngine.state.value.networkAvailable == true

    // § JARVIS Implementation Master Plan — PASSAGGIO 3 (Session Epoch +
    // Reset + Stale Callback Safety), finding JARVIS-07. [EpochScoped] (from
    // `:core` — see its own doc comment; reused verbatim here, never a second
    // per-class copy of the same shape, per §5 "extend rather than add a
    // second identity system") binds a pending value to the
    // [ConversationManager.currentEpoch] active when it was asked — never
    // the SAME session concept as ConversationManager's own epoch-guarded
    // fields (that class owns ACTIVE session state; this is this engine's
    // own local waiting-on-a-reply state), but bound to it: after [reset]
    // bumps ConversationManager's epoch, a value stamped with the old one
    // reads back as stale on its very next use — an old "sì/no" or "quale
    // dei due?" can never silently authorize whatever the user says first in
    // a NEW conversation (§3: "pending authorization is ephemeral" — this is
    // also already true across process death for free, since these are
    // plain in-memory fields with no persistence layer).

    /** A tool call this engine itself is waiting on the user to confirm/deny. */
    private val pendingConfirmation = PendingToolConfirmation<EpochScoped<ToolCall>>(android.os.SystemClock::elapsedRealtime)

    /** An [AgendaIntentRouter] "which one did you mean?" question awaiting a reply. */
    @Volatile private var pendingDisambiguation: EpochScoped<PendingDisambiguation>? = null

    /**
     * § PASSAGGIO 3 §2 — this engine's own reset entry point, called by
     * `SessionCoordinator.newConversation()`. [ConversationManager.reset]
     * bumps the epoch FIRST (reset order: invalidate before depending on any
     * cancellation actually taking effect), so even a pending value this
     * call does not explicitly null out here would already read as stale;
     * clearing them anyway is the explicit, non-relied-upon belt-and-braces
     * step §2 also asks for. Never touches personal memory or the durable
     * transcript — `SessionCoordinator`/`ChatStore`/`MemoryEngine` remain
     * responsible for those, reset separately by whatever UX action defines
     * that operation (§4/§9).
     */
    fun clearActionConfirmation() = pendingConfirmation.clear()

    fun reset() {
        conversationManager.reset()
        pendingConfirmation.clear()
        pendingDisambiguation = null
    }

    private val _diagnostics = MutableStateFlow<List<EngineTurnDiagnostics>>(emptyList())
    val diagnostics: StateFlow<List<EngineTurnDiagnostics>> = _diagnostics.asStateFlow()

    /**
     * `CancellationException` is explicitly let through, never caught by the
     * broad crash guard below. Catching it there used to turn a user-initiated
     * stop into a normal-looking [CANNED_ERROR] answer — `AssistantTaskWorker`/
     * `SessionCoordinator.cancelTextGeneration` rely on this exception actually
     * propagating to tell a genuinely cancelled turn apart from one that
     * failed on its own (see `AssistantTaskWorker.doWork`'s own
     * `error is CancellationException` check, which this engine used to
     * silently defeat by swallowing the exception here first).
     */
    override suspend fun handle(transcript: String): String {
        // § PASSAGGIO 3 §1 — captured ONCE, at this turn's very start: every
        // commit this turn later makes into ConversationManager's active
        // session state carries this same value, so a reset that happens
        // while this turn's own suspend chain is still unwinding (§6: a
        // cancellation request does not guarantee the underlying native call
        // has actually stopped) is detected at the commit point, not assumed.
        val turn = TurnState(
            startedAt = System.currentTimeMillis(),
            cap = settings.jarvisToolLoopCap.first(),
            epoch = conversationManager.currentEpoch(),
        )
        // § FASE 2A.6 §10 — one snapshot for the whole turn, not re-read per
        // branch: what a network-requiring tool would actually be gated on
        // right now, regardless of whether one is attempted this turn.
        turn.networkAvailable = isOnline()

        val spoken = try {
            handlePendingConfirmation(transcript, turn)
                ?: handlePendingDisambiguation(transcript, turn)
                ?: runFastPath(transcript, turn)
                ?: runHomeControlGuard(transcript, turn)
                // § FASE 2A.10 SEMANTIC ROUTER AUTHORITATIVE — every other
                // natural-language turn goes here FIRST. `runStructuredPath`
                // (AgendaIntentRouter's delete/move/rename/complete/query
                // fuzzy-title resolution) is no longer a pre-semantic
                // authority checked unconditionally before this: it is now
                // invoked, if at all, only from inside resolveSemanticRoute's
                // HandoffToLlm branch, as a deterministic EXECUTOR for a turn
                // the Semantic Interpreter has already confirmed is AGENDA —
                // see resolveSemanticRoute's own doc comment. Root cause this
                // closes: "Che impegni ho domani?" used to answer instantly
                // from CommandMatcher's keyword regex, never from real
                // understanding (§ FASE 2A.10 report point 2).
                ?: resolveSemanticRoute(transcript, turn)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "conversational_turn_crash ${t.javaClass.simpleName}")
            turn.fallbackOccurred = true
            turn.routingPath = "ERROR"
            CANNED_ERROR
        }

        // § FASE 2A.9 §15 — a turn resolved by a HARD deterministic guard
        // above never calls the interpreter at all (semanticEnabled stays
        // false); one resolved by the legacy keyword paths or the full
        // reasoning loop still gets an honest semanticSource label instead
        // of null, without runSemanticPath itself having to know which
        // branch will eventually answer.
        if (turn.semanticSource == null) {
            // § FASE 2A.10 — "STRUCTURED_AGENDA" no longer belongs here: it
            // is now reachable ONLY from inside resolveSemanticRoute's
            // HandoffToLlm branch, i.e. only ever AFTER runSemanticPath has
            // already run and set semanticSource itself — so this branch is
            // never actually hit for it (the `if` guard above already
            // prevents overwriting a real value).
            turn.semanticSource = when (turn.routingPath) {
                "FAST_PATH", "HOME_CONTROL_UNSUPPORTED",
                "PENDING_CONFIRMATION", "PENDING_DISAMBIGUATION",
                -> SemanticSource.HARD_DETERMINISTIC.name
                "LLM_LOOP" -> SemanticSource.LLM_FALLBACK.name
                else -> null
            }
        }

        recordDiagnostics(turn.toDiagnostics())
        return spoken
    }

    /**
     * § FASE 2A.9.1 — the explicit ownership contract a bare `String?` could
     * not express (see [SemanticRoutingOutcome]'s doc comment for the exact
     * bug this closes): [Answer] is a real reply, already produced; a valid
     * frame that isn't this router's own job goes straight to
     * [HandoffToLlm]; only an interpreter failure or an INVALID frame ever
     * produces [LegacyFallback] — the one and only door back to the old
     * keyword/topic paths.
     */
    private sealed interface SemanticRouteResult {
        data class Answer(val text: String) : SemanticRouteResult

        /**
         * [frame] is the already-validated+merged frame, carried so
         * [resolveSemanticRoute] can decide whether a deterministic AGENDA
         * executor ([runStructuredPath]) should run before the full
         * reasoning loop (§ FASE 2A.10 — `AgendaIntentRouter` as executor,
         * never as a pre-semantic authority).
         */
        data class HandoffToLlm(val frame: SemanticFrame) : SemanticRouteResult
        data object LegacyFallback : SemanticRouteResult
    }

    /**
     * § FASE 2A.9 — USER TEXT → [SemanticInterpreter] → [SemanticFrame] →
     * [SemanticRouter]. Root cause this replaces: the OLD `runFollowUpFastPath`
     * decided "same capability as last time" purely from "no keyword in this
     * turn" + "a leftover topic exists" + "the text looks date-shaped" — with
     * ZERO check that the current turn's own words are consistent with that
     * topic, so "Domani farà caldo?" after a HEALTH turn answered from Health
     * Connect. Here the CURRENT turn is interpreted on its own merit FIRST
     * ([semanticInterpreter.interpret]); [SemanticFrameMerger] then fills in
     * ONLY the slots the current turn left unestablished, from the last
     * resolved frame — never the other way around (§ permanent architectural
     * rule: `SIGNIFICATO ESPLICITO DEL TURNO ATTUALE > CONTESTO PRECEDENTE`).
     *
     * § FASE 2A.9.1 — a SECOND bug this same rule was still exposed to,
     * found on re-audit of the real committed pipeline: the first cut of
     * this method returned a bare `String?`, so "interpreter failed/invalid"
     * and "interpreter succeeded but the frame must be delegated elsewhere
     * (KNOWLEDGE_QUERY, CONVERSATION, MULTI_SOURCE_REASONING, a non-read-only
     * operation, an ambiguous/unsupported domain)" were BOTH spelled `null` —
     * indistinguishable to [resolveSemanticRoute], which then let EITHER case
     * fall through to the legacy keyword paths. A perfectly valid
     * `KNOWLEDGE_QUERY` frame could therefore still be silently reclassified
     * by the very keyword matching this whole phase demoted to a fallback —
     * the same "current meaning loses to something else" shape the phase
     * exists to close, just one level removed. [SemanticRouteResult] (an
     * explicit sealed type, not a nullable string) makes that impossible:
     * legacy is reachable ONLY via [SemanticRouteResult.LegacyFallback],
     * which THIS method returns ONLY for the two `Invalid`/interpreter-failure
     * cases below — every other branch either answers directly or hands off
     * to [runBrainLoop], never back through the keyword paths.
     */
    private suspend fun runSemanticPath(transcript: String, turn: TurnState): SemanticRouteResult {
        val previousFrame = conversationManager.currentSemanticFrame()
        turn.semanticEnabled = true
        val startedAt = System.currentTimeMillis()
        val dialogueContext = SemanticDialogueContext(previousFrame)

        var interpretation = runCancellable {
            semanticInterpreter.interpret(transcript, dialogueContext)
        }.getOrNull()
        // § FASE 2A.10 §"LEGACY FALLBACK" — "fai al massimo UN retry
        // semantico compatto/stateless, se tecnicamente sensato": a failed
        // (null) or invalid first attempt gets exactly one more try —
        // covers a transient timeout/busy-mutex/malformed-output — before
        // this turn is treated as a genuine interpreter failure. Never more
        // than one retry: a stuck/slow model must not cost the turn two full
        // timeouts stacked on top of each other.
        if (interpretation == null || interpretation is SemanticInterpretation.Invalid) {
            turn.retryAttempted = true
            interpretation = runCancellable {
                semanticInterpreter.interpret(transcript, dialogueContext)
            }.getOrNull()
            turn.retrySucceeded = interpretation is SemanticInterpretation.Valid
        }
        turn.semanticLatencyMs = System.currentTimeMillis() - startedAt
        // § FASE 2A.11 §15 — optional, backend-specific timing breakdown:
        // `HasSemanticTiming` is a second interface only the real
        // `EmbeddingSemanticClassifier`-backed adapter implements (the legacy
        // generative interpreter cannot report tokenization/embedding/
        // classification as separate stages at all) — same "set by the last
        // call, read via `as?`" convention already used for
        // `JarvisBrain.lastPromptDiagnostics`, so this never grows the
        // `SemanticInterpreter` contract itself.
        (semanticInterpreter as? HasSemanticTiming)?.lastSemanticTiming()?.let { timing ->
            // Reaching this block at all means the bound `SemanticInterpreter`
            // implements `HasSemanticTiming` — today only the embedding
            // classifier adapter does, so this label is accurate without
            // needing to name that concrete class here.
            turn.semanticBackend = "EMBEDDING"
            turn.semanticTokenizationMs = timing.tokenizationMs
            turn.semanticEmbeddingMs = timing.embeddingMs
            turn.semanticClassificationMs = timing.classificationMs
            turn.semanticTotalMs = timing.totalMs
            turn.modelColdStartMs = timing.coldStartMs
        }

        val rawFrame = when (interpretation) {
            null -> {
                turn.semanticSource = SemanticSource.LEGACY_FALLBACK.name
                turn.semanticFailureReason = "interpreter_unavailable_or_threw"
                turn.semanticDisposition = "LEGACY_FALLBACK"
                turn.legacyUsed = true
                return SemanticRouteResult.LegacyFallback
            }
            is SemanticInterpretation.Invalid -> {
                turn.semanticSource = SemanticSource.LEGACY_FALLBACK.name
                turn.semanticFailureReason = interpretation.reason
                turn.semanticDisposition = "LEGACY_FALLBACK"
                turn.legacyUsed = true
                return SemanticRouteResult.LegacyFallback
            }
            is SemanticInterpretation.Valid -> interpretation.frame
        }

        val merge = SemanticFrameMerger.merge(rawFrame, previousFrame)
        val frame = merge.frame
        // § FASE 2A.9.1 — everything from here on describes a VALID frame:
        // no branch below may ever return LegacyFallback again.
        turn.semanticValid = true
        turn.semanticIntent = frame.intent.name
        turn.semanticDomains = frame.domains.map { it.name }
        turn.semanticOperation = frame.operation.name
        turn.explicitSlots = frame.explicitSlots.map { it.name }
        turn.inheritedSlots = merge.inheritedSlots.map { it.name }
        turn.currentOverridesPrevious = merge.currentOverridesPrevious
        turn.semanticConfidence = frame.confidence
        conversationManager.noteSemanticFrame(frame, turn.epoch)

        return when (val outcome = SemanticRouter.routeFrame(frame)) {
            SemanticRoutingOutcome.HandoffToLlm -> {
                if (frame.intent == SemanticIntent.MULTI_SOURCE_REASONING) {
                    // § FASE 2A.9 §10 — never builds its own synthesis
                    // pipeline: seeds runBrainLoop's EXISTING multi-round
                    // tool-calling loop with the domains this turn actually
                    // named, so grounding enforcement (GroundingGate)
                    // requires a real tool call for EACH of them before any
                    // answer is allowed, instead of relying on
                    // RelevantToolSelector's keyword match to have found
                    // them too.
                    turn.semanticMultiSourceDomains = frame.domains.filter { it in GROUNDED_FAMILIES }.toSet()
                }
                turn.semanticSource = SemanticSource.LLM_FALLBACK.name
                turn.semanticDisposition = "HANDOFF_LLM"
                SemanticRouteResult.HandoffToLlm(frame)
            }
            is SemanticRoutingOutcome.Direct -> {
                val routed = routeSemanticCapability(outcome.domain, transcript, frame, previousFrame, LocalDateTime.now(), turn)
                if (routed != null) {
                    turn.semanticSource = SemanticSource.LOCAL_INTERPRETER.name
                    turn.semanticDisposition = "ANSWER"
                    SemanticRouteResult.Answer(routed)
                } else {
                    // § FASE 2A.9.1 semantica obbligatoria #8 — the domain
                    // WAS one this router owns, but the domain-specific
                    // resolution itself failed (e.g. no resolvable metric,
                    // no parseable range) — still a VALID frame, so this is
                    // a handoff, never a fall-through to legacy keyword
                    // reclassification.
                    turn.semanticSource = SemanticSource.LLM_FALLBACK.name
                    turn.semanticDisposition = "HANDOFF_LLM"
                    SemanticRouteResult.HandoffToLlm(frame)
                }
            }
        }
    }

    /**
     * The single entry point [handle] actually calls: owns the FULL
     * disposition of [runSemanticPath]'s result.
     *
     * § FASE 2A.10 SEMANTIC ROUTER AUTHORITATIVE — root cause this closes:
     * the FASE 2A.9.1 version of this method still fell back to the OLD
     * keyword/topic paths (`runCapabilityFastPath`/`runFollowUpFastPath`)
     * whenever the interpreter itself failed — and one of those paths
     * (`runFollowUpFastPath`'s "same capability as last time" heuristic,
     * driven by `ConversationManager.currentCapabilityTopic()`) is EXACTLY
     * what answered "Domani farà caldo?" from stale HEALTH topic memory
     * whenever the interpreter didn't get a valid frame in time — the very
     * bug this whole phase exists to close, for real this time: those two
     * methods are gone entirely now, not just unreached. [LegacyFallback]
     * (interpreter failed even after one retry — see [runSemanticPath]) now
     * falls straight to [runBrainLoop] — the full reasoning loop, which
     * still enforces [GroundingGate] before answering, so a genuinely
     * ungrounded guess is still blocked even on this path. A
     * [HandoffToLlm][SemanticRouteResult.HandoffToLlm] frame whose domain is
     * exactly `AGENDA` gets one more deterministic try first —
     * [runStructuredPath] (`AgendaIntentRouter`'s fuzzy real-entry
     * resolution) — now reachable ONLY here, after the Semantic Interpreter
     * has already confirmed the domain, never as an independent pre-semantic
     * authority. Always returns a real answer: every branch either answers
     * directly or falls through to [runBrainLoop], which never returns null.
     */
    private suspend fun resolveSemanticRoute(transcript: String, turn: TurnState): String {
        return when (val result = runSemanticPath(transcript, turn)) {
            is SemanticRouteResult.Answer -> result.text
            is SemanticRouteResult.HandoffToLlm -> {
                if (result.frame.domains.singleOrNull() == ToolFamily.AGENDA) {
                    runStructuredPath(transcript, turn)?.let { return it }
                }
                runBrainLoop(transcript, turn)
            }
            SemanticRouteResult.LegacyFallback -> runBrainLoop(transcript, turn)
        }
    }

    /**
     * Executes the ONE grounded capability [frame]'s domain names, reusing
     * the same builders [weatherCall]/[healthCall]/[agendaCallFromFrame] —
     * never a second `get_weather`/`get_health_summary`/`get_device_info`
     * call shape. Returns null (never a guess) when the domain isn't one
     * this router resolves directly, or when a domain-specific resolution
     * (e.g. an unanswerable DEVICE_INFO metric) fails.
     */
    private suspend fun routeSemanticCapability(
        domain: ToolFamily,
        transcript: String,
        frame: SemanticFrame,
        previousFrame: SemanticFrame?,
        now: LocalDateTime,
        turn: TurnState,
    ): String? {
        turn.routingPath = "SEMANTIC_CAPABILITY"
        turn.modelRounds = 0
        return when (domain) {
            ToolFamily.WEATHER -> when (val plan = weatherCall(transcript)) {
                is WeatherCapabilityPlan.OutOfRange -> {
                    Log.i(TAG, "ENGINE_BRANCH=semantic_path weather_out_of_range")
                    remoteChatState.setLastRoute("LOCAL (bypass: semantic capability, fuori intervallo)")
                    WEATHER_OUT_OF_RANGE_MESSAGE
                }
                is WeatherCapabilityPlan.Call -> {
                    Log.i(TAG, "ENGINE_BRANCH=semantic_path tool=${plan.call.name}")
                    remoteChatState.setLastRoute("LOCAL (bypass: semantic capability)")
                    executeAndTrack(plan.call, turn, confirmed = false)
                }
            }
            ToolFamily.HEALTH -> {
                val call = healthCall(transcript)
                Log.i(TAG, "ENGINE_BRANCH=semantic_path tool=${call.name}")
                remoteChatState.setLastRoute("LOCAL (bypass: semantic capability)")
                executeAndTrack(call, turn, confirmed = false)
            }
            ToolFamily.AGENDA -> {
                val call = agendaCallFromFrame(transcript, frame, now) ?: return null
                Log.i(TAG, "ENGINE_BRANCH=semantic_path tool=${call.name}")
                remoteChatState.setLastRoute("LOCAL (bypass: semantic capability)")
                executeAndTrack(call, turn, confirmed = false)
            }
            ToolFamily.DEVICE_INFO -> {
                // § FASE 2A.9 §8 — a metric explicit THIS turn wins; only a
                // bare partitive follow-up (no metric of its own) may resolve
                // via a PREVIOUS *KNOWLEDGE* frame's metric — a genuinely
                // cross-domain anaphora `SemanticFrameMerger` deliberately
                // never bridges on its own (different domains), the same
                // resolution `DeviceInfoFollowUp` already proved safe for the
                // legacy path — never substituting RAM for an unanswerable
                // VRAM/other metric.
                val rawTopic = frame.metric
                    ?: previousFrame?.takeIf { ToolFamily.KNOWLEDGE in it.domains }?.metric
                val topic = rawTopic?.let { DeviceInfoFollowUp.extractTopic(it) ?: it.trim().lowercase() }
                val metric = topic?.let { DeviceInfoFollowUp.resolveDeviceInfoMetric(it) } ?: return null
                val call = ToolCall(
                    id = UUID.randomUUID().toString(),
                    name = "get_device_info",
                    arguments = JsonObject(mapOf("metric" to JsonPrimitive(metric))),
                    requiresConfirmation = false,
                )
                Log.i(TAG, "ENGINE_BRANCH=semantic_path tool=${call.name}")
                remoteChatState.setLastRoute("LOCAL (bypass: semantic capability)")
                executeAndTrack(call, turn, confirmed = false)
            }
            else -> null
        }
    }

    /**
     * § FASE 2A.10 — "Che impegni ho tra oggi e venerdì?"/"Da lunedì a
     * giovedì?"/"E durante tutta la settimana prossima?": [TemporalScopeResolver]
     * (`:core`) is the genuinely structured calendar-range representation
     * requested — a real interval, not a hardcoded phrase list — checked
     * FIRST against the frame's own [SemanticFrame.temporalExpression]
     * (falling back to the raw [transcript] in case it was empty). Only a
     * [TemporalScope.Range] is handled directly here: a single day or "no
     * date at all" still delegates to the existing
     * [CommandMatcher.agendaCall] builder, which already resolves a bare day
     * + part-of-day + title search correctly — this only ADDS the range
     * capability that builder never had, it does not replace it.
     */
    private fun agendaCallFromFrame(transcript: String, frame: SemanticFrame, now: LocalDateTime): ToolCall? {
        val scope = frame.temporalExpression
            ?.let { TemporalScopeResolver.resolve(it, now) }
            ?.takeIf { it is TemporalScope.Range }
            ?: TemporalScopeResolver.resolve(transcript, now)
        if (scope is TemporalScope.Range) {
            return ToolCall(
                id = UUID.randomUUID().toString(),
                name = "list_agenda",
                arguments = JsonObject(
                    mapOf(
                        "day" to JsonPrimitive(scope.start.toString()),
                        "to" to JsonPrimitive(scope.end.toString()),
                    ),
                ),
                requiresConfirmation = false,
            )
        }
        return (CommandMatcher.agendaCall(transcript, now) as? Match.Run)?.call
    }

    /** If this engine itself is waiting on a yes/no, resolve it before anything else. */
    private suspend fun handlePendingConfirmation(transcript: String, turn: TurnState): String? {
        val scoped = when (val decision = pendingConfirmation.take()) {
            PendingToolDecision.None -> return null
            PendingToolDecision.Expired -> return if (IntentAliases.isAffirmative(transcript)) {
                "La conferma è scaduta. Chiedimi di nuovo l’azione."
            } else null
            is PendingToolDecision.Current -> decision.action
        }
        // § PASSAGGIO 3 §3 — a reset since this confirmation was asked means
        // it belongs to a superseded session: it must NOT silently authorize
        // whatever the user says first in the new one. Treated exactly like
        // "no pending at all" (falls through to the rest of `handle()`),
        // never like an explicit "no".
        if (!conversationManager.isEpochCurrent(scoped.epoch)) return null
        val call = scoped.value
        // § logging temporaneo obbligatorio, audit "Conversational mode non
        // tenta più Core" — se questo compare per un messaggio che non è una
        // risposta sì/no reale (es. "Ciao"), un turno precedente ha lasciato
        // una conferma sospesa che intercetta ogni messaggio successivo
        // PRIMA che raggiunga fast-path/structured-path/runBrainLoop.
        Log.i(TAG, "ENGINE_BRANCH=pending_confirmation call=${call.name}")
        turn.routingPath = "PENDING_CONFIRMATION"
        // Visibile anche in Diagnostica › "Ultima risposta chat" (§ stesso
        // pattern già in uso in JarvisBrain), non solo in Logcat — l'utente
        // può verificare senza adb se un turno è stato intercettato qui
        // invece di raggiungere mai runBrainLoop/tryRemoteReply.
        remoteChatState.setLastRoute("LOCAL (bypass: conferma sospesa)")
        if (IntentAliases.isCancellationOfPendingAction(transcript) || IntentAliases.isNegative(transcript)) {
            return "Va bene, annullato."
        }
        if (!IntentAliases.isAffirmative(transcript)) {
            // Neither yes nor no: treat this as a brand-new message instead.
            return null
        }
        return executeAndTrack(call, turn, confirmed = true)
    }

    /** If JARVIS just asked "which one did you mean?", this message answers it. */
    private suspend fun handlePendingDisambiguation(transcript: String, turn: TurnState): String? {
        val scoped = pendingDisambiguation ?: return null
        pendingDisambiguation = null
        // § PASSAGGIO 3 §3 — same reasoning as handlePendingConfirmation: a
        // reset since this question was asked means it belongs to a
        // superseded session, never an active one the current message could
        // silently answer.
        if (!conversationManager.isEpochCurrent(scoped.epoch)) return null
        val pending = scoped.value
        // § logging temporaneo obbligatorio, audit "Conversational mode non
        // tenta più Core" — stesso principio di ENGINE_BRANCH=pending_confirmation
        // sopra: se compare per un messaggio come "Ciao" (non una risposta
        // reale alla disambiguazione), questo turno non raggiunge mai
        // fast-path/structured-path/runBrainLoop/JarvisBrain.tryRemoteReply.
        Log.i(TAG, "ENGINE_BRANCH=pending_disambiguation candidates=${pending.candidateIds.size}")
        turn.routingPath = "PENDING_DISAMBIGUATION"
        remoteChatState.setLastRoute("LOCAL (bypass: disambiguazione sospesa)")
        if (IntentAliases.isCancellationOfPendingAction(transcript) || IntentAliases.isNegative(transcript)) {
            return "Va bene, lascio stare."
        }
        return when (
            val resolved = agendaIntents.resolvePick(pending.args, pending.candidateIds, transcript)
        ) {
            is AgendaRouting.Call -> executeAndTrack(resolved.call, turn, confirmed = false)
            is AgendaRouting.Disambiguate -> {
                // Il caso "trappola": non riconosciuto come risposta valida,
                // quindi si ri-arma per il turno SUCCESSIVO — se il prossimo
                // messaggio dell'utente è una domanda qualunque non correlata,
                // verrà intercettato di nuovo qui, non da runBrainLoop.
                Log.i(TAG, "ENGINE_DISAMBIGUATION_STUCK candidates=${resolved.candidateIds.size}")
                pendingDisambiguation = EpochScoped(PendingDisambiguation(resolved.candidateIds, resolved.pending), turn.epoch)
                resolved.question
            }
            is AgendaRouting.NotFound -> resolved.spoken
        }
    }

    private suspend fun runFastPath(transcript: String, turn: TurnState): String? {
        val match = fastPath.tryFastPath(transcript, conversationManager.snapshotText()) ?: return null
        Log.i(TAG, "ENGINE_BRANCH=fast_path tool=${match.call.name}")
        remoteChatState.setLastRoute("LOCAL (bypass: comando deterministico)")
        turn.fastPathHit = true
        turn.routingPath = "FAST_PATH"
        return executeAndTrack(match.call, turn, confirmed = false)
    }

    /**
     * Deterministic planner CRUD — delete/move/rename/complete/"when is X" —
     * fuzzy-resolved to a real entry id (or a disambiguation question) exactly
     * like Classic mode's own `AgendaIntentRouter` call. The one difference
     * from Classic is [contextEntryId] — `SessionCoordinator`'s
     * `lastAgendaEntryId` is Classic-only state, so this uses
     * [ConversationManager]'s tracked pending task instead.
     *
     * § FASE 2A.10 SEMANTIC ROUTER AUTHORITATIVE — called from EXACTLY ONE
     * place now: [resolveSemanticRoute]'s `HandoffToLlm` branch, and only
     * when the Semantic Interpreter has ALREADY confirmed this turn's domain
     * is `AGENDA`. It is no longer a pre-semantic authority checked
     * unconditionally on every turn — `AgendaCommandParser.parse()`'s own
     * text-based understanding is now purely an EXECUTOR concern (resolving
     * WHICH real entry a confirmed-AGENDA turn refers to), never the thing
     * that decides a turn is about the agenda in the first place.
     *
     * This closes a real gap: without it, "segna le scadenze come completate"
     * or "quando devo andare dal dentista" have no resolved entry id to give
     * a tool that (by design, see `AgendaCrudTools`) only ever accepts one —
     * so they could only ever fail or hallucinate an id when left to
     * [runBrainLoop] alone.
     *
     * Only [AgendaRouting.Call] and [AgendaRouting.Disambiguate] answer here
     * directly — both are a genuine, successful structured-path result.
     * [AgendaRouting.NotFound] deliberately does NOT: the lexical matcher
     * behind it (`TextNormalizer.matches`) requires every significant word of
     * the phrase to appear in the saved title, so a real entry can exist under
     * slightly different wording and still miss ("sposta dal dentista
     * venerdì" against a wrong-day guess, or a title worded differently than
     * the request). Unlike Classic — which stops here by design, because it
     * has no other way to look — the conversational engine still has
     * `runBrainLoop` next, and the model's tool catalog includes the
     * read-only `list_agenda`: it can look at the real titles itself and
     * match by meaning where the literal matcher couldn't, then act on the
     * id it actually saw. That is strictly safer than it sounds — every
     * write tool here still goes through the same `ToolRouter`/confirmation
     * policy regardless of which path proposed it (a wrong `move_agenda`/
     * `complete_agenda` guess just fails with "not found"; a wrong
     * `delete_agenda` guess still stops at "confirm deleting X?").
     */
    private suspend fun runStructuredPath(transcript: String, turn: TurnState): String? {
        val routing = runCancellable {
            agendaIntents.route(transcript, contextEntryId = conversationManager.current()?.entryId)
        }.getOrNull() ?: return null

        return when (routing) {
            is AgendaRouting.Call -> {
                Log.i(TAG, "ENGINE_BRANCH=structured_path tool=${routing.call.name}")
                remoteChatState.setLastRoute("LOCAL (bypass: comando agenda)")
                turn.routingPath = "STRUCTURED_AGENDA"
                executeAndTrack(routing.call, turn, confirmed = false)
            }
            is AgendaRouting.Disambiguate -> {
                Log.i(TAG, "ENGINE_BRANCH=structured_path (disambiguate, candidates=${routing.candidateIds.size})")
                remoteChatState.setLastRoute("LOCAL (bypass: disambiguazione agenda)")
                turn.routingPath = "STRUCTURED_AGENDA"
                pendingDisambiguation = EpochScoped(PendingDisambiguation(routing.candidateIds, routing.pending), turn.epoch)
                routing.question
            }
            is AgendaRouting.NotFound -> {
                turn.structuredMissHint = routing.spoken
                null
            }
        }
    }

    /**
     * § FASE 2A.6 §2/§9 — a request for real home-automation control (room
     * lighting, climate, shutters, locks) that this app has no smart-home
     * integration for at all (Phase 7, "Not started" — see `CLAUDE.md`).
     * Checked as its own deterministic guard, ahead of both the capability
     * router below and the model: the risk this closes is specific —
     * `RelevantToolSelector`'s DEVICE family (the phone's own `flashlight`)
     * must never silently stand in for a room-lighting request just because
     * it happens to be the only "turn something on/off" tool registered.
     * Never a side effect, never a guess — an honest, deterministic
     * "unsupported" answer, exactly what §9's test 6 requires.
     */
    private fun runHomeControlGuard(transcript: String, turn: TurnState): String? {
        if (!HomeControlDetector.looksLikeUnsupportedHomeControl(transcript)) return null
        Log.i(TAG, "ENGINE_BRANCH=home_control_unsupported")
        remoteChatState.setLastRoute("LOCAL (bypass: controllo domotico non supportato)")
        turn.routingPath = "HOME_CONTROL_UNSUPPORTED"
        return "Non ho ancora un'integrazione per il controllo della casa (luci, clima, tapparelle): " +
            "posso solo controllare la torcia del telefono."
    }

    /** What [weatherCall] decided for one request — either a real `get_weather` call, or an honest "out of range" that never reaches the tool at all. */
    private sealed interface WeatherCapabilityPlan {
        data class Call(val call: ToolCall) : WeatherCapabilityPlan
        data class OutOfRange(val requestedDaysAhead: Int) : WeatherCapabilityPlan
    }

    /**
     * [ItalianDateTimeParser] resolves "domani"/"dopodomani"/an explicit date;
     * anything else (or none named) defaults to today. § FASE 2A.7 RELEASE
     * GATE 3 real bug fix: the real (unclamped) day offset is now checked
     * against [WeatherDaysAhead] BEFORE building any tool call — "tra 10
     * giorni" used to be silently coerced into "tra 3 giorni" here, with
     * neither the model nor the user ever told the difference.
     */
    private fun weatherCall(transcript: String): WeatherCapabilityPlan {
        val now = LocalDateTime.now()
        val parsed = ItalianDateTimeParser.parse(transcript, now)
        val requestedDaysAhead = if (parsed.dateExplicit && parsed.date != null) {
            ChronoUnit.DAYS.between(now.toLocalDate(), parsed.date).toInt()
        } else {
            0
        }
        return when (val resolution = WeatherDaysAhead.resolve(requestedDaysAhead)) {
            is WeatherDaysAhead.Resolution.OutOfRange -> WeatherCapabilityPlan.OutOfRange(resolution.requestedDaysAhead)
            is WeatherDaysAhead.Resolution.Supported -> WeatherCapabilityPlan.Call(
                ToolCall(
                    id = UUID.randomUUID().toString(),
                    name = "get_weather",
                    arguments = JsonObject(mapOf("days_ahead" to JsonPrimitive(resolution.daysAhead.toString()))),
                    requiresConfirmation = false,
                ),
            )
        }
    }

    /**
     * § FASE 2A.8 RELEASE GATE D real bug fix: [transcript] is parsed by
     * [HealthQueryParser] into metric+range+aggregation, so "stanotte"/"il 2
     * settembre" build a specific-night call, "questa settimana" (no
     * "media") builds a TOTAL, and "media del sonno questa settimana" builds
     * an AVERAGE — three genuinely different answers instead of the single
     * weekly-average every health question used to get regardless of
     * phrasing (§ FASE 2A.7's `period` argument only got as far as
     * last_night-vs-week).
     */
    private fun healthCall(transcript: String): ToolCall {
        val spec = HealthQueryParser.parse(transcript, LocalDateTime.now())
        val args = buildMap {
            put("metric", JsonPrimitive(if (spec.metric == HealthMetric.RESTING_HEART_RATE) "resting_heart_rate" else "sleep_duration"))
            put("aggregation", JsonPrimitive(if (spec.aggregation == HealthAggregation.AVERAGE) "average" else "total"))
            when (val range = spec.range) {
                is HealthRange.Night -> put("range", JsonPrimitive(range.date.toString()))
                HealthRange.Week -> put("range", JsonPrimitive("week"))
            }
        }
        return ToolCall(
            id = UUID.randomUUID().toString(),
            name = "get_health_summary",
            arguments = JsonObject(args),
            requiresConfirmation = false,
        )
    }

    /** Runs [call] through [ToolRouter], tracks it for [ConversationManager], and turns the outcome into speech. */
    private suspend fun executeAndTrack(call: ToolCall, turn: TurnState, confirmed: Boolean): String {
        turn.toolsRequested += call.name
        // § FASE 2A.6 §1 — a deterministic path (pending confirmation/
        // disambiguation, fast path, structured agenda, capability fast
        // path) never goes through `runBrainLoop`'s own tracking, so it
        // marks its own call's family as required here — always trivially
        // satisfied below on success, never on failure, exactly like a
        // model-requested tool call would be.
        RelevantToolSelector.familyOf(call.name)?.let { fam ->
            if (fam in GROUNDED_FAMILIES) turn.requiredGroundingFamilies = turn.requiredGroundingFamilies + fam
        }
        val outcome = toolRouter.execute(call, turn.budget, online = isOnline(), confirmed = confirmed)
        conversationManager.onToolExecuted(call, outcome, turn.epoch)
        val status = outcome.statusOrNull()
        status?.let { turn.toolOutcomeStatuses += it.name }
        // § PASSAGGIO 2 §1 — the real StructuredToolResult status, not just
        // "did a tool of this family run successfully at all", feeds
        // GroundingGate below — see TurnState.noteFamilyEvidence's own doc
        // comment for the monotonic "never downgrade an already-good family"
        // rule this shares with runBrainLoop's own per-round tracking.
        status?.let { s -> RelevantToolSelector.familyOf(call.name)?.let { fam -> turn.noteFamilyEvidence(fam, s) } }
        return when (outcome) {
            is ToolOutcome.Done -> {
                turn.toolsExecuted += call.name
                RelevantToolSelector.familyOf(call.name)?.let { turn.satisfiedGroundingFamilies += it }
                outcome.spoken
            }
            is ToolOutcome.Failed -> {
                turn.toolsFailed += call.name
                turn.toolFailureCodes += outcome.code
                outcome.spoken
            }
            is ToolOutcome.NeedsConfirmation -> {
                pendingConfirmation.offer(EpochScoped(outcome.call, turn.epoch))
                outcome.prompt
            }
        }
    }

    /**
     * The real reasoning loop: `JarvisBrain` proposes a response; any tool
     * calls it asks for run through [ToolRouter] (bounded by the turn's
     * [ToolCallBudget]); the results are fed back for one more round so the
     * model can compose a natural final sentence, exactly like
     * `ProModeCoordinator.composeFinalReply` but allowed to repeat — up to
     * [MAX_BRAIN_ROUNDS] — for a genuine multi-step chain.
     *
     * Only the FIRST round gets the full [DEFAULT_GENERATION_TIMEOUT_SECONDS]
     * (real reasoning); follow-up rounds only need to phrase an already-known
     * tool result, so they get [FOLLOWUP_TIMEOUT_SECONDS] instead — a stuck
     * or slow follow-up no longer costs a full 90s on top of round 1's own
     * 90s, which is what used to make a bad multi-round turn take minutes.
     */
    private suspend fun runBrainLoop(transcript: String, turn: TurnState): String {
        // § logging temporaneo obbligatorio, audit "Conversational mode non
        // tenta più Core" — se questo NON compare per un messaggio inviato
        // davvero, il turno è stato intercettato prima (vedi i vari
        // ENGINE_BRANCH= sopra), mai da un problema dentro JarvisBrain stesso.
        Log.i(TAG, "ENGINE_BRANCH=brain_loop")
        // § FASE 2A.8 RELEASE GATE A/C — remembered BEFORE the model answers
        // (it will answer this conceptually, from its own knowledge, since no
        // DEVICE_INFO family match exists for a bare "che differenza c'è tra
        // RAM e VRAM?" — see RelevantToolSelector's own doc comment on why
        // that keyword set is deliberately quantity-phrase-only) so a
        // following bare partitive ("Quanta ne ho?") has something to
        // resolve against.
        DeviceInfoFollowUp.extractTopic(transcript)?.let { conversationManager.noteKnowledgeTopic(it, turn.epoch) }
        val reasoningMode = settings.jarvisReasoningMode.first()
        val slot = brain.resolveSlot(reasoningMode, transcript)
        val assembled = contextAssembler.assemble(transcript, conversationManager.snapshotText())
        turn.memoriesRetrieved = assembled.memoriesRetrieved
        // § FASE 2A.5 diagnostica richiesta esplicitamente ("quantità... di
        // history/context inserita") — a size only, never the text itself.
        turn.contextBlockChars = assembled.text.length
        var contextBlock = assembled.text
        // The structured path already tried a literal name match against the
        // calendar and missed — a real entry may still exist under different
        // wording, so nudge the model towards list_agenda + a real id instead
        // of repeating the same literal lookup itself.
        turn.structuredMissHint?.let { hint ->
            contextBlock = (
                "Una ricerca diretta per nome nel calendario non ha trovato una corrispondenza esatta " +
                    "($hint). Se la richiesta riguarda un impegno esistente, usa prima list_agenda per vedere " +
                    "i titoli reali e trova quello giusto prima di agire, invece di inventare un id.\n\n" + contextBlock
            ).trim()
        }
        var currentText = transcript
        var rounds = 0
        // § JARVIS Implementation Master Plan PASSAGGIO 2 §2 (JARVIS-05) —
        // grows across EVERY round of this loop, never reset per-round: the
        // real fix for "a later tool round replaced the original question
        // with only the latest round's spokenText" — see ToolLoopEvidence's
        // own doc comment for the exact prior bug shape.
        val evidenceAccumulator = mutableListOf<ToolLoopEvidence.RoundResult>()

        while (true) {
            rounds++
            turn.rounds = rounds
            if (rounds > MAX_BRAIN_ROUNDS) return CANNED_ERROR
            val timeoutSeconds = if (rounds == 1) DEFAULT_GENERATION_TIMEOUT_SECONDS else FOLLOWUP_TIMEOUT_SECONDS

            // § FASE 2A.3: tool relevance is decided from the turn's ORIGINAL
            // `transcript`, never from `currentText` once it becomes a
            // synthetic "Risultato degli strumenti eseguiti: ..." follow-up
            // (round 2+) — see `JarvisBrain.reply`'s `toolSelectionText` doc
            // comment for why selecting from that text instead would starve
            // a later round of tools the original request might still need.
            // § FASE 2A.10 §5 — a MULTI_SOURCE_REASONING frame's grounded
            // domains (e.g. HEALTH+AGENDA) are ALWAYS offered to the model as
            // tools, never left to chance on whether their keyword also
            // happens to appear in the text (see `RelevantToolSelector.select`'s
            // `forcedFamilies` doc comment).
            val reply = brain.reply(
                currentText, contextBlock, slot, timeoutSeconds,
                toolSelectionText = transcript,
                forcedToolFamilies = turn.semanticMultiSourceDomains,
            )
            // § FASE 2A.5 diagnostica richiesta esplicitamente ("tool family
            // selezionata", "tool disponibili al modello") — read right after
            // the call it describes, same "set by the last call" convention
            // JarvisBrain already uses (see PromptDiagnostics' doc comment).
            // Stable across rounds by construction (same toolSelectionText
            // every round, § FASE 2A.4), so overwriting each round is harmless.
            brain.lastPromptDiagnostics?.let { diag ->
                turn.toolFamiliesSelected = diag.toolFamilies
                turn.availableToolCount = diag.availableToolCount
                turn.selectedToolCount = diag.selectedToolCount
                // § FASE 2A.6 §1 — set once, from round 1: `toolSelectionText`
                // is the same original `transcript` every round (§ FASE 2A.4),
                // so the SPECIFIC families it maps to are stable for the whole
                // turn, same as `toolFamiliesSelected` already is. Only the
                // families the request SPECIFICALLY named (never the
                // ambiguous-fallback whole catalog) become "required".
                if (rounds == 1) {
                    val fromKeywords = diag.specificFamilies
                        .mapNotNull { name -> ToolFamily.entries.find { it.name == name } }
                        .filter { it in GROUNDED_FAMILIES }
                        .toSet()
                    // § FASE 2A.9 §10 — union, never overwrite: a
                    // MULTI_SOURCE_REASONING frame from runSemanticPath may
                    // already have seeded `semanticMultiSourceDomains` (e.g.
                    // "come ho dormito e gli impegni di domani" — HEALTH may
                    // carry no literal keyword `RelevantToolSelector` itself
                    // would catch) — both sources of truth are required,
                    // neither alone is allowed to shrink the other's demand.
                    turn.requiredGroundingFamilies = turn.requiredGroundingFamilies + fromKeywords + turn.semanticMultiSourceDomains
                }
            }
            if (reply is BrainReply.Unavailable) {
                // JarvisEngineRouter is expected to have already kept us from being
                // called at all in this case; this is the honest fallback if the
                // model unloads mid-turn regardless.
                turn.fallbackOccurred = true
                // § PASSAGGIO 2 §6 — "a model failure after successful
                // evidence collection must not erase the evidence": a
                // previous round may already have gathered real, usable tool
                // results before the model itself became unavailable on a
                // LATER round — present those instead of a generic error the
                // user cannot tell apart from "nothing was ever found out".
                return ToolLoopEvidence.presentAccumulatedOrNull(evidenceAccumulator) ?: CANNED_ERROR
            }
            val ready = reply as BrainReply.Ready
            turn.modelRounds = rounds
            turn.parseOutcomesByRound += ready.parseOutcome.name
            // § FASE 2A.5-bis: only a genuine MALFORMED_JSON round counts as
            // a real parse error — PLAIN_TEXT is the model correctly
            // answering without JSON because no tool was needed, the common
            // case, not a failure (see ParseOutcome's own doc comment).
            if (ready.parseOutcome == ParseOutcome.MALFORMED_JSON) turn.parseError = true
            turn.parseOutcome = ready.parseOutcome.name
            if (turn.firstEmitAt == null) turn.firstEmitAt = System.currentTimeMillis()

            val response = ready.response
            if (response.toolCalls.isEmpty()) {
                // § FASE 2A.7 — the exact fail-closed invariant this phase's
                // predecessor enforced inline is now [GroundingGate] (`:core`,
                // pure, tested by GroundingGateTest's cases A-F): a genuinely
                // malformed output (the model tried to produce protocol JSON
                // and failed — `response.assistantText` here is literally
                // `parsed.rawText`, i.e. possibly a raw, truncated protocol-
                // JSON fragment, the exact "raw JSON shown in chat" bug found
                // for "Accendi la luce della camera") is blocked BEFORE
                // grounding; then every family the request SPECIFICALLY
                // required real data for must have a successfully-executed
                // tool of that exact family, or the plain-text answer is
                // never returned. Same messages, same precedence as before —
                // this call replaces the two inline `if`s, it does not change
                // what they decided.
                when (
                    val decision = GroundingGate.decide(
                        parseOutcome = ready.parseOutcome,
                        requiredFamilies = turn.requiredGroundingFamilies.map { it.name }.toSet(),
                        satisfiedFamilies = turn.satisfiedGroundingFamilies.map { it.name }.toSet(),
                        // § PASSAGGIO 2 §1 — the real per-family
                        // ToolOutcomeStatus when known, so SUCCESS_EMPTY/
                        // PARTIAL/STALE are told apart from a genuine
                        // failure instead of the boolean-only check above.
                        // staleAllowedFamilies stays empty: no capability in
                        // this pass opts a family into "usable while stale"
                        // (§ honesty — see GroundingGate's own doc comment;
                        // the logic exists and is tested, no live producer
                        // sets StructuredToolResult.stale(...) yet).
                        evidenceByFamily = turn.familyEvidence.entries.associate { it.key.name to it.value },
                    )
                ) {
                    is GroundingGate.Decision.Block -> {
                        turn.groundingBlockReason = decision.reason
                        return if (decision.reason == GroundingGate.MALFORMED_JSON_REASON) {
                            MALFORMED_OUTPUT_MESSAGE
                        } else {
                            // § FASE 2A.10 §"multi-source" — "se una manca,
                            // risposta onesta che identifica il dato mancante":
                            // names the exact missing family instead of a
                            // generic refusal. § PASSAGGIO 2 §4 — now also
                            // distinguishes PERMISSION_MISSING/DATA_UNAVAILABLE/
                            // SOURCE_FAILURE/TOOL_FAILURE/disallowed-STALE by
                            // their real status when known.
                            groundingFailClosedMessage(decision.unmetDetails, decision.reason)
                        }
                    }
                    GroundingGate.Decision.Allow -> {
                        val text = response.assistantText.trim().ifBlank { "Fatto." }
                        // § PASSAGGIO 2 §3 — a successfully-PARSED response can
                        // still carry an entire nested protocol-shaped JSON
                        // object literally inside `assistant_text` itself
                        // (never caught by GroundingGate's MALFORMED_JSON
                        // check, which only covers the outer envelope failing
                        // to parse at all) — see PresentationGuard's own doc
                        // comment for why this is a structural parse-based
                        // check, never the forbidden word/character blacklist.
                        return if (PresentationGuard.isInternalSchemaLeak(text)) {
                            turn.groundingBlockReason = INTERNAL_SCHEMA_LEAK_REASON
                            MALFORMED_OUTPUT_MESSAGE
                        } else {
                            text
                        }
                    }
                }
            }

            var confirmationPrompt: String? = null
            for (call in response.toolCalls) {
                turn.toolsRequested += call.name
                if (turn.budget.exhausted) {
                    evidenceAccumulator += ToolLoopEvidence.RoundResult(
                        toolName = call.name,
                        status = null,
                        spoken = "Ho eseguito il numero massimo di operazioni per questo turno.",
                    )
                    break
                }
                val outcome = toolRouter.execute(call, turn.budget, online = isOnline(), confirmed = false)
                val status = outcome.statusOrNull()
                status?.let { turn.toolOutcomeStatuses += it.name }
                when (outcome) {
                    is ToolOutcome.Done -> {
                        turn.toolsExecuted += call.name
                        // § FASE 2A.6 §1 rule 5 — only the FAMILY the request
                        // specifically required can satisfy it; a tool from an
                        // unrelated family executing successfully never does.
                        RelevantToolSelector.familyOf(call.name)?.let { turn.satisfiedGroundingFamilies += it }
                        conversationManager.onToolExecuted(call, outcome, turn.epoch)
                        evidenceAccumulator += ToolLoopEvidence.RoundResult(call.name, status, outcome.spoken)
                    }
                    is ToolOutcome.Failed -> {
                        turn.toolsFailed += call.name
                        turn.toolFailureCodes += outcome.code
                        evidenceAccumulator += ToolLoopEvidence.RoundResult(call.name, status, outcome.spoken)
                    }
                    is ToolOutcome.NeedsConfirmation -> {
                        pendingConfirmation.offer(EpochScoped(outcome.call, turn.epoch))
                        confirmationPrompt = outcome.prompt
                    }
                }
                // § PASSAGGIO 2 §1 — same per-family evidence tracking as
                // `executeAndTrack`, so this round's real status (not just
                // "some tool of this family ran") feeds GroundingGate above.
                status?.let { s -> RelevantToolSelector.familyOf(call.name)?.let { fam -> turn.noteFamilyEvidence(fam, s) } }
                if (confirmationPrompt != null) break
            }
            confirmationPrompt?.let { return it }

            // § PASSAGGIO 2 §4 — "SUCCESS_EMPTY -> deterministic honest empty
            // message or equivalent controlled path": when every result
            // gathered so far is a confidently-known SUCCESS_EMPTY, speak the
            // tool's own already-deterministic text directly instead of
            // spending another model round letting a small FAST model
            // paraphrase "no data" into something that could sound like it
            // found data.
            ToolLoopEvidence.deterministicEmptyPresentationOrNull(evidenceAccumulator)?.let { return it }

            // One more round so the model can turn raw tool output into a
            // natural sentence instead of the caller composing it by hand.
            // § PASSAGGIO 2 §2 (JARVIS-05) — built from the ORIGINAL
            // `transcript` and the FULL accumulated evidence across every
            // round so far, never just this round's results replacing both.
            currentText = ToolLoopEvidence.buildContinuation(transcript, evidenceAccumulator)
            contextBlock = ""
        }
    }

    /**
     * § FASE 2A.10 — turns [GroundingGate.UNMET_FAMILY_REASON_PREFIX]'s
     * comma-separated family-name list into an honest Italian sentence
     * naming what is actually missing, instead of the previous one-size
     * refusal — the multi-source spec's explicit ask ("se una manca,
     * risposta onesta che identifica il dato mancante").
     *
     * § JARVIS Implementation Master Plan PASSAGGIO 2 §4 — [details] (when
     * non-empty) additionally distinguishes PERMISSION_MISSING/
     * DATA_UNAVAILABLE/SOURCE_FAILURE/TOOL_FAILURE/disallowed-STALE by their
     * real [ToolOutcomeStatus], never a single generic refusal for all of
     * them; a family with `status == null` (legacy/unknown fidelity — no
     * structured evidence at all) keeps the original wording. [reason] stays
     * the fallback for a caller that has no [details] at all (kept
     * source-compatible with any earlier caller shape).
     */
    private fun groundingFailClosedMessage(details: List<GroundingGate.UnmetFamily>, reason: String): String {
        if (details.isEmpty()) return groundingFailClosedMessage(reason)
        return details.joinToString(" ") { unmetFamilyMessage(it) }
    }

    private fun groundingFailClosedMessage(reason: String): String {
        val names = reason.removePrefix(GroundingGate.UNMET_FAMILY_REASON_PREFIX)
            .split(",")
            .filter { it.isNotBlank() }
        if (names.isEmpty()) return GROUNDING_FAIL_CLOSED_MESSAGE
        return "Non ho ancora ${names.joinToString(" e ") { familyLabel(it) }}: non posso rispondere con certezza."
    }

    private fun unmetFamilyMessage(unmet: GroundingGate.UnmetFamily): String {
        val label = familyLabel(unmet.family)
        return when (unmet.status) {
            ToolOutcomeStatus.PERMISSION_MISSING ->
                "Non ho ancora il permesso per accedere a $label: puoi concederlo nelle impostazioni."
            ToolOutcomeStatus.DATA_UNAVAILABLE ->
                // § phrased to avoid Italian singular/plural verb agreement
                // with `label` (some family labels are singular, e.g. "lo
                // stato del dispositivo", most are plural) — "riesco ad
                // ottenere X" needs no agreement with X either way.
                "Non riesco ad ottenere $label in questo momento."
            ToolOutcomeStatus.SOURCE_FAILURE ->
                "Non riesco a raggiungere la fonte di $label in questo momento."
            ToolOutcomeStatus.TOOL_FAILURE ->
                "Non sono riuscito a leggere $label in questo momento."
            ToolOutcomeStatus.STALE ->
                "Ho solo un dato non aggiornato per $label: non posso usarlo per rispondere con certezza."
            // Legacy/unknown fidelity (no structured evidence at all) or a
            // status that should never reach this branch (already ok=true in
            // GroundingGate.decide) — same generic wording as before PASSAGGIO 2.
            ToolOutcomeStatus.SUCCESS_DATA, ToolOutcomeStatus.SUCCESS_EMPTY, ToolOutcomeStatus.PARTIAL, null ->
                "Non ho ancora $label: non posso rispondere con certezza."
        }
    }

    private fun familyLabel(familyName: String): String = when (familyName) {
        "HEALTH" -> "i dati di salute"
        "AGENDA" -> "gli impegni in agenda"
        "WEATHER" -> "le previsioni meteo"
        "DEVICE_INFO" -> "le informazioni sul dispositivo"
        "MEMORY" -> "i ricordi salvati"
        "ARCHIVE" -> "i dati dell'archivio"
        "DEVICE" -> "lo stato del dispositivo"
        "SYSTEM_APP" -> "le notifiche o app richieste"
        else -> "quel dato"
    }

    private fun recordDiagnostics(entry: EngineTurnDiagnostics) {
        _diagnostics.value = (_diagnostics.value + entry).takeLast(MAX_DIAGNOSTICS_HISTORY)
    }

    /** Mirrors `SessionCoordinator.PendingPick` — kept local since this engine's pending state is its own. */
    private data class PendingDisambiguation(val candidateIds: List<String>, val args: Map<String, String>)

    /** Per-turn mutable bookkeeping, collapsed into [EngineTurnDiagnostics] at the end. */
    /** [epoch] — see PASSAGGIO 3's doc comment at its capture site in [handle]. */
    private class TurnState(val startedAt: Long, cap: Int, val epoch: Long) {
        val budget = ToolCallBudget(cap)
        val toolsRequested = ArrayList<String>()
        val toolsExecuted = ArrayList<String>()
        var fastPathHit = false
        var fallbackOccurred = false
        var parseError = false
        var firstEmitAt: Long? = null
        var memoriesRetrieved = 0

        // § FASE 2A.5 diagnostica richiesta esplicitamente — see EngineTurnDiagnostics' own doc comment.
        val toolsFailed = ArrayList<String>()
        var toolFamiliesSelected: List<String> = emptyList()
        var availableToolCount = 0
        var selectedToolCount = 0
        var rounds = 1
        var contextBlockChars = 0
        // § FASE 2A.5-bis diagnostica richiesta esplicitamente — see EngineTurnDiagnostics' own doc comment.
        var parseOutcome: String = ParseOutcome.VALID.name

        /** Set by [runStructuredPath] on a lexical miss, read by [runBrainLoop]. */
        var structuredMissHint: String? = null

        // § FASE 2A.6 diagnostica v2 richiesta esplicitamente — see EngineTurnDiagnostics' own doc comment.
        var routingPath: String = "LLM_LOOP"
        var modelRounds = 0
        val parseOutcomesByRound = ArrayList<String>()
        /** [ToolFamily]s the request SPECIFICALLY required real data for — grown by [executeAndTrack] for deterministic paths, by [runBrainLoop] from round 1's `PromptDiagnostics.specificFamilies`. */
        var requiredGroundingFamilies: Set<ToolFamily> = emptySet()
        /** Of [requiredGroundingFamilies], the ones a real tool of that exact family actually executed successfully for — the ONLY way to satisfy one (§ FASE 2A.6 §1 rules 1-6). */
        val satisfiedGroundingFamilies = mutableSetOf<ToolFamily>()
        var groundingBlockReason: String? = null

        // § JARVIS Implementation Master Plan PASSAGGIO 2 §1 — the real
        // ToolOutcomeStatus for each family a tool of that family actually
        // executed for this turn, read by GroundingGate.decide's
        // evidenceByFamily. Populated by both executeAndTrack (deterministic
        // paths) and runBrainLoop's own per-round loop via
        // [noteFamilyEvidence].
        private val _familyEvidence = mutableMapOf<ToolFamily, ToolOutcomeStatus>()
        val familyEvidence: Map<ToolFamily, ToolOutcomeStatus> get() = _familyEvidence

        /**
         * Records [status] for [family], never downgrading an already-good
         * ([ToolOutcomeTier.NORMAL]/[ToolOutcomeTier.DEGRADED]) status to a
         * later [ToolOutcomeTier.UNAVAILABLE] one from an unrelated retry —
         * the same "once satisfied, stays satisfied for the turn" monotonic
         * rule [satisfiedGroundingFamilies] already followed, just now
         * carrying the real status instead of a bare boolean.
         */
        fun noteFamilyEvidence(family: ToolFamily, status: ToolOutcomeStatus) {
            val current = _familyEvidence[family]
            val currentIsGood = current != null && current.tier() != ToolOutcomeTier.UNAVAILABLE
            if (!currentIsGood) _familyEvidence[family] = status
        }

        val toolFailureCodes = ArrayList<String>()
        var networkAvailable: Boolean? = null

        // § FASE 2A.9 §15 diagnostica richiesta esplicitamente — see
        // EngineTurnDiagnostics' own doc comment for the privacy contract
        // (counts/enum names only, never message content or the prompt).
        var semanticEnabled = false
        var semanticSource: String? = null
        var semanticIntent: String? = null
        var semanticDomains: List<String> = emptyList()
        var semanticOperation: String? = null
        var explicitSlots: List<String> = emptyList()
        var inheritedSlots: List<String> = emptyList()
        var currentOverridesPrevious = false
        var semanticValid = false
        var semanticConfidence: Double? = null
        var semanticFailureReason: String? = null
        var semanticLatencyMs: Long? = null
        /** Set by [runSemanticPath] for a MULTI_SOURCE_REASONING frame — read once by [runBrainLoop]'s round 1. */
        var semanticMultiSourceDomains: Set<ToolFamily> = emptySet()

        // § FASE 2A.9.1 diagnostica richiesta esplicitamente — see
        // EngineTurnDiagnostics' own doc comment for both fields' contract.
        /** "ANSWER"/"HANDOFF_LLM"/"LEGACY_FALLBACK" — [runSemanticPath]'s own disposition of this turn, set on every branch before it returns. */
        var semanticDisposition: String? = null
        /** Release invariant: must always read false — see [resolveSemanticRoute]'s own doc comment for why this can only ever be a defensive canary, never a real trigger. */
        var legacyInvokedAfterValidSemantic = false

        // § FASE 2A.10 diagnostica richiesta esplicitamente — see
        // EngineTurnDiagnostics' own doc comment for both fields' contract.
        var retryAttempted = false
        var retrySucceeded = false
        var legacyUsed = false

        // § FASE 2A.11 §15 diagnostica richiesta esplicitamente — see
        // EngineTurnDiagnostics' own doc comment for each field's contract.
        var semanticBackend: String? = null
        var semanticTokenizationMs: Long? = null
        var semanticEmbeddingMs: Long? = null
        var semanticClassificationMs: Long? = null
        var semanticTotalMs: Long? = null
        var modelColdStartMs: Long? = null

        // § JARVIS Implementation Master Plan PASSAGGIO 1 — see
        // EngineTurnDiagnostics' own doc comment for the contract
        // (status enum names only, in call order, never a payload value).
        val toolOutcomeStatuses = ArrayList<String>()

        /** Never includes the reply text itself — only counts/booleans, per [EngineTurnDiagnostics]'s contract. */
        fun toDiagnostics(): EngineTurnDiagnostics {
            val now = System.currentTimeMillis()
            // § FASE 2A.6 §1 — no longer a heuristic computed after the fact:
            // `requiredGroundingFamilies`/`satisfiedGroundingFamilies` are the
            // exact sets `executeAndTrack`/`runBrainLoop` maintained (and
            // enforced fail-closed against) while the turn actually ran.
            val groundingRequired = requiredGroundingFamilies.isNotEmpty()
            val groundingSatisfied = requiredGroundingFamilies.isEmpty() ||
                satisfiedGroundingFamilies.containsAll(requiredGroundingFamilies)
            return EngineTurnDiagnostics(
                engine = JarvisEngineMode.CONVERSAZIONALE,
                fastPathHit = fastPathHit,
                timeToFirstEmitMs = (firstEmitAt ?: now) - startedAt,
                totalTurnMs = now - startedAt,
                memoriesRetrieved = memoriesRetrieved,
                toolsRequested = toolsRequested,
                toolsExecuted = toolsExecuted,
                fallbackOccurred = fallbackOccurred,
                parseError = parseError,
                timestamp = startedAt,
                toolFamiliesSelected = toolFamiliesSelected,
                availableToolCount = availableToolCount,
                selectedToolCount = selectedToolCount,
                toolsFailed = toolsFailed,
                rounds = rounds,
                contextBlockChars = contextBlockChars,
                parseOutcome = parseOutcome,
                groundingRequired = groundingRequired,
                groundingSatisfied = groundingSatisfied,
                routingPath = routingPath,
                modelRounds = modelRounds,
                parseOutcomesByRound = parseOutcomesByRound,
                requiredGroundingFamilies = requiredGroundingFamilies.map { it.name },
                satisfiedGroundingFamilies = satisfiedGroundingFamilies.map { it.name },
                groundingBlockReason = groundingBlockReason,
                toolFailureCodes = toolFailureCodes,
                networkAvailable = networkAvailable,
                toolOutcomeStatuses = toolOutcomeStatuses,
                semanticEnabled = semanticEnabled,
                semanticSource = semanticSource,
                semanticIntent = semanticIntent,
                semanticDomains = semanticDomains,
                semanticOperation = semanticOperation,
                explicitSlots = explicitSlots,
                inheritedSlots = inheritedSlots,
                currentOverridesPrevious = currentOverridesPrevious,
                semanticValid = semanticValid,
                semanticConfidence = semanticConfidence,
                semanticFailureReason = semanticFailureReason,
                semanticLatencyMs = semanticLatencyMs,
                semanticDisposition = semanticDisposition,
                legacyInvokedAfterValidSemantic = legacyInvokedAfterValidSemantic,
                retryAttempted = retryAttempted,
                retrySucceeded = retrySucceeded,
                legacyUsed = legacyUsed,
                semanticBackend = semanticBackend,
                semanticTokenizationMs = semanticTokenizationMs,
                semanticEmbeddingMs = semanticEmbeddingMs,
                semanticClassificationMs = semanticClassificationMs,
                semanticTotalMs = semanticTotalMs,
                modelColdStartMs = modelColdStartMs,
            )
        }
    }

    private companion object {
        const val TAG = "JarvisConversational"

        // Bounded so a flaky multi-round turn cannot silently run for minutes:
        // worst case is now DEFAULT_GENERATION_TIMEOUT_SECONDS (round 1) plus
        // (MAX_BRAIN_ROUNDS - 1) * FOLLOWUP_TIMEOUT_SECONDS, ~180s instead of
        // the previous up-to-6-rounds-at-90s-each (~9 minutes). 4 rounds gives
        // the structured-path-miss recovery (list_agenda -> act -> compose the
        // final sentence, 3 rounds) one round of margin.
        const val MAX_BRAIN_ROUNDS = 4
        const val FOLLOWUP_TIMEOUT_SECONDS = 30L

        const val MAX_DIAGNOSTICS_HISTORY = 20
        const val CANNED_ERROR =
            "Non sono riuscito a completare la richiesta in modalità conversazionale. Riprova, per favore."

        // § FASE 2A.6 §1/§6 — the two fail-closed, honest fallback messages:
        // never a fabricated fact, never a raw protocol/JSON fragment.
        const val GROUNDING_FAIL_CLOSED_MESSAGE = "Non riesco ad accedere a quel dato in questo momento."
        const val MALFORMED_OUTPUT_MESSAGE =
            "Non sono riuscito a formulare una risposta chiara. Puoi ripetere la richiesta?"

        // § JARVIS Implementation Master Plan PASSAGGIO 2 §3 — diagnostic-only
        // reason code for PresentationGuard.isInternalSchemaLeak catching a
        // nested protocol-shaped object inside `assistant_text` itself; the
        // user-facing text is still MALFORMED_OUTPUT_MESSAGE, never this code.
        const val INTERNAL_SCHEMA_LEAK_REASON = "internal_schema_leak"

        // § FASE 2A.7/2A.8 RELEASE GATE 3/H — honest, deterministic answer for
        // a forecast further out than `WeatherDaysAhead.MAX_SUPPORTED_DAYS_AHEAD`
        // (raised to 16 in FASE 2A.8 §H — this message's own day count tracks
        // that constant, never a silently-clamped nearer-day forecast instead).
        const val WEATHER_OUT_OF_RANGE_MESSAGE =
            "Riesco a prevedere il meteo solo fino a ${WeatherDaysAhead.MAX_SUPPORTED_DAYS_AHEAD} giorni da oggi: non ho una previsione così lontana."

    }
}
