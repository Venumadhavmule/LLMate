package com.llmate.routing;

import com.llmate.routing.AdaptiveBandit.Cell;
import com.llmate.routing.AdaptiveBandit.RequestType;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class AdaptiveBanditTest {

    @Test
    void coldStartPriorFollowsTierAndStrengths() {
        Cell tier1 = AdaptiveBandit.initialCell(1, List.of(), RequestType.WRITING);
        assertThat(tier1.mean()).isCloseTo(0.3, within(1e-9));
        assertThat(tier1.alpha() + tier1.beta()).isCloseTo(10.0, within(1e-9));
        assertThat(tier1.totalSamples()).isZero();
        assertThat(AdaptiveBandit.initialCell(1, List.of(RequestType.WRITING), RequestType.WRITING).mean()).isCloseTo(0.6, within(1e-9));
        assertThat(AdaptiveBandit.initialCell(1, List.of(RequestType.WRITING), RequestType.CODE_GENERATION).mean()).isCloseTo(0.3, within(1e-9));
        // 0.7 + 0.3 is capped at 0.95
        assertThat(AdaptiveBandit.initialCell(3, List.of(RequestType.WRITING), RequestType.WRITING).mean()).isCloseTo(0.95, within(1e-9));
        assertThatThrownBy(() -> AdaptiveBandit.initialCell(4, List.of(), RequestType.GENERAL)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deltaIsDroppedAboveTheSampleCap() {
        Cell c = new Cell(100, 90);
        assertThat(AdaptiveBandit.applyDelta(c, 1, 0)).isEqualTo(new Cell(101, 90));
        assertThat(AdaptiveBandit.applyDelta(new Cell(100, 99.5), 1, 0)).isEqualTo(new Cell(100, 99.5));
        assertThat(new Cell(105, 15).totalSamples()).isEqualTo(110);
    }

    @Test
    void sampleMeanMatchesTheBetaMean() {
        Random rng = new Random(42);
        for (Cell c : List.of(new Cell(7, 3), new Cell(0.5, 0.5), new Cell(3, 12))) {
            double sum = 0;
            int n = 20_000;
            for (int i = 0; i < n; i++) {
                double s = AdaptiveBandit.thompsonSample(c, rng);
                assertThat(s).isBetween(0.0, 1.0);
                sum += s;
            }
            assertThat(sum / n).isCloseTo(c.mean(), within(0.01));
        }
    }

    @Test
    void costNormalizationAndScore() {
        assertThat(AdaptiveBandit.normalizedCost(1.0, List.of(1.0, 3.0))).isEqualTo(1.0);
        assertThat(AdaptiveBandit.normalizedCost(3.0, List.of(1.0, 3.0))).isEqualTo(0.0);
        assertThat(AdaptiveBandit.normalizedCost(2.0, List.of(2.0, 2.0))).isEqualTo(0.5);
        assertThat(AdaptiveBandit.normalizedCost(2.0, List.of())).isEqualTo(0.5);
        assertThat(AdaptiveBandit.score(0.8, 1.0, List.of(1.0, 3.0), 0.7, 0.3)).isCloseTo(0.86, within(1e-9));
    }

    @Test
    void pickBestPrefersTheProvenCheaperModelAndExploresTheUncertainOne() {
        Map<String, Cell> cells = new LinkedHashMap<>();
        cells.put("strong", new Cell(95, 5));
        cells.put("weak", new Cell(5, 95));
        Map<String, Double> costs = Map.of("strong", 1.0, "weak", 1.0);
        Random rng = new Random(7);
        int strong = 0;
        for (int i = 0; i < 200; i++) {
            if (AdaptiveBandit.pickBest(cells, costs, 0.7, 0.3, rng).equals("strong")) strong++;
        }
        assertThat(strong).isEqualTo(200);

        // equal quality: the cheaper model wins on the cost term
        Map<String, Cell> equal = new LinkedHashMap<>();
        equal.put("pricey", new Cell(50, 50));
        equal.put("cheap", new Cell(50, 50));
        int cheap = 0;
        for (int i = 0; i < 400; i++) {
            if (AdaptiveBandit.pickBest(equal, Map.of("pricey", 10.0, "cheap", 1.0), 0.7, 0.3, rng).equals("cheap")) cheap++;
        }
        assertThat(cheap).isGreaterThan(380);

        assertThatThrownBy(() -> AdaptiveBandit.pickBest(Map.of(), Map.of(), 0.7, 0.3, rng)).isInstanceOf(IllegalArgumentException.class);
    }
}
