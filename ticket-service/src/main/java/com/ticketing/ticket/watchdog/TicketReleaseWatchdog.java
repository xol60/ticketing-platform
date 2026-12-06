package com.ticketing.ticket.watchdog;

import com.ticketing.ticket.service.TicketService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Last-resort safety net for tickets stuck in RESERVED status.
 *
 * <p>Runs every 60 seconds and releases any ticket whose {@code reservedUntil}
 * deadline has already passed. This fires even if the saga watchdog, compensation
 * events, and Kafka consumers all fail — the only way a ticket can stay stuck
 * beyond its deadline is if this watchdog itself is down.
 *
 * <h3>Why deadline-based, not age-based?</h3>
 * <p>The previous implementation compared {@code reservedAt} against a fixed
 * {@code STUCK_THRESHOLD}. That approach had a race condition: a slow payment
 * gateway (response time > threshold) would cause the watchdog to release the
 * ticket while the payment was still legitimately in flight. The saga would then
 * cancel the order and trigger a refund — even though the payment succeeded.
 *
 * <p>A deadline alone did not stop that either: a payment can wait longer than
 * 120 s (queued behind others, retried with backoff, or a slow gateway). The
 * deadline is now shared with payment-service:
 * <pre>
 *   reserve                      reservedUntil = now + 120 s
 *   payment-service              starts no charge after reservedUntil
 *                                → fails the payment without charging (TICKET_HOLD_EXPIRED)
 *   this watchdog                releases only after reservedUntil + CHARGE_GRACE (60 s),
 *                                so a charge started just before the deadline can finish
 *   earliest release             reservedUntil + 60 s + 0..60 s (tick) = 180..240 s
 * </pre>
 * The release event names the holding saga ({@code lockedBySagaId}), so the
 * saga hears of it and cancels the payment.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TicketReleaseWatchdog {

    private final TicketService ticketService;

    @Scheduled(fixedDelay = 60_000)
    public void releaseStuckReservations() {
        // Pass Instant.now() — the service releases tickets whose reservedUntil
        // passed more than TicketService.CHARGE_GRACE ago.
        int released = ticketService.releaseStuckReservations(Instant.now());
        if (released > 0) {
            log.warn("TicketReleaseWatchdog: released {} stuck reservation(s)", released);
        } else {
            log.debug("TicketReleaseWatchdog: no expired reservations found");
        }
    }
}
