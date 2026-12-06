package com.ticketing.ticket.service;

import com.ticketing.common.events.*;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.ticket.cache.TicketL2Cache;
import com.ticketing.ticket.cache.TicketReadThrough;
import com.ticketing.ticket.client.PricingClient;
import com.ticketing.ticket.domain.model.Ticket;
import com.ticketing.ticket.domain.model.TicketStatus;
import com.ticketing.ticket.domain.repository.EventRepository;
import com.ticketing.ticket.domain.repository.TicketRepository;
import com.ticketing.ticket.dto.request.CreateTicketBatchRequest;
import com.ticketing.ticket.dto.request.CreateTicketRequest;
import com.ticketing.ticket.dto.request.UpdateTicketRequest;
import com.ticketing.ticket.dto.response.AvailableTicketSummary;
import com.ticketing.ticket.dto.response.AvailableTicketsPage;
import com.ticketing.ticket.dto.response.EventStatusResponse;
import com.ticketing.ticket.dto.response.TicketResponse;
import com.ticketing.ticket.kafka.TicketEventPublisher;
import com.ticketing.ticket.mapper.TicketMapper;
import com.ticketing.ticket.watchdog.EventViewCounter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class TicketService {

    private static final String LOCK_PREFIX    = "ticket:lock:";
    private static final Duration LOCK_TTL    = Duration.ofSeconds(30);

    /**
     * How long a saga may legitimately hold a ticket in RESERVED status.
     * Must cover the worst-case saga path:
     *   30 s  price-confirm window
     * +  7 s  payment retries (3×)
     * +  5 s  Kafka hops and processing
     * = ~42 s actual max
     *
     * We set 120 s (3× margin) to absorb slow payment gateways, GC pauses,
     * and any other delays while still releasing truly stuck tickets quickly.
     * The watchdog releases a ticket only AFTER ticket.reservedUntil passes,
     * so this constant is the single source of truth for the safety window.
     */
    private static final Duration RESERVATION_TIMEOUT = Duration.ofSeconds(120);

    /**
     * How long the watchdog waits past {@code reservedUntil} before releasing.
     *
     * <p>{@code reservedUntil} travels to payment-service as the charge deadline:
     * no charge attempt starts after it. One that started just before it can still
     * be waiting on the payment gateway, so the ticket stays held a while longer;
     * otherwise that buyer would be charged for a ticket already let go, then
     * refunded. Must exceed the longest gateway call plus the trip back through
     * Kafka and the saga.
     */
    static final Duration CHARGE_GRACE = Duration.ofSeconds(60);

    private final TicketRepository      ticketRepository;
    private final TicketMapper          ticketMapper;
    private final TicketEventPublisher  eventPublisher;
    private final RedisTemplate<String, String> redisTemplate;
    private final EventRepository        eventRepository;
    private final TransactionTemplate   txTemplate;
    private final PricingClient         pricingClient;
    private final EventViewCounter      viewCounter;
    private final TicketL2Cache         l2Cache;
    private final TicketReadThrough     readThrough;

    // ── CRUD ─────────────────────────────────────────────────────────────────

    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "tickets-event", key = "#request.eventId")
    })
    public TicketResponse createTicket(CreateTicketRequest request) {
        if (ticketRepository.existsByEventIdAndSectionAndRowAndSeat(
                request.getEventId(), request.getSection(),
                request.getRow(), request.getSeat())) {
            throw new IllegalArgumentException(
                "Ticket already exists for event=%s section=%s row=%s seat=%s"
                    .formatted(request.getEventId(), request.getSection(),
                               request.getRow(), request.getSeat()));
        }
        Ticket ticket = ticketMapper.toEntity(request);
        ticket.setStatus(TicketStatus.AVAILABLE);
        TicketResponse response = ticketMapper.toResponse(ticketRepository.save(ticket));
        l2Cache.evictEvent(request.getEventId());
        return response;
    }

    /**
     * Bulk-create tickets from a seat-range definition.
     * Expands (rowStart..rowEnd) × (seatStart..seatEnd) and skips any seat
     * that already exists for the given event + section combination.
     * Uses a single {@code saveAll()} call for efficiency.
     */
    @Transactional
    @CacheEvict(value = "tickets-event", key = "#request.eventId")
    public List<TicketResponse> createTicketsBatch(CreateTicketBatchRequest request) {

        // ── 1. Generate row list ─────────────────────────────────────────────
        List<String> rows = generateRowRange(request.getRowStart(), request.getRowEnd());

        // ── 2. Generate seat list ────────────────────────────────────────────
        List<String> seats = new ArrayList<>();
        for (int s = request.getSeatStart(); s <= request.getSeatEnd(); s++) {
            seats.add(String.valueOf(s));
        }

        // ── 3. Build a set of existing (row:seat) keys for this event/section.
        //       Uses a projection query — only fetches row + seat columns,
        //       not full Ticket entities, which is much lighter for large events.
        String section = nullIfBlank(request.getSection());
        List<TicketRepository.SeatKey> seatKeys = (section == null)
                ? ticketRepository.findSeatKeysByEventIdAndSectionNull(request.getEventId())
                : ticketRepository.findSeatKeysByEventIdAndSection(request.getEventId(), section);
        Set<String> existing = seatKeys.stream()
                .map(sk -> dupKey(sk.getRow(), sk.getSeat()))
                .collect(Collectors.toSet());

        // ── 4. Build new Ticket entities, skipping duplicates ────────────────
        List<Ticket> toSave = new ArrayList<>();
        for (String row : rows) {
            String normalizedRow = nullIfBlank(row);
            for (String seat : seats) {
                if (!existing.contains(dupKey(normalizedRow, seat))) {
                    Ticket t = Ticket.builder()
                            .eventId(request.getEventId())
                            .eventName(request.getEventName())
                            .section(section)
                            .row(normalizedRow)
                            .seat(seat)
                            .facePrice(request.getFacePrice())
                            .status(TicketStatus.AVAILABLE)
                            .build();
                    toSave.add(t);
                }
            }
        }

        if (toSave.isEmpty()) {
            log.info("Batch insert: all {} potential seats already exist for event={}",
                     rows.size() * seats.size(), request.getEventId());
            return List.of();
        }

        // ── 5. Persist in one shot + evict L2 event cache ────────────────────
        List<Ticket> saved = ticketRepository.saveAll(toSave);
        l2Cache.evictEvent(request.getEventId());

        log.info("Batch insert: created {} tickets for event={} section={}",
                 saved.size(), request.getEventId(), request.getSection());

        return saved.stream().map(ticketMapper::toResponse).collect(Collectors.toList());
    }

    // ── Range-generation helpers ─────────────────────────────────────────────

    /**
     * Expands a row range:
     * <ul>
     *   <li>"A"–"D"  → ["A","B","C","D"]  (single-letter alphabetical)</li>
     *   <li>"1"–"5"  → ["1","2","3","4","5"] (numeric)</li>
     *   <li>null/blank for both → [""] (no row dimension)</li>
     * </ul>
     */
    private List<String> generateRowRange(String rowStart, String rowEnd) {
        boolean hasRange = rowStart != null && !rowStart.isBlank()
                        && rowEnd   != null && !rowEnd.isBlank();
        if (!hasRange) {
            return List.of("");   // single iteration, row will be stored as null
        }

        // Detect alphabetical vs numeric range
        boolean alphabetic = rowStart.length() == 1 && Character.isLetter(rowStart.charAt(0))
                          && rowEnd.length()   == 1 && Character.isLetter(rowEnd.charAt(0));
        List<String> result = new ArrayList<>();
        if (alphabetic) {
            char from = Character.toUpperCase(rowStart.charAt(0));
            char to   = Character.toUpperCase(rowEnd.charAt(0));
            if (from > to) { char tmp = from; from = to; to = tmp; }   // normalise order
            for (char c = from; c <= to; c++) {
                result.add(String.valueOf(c));
            }
        } else {
            // Numeric strings
            int from = Integer.parseInt(rowStart.strip());
            int to   = Integer.parseInt(rowEnd.strip());
            if (from > to) { int tmp = from; from = to; to = tmp; }
            for (int i = from; i <= to; i++) {
                result.add(String.valueOf(i));
            }
        }
        return result;
    }

    /** Composite key used for duplicate detection. */
    private static String dupKey(String row, String seat) {
        return (row == null ? "" : row) + ":" + seat;
    }

    private static String nullIfBlank(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    /**
     * One ticket: L1 (Caffeine) → L2 (Redis) → DB. L2 and DB are read by
     * {@link TicketReadThrough}, which the L1 background refresh also calls.
     *
     * <p>sync=true: on an L1 miss, concurrent callers for the same id wait for
     * one load instead of each running it (per pod). A hot entry rarely gets
     * that far: it is refreshed in the background before it expires (CacheConfig).
     */
    @Cacheable(value = "tickets", key = "#id", sync = true)
    public TicketResponse getTicket(String id) {
        return readThrough.ticket(id);
    }

    /**
     * Every ticket of an event: L1 → L2 → DB, as {@link #getTicket}. An empty
     * list is cached like any other answer.
     */
    @Cacheable(value = "tickets-event", key = "#eventId", sync = true)
    public List<TicketResponse> getTicketsByEvent(String eventId) {
        return readThrough.eventTickets(eventId);
    }

    @Transactional(readOnly = true)
    public List<TicketResponse> getAvailableTickets(String eventId) {
        return ticketRepository.findByEventIdAndStatus(eventId, TicketStatus.AVAILABLE).stream()
                .map(ticketMapper::toResponse)
                .collect(Collectors.toList());
    }

    /**
     * Public ticket-list endpoint for the event-detail page (the page a user lands
     * on after clicking a search result). Returns one page of AVAILABLE tickets
     * with their effective (surge-adjusted) prices already applied.
     *
     * <h3>Why this method exists separately from {@link #getAvailableTickets(String)}</h3>
     *
     * <p>{@code getAvailableTickets} hydrates the full {@link Ticket} entity (~17 columns)
     * and returns the heavy {@link TicketResponse} DTO — fine for internal callers, but
     * wasteful for a public browse endpoint that only needs id/section/row/seat/price.
     * This method uses a projection (5 columns) and a paged query, so a hot event with
     * tens of thousands of available seats serves a page in well under 10ms.
     *
     * <h3>The pricing N+1 problem and how we avoid it</h3>
     *
     * <p>Pricing is dynamic — the surge multiplier can change every 30s. A naive
     * implementation that called pricing-service once per ticket would, on a single
     * page render of 50 tickets, fire 50 HTTP calls. Under modest browse load (say
     * 200 req/s) that explodes to 10k req/s of pricing traffic for what is fundamentally
     * a "read one number" operation.
     *
     * <p>Crucially the surge multiplier is <em>per-event</em>, not per-ticket — every
     * available ticket for event X at time T sees the same multiplier. So we issue
     * ONE call to pricing-service per page, multiply locally, and let the Caffeine
     * {@code event-multiplier} cache (TTL = 30s, matching pricing-service's recalc
     * cadence) collapse repeated lookups to at most one upstream call per event per
     * 30 seconds — independent of browse traffic.
     *
     * <p>If pricing-service is unreachable {@link PricingClient} returns
     * {@link java.util.Optional#empty()}; we fall back to {@code multiplier = 1.0}
     * (face price) rather than failing the browse request. The UI can still render
     * tickets — they just don't show the surge banner.
     */
    @Transactional(readOnly = true)
    public AvailableTicketsPage listAvailableTicketsByEvent(String eventId, int page, int size) {

        // ── 0. View-counter: feed the hotness watchdog ────────────────────────
        // Counts this view in the event's current 10 s bucket. Never throws:
        // a Redis hiccup costs hot detection, not the browse request.
        viewCounter.record(eventId);

        // ── 1. One paginated DB query (interface projection, index-only scan) ──
        List<TicketRepository.PublicTicketRow> rows = ticketRepository
                .findPublicByEventIdAndStatus(eventId, TicketStatus.AVAILABLE,
                        PageRequest.of(page, size));

        // ── 2. One pricing lookup for the whole page (Caffeine-cached, 30s TTL) ──
        BigDecimal multiplier = pricingClient.getCurrentMultiplier(eventId)
                .orElse(BigDecimal.ONE);

        // ── 3. One count query for pagination controls ────────────────────────
        long totalAvailable = ticketRepository.countByEventIdAndStatus(
                eventId, TicketStatus.AVAILABLE);

        // ── 4. Map rows → DTOs with effective price applied locally ───────────
        List<AvailableTicketSummary> tickets = rows.stream()
                .map(r -> AvailableTicketSummary.builder()
                        .id(r.getId())
                        .section(r.getSection())
                        .row(r.getRow())
                        .seat(r.getSeat())
                        .facePrice(r.getFacePrice())
                        .effectivePrice(
                                r.getFacePrice()
                                 .multiply(multiplier)
                                 .setScale(2, RoundingMode.HALF_UP))
                        .build())
                .collect(Collectors.toList());

        return AvailableTicketsPage.builder()
                .eventId(eventId)
                .surgeMultiplier(multiplier)
                .totalAvailable((int) Math.min(totalAvailable, Integer.MAX_VALUE))
                .size(size)
                .page(page)
                .tickets(tickets)
                .build();
    }


    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "tickets",       key = "#id"),
        @CacheEvict(value = "tickets-event", key = "#result.eventId", condition = "#result != null")
    })
    public TicketResponse updateTicket(String id, UpdateTicketRequest request) {
        Ticket ticket = findOrThrow(id);
        ticketMapper.updateEntityFromRequest(request, ticket);
        TicketResponse response = ticketMapper.toResponse(ticketRepository.save(ticket));
        l2Cache.evict(id, response.getEventId());
        return response;
    }

    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "tickets",       key = "#id"),
        @CacheEvict(value = "tickets-event", allEntries = true)
    })
    public void deleteTicket(String id) {
        Ticket ticket = findOrThrow(id);
        if (ticket.getStatus() == TicketStatus.RESERVED || ticket.getStatus() == TicketStatus.CONFIRMED) {
            throw new IllegalStateException("Cannot delete a %s ticket".formatted(ticket.getStatus()));
        }
        l2Cache.evict(id, ticket.getEventId());
        ticketRepository.delete(ticket);
    }

    // ── Stuck-reservation watchdog ───────────────────────────────────────────

    /**
     * Called by {@link com.ticketing.ticket.watchdog.TicketReleaseWatchdog} every 60 s.
     *
     * <p>Releases every RESERVED ticket whose {@code reservedUntil} passed more than
     * {@link #CHARGE_GRACE} ago. By then payment-service has stopped starting
     * charges for it (the deadline) and any charge started before the deadline has
     * had time to come back, so no buyer is charged for a ticket released here.
     *
     * <p>Contrast with the previous age-based approach ({@code reservedAt < now - threshold}):
     * that could release a ticket while payment was still in flight if the payment
     * gateway was slow (>60 s), causing an unnecessary refund of a successful charge.
     */
    @Transactional
    public int releaseStuckReservations(java.time.Instant now) {
        List<Ticket> stuck = ticketRepository.findByStatusAndReservedUntilBefore(
                TicketStatus.RESERVED, now.minus(CHARGE_GRACE));

        if (stuck.isEmpty()) return 0;

        log.warn("Watchdog: found {} ticket(s) past their reservedUntil deadline (now={})",
                stuck.size(), now);

        for (Ticket ticket : stuck) {
            String orderId = ticket.getLockedByOrderId();
            String sagaId  = ticket.getLockedBySagaId();   // read before release() clears it
            log.warn("Watchdog releasing: ticketId={} orderId={} sagaId={} reservedUntil={}",
                    ticket.getId(), orderId, sagaId, ticket.getReservedUntil());

            ticket.release();
            ticketRepository.save(ticket);
            l2Cache.evict(ticket.getId(), ticket.getEventId());

            // Tell the saga, so it cancels the payment and fails the order. The
            // saga looks its state up by sagaId, which is NOT the orderId: order-service
            // draws two separate UUIDs. Addressed to the orderId, the saga found no
            // state, ignored the event and later charged for this released ticket.
            if (sagaId == null) {
                log.warn("Watchdog: ticket {} has no saga id (reserved before V8), the saga will not hear of this release",
                        ticket.getId());
            }
            eventPublisher.publishReleased(new com.ticketing.common.events.TicketReleasedEvent(
                    null, sagaId,
                    ticket.getId(), orderId,
                    ticket.getEventId(), "WATCHDOG_STUCK_RESERVATION"));
        }

        log.warn("Watchdog released {} stuck reservation(s)", stuck.size());
        return stuck.size();
    }

    // ── Saga command handlers ────────────────────────────────────────────────

    /**
     * Reserve a ticket for an order.
     *
     * <h3>Two-layer non-blocking concurrency control</h3>
     * <ol>
     *   <li><b>Redis SETNX</b> — fast-fail under contention without writing to the DB.
     *       Two pods racing for the same ticket: one wins, the other reads the ticket once
     *       (to rule out a redelivery of the winner's own command) and returns
     *       {@link ErrorCode#TICKET_LOCK_CONFLICT}.</li>
     *   <li><b>JPA {@code @Version}</b> — non-blocking safety net. If a writer somehow
     *       slips past the Redis gate (Redis outage, expired key mid-flight, direct SQL),
     *       the optimistic check on {@code saveAndFlush} fires
     *       {@link OptimisticLockingFailureException}, the transaction rolls back, and we
     *       publish {@link ErrorCode#TICKET_UNAVAILABLE} so the saga compensates.</li>
     * </ol>
     *
     * <p>We deliberately do <em>not</em> use {@code SELECT ... FOR UPDATE} (pessimistic
     * row lock) here. The Kafka consumer concurrency is 10 (matching the partition count);
     * a single pessimistic lock-waiter would tie up 1/10 of the thread pool indefinitely.
     * Both Redis SETNX and {@code @Version} return immediately, so the consumer thread is
     * never blocked.
     *
     * <h3>Tight transactional scope</h3>
     * No {@code @Transactional} on the method — the DB write runs inside a
     * {@link TransactionTemplate} block. External I/O (Redis SETNX, Kafka publish via
     * the hybrid-outbox publisher) runs <em>outside</em> the tx, so a DB connection is
     * held only for the actual UPDATE (~5 ms).
     */
    public void handleReserveCommand(TicketReserveCommand cmd) {
        String lockKey = LOCK_PREFIX + cmd.getTicketId();
        Boolean acquired = redisTemplate.opsForValue()
                .setIfAbsent(lockKey, cmd.getSagaId(), LOCK_TTL);

        if (!Boolean.TRUE.equals(acquired)) {
            // ── Idempotency check #1 — Kafka may have redelivered while the first
            //   delivery is still in flight. SETNX stores cmd.getSagaId() as the value,
            //   so if the current lock holder matches our saga, we're a duplicate of an
            //   in-flight first delivery — silently skip; the first delivery will publish.
            String currentHolder = safeGet(lockKey);
            if (cmd.getSagaId().equals(currentHolder)) {
                log.info("Redelivered ReserveCommand while same saga is still processing — skipping silently sagaId={}",
                        cmd.getSagaId());
                return;
            }

            // ── Idempotency check #3 — not getting the lock does not mean the ticket
            //   is not ours. A redelivery of a command that already succeeded can find
            //   the lock held by another saga, or find it gone between SETNX and GET
            //   above. Only the database knows the owner. Read through txTemplate (a
            //   read-write transaction) so the read goes to master: a readOnly one may
            //   be routed to the replica, which can lag behind the reservation.
            Ticket current = txTemplate.execute(status ->
                    ticketRepository.findById(cmd.getTicketId()).orElse(null));
            if (current != null
                    && cmd.getOrderId().equals(current.getLockedByOrderId())
                    && (current.getStatus() == TicketStatus.RESERVED
                        || current.getStatus() == TicketStatus.CONFIRMED)) {
                log.info("Redelivered ReserveCommand for a ticket this order already holds — republishing reserved sagaId={} status={}",
                        cmd.getSagaId(), current.getStatus());
                eventPublisher.publishReserved(new TicketReservedEvent(
                        cmd.getTraceId(), cmd.getSagaId(),
                        cmd.getTicketId(), cmd.getOrderId(),
                        cmd.getUserId(), current.getEventId(), current.getLockedPrice(),
                        current.getReservedUntil()));
                return;
            }

            log.warn("Could not acquire lock for ticket={} saga={} (held by {})",
                    cmd.getTicketId(), cmd.getSagaId(), currentHolder);
            eventPublisher.publishReleased(new TicketReleasedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getTicketId(), cmd.getOrderId(), null, ErrorCode.TICKET_LOCK_CONFLICT.name()));
            return;
        }

        try {
            // ── Tight DB transaction — read + validate + UPDATE only ──────
            // The version check makes the transaction itself fail, so it is caught
            // outside execute(): TransactionTemplate has rolled it back by then.
            // Caught inside, the transaction would already be marked rollback-only
            // and the commit would throw UnexpectedRollbackException instead.
            AtomicReference<String> eventIdRead = new AtomicReference<>();
            ReserveOutcome outcome;
            try {
              outcome = txTemplate.execute(status -> {
                Ticket ticket = ticketRepository.findById(cmd.getTicketId()).orElse(null);
                if (ticket != null) {
                    eventIdRead.set(ticket.getEventId());
                }

                // ── Idempotency check #2 — Kafka redelivery after the first delivery
                //   already committed but the consumer crashed before sending the manual
                //   ack. The ticket is RESERVED and owned by THIS order — return success
                //   so the post-commit block republishes TicketReservedEvent. Saga sees
                //   the duplicate event and ignores it (it's already past TICKET_RESERVED).
                if (ticket != null
                        && ticket.getStatus() == TicketStatus.RESERVED
                        && cmd.getOrderId().equals(ticket.getLockedByOrderId())) {
                    log.info("Ticket already reserved by this order (idempotent retry) id={} order={}",
                            cmd.getTicketId(), cmd.getOrderId());
                    return ReserveOutcome.idempotentRetry(
                            ticket.getEventId(), ticket.getLockedPrice(), ticket.getReservedUntil());
                }

                if (ticket == null || !ticket.isAvailable()) {
                    String evtId = ticket != null ? ticket.getEventId() : null;
                    return ReserveOutcome.fail(evtId, ErrorCode.TICKET_UNAVAILABLE.name());
                }

                var event = eventRepository.findById(ticket.getEventId()).orElse(null);
                if (event != null && !event.isOpenForSales()) {
                    return ReserveOutcome.fail(ticket.getEventId(), ErrorCode.EVENT_NOT_OPEN.name());
                }

                java.time.Instant deadline = java.time.Instant.now().plus(RESERVATION_TIMEOUT);
                ticket.reserve(cmd.getOrderId(), cmd.getSagaId(), cmd.getUserId(),
                        ticket.getFacePrice(), deadline);
                ticketRepository.saveAndFlush(ticket);    // ← @Version check fires here
                return ReserveOutcome.success(ticket.getEventId(), ticket.getLockedPrice(), deadline);
              });
            } catch (OptimisticLockingFailureException e) {
                // Another writer changed the row after we read it: the ticket is not ours.
                log.warn("Optimistic lock conflict on reserve ticket={} saga={}: {}",
                        cmd.getTicketId(), cmd.getSagaId(), e.getMessage());
                outcome = ReserveOutcome.fail(eventIdRead.get(), ErrorCode.TICKET_UNAVAILABLE.name());
            }

            // ── After tx commits — cache evict + Kafka publish (outside tx) ──
            if (outcome.success) {
                if (!outcome.idempotentRetry) {
                    // Real first-time write — invalidate caches so subsequent reads see fresh state
                    l2Cache.evict(cmd.getTicketId(), outcome.eventId);
                }
                eventPublisher.publishReserved(new TicketReservedEvent(
                        cmd.getTraceId(), cmd.getSagaId(),
                        cmd.getTicketId(), cmd.getOrderId(),
                        cmd.getUserId(), outcome.eventId, outcome.lockedPrice,
                        outcome.deadline));
                if (outcome.idempotentRetry) {
                    log.info("Republished TicketReservedEvent for idempotent retry sagaId={} order={}",
                            cmd.getSagaId(), cmd.getOrderId());
                } else {
                    log.info("Ticket reserved id={} order={} reservedUntil={}",
                            cmd.getTicketId(), cmd.getOrderId(), outcome.deadline);
                }
            } else {
                log.warn("Reserve failed ticket={} saga={} reason={}",
                        cmd.getTicketId(), cmd.getSagaId(), outcome.failureReason);
                eventPublisher.publishReleased(new TicketReleasedEvent(
                        cmd.getTraceId(), cmd.getSagaId(),
                        cmd.getTicketId(), cmd.getOrderId(),
                        outcome.eventId, outcome.failureReason));
            }
        } finally {
            redisTemplate.delete(lockKey);
        }
    }

    /** Defensive Redis read — never throws (the value is informational, not authoritative). */
    private String safeGet(String key) {
        try {
            return redisTemplate.opsForValue().get(key);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Outcome envelope used to ferry tx result to the post-commit publish block.
     *
     * <p>{@code idempotentRetry} distinguishes a fresh successful reservation from a
     * Kafka-redelivery retry where the ticket was already reserved by this same order.
     * The post-commit block uses this to choose the right log message and decide whether
     * to invalidate caches (no need on a retry — caches were already invalidated by the
     * original successful delivery).
     */
    private record ReserveOutcome(boolean success, boolean idempotentRetry, String eventId,
                                   java.math.BigDecimal lockedPrice,
                                   java.time.Instant deadline,
                                   String failureReason) {
        static ReserveOutcome success(String eventId, java.math.BigDecimal lockedPrice, java.time.Instant deadline) {
            return new ReserveOutcome(true, false, eventId, lockedPrice, deadline, null);
        }
        static ReserveOutcome idempotentRetry(String eventId, java.math.BigDecimal lockedPrice, java.time.Instant deadline) {
            return new ReserveOutcome(true, true, eventId, lockedPrice, deadline, null);
        }
        static ReserveOutcome fail(String eventId, String reason) {
            return new ReserveOutcome(false, false, eventId, null, null, reason);
        }
    }

    /**
     * Confirm a reserved ticket as part of saga finalization.
     *
     * <p>Uses {@code @Version} optimistic locking — no pessimistic row lock. The only
     * realistic race is with the reservation watchdog releasing an expired reservation
     * concurrently. If that happens, our {@code saveAndFlush} throws
     * {@link OptimisticLockingFailureException}; we treat it as "ticket no longer in the
     * state we expected" and publish a release event so the saga can compensate.
     */
    public void handleConfirmCommand(TicketConfirmCommand cmd) {
        // ── Tight DB transaction — read + status check + UPDATE only ──────
        // Version conflict caught outside execute(), for the reason given in
        // handleReserveCommand.
        AtomicReference<String> eventIdRead = new AtomicReference<>();
        ConfirmOutcome outcome;
        try {
          outcome = txTemplate.execute(status -> {
            Ticket ticket = ticketRepository.findById(cmd.getTicketId()).orElse(null);
            if (ticket != null) {
                eventIdRead.set(ticket.getEventId());
            }

            // Idempotency: already confirmed by THIS order — Kafka may have re-delivered
            if (ticket != null
                    && ticket.getStatus() == TicketStatus.CONFIRMED
                    && cmd.getOrderId().equals(ticket.getLockedByOrderId())) {
                return ConfirmOutcome.idempotent(ticket.getEventId(), ticket.getLockedByUserId());
            }

            // Cannot confirm: ticket gone, wrong status, or owned by another order
            // (e.g. watchdog already released it after reservedUntil passed)
            if (ticket == null
                    || ticket.getStatus() != TicketStatus.RESERVED
                    || !cmd.getOrderId().equals(ticket.getLockedByOrderId())) {
                return ConfirmOutcome.fail(ticket != null ? ticket.getEventId() : null,
                        ticket == null ? "NOT_FOUND" : ticket.getStatus().name());
            }

            ticket.confirm(cmd.getOrderId());
            ticketRepository.saveAndFlush(ticket);    // ← @Version check fires here
            return ConfirmOutcome.success(ticket.getEventId(), ticket.getLockedByUserId());
          });
        } catch (OptimisticLockingFailureException e) {
            log.warn("Optimistic lock conflict on confirm ticket={} saga={}: {}",
                    cmd.getTicketId(), cmd.getSagaId(), e.getMessage());
            outcome = ConfirmOutcome.fail(eventIdRead.get(), "OPTIMISTIC_LOCK");
        }

        // ── After tx commits — cache evict + Kafka publish (outside tx) ──
        if (outcome.success || outcome.idempotent) {
            if (outcome.success) {
                l2Cache.evict(cmd.getTicketId(), outcome.eventId);
                log.info("Ticket confirmed id={} order={}", cmd.getTicketId(), cmd.getOrderId());
            } else {
                log.info("Ticket already confirmed (idempotent retry) id={} order={}",
                        cmd.getTicketId(), cmd.getOrderId());
            }
            eventPublisher.publishConfirmed(new TicketConfirmedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getTicketId(), cmd.getOrderId(), outcome.userId));
        } else {
            log.warn("Cannot confirm ticket id={} reason={} — publishing failure so saga compensates",
                    cmd.getTicketId(), outcome.failureReason);
            // We MUST publish a failure event here — silently returning would leave the
            // saga waiting forever and the payment that already succeeded would never refund.
            eventPublisher.publishReleased(new TicketReleasedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getTicketId(), cmd.getOrderId(), outcome.eventId,
                    "CONFIRM_FAILED_WRONG_STATE"));
        }
    }

    /** Outcome envelope for confirm operations. */
    private record ConfirmOutcome(boolean success, boolean idempotent,
                                   String eventId, String userId, String failureReason) {
        static ConfirmOutcome success(String eventId, String userId) {
            return new ConfirmOutcome(true, false, eventId, userId, null);
        }
        static ConfirmOutcome idempotent(String eventId, String userId) {
            return new ConfirmOutcome(false, true, eventId, userId, null);
        }
        static ConfirmOutcome fail(String eventId, String reason) {
            return new ConfirmOutcome(false, false, eventId, null, reason);
        }
    }

    public void handleReleaseCommand(TicketReleaseCommand cmd) {
        releaseTicket(cmd.getTicketId(), cmd.getOrderId(),
                      cmd.getTraceId(), cmd.getSagaId(), cmd.getReason());
    }

    // ── Internal read for other services ───────────────────────────────────

    /**
     * Used by the internal HTTP endpoint so order-service / secondary-market-service
     * can check whether a ticket's event is open for sales before starting a saga.
     */
    @Transactional(readOnly = true)
    public EventStatusResponse getEventStatusByTicketId(String ticketId) {
        Ticket ticket = findOrThrow(ticketId);
        var event = eventRepository.findById(ticket.getEventId())
                .orElseThrow(() -> new jakarta.persistence.EntityNotFoundException(
                        "Event not found for ticket: " + ticketId));
        return EventStatusResponse.builder()
                .eventId(event.getId())
                .name(event.getName())
                .status(event.getStatus())
                .salesOpenAt(event.getSalesOpenAt())
                .salesCloseAt(event.getSalesCloseAt())
                .eventDate(event.getEventDate())
                .openForSales(event.isOpenForSales())
                .build();
    }

    /**
     * Sold tickets (RESERVED + CONFIRMED) per event, for pricing-service's demand
     * factor. Read-only, so it may be served by the replica: a lag of a moment is
     * harmless to a figure that is recalculated every 30 s.
     */
    @Transactional(readOnly = true)
    public java.util.Map<String, Long> countSoldTicketsByEvent() {
        return ticketRepository.countSoldTicketsByEvent();
    }

    // ── Internal helpers ────────────────────────────────────────────────────

    /**
     * Release a reserved ticket. Used by saga compensation and the reservation watchdog.
     *
     * <p>Uses {@code @Version} optimistic locking. Release is naturally idempotent: the
     * goal is "make this ticket not RESERVED by this order." If another writer (e.g. the
     * watchdog) already released or repurposed the ticket, we treat that as success and
     * skip publishing a duplicate event. DB tx is scoped tightly via {@link TransactionTemplate}
     * so the Kafka publish happens after commit.
     */
    private void releaseTicket(String ticketId, String orderId,
                                String traceId, String sagaId, String reason) {
        // Version conflict caught outside execute(), for the reason given in
        // handleReserveCommand.
        AtomicReference<String> eventIdRead = new AtomicReference<>();
        ReleaseOutcome outcome;
        try {
          outcome = txTemplate.execute(status -> {
            Ticket ticket = ticketRepository.findById(ticketId).orElse(null);

            if (ticket == null) {
                return ReleaseOutcome.skipped("NOT_FOUND", null);
            }
            eventIdRead.set(ticket.getEventId());
            if (ticket.getStatus() != TicketStatus.RESERVED
                    || !orderId.equals(ticket.getLockedByOrderId())) {
                return ReleaseOutcome.skipped("STATE_MISMATCH:" + ticket.getStatus(), ticket.getEventId());
            }

            ticket.release();
            ticketRepository.saveAndFlush(ticket);    // ← @Version check fires here
            return ReleaseOutcome.released(ticket.getEventId());
          });
        } catch (OptimisticLockingFailureException e) {
            // Concurrent writer already changed the row. Release goal achieved either
            // way (ticket is no longer RESERVED by this order). Idempotent.
            outcome = ReleaseOutcome.skipped("OPTIMISTIC_LOCK", eventIdRead.get());
        }

        if (outcome.released) {
            l2Cache.evict(ticketId, outcome.eventId);
            eventPublisher.publishReleased(new TicketReleasedEvent(
                    traceId, sagaId, ticketId, orderId, outcome.eventId, reason));
            log.info("Ticket released id={} order={} reason={}", ticketId, orderId, reason);
        } else {
            log.info("Release skipped: ticket={} order={} reason={}",
                    ticketId, orderId, outcome.skipReason);
        }
    }

    /** Outcome envelope for release operations. */
    private record ReleaseOutcome(boolean released, String eventId, String skipReason) {
        static ReleaseOutcome released(String eventId)              { return new ReleaseOutcome(true,  eventId, null); }
        static ReleaseOutcome skipped(String reason, String evtId)  { return new ReleaseOutcome(false, evtId,   reason); }
    }

    private Ticket findOrThrow(String id) {
        return ticketRepository.findById(id)
                .orElseThrow(() -> new jakarta.persistence.EntityNotFoundException(
                        "Ticket not found: " + id));
    }
}
