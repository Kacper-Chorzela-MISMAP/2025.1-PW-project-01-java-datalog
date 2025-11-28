package cp2025.engine;

import java.util.*;
import java.util.concurrent.*;

import cp2025.engine.Datalog.*;

public class ParallelDeriver implements AbstractDeriver {
    private final int numWorkers;

    public ParallelDeriver(int numWorkers) {
        this.numWorkers = numWorkers;
    }

    @Override
    public Map<Atom, Boolean> derive(Program input, AbstractOracle oracle) throws InterruptedException {
        ParallelDeriverContext context = new ParallelDeriverContext(input, oracle);
        ConcurrentHashMap<Atom, Boolean> results = new ConcurrentHashMap<>();
        List<Future<?>> tasks = new ArrayList<>();

        ExecutorService executor = Executors.newFixedThreadPool(numWorkers);
        try {
            for (Atom query : input.queries()) {
                tasks.add(executor.submit(() -> {
                    try {
                        ParallelDeriverContext.DerivationResult result = context.deriveStatement(query);
                        results.put(query, result.derivable);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                }));
            }

            for (Future<?> task : tasks) {
                try {
                    task.get();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof InterruptedException ||
                            (cause instanceof RuntimeException && cause.getCause() instanceof InterruptedException)) {
                        throw new InterruptedException("Worker thread interrupted");
                    }

                    if (cause instanceof RuntimeException) {
                        throw (RuntimeException) cause;
                    }
                    throw new RuntimeException("Unexpected error in worker", cause);
                }
            }
        } catch (InterruptedException e) {
            context.cancelAll();
            throw e;
        } finally {
            executor.shutdownNow();
        }

        return results;
    }

    private static class ParallelDeriverContext {
        private final Program input;
        private final AbstractOracle oracle;
        private final ConcurrentHashMap<Atom, DerivationState> cache;
        private volatile boolean isCancelled = false;

        /**
         * Immutable map for fast access to all rules with a given head predicate.
         */
        private final Map<Predicate, List<Rule>> predicateToRules;

        /**
         * Tracks recursion depth per thread to identify top-level calls.
         */
        private final ThreadLocal<Integer> derivationDepth = ThreadLocal.withInitial(() -> 0);

        public ParallelDeriverContext(Program input, AbstractOracle oracle) {
            this.input = input;
            this.oracle = oracle;
            this.cache = new ConcurrentHashMap<>();

            // Build the predicateToRules map.
            this.predicateToRules = input.rules().stream().collect(
                    java.util.stream.Collectors.groupingBy(rule -> rule.head().predicate()));
        }

        public void cancelAll() {
            this.isCancelled = true;
        }

        public boolean isCancelled() {
            return isCancelled;
        }

        private record DerivationResult(boolean derivable, Set<Atom> failedStatements) {}

        /**
         * Returns true if this is a top-level derivation call (depth == 1).
         * Used to determine when to cache failed statements.
         */
        private boolean isTopLevel() {
            return derivationDepth.get() == 1;
        }

        /**
         * Main entry point for deriving a statement.
         * Manages recursion depth tracking.
         */
        public DerivationResult deriveStatement(Atom goal) throws InterruptedException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }

            int depth = derivationDepth.get() + 1;
            derivationDepth.set(depth);

            try {
                return deriveStatementInternal(goal);
            } finally {
                derivationDepth.set(depth - 1);
            }
        }

        /**
         * Internal implementation of statement derivation.
         * Handles caching, cycle detection, oracle calls, and rule-based derivation.
         */
        private DerivationResult deriveStatementInternal(Atom goal) throws InterruptedException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }

            // Get or create state for this atom
            DerivationState state = cache.computeIfAbsent(goal, DerivationState::new);

            // Cycle detection: if this thread is already deriving this statement, return false
            if (state.isProcessedByCurrentThread()) {
                // Add goal to failedStatements to indicate the result depends on this loop.
                return new DerivationResult(false, Set.of(goal));
            }

            try {
                // Check if result already computed
                Boolean existingResult = state.registerOrGetResult();
                if (existingResult != null) {
                    return new DerivationResult(existingResult, Set.of());
                }

                // Use oracle if predicate is calculatable
                if (oracle.isCalculatable(goal.predicate())) {
                    boolean result = oracle.calculate(goal);
                    state.complete(result);
                    return new DerivationResult(result, Set.of());
                }

                // Derive using rules
                DerivationResult result = deriveNewStatement(goal, state);

                if (result.derivable) {
                    state.complete(true);
                } else if (isTopLevel()) {
                    // At top level, cache all failed statements
                    for (Atom s : result.failedStatements) {
                        DerivationState failedStatementState = cache.computeIfAbsent(s, DerivationState::new);
                        failedStatementState.complete(false);
                    }
                }
                return result;

            } catch (InterruptedException e) {
                // Global cancellation - propagate immediately
                if (isCancelled()) {
                    throw new InterruptedException("Global cancellation");
                }

                // Check if result was computed by another thread while we were interrupted
                Boolean result = state.getResult();
                if (result != null) {
                    return new DerivationResult(result, Set.of());
                }

                // Re-interrupt and propagate
                Thread.currentThread().interrupt();
                throw e;

            } finally {
                state.unregisterThread();

                if (Thread.interrupted()) {
                    if (isCancelled()) {
                        Thread.currentThread().interrupt();
                    }
                    else if (state.getResult() == null) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }

        /**
         * Derives a statement by trying all applicable rules and variable assignments.
         */
        private DerivationResult deriveNewStatement(Atom goal, DerivationState state) throws InterruptedException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }

            Set<Atom> failedStatements = new HashSet<>();

            List<Rule> rules = predicateToRules.get(goal.predicate());
            if (rules == null) {
                failedStatements.add(goal);
                return new DerivationResult(false, failedStatements);
            }

            // Try each rule
            for (Rule rule : rules) {
                Optional<List<Atom>> partiallyAssignedBodyOpt = Unifier.unify(rule, goal);
                if (partiallyAssignedBodyOpt.isEmpty()) continue;

                List<Atom> partiallyAssignedBody = partiallyAssignedBodyOpt.get();
                List<Variable> variables = Datalog.getVariables(partiallyAssignedBody);

                // Try all variable assignments
                FunctionGenerator<Variable, Constant> iterator = new FunctionGenerator<>(variables, input.constants());
                for (Map<Variable, Constant> assignment : iterator) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException();
                    }

                    List<Atom> assignedBody = Unifier.applyAssignment(partiallyAssignedBody, assignment);
                    DerivationResult result = deriveBody(assignedBody);

                    if (result.derivable) {
                        return new DerivationResult(true, Set.of());
                    }
                    failedStatements.addAll(result.failedStatements);
                }
            }

            failedStatements.add(goal);
            return new DerivationResult(false, failedStatements);
        }

        /**
         * Derives all statements in a rule body (conjunction).
         * Returns true only if all statements are derivable.
         */
        private DerivationResult deriveBody(List<Atom> body) throws InterruptedException {
            for (Atom statement : body) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException();
                }

                DerivationResult result = deriveStatement(statement);

                if (!result.derivable) {
                    return new DerivationResult(false, result.failedStatements);
                }
            }
            return new DerivationResult(true, Set.of());
        }
    }

    /**
     * Manages the state of deriving a single atom across multiple threads.
     * Handles synchronization, caching, and notification of waiting threads.
     */
    private static class DerivationState {
        private final Set<Thread> activeThreads = ConcurrentHashMap.newKeySet();
        private volatile Boolean result = null;

        public DerivationState(Atom atom) {
        }

        public synchronized Boolean registerOrGetResult() {
            if (result != null) {
                return result;
            }
            activeThreads.add(Thread.currentThread());
            return null;
        }

        public synchronized void unregisterThread() {
            activeThreads.remove(Thread.currentThread());
        }

        public boolean isProcessedByCurrentThread() {
            return activeThreads.contains(Thread.currentThread());
        }

        public Boolean getResult() {
            return result;
        }

        public synchronized void complete(boolean value) {
            if (this.result != null) {
                return; // Already completed
            }

            this.result = value;
            for (Thread t : activeThreads) {
                if (t != Thread.currentThread()) {
                    t.interrupt();
                }
            }
            activeThreads.clear();
        }
    }
}
