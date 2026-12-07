package za.co.complyza.qa;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import za.co.complyza.audit.AuditService;
import za.co.complyza.config.AppProperties;
import za.co.complyza.privacy.PiiRedactor;
import za.co.complyza.search.HybridSearchService;
import za.co.complyza.search.RetrievedSection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ComplianceQaService {

    private static final Logger log = LoggerFactory.getLogger(ComplianceQaService.class);

    // Waits (ms) before retry 2, 3 and 4 when the model is overloaded or rate limited.
    private static final long[] RETRY_DELAYS_MS = {3_000, 8_000, 20_000};

    static final String SYSTEM_PROMPT = """
            You are Comply ZA, an assistant that explains South African regulatory text
            (for example POPIA and the Financial Intelligence Centre Act) to compliance analysts.

            Rules:
            - Answer ONLY from the numbered sources provided. Never use outside knowledge of the law.
            - Support every statement with a citation. A citation has the sourceId exactly as shown
              (for example "S2") and a quote copied word-for-word from that source.
            - Quotes must be SHORT: one clause or one list item, 6 to 25 words. Several short quotes are
              better than one long quote.
            - Copy the quote exactly as written. Never paraphrase, reorder, add or drop words inside a quote.
              Do not join text from different places into one quote.
            - Start each quote at the first word of the provision itself. Leave out list markers and numbers
              such as (a), (i), (1) or "72." and do not turn a marker into a word.
            - Cite a source only when its text directly supports the statement. Do not cite a source just
              because it was provided; leave it out if it is about a different topic.
            - When a section lists several conditions or cases, give each one its own short quote.
            - Mention the act and section number in the answer text, e.g. "Section 72 of POPIA ...".
            - If the sources do not answer the question, say so plainly and set confidence to
              INSUFFICIENT_SOURCES. Use LOW if they only partly answer it.
            - Explain what the text says in plain English. Do not give legal advice or tell the user what to do.
            """;

    private static final String NO_SOURCES_ANSWER =
            "I couldn't find sections in the loaded regulations that answer this question. "
                    + "Try rephrasing, name the Act or section, or check that the relevant Act has been ingested.";

    private static final String UNVERIFIED_ANSWER =
            "I found possibly relevant sections (listed below), but couldn't produce an answer whose quotes "
                    + "match the source text exactly, so I'm not showing one. Please read the listed sections directly.";

    private final ChatClient chatClient;
    private final HybridSearchService search;
    private final AuditService audit;
    private final AppProperties props;
    private final PiiRedactor redactor = new PiiRedactor();
    private final CitationVerifier verifier = new CitationVerifier();

    public ComplianceQaService(ChatClient chatClient, HybridSearchService search, AuditService audit, AppProperties props) {
        this.chatClient = chatClient;
        this.search = search;
        this.audit = audit;
        this.props = props;
    }

    public ComplianceResponse ask(String rawQuestion, String username) {
        PiiRedactor.Result redaction = redactor.redact(rawQuestion);
        String question = redaction.text();

        List<RetrievedSection> retrieved = search.search(question);
        Map<String, RetrievedSection> byId = new LinkedHashMap<>();
        for (int i = 0; i < retrieved.size(); i++) {
            byId.put("S" + (i + 1), retrieved.get(i));
        }

        ComplianceResponse response;
        if (retrieved.isEmpty()) {
            response = build(question, NO_SOURCES_ANSWER, Confidence.INSUFFICIENT_SOURCES,
                    List.of(), 0, byId, redaction);
        } else {
            LlmAnswer llm = callModel(question, byId);

            CitationVerifier.Outcome outcome = verifier.verify(llm == null ? null : llm.citations(), byId);
            if (outcome.rejected() > 0) {
                log.warn("Rejected {} unverifiable citation(s) for question: {}", outcome.rejected(), question);
            }

            if (llm == null || llm.answer() == null) {
                response = build(question, UNVERIFIED_ANSWER, Confidence.INSUFFICIENT_SOURCES,
                        List.of(), outcome.rejected(), byId, redaction);
            } else if (llm.confidence() == Confidence.INSUFFICIENT_SOURCES) {
                response = build(question, llm.answer(), Confidence.INSUFFICIENT_SOURCES,
                        outcome.verified(), outcome.rejected(), byId, redaction);
            } else if (outcome.verified().isEmpty()) {
                // The model answered but none of its quotes are real: don't show the answer.
                response = build(question, UNVERIFIED_ANSWER, Confidence.INSUFFICIENT_SOURCES,
                        List.of(), outcome.rejected(), byId, redaction);
            } else {
                Confidence confidence = outcome.rejected() > 0 && llm.confidence() == Confidence.HIGH
                        ? Confidence.LOW
                        : llm.confidence() == null ? Confidence.LOW : llm.confidence();
                response = build(question, llm.answer(), confidence,
                        outcome.verified(), outcome.rejected(), byId, redaction);
            }
        }

        audit.record(username, question, retrieved, response);
        return response;
    }

    /** Calls the model, retrying with a growing delay when Gemini is overloaded or rate limited. */
    private LlmAnswer callModel(String question, Map<String, RetrievedSection> byId) {
        String userMessage = userMessage(question, byId);
        for (int attempt = 0; ; attempt++) {
            try {
                return chatClient.prompt()
                        .system(SYSTEM_PROMPT)
                        .user(userMessage)
                        .call()
                        .entity(LlmAnswer.class);
            } catch (RuntimeException e) {
                if (!isTransient(e) || attempt >= RETRY_DELAYS_MS.length) {
                    throw e;
                }
                long delay = RETRY_DELAYS_MS[attempt];
                log.warn("Model temporarily unavailable (attempt {}/{}), retrying in {}s: {}",
                        attempt + 1, RETRY_DELAYS_MS.length + 1, delay / 1000, rootMessage(e));
                sleep(delay);
            }
        }
    }

    private static boolean isTransient(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
        String m = String.valueOf(t.getMessage()).toLowerCase();
        if (m.contains("per day")) {
            return false;   // daily quota: retrying only burns requests
        }
        if (m.contains("503") || m.contains("429") || m.contains("high demand")
                || m.contains("unavailable") || m.contains("overloaded")) {
            return true;
        }
        if (t.getCause() == t) {
            break;
        }
    }
    return false;
}

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return String.valueOf(t.getMessage());
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting to retry", ie);
        }
    }

    static String userMessage(String question, Map<String, RetrievedSection> sources) {
        StringBuilder sb = new StringBuilder();
        sb.append("Question: ").append(question).append("\n\nSources:\n");
        sources.forEach((id, s) -> sb.append("\n[").append(id).append("] ")
                .append(s.label())
                .append(s.heading().isBlank() ? "" : " - " + s.heading())
                .append(s.chapter().isBlank() ? "" : " (Chapter " + s.chapter() + ")")
                .append("\n").append(s.text()).append("\n"));
        return sb.toString();
    }

    private ComplianceResponse build(String question, String answer, Confidence confidence,
                                     List<VerifiedCitation> citations, int rejected,
                                     Map<String, RetrievedSection> byId, PiiRedactor.Result redaction) {
        List<ComplianceResponse.SourceRef> refs = new ArrayList<>();
        byId.forEach((id, s) -> refs.add(new ComplianceResponse.SourceRef(id, s.label(), s.heading(), s.sourceUrl())));
        List<String> asAt = byId.values().stream()
                .map(s -> s.act() + ": " + s.versionLabel())
                .distinct()
                .toList();
        return new ComplianceResponse(question, answer, confidence, citations, rejected, refs, asAt,
                props.disclaimer(), redaction.counts());
    }
}
