package com.ticketing.agent.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Everything tunable about the agent, bound from the {@code agent.*} block.
 *
 * <h3>Local inference</h3>
 * Both models run in Ollama on the same Docker network — nothing leaves the
 * host. That buys the project two things worth more than raw model quality:
 * it clones and runs with no API key, and no request carries event data to a
 * third party.
 *
 * <p>It also costs something, and the cost is the reason
 * {@link Validation} exists in the shape it does. An 8B model fabricates far
 * more readily than a frontier model, and it fabricates <em>fluently</em> — a
 * made-up facet reads exactly like a real one. Every guard downstream assumes
 * the extractor is untrustworthy by default.
 */
@Data
@Validated
@ConfigurationProperties(prefix = "agent")
public class AgentProperties {

    @Valid private Ollama     ollama     = new Ollama();
    @Valid private Validation validation = new Validation();

    @Data
    public static class Ollama {
        @NotBlank private String baseUrl;
        @Valid private Llm       llm       = new Llm();
        @Valid private Embedding embedding = new Embedding();

        @Data
        public static class Llm {
            /**
             * False never calls this model, to save about 5 GB of memory. Labels
             * still work, including finding one by meaning, which uses only the
             * embedding model. Search and chat then ignore the message and return
             * a general shortlist, and new events wait in Kafka.
             */
            private boolean enabled = true;

            @NotBlank private String model;

            /**
             * Zero, always. Ingestion is extraction, not writing — the same
             * description must yield the same facets on every run, or the
             * review queue fills with re-litigations of events someone
             * already approved.
             */
            @DecimalMin("0.0") @DecimalMax("1.0")
            private double temperature = 0.0;

            /** Context window. Must fit the taxonomy block plus the longest description. */
            @Positive private int numCtx = 8192;

            /**
             * Qwen3 emits {@code <think>} blocks unless told not to. They break
             * JSON-schema-constrained decoding and cost tokens for a task that
             * is transcription, not reasoning.
             */
            private boolean think = false;

            @Positive private int connectTimeoutMs = 2000;

            /**
             * Local inference on CPU can take a minute per event. This is not
             * a user-facing path at ingestion time, so the timeout is generous
             * — a spurious timeout costs a re-run of the whole extraction.
             */
            @Positive private int readTimeoutMs = 180_000;

            /** Retries when the model returns output that fails schema validation. */
            @Min(0) @Max(5) private int maxSchemaRetries = 2;
        }

        @Data
        public static class Embedding {
            @NotBlank private String model;

            /**
             * Must equal the {@code vector(N)} width in the migrations.
             * bge-m3 is 1024, which is why the schema was written at 1024.
             * Changing model to one of a different width is a full re-embed
             * behind a model_version cutover, not a config tweak.
             */
            @Min(64) @Max(4096) private int dimension = 1024;

            /**
             * Asymmetric-embedding prefixes. bge-m3 is trained to work without
             * them, so both default to empty — but they stay configurable
             * because most alternatives are not: nomic-embed-text needs
             * {@code search_query:} / {@code search_document:}, and feeding it
             * unprefixed text silently degrades every comparison rather than
             * failing.
             */
            private String queryPrefix    = "";
            private String documentPrefix = "";

            @Positive private int connectTimeoutMs = 2000;
            @Positive private int readTimeoutMs    = 60_000;
        }
    }

    /**
     * The gates every extracted facet passes before it can influence a search
     * result.
     *
     * <p>Ordered cheapest-and-most-decisive first. The three deterministic
     * gates need no vector and no model, so they run before anything is
     * embedded — most fabrication dies there, at zero inference cost.
     */
    @Data
    public static class Validation {

        /**
         * Minimum share of the facet's content words that must also appear —
         * after stemming — in the span it cites.
         *
         * <p>Catches the second-order failure: the model quotes a real
         * sentence and then writes a facet about something else. Set below 1.0
         * on purpose, because a good facet <em>should</em> rephrase rather
         * than copy — "crowd sings along" from "80,000 people singing every
         * word back" is exactly right, and shares only the stem "sing".
         */
        @DecimalMin("0.0") @DecimalMax("1.0")
        private double minSpanOverlap = 0.34;

        /** Spans shorter than this are too generic to constitute evidence. */
        @Positive private int minSpanChars = 12;



        /**
         * Cosine at which a QUERY facet resolves to a tag instead of falling
         * through to plain cosine ranking.
         *
         * <p>This is a retrieval decision, not a verdict on an event, which is
         * why a threshold is allowed here and nowhere on the ingest side: being
         * wrong costs a worse ordering for one search, not a claim written into
         * the catalogue.
         *
         * <p>The ingest side once had its own number, calibrated on
         * {@code value + span} — around 96 characters — while a query facet is
         * the model's distillation of one request and is often a single word.
         * It was deleted with the machine approval it served; see
         * {@code TagSuggester} for what the measurement showed. Embedding length moves the score
         * on its own: measured on this model, the same idea scores 0.572 at one
         * word and 0.799 at ten.
         *
         * <p>Measured over the 29 distinct query facets the evaluation set
         * produces, the split is clean and sits well below the ingest figure:
         * every one of the 23 matches at or above 0.42 is correct, and wrong
         * matches begin below it — {@code educational → performing-arts},
         * {@code social → family-kids}, {@code heavy → sports}. The seven
         * between 0.42 and the old 0.495 were all correct and all discarded:
         * {@code ballet}, {@code tennis}, {@code opera}, {@code musical},
         * {@code rivalry match}, {@code huge production},
         * {@code big stadium spectacle}.
         *
         * <p>Lowering it risks nothing that was working. A facet below the
         * threshold falls through to cosine, which is exactly where these seven
         * already were — and cosine over the unfiltered candidate set answered
         * "ballet" with a Bruno Mars concert.
         */
        @DecimalMin("0.0") @DecimalMax("1.0")
        private double queryTagMatchThreshold = 0.42;

        /**
         * How near a labelled event must be before its tag is proposed for an
         * unlabelled one.
         *
         * <p>Deliberately not tight. This produces a proposal, not a verdict,
         * and the reviewer sees the anchor it came from; a floor set high
         * enough to be safe on its own would also make the whole step
         * pointless. Below it the event lands in the review queue's gap list
         * instead, which is the correct destination for one nothing covers.
         */
        @DecimalMin("0.0") @DecimalMax("1.0")
        private double anchorFloor = 0.55;

        /**
         * How close the runner-up class must be to be proposed alongside the winner.
         *
         * <p>The ambiguity window. Inside it an event reads as two or three
         * things at once and no argmax should settle that — a reviewer picks,
         * or decides none of them fits and writes the tag that does. Measured
         * on this corpus at 0.05: of 27 unlabelled shows, 12 come back with one
         * class, 11 with two and 4 with three.
         */
        @DecimalMin("0.0") @DecimalMax("1.0")
        private double anchorBand = 0.05;

        /**
         * Bonus added to an event whose {@code genre} the request named.
         *
         * <p>A bonus, never a filter and never a penalty, and each of those
         * three words is load-bearing.
         *
         * <p><b>Never a filter</b>, because the match can be confidently wrong
         * about a genre the catalogue does not have. Measured: "a night of
         * country music" matched {@code MUSICAL} by vector at 0.567, a clear
         * 0.138 ahead of the runner-up — every safety check in this service
         * would have called that certain. Boosting the wrong events costs an
         * ordering; filtering on them deletes the right answer.
         *
         * <p><b>Never a penalty</b>, because four of ninety-two events carry no
         * genre at all. Docking them would punish an empty column.
         *
         * <p><b>Matched by string, not by vector</b>: 12 of 13 against 9 of 11,
         * and it fails in the safe direction — "loud and heavy" and "country
         * music" match nothing, where the vector confidently answered MUSICAL
         * for both. The one it loses is the abbreviation, "electronic dance
         * music night" not reaching EDM.
         *
         * <p>Zero disables it, which is how the gain below was measured.
         */
        @DecimalMin("0.0") @DecimalMax("1.0")
        private double genreBonus = 0.15;

        /**
         * How far the nearest tag must stand clear of the runner-up before a
         * phrase is treated as naming it.
         *
         * <p>A comparison rather than a similarity floor, for the reason every
         * other gate here is: absolute cosine says nothing. {@code a musical}
         * scores 0.561 against the tag it would wrongly delete, higher than
         * {@code sports} at 0.558 against the tag it correctly deletes. What
         * separates them is the runner-up — 0.013 behind in the first case,
         * 0.037 in the second.
         *
         * <p>Set from seven measured phrases, which is not many. The gate logs
         * every gap it sees so the number can be revisited against real
         * traffic rather than against this sample.
         */
        @DecimalMin("0.0") @DecimalMax("1.0")
        private double excludeGapMin = 0.030;

        /** Above this many separate things ruled out, the model is listing. */
        @Positive private int maxExcludePhrases = 3;

        /**
         * Whether a FACET clearing every deterministic gate may skip human
         * review. Tag assignments are not covered and cannot be — one is always
         * written pending, whatever this says.
         *
         * <p>The asymmetry is deliberate. A facet is judged by gates that
         * either pass or fail: it quotes a verbatim span or it does not, its
         * words appear in the source or they do not. Approving one on that
         * basis asserts nothing the checks have not already established. A tag
         * assignment has no such check available — the only evidence is a
         * cosine distance, and a distance cannot tell a real match from the
         * floor of the space.
         *
         * <p>Note what is absent: any use of the model's self-reported
         * confidence. An 8B model reports 0.95 for a fabricated facet as
         * readily as for a sound one, so treating that number as evidence
         * would launder exactly the failure the gates exist to catch.
         * Auto-approval is earned by passing deterministic checks or not at
         * all.
         */
        private boolean autoApproveOnAllGatesPass = true;
    }
}
