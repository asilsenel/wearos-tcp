package dev.wearos.communication.runtime;

import java.util.Random;

public final class RecoveryBudgetBoundaryChecks {
    private static final long MILLIS_IN_NANOS = 1_000_000L;
    private static final long FAR_DEADLINE_MILLIS = 1_000_000L;

    public static void main(String[] args) {
        maxAttemptExhaustionKeepsCountUnchanged();
        singleAttemptBudgetExhaustsAfterFirstAdmission();
        resetRearmsBudgetAfterExhaustion();
        exactDeadlineBeforeEqualAfter();
        temporalExpiryDoesNotConsumeAttempts();
        unstartedBudgetRejectsQueries();
        seededJitterStaysWithinBoundsAndIsDeterministic();
        jitterEndpoints();
        jitterIsCappedByMaxDelay();
        jitterIsCappedByRemainingDeadline();
        zeroDelayAdmissionStillConsumesAttempts();
        System.out.println("RecoveryBudgetBoundaryChecks passed");
    }

    private static void maxAttemptExhaustionKeepsCountUnchanged() {
        RecoveryBudget budget = new RecoveryBudget(3, FAR_DEADLINE_MILLIS, 10L, 40L,
                new Random(1234L));
        budget.reset(0L);

        for (int attempt = 0; attempt < 3; attempt++) {
            long nominal = new long[] {10L, 20L, 40L}[attempt];
            long delay = budget.nextDelayMillis(0L);
            assertWithinJitterBounds(delay, nominal, "admitted attempt " + (attempt + 1));
            check(budget.attempts() == attempt + 1,
                    "attempt count after admitted attempt " + (attempt + 1) + " expected "
                            + (attempt + 1) + " but was " + budget.attempts());
        }

        check(budget.attempts() == 3,
                "attempt count before rejection expected 3 but was " + budget.attempts());
        check(budget.nextDelayMillis(0L) == -1L,
                "attempt-exhausted budget must reject with -1");
        check(budget.attempts() == 3,
                "rejected attempt must not change count; expected 3 but was " + budget.attempts());
        check(budget.nextDelayMillis(0L) == -1L,
                "repeated rejection of attempt-exhausted budget must return -1");
        check(budget.attempts() == 3,
                "repeated rejection must not change count; expected 3 but was " + budget.attempts());
        check(!budget.expired(0L),
                "attempt exhaustion at the reset instant must not report temporal expiry");
        check(!budget.expired(FAR_DEADLINE_MILLIS * MILLIS_IN_NANOS - 1L),
                "attempt exhaustion must remain distinct from expiry just before the deadline");
    }

    private static void singleAttemptBudgetExhaustsAfterFirstAdmission() {
        RecoveryBudget budget = new RecoveryBudget(1, FAR_DEADLINE_MILLIS, 10L, 10L,
                new Random(22L));
        budget.reset(0L);

        long delay = budget.nextDelayMillis(0L);
        assertWithinJitterBounds(delay, 10L, "single-attempt admission");
        check(budget.attempts() == 1,
                "single-attempt budget expected count 1 after admission but was "
                        + budget.attempts());
        check(budget.nextDelayMillis(0L) == -1L,
                "single-attempt budget must reject the second attempt with -1");
        check(budget.attempts() == 1,
                "single-attempt rejection must not change count; expected 1 but was "
                        + budget.attempts());
        check(!budget.expired(0L),
                "single-attempt exhaustion must not report temporal expiry");
    }

    private static void resetRearmsBudgetAfterExhaustion() {
        RecoveryBudget budget = new RecoveryBudget(2, 1_000L, 100L, 1_000L,
                new Random(99L));
        budget.reset(0L);
        budget.nextDelayMillis(0L);
        budget.nextDelayMillis(0L);
        check(budget.attempts() == 2,
                "budget expected count 2 before reset but was " + budget.attempts());
        check(budget.nextDelayMillis(0L) == -1L,
                "exhausted budget must reject before reset");
        check(budget.attempts() == 2,
                "rejection before reset must not change count; expected 2 but was "
                        + budget.attempts());

        long resetAt = 5_000_000_000L;
        budget.reset(resetAt);
        check(budget.attempts() == 0,
                "reset must clear accumulated attempts but count was " + budget.attempts());
        check(!budget.expired(resetAt),
                "freshly reset budget must not be expired at its reset instant");

        long delay = budget.nextDelayMillis(resetAt);
        assertWithinJitterBounds(delay, 100L, "post-reset admission");
        check(budget.attempts() == 1,
                "post-reset admission expected count 1 but was " + budget.attempts());
        check(!budget.expired(resetAt + 999L * MILLIS_IN_NANOS),
                "freshly reset budget must not be expired before its own deadline");

        long expiredResetAt = resetAt + 1_000L * MILLIS_IN_NANOS;
        check(budget.expired(expiredResetAt),
                "reset deadline must be measured from the reset instant");
        budget.reset(expiredResetAt);
        check(budget.attempts() == 0,
                "reset after expiry must clear attempts but count was " + budget.attempts());
        check(!budget.expired(expiredResetAt),
                "reset after expiry must start a new non-expired window");
    }

    private static void exactDeadlineBeforeEqualAfter() {
        long deadlineMillis = 1_000L;
        long beforeNanos = deadlineMillis * MILLIS_IN_NANOS - 1L;
        long equalNanos = deadlineMillis * MILLIS_IN_NANOS;
        long afterNanos = deadlineMillis * MILLIS_IN_NANOS + 1L;

        RecoveryBudget expiredView = new RecoveryBudget(10, deadlineMillis, 10L, 10L,
                new Random(5L));
        expiredView.reset(0L);
        check(!expiredView.expired(beforeNanos),
                "1 ns before the deadline must not be expired");
        check(expiredView.attempts() == 0,
                "expired() before the deadline must not consume attempts");
        check(expiredView.expired(equalNanos),
                "the exact deadline instant must be expired");
        check(expiredView.expired(afterNanos),
                "1 ns after the deadline must be expired");
        check(expiredView.attempts() == 0,
                "expired() must never consume attempts but count was " + expiredView.attempts());

        RecoveryBudget before = new RecoveryBudget(10, deadlineMillis, 10L, 10L,
                new Random(11L));
        before.reset(0L);
        long beforeDelay = before.nextDelayMillis(beforeNanos);
        check(beforeDelay == 1L,
                "elapsed milliseconds truncate: 1 ns before deadline reports a 1 ms delay budget, got "
                        + beforeDelay);
        check(before.attempts() == 1,
                "admission 1 ns before the deadline expected count 1 but was "
                        + before.attempts());

        RecoveryBudget equal = new RecoveryBudget(10, deadlineMillis, 10L, 10L,
                new Random(12L));
        equal.reset(0L);
        check(equal.nextDelayMillis(equalNanos) == -1L,
                "nextDelayMillis at the exact deadline must reject with -1");
        check(equal.attempts() == 0,
                "exact-deadline rejection must not consume an attempt but count was "
                        + equal.attempts());
        check(equal.expired(equalNanos),
                "exact-deadline rejection must coincide with expiry");

        RecoveryBudget after = new RecoveryBudget(10, deadlineMillis, 10L, 10L,
                new Random(13L));
        after.reset(0L);
        check(after.nextDelayMillis(afterNanos) == -1L,
                "nextDelayMillis after the deadline must reject with -1");
        check(after.attempts() == 0,
                "after-deadline rejection must not consume an attempt but count was "
                        + after.attempts());
        check(after.expired(afterNanos),
                "after-deadline rejection must coincide with expiry");
    }

    private static void temporalExpiryDoesNotConsumeAttempts() {
        RecoveryBudget budget = new RecoveryBudget(5, 100L, 10L, 10L, new Random(3L));
        budget.reset(0L);

        check(budget.nextDelayMillis(100L * MILLIS_IN_NANOS) == -1L,
                "temporally expired budget must reject with -1");
        check(budget.attempts() == 0,
                "temporal expiry rejection must not consume an attempt but count was "
                        + budget.attempts());
        check(budget.expired(100L * MILLIS_IN_NANOS),
                "temporal expiry at the exact deadline must be observable");
        check(budget.nextDelayMillis(101L * MILLIS_IN_NANOS) == -1L,
                "temporally expired budget must keep rejecting after the deadline");
        check(budget.attempts() == 0,
                "repeated temporal expiry rejection must not consume attempts but count was "
                        + budget.attempts());
    }

    private static void unstartedBudgetRejectsQueries() {
        RecoveryBudget budget = new RecoveryBudget(2, 100L, 10L, 10L, new Random(6L));
        expectIllegalState(() -> budget.nextDelayMillis(0L), "nextDelayMillis before reset");
        expectIllegalState(() -> budget.expired(0L), "expired before reset");
        check(budget.attempts() == 0,
                "unstarted budget must report zero attempts but was " + budget.attempts());
    }

    private static void seededJitterStaysWithinBoundsAndIsDeterministic() {
        long seed = 20261201L;
        long baseDelayMillis = 100L;
        long maxDelayMillis = 250L;
        long[] nominalByAttempt = {100L, 200L, 250L, 250L, 250L};

        RecoveryBudget budget = new RecoveryBudget(5, FAR_DEADLINE_MILLIS,
                baseDelayMillis, maxDelayMillis, new Random(seed));
        RecoveryBudget replica = new RecoveryBudget(5, FAR_DEADLINE_MILLIS,
                baseDelayMillis, maxDelayMillis, new Random(seed));
        replica.reset(0L);
        budget.reset(0L);

        for (int attempt = 0; attempt < nominalByAttempt.length; attempt++) {
            long nominal = nominalByAttempt[attempt];
            long expected = replica.nextDelayMillis(0L);
            long actual = budget.nextDelayMillis(0L);
            check(actual == expected,
                    "seeded jitter at attempt " + (attempt + 1) + " expected " + expected
                            + " but was " + actual);
            assertWithinJitterBounds(actual, nominal, "seeded jitter attempt " + (attempt + 1));
        }

        check(budget.attempts() == 5,
                "seeded jitter admissions expected count 5 but was " + budget.attempts());
        check(budget.nextDelayMillis(0L) == -1L,
                "seeded budget must reject after configured attempts");
        check(budget.attempts() == 5,
                "seeded budget rejection must not change count; expected 5 but was "
                        + budget.attempts());
    }

    private static void jitterEndpoints() {
        // Fixed random endpoints test the documented half-to-full interval without
        // duplicating exponential backoff or the production jitter formula.
        Random low = new Random(0L) {
            @Override public double nextDouble() { return 0.0d; }
        };
        Random high = new Random(0L) {
            @Override public double nextDouble() { return 0.999999d; }
        };
        RecoveryBudget lower = new RecoveryBudget(3, FAR_DEADLINE_MILLIS, 100, 250, low);
        RecoveryBudget upper = new RecoveryBudget(3, FAR_DEADLINE_MILLIS, 100, 250, high);
        lower.reset(0L);
        upper.reset(0L);
        long[] minima = {50, 100, 125};
        long[] maxima = {99, 199, 249};
        for (int i = 0; i < minima.length; i++) {
            check(lower.nextDelayMillis(0L) == minima[i], "lower jitter endpoint " + i);
            check(upper.nextDelayMillis(0L) == maxima[i], "upper jitter endpoint " + i);
        }
    }

    private static void jitterIsCappedByMaxDelay() {
        long baseDelayMillis = 10L;
        long maxDelayMillis = 25L;
        long[] nominalByAttempt = {10L, 20L, 25L, 25L, 25L, 25L, 25L, 25L};

        RecoveryBudget budget = new RecoveryBudget(nominalByAttempt.length,
                FAR_DEADLINE_MILLIS, baseDelayMillis, maxDelayMillis, new Random(77L));
        budget.reset(0L);

        for (int attempt = 0; attempt < nominalByAttempt.length; attempt++) {
            long nominal = nominalByAttempt[attempt];
            long delay = budget.nextDelayMillis(0L);
            assertWithinJitterBounds(delay, nominal, "max-delay-capped attempt "
                    + (attempt + 1));
            check(delay <= maxDelayMillis,
                    "jitter at attempt " + (attempt + 1) + " must not exceed maxDelayMillis "
                            + maxDelayMillis + " but was " + delay);
        }
    }

    private static void jitterIsCappedByRemainingDeadline() {
        RecoveryBudget budget = new RecoveryBudget(5, 100L, 1_000L, 1_000L,
                new Random(8L));
        budget.reset(0L);

        for (int attempt = 0; attempt < 5; attempt++) {
            long delay = budget.nextDelayMillis(0L);
            check(delay == 100L,
                    "deadline-capped delay at attempt " + (attempt + 1)
                            + " expected 100 ms but was " + delay);
            check(budget.attempts() == attempt + 1,
                    "deadline-capped attempt " + (attempt + 1) + " expected count "
                            + (attempt + 1) + " but was " + budget.attempts());
        }
        check(budget.nextDelayMillis(0L) == -1L,
                "attempt exhaustion after deadline-capped delays must reject with -1");
        check(budget.attempts() == 5,
                "rejection after deadline-capped delays must not change count; expected 5 but was "
                        + budget.attempts());
        check(!budget.expired(0L),
                "deadline capping at the reset instant must not report temporal expiry");

        RecoveryBudget remainingOne = new RecoveryBudget(1, 100L, 1_000L, 1_000L,
                new Random(8L));
        remainingOne.reset(0L);
        long oneMillisecond = remainingOne.nextDelayMillis(99L * MILLIS_IN_NANOS);
        check(oneMillisecond == 1L,
                "one remaining millisecond must cap the delay to 1 ms but was "
                        + oneMillisecond);
        check(remainingOne.attempts() == 1,
                "one-millisecond cap expected count 1 but was " + remainingOne.attempts());
    }

    private static void zeroDelayAdmissionStillConsumesAttempts() {
        RecoveryBudget budget = new RecoveryBudget(2, 100L, 0L, 0L, new Random(4L));
        budget.reset(0L);

        check(budget.nextDelayMillis(0L) == 0L,
                "zero nominal delay must be admitted as 0 ms");
        check(budget.attempts() == 1,
                "zero-delay admission expected count 1 but was " + budget.attempts());
        check(budget.nextDelayMillis(0L) == 0L,
                "second zero nominal delay must be admitted as 0 ms");
        check(budget.attempts() == 2,
                "second zero-delay admission expected count 2 but was " + budget.attempts());
        check(budget.nextDelayMillis(0L) == -1L,
                "zero-delay budget must still reject after maxAttempts");
        check(budget.attempts() == 2,
                "zero-delay rejection must not change count; expected 2 but was "
                        + budget.attempts());
        check(!budget.expired(0L),
                "zero-delay exhaustion must not report temporal expiry");
    }

    private static void assertWithinJitterBounds(long delay, long nominal, String context) {
        long lower = nominal == 0L ? 0L : Math.max(1L, nominal / 2L);
        check(delay >= lower && (nominal <= 1L ? delay <= nominal : delay < nominal),
                context + ": delay " + delay + " must be within jitter bounds [" + lower + ", "
                        + nominal + "] for nominal delay " + nominal);
    }

    private static void expectIllegalState(Runnable action, String context) {
        try {
            action.run();
            throw new AssertionError(context + " must throw IllegalStateException");
        } catch (IllegalStateException expected) {
            return;
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private RecoveryBudgetBoundaryChecks() { }
}
