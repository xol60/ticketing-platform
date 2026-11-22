package com.ticketing.ticket.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Tunable knobs for the event-hotness watchdog.
 *
 * <p>Defaults are chosen for a typical ticketing-platform load profile:
 *
 * <ul>
 *   <li><b>enterThreshold = 50 views/min</b>: well above the noise floor of a
 *       typical event detail page, easily crossed by a flash-sale opening.
 *       The detail page refetches every 15 s, so one open tab is 4 views/min.
 *   <li><b>exitThreshold = 20 views/min</b>: clearly below the enter
 *       threshold, prevents flapping when traffic hovers near 50.
 *   <li><b>windowSeconds = 60</b>: views are counted over the last 60 s.
 *   <li><b>bucketSeconds = 10</b>: the window is made of 10 s counters
 *       ({@code event-views:{eventId}:{bucket}}), so it slides in 10 s steps.
 *   <li><b>tickSeconds = 10</b>: watchdog evaluates every 10 s. Fine
 *       enough to mark HOT within a beat of a real surge; cheap on Redis.
 *   <li><b>flagTtlSeconds = 120</b>: safety expiry on the {@code event-hot:*}
 *       Redis flag so a dead watchdog cannot leave events stuck HOT forever.
 * </ul>
 *
 * Override any of these via {@code application.yml} or env without rebuild.
 */
@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "hotness")
public class HotnessProperties {

    @Positive
    private int enterThreshold = 50;

    @Min(0)
    private int exitThreshold = 20;

    @Positive
    private int windowSeconds = 60;

    @Positive
    private int bucketSeconds = 10;

    @Positive
    private int tickSeconds = 10;

    @Positive
    private int flagTtlSeconds = 120;

    /** Without hysteresis an event at a rate between the two would flip every tick. */
    @AssertTrue(message = "hotness.exit-threshold must be below hotness.enter-threshold")
    public boolean isExitBelowEnter() {
        return exitThreshold < enterThreshold;
    }

    /** The window is a whole number of buckets; otherwise it would silently shrink. */
    @AssertTrue(message = "hotness.window-seconds must be a multiple of hotness.bucket-seconds")
    public boolean isWindowWholeBuckets() {
        return bucketSeconds > 0 && windowSeconds % bucketSeconds == 0;
    }
}
