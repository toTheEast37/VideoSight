package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.vibeteaching.parsing.ParseException;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.qa.VideoQaService.Answer;
import com.vibeteaching.qa.VideoQaService.Item;
import com.vibeteaching.qa.VideoQaService.Retrieval;
import com.vibeteaching.qa.VideoQaService.SearchContext;
import com.vibeteaching.qa.VideoQaService.Source;
import com.vibeteaching.qa.VideoQaService.Status;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = {"app.upload.enabled", "app.qa.enabled"}, havingValue = "true")
public class VideoAgentLoop {
    static final int MAX_SUBQUESTIONS = 3;
    private final VideoQaService qa;
    private final QaModelClient model;
    private final PartSummaryService summaries;

    public VideoAgentLoop(VideoQaService qa, QaModelClient model, PartSummaryService summaries) {
        this.qa = qa;
        this.model = model;
        this.summaries = summaries;
    }

    public Progress progress(long assetId) {
        return summaries.progress(assetId);
    }

    public GeneralExplanation explain(String input) {
        String question = VideoQaService.validateQuestionText(input);
        return new GeneralExplanation("GENERAL_KNOWLEDGE",
                AgentTrace.step("generalExplanation", () -> model.generalExplanation(question)));
    }

    public AgentAnswer ask(long assetId, String input) {
        String question = VideoQaService.validateQuestion(assetId, input);
        AgentTrace.event("question", Map.of("assetId", assetId, "questionLength", question.length()));
        AgentTrace.debugText("question", List.of(question));
        var tasks = AgentTrace.step("planner", () -> {
            var plan = PlannedTask.parse(model.plan(question));
            List<String> planned = plan.stream().map(PlannedTask::question).toList();
            AgentTrace.plannedQuestions(planned);
            AgentTrace.event("planned", Map.of("subquestionCount", planned.size(),
                    "routes", plan.stream().map(task -> task.type() + "/" + task.scope()).toList()));
            AgentTrace.debugText("subquestions", planned);
            return plan;
        });
        boolean video = tasks.stream().anyMatch(task -> task.type() != PlannedTask.Type.CHAT);
        SearchContext prepared = null;
        RuntimeException preparationFailure = null;
        if (video) {
            try {
                prepared = AgentTrace.step("prepare", () -> qa.prepare(assetId));
            } catch (QaException | ParseException | DataAccessException failure) {
                if (tasks.stream().noneMatch(task -> task.type() == PlannedTask.Type.CHAT)) throw failure;
                preparationFailure = failure;
            }
        }
        SearchContext context = prepared;
        if (context != null && context.empty()) AgentTrace.event("noEvidence", Map.of("reason", "NO_USABLE_WINDOWS"));
        boolean mixed = tasks.stream().map(PlannedTask::type).distinct().count() > 1;
        List<SubAnswer> answers = new ArrayList<>();
        Map<Integer, Review> pending = new LinkedHashMap<>();
        PartSummaryService.Material material = null;
        RuntimeException partFailure = null;
        RuntimeException firstFailure = null;
        for (var task : tasks) {
            int index = answers.size() + 1;
            try {
                if (task.type() == PlannedTask.Type.CHAT) {
                    answers.add(AgentTrace.subquestion(index, 1, () -> chat(task)));
                } else if (preparationFailure != null) {
                    throw preparationFailure;
                } else if (context.empty()) {
                    answers.add(new SubAnswer(task, Status.INSUFFICIENT_EVIDENCE, List.of(), "视频没有可用的识别原文"));
                } else if (task.type() == PlannedTask.Type.VIDEO_SUMMARY) {
                    if (partFailure != null) throw partFailure;
                    if (material == null) {
                        material = AgentTrace.subquestion(index, 1, () -> AgentTrace.step("partPreparation",
                                () -> summaries.prepare(assetId, context.task().taskId(), context)));
                    }
                    var inputMaterial = material;
                    var summary = AgentTrace.subquestion(index, 1, () -> summaries.summarize(task, inputMaterial));
                    answers.add(new SubAnswer(task, summary.status(), summary.items(), summary.message()));
                } else {
                    Review first = AgentTrace.subquestion(index, 1, () -> {
                        List<Source> sources = AgentTrace.step("retrieve",
                                () -> qa.retrieve(context, task.question(), Retrieval.FIRST_ROUND));
                        return executeAndReview(context, question, task.question(), sources, List.of());
                    });
                    answers.add(subAnswer(first, Supplement.NOT_NEEDED));
                    if (first.answer().status() != Status.ANSWERED) pending.put(index, first);
                }
            } catch (QaException | ParseException | DataAccessException failure) {
                if (!mixed) throw failure;
                if (firstFailure == null) firstFailure = failure;
                // 本次请求不重试失败的共享准备步骤，其他意图仍可独立执行。
                if (task.type() == PlannedTask.Type.VIDEO_SUMMARY && material == null) partFailure = failure;
                String message = failure instanceof DataAccessException
                        ? "暂时无法读取或保存检索数据，请稍后再试" : failure.getMessage();
                answers.add(new SubAnswer(task, Status.FAILED, List.of(), message));
            }
        }
        if (firstFailure != null && answers.stream().allMatch(a -> a.status() == Status.FAILED)) throw firstFailure;
        // 完成所有首轮审查后，只为具体问答补查一次，按任务原顺序回填。
        pending.forEach((index, first) -> answers.set(index - 1,
                AgentTrace.subquestion(index, 2, () -> supplement(context, question, first))));
        for (int i = 0; i < answers.size(); i++) {
            int index = i + 1;
            SubAnswer answer = answers.get(i);
            AgentTrace.detail("subquestionResult", () -> Map.of("subquestionIndex", index, "type", answer.type(),
                    "status", answer.status(), "supplement", answer.supplement(), "citationIds", citationIds(answer.items())));
        }
        return new AgentAnswer(assetId, context == null ? null : context.task().taskId(),
                context != null && context.task().status() == TaskStatus.PARTIAL, List.copyOf(answers), AgentTrace.summary());
    }

    private SubAnswer chat(PlannedTask task) {
        String reply = AgentTrace.step("chat", () -> switch (task.scope()) {
            case TIME -> "当前服务器时间为 " + ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss VV"));
            case MODEL -> "当前问答配置使用的模型是 " + model.modelName() + "。";
            case NONE -> model.basicChat(task.question());
            default -> throw QaException.invalidModelOutput();
        });
        return new SubAnswer(task, Status.ANSWERED, List.of(), reply);
    }

    private Review executeAndReview(SearchContext context, String originalQuestion, String question,
                                    List<Source> sources, List<String> previousGaps) {
        AgentTrace.detail("executorInput", () -> Map.of("sourceIds", sources.stream().map(Source::id).toList()));
        JsonNode rawDraft = AgentTrace.step("executor", () -> model.answer(question, sources));
        Answer draft = AgentTrace.step("validateDraft", () -> VideoQaService.validateAnswer(context.task(), sources, rawDraft));
        AgentTrace.detail("draft", () -> Map.of("status", draft.status(), "citationIds", citationIds(draft.items())));
        AgentTrace.debugText("draftStatements", () -> draft.items().stream().map(Item::text).toList());
        JsonNode verdict = AgentTrace.step("critic",
                () -> model.review(originalQuestion, question, draft, sources, previousGaps));
        var reviewed = AgentTrace.step("validateReview",
                () -> EvidenceReview.validate(context.task(), sources, verdict, question, previousGaps));
        AgentTrace.detail("reviewed", () -> Map.of("draftStatus", draft.status(), "reviewStatus", reviewed.status(),
                "citationIds", citationIds(reviewed.items()), "gapCount", reviewed.gaps().size(),
                "usedOriginalSubquestion", question.equals(reviewed.nextQuery())));
        AgentTrace.debugText("reviewedStatements", () -> reviewed.items().stream().map(Item::text).toList());
        if (!reviewed.nextQuery().isEmpty()) AgentTrace.debugText("nextQuery", List.of(reviewed.nextQuery()));
        return new Review(question, sources, reviewed);
    }

    private static List<String> citationIds(List<Item> items) {
        return items.stream().flatMap(item -> item.citations().stream()).map(Source::id).distinct().toList();
    }

    private SubAnswer supplement(SearchContext context, String originalQuestion, Review first) {
        try {
            List<Source> additional = AgentTrace.step("retrieve",
                    () -> qa.retrieve(context, first.answer().nextQuery(), Retrieval.SUPPLEMENT));
            var combined = new LinkedHashMap<String, Source>();
            additional.forEach(source -> combined.put(source.id(), source));
            first.sources().forEach(source -> combined.putIfAbsent(source.id(), source));
            Review verified = executeAndReview(context, originalQuestion, first.question(),
                    List.copyOf(combined.values()), first.answer().gaps());
            return subAnswer(verified, Supplement.COMPLETED);
        } catch (QaException failure) {
            AgentTrace.event("fallback", Map.of("errorCode", failure.code(), "returnedFirstRound", true));
            // 补证调用失败时，保留首轮已核对的结论并向页面报告本次失败。
            return subAnswer(first, Supplement.FAILED);
        }
    }

    private static SubAnswer subAnswer(Review review, Supplement supplement) {
        return new SubAnswer(review.question(), review.answer().status(), supplement, review.answer().items(),
                PlannedTask.Type.VIDEO_QA, null, null, review.answer().gaps().isEmpty()
                        ? null : String.join("、", review.answer().gaps()));
    }

    enum Supplement { NOT_NEEDED, COMPLETED, FAILED }
    public record GeneralExplanation(String source, String message) { }
    public record Progress(String status, int completed, int total) { }
    public record SubAnswer(String question, Status status, Supplement supplement, List<Item> items,
                            PlannedTask.Type type, PlannedTask.Scope scope, String message, String missingEvidence) {
        SubAnswer(PlannedTask task, Status status, List<Item> items, String message) {
            this(task.question(), status, Supplement.NOT_NEEDED, items, task.type(),
                    task.type() == PlannedTask.Type.VIDEO_SUMMARY ? task.scope() : null, message, null);
        }
    }
    public record AgentAnswer(long assetId, String parseTaskId, boolean parsePartial, List<SubAnswer> subquestions,
                              AgentDiagnostics.Summary diagnostics) { }
    private record Review(String question, List<Source> sources, EvidenceReview answer) { }
}
