package com.ticketing.agent.search;

import com.ticketing.agent.domain.repository.EventTagRepository;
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
 * <p>overture-mcp is the first: the user's AI app turns "something lively" into
 * {@code high-energy-crowd} itself, so it needs the reviewed facts and neither
 * of the local models.
 */
@Service
@RequiredArgsConstructor
public class EventLabels {

    private final EventTagRepository eventTagRepository;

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
}
