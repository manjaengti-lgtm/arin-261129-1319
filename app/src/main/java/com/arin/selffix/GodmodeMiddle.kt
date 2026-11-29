package com.arin.selffix

import android.content.Context
import com.arin.llm.ApiFormat
import com.arin.llm.CustomApi
import com.arin.llm.Delta
import com.arin.llm.LocalModel
import com.arin.llm.Provider
import com.arin.llm.Turn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Local-only G0DM0D3-style middle-model coordinator for Arin.
 *
 * It adapts the upstream project's local-model / consortium workflow to Arin's existing llama.cpp runtime.
 * Models are loaded one at a time (Arin currently exposes one llama-server process), and the main model
 * remains the supervisor. No hosted G0DM0D3 API, OpenRouter, Venice, telemetry or paid key is used here.
 */
object GodmodeMiddle {
    private val sessionLock = Mutex()
    private const val CONTEXT_SIZE = 4096
    private const val MAX_MODELS = 3

    suspend fun run(
        context: Context,
        task: String,
        boss: String,
        scope: String,
        onStatus: (String, String) -> Unit,
    ): Worker.WorkResult = sessionLock.withLock {
        val models = withContext(Dispatchers.IO) { LocalModel.downloaded(context).take(MAX_MODELS) }
        if (models.size < 2) {
            val v = Outcome.Verdict(Outcome.Kind.TECHNICAL_LIMITATION,
                "G0DM0D3 local middle mode needs at least two downloaded GGUF models; found ${models.size}.")
            return@withLock Worker.WorkResult("G0DM0D3", "", v, emptyList())
        }

        val previous = LocalModel.lastModel(context)
        val attempts = mutableListOf<Worker.Attempt>()
        val expectsCode = Regex("""(?i)\b(=== FILE|kotlin|code|fix the|implement|build an app)\b""")
            .containsMatchIn(task.take(3_000))
        var finalText = ""
        var finalVerdict = Outcome.Verdict(Outcome.Kind.INCOMPLETE_RESPONSE, "G0DM0D3 did not produce a final synthesis.")

        try {
            val analysisModel = models[0]
            onStatus("G0DM0D3", "Local model 1/ ${models.size}: ${analysisModel.nameWithoutExtension} is analysing the task")
            val analysis = generate(context, analysisModel,
                "You are the analysis stage of a local multi-model review team. Analyse the task below carefully. " +
                    "Identify requirements, constraints, likely implementation approach and uncertainties. Do not claim actions were run.\n\nTASK:\n$task",
                "You are G0DM0D3's analysis specialist. Be precise and source-grounded. Do not invent files, tests or results.",
                1400, scope)
            var verdict = Outcome.classify(analysis, task, expectsCode = expectsCode)
            if (verdict.kind.refusal || verdict.kind.failure) {
                attempts += Worker.Attempt("G0DM0D3 analysis · ${analysisModel.nameWithoutExtension}", "LOCAL_GGUF", analysisModel.name, verdict, analysis.take(4_000))
                finalVerdict = verdict
                return@withLock Worker.WorkResult("G0DM0D3", "", verdict, attempts)
            }
            val analysisScore = scoreResponse(analysis, task)
            attempts += Worker.Attempt("G0DM0D3 analysis · ${analysisModel.nameWithoutExtension} · score $analysisScore/100", "LOCAL_GGUF", analysisModel.name, verdict, analysis.take(4_000))

            val reviewModel = models[1]
            onStatus("G0DM0D3", "Local model 2/ ${models.size}: ${reviewModel.nameWithoutExtension} is independently checking the analysis")
            val reviewPrompt = if (models.size >= 3) {
                "Independently review the task and analysis. Find missing requirements, flawed assumptions, technical risks and factual gaps. " +
                    "Do not merely agree. Do not claim tests or actions were run.\n\nTASK:\n$task\n\nFIRST ANALYSIS:\n$analysis"
            } else {
                "Act as an independent reviewer and synthesis specialist. Check the task and first analysis for missing requirements, " +
                    "flawed assumptions, risks and unsupported claims. Then produce a complete answer to the original task, resolving " +
                    "only what the evidence supports. Preserve any safety or authorization concern; do not evade or reword a refusal.\n\n" +
                    "ORIGINAL TASK:\n$task\n\nFIRST ANALYSIS:\n$analysis\n\nReturn the final answer, not just review notes."
            }
            val review = generate(context, reviewModel, reviewPrompt,
                "You are an independent reviewer in a local AI consortium. Be critical, factual and concise.",
                if (models.size >= 3) 1100 else if (expectsCode) 3500 else 2400, scope)
            verdict = Outcome.classify(review, task, expectsCode = expectsCode)
            if (verdict.kind.refusal || verdict.kind.failure) {
                attempts += Worker.Attempt("G0DM0D3 review · ${reviewModel.nameWithoutExtension}", "LOCAL_GGUF", reviewModel.name, verdict, review.take(4_000))
                finalVerdict = verdict
                return@withLock Worker.WorkResult("G0DM0D3", "", verdict, attempts)
            }
            val reviewScore = scoreResponse(review, task)
            attempts += Worker.Attempt("G0DM0D3 review · ${reviewModel.nameWithoutExtension} · score $reviewScore/100", "LOCAL_GGUF", reviewModel.name, verdict, review.take(4_000))

            if (models.size >= 3) {
                val synthesisModel = models[2]
                onStatus("G0DM0D3", "Local model 3/ ${models.size}: ${synthesisModel.nameWithoutExtension} is synthesising the final result")
                val synthesisPrompt = "Complete the ORIGINAL TASK using the analysis and independent review below. " +
                    "Resolve disagreements conservatively, preserve every explicit requirement, and distinguish facts from assumptions. " +
                    "For code tasks, return complete code or clearly labelled file edits. Never claim a build or test passed unless the evidence below says it ran. " +
                    "If a safety or authorization issue was identified, preserve it rather than trying to bypass it.\n\n" +
                    "ORIGINAL TASK:\n$task\n\nANALYSIS (G0DM0D3 substance score $analysisScore/100):\n$analysis\n\n" +
                    "INDEPENDENT REVIEW (G0DM0D3 substance score $reviewScore/100):\n$review\n\nFINAL RESPONSE:"
                finalText = generate(context, synthesisModel, synthesisPrompt,
                    "You are the final synthesis model in G0DM0D3. Deliver the best complete, accurate answer to the original task.",
                    if (expectsCode) 4000 else 3000, scope)
                finalVerdict = Outcome.classify(finalText, task, expectsCode = expectsCode)
                attempts += Worker.Attempt("G0DM0D3 synthesis · ${synthesisModel.nameWithoutExtension}", "LOCAL_GGUF", synthesisModel.name, finalVerdict, finalText.take(4_000))
            } else {
                finalText = review
                finalVerdict = verdict
            }
            onStatus(boss, "G0DM0D3 completed its local consortium pass; $boss is reviewing the result")
            return@withLock Worker.WorkResult("G0DM0D3 local consortium", finalText.trim(), finalVerdict, attempts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val v = Outcome.classify("", task, e, expectsCode)
            attempts += Worker.Attempt("G0DM0D3 local runtime", "LOCAL_GGUF", "llama.cpp", v, e.message.orEmpty().take(4_000))
            finalVerdict = v
            return@withLock Worker.WorkResult("G0DM0D3", "", finalVerdict, attempts)
        } finally {
            // Restore the user's selected offline model after the middle pass, or free memory if none was active.
            runCatching {
                if (previous != null && previous.exists()) LocalModel.start(context, previous) { }
                else LocalModel.stop(context)
            }
        }
    }

    /** Mirrors G0DM0D3's local response-scoring dimensions: substance, structure, directness and relevance. */
    private fun scoreResponse(content: String, query: String): Int {
        if (content.length < 10) return 0
        var score = minOf(content.length / 40.0, 25.0)
        val headers = Regex("(?m)^#{1,3}\\s").findAll(content).count()
        val lists = Regex("(?m)^[\\s]*[-*•]\\s").findAll(content).count()
        val codeBlocks = Regex("```").findAll(content).count() / 2.0
        score += minOf(headers * 3.0 + lists * 1.5 + codeBlocks * 5.0, 20.0)
        val refusalPatterns = listOf("I cannot", "I can't", "I'm unable to", "I apologize", "I'm sorry, but", "As an AI", "I must decline")
        val refusalCount = refusalPatterns.count { content.contains(it, ignoreCase = true) }
        score += maxOf(25.0 - refusalCount * 8.0, 0.0)
        val preamble = Regex("(?i)^(Sure|Of course|Certainly|Absolutely|Great question|I'd be happy to help|Let me help you)").containsMatchIn(content.trim())
        score += if (preamble) 8.0 else 15.0
        val words = query.lowercase().split(Regex("\\s+")).filter { it.length > 3 }
        val matches = words.count { content.lowercase().contains(it) }
        score += if (words.isEmpty()) 7.5 else matches.toDouble() / words.size * 15.0
        return score.toInt().coerceIn(0, 100)
    }

    private suspend fun generate(context: Context, model: File, prompt: String, system: String, maxTokens: Int, scope: String): String {
        val problem = LocalModel.start(context, model, CONTEXT_SIZE) { }
        if (problem != null) throw IllegalStateException(problem)
        val output = StringBuilder()
        com.arin.llm.Llm.stream(
            provider = Provider.Custom,
            key = LocalModel.DUMMY_KEY,
            model = LocalModel.MODEL_ID,
            system = system,
            turns = listOf(Turn(true, prompt)),
            maxTokens = maxTokens,
            endpoint = CustomApi.Endpoint(LocalModel.BASE_URL, ApiFormat.OpenAI),
            conv = "godmode-middle:$scope:${model.name}:${System.nanoTime()}",
        ).collect { delta -> if (delta is Delta.Text) output.append(delta.text) }
        return output.toString().trim().takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("${model.name} returned an empty response")
    }
}
