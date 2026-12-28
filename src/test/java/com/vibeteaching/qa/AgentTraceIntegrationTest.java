package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.vibeteaching.parsing.ParseModels.Kind;
import com.vibeteaching.parsing.ParseModels.TaskStatus;
import com.vibeteaching.parsing.ParseModels.UnitStatus;
import com.vibeteaching.parsing.ParseService;
import com.vibeteaching.parsing.ParseService.TaskView;
import com.vibeteaching.parsing.ParseService.UnitView;
import com.vibeteaching.qa.persistence.VideoVectorMapper;
import com.vibeteaching.qa.web.VideoQaController;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class AgentTraceIntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class Config { }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String QUESTION = "蓝盒归档的恢复验收结束时，讲者明确要求把哪个字段和原件比对？请给出字段名称。";
    private static final String SECRET = "sk-private-fixture";
    private static final String TARGET = "星桥校验号";
    private static final String NEXT_QUERY = "交接回单";
    private static final String LONG_QUOTE = "Q".repeat(801);
    private static final String LONG_STATEMENT = "T".repeat(1501);
    private static final Path LOG = Path.of("target/trace-acceptance/agent-trace.jsonl");
    private static ConfigurableApplicationContext loggingContext;

    @BeforeAll static void startLogging() {
        loggingContext = new SpringApplicationBuilder(Config.class).web(WebApplicationType.NONE)
                .run("--app.qa.trace.directory=" + LOG.getParent());
    }

    @AfterAll static void closeLogging() {
        loggingContext.close();
    }

    @Test
    void joinsReturnedSnowflakeToRankingsCitationsAndUsageOnDisk() throws Exception {
        var mvc = mvc(Mode.SUCCESS, false);
        MvcResult result = ask(mvc, QUESTION + SECRET);
        var entries = readTrace(result);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains(TARGET);
        var first = find(entries, "retrieve", "weightedRanking");
        assertThat(first.path("candidates").get(4).path("startMs").asLong()).isEqualTo(240_000);
        assertThat(first.path("selectedStartMs").get(4).asLong()).isEqualTo(240_000);
        var reordered = entries.stream().filter(row -> "reranked".equals(row.path("event").asText())).toList();
        assertThat(reordered).extracting(row -> row.path("round").asInt()).containsExactly(1, 2);
        assertThat(reordered.get(0).path("selectedStartMs").toString()).doesNotContain("240000");
        assertThat(reordered.get(1).path("selectedStartMs").get(0).asLong()).isEqualTo(240_000);
        assertThat(find(entries, "request", "subquestionResult").path("citationIds").toString()).contains("ASR-4");
        assertThat(find(entries, "model.plan", "modelUsage").path("total_tokens").asInt()).isEqualTo(17);
        assertThat(find(entries, "model.plan", "started").path("parentSpanId"))
                .isEqualTo(find(entries, "planner", "started").path("spanId"));
        assertThat(entries.toString()).doesNotContain(QUESTION, TARGET, SECRET, NEXT_QUERY);
        assertThat(find(entries, "request", "finished").path("httpStatus").asInt()).isEqualTo(200);

        JsonNode response = responseJson(result);
        JsonNode summary = response.path("diagnostics");
        assertThat(summary.path("traceId").asText()).isEqualTo(id(result));
        assertThat(summary.path("modelCallCount").asInt()).isEqualTo(10);
        assertThat(summary.path("usageReportedCalls").asInt()).isEqualTo(5);
        assertThat(summary.path("reportedTokens").asLong()).isEqualTo(85);
        long modelMs = entries.stream().filter(r -> r.path("node").asText().startsWith("model.")
                && r.path("event").asText().equals("finished")).mapToLong(r -> r.path("durationMs").asLong()).sum();
        assertThat(summary.path("modelDurationMs").asLong()).isEqualTo(modelMs);
        assertThat(summary.path("processingMs").asLong()).isGreaterThanOrEqualTo(modelMs);
        var question = summary.path("subquestions").get(0);
        assertThat(question.path("firstStatus").asText()).isEqualTo("INSUFFICIENT_EVIDENCE");
        assertThat(question.path("finalStatus").asText()).isEqualTo("ANSWERED");
        assertThat(question.path("firstRerankCompleted").asBoolean()).isTrue();
        assertThat(question.path("rerankCompleted").asBoolean()).isTrue();
        var evidence = question.path("evidence").get(0);
        assertThat(evidence.path("firstRank").asInt()).isEqualTo(5);
        assertThat(evidence.path("firstRerankRank").asInt()).isEqualTo(4);
        assertThat(evidence.path("firstSelected").asBoolean()).isFalse();
        assertThat(evidence.path("supplementRank").asInt()).isEqualTo(4);
        assertThat(evidence.path("rerankRank").asInt()).isEqualTo(1);
        assertThat(summary.path("failures").isEmpty()).isTrue();
        assertThat(summary.path("subquestions").get(0).path("question").asText()).isEqualTo(QUESTION);
        assertThat(summary.toString()).doesNotContain(SECRET, TARGET, NEXT_QUERY);
        saveSample("success", response);

        MvcResult invalid = ask(mvc, "");
        assertThat(invalid.getResponse().getStatus()).isEqualTo(400);
        assertThat(id(invalid)).isNotEqualTo(id(result));
        assertThat(find(readTrace(invalid), "request", "httpError").path("errorCode").asText()).isEqualTo("INVALID_QA_REQUEST");
        assertThat(responseJson(invalid).path("diagnostics").path("modelCallCount").asInt()).isZero();
        assertThat(MDC.get("traceId")).isNull();
    }

    @Test
    void concurrentRequestsGetDistinctIdsAndRestoreTheThreadsPreviousMdc() throws Exception {
        var mvc = mvc(Mode.SUCCESS, false);
        var pool = Executors.newFixedThreadPool(4);
        try {
            Callable<String> request = () -> {
                MDC.put("traceId", "previous");
                try {
                    MvcResult result = ask(mvc, "");
                    assertThat(MDC.get("traceId")).isEqualTo("previous");
                    assertThat(result.getResponse().getStatus()).isEqualTo(400);
                    assertThat(responseJson(result).path("diagnostics").path("traceId").asText()).isEqualTo(id(result));
                    return id(result);
                } finally {
                    MDC.remove("traceId");
                }
            };
            var ids = new ArrayList<String>();
            for (var result : pool.invokeAll(java.util.Collections.nCopies(32, request))) ids.add(result.get());
            assertThat(ids).hasSize(32).doesNotHaveDuplicates().allMatch(id -> id.matches("[0-9]+"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void retainsTimeoutAndFallbackEvenWhenHttpSucceeds() throws Exception {
        MvcResult result = ask(mvc(Mode.TIMEOUT, true), QUESTION + SECRET);
        var entries = readTrace(result);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(find(entries, "rerank", "failed").path("errorCode").asText()).isEqualTo("QA_MODEL_TIMEOUT");
        var fallback = find(entries, "supplement", "fallback");
        assertThat(fallback.path("returnedFirstRound").asBoolean()).isTrue();
        assertThat(fallback.path("subquestionIndex").asInt()).isEqualTo(1);
        assertThat(find(entries, "request", "subquestionResult").path("supplement").asText()).isEqualTo("FAILED");
        assertThat(entries.toString()).contains(NEXT_QUERY, "[已遮盖]").doesNotContain(SECRET);
        JsonNode response = responseJson(result);
        JsonNode summary = response.path("diagnostics");
        assertThat(summary.path("failures").size()).isEqualTo(1);
        assertThat(summary.path("failures").get(0).path("node").asText()).isEqualTo("model.rerank");
        assertThat(summary.path("failures").get(0).path("errorCode").asText()).isEqualTo("QA_MODEL_TIMEOUT");
        assertThat(summary.at("/failures/0/round").asInt()).isEqualTo(2);
        assertThat(summary.at("/subquestions/0/firstRerankCompleted").asBoolean()).isTrue();
        assertThat(summary.at("/subquestions/0/rerankCompleted").asBoolean()).isFalse();
        assertThat(summary.path("subquestions").get(0).path("supplement").asText()).isEqualTo("FAILED");
        assertThat(summary.toString()).doesNotContain(SECRET, NEXT_QUERY);
        saveSample("timeout", response);
    }

    @Test
    void firstRerankTimeoutReturnsWeightedEvidenceWithoutReportingSupplementFailure() throws Exception {
        var result = ask(mvc(Mode.FIRST_RERANK_TIMEOUT, false), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        var summary = responseJson(result).path("diagnostics");
        assertThat(summary.path("failures").size()).isOne();
        assertThat(summary.at("/failures/0/round").asInt()).isOne();
        assertThat(summary.at("/failures/0/errorCode").asText()).isEqualTo("QA_MODEL_TIMEOUT");
        var question = summary.path("subquestions").get(0);
        assertThat(question.path("firstRerankFallback").asBoolean()).isTrue();
        assertThat(question.path("firstRerankCompleted").asBoolean()).isFalse();
        assertThat(question.path("supplement").asText()).isEqualTo("NOT_NEEDED");
        assertThat(question.at("/evidence/0/firstRank").asInt()).isOne();
        assertThat(question.at("/evidence/0/firstSelected").asBoolean()).isTrue();
        assertThat(question.at("/evidence/0/firstRerankRank").isNull()).isTrue();
        var fallback = find(readTrace(result), "retrieve", "firstRerankFallback");
        assertThat(JSON.convertValue(fallback.path("selectedStartMs"), long[].class)).containsExactly(0, 60_000, 120_000);
    }

    @Test
    void identifiesARejectedQuoteInTheReview() throws Exception {
        MvcResult result = ask(mvc(Mode.BAD_QUOTE, false), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(find(readTrace(result), "validateReview", "validationRejected").path("reason").asText())
                .isEqualTo("QUOTE_NOT_IN_SOURCE");
        JsonNode response = responseJson(result);
        var failures = response.path("diagnostics").path("failures");
        assertThat(failures.size()).isEqualTo(1);
        assertThat(failures.get(0).path("reason").asText()).isEqualTo("QUOTE_NOT_IN_SOURCE");
        assertThat(response.path("diagnostics").path("subquestions").get(0).path("question").asText()).isEqualTo(QUESTION);
        assertThat(response.path("diagnostics").path("subquestions").get(0).path("finalStatus").isNull()).isTrue();
        saveSample("bad-quote", response);
    }

    @ParameterizedTest
    @CsvSource({
            "LONG_REVIEW_QUOTE, validateReview, items[0].citations[0].quote, TOO_LONG, 801, 800",
            "LONG_DRAFT_TEXT, validateDraft, items[0].text, TOO_LONG, 1501, 1500",
            "BLANK_DRAFT_TEXT, validateDraft, items[0].text, BLANK, 1, 1500"
    })
    void tracesRejectedTextByFieldAndLengthWithoutLoggingItsContent(
            Mode mode, String stage, String field, String issue, int actualLength, int limit) throws Exception {
        var result = ask(mvc(mode, false, "qwen4-max", new ArrayList<>()), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(responseJson(result).path("code").asText()).isEqualTo("QA_INVALID_MODEL_RESPONSE");
        var entries = readTrace(result);
        var rejection = find(entries, stage, "validationRejected");
        assertThat(rejection.path("reason").asText()).isEqualTo("INVALID_TEXT");
        assertThat(rejection.path("field").asText()).isEqualTo(field);
        assertThat(rejection.path("issue").asText()).isEqualTo(issue);
        assertThat(rejection.path("actualLength").asInt()).isEqualTo(actualLength);
        assertThat(rejection.path("limit").asInt()).isEqualTo(limit);
        assertThat(entries.toString()).doesNotContain(QUESTION, LONG_QUOTE.substring(0, 16), LONG_STATEMENT.substring(0, 16));
    }

    @Test
    void retainsAllPlannedQuestionsWhenFirstAnswerTimesOut() throws Exception {
        MvcResult result = ask(mvc(Mode.FIRST_TIMEOUT, false), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(504);
        var summary = responseJson(result).path("diagnostics");
        var questions = summary.path("subquestions");
        assertThat(questions.size()).isEqualTo(2);
        assertThat(questions.get(0).path("question").asText()).isEqualTo(QUESTION);
        assertThat(questions.get(1).path("question").asText()).isEqualTo("后续还需要核对哪些内容？");
        assertThat(questions.get(0).path("finalStatus").isNull()).isTrue();
        assertThat(questions.get(1).path("supplement").isNull()).isTrue();
        assertThat(summary.path("failures").get(0).path("reason").asText()).isEqualTo("CALL_TIMEOUT");
        assertThat(readTrace(result).toString()).doesNotContain(QUESTION, "后续还需要核对哪些内容？");
    }

    @Test
    void chatFormatsMatchTheTracedStagesAndKeepLegacyModelsCompatible() throws Exception {
        var formats = new ArrayList<JsonNode>();
        var result = ask(mvc(Mode.DIRECT, false, "qwen4-max", formats), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        var entries = readTrace(result);
        var stages = List.of("plan", "answer", "review");
        assertThat(formats).hasSize(stages.size());
        for (int i = 0; i < stages.size(); i++) {
            var stage = stages.get(i);
            assertThat(find(entries, "model." + stage, "modelRequest").path("model").asText()).isEqualTo("qwen4-max");
            assertThat(formats.get(i).path("type").asText()).isEqualTo("json_schema");
            var schema = formats.get(i).path("json_schema");
            assertThat(schema.path("name").asText()).isEqualTo("video_" + stage);
            assertThat(schema.path("strict").asBoolean()).isTrue();
        }
        assertThat(formats.get(0).at("/json_schema/schema/properties/questions/type").asText()).isEqualTo("array");
        assertThat(formats.get(1).at("/json_schema/schema/properties").has("nextQuery")).isFalse();
        var required = formats.get(2).at("/json_schema/schema/required");
        assertThat(JSON.convertValue(required, String[].class)).contains("nextQuery", "checks");

        formats.clear();
        var legacy = ask(mvc(Mode.DIRECT, false, "qwen-flash", formats), QUESTION);
        assertThat(legacy.getResponse().getStatus()).isEqualTo(200);
        assertThat(formats).hasSize(3).containsOnly(JSON.readTree("{\"type\":\"json_object\"}"));
    }

    @Test
    void summarizesFirstRoundAnswerWithNoSupplementAndNoInventedUsage() throws Exception {
        MvcResult result = ask(mvc(Mode.DIRECT, false), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        var response = responseJson(result);
        var summary = response.path("diagnostics");
        assertThat(summary.path("modelCallCount").asInt()).isEqualTo(6);
        assertThat(summary.path("usageReportedCalls").asInt()).isZero();
        assertThat(summary.path("reportedTokens").isNull()).isTrue();
        var question = summary.path("subquestions").get(0);
        assertThat(question.path("firstStatus").asText()).isEqualTo("ANSWERED");
        assertThat(question.path("supplement").asText()).isEqualTo("NOT_NEEDED");
        assertThat(question.path("firstRerankCompleted").asBoolean()).isTrue();
        assertThat(question.path("firstRerankFallback").asBoolean()).isFalse();
        assertThat(question.path("rerankCompleted").asBoolean()).isFalse();
        assertThat(question.at("/evidence/0/firstRank").asInt()).isEqualTo(5);
        assertThat(question.at("/evidence/0/firstRerankRank").asInt()).isOne();
        assertThat(question.path("evidence").get(0).path("firstSelected").asBoolean()).isTrue();
        assertThat(question.path("evidence").get(0).path("rerankRank").isNull()).isTrue();
        saveSample("direct", response);
    }

    @Test
    void routesBeforeDetectingEmptyEvidenceWithoutEmbeddingOrAnswerCalls() throws Exception {
        MvcResult result = ask(mvc(Mode.EMPTY, false), QUESTION);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        var summary = responseJson(result).path("diagnostics");
        assertThat(summary.path("modelCallCount").asInt()).isOne();
        assertThat(summary.at("/modelTimings/0/node").asText()).isEqualTo("model.plan");
        assertThat(summary.path("windowCount").asInt()).isZero();
        assertThat(summary.path("noEvidence").asBoolean()).isTrue();
        assertThat(summary.path("subquestions").get(0).path("finalStatus").asText()).isEqualTo("INSUFFICIENT_EVIDENCE");
    }

    @Test
    void separateExplanationUsesOnlyTheQuestionAndDoesNotIssueVideoCitations() throws Exception {
        var formats = new ArrayList<JsonNode>();
        var mvc = mvc(Mode.GENERAL, false, "qwen4-max", formats);
        var endpoint = "/api/qa/general-explanation";
        var invalid = mvc.perform(post(endpoint).contentType("application/json")
                .content("{\"question\":\" \"}")).andReturn();
        assertThat(invalid.getResponse().getStatus()).isEqualTo(400);
        assertThat(formats).isEmpty();

        var result = mvc.perform(post(endpoint).contentType("application/json")
                .content(JSON.writeValueAsBytes(Map.of("question", QUESTION)))).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(responseJson(result)).isEqualTo(JSON.valueToTree(Map.of(
                "source", "GENERAL_KNOWLEDGE", "message", "仅解释一般原理")));
        assertThat(formats).hasSize(1);
        assertThat(formats.get(0).at("/json_schema/name").asText()).isEqualTo("general_explanation");
        var trace = readTrace(result);
        assertThat(find(trace, "model.general_explanation", "modelUsage").path("total_tokens").asInt()).isEqualTo(17);
        assertThat(trace.toString()).doesNotContain(QUESTION, SECRET, "仅解释一般原理");
    }

    private static JsonNode responseJson(MvcResult result) throws IOException {
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private static void saveSample(String name, JsonNode response) throws IOException {
        Files.writeString(LOG.getParent().resolve("response-" + name + ".json"), JSON.writeValueAsString(response));
    }

    private static MvcResult ask(MockMvc mvc, String question) throws Exception {
        return mvc.perform(post("/api/videos/14/ask/agent").contentType("application/json")
                .content(JSON.writeValueAsBytes(Map.of("question", question)))).andReturn();
    }

    private static String id(MvcResult result) {
        return result.getResponse().getHeader("X-Trace-Id");
    }

    private static List<JsonNode> readTrace(MvcResult result) throws IOException {
        String id = id(result);
        assertThat(id).matches("[0-9]+");
        long snowflake = Long.parseLong(id);
        assertThat((snowflake >>> 12) & 31).isEqualTo(3);
        assertThat((snowflake >>> 17) & 31).isEqualTo(4);
        var entries = new ArrayList<JsonNode>();
        for (String line : Files.readAllLines(LOG)) {
            JsonNode row = JSON.readTree(line);
            if (row.path("traceId").isTextual() && id.equals(row.path("traceId").textValue())) entries.add(row);
        }
        return entries;
    }

    private static JsonNode find(List<JsonNode> rows, String node, String event) {
        return rows.stream().filter(r -> node.equals(r.path("node").asText()) && event.equals(r.path("event").asText()))
                .findFirst().orElseThrow(() -> new AssertionError("缺少追踪事件 " + node + "/" + event));
    }

    @Test
    void chatSkipsVideoPreparationAndInvalidRoutesAreRejectedBeforeReadingAssets() throws Exception {
        var chat = responseJson(ask(mvc(Mode.CHAT, false), "你是什么模型？"));
        assertThat(chat.at("/subquestions/0/message").asText()).contains("answer");
        assertThat(chat.at("/subquestions/0/items").isEmpty()).isTrue();
        assertThat(chat.at("/diagnostics/modelCallCount").asInt()).isOne();
        assertThat(chat.path("parseTaskId").isNull()).isTrue();
        var invalid = ask(mvc(Mode.INVALID_ROUTE, false), "总结");
        assertThat(invalid.getResponse().getStatus()).isEqualTo(502);
        assertThat(responseJson(invalid).path("code").asText()).isEqualTo("QA_INVALID_MODEL_RESPONSE");
    }

    @Test
    void returnsMixedRoutesInOrderAndOnlyRetrievesWindowsForSpecificQuestion() throws Exception {
        var formats = new ArrayList<JsonNode>();
        var mvc = mvc(Mode.MIXED, false, "qwen4-max", formats);
        var response = ask(mvc, "告诉我模型名，总结交接回单，再回答" + QUESTION);
        assertThat(response.getResponse().getStatus()).isEqualTo(200);
        var answers = responseJson(response).path("subquestions");
        assertThat(answers).extracting(a -> a.path("type").asText())
                .containsExactly("CHAT", "VIDEO_SUMMARY", "VIDEO_QA");
        assertThat(answers.at("/1/scope").asText()).isEqualTo("TOPIC");
        assertThat(answers.at("/1/items/0/citations/0/id").asText()).isEqualTo("ASR-4");
        assertThat(answers.at("/1/items/0/citations/0/startMs").asLong()).isEqualTo(240_000);
        assertThat(answers.at("/2/items/0/citations/0/id").asText()).isEqualTo("ASR-0");
        assertThat(formats).extracting(format -> format.at("/json_schema/name").asText())
                .containsExactly("video_plan", "part_notes", "video_summary", "summary_review", "video_answer", "video_review");
        var progress = mvc.perform(get("/api/videos/14/summary-progress")).andReturn();
        assertThat(responseJson(progress).path("status").asText()).isEqualTo("READY");
    }

    @Test
    void partFailurePreservesChatAndDoesNotBlockTheNextWindowQuestion() throws Exception {
        var mvc = mvc(Mode.MIXED_BAD_PART, false, "qwen4-max", new ArrayList<>());
        var response = ask(mvc, "告诉我模型名，总结交接回单，再回答" + QUESTION);
        assertThat(response.getResponse().getStatus()).isEqualTo(200);
        var body = responseJson(response);
        assertThat(body.path("subquestions")).extracting(a -> a.path("status").asText())
                .containsExactly("ANSWERED", "FAILED", "ANSWERED");
        assertThat(body.at("/subquestions/1/items").isEmpty()).isTrue();
        assertThat(body.at("/subquestions/1/message").asText()).contains("无法校验");
        assertThat(body.at("/subquestions/2/items/0/citations/0/id").asText()).isEqualTo("ASR-0");
        assertThat(body.at("/diagnostics/subquestions/1/finalStatus").asText()).isEqualTo("FAILED");
        assertThat(body.at("/diagnostics/failures/0/errorCode").asText()).isEqualTo("QA_INVALID_MODEL_RESPONSE");
    }

    private enum Mode {
        SUCCESS, TIMEOUT, FIRST_RERANK_TIMEOUT, FIRST_TIMEOUT, BAD_QUOTE, LONG_REVIEW_QUOTE, LONG_DRAFT_TEXT, BLANK_DRAFT_TEXT,
        DIRECT, EMPTY, CHAT, INVALID_ROUTE, MIXED, MIXED_BAD_PART, GENERAL
    }

    private static MockMvc mvc(Mode mode, boolean includeText) {
        return mvc(mode, includeText, "answer", new ArrayList<>());
    }

    private static MockMvc mvc(Mode mode, boolean includeText, String answerModel, List<JsonNode> formats) {
        var properties = new QaProperties(true, "https://example.test/v1", SECRET, "embed", answerModel, "rerank", Duration.ofSeconds(2));
        var http = new OkHttpClient.Builder().addInterceptor(chain -> provider(chain.request(), mode, formats)).build();
        var model = new QaModelClient(properties, JSON, http);
        // 五个一分钟窗口使用可控文本和向量，以便稳定复现首轮漏召和补证找回。
        List<UnitView> units = new ArrayList<>();
        for (int i = 0; i < (mode == Mode.EMPTY ? 0 : 5); i++) {
            String text = i == 4 ? "交接回单记录的字段是星桥校验号" : QUESTION + (i < 3 ? NEXT_QUERY : "");
            if (i == 0 && mode == Mode.LONG_REVIEW_QUOTE) text += LONG_QUOTE;
            units.add(new UnitView(Kind.ASR, i, UnitStatus.SUCCEEDED, 1, i * 60_000L, (i + 1) * 60_000L, text, null, null));
        }
        var parsing = new ParseService(null, null, null, null) {
            @Override public TaskView byAsset(long assetId) {
                if (mode == Mode.CHAT || mode == Mode.INVALID_ROUTE || mode == Mode.GENERAL) {
                    throw new AssertionError("不应读取解析结果");
                }
                return new TaskView("fixture-parse", assetId, "fixture", TaskStatus.SUCCEEDED, 300_000L,
                        Instant.EPOCH, Instant.EPOCH, false, units);
            }
        };
        var storage = new VideoVectorMapper() {
            @Override public List<VectorRow> find(long assetId, List<String> keys) { return List.of(); }
            @Override public void save(long assetId, String key, String value) { }
        };
        var service = new VideoQaService(parsing, storage, model, properties, JSON);
        var parts = new PartStore(null) {
            @Override String find(long assetId, String taskId, String key) { return null; }
            @Override void save(long assetId, String taskId, String key, long start, long end, String json) { }
        };
        var summaries = new PartSummaryService(service, model, parts, JSON);
        var beans = new StaticListableBeanFactory(Map.of("service", service, "loop", new VideoAgentLoop(service, model, summaries)));
        return MockMvcBuilders.standaloneSetup(new VideoQaController(beans.getBeanProvider(VideoQaService.class),
                beans.getBeanProvider(VideoAgentLoop.class))).addFilters(new AgentTraceFilter(3, 4, includeText)).build();
    }

    private static Response provider(Request req, Mode mode, List<JsonNode> formats) throws IOException {
        Buffer buffer = new Buffer();
        req.body().writeTo(buffer);
        JsonNode payload = JSON.readTree(buffer.readUtf8());
        Object reply;
        if (payload.has("messages")) {
            formats.add(payload.path("response_format"));
            JsonNode input = JSON.readTree(payload.path("messages").get(1).path("content").asText());
            Object output;
            if (mode == Mode.GENERAL) {
                assertThat(input.size()).isOne();
                assertThat(input.path("question").asText()).isEqualTo(QUESTION);
                output = Map.of("message", "仅解释一般原理");
            } else if (mode == Mode.CHAT || mode == Mode.INVALID_ROUTE) {
                output = Map.of("questions", List.of(Map.of("type", "CHAT", "question", "你是什么模型？",
                        "scope", mode == Mode.CHAT ? "MODEL" : "GLOBAL")));
            } else if (mode == Mode.MIXED || mode == Mode.MIXED_BAD_PART) {
                output = switch (payload.at("/response_format/json_schema/name").asText()) {
                    case "video_plan" -> Map.of("questions", List.of(
                            Map.of("question", "模型名", "type", "CHAT", "scope", "MODEL"),
                            Map.of("question", "总结交接回单", "type", "VIDEO_SUMMARY", "scope", "TOPIC"),
                            Map.of("question", QUESTION, "type", "VIDEO_QA", "scope", "NONE")));
                    case "part_notes" -> Map.of("title", "交接", "summary", TARGET, "items",
                            List.of(Map.of("text", TARGET, "sourceId", mode == Mode.MIXED ? "ASR-4" : "ASR-999")));
                    case "video_summary", "summary_review" -> Map.of("status", "ANSWERED", "items",
                            List.of(Map.of("text", TARGET, "refs", List.of("P1.1"))));
                    default -> answer("ASR-0", "蓝盒归档");
                };
            } else if (!input.has("evidence")) {
                var questions = mode == Mode.FIRST_TIMEOUT
                        ? List.of(QUESTION, "后续还需要核对哪些内容？") : List.of(QUESTION);
                output = Map.of("questions", questions.stream().map(q ->
                        Map.of("type", "VIDEO_QA", "question", q, "scope", "NONE")).toList());
            } else if (mode == Mode.FIRST_TIMEOUT) {
                throw new java.io.InterruptedIOException("timeout");
            } else if (input.has("draft") && mode == Mode.BAD_QUOTE) {
                output = answer("ASR-0", "杜撰引文");
            } else if (mode == Mode.LONG_REVIEW_QUOTE && input.has("draft")) {
                output = Map.of("status", "ANSWERED", "items", List.of(Map.of("text", "蓝盒归档",
                        "citations", List.of(Map.of("id", "ASR-0", "quote", LONG_QUOTE)))), "nextQuery", "");
            } else if (mode == Mode.LONG_DRAFT_TEXT || mode == Mode.BLANK_DRAFT_TEXT) {
                output = Map.of("status", "ANSWERED", "items", List.of(Map.of(
                        "text", mode == Mode.LONG_DRAFT_TEXT ? LONG_STATEMENT : " ",
                        "citations", List.of(Map.of("id", "ASR-0", "quote", "蓝盒归档")))));
            } else if (mode == Mode.FIRST_RERANK_TIMEOUT || mode == Mode.LONG_REVIEW_QUOTE) {
                output = answer("ASR-0", "蓝盒归档");
            } else if (input.path("evidence").toString().contains(TARGET)) {
                output = answer("ASR-4", TARGET);
            } else {
                output = Map.of("status", "INSUFFICIENT_EVIDENCE", "items", List.of(), "nextQuery", NEXT_QUERY);
            }
            if (input.has("draft") && input.has("evidence")) {
                ObjectNode review = JSON.valueToTree(output);
                if (!review.has("nextQuery")) review.put("nextQuery", "");
                review.putArray("checks").addObject().put("requirement", "字段原名")
                        .put("itemNumber", "ANSWERED".equals(review.path("status").asText()) ? 1 : 0)
                        .put("priorGap", input.path("previousGaps").isEmpty() ? 0 : 1);
                output = review;
            }
            var choices = List.of(Map.of("finish_reason", "stop", "message",
                    Map.of("content", JSON.writeValueAsString(output))));
            reply = mode == Mode.DIRECT ? Map.of("choices", choices)
                    : Map.of("choices", choices, "usage", Map.of("total_tokens", 17));
        } else if (payload.has("parameters")) {
            boolean first = QUESTION.equals(payload.at("/input/query").asText());
            if (first ? mode == Mode.FIRST_RERANK_TIMEOUT : mode == Mode.TIMEOUT) throw new SocketTimeoutException("fixture");
            var scores = new ArrayList<Map<String, Object>>();
            JsonNode docs = payload.path("input").path("documents");
            for (int i = 0; i < docs.size(); i++) {
                // 普通场景让目标窗首轮从第五升至第四，补证时升至第一。直接命中场景首轮即排第一。
                double score = i < 3 ? 0.8 : 0.1;
                if (docs.get(i).asText().contains(TARGET)) score = first && mode != Mode.DIRECT ? 0.5 : 1.0;
                scores.add(Map.of("index", i, "relevance_score", score));
            }
            reply = Map.of("output", Map.of("results", scores));
        } else {
            float[] vector = new float[QaModelClient.DIMENSIONS];
            vector[0] = 1;
            var rows = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < payload.path("input").size(); i++) rows.add(Map.of("index", i, "embedding", vector));
            reply = Map.of("data", rows);
        }
        return new Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(ResponseBody.create(JSON.writeValueAsBytes(reply), MediaType.get("application/json"))).build();
    }

    private static Object answer(String id, String quote) {
        return Map.of("status", "ANSWERED", "items", List.of(Map.of("text", quote,
                "citations", List.of(Map.of("id", id, "quote", quote)))));
    }
}
