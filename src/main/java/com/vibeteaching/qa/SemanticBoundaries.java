package com.vibeteaching.qa;

import com.vibeteaching.qa.SemanticSegmenter.Window;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

final class SemanticBoundaries {
    private static final int CONTEXT = 3;
    private static final int MAX_STEPS = 5;
    private static final double EPSILON = 1e-12;
    private static final double MIN_DEPTH = 0.05;

    private SemanticBoundaries() { }

    /** cut 是后一段首个窗口下标。 */
    record Valley(int cut, double depth) { }

    static double[] similarities(List<Window> windows) {
        double[] scores = new double[Math.max(0, windows.size() - 1)];
        for (int i = 0; i < scores.length; i++) {
            if (windows.get(i + 1).startMs() - windows.get(i).startMs() != SemanticSegmenter.MINUTE) {
                scores[i] = Double.NaN; // 空档不参与相似度、波动或爬坡计算
                continue;
            }
            double[] left = sum(windows, i, -1);
            double[] right = sum(windows, i + 1, 1);
            double dot = 0, l2 = 0, r2 = 0;
            for (int j = 0; j < left.length; j++) {
                dot += left[j] * right[j];
                l2 += left[j] * left[j];
                r2 += right[j] * right[j];
            }
            // 余弦对正比例缩放不变，求和与取平均等价。向量恰好抵消时无有效分数。
            scores[i] = l2 == 0 || r2 == 0 ? Double.NaN : dot / Math.sqrt(l2 * r2);
        }
        return scores;
    }

    private static double[] sum(List<Window> windows, int start, int direction) {
        Window first = windows.get(start);
        double[] result = new double[first.vector().length];
        for (int step = 0; step < CONTEXT; step++) {
            int index = start + step * direction;
            if (index < 0 || index >= windows.size()) break;
            Window current = windows.get(index);
            if (current.startMs() != first.startMs() + step * direction * SemanticSegmenter.MINUTE) break;
            for (int j = 0; j < result.length; j++) result[j] += current.vector()[j];
        }
        return result;
    }

    static List<Valley> detect(double... scores) {
        double threshold = threshold(scores);
        List<Valley> valleys = new ArrayList<>();
        for (int i = 1; i < scores.length - 1; i++) {
            if (!(scores[i - 1] > scores[i] + EPSILON)) continue;
            int start = i;
            while (i + 1 < scores.length && Math.abs(scores[i + 1] - scores[start]) <= EPSILON) i++;
            if (i + 1 == scores.length || !(scores[i + 1] > scores[i] + EPSILON)) continue;
            // 一段平底只保留一个候选，偶数个位置取偏左的中点。
            int middle = (start + i) / 2;
            double depth = (peak(scores, middle, -1) + peak(scores, middle, 1)) / 2 - scores[middle];
            if (depth + EPSILON >= threshold) valleys.add(new Valley(middle + 1, depth));
        }
        valleys.sort(Comparator.comparingDouble(Valley::depth).reversed().thenComparingInt(Valley::cut));
        return valleys;
    }

    private static double peak(double[] scores, int index, int direction) {
        for (int step = 0; step < MAX_STEPS; step++) {
            int next = index + direction;
            if (next < 0 || next >= scores.length || !Double.isFinite(scores[next])
                    || scores[next] + EPSILON < scores[index]) break;
            index = next;
        }
        return scores[index];
    }

    private static double threshold(double[] scores) {
        double[] differences = new double[scores.length];
        int count = 0;
        for (int i = 1; i < scores.length; i++) {
            double diff = Math.abs(scores[i] - scores[i - 1]);
            if (Double.isFinite(diff)) differences[count++] = diff;
        }
        // 只有一个谷的两侧落差时，两倍中位数等于两侧落差之和，必然超过谷深。
        if (count < 3) return MIN_DEPTH;
        Arrays.sort(differences, 0, count);
        double median = (differences[(count - 1) / 2] + differences[count / 2]) / 2;
        return Math.max(MIN_DEPTH, 2 * median);
    }
}
