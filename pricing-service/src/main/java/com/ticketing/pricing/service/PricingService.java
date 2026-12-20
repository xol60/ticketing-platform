package com.ticketing.pricing.service;

import com.ticketing.common.events.*;
import com.ticketing.common.exception.ErrorCode;
import com.ticketing.common.exception.TicketingException;
import com.ticketing.pricing.client.TicketValidationClient;
import com.ticketing.pricing.config.CacheConfig;
import com.ticketing.pricing.domain.model.EventPriceRule;
import com.ticketing.pricing.domain.model.PriceHistory;
import com.ticketing.pricing.domain.repository.EventPriceRuleRepository;
import com.ticketing.pricing.domain.repository.PriceHistoryRepository;
import com.ticketing.pricing.dto.request.CreatePriceRuleRequest;
import com.ticketing.pricing.dto.request.UpdatePriceRuleRequest;
import com.ticketing.pricing.dto.response.EffectivePriceResponse;
import com.ticketing.pricing.dto.response.PriceRuleResponse;
import com.ticketing.pricing.kafka.PricingEventPublisher;
import com.ticketing.pricing.mapper.PriceRuleMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class PricingService {

    /** How far back we search price_history to decide if a price is "stale vs fabricated". */
    private static final Duration HISTORY_VALIDITY_WINDOW   = Duration.ofMinutes(30);
    /** How long a user has to confirm a price change before the saga times out. */
    private static final Duration CONFIRM_WINDOW            = Duration.ofMinutes(5);

    private final EventPriceRuleRepository      repository;
    private final PriceHistoryRepository        priceHistoryRepository;
    private final PriceRuleMapper               mapper;
    private final PricingEventPublisher         publisher;
    private final TicketValidationClient        ticketValidationClient;

    // ── Admin CRUD ────────────────────────────────────────────────────────────

    @Transactional
    @CachePut(value = CacheConfig.PRICE_RULES_CACHE, key = "#result.eventId")
    public PriceRuleResponse createRule(CreatePriceRuleRequest request, String userId, String role) {
        // Validate event exists in ticket-service (fail-closed)
        ticketValidationClient.validateEventExists(request.getEventId());
        assertCanManageEvent(request.getEventId(), userId, role);

        if (repository.findByEventId(request.getEventId()).isPresent()) {
            throw new IllegalArgumentException("Price rule already exists for event: " + request.getEventId());
        }
        EventPriceRule rule = mapper.toEntity(request);
        rule = repository.save(rule);
        writeHistory(rule.getEventId(), rule.getSurgeMultiplier(), "MANUAL");
        log.info("Created price rule for eventId={} surgeMultiplier={}", rule.getEventId(), rule.getSurgeMultiplier());
        return mapper.toResponse(rule);
    }

    /**
     * Ownership guard for EVENT_OWNER-scoped price-rule writes. ADMIN bypasses;
     * an EVENT_OWNER may only price events they own (resolved via ticket-service).
     * Fails closed for non-admins when ownership can't be confirmed. Throws
     * {@link TicketingException} with {@link ErrorCode#FORBIDDEN} → 403.
     */
    private void assertCanManageEvent(String eventId, String userId, String role) {
        if ("ADMIN".equals(role)) {
            return;
        }
        String ownerId = ticketValidationClient.getEventOwnerId(eventId);
        if (userId != null && userId.equals(ownerId)) {
            return;
        }
        throw new TicketingException(ErrorCode.FORBIDDEN,
                "You do not have permission to manage pricing for event " + eventId);
    }

    @Transactional(readOnly = true)
    // sync=true: stampede protection. Every order-creation saga hits this
    // endpoint to fetch the surge multiplier for its event; under a flash sale
    // hundreds of sagas race against the same eventId on a cold cache.
    @Cacheable(value = CacheConfig.PRICE_RULES_CACHE, key = "#eventId", sync = true)
    public PriceRuleResponse getRule(String eventId) {
        return repository.findByEventId(eventId)
                .map(mapper::toResponse)
                .orElseThrow(() -> new IllegalArgumentException("No price rule found for event: " + eventId));
    }

    @Transactional
    @CachePut(value = CacheConfig.PRICE_RULES_CACHE, key = "#eventId")
    public PriceRuleResponse updateRule(String eventId, UpdatePriceRuleRequest request,
                                        String userId, String role) {
        assertCanManageEvent(eventId, userId, role);
        EventPriceRule rule = repository.findByEventId(eventId)
                .orElseThrow(() -> new IllegalArgumentException("No price rule found for event: " + eventId));
        mapper.updateEntity(request, rule);
        rule = repository.save(rule);
        writeHistory(rule.getEventId(), rule.getSurgeMultiplier(), "MANUAL");
        log.info("Updated price rule for eventId={} surgeMultiplier={}", eventId, rule.getSurgeMultiplier());
        return mapper.toResponse(rule);
    }

    // ── Lock / Unlock ─────────────────────────────────────────────────────────

    @Transactional
    public void lockPrice(PriceLockCommand cmd) {
        log.info("lockPrice: sagaId={} orderId={} ticketId={} userPrice={} facePrice={} confirmed={}",
                cmd.getSagaId(), cmd.getOrderId(), cmd.getTicketId(),
                cmd.getUserPrice(), cmd.getFacePrice(), cmd.isConfirmed());

        Optional<EventPriceRule> rule = repository.findByEventId(cmd.getEventId());
        BigDecimal currentMultiplier = multiplierOf(rule);
        BigDecimal facePrice = cmd.getFacePrice();

        // ── Confirmed re-lock: user already agreed to the new price ───────────
        if (cmd.isConfirmed()) {
            BigDecimal expectedPrice = facePrice.multiply(currentMultiplier)
                    .setScale(2, RoundingMode.HALF_UP);
            publisher.publishPricingLocked(new PricingLockedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getTicketId(), cmd.getOrderId(), expectedPrice));
            log.info("Confirmed price lock: sagaId={} price={}", cmd.getSagaId(), expectedPrice);
            return;
        }

        // ── Normal lock: validate userPrice against multiplier history ────────
        // Without a rule there is no history to look up, and the multiplier was 1
        // all along. Asking anyway would return null and take the failsafe below,
        // which locks without checking userPrice: a made-up price would pass.
        BigDecimal multiplierAtOrderTime = rule.isEmpty()
                ? currentMultiplier
                : priceHistoryRepository.findMultiplierAt(cmd.getEventId(), cmd.getOrderCreatedAt());

        if (multiplierAtOrderTime == null) {
            // No history — failsafe: use current multiplier
            log.warn("No multiplier history at orderCreatedAt={} for eventId={}, using current",
                    cmd.getOrderCreatedAt(), cmd.getEventId());
            BigDecimal expectedPrice = facePrice.multiply(currentMultiplier)
                    .setScale(2, RoundingMode.HALF_UP);
            publisher.publishPricingLocked(new PricingLockedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getTicketId(), cmd.getOrderId(), expectedPrice));
            return;
        }

        BigDecimal expectedPrice = facePrice.multiply(multiplierAtOrderTime)
                .setScale(2, RoundingMode.HALF_UP);

        // Case B — userPrice matches expected price at order time: proceed.
        // Checked FIRST because it's the common case and is unambiguous: a userPrice
        // that exactly matches facePrice × multiplierAtOrderTime cannot be fabricated;
        // the multiplier is by definition present in the history (it was active at
        // orderCreatedAt). Running the recent-history check before this would falsely
        // reject orders whenever the price has been stable longer than the validity
        // window — e.g. a 1.0× multiplier that hasn't changed in a week.
        if (cmd.getUserPrice().compareTo(expectedPrice) == 0) {
            publisher.publishPricingLocked(new PricingLockedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getTicketId(), cmd.getOrderId(), expectedPrice));
            log.info("Normal price lock: sagaId={} price={}", cmd.getSagaId(), expectedPrice);
            return;
        }

        // Price doesn't match what was active at order time → either fabricated
        // (Case A) or stale because the surge moved between order and lock (Case C).
        BigDecimal claimedMultiplier = cmd.getUserPrice()
                .divide(facePrice, 4, RoundingMode.HALF_UP);

        boolean multiplierEverExisted = priceHistoryRepository.existsInRecentHistory(
                cmd.getEventId(), claimedMultiplier,
                Instant.now().minus(HISTORY_VALIDITY_WINDOW));

        // Case A — claimed multiplier never existed in the recent window: fabricated price.
        if (!multiplierEverExisted) {
            log.warn("Fabricated price {} (claimedMultiplier={}) for eventId={} sagaId={}",
                    cmd.getUserPrice(), claimedMultiplier, cmd.getEventId(), cmd.getSagaId());
            publisher.publishPricingFailed(new PricingFailedEvent(
                    cmd.getTraceId(), cmd.getSagaId(),
                    cmd.getOrderId(), cmd.getTicketId(), ErrorCode.INVALID_PRICE.name()));
            return;
        }

        // Case C — multiplier was real but has since changed: ask user to confirm the new price.
        BigDecimal newExpectedPrice = facePrice.multiply(currentMultiplier)
                .setScale(2, RoundingMode.HALF_UP);
        log.info("Price changed for sagaId={}: userPrice={} newExpectedPrice={}",
                cmd.getSagaId(), cmd.getUserPrice(), newExpectedPrice);
        publisher.publishPriceChanged(new PriceChangedEvent(
                cmd.getTraceId(), cmd.getSagaId(),
                cmd.getOrderId(), cmd.getTicketId(),
                cmd.getUserPrice(), newExpectedPrice,
                Instant.now().plus(CONFIRM_WINDOW)));
    }

    // ── Dynamic pricing ───────────────────────────────────────────────────────

    /**
     * Applies sold-ticket counts to every rule and recalculates its surge.
     *
     * <p>Called every 30 s by {@link PriceRecalculationJob}, which fetches the
     * counts from ticket-service first. The HTTP call stays outside this
     * transaction, so no DB connection is held while waiting on the network.
     *
     * <p>This is the only writer of {@code soldTickets}. A count above the rule's
     * {@code totalTickets} is capped at it: demand cannot exceed 100%, and the
     * column's CHECK constraint would reject the row. The rules are managed
     * entities, so a changed count or demand factor is written at commit even
     * when the multiplier stays the same.
     *
     * @param soldByEvent sold tickets per eventId; an event that is absent has sold none
     */
    @Transactional
    public void recalculatePrices(Map<String, Long> soldByEvent) {
        log.debug("Starting price recalculation cycle");
        List<EventPriceRule> rules = repository.findAll();

        for (EventPriceRule rule : rules) {
            long sold = soldByEvent.getOrDefault(rule.getEventId(), 0L);
            rule.setSoldTickets((int) Math.min(sold, rule.getTotalTickets()));

            double newDemandFactor = computeDemandFactor(rule);
            BigDecimal newMultiplier = calculateSurgeMultiplier(rule, newDemandFactor);
            rule.setDemandFactor(newDemandFactor);

            if (newMultiplier.compareTo(rule.getSurgeMultiplier()) != 0) {
                rule.setSurgeMultiplier(newMultiplier);
                repository.save(rule);

                writeHistory(rule.getEventId(), newMultiplier, "DEMAND");

                publisher.publishPriceUpdated(new PriceUpdatedEvent(
                        UUID.randomUUID().toString(), null,
                        rule.getEventId(), null, newMultiplier,
                        null, null));

                log.debug("Surge recalculated: eventId={} newMultiplier={}", rule.getEventId(), newMultiplier);
            }
        }
    }

    // ── Effective price ───────────────────────────────────────────────────────

    /**
     * Returns the effective price for a specific ticket.
     * facePrice is fetched from ticket-service and cached in Caffeine (10 min TTL).
     * effectivePrice = facePrice * currentSurgeMultiplier (1 without a price rule)
     */
    @Transactional(readOnly = true)
    public EffectivePriceResponse getEffectivePrice(String ticketId) {
        // Single cached call — returns both facePrice and eventId
        var ticket = ticketValidationClient.getTicketSummary(ticketId);

        BigDecimal multiplier = multiplierOf(repository.findByEventId(ticket.getEventId()));

        BigDecimal effectivePrice = ticket.getFacePrice().multiply(multiplier)
                .setScale(2, RoundingMode.HALF_UP);

        return EffectivePriceResponse.builder()
                .ticketId(ticketId)
                .eventId(ticket.getEventId())
                .facePrice(ticket.getFacePrice())
                .surgeMultiplier(multiplier)
                .effectivePrice(effectivePrice)
                .build();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * The event's current multiplier; 1 (face price) when it has no price rule.
     *
     * <p>Nothing forces an owner to create a rule before opening sales, and
     * ticket-service already lists such an event at face price. Selling at that
     * same price keeps what the buyer sees and what the buyer pays equal.
     */
    private static BigDecimal multiplierOf(Optional<EventPriceRule> rule) {
        return rule.map(EventPriceRule::getSurgeMultiplier).orElse(BigDecimal.ONE);
    }

    /**
     * Closes the current surge_multiplier history record and opens a new one.
     */
    private void writeHistory(String eventId, BigDecimal surgeMultiplier, String triggeredBy) {
        Instant now = Instant.now();
        priceHistoryRepository.closeActive(eventId, now);
        priceHistoryRepository.save(PriceHistory.builder()
                .eventId(eventId)
                .surgeMultiplier(surgeMultiplier)
                .validFrom(now)
                .validTo(null)
                .triggeredBy(triggeredBy)
                .build());
    }

    private BigDecimal calculateSurgeMultiplier(EventPriceRule rule, double demandFactor) {
        double timeFactor  = computeTimeFactor(rule);
        double maxSurge    = rule.getMaxSurge().doubleValue();
        double multiplier  = 1.0 + (maxSurge - 1.0) * demandFactor * timeFactor;
        multiplier = Math.max(1.0, Math.min(multiplier, maxSurge));
        return BigDecimal.valueOf(multiplier).setScale(4, RoundingMode.HALF_UP);
    }

    private double computeDemandFactor(EventPriceRule rule) {
        if (rule.getTotalTickets() <= 0) return 0.0;
        return (double) rule.getSoldTickets() / rule.getTotalTickets();
    }

    private double computeTimeFactor(EventPriceRule rule) {
        if (rule.getEventDate() == null) return 1.0;
        long hoursToEvent = Duration.between(Instant.now(), rule.getEventDate()).toHours();
        return hoursToEvent < 24 ? 1.10 : 1.0;
    }

}
