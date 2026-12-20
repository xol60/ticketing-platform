package com.ticketing.agent.search;

import com.ticketing.agent.domain.repository.EventTagRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EventLabelsTest {

    @Test
    void groupsTheTagsByEventAndDim() {
        EventTagRepository repository = mock(EventTagRepository.class);
        when(repository.findApprovedLabels()).thenReturn(List.of(
                new Object[]{"e1", "format", "live-music-concert"},
                new Object[]{"e1", "scale", "broadcast-audience"},
                new Object[]{"e1", "scale", "stadium-crowd"},
                new Object[]{"e2", "format", "staged-drama"}));

        assertThat(new EventLabels(repository).byEvent()).isEqualTo(Map.of(
                "e1", Map.of("format", List.of("live-music-concert"),
                        "scale", List.of("broadcast-audience", "stadium-crowd")),
                "e2", Map.of("format", List.of("staged-drama"))));
    }
}
