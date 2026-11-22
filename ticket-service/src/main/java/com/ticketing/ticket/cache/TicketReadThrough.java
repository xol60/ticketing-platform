package com.ticketing.ticket.cache;

import com.ticketing.ticket.domain.repository.TicketRepository;
import com.ticketing.ticket.dto.response.TicketResponse;
import com.ticketing.ticket.mapper.TicketMapper;
import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * How an L1 entry is built: from L2 if it has it, else from the database
 * (and then written to L2).
 *
 * <p>An L1 entry is built in two places, and both call this class:
 * <ul>
 *   <li>a miss, through the {@code @Cacheable} method on the request thread;
 *   <li>a background refresh, through the Caffeine loader in
 *       {@link com.ticketing.ticket.config.CacheConfig}, on a refresh thread.
 * </ul>
 * Keeping the logic here, once, is what stops the two from drifting apart.
 * Each method opens its own read-only transaction, because a refresh thread
 * has none from a caller.
 */
@Component
@RequiredArgsConstructor
public class TicketReadThrough {

    private final TicketL2Cache    l2;
    private final TicketRepository ticketRepository;
    private final TicketMapper     ticketMapper;

    /** @throws EntityNotFoundException if the ticket does not exist */
    @Transactional(readOnly = true)
    public TicketResponse ticket(String ticketId) {
        Optional<TicketResponse> cached = l2.ticket(ticketId);
        if (cached.isPresent()) {
            return cached.get();
        }
        TicketResponse ticket = ticketRepository.findById(ticketId)
                .map(ticketMapper::toResponse)
                .orElseThrow(() -> new EntityNotFoundException("Ticket not found: " + ticketId));
        l2.putTicket(ticketId, ticket);
        return ticket;
    }

    /** An empty list is a valid answer (no tickets yet) and is cached like any other. */
    @Transactional(readOnly = true)
    public List<TicketResponse> eventTickets(String eventId) {
        Optional<List<TicketResponse>> cached = l2.eventTickets(eventId);
        if (cached.isPresent()) {
            return cached.get();
        }
        List<TicketResponse> tickets = ticketRepository.findByEventId(eventId).stream()
                .map(ticketMapper::toResponse)
                .toList();
        l2.putEventTickets(eventId, tickets);
        return tickets;
    }
}
