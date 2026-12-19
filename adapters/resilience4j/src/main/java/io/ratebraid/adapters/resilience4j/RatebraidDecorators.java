package io.ratebraid.adapters.resilience4j;

import io.ratebraid.api.Ratebraid;
import io.ratebraid.core.RatebraidLimiter;
import io.ratebraid.core.policy.CompiledPolicySet;
import io.github.resilience4j.core.functions.CheckedRunnable;
import io.github.resilience4j.core.functions.CheckedSupplier;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Immediate admission decorators interoperable with Resilience4j 2.x functions.
 * A call spends at most one atomic Ratebraid admission, never waits for quota, and
 * does not refund admitted work when the upstream fails. Decorators have no
 * independent limiter, executor, retry loop or request cache.
 *
 * <p>Admission sources must return zero for success and a positive retry delay
 * for denial. They and the operation must be thread-safe if shared.
 */
public final class RatebraidDecorators {

    private RatebraidDecorators() {
    }

    /** Evaluate the current trusted context on each invocation, not at decoration time. */
    public static LongSupplier forContext(Ratebraid gate, Supplier<? extends Ratebraid.RequestContext> context) {
        Objects.requireNonNull(gate, "gate");
        Objects.requireNonNull(context, "context");
        return () -> gate.checkNanos(Objects.requireNonNull(context.get(), "request context"));
    }

    /** For an already bound canonical policy/key, using the same authoritative ledger. */
    public static LongSupplier forBudget(RatebraidLimiter.Budget budget, LongSupplier keyHash) {
        Objects.requireNonNull(budget, "budget");
        Objects.requireNonNull(keyHash, "keyHash");
        return () -> budget.checkNanos(keyHash.getAsLong(), System.nanoTime());
    }

    /** All trusted resolved bindings are evaluated in one core transaction. */
    public static LongSupplier forBindings(RatebraidLimiter limiter,
                                            Supplier<? extends List<CompiledPolicySet.PolicyBinding>> bindings) {
        Objects.requireNonNull(limiter, "limiter");
        Objects.requireNonNull(bindings, "bindings");
        return () -> {
            var resolved = Objects.requireNonNull(bindings.get(), "bindings");
            return limiter.checkBindings(resolved, System.nanoTime()).retryAfterNanos();
        };
    }

    public static <T> Supplier<T> decorateSupplier(LongSupplier admission, Supplier<T> operation) {
        validate(admission, operation);
        return () -> {
            requireAdmission(admission);
            return operation.get();
        };
    }

    public static Runnable decorateRunnable(LongSupplier admission, Runnable operation) {
        validate(admission, operation);
        return () -> {
            requireAdmission(admission);
            operation.run();
        };
    }

    public static <T> Callable<T> decorateCallable(LongSupplier admission, Callable<T> operation) {
        validate(admission, operation);
        return () -> {
            requireAdmission(admission);
            return operation.call();
        };
    }

    public static <T> CheckedSupplier<T> decorateCheckedSupplier(LongSupplier admission, CheckedSupplier<T> operation) {
        validate(admission, operation);
        return () -> {
            requireAdmission(admission);
            return operation.get();
        };
    }

    public static CheckedRunnable decorateCheckedRunnable(LongSupplier admission, CheckedRunnable operation) {
        validate(admission, operation);
        return () -> {
            requireAdmission(admission);
            operation.run();
        };
    }

    /** Shared request-aware decorator: no ambient context or per-request closure required. */
    public static <I, O> Function<I, O> decorateFunction(Ratebraid gate,
            Function<? super I, ? extends Ratebraid.RequestContext> context, Function<I, O> operation) {
        Objects.requireNonNull(gate, "gate");
        validate(context, operation);
        return request -> {
            requireRetryDelay(gate.checkNanos(Objects.requireNonNull(context.apply(request), "request context")));
            return operation.apply(request);
        };
    }

    /**
     * Check before starting asynchronous work. A denial returns a failed stage;
     * admitted calls return the upstream stage unchanged, including cancellation.
     * Synchronous upstream exceptions retain normal Supplier semantics.
     */
    public static <T> Supplier<CompletionStage<T>> decorateCompletionStage(
            LongSupplier admission, Supplier<? extends CompletionStage<T>> operation) {
        validate(admission, operation);
        return () -> {
            long retry = admission.getAsLong();
            if (retry > 0L) {
                return CompletableFuture.failedFuture(new RatebraidRejectedException(retry));
            }
            requireRetryDelay(retry);
            return Objects.requireNonNull(operation.get(), "upstream stage");
        };
    }

    private static void validate(Object admission, Object operation) {
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(operation, "operation");
    }

    private static void requireAdmission(LongSupplier admission) {
        requireRetryDelay(admission.getAsLong());
    }

    private static void requireRetryDelay(long retry) {
        if (retry > 0L) {
            throw new RatebraidRejectedException(retry);
        }
        if (retry < 0L) {
            throw new IllegalStateException("negative admission delay");
        }
    }
}
