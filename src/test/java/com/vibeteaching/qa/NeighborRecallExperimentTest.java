package com.vibeteaching.qa;

import com.vibeteaching.qa.SemanticSegmenter.Window;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

import static com.vibeteaching.qa.SemanticSegmenter.MINUTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NeighborRecallExperimentTest {
    @Test
    void promotesOnlySameTopicNeighborsWithoutBanningRankedWindowsAcrossTheBoundary() {
        var windows = IntStream.range(0, 16).mapToObj(i ->
                new Window(i * MINUTE, i < 8 ? new float[]{1, 0} : new float[]{0, 1}, 500)).toList();
        var experiment = new NeighborRecallExperiment(16 * MINUTE, windows);

        var trial = experiment.compare(minutes(7, 2, 14, 4, 9, 11, 0, 10, 12, 5));
        assertThat(trial.plain()).isEqualTo(minutes(7, 2, 14, 6, 8, 1, 3, 13, 15, 4));
        assertThat(trial.samePart()).isEqualTo(minutes(7, 2, 14, 6, 1, 3, 13, 15, 4, 9));

        var crossBoundary = experiment.compare(minutes(7, 2, 14, 8, 4, 9, 11, 0, 10, 12));
        assertThat(crossBoundary.samePart()).endsWith(8 * MINUTE, 4 * MINUTE);
    }

    @Test
    void skipsGapsAndDuplicatesAndKeepsTheOriginalBudget() {
        var windows = minutes(0, 1, 2, 4, 5, 6, 7).stream()
                .map(start -> new Window(start, new float[]{1}, 100)).toList();
        var experiment = new NeighborRecallExperiment(8 * MINUTE, windows);
        var trial = experiment.compare(minutes(0, 2, 4, 7, 6));
        assertThat(trial.plain()).isEqualTo(minutes(0, 2, 4, 1, 5));
        assertThat(trial.samePart()).isEqualTo(trial.plain());
        assertThat(experiment.compare(minutes(1, 2)).samePart()).isEqualTo(minutes(1, 2));
        assertThatThrownBy(() -> experiment.compare(minutes(0, 3))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> experiment.compare(minutes(2, 2))).isInstanceOf(IllegalArgumentException.class);
    }

    private static List<Long> minutes(int... indices) {
        return Arrays.stream(indices).mapToObj(i -> i * MINUTE).toList();
    }
}
