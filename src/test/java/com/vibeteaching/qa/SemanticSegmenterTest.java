package com.vibeteaching.qa;

import com.vibeteaching.qa.SemanticBoundaries.Valley;
import com.vibeteaching.qa.SemanticSegmenter.Part;
import com.vibeteaching.qa.SemanticSegmenter.Window;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.vibeteaching.qa.SemanticBoundaries.detect;
import static com.vibeteaching.qa.SemanticSegmenter.MINUTE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class SemanticSegmenterTest {
    private static final float[] A = {1, 0, 0};
    private static final float[] B = {0, 1, 0};
    private static final float[] C = {0, 0, 1};

    @Test
    void climbsToNearbyPeaksInTheFourteenMinuteExample() {
        var valleys = detect(.86, .90, .82, .65, .80, .88, .78, .70, .69, .65, .68, .70, .71);
        assertThat(valleys).extracting(Valley::cut).containsExactly(4, 10);
        assertThat(valleys.get(0).depth()).isCloseTo(.24, within(1e-10));
        assertThat(valleys.get(1).depth()).isCloseTo(.145, within(1e-10));
    }

    @Test
    void stopsAfterFiveStepsOrAtTheFirstDeclineAndCollapsesFlatBottoms() {
        var valleys = detect(.99, .80, .79, .78, .77, .76, .40, .70, .69, .98);
        assertThat(valleys).extracting(Valley::cut).containsExactly(7, 9);
        assertThat(valleys.get(0).depth()).isCloseTo(.35, within(1e-10));
        assertThat(valleys.get(1).depth()).isCloseTo(.15, within(1e-10));
        assertThat(detect(.9, .9, .9, .4, .4, .9, .9, .9))
                .extracting(Valley::cut).containsExactly(4);
        assertThat(detect(.9, .9, .9, .89, .9, .9, .9)).isEmpty();
    }

    @Test
    void typicalFluctuationsRaiseTheThresholdForTheSameDip() {
        assertThat(detect(.80, .80, .80, .65, .80, .80, .80)).hasSize(1);
        assertThat(detect(.60, .70, .80, .65, .80, .70, .60)).isEmpty();
    }

    @Test
    void findsTopicChangesFromThreeWindowMeansAndHonorsThePartBudget() {
        var windows = topics(4, 4, 4);
        double[] scores = SemanticBoundaries.similarities(windows);
        assertThat(scores[2]).isCloseTo(1 / Math.sqrt(5), within(1e-10));
        assertThat(scores[3]).isZero();
        assertThat(new SemanticSegmenter(12 * MINUTE, 100).segment(windows))
                .extracting(Part::to).containsExactly(4, 8, 12);
        assertThat(new SemanticSegmenter(12 * MINUTE, 100, 2).segment(windows))
                .extracting(Part::to).containsExactly(4, 12);
    }

    @Test
    void fourMinutesCanStillSplitWhenTheOnlyTwoChangesBelongToTheSameValley() {
        var segmenter = new SemanticSegmenter(4 * MINUTE, 100);
        assertThat(segmenter.segment(topics(2, 2))).extracting(Part::to).containsExactly(2, 4);
        assertThat(segmenter.segment(topics(4))).extracting(Part::to).containsExactly(4);
        assertThat(detect(.80, .79, .80)).isEmpty();
    }

    @Test
    void retainsASubtleTopicChangeEvenWhenItsCosineIsHigh() {
        var windows = topics(7, 6, 7);
        for (int i = 7; i < 13; i++) {
            windows.set(i, new Window(i * MINUTE, new float[]{.8f, .6f, 0}, 1));
        }
        double[] scores = SemanticBoundaries.similarities(windows);
        assertThat(scores[6]).isCloseTo(.80, within(1e-6));
        assertThat(detect(scores)).extracting(Valley::cut).containsExactly(13, 7);
        assertThat(new SemanticSegmenter(20 * MINUTE, 100).segment(windows))
                .extracting(Part::to).containsExactly(7, 13, 20);
    }

    @Test
    void movesCutsWhenTheDeepestValleyWouldLeaveAnOversizedRemainder() {
        var windows = topics(6, 4, 6);
        assertThat(new SemanticSegmenter(16 * MINUTE, 100, 2).segment(windows))
                .extracting(Part::to).containsExactly(8, 16);
        assertThat(new SemanticSegmenter(16 * MINUTE, 100, 3).segment(windows))
                .extracting(Part::to).containsExactly(6, 10, 16);
    }

    @Test
    void doesNotInventTopicsAndBalancesForcedCutsEvenWithAPartialLastMinute() {
        assertThat(new SemanticSegmenter(60 * MINUTE, 100).preferredMaxParts()).isEqualTo(15);
        assertThat(new SemanticSegmenter(60 * MINUTE, 100).segment(topics(60))).hasSize(8)
                .allSatisfy(part -> assertThat(part.endMs() - part.startMs()).isBetween(7 * MINUTE, 8 * MINUTE));
        long duration = 8 * MINUTE + 500;
        assertThat(new SemanticSegmenter(duration, 100).segment(topics(9))).containsExactly(
                new Part(0, 4, 0, 4 * MINUTE, 4),
                new Part(4, 9, 4 * MINUTE, duration, 5));
        assertThat(new SemanticSegmenter(1000, 1).segment(topics(1)))
                .containsExactly(new Part(0, 1, 0, 1000, 1));
        assertThat(new SemanticSegmenter(1000, 1).segment(List.of())).isEmpty();
    }

    @Test
    void neverBridgesMissingMinutesOrUsesTheirVectorsAsContext() {
        List<Window> windows = List.of(new Window(MINUTE, A, 1), new Window(2 * MINUTE, A, 1),
                new Window(6 * MINUTE, B, 1), new Window(7 * MINUTE, B, 1));
        assertThat(SemanticBoundaries.similarities(windows)).containsExactly(1, Double.NaN, 1);
        assertThat(new SemanticSegmenter(9 * MINUTE, 10, 1).segment(windows)).containsExactly(
                new Part(0, 2, MINUTE, 3 * MINUTE, 2),
                new Part(2, 4, 6 * MINUTE, 8 * MINUTE, 2));
    }

    @Test
    void tokenLimitOverridesTheCountAndAnOversizedWindowIsNeverTruncated() {
        var segmenter = new SemanticSegmenter(6 * MINUTE, 3, 1);
        List<Window> windows = List.of(new Window(0, A, 1), new Window(MINUTE, A, 2),
                new Window(2 * MINUTE, A, 3), new Window(3 * MINUTE, A, 2), new Window(4 * MINUTE, A, 1));
        assertThat(segmenter.segment(windows)).containsExactly(
                new Part(0, 2, 0, 2 * MINUTE, 3),
                new Part(2, 3, 2 * MINUTE, 3 * MINUTE, 3),
                new Part(3, 5, 3 * MINUTE, 5 * MINUTE, 3));
        assertThatThrownBy(() -> segmenter.segment(List.of(new Window(0, A, 4))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Token");
    }

    @Test
    void rejectsIncompatibleInputsAndHandlesCancellingMeans() {
        var segmenter = new SemanticSegmenter(5 * MINUTE, 100);
        for (float[] bad : new float[][]{null, {0, 0, 0}, {1}, {1, Float.NaN, 0}}) {
            assertThatThrownBy(() -> segmenter.segment(List.of(new Window(0, A, 1), new Window(MINUTE, bad, 1))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> segmenter.segment(List.of(new Window(MINUTE, A, 1), new Window(0, A, 1))))
                .isInstanceOf(IllegalArgumentException.class);
        var inputs = List.of(new Window(0, A, 1), new Window(MINUTE, new float[]{-1, 0, 0}, 1),
                new Window(2 * MINUTE, B, 1));
        assertThat(segmenter.segment(inputs)).containsExactly(new Part(0, 3, 0, 3 * MINUTE, 3));
    }

    private static List<Window> topics(int... lengths) {
        var windows = new ArrayList<Window>();
        float[][] vectors = {A, B, C};
        for (int i = 0; i < lengths.length; i++) {
            for (int j = 0; j < lengths[i]; j++) windows.add(new Window(windows.size() * MINUTE, vectors[i], 1));
        }
        return windows;
    }
}
