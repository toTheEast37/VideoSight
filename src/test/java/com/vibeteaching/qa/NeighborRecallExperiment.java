package com.vibeteaching.qa;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.vibeteaching.qa.SemanticSegmenter.Part;
import com.vibeteaching.qa.SemanticSegmenter.Window;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static com.vibeteaching.qa.SemanticSegmenter.MINUTE;

/** 在同一组加权候选上比较普通邻窗与同段邻窗。时间和排名均来自当前视频。 */
final class NeighborRecallExperiment {
    private static final int MAX_BYTES = 32_000;
    private static final int ANCHORS = 3;
    private final Map<Long, Part> partByStart = new HashMap<>();
    private final List<Part> parts;

    record Input(long durationMs, List<Window> windows, List<List<Long>> rankings) { }
    record Candidates(List<Long> original, List<Long> plain, List<Long> samePart) { }

    NeighborRecallExperiment(long durationMs, List<Window> windows) {
        parts = new SemanticSegmenter(durationMs, MAX_BYTES).segment(windows);
        for (var part : parts) {
            for (int i = part.from(); i < part.to(); i++) {
                partByStart.put(windows.get(i).startMs(), part);
            }
        }
    }

    /** 一次读入单视频窗口和各子问的加权排名，输出分段与两组候选。 */
    public static void main(String[] args) throws IOException {
        if (args.length != 1) throw new IllegalArgumentException("请指定一个视频的实验输入 JSON 文件");
        var json = new ObjectMapper();
        var input = json.readValue(Path.of(args[0]).toFile(), Input.class);
        var experiment = new NeighborRecallExperiment(input.durationMs(), input.windows());
        var results = input.rankings().stream().map(experiment::compare).toList();
        System.out.println(json.writeValueAsString(Map.of("parts", experiment.parts(), "results", results)));
    }

    List<Part> parts() {
        return parts;
    }

    Candidates compare(List<Long> ranked) {
        if (!partByStart.keySet().containsAll(ranked) || new LinkedHashSet<>(ranked).size() != ranked.size()) {
            throw new IllegalArgumentException("候选必须为同一视频中互不重复的有效窗口");
        }
        return new Candidates(List.copyOf(ranked), expand(ranked, false), expand(ranked, true));
    }

    private List<Long> expand(List<Long> ranked, boolean samePartOnly) {
        List<Long> anchors = ranked.subList(0, Math.min(ANCHORS, ranked.size()));
        var selected = new LinkedHashSet<>(anchors);
        for (long anchor : anchors) {
            for (long neighbor : new long[]{anchor - MINUTE, anchor + MINUTE}) {
                Part part = partByStart.get(neighbor);
                if (part != null && (!samePartOnly || part.equals(partByStart.get(anchor)))) {
                    selected.add(neighbor);
                }
            }
        }
        // 只影响邻窗的优先级，跨段的高分窗口仍能按原排名补入。
        selected.addAll(ranked);
        return selected.stream().limit(ranked.size()).toList();
    }
}
