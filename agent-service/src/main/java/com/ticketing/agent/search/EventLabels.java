package com.ticketing.agent.search;

import com.ticketing.agent.domain.repository.EventTagRepository;
import com.ticketing.agent.domain.repository.TagRepository;
import com.ticketing.agent.vector.EmbeddingService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The approved tags of every event, for callers that bring their own model.
 *
 * <p>overture-mcp is the first: {@link #nearest} finds the tags that "something
 * lively" may mean, the user's AI app chooses one of them, and {@link #byEvent}
 * says which events carry it. Only the embedding model is needed.
 */
@Service
@RequiredArgsConstructor
public class EventLabels {

    private static final int MAX_TEXT_LENGTH = 500;
    /**
     * On 38 short wishes that a tag covers, the right tag came first 35 times,
     * and was always among the first five.
     */
    private static final int CANDIDATES = 5;

    private final EventTagRepository eventTagRepository;
    private final TagRepository      tagRepository;
    private final EmbeddingService   embeddings;

    /**
     * @param meaning the definition a reviewer wrote, which is what to choose by
     * @param score   how close the meanings are: 1 is the same
     */
    public record Candidate(String label, String meaning, double score) {}

    /**
     * Event id → dim → tag slugs. An event missing here, or a dim missing from
     * an event, means nobody has labelled it — not that the answer is no.
     */
    public Map<String, Map<String, List<String>>> byEvent() {
        Map<String, Map<String, List<String>>> labels = new HashMap<>();
        for (Object[] row : eventTagRepository.findApprovedLabels()) {
            labels.computeIfAbsent((String) row[0], id -> new TreeMap<>())
                    .computeIfAbsent((String) row[1], dim -> new ArrayList<>())
                    .add((String) row[2]);
        }
        return labels;
    }

    /**
     * The tags closest in meaning to {@code text}, best first.
     *
     * <p>Candidates, not an answer: there always are some, even for a text that
     * no tag covers, and for a word or two the score does not tell right from
     * wrong. The caller has to choose one, or none.
     */
    public List<Candidate> nearest(String text) {
        if (text.isBlank() || text.length() > MAX_TEXT_LENGTH) {
            throw new IllegalArgumentException(
                    "text must have 1 to " + MAX_TEXT_LENGTH + " characters");
        }
        return tagRepository.findNearest(embeddings.embedQuery(text), CANDIDATES).stream()
                .map(row -> new Candidate(
                        (String) row[0], (String) row[1], ((Number) row[2]).doubleValue()))
                .toList();
    }
}
