package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.qa.VideoQaService.Answer;
import com.vibeteaching.qa.VideoQaService.Item;
import com.vibeteaching.qa.VideoQaService.SearchContext;
import com.vibeteaching.qa.VideoQaService.Source;
import com.vibeteaching.qa.VideoQaService.Status;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = {"app.upload.enabled", "app.qa.enabled"}, havingValue = "true")
public class VideoAgentLoop {
    private static final int MAX_SUBQUESTIONS = 3;
    private final VideoQaService qa;
    private final QaModelClient model;

    public VideoAgentLoop(VideoQaService qa, QaModelClient model) {
        this.qa = qa;
        this.model = model;
    }

    public AgentAnswer ask(long assetId, String input) {
        String question = VideoQaService.validateQuestion(assetId, input);
        AgentTrace.event("question", Map.of("assetId", assetId, "questionLength", question.length()));
        AgentTrace.debugText("question", List.of(question));
        SearchContext context = AgentTrace.step("prepare", () -> qa.prepare(assetId));
        if (context.empty()) {
            AgentTrace.plannedQuestions(List.of(question));
            AgentTrace.event("noEvidence", Map.of("reason", "NO_USABLE_WINDOWS"));
            AgentTrace.event("subquestionResult", Map.of("subquestionIndex", 1,
                    "status", Status.INSUFFICIENT_EVIDENCE, "supplement", Supplement.NOT_NEEDED, "citationIds", List.of()));
            return result(context, List.of(new SubAnswer(question, Status.INSUFFICIENT_EVIDENCE, Supplement.NOT_NEEDED, List.of())));
        }

        // 完成所有首轮审查后，只为仍有缺口的子问题补查一次。
        List<Review> firstRound = new ArrayList<>();
        List<String> questions = AgentTrace.step("planner", () -> {
            List<String> planned = plan(model.plan(question));
            AgentTrace.plannedQuestions(planned);
            AgentTrace.event("planned", Map.of("subquestionCount", planned.size()));
            AgentTrace.debugText("subquestions", planned);
            return planned;
        });
        for (String subquestion : questions) {
            firstRound.add(AgentTrace.subquestion(firstRound.size() + 1, 1, () -> {
                List<Source> sources = AgentTrace.step("retrieve", () -> qa.retrieve(context, subquestion, false));
                return executeAndReview(context, question, subquestion, sources);
            }));
        }
        List<SubAnswer> answers = new ArrayList<>();
        for (Review first : firstRound) {
            SubAnswer answer = first.answer().status() == Status.ANSWERED
                    ? subAnswer(first, Supplement.NOT_NEEDED)
                    : AgentTrace.subquestion(answers.size() + 1, 2, () -> supplement(context, question, first));
            answers.add(answer);
            AgentTrace.detail("subquestionResult", () -> Map.of("subquestionIndex", answers.size(),
                    "status", answer.status(), "supplement", answer.supplement(), "citationIds", citationIds(answer.items())));
        }
        return result(context, List.copyOf(answers));
    }

    private Review executeAndReview(SearchContext context, String originalQuestion, String question, List<Source> sources) {
        AgentTrace.detail("executorInput", () -> Map.of("sourceIds", sources.stream().map(Source::id).toList()));
        JsonNode rawDraft = AgentTrace.step("executor", () -> model.answer(question, sources));
        Answer draft = AgentTrace.step("validateDraft", () -> VideoQaService.validateAnswer(context.task(), sources, rawDraft));
        AgentTrace.detail("draft", () -> Map.of("status", draft.status(), "citationIds", citationIds(draft.items())));
        AgentTrace.debugText("draftStatements", () -> draft.items().stream().map(Item::text).toList());
        JsonNode verdict = AgentTrace.step("critic", () -> model.review(originalQuestion, question, draft, sources));
        Answer reviewed = AgentTrace.step("validateReview", () -> VideoQaService.validateAnswer(context.task(), sources, verdict));
        String nextQuery = verdict.path("nextQuery").isTextual() ? verdict.path("nextQuery").textValue().strip() : "";
        boolean fallback = nextQuery.isBlank() || nextQuery.length() > VideoQaService.MAX_QUESTION_LENGTH;
        if (fallback) nextQuery = question;
        AgentTrace.detail("reviewed", () -> Map.of("draftStatus", draft.status(), "reviewStatus", reviewed.status(),
                "citationIds", citationIds(reviewed.items()), "usedOriginalSubquestion", fallback));
        AgentTrace.debugText("reviewedStatements", () -> reviewed.items().stream().map(Item::text).toList());
        if (reviewed.status() != Status.ANSWERED) AgentTrace.debugText("nextQuery", List.of(nextQuery));
        return new Review(question, sources, reviewed, nextQuery);
    }

    private static List<String> citationIds(List<Item> items) {
        return items.stream().flatMap(item -> item.citations().stream()).map(Source::id).distinct().toList();
    }

    private SubAnswer supplement(SearchContext context, String originalQuestion, Review first) {
        try {
            List<Source> additional = AgentTrace.step("retrieve", () -> qa.retrieve(context, first.nextQuery(), true));
            var combined = new LinkedHashMap<String, Source>();
            additional.forEach(source -> combined.put(source.id(), source));
            first.sources().forEach(source -> combined.putIfAbsent(source.id(), source));
            Review verified = executeAndReview(context, originalQuestion, first.question(), List.copyOf(combined.values()));
            return subAnswer(verified, Supplement.COMPLETED);
        } catch (QaException failure) {
            AgentTrace.event("fallback", Map.of("errorCode", failure.code(), "returnedFirstRound", true));
            // 补证调用失败时，保留首轮已核对的结论并向页面报告本次失败。
            return subAnswer(first, Supplement.FAILED);
        }
    }

    private static List<String> plan(JsonNode reply) {
        JsonNode questions = reply == null ? null : reply.path("questions");
        if (questions == null || !questions.isArray() || questions.isEmpty() || questions.size() > MAX_SUBQUESTIONS) {
            throw QaException.invalidModelOutput();
        }
        var distinct = new LinkedHashSet<String>();
        for (JsonNode question : questions) {
            if (!question.isTextual() || question.textValue().isBlank()
                    || question.textValue().length() > VideoQaService.MAX_QUESTION_LENGTH
                    || !distinct.add(question.textValue().strip())) throw QaException.invalidModelOutput();
        }
        return List.copyOf(distinct);
    }

    private static SubAnswer subAnswer(Review review, Supplement supplement) {
        return new SubAnswer(review.question(), review.answer().status(), supplement, review.answer().items());
    }

    private static AgentAnswer result(SearchContext context, List<SubAnswer> answers) {
        var task = context.task();
        return new AgentAnswer(task.assetId(), task.taskId(), task.status() == TaskStatus.PARTIAL, answers, AgentTrace.summary());
    }

    enum Supplement { NOT_NEEDED, COMPLETED, FAILED }
    public record SubAnswer(String question, Status status, Supplement supplement, List<Item> items) { }
    public record AgentAnswer(long assetId, String parseTaskId, boolean parsePartial, List<SubAnswer> subquestions,
                              AgentDiagnostics.Summary diagnostics) { }
    private record Review(String question, List<Source> sources, Answer answer, String nextQuery) { }
}
