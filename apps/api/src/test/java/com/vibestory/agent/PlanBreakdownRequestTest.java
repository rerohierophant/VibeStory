package com.vibestory.agent;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PlanBreakdownRequestTest {
    @Test void preservesRequestedCountsAndLetsNewInstructionsOverrideTheSource() {
        assertThat(PlanBreakdownRequest.resolve("做成三集，每集5个分镜", "", null, null))
            .isEqualTo(new PlanBreakdownRequest(true, 5));
        assertThat(PlanBreakdownRequest.resolve("每集5个分镜", "每集改为十二个镜头", null, null))
            .isEqualTo(new PlanBreakdownRequest(true, 12));
        assertThat(PlanBreakdownRequest.resolve("每集5个分镜", "不要拆分镜", null, null))
            .isEqualTo(new PlanBreakdownRequest(false, null));
        assertThat(PlanBreakdownRequest.resolve("只是一段故事", "按刚才的安排做", true, 6))
            .isEqualTo(new PlanBreakdownRequest(true, 6));
        var previous = new PlanBreakdownRequest(true, 5);
        assertThat(PlanBreakdownRequest.resolve("只是一段故事", "把结尾改得更悬疑", null, null, previous)).isEqualTo(previous);
        assertThat(PlanBreakdownRequest.resolve("只是一段故事", "每集改为七个分镜", null, null, previous))
            .isEqualTo(new PlanBreakdownRequest(true, 7));
        assertThat(PlanBreakdownRequest.resolve("每集5个分镜", "继续改剧情", null, null, new PlanBreakdownRequest(false, null)))
            .isEqualTo(new PlanBreakdownRequest(false, null));
    }

    @Test void doesNotInferAShotRequestFromEpisodeCountOrAllowOutOfRangeCounts() {
        assertThat(PlanBreakdownRequest.resolve("做成三集", "", null, null).enabled()).isFalse();
        assertThatThrownBy(() -> PlanBreakdownRequest.resolve("每集301个分镜", "", null, null))
            .hasMessageContaining("1 至 300");
    }
}
