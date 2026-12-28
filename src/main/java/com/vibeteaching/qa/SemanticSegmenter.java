package com.vibeteaching.qa;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 在已有分钟向量上切分，调用方提供每个窗口的输入 Token 数和扣除提示词后的可用预算。 */
record SemanticSegmenter(long durationMs, int maxPartTokens, int preferredMaxParts) {
    static final long MINUTE = 60_000;
    private static final long MIN_MS = 2 * MINUTE;
    private static final long TARGET_MS = 5 * MINUTE;
    private static final long MAX_MS = 8 * MINUTE;
    private static final double PART_BUDGET_FACTOR = 1.25;

    record Window(long startMs, float[] vector, int tokens) { }

    /** 原始有序窗口的半开区间 [from, to)，保留同内容、不同时间的窗口。 */
    record Part(int from, int to, long startMs, long endMs, int tokens) { }

    SemanticSegmenter(long durationMs, int maxPartTokens) {
        this(durationMs, maxPartTokens, suggestedLimit(durationMs));
    }

    private static int suggestedLimit(long durationMs) {
        double target = Math.ceil((double) durationMs / TARGET_MS);
        return (int) Math.ceil(PART_BUDGET_FACTOR * target);
    }

    SemanticSegmenter {
        if (durationMs <= 0 || maxPartTokens <= 0 || preferredMaxParts <= 0) {
            throw new IllegalArgumentException("视频时长、Token 预算和建议段数上限必须为正数");
        }
    }

    List<Part> segment(List<Window> windows) {
        if (windows.isEmpty()) return List.of();
        validate(windows);
        boolean[] required = new boolean[windows.size()];
        for (int i = 1; i < windows.size(); i++) {
            required[i] = windows.get(i).startMs - windows.get(i - 1).startMs > MINUTE;
        }

        // 先求满足时长、空档和 Token 约束的基线，再按谷深尝试固定切点。
        Plan best = partition(windows, required);
        int limit = Math.max(preferredMaxParts, best.count);
        var candidates = SemanticBoundaries.detect(SemanticBoundaries.similarities(windows));
        for (var valley : candidates) {
            int cut = valley.cut();
            required[cut] = true;
            Plan trial = partition(windows, required);
            if (trial.count <= limit && trial.shortfall <= best.shortfall) {
                best = trial;
            } else {
                required[cut] = false;
            }
        }
        List<Part> parts = new ArrayList<>();
        for (Plan step = best; step.part != null; step = step.previous) parts.add(step.part);
        Collections.reverse(parts);
        return List.copyOf(parts);
    }

    private void validate(List<Window> windows) {
        long previous = -1;
        int dimensions = -1;
        for (Window window : windows) {
            if (window.startMs <= previous || window.startMs % MINUTE != 0 || window.startMs >= durationMs) {
                throw new IllegalArgumentException("窗口必须在视频内按分钟起点严格递增");
            }
            if (window.tokens < 0 || window.tokens > maxPartTokens) {
                throw new IllegalArgumentException("窗口 Token 数超出预算范围，起点毫秒 " + window.startMs);
            }
            if (window.vector == null || (dimensions >= 0 && window.vector.length != dimensions)) {
                throw new IllegalArgumentException("窗口向量缺失或维度不一致");
            }
            boolean nonzero = false;
            for (float value : window.vector) {
                if (!Float.isFinite(value)) throw new IllegalArgumentException("窗口向量含非有限值");
                nonzero |= value != 0;
            }
            if (!nonzero) throw new IllegalArgumentException("窗口向量为空或全零");
            dimensions = window.vector.length;
            previous = window.startMs;
        }
    }

    // best[to] 保存前 to 个窗口的最优分段。枚举最后一段起点，不能跨过已固定的边界。
    private Plan partition(List<Window> windows, boolean[] required) {
        Plan[] best = new Plan[windows.size() + 1];
        best[0] = new Plan(null, null, 0, 0, 0);
        for (int to = 1; to <= windows.size(); to++) {
            long end = Math.min(durationMs, windows.get(to - 1).startMs + MINUTE);
            long tokens = 0;
            for (int from = to - 1; from >= 0; from--) {
                Window window = windows.get(from);
                tokens += window.tokens;
                if (tokens > maxPartTokens || end - window.startMs > MAX_MS) break;
                Part part = new Part(from, to, window.startMs, end, (int) tokens);
                Plan trial = best[from].append(part);
                if (trial.betterThan(best[to])) best[to] = trial;
                if (required[from]) break;
            }
        }
        return best[windows.size()];
    }

    private record Plan(Plan previous, Part part, int count, long shortfall, long deviation) {
        Plan append(Part next) {
            long length = next.endMs - next.startMs;
            long difference = length - TARGET_MS;
            return new Plan(this, next, count + 1, shortfall + Math.max(0, MIN_MS - length),
                    deviation + difference * difference);
        }

        // 短片、缺失分钟或单窗 Token 较多时，2 分钟下限可能无法满足。
        boolean betterThan(Plan other) {
            if (other == null) return true;
            if (shortfall != other.shortfall) return shortfall < other.shortfall;
            if (count != other.count) return count < other.count;
            return deviation < other.deviation;
        }
    }
}
