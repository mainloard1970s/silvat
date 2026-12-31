package com.nexus.data.database

import android.content.ContentValues
import android.database.Cursor
import com.nexus.core.models.CapabilityState
import com.nexus.core.models.CoverageAccessScope
import com.nexus.core.models.DirectoryEnumerationQuality
import com.nexus.core.models.DirectoryIdentity
import com.nexus.core.models.DirectoryIdentityKind
import com.nexus.core.models.DirectoryIndexState
import com.nexus.core.models.DirectoryScanState
import com.nexus.core.models.FileCapabilities
import com.nexus.core.models.FileIdentity
import com.nexus.core.models.FileIdentityKind
import com.nexus.core.models.FileLocation
import com.nexus.core.models.FileLocator
import com.nexus.core.models.FileLocatorKind
import com.nexus.core.models.IndexConflictReason
import com.nexus.core.models.IndexConflictState
import com.nexus.core.models.IndexIdentityConflict
import com.nexus.core.models.IndexedFile
import com.nexus.core.models.IndexedFileLifecycleState
import com.nexus.core.models.IndexFailureReason
import com.nexus.core.models.IndexItemMetadata
import com.nexus.core.models.IndexObservation
import com.nexus.core.models.IndexProgress
import com.nexus.core.models.IndexResumeState
import com.nexus.core.models.IndexSchemaVersions
import com.nexus.core.models.IndexSession
import com.nexus.core.models.IndexSessionKind
import com.nexus.core.models.IndexSessionOwnership
import com.nexus.core.models.IndexSessionState
import com.nexus.core.models.MetadataField

internal object SqliteFileIndexMapper {
    const val PROVIDER_ID = "provider_id"
    const val SOURCE_ID = "source_id"
    const val SESSION_ID = "session_id"
    const val ACTIVE_SESSION_ID = "active_session_id"
    const val GENERATION = "generation"
    const val RECORD_ID = "record_id"
    const val OBSERVATION_ID = "observation_id"
    const val COMMIT_ID = "commit_id"
    const val CONFLICT_ID = "conflict_id"
    const val DIRECTORY_KEY = "directory_key"
    const val PARENT_DIRECTORY_KEY = "parent_directory_key"
    const val PARENT_RECORD_ID = "parent_record_id"
    const val KIND = "kind"
    const val STATE = "state"
    const val ACCESS_SCOPE = "access_scope"
    const val STARTED_AT = "started_at_epoch_millis"
    const val COMPLETED_AT = "completed_at_epoch_millis"
    const val UPDATED_AT = "updated_at_epoch_millis"
    const val CURRENT_DIRECTORY_KEY = "current_directory_key"
    const val RESUME_DIRECTORY_KEY = "resume_directory_key"
    const val RESUME_DIRECTORY_IDENTITY_KIND = "resume_directory_identity_kind"
    const val RESUME_PROVIDER_DIRECTORY_ID = "resume_provider_directory_id"
    const val RESUME_VOLUME_ID = "resume_volume_id"
    const val RESUME_PAGE_INDEX = "resume_page_index"
    const val RESUME_PAGE_TOKEN = "resume_page_token"
    const val RESUME_TOKEN_VERSION = "resume_token_version"
    const val RESUME_IDENTITY_SCHEMA_VERSION = "resume_identity_schema_version"
    const val RESUME_DIRECTORY_SCHEMA_VERSION = "resume_directory_schema_version"
    const val RESUME_SESSION_SCHEMA_VERSION = "resume_session_schema_version"
    const val DIRECTORIES_DISCOVERED = "directories_discovered"
    const val DIRECTORIES_COMPLETED = "directories_completed"
    const val DIRECTORIES_FAILED = "directories_failed"
    const val ITEMS_OBSERVED = "items_observed"
    const val ITEMS_NEW = "items_new"
    const val ITEMS_UPDATED = "items_updated"
    const val ITEMS_STALE = "items_stale"
    const val ITEMS_INCOMPLETE_METADATA = "items_incomplete_metadata"
    const val IDENTITY_CONFLICTS = "identity_conflicts"
    const val CANCEL_REQUESTED = "cancel_requested"
    const val FAILURE_REASON = "failure_reason"
    const val IDENTITY_SCHEMA_VERSION = "identity_schema_version"
    const val DIRECTORY_SCHEMA_VERSION = "directory_schema_version"
    const val SESSION_SCHEMA_VERSION = "session_schema_version"
    const val FENCING_TOKEN = "fencing_token"
    const val OWNER_ID = "owner_id"
    const val LEASE_EXPIRES_AT = "lease_expires_at_epoch_millis"
    const val DIRECTORY_IDENTITY_KIND = "directory_identity_kind"
    const val PROVIDER_DIRECTORY_ID = "provider_directory_id"
    const val VOLUME_ID = "volume_id"
    const val LAST_PAGE_INDEX = "last_page_index"
    const val NEXT_PAGE_TOKEN = "next_page_token"
    const val TOKEN_VERSION = "token_version"
    const val ENUMERATION_QUALITY = "enumeration_quality"
    const val RECONCILED_AT = "reconciled_at_epoch_millis"
    const val IDENTITY_KIND = "identity_kind"
    const val PROVIDER_DOCUMENT_ID = "provider_document_id"
    const val PROVIDER_IDENTITY_KEY = "provider_identity_key"
    const val CURRENT_LOCATION_KEY = "current_location_key"
    const val LOCATOR_KIND = "locator_kind"
    const val LOCATOR_PROVIDER_DOCUMENT_ID = "locator_provider_document_id"
    const val LOCATOR_OPAQUE_VALUE = "locator_opaque_value"
    const val LOCATION_OBSERVED_AT = "location_observed_at_epoch_millis"
    const val PARENT_IDENTITY_KIND = "parent_identity_kind"
    const val PARENT_PROVIDER_DIRECTORY_ID = "parent_provider_directory_id"
    const val PARENT_VOLUME_ID = "parent_volume_id"
    const val PARENT_DIRECTORY_SCHEMA_VERSION = "parent_directory_schema_version"
    const val DISPLAY_NAME = "display_name"
    const val MIME_TYPE = "mime_type"
    const val IS_DIRECTORY = "is_directory"
    const val SIZE_BYTES = "size_bytes"
    const val LAST_MODIFIED = "last_modified_epoch_millis"
    const val CREATED = "created_epoch_millis"
    const val CAPABILITIES = "capabilities"
    const val UNKNOWN_METADATA_FIELDS = "unknown_metadata_fields"
    const val INCOMPLETE_METADATA = "incomplete_metadata"
    const val LIFECYCLE_STATE = "lifecycle_state"
    const val FIRST_OBSERVED_AT = "first_observed_at_epoch_millis"
    const val LAST_OBSERVED_AT = "last_observed_at_epoch_millis"
    const val LAST_SESSION_ID = "last_session_id"
    const val LAST_SESSION_GENERATION = "last_session_generation"
    const val RECONCILIATION_SESSION_ID = "reconciliation_session_id"
    const val RECONCILIATION_GENERATION = "reconciliation_generation"
    const val RECONCILIATION_PROOF_ID = "reconciliation_proof_id"
    const val PAGE_INDEX = "page_index"
    const val PAGE_TOKEN = "page_token"
    const val ROW_INDEX = "row_index"
    const val OBSERVED_AT = "observed_at_epoch_millis"
    const val DISPOSITION = "disposition"
    const val COMMITTED_AT = "committed_at_epoch_millis"
    const val EXISTING_RECORD_ID = "existing_record_id"
    const val INCOMING_PROVIDER_ID = "incoming_provider_id"
    const val INCOMING_SOURCE_ID = "incoming_source_id"
    const val INCOMING_IDENTITY_KIND = "incoming_identity_kind"
    const val INCOMING_IDENTITY_SCHEMA_VERSION = "incoming_identity_schema_version"
    const val INCOMING_PROVIDER_DOCUMENT_ID = "incoming_provider_document_id"
    const val INCOMING_VOLUME_ID = "incoming_volume_id"
    const val INCOMING_LOCATION_OBSERVED_AT = "incoming_location_observed_at_epoch_millis"
    const val INCOMING_LOCATOR_KIND = "incoming_locator_kind"
    const val INCOMING_LOCATOR_PROVIDER_DOCUMENT_ID = "incoming_locator_provider_document_id"
    const val INCOMING_LOCATOR_OPAQUE_VALUE = "incoming_locator_opaque_value"
    const val REASON = "reason"
    const val CREATED_AT = "created_at_epoch_millis"

    fun sessionValues(session: IndexSession): ContentValues = ContentValues().apply {
        put(SESSION_ID, session.sessionId)
        put(PROVIDER_ID, session.providerId)
        put(SOURCE_ID, session.sourceId)
        put(GENERATION, session.generation)
        put(KIND, session.kind.name)
        put(STATE, session.state.name)
        put(ACCESS_SCOPE, session.accessScope.name)
        put(STARTED_AT, session.startedAtEpochMillis)
        putNullable(COMPLETED_AT, session.completedAtEpochMillis)
        put(UPDATED_AT, session.updatedAtEpochMillis)
        putNullable(CURRENT_DIRECTORY_KEY, session.currentDirectoryKey)
        val resume = session.resumeState
        if (resume == null) {
            putNull(RESUME_DIRECTORY_KEY)
            putNull(RESUME_DIRECTORY_IDENTITY_KIND)
            putNull(RESUME_PROVIDER_DIRECTORY_ID)
            putNull(RESUME_VOLUME_ID)
            putNull(RESUME_PAGE_INDEX)
            putNull(RESUME_PAGE_TOKEN)
            putNull(RESUME_TOKEN_VERSION)
            putNull(RESUME_IDENTITY_SCHEMA_VERSION)
            putNull(RESUME_DIRECTORY_SCHEMA_VERSION)
            putNull(RESUME_SESSION_SCHEMA_VERSION)
        } else {
            put(RESUME_DIRECTORY_KEY, resume.directory.directoryKey)
            put(RESUME_DIRECTORY_IDENTITY_KIND, resume.directory.kind.name)
            putNullable(RESUME_PROVIDER_DIRECTORY_ID, resume.directory.providerDirectoryId)
            putNullable(RESUME_VOLUME_ID, resume.directory.volumeId)
            put(RESUME_PAGE_INDEX, resume.pageIndex)
            putNullable(RESUME_PAGE_TOKEN, resume.pageToken)
            put(RESUME_TOKEN_VERSION, resume.tokenVersion)
            put(RESUME_IDENTITY_SCHEMA_VERSION, resume.schemaVersions.identity)
            put(RESUME_DIRECTORY_SCHEMA_VERSION, resume.schemaVersions.directory)
            put(RESUME_SESSION_SCHEMA_VERSION, resume.schemaVersions.session)
        }
        put(DIRECTORIES_DISCOVERED, session.progress.directoriesDiscovered)
        put(DIRECTORIES_COMPLETED, session.progress.directoriesCompleted)
        put(DIRECTORIES_FAILED, session.progress.directoriesFailed)
        put(ITEMS_OBSERVED, session.progress.itemsObserved)
        put(ITEMS_NEW, session.progress.itemsNew)
        put(ITEMS_UPDATED, session.progress.itemsUpdated)
        put(ITEMS_STALE, session.progress.itemsStale)
        put(ITEMS_INCOMPLETE_METADATA, session.progress.itemsWithIncompleteMetadata)
        put(IDENTITY_CONFLICTS, session.progress.identityConflicts)
        put(CANCEL_REQUESTED, if (session.cancelRequested) 1 else 0)
        putNullable(FAILURE_REASON, session.failureReason?.name)
        put(IDENTITY_SCHEMA_VERSION, session.schemaVersions.identity)
        put(DIRECTORY_SCHEMA_VERSION, session.schemaVersions.directory)
        put(SESSION_SCHEMA_VERSION, session.schemaVersions.session)
    }

    fun ownershipValues(session: IndexSession): ContentValues = ContentValues().apply {
        val ownership = session.ownership
        if (ownership == null) {
            putNull(FENCING_TOKEN)
            putNull(OWNER_ID)
            putNull(LEASE_EXPIRES_AT)
        } else {
            put(FENCING_TOKEN, ownership.fencingToken)
            putNullable(OWNER_ID, ownership.ownerId)
            putNullable(LEASE_EXPIRES_AT, ownership.leaseExpiresAtEpochMillis)
        }
    }

    fun sessionFromCursor(cursor: Cursor): IndexSession {
        val providerId = cursor.string(PROVIDER_ID)
        val sourceId = cursor.string(SOURCE_ID)
        val sessionId = cursor.string(SESSION_ID)
        val generation = cursor.long(GENERATION)
        val resumeDirectoryKey = cursor.nullableString(RESUME_DIRECTORY_KEY)
        val resume = if (resumeDirectoryKey == null) {
            null
        } else {
            val directory = DirectoryIdentity(
                providerId = providerId,
                sourceId = sourceId,
                volumeId = cursor.nullableString(RESUME_VOLUME_ID),
                providerDirectoryId = cursor.nullableString(RESUME_PROVIDER_DIRECTORY_ID),
                kind = DirectoryIdentityKind.valueOf(cursor.string(RESUME_DIRECTORY_IDENTITY_KIND)),
                schemaVersion = cursor.int(RESUME_DIRECTORY_SCHEMA_VERSION),
            )
            require(directory.directoryKey == resumeDirectoryKey)
            IndexResumeState(
                providerId = providerId,
                sourceId = sourceId,
                sessionId = sessionId,
                generation = generation,
                directory = directory,
                pageIndex = cursor.int(RESUME_PAGE_INDEX),
                pageToken = cursor.nullableString(RESUME_PAGE_TOKEN),
                tokenVersion = cursor.int(RESUME_TOKEN_VERSION),
                schemaVersions = IndexSchemaVersions(
                    identity = cursor.int(RESUME_IDENTITY_SCHEMA_VERSION),
                    directory = cursor.int(RESUME_DIRECTORY_SCHEMA_VERSION),
                    session = cursor.int(RESUME_SESSION_SCHEMA_VERSION),
                ),
            )
        }
        return IndexSession(
            sessionId = sessionId,
            providerId = providerId,
            sourceId = sourceId,
            generation = generation,
            kind = IndexSessionKind.valueOf(cursor.string(KIND)),
            state = IndexSessionState.valueOf(cursor.string(STATE)),
            accessScope = CoverageAccessScope.valueOf(cursor.string(ACCESS_SCOPE)),
            startedAtEpochMillis = cursor.long(STARTED_AT),
            completedAtEpochMillis = cursor.nullableLong(COMPLETED_AT),
            updatedAtEpochMillis = cursor.long(UPDATED_AT),
            currentDirectoryKey = cursor.nullableString(CURRENT_DIRECTORY_KEY),
            resumeState = resume,
            progress = IndexProgress(
                directoriesDiscovered = cursor.int(DIRECTORIES_DISCOVERED),
                directoriesCompleted = cursor.int(DIRECTORIES_COMPLETED),
                directoriesFailed = cursor.int(DIRECTORIES_FAILED),
                itemsObserved = cursor.int(ITEMS_OBSERVED),
                itemsNew = cursor.int(ITEMS_NEW),
                itemsUpdated = cursor.int(ITEMS_UPDATED),
                itemsStale = cursor.int(ITEMS_STALE),
                itemsWithIncompleteMetadata = cursor.int(ITEMS_INCOMPLETE_METADATA),
                identityConflicts = cursor.int(IDENTITY_CONFLICTS),
            ),
            cancelRequested = cursor.int(CANCEL_REQUESTED) == 1,
            failureReason = cursor.nullableString(FAILURE_REASON)?.let(IndexFailureReason::valueOf),
            schemaVersions = IndexSchemaVersions(
                identity = cursor.int(IDENTITY_SCHEMA_VERSION),
                directory = cursor.int(DIRECTORY_SCHEMA_VERSION),
                session = cursor.int(SESSION_SCHEMA_VERSION),
            ),
            ownership = readOwnership(cursor),
        )
    }

    fun directoryValues(state: DirectoryIndexState): ContentValues = ContentValues().apply {
        put(PROVIDER_ID, state.directory.providerId)
        put(SOURCE_ID, state.directory.sourceId)
        put(DIRECTORY_KEY, state.directory.directoryKey)
        put(DIRECTORY_IDENTITY_KIND, state.directory.kind.name)
        putNullable(PROVIDER_DIRECTORY_ID, state.directory.providerDirectoryId)
        putNullable(VOLUME_ID, state.directory.volumeId)
        put(DIRECTORY_SCHEMA_VERSION, state.directory.schemaVersion)
        putNullable(SESSION_ID, state.sessionId)
        put(GENERATION, state.generation)
        put(STATE, state.state.name)
        put(LAST_PAGE_INDEX, state.lastPageIndex)
        putNullable(NEXT_PAGE_TOKEN, state.nextPageToken)
        put(TOKEN_VERSION, state.tokenVersion)
        put(ENUMERATION_QUALITY, state.enumerationQuality.name)
        putNullable(FAILURE_REASON, state.failureReason?.name)
        put(UPDATED_AT, state.updatedAtEpochMillis)
        putNullable(COMPLETED_AT, state.completedAtEpochMillis)
        putNullable(RECONCILED_AT, state.reconciledAtEpochMillis)
        put(IDENTITY_SCHEMA_VERSION, state.schemaVersions.identity)
        put(SESSION_SCHEMA_VERSION, state.schemaVersions.session)
    }

    fun directoryFromCursor(cursor: Cursor): DirectoryIndexState {
        val directory = DirectoryIdentity(
            providerId = cursor.string(PROVIDER_ID),
            sourceId = cursor.string(SOURCE_ID),
            volumeId = cursor.nullableString(VOLUME_ID),
            providerDirectoryId = cursor.nullableString(PROVIDER_DIRECTORY_ID),
            kind = DirectoryIdentityKind.valueOf(cursor.string(DIRECTORY_IDENTITY_KIND)),
            schemaVersion = cursor.int(DIRECTORY_SCHEMA_VERSION),
        )
        return DirectoryIndexState(
            directory = directory,
            sessionId = cursor.nullableString(SESSION_ID),
            generation = cursor.long(GENERATION),
            state = DirectoryScanState.valueOf(cursor.string(STATE)),
            lastPageIndex = cursor.int(LAST_PAGE_INDEX),
            nextPageToken = cursor.nullableString(NEXT_PAGE_TOKEN),
            tokenVersion = cursor.int(TOKEN_VERSION),
            enumerationQuality = DirectoryEnumerationQuality.valueOf(cursor.string(ENUMERATION_QUALITY)),
            failureReason = cursor.nullableString(FAILURE_REASON)?.let(IndexFailureReason::valueOf),
            updatedAtEpochMillis = cursor.long(UPDATED_AT),
            completedAtEpochMillis = cursor.nullableLong(COMPLETED_AT),
            reconciledAtEpochMillis = cursor.nullableLong(RECONCILED_AT),
            schemaVersions = IndexSchemaVersions(
                identity = cursor.int(IDENTITY_SCHEMA_VERSION),
                directory = cursor.int(DIRECTORY_SCHEMA_VERSION),
                session = cursor.int(SESSION_SCHEMA_VERSION),
            ),
        )
    }

    fun fileValues(file: IndexedFile): ContentValues = ContentValues().apply {
        put(RECORD_ID, file.recordId)
        put(PROVIDER_ID, file.identity.providerId)
        put(SOURCE_ID, file.identity.sourceId)
        put(IDENTITY_SCHEMA_VERSION, file.identity.schemaVersion)
        put(IDENTITY_KIND, file.identity.kind.name)
        putNullable(PROVIDER_DOCUMENT_ID, file.identity.providerDocumentId)
        putNullable(VOLUME_ID, file.identity.volumeId)
        putNullable(PROVIDER_IDENTITY_KEY, file.identity.providerIdentityKey)
        val location = file.currentLocation
        if (location == null) {
            putNull(CURRENT_LOCATION_KEY)
            putNull(LOCATOR_KIND)
            putNull(LOCATOR_PROVIDER_DOCUMENT_ID)
            putNull(LOCATOR_OPAQUE_VALUE)
            putNull(LOCATION_OBSERVED_AT)
        } else {
            putNullable(CURRENT_LOCATION_KEY, location.locationKey)
            put(LOCATOR_KIND, location.locator.kind.name)
            putNullable(LOCATOR_PROVIDER_DOCUMENT_ID, location.locator.providerDocumentId)
            putNullable(LOCATOR_OPAQUE_VALUE, location.locator.opaqueValue)
            put(LOCATION_OBSERVED_AT, location.observedAtEpochMillis)
        }
        putNullable(PARENT_DIRECTORY_KEY, file.parentDirectory?.directoryKey)
        putNullable(PARENT_RECORD_ID, file.parentRecordId)
        putNullable(PARENT_IDENTITY_KIND, file.parentDirectory?.kind?.name)
        putNullable(PARENT_PROVIDER_DIRECTORY_ID, file.parentDirectory?.providerDirectoryId)
        putNullable(PARENT_VOLUME_ID, file.parentDirectory?.volumeId)
        putNullable(PARENT_DIRECTORY_SCHEMA_VERSION, file.parentDirectory?.schemaVersion)
        putNullable(DISPLAY_NAME, file.metadata.displayName)
        putNullable(MIME_TYPE, file.metadata.mimeType)
        put(IS_DIRECTORY, if (file.metadata.isDirectory) 1 else 0)
        putNullable(SIZE_BYTES, file.metadata.sizeBytes)
        putNullable(LAST_MODIFIED, file.metadata.lastModifiedEpochMillis)
        putNullable(CREATED, file.metadata.createdEpochMillis)
        put(CAPABILITIES, capabilitiesToString(file.metadata.capabilities))
        put(UNKNOWN_METADATA_FIELDS, unknownFieldsToString(file.metadata.unknownMetadataFields))
        put(INCOMPLETE_METADATA, if (file.metadata.unknownMetadataFields.isEmpty()) 0 else 1)
        put(LIFECYCLE_STATE, file.lifecycleState.name)
        put(FIRST_OBSERVED_AT, file.firstObservedAtEpochMillis)
        put(LAST_OBSERVED_AT, file.lastObservedAtEpochMillis)
        putNullable(LAST_SESSION_ID, file.lastSessionId)
        put(LAST_SESSION_GENERATION, file.lastSessionGeneration)
        putNullable(RECONCILIATION_SESSION_ID, file.reconciliationSessionId)
        put(RECONCILIATION_GENERATION, file.reconciliationGeneration)
        putNullable(RECONCILIATION_PROOF_ID, file.reconciliationProofId)
    }

    fun fileFromCursor(cursor: Cursor): IndexedFile {
        val providerId = cursor.string(PROVIDER_ID)
        val sourceId = cursor.string(SOURCE_ID)
        val volumeId = cursor.nullableString(VOLUME_ID)
        val identity = FileIdentity(
            providerId = providerId,
            sourceId = sourceId,
            volumeId = volumeId,
            providerDocumentId = cursor.nullableString(PROVIDER_DOCUMENT_ID),
            kind = FileIdentityKind.valueOf(cursor.string(IDENTITY_KIND)),
            schemaVersion = cursor.int(IDENTITY_SCHEMA_VERSION),
        )
        val locatorKind = cursor.nullableString(LOCATOR_KIND)?.let(FileLocatorKind::valueOf)
        val location = if (locatorKind == null) {
            null
        } else {
            val locator = when (locatorKind) {
                FileLocatorKind.PROVIDER_DOCUMENT -> FileLocator.providerDocument(
                    cursor.string(LOCATOR_PROVIDER_DOCUMENT_ID),
                )
                FileLocatorKind.OPAQUE -> FileLocator.opaque(cursor.string(LOCATOR_OPAQUE_VALUE))
                FileLocatorKind.UNRECONSTRUCTIBLE -> FileLocator.unreconstructible()
            }
            FileLocation.restored(
                providerId = providerId,
                sourceId = sourceId,
                volumeId = volumeId,
                locator = locator,
                observedAtEpochMillis = cursor.long(LOCATION_OBSERVED_AT),
            )
        }
        val parentKey = cursor.nullableString(PARENT_DIRECTORY_KEY)
        val parent = if (parentKey == null) {
            null
        } else {
            val parent = DirectoryIdentity(
                providerId = providerId,
                sourceId = sourceId,
                volumeId = cursor.nullableString(PARENT_VOLUME_ID),
                providerDirectoryId = cursor.nullableString(PARENT_PROVIDER_DIRECTORY_ID),
                kind = DirectoryIdentityKind.valueOf(cursor.string(PARENT_IDENTITY_KIND)),
                schemaVersion = cursor.int(PARENT_DIRECTORY_SCHEMA_VERSION),
            )
            require(parent.directoryKey == parentKey)
            parent
        }
        return IndexedFile(
            recordId = cursor.string(RECORD_ID),
            identity = identity,
            currentLocation = location,
            parentDirectory = parent,
            parentRecordId = cursor.nullableString(PARENT_RECORD_ID),
            metadata = IndexItemMetadata(
                displayName = cursor.nullableString(DISPLAY_NAME),
                mimeType = cursor.nullableString(MIME_TYPE),
                sizeBytes = cursor.nullableLong(SIZE_BYTES),
                lastModifiedEpochMillis = cursor.nullableLong(LAST_MODIFIED),
                createdEpochMillis = cursor.nullableLong(CREATED),
                isDirectory = cursor.int(IS_DIRECTORY) == 1,
                capabilities = capabilitiesFromString(cursor.string(CAPABILITIES)),
                unknownMetadataFields = unknownFieldsFromString(cursor.string(UNKNOWN_METADATA_FIELDS)),
            ),
            lifecycleState = IndexedFileLifecycleState.valueOf(cursor.string(LIFECYCLE_STATE)),
            firstObservedAtEpochMillis = cursor.long(FIRST_OBSERVED_AT),
            lastObservedAtEpochMillis = cursor.long(LAST_OBSERVED_AT),
            lastSessionId = cursor.nullableString(LAST_SESSION_ID),
            lastSessionGeneration = cursor.long(LAST_SESSION_GENERATION),
            reconciliationSessionId = cursor.nullableString(RECONCILIATION_SESSION_ID),
            reconciliationGeneration = cursor.long(RECONCILIATION_GENERATION),
            reconciliationProofId = cursor.getColumnIndex(RECONCILIATION_PROOF_ID).let { index ->
                if (index < 0 || cursor.isNull(index)) null else cursor.getString(index)
            },
        )
    }

    fun observationValues(
        observation: IndexObservation,
        sessionId: String,
        generation: Long,
        directoryKey: String,
        pageIndex: Int,
        recordId: String?,
        disposition: String,
    ): ContentValues = ContentValues().apply {
        put(OBSERVATION_ID, observation.observationId)
        put(SESSION_ID, sessionId)
        put(GENERATION, generation)
        put(DIRECTORY_KEY, directoryKey)
        put(PAGE_INDEX, pageIndex)
        put(ROW_INDEX, observation.rowIndex)
        putNullable(RECORD_ID, recordId)
        putNullable(PROVIDER_IDENTITY_KEY, observation.identity.providerIdentityKey)
        put(LOCATOR_KIND, observation.location.locator.kind.name)
        putNullable(LOCATOR_PROVIDER_DOCUMENT_ID, observation.location.locator.providerDocumentId)
        putNullable(LOCATOR_OPAQUE_VALUE, observation.location.locator.opaqueValue)
        putNullable(VOLUME_ID, observation.location.volumeId)
        put(OBSERVED_AT, observation.observedAtEpochMillis)
        put(DISPOSITION, disposition)
    }

    fun pageCommitValues(
        commitId: String,
        sessionId: String,
        generation: Long,
        directoryKey: String,
        pageIndex: Int,
        pageToken: String?,
        nextPageToken: String?,
        tokenVersion: Int,
        committedAt: Long,
    ): ContentValues = ContentValues().apply {
        put(COMMIT_ID, commitId)
        put(SESSION_ID, sessionId)
        put(GENERATION, generation)
        put(DIRECTORY_KEY, directoryKey)
        put(PAGE_INDEX, pageIndex)
        putNullable(PAGE_TOKEN, pageToken)
        putNullable(NEXT_PAGE_TOKEN, nextPageToken)
        put(TOKEN_VERSION, tokenVersion)
        put(COMMITTED_AT, committedAt)
    }

    fun conflictValues(conflict: IndexIdentityConflict): ContentValues = ContentValues().apply {
        put(CONFLICT_ID, conflict.conflictId)
        put(SESSION_ID, conflict.sessionId)
        put(GENERATION, conflict.generation)
        putNullable(OBSERVATION_ID, conflict.observationId)
        putNullable(EXISTING_RECORD_ID, conflict.existingRecordId)
        put(PROVIDER_ID, conflict.providerId)
        put(SOURCE_ID, conflict.sourceId)
        putNullable(INCOMING_PROVIDER_ID, conflict.incomingIdentity?.providerId)
        putNullable(INCOMING_SOURCE_ID, conflict.incomingIdentity?.sourceId)
        putNullable(INCOMING_IDENTITY_KIND, conflict.incomingIdentity?.kind?.name)
        putNullable(
            INCOMING_IDENTITY_SCHEMA_VERSION,
            conflict.incomingIdentity?.schemaVersion,
        )
        putNullable(
            INCOMING_PROVIDER_DOCUMENT_ID,
            conflict.incomingIdentity?.providerDocumentId,
        )
        putNullable(INCOMING_VOLUME_ID, conflict.incomingIdentity?.volumeId)
        putNullable(
            INCOMING_LOCATION_OBSERVED_AT,
            conflict.incomingLocation?.observedAtEpochMillis,
        )
        putNullable(INCOMING_LOCATOR_KIND, conflict.incomingLocation?.locator?.kind?.name)
        putNullable(
            INCOMING_LOCATOR_PROVIDER_DOCUMENT_ID,
            conflict.incomingLocation?.locator?.providerDocumentId,
        )
        putNullable(
            INCOMING_LOCATOR_OPAQUE_VALUE,
            conflict.incomingLocation?.locator?.opaqueValue,
        )
        put(REASON, conflict.reason.name)
        put(STATE, conflict.state.name)
        put(CREATED_AT, conflict.createdAtEpochMillis)
    }

    fun conflictFromCursor(cursor: Cursor): IndexIdentityConflict {
        val incomingIdentity = cursor.nullableString(INCOMING_IDENTITY_KIND)?.let { kind ->
            FileIdentity(
                providerId = cursor.string(INCOMING_PROVIDER_ID),
                sourceId = cursor.string(INCOMING_SOURCE_ID),
                volumeId = cursor.nullableString(INCOMING_VOLUME_ID),
                providerDocumentId = cursor.nullableString(INCOMING_PROVIDER_DOCUMENT_ID),
                kind = FileIdentityKind.valueOf(kind),
                schemaVersion = cursor.int(INCOMING_IDENTITY_SCHEMA_VERSION),
            )
        }
        val incomingLocatorKind = cursor.nullableString(INCOMING_LOCATOR_KIND)?.let(
            FileLocatorKind::valueOf,
        )
        val incomingLocation = if (incomingLocatorKind == null) {
            null
        } else {
            val locator = when (incomingLocatorKind) {
                FileLocatorKind.PROVIDER_DOCUMENT -> FileLocator.providerDocument(
                    cursor.string(INCOMING_LOCATOR_PROVIDER_DOCUMENT_ID),
                )
                FileLocatorKind.OPAQUE -> FileLocator.opaque(
                    cursor.string(INCOMING_LOCATOR_OPAQUE_VALUE),
                )
                FileLocatorKind.UNRECONSTRUCTIBLE -> FileLocator.unreconstructible()
            }
            FileLocation.restored(
                providerId = incomingIdentity?.providerId ?: cursor.string(PROVIDER_ID),
                sourceId = incomingIdentity?.sourceId ?: cursor.string(SOURCE_ID),
                volumeId = incomingIdentity?.volumeId ?: cursor.nullableString(INCOMING_VOLUME_ID),
                locator = locator,
                observedAtEpochMillis = cursor.long(INCOMING_LOCATION_OBSERVED_AT),
            )
        }
        return IndexIdentityConflict(
            conflictId = cursor.string(CONFLICT_ID),
            sessionId = cursor.string(SESSION_ID),
            generation = cursor.long(GENERATION),
            providerId = cursor.string(PROVIDER_ID),
            sourceId = cursor.string(SOURCE_ID),
            observationId = cursor.nullableString(OBSERVATION_ID),
            existingRecordId = cursor.nullableString(EXISTING_RECORD_ID),
            incomingIdentity = incomingIdentity,
            incomingLocation = incomingLocation,
            reason = IndexConflictReason.valueOf(cursor.string(REASON)),
            createdAtEpochMillis = cursor.long(CREATED_AT),
            state = IndexConflictState.valueOf(cursor.string(STATE)),
        )
    }

    private fun readOwnership(cursor: Cursor): IndexSessionOwnership? {
        val fenceIndex = cursor.getColumnIndex(FENCING_TOKEN)
        if (fenceIndex < 0 || cursor.isNull(fenceIndex)) return null
        val ownerIndex = cursor.getColumnIndex(OWNER_ID)
        val leaseIndex = cursor.getColumnIndex(LEASE_EXPIRES_AT)
        return IndexSessionOwnership(
            fencingToken = cursor.getLong(fenceIndex),
            ownerId = if (ownerIndex < 0 || cursor.isNull(ownerIndex)) null else cursor.getString(ownerIndex),
            leaseExpiresAtEpochMillis = if (leaseIndex < 0 || cursor.isNull(leaseIndex)) {
                null
            } else {
                cursor.getLong(leaseIndex)
            },
        )
    }

    private fun capabilitiesToString(capabilities: FileCapabilities): String = listOf(
        capabilities.read,
        capabilities.write,
        capabilities.rename,
        capabilities.delete,
    ).joinToString(",") { it.name }

    private fun capabilitiesFromString(value: String): FileCapabilities {
        val values = value.split(',').map(CapabilityState::valueOf)
        require(values.size == 4)
        return FileCapabilities(
            read = values[0],
            write = values[1],
            rename = values[2],
            delete = values[3],
        )
    }

    private fun unknownFieldsToString(fields: Set<MetadataField>): String =
        fields.sortedBy { it.name }.joinToString(",") { it.name }

    private fun unknownFieldsFromString(value: String): Set<MetadataField> =
        if (value.isEmpty()) emptySet() else value.split(',').mapTo(linkedSetOf(), MetadataField::valueOf)

    private fun ContentValues.putNullable(column: String, value: String?) {
        if (value == null) putNull(column) else put(column, value)
    }

    private fun ContentValues.putNullable(column: String, value: Long?) {
        if (value == null) putNull(column) else put(column, value)
    }

    private fun ContentValues.putNullable(column: String, value: Int?) {
        if (value == null) putNull(column) else put(column, value)
    }

    private fun Cursor.string(column: String): String = getString(getColumnIndexOrThrow(column))

    private fun Cursor.nullableString(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.long(column: String): Long = getLong(getColumnIndexOrThrow(column))

    private fun Cursor.nullableLong(column: String): Long? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getLong(index)
    }

    private fun Cursor.int(column: String): Int = getInt(getColumnIndexOrThrow(column))
}
