package com.ticketing.agent.search;

import com.ticketing.agent.domain.repository.EventTagRepository;
import com.ticketing.agent.domain.repository.TagRepository;
import com.ticketing.agent.vector.EmbeddingService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class EventLabelsTest {

    private final EventTagRepository eventTags = mock(EventTagRepository.class);
    private final TagRepository tags = mock(TagRepository.class);
    private final EmbeddingService embeddings = mock(EmbeddingService.class);
    private final EventLabels labels = new EventLabels(eventTags, tags, embeddings);

    @Test
    void groupsTheTagsByEventAndDim() {
        when(eventTags.findApprovedLabels()).thenReturn(List.of(
                new Object[]{"e1", "format", "live-music-concert"},
                new Object[]{"e1", "scale", "broadcast-audience"},
                new Object[]{"e1", "scale", "stadium-crowd"},
                new Object[]{"e2", "format", "staged-drama"}));

        assertThat(labels.byEvent()).isEqualTo(Map.of(
                "e1", Map.of("format", List.of("live-music-concert"),
                        "scale", List.of("broadcast-audience", "stadium-crowd")),
                "e2", Map.of("format", List.of("staged-drama"))));
    }

    @Test
    void offersTheFiveNearestTagsWithTheirMeaning() {
        when(embeddings.embedQuery("lively")).thenReturn("[1]");
        when(tags.findNearest("[1]", 5)).thenReturn(List.of(
                new Object[]{"stadium-crowd", "Tens of thousands of people.", 0.55},
                new Object[]{"high-energy-crowd", "Loud and fast.", 0.52}));

        assertThat(labels.nearest("lively")).containsExactly(
                new EventLabels.Candidate("stadium-crowd", "Tens of thousands of people.", 0.55),
                new EventLabels.Candidate("high-energy-crowd", "Loud and fast.", 0.52));
    }

    @Test
    void refusesATextThatIsEmptyOrTooLongWithoutAskingTheModel() {
        for (String text : List.of(" ", "x".repeat(501))) {
            assertThatThrownBy(() -> labels.nearest(text))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(embeddings);
    }
}
