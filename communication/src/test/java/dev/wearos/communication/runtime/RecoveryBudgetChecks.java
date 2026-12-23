package dev.wearos.communication.runtime;

import java.util.Random;

public final class RecoveryBudgetChecks {
    public static void main(String[] args) {
        RecoveryBudget budget = new RecoveryBudget(4, 1000, 100, 250, new Random(7L));
        budget.reset(10_000_000_000L);
        check(budget.nextDelayMillis(10_000_000_000L) >= 50, "first delay lower bound");
        check(budget.nextDelayMillis(10_000_000_000L) >= 50, "second delay lower bound");
        check(budget.nextDelayMillis(10_000_000_000L) <= 250, "cap");
        check(budget.attempts() == 3, "attempt count");
        check(!budget.expired(10_500_000_000L), "deadline not reached");
        check(budget.nextDelayMillis(11_000_000_000L) == -1L, "deadline exhaustion");

        RecoveryBudget monotonic = new RecoveryBudget(2, 100, 10, 10, new Random(1L));
        monotonic.reset(1_000_000_000L);
        monotonic.nextDelayMillis(1_050_000_000L);
        check(!monotonic.expired(1_010_000_000L), "time does not move backwards");

        RecoveryBudget overflow = new RecoveryBudget(2, 1, Long.MAX_VALUE,
                Long.MAX_VALUE, new Random(2L));
        overflow.reset(Long.MIN_VALUE);
        check(overflow.nextDelayMillis(Long.MAX_VALUE) == -1L, "elapsed overflow is safe");

        RecoveryBudget wrapped = new RecoveryBudget(2, 100, 10, 10, new Random(1L));
        wrapped.reset(Long.MAX_VALUE - 50_000_000L);
        check(!wrapped.expired(Long.MIN_VALUE + 20_000_000L), "signed wrap remains within deadline");
        check(wrapped.expired(Long.MIN_VALUE + 60_000_000L), "signed wrap deadline expires");

        expectInvalid(() -> new RecoveryBudget(0, 1, 0, 0, new Random()));
        expectInvalid(() -> new RecoveryBudget(1, -1, 0, 0, new Random()));
        expectInvalid(() -> new RecoveryBudget(1, 1, 2, 1, new Random()));
        System.out.println("RecoveryBudgetChecks passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectInvalid(Runnable action) {
        try { action.run(); throw new AssertionError("expected invalid bounds"); }
        catch (IllegalArgumentException expected) { }
    }

    private RecoveryBudgetChecks() { }
}
