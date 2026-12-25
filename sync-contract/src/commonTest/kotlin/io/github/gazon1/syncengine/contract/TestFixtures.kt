package io.github.gazon1.syncengine.contract

internal val testScope: SyncScope = SyncScope("owner-1", "profile-1")
internal val accountScope: SyncScope = SyncScope("owner-1", "")
internal val otherScope: SyncScope = SyncScope("owner-2", "profile-2")
internal val testHlc: HlcTimestamp = HlcTimestamp(1_700_000_000_000L, 0L, "node-1")
internal val testOperations: List<PatchOperation> =
    listOf(PatchOperation.Set("title", SyncValue.Text("hello")))

internal fun testPatch(patchId: String = "patch-1"): SyncPatch =
    SyncPatch(
        patchId = patchId,
        documentType = "Task",
        documentId = "task-1",
        baseVersion = 1L,
        operations = testOperations,
        timestamp = testHlc,
    )

internal fun testEvent(
    eventId: String = "event-1",
    version: Long = 2L,
    kind: SyncEventKind = SyncEventKind.UPDATED,
    timestamp: HlcTimestamp? = testHlc,
    payload: SyncValue? = SyncValue.ObjectValue(mapOf("title" to SyncValue.Text("hello"))),
    protocolVersion: Int = 1,
    profileId: String = "",
): SyncEvent =
    SyncEvent(
        eventId = eventId,
        documentType = "Task",
        documentId = "task-1",
        version = version,
        kind = kind,
        timestamp = timestamp,
        payload = payload,
        protocolVersion = protocolVersion,
        profileId = profileId,
    )

internal fun testOutbox(
    scope: SyncScope = testScope,
    patch: SyncPatch = testPatch(),
): SyncOutboxRecord =
    SyncOutboxRecord(
        scope = scope,
        patch = patch,
        createdAtEpochMillis = 1_700_000_000_000L,
        attempt = 0,
    )

internal fun testShadow(scope: SyncScope = testScope): SyncShadowRecord =
    SyncShadowRecord(
        scope = scope,
        documentType = "Task",
        documentId = "task-1",
        confirmedVersion = 1L,
        confirmedFields = mapOf("title" to SyncValue.Text("hello")),
        inFlightPatchId = null,
    )
