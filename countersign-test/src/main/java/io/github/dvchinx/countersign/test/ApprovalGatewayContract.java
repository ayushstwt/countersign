package io.github.dvchinx.countersign.test;

import static io.github.dvchinx.countersign.test.TestReceipts.invocation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.github.dvchinx.countersign.core.model.ApprovalDecision;
import io.github.dvchinx.countersign.core.model.ApprovalRequest;
import io.github.dvchinx.countersign.core.spi.ApprovalGateway;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The tests every {@link ApprovalGateway} must pass. Passing them is the bar for merging a new gateway.
 *
 * <p>Extend this class in your gateway's test suite and implement {@link #gateway()}, {@link #approve} and
 * {@link #reject}. The last two play the human. They must answer the way a person does, through the gateway's own
 * answer path, and never complete the stage directly, or these tests pass without running your code. For a chat
 * gateway, run it against a fake chat server: find the message about {@code request.invocation().id()} and send the
 * button click to the gateway's real callback.
 *
 * <p>The contract checks that asking does not wait for the human, that the answer and the approver arrive unchanged,
 * that a request Countersign withdrew stays withdrawn, and that concurrent requests each get their own answer.
 *
 * <p>It does not check timeouts: Countersign owns the deadline and cancels the stage when it passes (ADR 0008), so a
 * gateway needs no timeout of its own. It does not check what the port leaves open either: whether a withdrawn
 * question disappears from where it was asked, or what happens when two people answer the same request. And it cannot
 * check that the gateway keeps the raw arguments out of logs and storage, as {@link ApprovalRequest} demands; test
 * that in your own suite.
 *
 * <p>Every test uses its own random invocation ids and withdraws what it leaves unanswered, so the gateway may be
 * shared between tests. The gateway and the hooks are called from threads other than the test's. Every wait ends as
 * soon as the answer arrives; the 30-second limit only keeps a broken gateway from hanging the build.
 */
public abstract class ApprovalGatewayContract {

    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final int CONCURRENT_CALLS = 20;

    /** For subclasses. */
    protected ApprovalGatewayContract() {}

    /**
     * Returns the gateway under test.
     *
     * @return the gateway; it may be the same instance for every test
     */
    protected abstract ApprovalGateway gateway();

    /**
     * Approves a request, as the human would.
     *
     * <p>If the gateway delivers questions asynchronously, wait here, with a time limit, until this one has arrived. The
     * method may return before the stage completes. If the question is gone because Countersign withdrew it, return
     * normally. Called from several threads at once.
     *
     * @param request a request the gateway was asked about
     * @param approver the identity the gateway must report as the approver
     */
    protected abstract void approve(ApprovalRequest request, String approver);

    /**
     * Rejects a request, as the human would. The rules of {@link #approve} apply.
     *
     * @param request a request the gateway was asked about
     * @param approver the identity the gateway must report as the approver
     * @param reason the reason the human gives, or {@code null} if they give none
     */
    protected abstract void reject(ApprovalRequest request, String approver, @Nullable String reason);

    /**
     * Asking returns a stage that is still open, without waiting for the human. A gateway that blocks would escape
     * Countersign's timeout, which starts only once it has the stage; one that answers by itself would approve calls
     * nobody looked at.
     */
    @Test
    void returnsAnOpenStageWithoutWaitingForTheAnswer() {
        try (Questions questions = new Questions(gateway())) {
            CompletableFuture<ApprovalDecision> answer = questions.ask(transferRequest());

            assertThat(answer).isNotDone();
        }
    }

    /** An approval reaches Countersign with the approver, who is recorded in the call's receipt. */
    @Test
    void completesTheStageWithTheApproverWhenApproved() {
        try (Questions questions = new Questions(gateway())) {
            ApprovalRequest request = transferRequest();
            CompletableFuture<ApprovalDecision> answer = questions.ask(request);

            humanApproves(request, "bob@example.com");

            assertAnswered(answer, ApprovalDecision.approved("bob@example.com"));
        }
    }

    /** A rejection reaches Countersign with the approver, for the receipt, and the reason, for the model. */
    @Test
    void completesTheStageWithTheApproverAndTheReasonWhenRejected() {
        try (Questions questions = new Questions(gateway())) {
            ApprovalRequest request = transferRequest();
            CompletableFuture<ApprovalDecision> answer = questions.ask(request);

            humanRejects(request, "bob@example.com", "Unknown payee");

            assertAnswered(answer, ApprovalDecision.rejected("bob@example.com", "Unknown payee"));
        }
    }

    /** The reason is optional: a rejection without one is still a rejection, and the gateway does not invent a text. */
    @Test
    void completesTheStageWhenRejectedWithoutAReason() {
        try (Questions questions = new Questions(gateway())) {
            ApprovalRequest request = transferRequest();
            CompletableFuture<ApprovalDecision> answer = questions.ask(request);

            humanRejects(request, "bob@example.com", null);

            assertAnswered(answer, ApprovalDecision.rejected("bob@example.com", null));
        }
    }

    /**
     * A request may have no policy id (the default decision asked for approval), no principal and no conversation id.
     * A gateway that cannot show such a request would refuse every one of them.
     */
    @Test
    void asksAboutACallWithoutOptionalFields() {
        try (Questions questions = new Questions(gateway())) {
            ApprovalRequest request =
                    new ApprovalRequest(invocation("payments.transfer", null, null), null, "Ask first", deadline());
            CompletableFuture<ApprovalDecision> answer = questions.ask(request);

            humanApproves(request, "bob@example.com");

            assertAnswered(answer, ApprovalDecision.approved("bob@example.com"));
        }
    }

    /**
     * Countersign cancels the stage when the deadline passes. That must not fail, an answer that arrives later must not
     * bring the request back, and other requests must still get their own answers.
     */
    @Test
    void keepsAWithdrawnRequestWithdrawnWhenTheAnswerComesLate() {
        try (Questions questions = new Questions(gateway())) {
            ApprovalRequest late = transferRequest();
            ApprovalRequest other = transferRequest();
            CompletableFuture<ApprovalDecision> withdrawn = questions.ask(late);
            CompletableFuture<ApprovalDecision> answer = questions.ask(other);

            withdraw(withdrawn);
            assertThat(withdrawn).isCancelled();
            assertThat(answer).as("the other request").isNotDone();

            humanApproves(late, "late@example.com");
            humanRejects(other, "bob@example.com", "Unknown payee");

            assertAnswered(answer, ApprovalDecision.rejected("bob@example.com", "Unknown payee"));
            assertThat(withdrawn).isCancelled();
        }
    }

    /**
     * Agents call tools in parallel, and people answer in parallel. Each call must get the answer given to it: mixing
     * two up would run a call that somebody rejected.
     */
    @Test
    void answersEachConcurrentRequestWithItsOwnDecision() throws Exception {
        List<ApprovalRequest> requests = IntStream.range(0, CONCURRENT_CALLS)
                .mapToObj(i -> transferRequest())
                .toList();
        List<ApprovalDecision> decisions = IntStream.range(0, CONCURRENT_CALLS)
                .mapToObj(i -> i % 2 == 0
                        ? ApprovalDecision.approved("approver-" + i + "@example.com")
                        : ApprovalDecision.rejected("approver-" + i + "@example.com", "Reason " + i))
                .toList();

        try (Questions questions = new Questions(gateway())) {
            List<CompletableFuture<ApprovalDecision>> answers =
                    atOnce(CONCURRENT_CALLS, i -> questions.ask(requests.get(i)));
            assertThat(answers).allSatisfy(answer -> assertThat(answer).isNotDone());

            atOnce(CONCURRENT_CALLS, i -> {
                switch (decisions.get(i)) {
                    case ApprovalDecision.Approved approved -> humanApproves(requests.get(i), approved.approver());
                    case ApprovalDecision.Rejected rejected ->
                        humanRejects(requests.get(i), rejected.approver(), rejected.reason());
                }
                return i;
            });

            for (int i = 0; i < CONCURRENT_CALLS; i++) {
                assertAnswered(answers.get(i), decisions.get(i));
            }
        }
    }

    private void humanApproves(ApprovalRequest request, String approver) {
        assertTimeoutPreemptively(LIMIT, () -> approve(request, approver), "approve(...) did not return");
    }

    private void humanRejects(ApprovalRequest request, String approver, @Nullable String reason) {
        assertTimeoutPreemptively(LIMIT, () -> reject(request, approver, reason), "reject(...) did not return");
    }

    private static void withdraw(CompletableFuture<ApprovalDecision> answer) {
        // The same call ToolCallGuard makes when the deadline passes.
        assertTimeoutPreemptively(
                LIMIT,
                () -> {
                    answer.cancel(false);
                },
                "cancelling the stage did not return");
    }

    private static void assertAnswered(CompletableFuture<ApprovalDecision> answer, ApprovalDecision expected) {
        assertThat(answer).succeedsWithin(LIMIT).isEqualTo(expected);
    }

    private static ApprovalRequest transferRequest() {
        return new ApprovalRequest(
                invocation("payments.transfer", "alice@example.com", "c1"),
                "transfers-need-approval",
                "Moves real money",
                deadline());
    }

    /** Far enough that a gateway which expires its own questions does not do so during a test. */
    private static Instant deadline() {
        return Instant.now().plus(Duration.ofHours(1));
    }

    /** Runs a task for each index, all released together, and returns the results in order. Any failure is rethrown. */
    private static <T> List<T> atOnce(int count, IndexedTask<T> task) throws Exception {
        CyclicBarrier start = new CyclicBarrier(count);
        List<Callable<T>> tasks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int index = i;
            tasks.add(() -> {
                start.await(LIMIT.toSeconds(), TimeUnit.SECONDS);
                return task.run(index);
            });
        }
        // Not try-with-resources: close() waits without a limit for a task that ignores interruption.
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            List<T> results = new ArrayList<>();
            for (Future<T> future : executor.invokeAll(tasks, LIMIT.toSeconds(), TimeUnit.SECONDS)) {
                assertThat(future.isCancelled())
                        .as("a concurrent call did not return within %s", LIMIT)
                        .isFalse();
                results.add(future.get());
            }
            return results;
        } finally {
            executor.shutdownNow();
        }
    }

    @FunctionalInterface
    private interface IndexedTask<T> {
        T run(int index) throws Exception;
    }

    /** Asks the gateway the way {@code ToolCallGuard} does, and withdraws what is still open at the end of the test. */
    private static final class Questions implements AutoCloseable {

        private final ApprovalGateway gateway;
        private final Queue<CompletableFuture<ApprovalDecision>> answers = new ConcurrentLinkedQueue<>();

        Questions(ApprovalGateway gateway) {
            this.gateway = gateway;
        }

        CompletableFuture<ApprovalDecision> ask(ApprovalRequest request) {
            CompletableFuture<ApprovalDecision> answer = assertTimeoutPreemptively(
                    LIMIT,
                    () -> {
                        CompletionStage<ApprovalDecision> stage = gateway.request(request);
                        assertThat(stage)
                                .as("the stage returned by request(...)")
                                .isNotNull();
                        return stage.toCompletableFuture();
                    },
                    "request(...) did not return: it must not wait for the answer");
            answers.add(answer);
            return answer;
        }

        @Override
        public void close() {
            answers.forEach(ApprovalGatewayContract::withdraw);
        }
    }
}
