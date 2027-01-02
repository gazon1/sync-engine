# Source-test traceability matrix

Every regression test of the source application (SingularityApp) that covers a behavior of
the extracted library has a traceable disposition. A disposition is one of:

| Disposition | Meaning |
| --- | --- |
| `PORTED` | The scenario was adapted to this repository and runs here as an executable test. |
| `COVERED_BY_EXISTING_TEST` | The scenario is covered by a test that already exists here; the mapping names it. |
| `RETAINED_IN_SING_INTEGRATION` | The scenario needs Room, the Supabase client, the app models or the app composition and stays in SingularityApp. |
| `INTENTIONALLY_NOT_APPLICABLE` | The scenario describes an application concept that the library deliberately does not have. The reason names the concept. |

The source of the source tests is the SingularityApp repository at commit
`1a8914b5bdeb5adb428a70e70c1113abdea68743` and the pull request
[#3944](https://github.com/gazon1/sing/pull/3944), which was merged with head commit
`abcc913996a521f3e9cbc8386e0d93504d646a9e`. The inventory of this matrix is the test
directory of that merged commit:
`shared/src/jvmTest/kotlin/com/singularity/todo/core/sync` at `abcc9139`. Every test file
of that directory has a disposition below, either in a row of its own or in a row that
names it. The tests of this repository live in the `commonTest` source sets of the two
production modules.

No source assertion was weakened to make the extraction pass. Where a design decision of the
library differs from the source application, the difference is documented in the row and
covered by a test here.

## The pull phase of the source application

| Source test | Disposition | Here |
| --- | --- | --- |
| `PullPhaseTest` - *pull returns NotRun when not signed in* | INTENTIONALLY_NOT_APPLICABLE | The library has no session state. The equivalent decision is the scope provider answering "no scope"; the phase then reports `SCOPE_GONE` without a fetch. `PullPhaseTest.noLiveLeaseAtCaptureReturnsScopeGone` |
| `PullPhaseTest` - *empty page returns zero summary and idle status* | PORTED | `PullPhaseTest.emptyFinalPageWithoutNextCursorCompletesWithoutApplyingOrCommitting`, `emptyFinalPageWithRepeatedCursorCompletesWithoutCommitting` |
| `PullPhaseTest` - *a page of exactly PULL_PAGE_SIZE events triggers another pull* | PORTED | `PullPaginationTest.everyPageIsFetchedFromTheCursorThePreviousPageCommitted` |
| `PullPhaseTest` - *pull stalls when event has no handler* | PORTED | `PullCursorHoldsAtUnreadableEventTest.anUnsupportedEventHoldsTheCursorWithoutADeadLetter` |
| `PullPhaseTest` - *stalled pull does not advance the cursor* | PORTED | `PullCursorPolicyTableTest.everyPageShapeFollowsTheCursorPolicy`, `PullCursorHoldsAtUnreadableEventTest.aCorruptEventHoldsTheCursorAndShelvesTheUnreadablePayload` |
| `PullPhaseTest` - *stalled pull leaves status on Failure* | INTENTIONALLY_NOT_APPLICABLE | The library has no status state machine; it returns `PullStatus.HELD` with a reason code and leaves the status to the consumer. |
| `PullPhaseTest` - *event for a different profile is skipped and cursor advances* | PORTED | The engine behavior of a safe skip is ported: `PullCursorHoldsAtUnreadableEventTest.aSkippedEventIsSafeAndLetsTheCursorAdvance`. The decision "this event belongs to another profile" is the consumer's applier decision. |
| `PullPhaseTest` - *multiple pages are processed until the feed is exhausted* | PORTED | `PullPaginationTest.everyPageIsFetchedFromTheCursorThePreviousPageCommitted` |
| `PullPhaseTest` - *pull uses the scope parameter, not re-reading scopeProvider* | PORTED | `CoordinatorAndEngineTest.scopeSwitchDuringActiveCycleRunsNewScopeAfterCurrentCycle`, `PullPhaseTest.staleLeaseBetweenPagesReturnsScopeGoneAndPreservesCommittedCursor` |
| `PullPhaseTest` - *a fatal error escapes the failure conversion* | PORTED | `PushPhaseTest.diagnosticsAssertionErrorIsNotSuppressed`, `CoordinatorAndEngineTest.diagnosticsAssertionErrorIsNotSuppressedByEngine` |
| `PullPhaseTest` - *API exception produces a failed result* | PORTED | `PullPhaseTest.fetchFailureBeforeFirstCommitReturnsFailedAndKeepsCursor` |
| `PullPhaseTest` - *successful pull records the correct summary and advances cursor* | PORTED | `PullPhaseTest.safeEventsCommitCursorAndHasMoreFetchesFromNewCursor` |
| `PullPhaseTest` - *a successful pull refreshes an existing shadow's confirmedJson* | PORTED | The engine confirms the confirmed state of the applied document through the storage port: `PullShadowConfirmationTest.anAppliedInboundDocumentConfirmsTheConfirmedStateOfTheServer`, `PullShadowConfirmationTest.theInFlightMarkerAndTheInFlightFieldsSurviveTheConfirmation`. A redelivery of an event whose state is already local confirms as well, so a crash between the apply and the confirmation is recovered: `PullShadowConfirmationTest.aSupersededEventConfirmsTheConfirmedStateOfTheServer`, `PullShadowConfirmationTest.aCrashBetweenApplyAndConfirmationIsRecoveredByTheRedelivery`, `PullShadowConfirmationTest.aSupersededOldEventDoesNotOverwriteANewerConfirmedVersion`. The Room transaction that writes the row stays in SingularityApp (`SyncEngineProductionPullShadowTest`). |
| `PullPhaseTest` - *a successful pull inserts a shadow when none exists* | PORTED | The engine asks the storage to confirm the document, and the storage inserts the missing shadow: `PullShadowConfirmationTest.aDocumentThisDeviceNeverPushedGetsItsShadowOnTheFirstPull`. The independent consumer proves the same behavior with its own storage: `LocalConsumerScenarioTest.localMutationIsPushedAndRemoteEventIsApplied`. |
| `PullPhaseTest` - *pull cursor policy table* (`PullCursorPolicyTableTest`) | PORTED | `PullCursorPolicyTableTest.everyPageShapeFollowsTheCursorPolicy` covers the same seven page shapes in one table, and `PullClassificationPolicyTest.everyClassificationHasExactlyOnePolicy` covers the cursor decision and the summary tally of every classification of an event. |
| `PullPaginationTest` (PR #3944) | PORTED | `PullPaginationTest.everyPageIsFetchedFromTheCursorThePreviousPageCommitted`, `PullPaginationTest.aCycleThatReachesThePageLimitIsNeverReportedAsCommitted`, `PullPaginationTest.thePageLimitIsPerCycleAndTheNextCycleResumesFromTheCommittedCursor`, `PullPaginationTest.aTerminalPageWithoutMoreEndsTheCycleEvenWhenTheCursorDoesNotAdvance`. The units of the source application are ported as well: `PullPaginationUnitsTest.everyProtocolViolationOfAPageIsBoundedByTheValidator`, `PullPaginationUnitsTest.thePaginationPolicyOnlyCountsADifferentCursorAsProgress`, `PullPaginationUnitsTest.theFetcherTurnsAFailedFetchIntoAFailedFetchAndNotIntoAProtocolViolation`. The "readable prefix" and "highest position" rules of the source application describe its wire protocol (a position and a violation marker per page) and stay with the consumer's adapter. |
| `PullPhaseStagesTest` (PR #3944) | PORTED | `PullPhaseStagesTest.theStagesRunInTheOrderFetchValidateApplyCommit`, `PullPhaseStagesTest.anInvalidPageIsRejectedAfterTheFetchAndBeforeAnyApply`, `PullPhaseStagesTest.anUnsafeEventStopsThePageBeforeTheCursorCommit`, `PullPhaseStagesTest.aCommitFailureLeavesTheAppliedEventsUncommittedAndReplayable`, `PullPhaseStagesTest.aRestartAfterACommitFailureReplaysTheEventsAndThenCommits` |
| `PullCursorHoldsAtUnreadableEventTest` (PR #3944) | PORTED | `PullCursorHoldsAtUnreadableEventTest.aCorruptEventHoldsTheCursorAndShelvesTheUnreadablePayload`, `anUnsupportedEventHoldsTheCursorWithoutADeadLetter`, `aRetryableEventHoldsTheCursorWithoutADeadLetter`, `aSkippedEventIsSafeAndLetsTheCursorAdvance`, `aSupersededEventIsSafeAndLetsTheCursorAdvance`, `theEventsBeforeAnUnreadableEventAreAppliedButNotCommitted`. The unreadable event is offered again: `PullPhaseTest.crashAfterApplyBeforeCommitReplaysIdempotentlyThenCommits`. The "window the server filtered for this client" case is a server-side filter and stays in SingularityApp. |
| `PullPhaseProtocolViolationTest` (PR #3944) | PORTED | `PullPhaseProtocolViolationTest.everyProtocolViolationHoldsTheCursorWithoutApplyingOrCommitting` (a table of the same violations), `PullPhaseProtocolViolationTest.aProtocolViolationIsNotRefetched` |
| `PullPhaseShadowWiringTest` (PR #3944) | COVERED_BY_EXISTING_TEST | The extracted `PullPhase` takes the applier and the storage as required constructor parameters, and the storage port carries the confirmation of a pulled document as a required operation; the machine-checked evidence is the binary API baseline `sync-engine/api/jvm/sync-engine.api`. The runtime evidence is `PullShadowConfirmationTest.theProductionCompositionCannotOmitTheConfirmation`. The registry itself stays in SingularityApp (see `HandlerRegistry` below). |
| `SyncEngineProductionPullShadowTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The production Room and Koin wiring evidence. |
| `ProfileRecoveryAfterLegacyUpgradeTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The profile snapshot and the migration of a legacy client are consumer behavior. |
| `ProfileSnapshotBoundaryTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The profile snapshot boundary is consumer behavior. The library's counterpart is the safe supersede: `PullCursorHoldsAtUnreadableEventTest.aSupersededEventIsSafeAndLetsTheCursorAdvance`. |
| `PullPhaseProfileTombstoneTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The tombstone of a profile is consumer behavior. |
| `SyncBootstrapperDispatchTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The DocType dispatch table is consumer behavior. The library's counterpart is the unsupported-event classification: `PullCursorHoldsAtUnreadableEventTest.anUnsupportedEventHoldsTheCursorWithoutADeadLetter`. |
| `SyncBinaryWirePullTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The binary wire codec and the JSON/Protobuf parity evidence stay with the consumer's codec. The library tests the decoded contract values: `ContractSerializationTest`. |
| `ApplyOutcomeArmsTest` | PORTED | `PortContractTest.unsafeApplyOutcomesAreDistinctAndCarryReasonCodes`. The arms of the apply outcome are exactly the cursor decision: only `Applied`, `Skipped` and `Superseded` advance the cursor, and there is no conflict arm on this path - the conflict belongs to the push outcome: `PushOutcomeTest.conflictIsNotTerminalRejection`. |
| `BuildPatchDiffTest` | PORTED | `HlcAndPatchTest.diffProducesSetForChangedAndAddedAndUnsetForRemoved`, `HlcAndPatchTest.explicitNullIsSetNotUnsetAndMissingFieldIsNoOperation`. The builder diffs against the fields the caller passes as confirmed (`SyncPatchBuilder.diffOperations`); the promotion of the in-flight fields to the confirmed state is the settlement: `PushPhaseTest.acceptedOutcomePromotesInFlightFieldsToConfirmedShadow`. The DocType registry, the field allowlist and the app models stay in SingularityApp. |
| `PullEventHandlerTest` | RETAINED_IN_SING_INTEGRATION | The handlers of the application documents. The library delegates every event to the consumer's applier: `SyncEventApplier.apply`. |
| `SyncPullDeletedProfileApplyTest` | PORTED | The portable part is the incarnation guard: a late inbound write cannot settle and cannot advance the cursor of a deleted or recreated scope - `PullPhaseTest.staleLeaseDuringApplyReturnsScopeGoneAndDoesNotCommit`, `PullPhaseTest.staleLeaseAtCommitIsRejectedAndCursorDoesNotAdvance`. The tombstone of a deleted profile and the target document of the application stay in SingularityApp. |
| `SyncProtocolTest`, `SyncApiClientTest` | RETAINED_IN_SING_INTEGRATION | The wire protocol and the Supabase client of the application. The library talks to the `SyncTransport` port and never sees a wire format. |

## The push phase of the source application

| Source test | Disposition | Here |
| --- | --- | --- |
| `PushPhaseTest` - *superseded patch is counted but not re-sent* | PORTED | `PushPhaseTest.staleInFlightResponseCannotConfirmNewerShadow`, `PushPhaseTest.staleAcceptedResponseCannotSettleShadowWithNullInFlightMarker` |
| `PushPhaseTest` - *server confirmed ok but the outbox row was already removed counts as superseded* | PORTED | `PushPhaseTest.staleAcceptedResponseWithoutOutboxRecordDoesNotTouchShadow` |
| `PushPhaseTest` - *dead-letter is filed under the captured scope, not a re-read scope* | PORTED | `PushPhaseTest.validOutboundShelvingStoresDeadLetterRemovesOutboxAndClearsMarker`, `PushPhaseTest.terminalRejectionForAccountScopePatchDeadLettersUnderOriginalScope` |
| `PushPhaseTest` - *dead-letter keeps the profile of the row it was shelved from* | PORTED | `PushPhaseTest.terminalRejectionForAccountScopePatchDeadLettersWithProfileCycleContext` |
| `PushPhaseTest` - *push returns zero summary when not signed in* | INTENTIONALLY_NOT_APPLICABLE | The library has no session state. The equivalent decision is a scope without a live incarnation: `PushPhaseTest.withoutALiveLeaseThePushDoesNothingAndClaimsNothing`. |
| `PushPhaseTest` - *push returns zero summary when outbox is empty* | PORTED | `PushPhaseTest.anEmptyOutboxProducesAZeroSummaryWithoutATransportCall` |
| `PushPhaseTest` - *scope read error produces a failed result* | PORTED | `PushPhaseTest.leaseCheckFailurePropagatesAndReleasesClaims` |
| `PushPhaseTest` - *exhausted patch is moved to dead-letter, not deleted* | PORTED | `PushPhaseTest.retryBudgetExhaustionDeadLettersAsReturnableRetryKind` |
| `PushPhaseTest` - *non-exhausted patch is deferred with backoff, not dead-lettered* | PORTED | `PushPhaseTest.retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes` (the retry budget and the identity are preserved). The backoff schedule itself is the consumer's scheduling policy. |
| `PushPhaseTest` - *lost race is resolved and outbox row is removed* | PORTED | The classification is ported: `PushPhaseTest.staleConflictResponseWithMismatchedMarkerDoesNotClearShadowOrOutbox`. The resolution of the race (which row survives) is the consumer's adapter decision. |
| `PushPhaseTest` - *push response is discarded when account changes mid-cycle* | PORTED | `ScopeChangeDuringPushTest.anIncarnationChangeDuringAnInFlightPushCannotSettleTheOldWork`, `PushPhaseTest.staleLeaseDuringPushRejectsSettlementAndPreservesOutbox` |
| `PushPhaseTest` - *API exception produces a PhaseResult Failed* | PORTED | `PushPhaseTest.deliveryUnknownFromTransportExceptionPreservesIdAndIsNotSuccessOrRejection` |
| `PushPhaseTest` - *a payload that cannot be decoded leaves the row on the queue* | RETAINED_IN_SING_INTEGRATION | The decoding of the wire payload is the consumer's transport adapter. The library's counterpart is the classification of an unreadable inbound event: `PullCursorHoldsAtUnreadableEventTest.aCorruptEventHoldsTheCursorAndShelvesTheUnreadablePayload`. |
| `PushPhaseTest` - *every claimed row goes back onto the queue, not only the last batch* | PORTED | `PushPhaseTest.cancellationReleasesClaimsWithoutLosingOutboxWork`, `PushPhaseTest.cancellationAtClaimBoundaryReleasesClaimedRecordsAndPreservesOutbox` |
| `PushPhaseTest` - *push sets status to Pushing on entry and Idle on exit* | INTENTIONALLY_NOT_APPLICABLE | The library has no status state machine; the consumer owns the UI status. |
| `PushPhaseTest` - *push failure leaves status on Failure* | INTENTIONALLY_NOT_APPLICABLE | The library has no status state machine. |
| `PushPhaseTest` - *an ordinary transport exception becomes a failed phase* | PORTED | `PushPhaseTest.deliveryUnknownFromTransportExceptionPreservesIdAndIsNotSuccessOrRejection` |
| `PushPhaseTest` - *cancellation propagates instead of becoming a failed phase* | PORTED | `PushPhaseTest.cancellationReleasesClaimsWithoutLosingOutboxWork`, `PullPhaseTest.fetchCancellationIsRethrownWithoutCommit` |
| `PushPhaseTest` - *cancelling the running push releases its claim* | PORTED | `PushPhaseTest.cancellationImmediatelyAfterClaimReleasesClaimsWithoutPushOrSettlement` |
| `PushPhaseTest` - *a fatal error escapes the failure conversion* | PORTED | `PushPhaseTest.diagnosticsAssertionErrorIsNotSuppressed` |
| `PushPhaseTest` - *a batch refused for its protocol version leaves the queued work queued* | RETAINED_IN_SING_INTEGRATION | The protocol version is wire metadata of the consumer's transport. The library's counterpart is the definitive rejection: `PushPhaseTest.terminalRejectionDeadLettersAsNonReturnableKind`. |
| `PushPhaseProfileDeletedTest` - *a patch refused with profile_deleted is shelved and not retried* | PORTED | `PushPhaseTest.terminalRejectionDeadLettersAsNonReturnableKind`, `PushPhaseTest.terminalRejectionForAccountScopePatchDeadLettersUnderOriginalScope`. The reason code of the refusal is the consumer's text; the library keeps the operation identity, the scope and the dead-letter kind. |
| `PushPhaseProfileDeletedTest` - *another terminal error is shelved under its own reason* | PORTED | `PushPhaseTest.validOutboundShelvingStoresDeadLetterRemovesOutboxAndClearsMarker` |
| `PushPhaseDeadLetterTest` | PORTED | `PushPhaseTest.retryBudgetExhaustionDeadLettersAsReturnableRetryKind`, `PushPhaseTest.terminalRejectionDeadLettersAsNonReturnableKind`, `PushPhaseTest.shelvingWithMissingOutboxDoesNotMutateState`, `PushPhaseTest.shelvingWithMissingShadowDoesNotRemoveOutboxOrDeadLetter`, `PushPhaseTest.shelvingWithNullInFlightMarkerDoesNotDeadLetterOrRemoveOutbox` |
| `PatchRetryPolicyTest` | PORTED | The budget and its exhaustion are library policy: `PushPhaseTest.retryBudgetExhaustionDeadLettersAsReturnableRetryKind`, `PushPhaseTest.retryableAndUnknownOutcomesPreserveIdentityScopeAndAttemptsAcrossScopes`. The exponential delay, its cap and the configuration of the delay are the scheduling policy of the consumer. |
| `SyncOutboxExhaustionTest` | PORTED | `PushPhaseTest.retryBudgetExhaustionDeadLettersAsReturnableRetryKind`, `PushPhaseTest.retryBudgetExhaustionForAccountScopePatchDeadLettersUnderOriginalScope`. The shelved patch keeps its own scope and its own identity. |
| `SyncTerminalRejectionTest` | PORTED | `PushPhaseTest.terminalRejectionDeadLettersAsNonReturnableKind`, `PushPhaseTest.validOutboundShelvingStoresDeadLetterRemovesOutboxAndClearsMarker`. The projection of a refusal as unsent work is the status of the application. |
| `SyncOutboxClaimFakeTest` | RETAINED_IN_SING_INTEGRATION | The claim token of the Room DAO of the application. The library's counterpart is the claim boundary and the release of a claim: `PushPhaseTest.cancellationReleasesClaimsWithoutLosingOutboxWork`, `PushPhaseTest.claimOutboxRejectsStaleLeaseAtStorageBoundaryAndLeavesNewIncarnationWork`. |
| `SyncOutboxRestartTest` | RETAINED_IN_SING_INTEGRATION | The durability of an offline edit in the Room outbox of the application. The library's restart determinism: `PullPhaseStagesTest.aRestartAfterACommitFailureReplaysTheEventsAndThenCommits`. |
| `SyncShelfReturnTest` | RETAINED_IN_SING_INTEGRATION | The shelf of the application and the transaction that returns a shelved patch to the queue. The library's counterpart is the returnable dead-letter kind: `PushPhaseTest.retryBudgetExhaustionDeadLettersAsReturnableRetryKind`. |
| `SyncShelfVisibilityTest` | RETAINED_IN_SING_INTEGRATION | The projection of the pending work of the application. |
| `SyncShelfWriteCostTest` | RETAINED_IN_SING_INTEGRATION | The write cost of the Room shelf of the application. The library owns no persistence and writes no shelf. |

## The engine and the coordinator of the source application

| Source test | Disposition | Here |
| --- | --- | --- |
| `SyncEngineTest` - *syncOnce returns NothingToDo when scope is null* | PORTED | `CoordinatorAndEngineTest.noActiveScopeReturnsNoScopeAndDoesNothing` |
| `SyncEngineTest` - *syncOnce returns Completed when signed out with empty outbox* | PORTED | `CoordinatorAndEngineTest.noActiveScopeReturnsNoScopeAndDoesNothing`, `PushPhaseTest.anEmptyOutboxProducesAZeroSummaryWithoutATransportCall` |
| `SyncEngineTest` - *syncOnce returns CouldNotStart when scope read throws* | PORTED | The library has no result wrapper: a failing port propagates and the cycle reports it. `CoordinatorAndEngineTest.diagnosticsFailureDoesNotMaskEngineFailure`, `PushPhaseTest.leaseCheckFailurePropagatesAndReleasesClaims` |
| `SyncEngineTest` - *syncOnce returns CouldNotStart when cursor read throws* | PORTED | `PullPhaseTest.commitFailureWithLeaseMessageWhileLeaseCurrentReturnsHeldAndKeepsCursor`, `PullPhaseTest.fetchFailureBeforeFirstCommitReturnsFailedAndKeepsCursor` |
| `SyncEngineTest` - *syncOnce returns Completed with correct summaries* | PORTED | `CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap`, `PushPhaseTest.acceptedOutcomeSettlesShadowCarryingTheClaimedPatchId`, `PullPhaseTest.safeEventsCommitCursorAndHasMoreFetchesFromNewCursor` |
| `SyncEngineTest` - *syncOnce updates lastPush and lastPull StateFlows* | INTENTIONALLY_NOT_APPLICABLE | The library exposes no `Flow` and no status state; the contract has no `Flow` either. The status state of the application stays in SingularityApp. |
| `SyncEngineTest` - *syncOnce returns Completed with failed push when push phase throws* | PORTED | `CoordinatorAndEngineTest.diagnosticsFailureDoesNotMaskEngineFailure`, `DiagnosticsAndTimeTest.anObserverFailureDuringASyncFailureDoesNotMaskTheOriginalFailure` |
| `SyncEngineTest` - *enqueue when signed out is a silent no-op* | RETAINED_IN_SING_INTEGRATION | The enqueue API and its result policy are consumer behavior (`SyncEngineEnqueueReportsFailureTest`). The library's counterpart is the port contract: `PortContractTest.enqueueWithShadowIsASingleOperationCarryingBothRecords`. |
| `SyncEngineTest` - *two enqueues for the same entity produce one patch* | PORTED | The coalescing policy is library code: `HlcAndPatchTest.coalesceSupersedesEarlierOperationsForTheSameFieldPreservingOrder`. The enqueue path itself stays in SingularityApp. |
| `SyncEngineTest` - *enqueue scope read failure is classified as Persistence* | RETAINED_IN_SING_INTEGRATION | The error classification (`AppError`) is consumer behavior. |
| `SyncEngineTest` - *enqueue outbox delete failure is classified as Persistence* | RETAINED_IN_SING_INTEGRATION | The error classification and the Room DAO are consumer behavior. |
| `SyncEngineTest` - *enqueue outbox insert failure is classified as Persistence* | RETAINED_IN_SING_INTEGRATION | The error classification and the Room DAO are consumer behavior. |
| `SyncEngineTest` - *enqueue calls deleteByEntity for the existing patch of the same entity* | RETAINED_IN_SING_INTEGRATION | The Room DAO of the consumer's outbox. |
| `SyncCoordinatorTest` - *close then request returns NothingToDo* | INTENTIONALLY_NOT_APPLICABLE | The library's coordinator has no lifecycle: it is closed by cancelling the scope of the caller. |
| `SyncCoordinatorTest` - *request after close returns NothingToDo even if cycles ran before close* | INTENTIONALLY_NOT_APPLICABLE | The library's coordinator has no lifecycle. |
| `SyncCoordinatorTest` - *lastOutcome is set after a successful cycle* | INTENTIONALLY_NOT_APPLICABLE | The library returns the outcome of the call (`SyncCycleResult`) instead of storing a last-outcome state; the consumer owns the stored status. |
| `SyncCoordinatorTest` - *sequential requests run one cycle each* | PORTED | `CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap`, `CoordinatorAndEngineTest.triggerDuringActiveCycleRunsOnceAfterCompletionWithoutLostRequests` |
| `SyncCoordinatorTest` - *runCycle exception is wrapped with the original cause preserved* | PORTED | The library propagates the original throwable: `CoordinatorAndEngineTest.exceptionReleasesRunnerAndKeepsRegisteredPendingRequest` |
| `SyncCoordinatorTest` - *runCycle exception AppError has the correct code* | INTENTIONALLY_NOT_APPLICABLE | `AppError` is the error type of the application; the library has no error type and no error codes. |
| `SyncCoordinatorTest` - *close is idempotent* | INTENTIONALLY_NOT_APPLICABLE | The library's coordinator has no lifecycle. |
| `SyncCoordinatorCoalescingTest` - *a single request runs exactly one cycle* | PORTED | `CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap` |
| `SyncCoordinatorCoalescingTest` - *cycles never overlap* | PORTED | `CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap` |
| `SyncCoordinatorCoalescingTest` - *ten concurrent requests produce at most one cycle plus one follow-up* | PORTED | `CoordinatorAndEngineTest.triggerDuringActiveCycleRunsOnceAfterCompletionWithoutLostRequests`, `ScopeCaptureOrderTest.concurrentRequestsForTheSameScopeCoalesceIntoOneFollowUpCycle` |
| `SyncCoordinatorCoalescingTest` - *every requester is answered with an outcome, not a skip* | PORTED | `CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap` (the answer is `SyncCycleResult.Coalesced` or `Ran`) |
| `SyncCoordinatorCoalescingTest` - *a request during a cycle receives its completion and queues one follow-up* | PORTED | `CoordinatorAndEngineTest.triggerDuringActiveCycleRunsOnceAfterCompletionWithoutLostRequests` |
| `SyncCoordinatorCoalescingTest` - *a throwing cycle does not stop the coordinator* | PORTED | `CoordinatorAndEngineTest.exceptionReleasesRunnerAndKeepsRegisteredPendingRequest` |
| `SyncCoordinatorCoalescingTest` - *a failure from the cycle keeps the throwable that caused it* | PORTED | `CoordinatorAndEngineTest.exceptionReleasesRunnerAndKeepsRegisteredPendingRequest` |
| `SyncCoordinatorCoalescingTest` - *a waiter is released when the coordinator closes* | INTENTIONALLY_NOT_APPLICABLE | The library's coordinator has no lifecycle. |
| `SyncCoordinatorCoalescingTest` - *a waiter survives a cycle that completes after the coordinator closed* | INTENTIONALLY_NOT_APPLICABLE | The library's coordinator has no lifecycle. |
| `SyncCoordinatorAccountSwitchBarrierTest` | PORTED | `ScopeChangeDuringPushTest.aScopeChangeDuringAnInFlightPushSkipsThePullOfTheOldScope`, `CoordinatorAndEngineTest.scopeChangeWhileWaitingForRunnerSkipsOldScopeAndAllowsNewScopeCycle`, `ScopeCaptureOrderTest.outOfOrderScopeCaptureDoesNotDropTheTriggerOfTheActiveScope`, `ScopeCaptureOrderTest.aLateScopeResolutionDoesNotEvictThePendingWorkOfANewerRequest`, `ScopeCaptureOrderTest.aSuspendedScopeResolutionDoesNotBlockTheCompletionOfTheRunningCycle` |
| The ordering of the scoped requests of one coordinator (the sequence number is allocated when the request enters the coordinator, and a request that observed no active scope advances the order of the processed requests) | PORTED | `ScopeCaptureOrderTest.aRequestThatObservedNoScopeDoesNotRestoreTheWorkOfAnOlderRequest`, `ScopeCaptureOrderTest.aLateScopeResolutionDoesNotEvictThePendingWorkOfANewerRequest`, `ScopeCaptureOrderTest.aCancelledNewerRequestDoesNotAdvanceTheOrderOfTheProcessedRequests`, `ScopeCaptureOrderTest.aCancelledScopeResolutionLeavesNoTicketAndKeepsTheCoordinatorUsable`, `ScopeCaptureOrderTest.aFailingScopeResolutionPropagatesAndKeepsTheCoordinatorUsable`, `ScopeCaptureOrderTest.theCancellationOfAWaitingCallerKeepsTheTicketOfAnotherCaller`, `ScopeCaptureOrderTest.aFailingCycleKeepsThePendingRequestOfAnotherScope`, `ScopeCaptureOrderTest.aRequestWhoseScopeDisappearsBeforeTheRegistrationIsDropped`, `ScopeCaptureOrderTest.aNewerNoScopeRequestDropsAnAlreadyPendingScopedTrigger`, `ScopeCaptureOrderTest.aFailedCycleDoesNotRestoreATriggerThatAMissingScopeInvalidated`, `ScopeCaptureOrderTest.aNoScopeRequestDoesNotDropPendingUnscopedCycle`, `ScopeCaptureOrderTest.aCancelledWaitingCallerLeavesNoTriggerForTheRunnerHandoff` |
| `SyncProfileLivenessGuardTest`, `SyncProfileLivenessGuardContractTest` | PORTED | The lease guard of the library: `ScopeLeaseTest.leaseIsCarriedByIdentityThroughCheckpointApplyAndCommit`, `PushPhaseTest.claimOutboxRejectsStaleLeaseAtStorageBoundaryAndLeavesNewIncarnationWork`, `PushPhaseTest.storageBoundaryRejectsSettlementWhenLeaseChangesAfterPrecheck` |
| `SyncEngineLostRaceTest` | RETAINED_IN_SING_INTEGRATION | The resolution of a lost race against the server is consumer behavior; the library classifies the outcome: `PushPhaseTest.staleConflictResponseWithMismatchedMarkerDoesNotClearShadowOrOutbox` |
| `SyncEngineStorageFailureTest` | PORTED | `PushPhaseTest.cleanupFailureAfterSuccessfulPushPropagatesAndPreservesSettlement`, `PushPhaseTest.cleanupFailureAfterPrimaryFailureIsSuppressedAndDoesNotReplacePrimaryCause`, `PullPhaseTest.commitFailureWithLeaseMessageWhileLeaseCurrentReturnsHeldAndKeepsCursor` |
| `SyncEnginePullTest`, `SyncEnginePullDeadLetterTest`, `SyncEnginePullTestSupport` | PORTED | `PullPhaseTest`, `PullCursorHoldsAtUnreadableEventTest`, `PullPhaseStagesTest` |
| `SyncEnginePushTest`, `SyncEnginePushIdentityTest`, `SyncEngineOutboxOwnershipTest` | PORTED | `PushPhaseTest`, `ScopeChangeDuringPushTest` (the identity of a patch and the ownership of its scope) |
| `SyncEngineEnqueueReportsFailureTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The enqueue API and the reporting policy are consumer behavior. |
| `DroppedResultIsReportedTest` (PR #3944) | RETAINED_IN_SING_INTEGRATION | The architecture rule about unreported `Result` values is an application rule; the library has no `Result` type. |
| `SyncContractIsTheSourceOfTruthTest` | RETAINED_IN_SING_INTEGRATION | The wire conformance of the Supabase client and the document types of the application. The library's counterpart is the stable, serializable contract: `ContractSerializationTest`, `ContractSerializationTest.syncValueUsesStableShortDiscriminators`, `ContractSerializationTest.allRecordsAndMessagesRoundTrip` |
| `SyncEngineIntegrationTest` | PORTED | The portable scenarios of the cycle orchestration: `CoordinatorAndEngineTest.concurrentTriggersCoalesceAndCyclesNeverOverlap`, `ScopeChangeDuringPushTest.anIncarnationChangeDuringAnInFlightPushCannotSettleTheOldWork`, `PushCycleBoundaryTest.aRecordEnqueuedDuringAnInFlightPushIsDeliveredByTheNextCycle`, `PushCycleBoundaryTest.twoConcurrentPushesNeverSendTheSameRecordTwice`. The `lastSuccessfulSyncAt` status and the enqueue API of the application stay in SingularityApp. |
| `SyncRepositoryCloseTest` | RETAINED_IN_SING_INTEGRATION | The lifecycle of the application repository. The library has no lifecycle: the caller owns the scope of the cycle. |

## The outbox service of the source application

| Source test | Disposition | Here |
| --- | --- | --- |
| `OutboxServiceTest` - *enqueue inserts one row for a new entity* | RETAINED_IN_SING_INTEGRATION | The Room DAO of the consumer's outbox. The library's counterpart is the port contract: `PortContractTest.enqueueWithShadowIsASingleOperationCarryingBothRecords`. |
| `OutboxServiceTest` - *two enqueues for the same entity coalesce into one row* | RETAINED_IN_SING_INTEGRATION | The Room DAO of the consumer's outbox; the coalescing policy is library code: `HlcAndPatchTest.coalesceSupersedesEarlierOperationsForTheSameFieldPreservingOrder`. |
| `OutboxServiceTest` - *enqueue for different entities produces different rows* | RETAINED_IN_SING_INTEGRATION | The Room DAO of the consumer's outbox. |
| `OutboxServiceTest` - *null scope is a silent no-op* | RETAINED_IN_SING_INTEGRATION | The scope policy of the consumer's enqueue. |
| `OutboxServiceTest` - *scope read failure propagates as Result-failure* | RETAINED_IN_SING_INTEGRATION | The error classification of the consumer. |
| `OutboxServiceTest` - *delete failure propagates as Result-failure* | RETAINED_IN_SING_INTEGRATION | The Room DAO and the error classification of the consumer. |
| `OutboxServiceTest` - *insert failure propagates as Result-failure* | RETAINED_IN_SING_INTEGRATION | The Room DAO and the error classification of the consumer. |
| `OutboxServiceBatchTest` (all six cases) | RETAINED_IN_SING_INTEGRATION | The batch writes of the consumer's Room DAO. The portable part of the batch is the coalescing policy of the library: `HlcAndPatchTest.coalesce*`. |

## The hybrid logical clock of the source application

| Source test | Disposition | Here |
| --- | --- | --- |
| `HlcFactoryReadinessTest` - *the readiness waits for the load instead of failing on it* | PORTED | `HlcAndPatchTest.persistedStateReloadsAndContinuesMonotonicallyAcrossRestart`, `DiagnosticsAndTimeTest.theHlcClockIsReadyAfterOneLoadAndNeverLosesALogicalIncrement` |
| `HlcFactoryReadinessTest` - *a merge before the clock is loaded says what was missing* | PORTED | `HlcAndPatchTest.tockMergesRemotePhysicalTimeAndCounter` |
| `HlcFactoryReadinessTest` - *a node id that cannot be read fails the readiness with its own cause* | INTENTIONALLY_NOT_APPLICABLE | The library never generates a node id: the consumer provides it and owns its persistence. The library's counterpart is the failure of the store: `HlcAndPatchTest.failedSaveDoesNotCountAsPersistedAndNextTickPersists`. |
| `HlcFactoryPersistenceTest`, `HlcFactoryConcurrencyTest`, `HlcStoreTest`, `HlcDriftIsNeverCorrectedTest` | PORTED | `HlcAndPatchTest.persistedStateReloadsAndContinuesMonotonicallyAcrossRestart`, `HlcAndPatchTest.concurrentSavesSerializeSoOlderTimestampNeverOverwritesNewer`, `HlcAndPatchTest.tockRemoteBehindIncrementsLocalCounter`, `HlcAndPatchTest.persistedTimestampsUseWallClockNotMonotonic` |
| `HlcTest` | PORTED | `HlcAndPatchTest.tickResetsCounterWhenWallAdvancesAndIncrementsWithinSameMillis`, `HlcAndPatchTest.tockMergesRemotePhysicalTimeAndCounter`, `HlcAndPatchTest.tockEqualPhysicalTakesMaxCounterPlusOne`, `HlcAndPatchTest.tockRemoteBehindIncrementsLocalCounter`. The value itself is a serializable contract value: `ContractSerializationTest.allRecordsAndMessagesRoundTrip`. |
| `HlcFactoryNodeIdFailureTest` | INTENTIONALLY_NOT_APPLICABLE | The library never mints a node id: the consumer provides it and owns its persistence. The library's counterpart is the failure of the store: `HlcAndPatchTest.failedSaveDoesNotCountAsPersistedAndNextTickPersists`. |

## The application composition of the source application

| Source item | Disposition | Here |
| --- | --- | --- |
| `HandlerRegistry` (PR #3944) | INTENTIONALLY_NOT_APPLICABLE | The phase collaborators of the extracted engine are required constructor parameters (`SyncEngine`, `PushPhase`, `PullPhase`); a generic handler registry would be an abstraction without a consumer. The registry and the Koin graph stay in SingularityApp. |
| `SyncBootstrapperDispatchTest`, `SyncEngineProductionPullShadowTest`, `ProfileSnapshotBoundaryTest` | RETAINED_IN_SING_INTEGRATION | The production composition of SingularityApp (Room, Koin, the app's document types). |
| `SyncBinaryWirePullTest`, `SyncBinaryWirePushTest`, `ProtobufSyncApiClientTest`, `SyncProtoMapperTest` | RETAINED_IN_SING_INTEGRATION | The wire codecs and the JSON/Protobuf parity evidence are consumer-owned. The library tests the decoded contract values only. |
| `SyncStatusStatesTest`, `SyncPendingSummaryTest`, `SyncPhaseReporterTest`, `SyncRunnerTest`, `SyncWorkBudgetTest`, `SyncTransportSelectionTest` | RETAINED_IN_SING_INTEGRATION | The status, scheduling and transport selection of the application. |

## The remaining tests of the source application

The tests below describe the application, not the library. They are named here so that the
inventory of the merged source commit is complete and every file has a disposition.

| Source test | Disposition | Here |
| --- | --- | --- |
| `DelayLoopSyncPeriodicTriggerTest`, `DeviceRegistrationServiceTest`, `SyncEngineDeviceRegistrationTest`, `SyncCapabilitiesTest`, `SyncCapabilitiesDeviceRegistryTest` | RETAINED_IN_SING_INTEGRATION | The scheduling, the device registration and the capability negotiation of the application. The library schedules nothing and registers no device. |
| `DocumentMergeForEveryTypeTest`, `DocumentMergeTest`, `ProjectDocumentWriteTest`, `TaskDocumentApplyTest`, `TaskDocumentPartsTest`, `TaskToJsonProbeTest`, `TaskWireFieldNamesTest` | RETAINED_IN_SING_INTEGRATION | The document model, the merge semantics and the wire names of the application types. The library carries no application model: it applies the events the consumer hands it. |
| `SeedPlannerTest`, `ServerRowAsDocumentTest`, `SharedSyncServerMergeTest`, `SharedSyncServerSelfCheckTest` | RETAINED_IN_SING_INTEGRATION | The seeding and the server-side checks of the application. |
| `SyncAuthBridgeTest`, `SyncIdentityMapperTest`, `SyncIngressConfigTest`, `SyncFieldAllowlistExportTest`, `SyncPatchBuilderUnknownFieldTest` | RETAINED_IN_SING_INTEGRATION | The authentication bridge, the identity mapping, the ingress configuration and the field allowlist of the application. The library derives the server identity from the session of the transport and never from a local id. |
| `SyncDaoGuardContractTest`, `SyncDeadLetterDaoStatementsTest`, `SyncDeadLetterProfileTest` | RETAINED_IN_SING_INTEGRATION | The SQL statements and the guards of the Room database of the application. The library owns no SQL. |
| `FakeSyncAuthBridge`, `FakeSyncPrefs`, `FakeSyncRepository`, `InMemorySyncPrefs`, `SyncBinaryWireTransport`, `SyncEngineFakes`, `SyncEngineTestFactory`, `SyncReliabilityFixture`, `SyncReliabilitySeed`, `TestUtils` | RETAINED_IN_SING_INTEGRATION | The fakes and the fixtures of the application. The reusable deterministic fakes of the library live in the `commonTest` source sets of the two production modules and are not published. |

## The coordination with the source application

The reusable clock and the stage-owned diagnostics of this repository are the only clock and
the only diagnostics contract of the extraction. The application owns its adapter-side
diagnostics and reuses this vocabulary instead of creating a second one:

| Source item | Disposition | Here |
| --- | --- | --- |
| [SingularityApp #3941](https://github.com/gazon1/sing/issues/3941) - *correlate sync cycles and operation diagnostics* | RETAINED_IN_SING_INTEGRATION | The application emits its adapter-side events with the vocabulary of this repository: `SyncDiagnostics`, `SyncDiagnosticEvent`, `WallClock` and `MonotonicClock`. The library-side events are `DiagnosticsAndTimeTest.oneCycleIdCorrelatesTheCoordinatorThePushAndThePullEvents`. The issue is open, so no application pull request links to this repository yet. |
| [SingularityApp #3942](https://github.com/gazon1/sing/issues/3942) - *expose a redacted read-only sync diagnostic report* | RETAINED_IN_SING_INTEGRATION | The user-facing report of the application. The library guarantees that its events carry no credential, no owner or profile id and no payload: `DiagnosticsAndTimeTest.noEventCarriesCredentialsOwnerIdentifiersOrPayloads`. The issue is open, so no application pull request links to this repository yet. |
| [SingularityApp #3968](https://github.com/gazon1/sing/issues/3968) - *make sync engine time deterministic and injectable* | INTENTIONALLY_NOT_APPLICABLE | This issue was closed as a duplicate of the reusable clock ownership of this repository. The clock ports live in `sync-contract`: `WallClock`, `MonotonicClock`. No application-side engine clock was created. |

## The reason of an invalid page

The normative page/cursor matrix of rule 8 of the specification gives one reason per
combination of events, `hasMore` and `nextCursor`. A page that carries events, claims more
pages and answers with no cursor is invalid in two ways at once, and the matrix assigns it
to the row of the events: `invalid-page:events-without-next-cursor`. The row of the events
covers both values of `hasMore`, and the reason of the events is the reason of the page.

The extracted implementation answered the flag of the page first, so such a page reported
`invalid-page:has-more-without-next-cursor` and the implementation and the matrix of the
specification disagreed. The validate stage of the pull now answers the events of the page
first, and the matrix is the executable form of the rule:
`PullCursorPolicyTableTest.everyPageShapeFollowsTheCursorPolicy`,
`PullPhaseProtocolViolationTest.everyProtocolViolationHoldsTheCursorWithoutApplyingOrCommitting`,
`PullPaginationUnitsTest.everyProtocolViolationOfAPageIsBoundedByTheValidator`.

The safety is the same in both readings: an invalid page applies no event, commits no cursor,
is not fetched again and never reports `COMMITTED`. Only the stable reason code of the
violation changed, and it changed to the reason the specification names.

## The cursor commit timing of the pull phase

The extracted `PullPhase` commits the cursor **per page**: after the events of a page have
safe outcomes, the next cursor of that page is committed under the captured lease, and the
cycle continues with the next page. Sing's pull request #3944 carries one position per
response and commits it once at the end of the cycle, at the position of the last event it
applied.

This was a behavior question and not a mechanical refactor, so the decision is recorded here
together with its consequences. The decision is the one of rule 14 of the specification, and
it keeps the per-page commit:

- The library commits per page because the page is the unit of the fetch contract: the
  transport returns one page with its own next cursor, and the engine can only know that the
  cursor of that page is safe when the events of that page are safe. The engine therefore
  commits the cursor of every page it fetched and holds the cycle on the first unsafe event.
- The safety property does not depend on the commit granularity: apply and commit are
  separate operations, the applier is idempotent, and a crash between them replays the
  events of the last page. The per-page commit only shortens the replay window; it never
  commits an event that has no safe outcome.
- The difference to the source application is a difference of the replay cost and not of the
  safety. A crash between the apply and the commit keeps the pages that were already
  committed, while the source application replays the whole cycle; and an unsafe event in
  the middle of a page holds the cursor at the boundary of the page, while the source
  application holds it immediately before the unsafe event. Both hold the cursor before the
  unsafe event.
- The library cannot hold the cursor immediately before the unsafe event without a position
  per event, and the contract forbids that: the cursor is opaque, the engine never derives a
  cursor from the content of an event, and the position of an event belongs to the wire
  protocol of the consumer. The position protocol of #3944 (one position per response, a
  readable prefix, a violation marker) therefore stays with the consumer's adapter.
- The library asserts the granularity: `PullPhaseStagesTest.theStagesRunInTheOrderFetchValidateApplyCommit`,
  `PullPhaseTest.safeEventsCommitCursorAndHasMoreFetchesFromNewCursor`,
  `PullPaginationTest.thePageLimitIsPerCycleAndTheNextCycleResumesFromTheCommittedCursor` and
  `PullPhaseStagesTest.aRestartAfterACommitFailureReplaysTheEventsAndThenCommits`.
- The parity with the source application is complete for the behavior of the library: the
  cursor of the library never advances beyond an event that was not safely applied or
  deliberately safe-skipped, and the replay of the events behind a hole is idempotent. The
  wire-level difference of the position protocol stays with the consumer's adapter.

## The evidence of this repository

| Lane | Command |
| --- | --- |
| Contract tests | `./gradlew :sync-contract:jvmTest` |
| Engine tests | `./gradlew :sync-engine:jvmTest` |
| Static analysis | `./gradlew detektAll` and `python3 scripts/ktlint-lint.py --require` |
| Binary API baseline | `./gradlew checkKotlinAbi` |
| Independent consumer | `scripts/test-local-consumer.sh` |

## The evidence of the source application

The Room transactions, the SQL/PostgreSQL evidence and the JSON/Protobuf parity are not
provable here: this repository has no database and no codec. Their evidence is the CI of the
source application:

| Evidence | Where |
| --- | --- |
| The merged source pull request [#3944](https://github.com/gazon1/sing/pull/3944) and its CI | [run 51781973351](https://github.com/gazon1/sing/actions/runs/51781973351) - the `CI gate`, `Affected tests`, `Static gates` and `Android` jobs are green |
| The Room transaction and liveness tests of the application | `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncDaoGuardContractTest.kt`, `SyncDeadLetterDaoStatementsTest.kt` and `SyncDeadLetterProfileTest.kt` of the source application |
| The JSON/Protobuf parity of the application | `shared/src/jvmTest/kotlin/com/singularity/todo/core/sync/SyncBinaryWirePullTest.kt` and `SyncBinaryWirePushTest.kt`, and `shared/src/commonTest/kotlin/com/singularity/todo/core/sync/binary/ProtobufSyncApiClientTest.kt` and `SyncProtoMapperTest.kt` of the source application |
