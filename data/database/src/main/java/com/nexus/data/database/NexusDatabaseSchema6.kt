package com.nexus.data.database

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException

internal object NexusDatabaseSchema6 {
    const val SCOPE_UNSCOPED = "UNSCOPED"
    const val SCOPE_ROOT_COMMITTED = "ROOT_COMMITTED"
    const val SCOPE_LEGACY_UNVERIFIED = "LEGACY_UNVERIFIED"
    const val EVIDENCE_VERIFIED = "VERIFIED"
    const val EVIDENCE_LEGACY_UNVERIFIED = "LEGACY_UNVERIFIED"

    internal data class RootMigration(
        val sessionId: String,
        val generation: Long,
        val providerId: String,
        val sourceId: String,
        val accessScope: String,
        val identitySchemaVersion: Int,
        val directorySchemaVersion: Int,
        val sessionSchemaVersion: Int,
        val rootDirectoryKey: String?,
        val rootIdentityKind: String?,
        val providerDirectoryId: String?,
        val volumeId: String?,
        val requestedAccessScope: String?,
        val rootIdentitySchemaVersion: Int?,
        val rootDirectorySchemaVersion: Int?,
        val rootSessionSchemaVersion: Int?,
    )

    private data class SessionMigration(
        val sessionId: String,
        val generation: Long,
        val providerId: String,
        val sourceId: String,
        val accessScope: String,
        val identitySchemaVersion: Int,
        val directorySchemaVersion: Int,
        val sessionSchemaVersion: Int,
    )

    private val alterStatements = listOf(
        "ALTER TABLE index_sessions ADD COLUMN scope_initialization TEXT NOT NULL DEFAULT 'LEGACY_UNVERIFIED'",
        "ALTER TABLE index_sessions ADD COLUMN legacy_requested_root_directory_key TEXT",
        "ALTER TABLE index_sessions ADD COLUMN legacy_requested_root_identity_kind TEXT",
        "ALTER TABLE index_sessions ADD COLUMN legacy_requested_provider_directory_id TEXT",
        "ALTER TABLE index_sessions ADD COLUMN legacy_requested_volume_id TEXT",
        "ALTER TABLE index_sessions ADD COLUMN legacy_requested_access_scope TEXT",
        "ALTER TABLE index_session_roots ADD COLUMN authoritative_root_directory_key TEXT",
        "ALTER TABLE index_session_roots ADD COLUMN authoritative_root_identity_kind TEXT",
        "ALTER TABLE index_session_roots ADD COLUMN authoritative_provider_directory_id TEXT",
        "ALTER TABLE index_session_roots ADD COLUMN authoritative_volume_id TEXT",
        "ALTER TABLE index_session_roots ADD COLUMN authoritative_access_scope TEXT",
        "ALTER TABLE index_reconciliation_runs ADD COLUMN evidence_state TEXT NOT NULL DEFAULT 'LEGACY_UNVERIFIED'",
        "ALTER TABLE index_conflict_acknowledgments ADD COLUMN evidence_state TEXT NOT NULL DEFAULT 'LEGACY_UNVERIFIED'",
    )

    private val indexStatements = listOf(
        "CREATE INDEX index_sessions_round3_scope ON index_sessions(provider_id, source_id, generation)",
        "CREATE INDEX index_directory_work_round3_scope ON index_directory_work(session_id, generation, root_directory_key, directory_key)",
        "CREATE INDEX index_indexed_files_round3_current ON indexed_files(last_session_id, last_session_generation, parent_directory_key)",
    )

    private val viewStatements = listOf(
        """
        CREATE VIEW index_identity_conflicts_unresolved_round3 AS
        SELECT c.conflict_id, c.session_id, c.generation, c.provider_id, c.source_id,
            c.incoming_provider_id, c.incoming_source_id, c.state
        FROM index_identity_conflicts c
        WHERE c.state = 'OPEN' OR NOT EXISTS (
            SELECT 1 FROM index_conflict_acknowledgments a
            WHERE a.conflict_id = c.conflict_id AND a.evidence_state = 'VERIFIED'
        )
        """,
        """
        CREATE VIEW index_reconciliation_valid_work_round3 AS
        SELECT v.session_id, v.generation, v.work_id
        FROM index_reconciliation_valid_work_round2 v
        JOIN index_sessions s ON s.session_id = v.session_id AND s.generation = v.generation
        JOIN index_session_roots r ON r.session_id = v.session_id AND r.generation = v.generation
        WHERE s.scope_initialization = 'ROOT_COMMITTED'
        AND r.authoritative_root_directory_key = r.root_directory_key
        AND r.authoritative_root_identity_kind = r.root_identity_kind
        AND r.authoritative_provider_directory_id IS r.provider_directory_id
        AND r.authoritative_volume_id IS r.volume_id
        AND r.authoritative_access_scope = r.requested_access_scope
        AND s.legacy_requested_root_directory_key = r.root_directory_key
        AND s.legacy_requested_root_identity_kind = r.root_identity_kind
        AND s.legacy_requested_provider_directory_id IS r.provider_directory_id
        AND s.legacy_requested_volume_id IS r.volume_id
        AND s.legacy_requested_access_scope = r.requested_access_scope
        """,
        """
        CREATE VIEW index_reconciliation_eligibility_round3 AS
        SELECT e.session_id, e.generation
        FROM index_reconciliation_eligibility_round2 e
        JOIN index_sessions s ON s.session_id = e.session_id AND s.generation = e.generation
        WHERE s.scope_initialization = 'ROOT_COMMITTED'
        AND EXISTS (
            SELECT 1 FROM index_reconciliation_valid_work_round3 root_valid
            JOIN index_directory_work root_work ON root_work.work_id = root_valid.work_id
                AND root_work.session_id = root_valid.session_id AND root_work.generation = root_valid.generation
            WHERE root_valid.session_id = e.session_id AND root_valid.generation = e.generation
            AND root_work.required_traversal = 1
            AND root_work.directory_key = (SELECT root_directory_key FROM index_session_roots r
                WHERE r.session_id = e.session_id AND r.generation = e.generation))
        AND NOT EXISTS (
            SELECT 1 FROM index_directory_work w
            WHERE w.session_id = e.session_id AND w.generation = e.generation AND w.required_traversal = 1
            AND NOT EXISTS (
                SELECT 1 FROM index_reconciliation_valid_work_round3 valid
                WHERE valid.work_id = w.work_id AND valid.session_id = w.session_id
                AND valid.generation = w.generation))
        AND NOT EXISTS (
            SELECT 1 FROM index_identity_conflicts_unresolved_round3 c
            WHERE c.session_id = e.session_id AND c.generation = e.generation AND (
                (c.provider_id = s.provider_id AND c.source_id = s.source_id) OR
                (c.incoming_provider_id = s.provider_id AND c.incoming_source_id = s.source_id)))
        """,
    )

    private val triggerStatements = listOf(
        """
        CREATE TRIGGER index_sessions_round3_insert_guard
        BEFORE INSERT ON index_sessions
        WHEN NEW.generation <= COALESCE((
                SELECT MAX(generation) FROM index_sessions
                WHERE provider_id = NEW.provider_id AND source_id = NEW.source_id), 0) OR
            NEW.fencing_token <= COALESCE((
                SELECT MAX(value) FROM (
                    SELECT fencing_token AS value FROM index_sessions
                    WHERE provider_id = NEW.provider_id AND source_id = NEW.source_id
                    AND fencing_token IS NOT NULL
                    UNION ALL
                    SELECT fencing_token AS value FROM index_source_runtime
                    WHERE provider_id = NEW.provider_id AND source_id = NEW.source_id
                    AND fencing_token IS NOT NULL)), 0) OR
            NEW.scope_initialization NOT IN ('UNSCOPED', 'ROOT_COMMITTED', 'LEGACY_UNVERIFIED') OR
            (NEW.scope_initialization = 'ROOT_COMMITTED' AND (
                NEW.legacy_requested_root_directory_key IS NULL OR
                NEW.legacy_requested_root_identity_kind IS NULL OR
                NEW.legacy_requested_access_scope IS NULL)) OR
            (NEW.scope_initialization = 'UNSCOPED' AND
                NEW.legacy_requested_root_directory_key IS NOT NULL)
        BEGIN SELECT RAISE(ABORT, 'invalid session creation'); END
        """,
        """
        CREATE TRIGGER index_source_runtime_round3_insert_guard
        BEFORE INSERT ON index_source_runtime
        WHEN NOT EXISTS (
            SELECT 1 FROM index_sessions s
            WHERE s.session_id = NEW.active_session_id AND s.generation = NEW.generation
            AND s.provider_id = NEW.provider_id AND s.source_id = NEW.source_id
            AND s.state = 'RUNNING' AND s.fencing_token = NEW.fencing_token
            AND s.owner_id IS NOT NULL AND s.lease_expires_at_epoch_millis IS NOT NULL)
        BEGIN SELECT RAISE(ABORT, 'runtime insert requires matching running session'); END
        """,
        """
        CREATE TRIGGER index_sessions_round3_terminal_guard
        BEFORE UPDATE OF state, fencing_token, owner_id, lease_expires_at_epoch_millis ON index_sessions
        WHEN (OLD.state = 'COMPLETED' AND (
                NEW.state IS NOT 'COMPLETED' OR NEW.fencing_token IS NOT OLD.fencing_token OR
                NEW.owner_id IS NOT NULL OR NEW.lease_expires_at_epoch_millis IS NOT NULL)) OR
            (OLD.fencing_token IS NOT NULL AND NEW.fencing_token IS NOT NULL AND
                NEW.fencing_token < OLD.fencing_token) OR
            (OLD.fencing_token IS NULL AND NEW.fencing_token IS NOT NULL) OR
            (OLD.state = 'RUNNING' AND NEW.state = 'RUNNING' AND NEW.owner_id IS NOT OLD.owner_id) OR
            (NEW.state = 'RUNNING' AND (NEW.owner_id IS NULL OR NEW.lease_expires_at_epoch_millis IS NULL))
        BEGIN SELECT RAISE(ABORT, 'invalid session ownership transition'); END
        """,
        """
        CREATE TRIGGER index_source_runtime_round3_guard
        BEFORE UPDATE OF active_session_id, generation, fencing_token ON index_source_runtime
        WHEN (OLD.fencing_token IS NOT NULL AND NEW.fencing_token IS NOT NULL AND
                NEW.fencing_token < OLD.fencing_token) OR
            (OLD.fencing_token IS NULL AND NEW.fencing_token IS NOT NULL AND
                OLD.active_session_id = NEW.active_session_id AND OLD.generation = NEW.generation) OR
            (OLD.active_session_id IS NOT NULL AND NEW.active_session_id IS NULL AND EXISTS (
                SELECT 1 FROM index_sessions s WHERE s.session_id = OLD.active_session_id AND s.state = 'RUNNING')) OR
            (OLD.fencing_token IS NOT NULL AND NEW.fencing_token IS NULL AND EXISTS (
                SELECT 1 FROM index_sessions s WHERE s.session_id = OLD.active_session_id AND s.state = 'RUNNING')) OR
            (NEW.active_session_id IS NOT NULL AND NOT EXISTS (
                SELECT 1 FROM index_sessions s
                WHERE s.session_id = NEW.active_session_id AND s.generation = NEW.generation
                AND s.fencing_token = NEW.fencing_token
                AND (s.state = 'RUNNING' OR
                    (s.state != 'RUNNING' AND s.owner_id IS NULL AND s.lease_expires_at_epoch_millis IS NULL))))
        BEGIN SELECT RAISE(ABORT, 'invalid runtime ownership transition'); END
        """,
        """
        CREATE TRIGGER index_sessions_round3_scope_immutable
        BEFORE UPDATE OF scope_initialization, legacy_requested_root_directory_key,
            legacy_requested_root_identity_kind, legacy_requested_provider_directory_id,
            legacy_requested_volume_id, legacy_requested_access_scope ON index_sessions
        WHEN OLD.scope_initialization IS NOT NEW.scope_initialization OR
            OLD.legacy_requested_root_directory_key IS NOT NEW.legacy_requested_root_directory_key OR
            OLD.legacy_requested_root_identity_kind IS NOT NEW.legacy_requested_root_identity_kind OR
            OLD.legacy_requested_provider_directory_id IS NOT NEW.legacy_requested_provider_directory_id OR
            OLD.legacy_requested_volume_id IS NOT NEW.legacy_requested_volume_id OR
            OLD.legacy_requested_access_scope IS NOT NEW.legacy_requested_access_scope
        BEGIN SELECT RAISE(ABORT, 'session scope is immutable'); END
        """,
        """
        CREATE TRIGGER index_session_roots_round3_insert_guard
        BEFORE INSERT ON index_session_roots
        WHEN NEW.root_directory_key IS NULL OR
            NEW.root_identity_kind NOT IN ('SOURCE_ROOT', 'PROVIDER_DIRECTORY') OR
            (NEW.root_identity_kind = 'SOURCE_ROOT' AND NEW.provider_directory_id IS NOT NULL) OR
            (NEW.root_identity_kind = 'PROVIDER_DIRECTORY' AND NEW.provider_directory_id IS NULL) OR
            NEW.root_directory_key IS NOT (
                'directory-identity-v1|scope:value:' || length(CAST(NEW.root_identity_kind AS BLOB)) ||
                ':' || NEW.root_identity_kind ||
                '|provider:value:' || length(CAST((
                    SELECT provider_id FROM index_sessions
                    WHERE session_id = NEW.session_id AND generation = NEW.generation) AS BLOB)) || ':' ||
                (SELECT provider_id FROM index_sessions
                    WHERE session_id = NEW.session_id AND generation = NEW.generation) ||
                '|source:value:' || length(CAST((
                    SELECT source_id FROM index_sessions
                    WHERE session_id = NEW.session_id AND generation = NEW.generation) AS BLOB)) || ':' ||
                (SELECT source_id FROM index_sessions
                    WHERE session_id = NEW.session_id AND generation = NEW.generation) ||
                '|volume:' || CASE WHEN NEW.volume_id IS NULL THEN 'null' ELSE
                    'value:' || length(CAST(NEW.volume_id AS BLOB)) || ':' || NEW.volume_id END ||
                '|directory:' || CASE WHEN NEW.provider_directory_id IS NULL THEN 'null' ELSE
                    'value:' || length(CAST(NEW.provider_directory_id AS BLOB)) || ':' ||
                    NEW.provider_directory_id END) OR
            NEW.authoritative_root_directory_key IS NOT NEW.root_directory_key OR
            NEW.authoritative_root_identity_kind IS NOT NEW.root_identity_kind OR
            NEW.authoritative_provider_directory_id IS NOT NEW.provider_directory_id OR
            NEW.authoritative_volume_id IS NOT NEW.volume_id OR
            NEW.authoritative_access_scope IS NOT NEW.requested_access_scope OR
            NOT EXISTS (
                SELECT 1 FROM index_sessions s
                WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
                AND s.scope_initialization = 'ROOT_COMMITTED'
                AND s.legacy_requested_root_directory_key = NEW.root_directory_key
                AND s.legacy_requested_root_identity_kind = NEW.root_identity_kind
                AND s.legacy_requested_provider_directory_id IS NEW.provider_directory_id
                AND s.legacy_requested_volume_id IS NEW.volume_id
                AND s.legacy_requested_access_scope = NEW.requested_access_scope
                AND s.identity_schema_version = NEW.identity_schema_version
                AND s.directory_schema_version = NEW.directory_schema_version
                AND s.session_schema_version = NEW.session_schema_version)
        BEGIN SELECT RAISE(ABORT, 'requested root is not authorized by the session'); END
        """,
        """
        CREATE TRIGGER index_session_access_snapshots_round3_scope_guard
        BEFORE INSERT ON index_session_access_snapshots
        WHEN NOT EXISTS (
            SELECT 1 FROM index_sessions s
            JOIN index_session_roots r ON r.session_id = s.session_id AND r.generation = s.generation
            WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
            AND s.scope_initialization = 'ROOT_COMMITTED'
            AND r.authoritative_root_directory_key = NEW.coverage_root_directory_key
            AND r.authoritative_access_scope = NEW.coverage_requested_scope
            AND s.access_scope = NEW.coverage_requested_scope)
        BEGIN SELECT RAISE(ABORT, 'access snapshot exceeds authoritative scope'); END
        """,
        """
        CREATE TRIGGER index_directory_work_round3_scope_insert_guard
        BEFORE INSERT ON index_directory_work
        WHEN NOT EXISTS (
            SELECT 1 FROM index_sessions s
            JOIN index_session_roots r ON r.session_id = s.session_id AND r.generation = s.generation
            WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
            AND s.scope_initialization = 'ROOT_COMMITTED'
            AND NEW.root_directory_key = r.authoritative_root_directory_key
            AND (NEW.scope_proven = 0 OR
                (NEW.directory_key = NEW.root_directory_key AND NEW.scope_proven = 1)))
        BEGIN SELECT RAISE(ABORT, 'directory work exceeds authoritative scope'); END
        """,
        """
        CREATE TRIGGER index_directory_work_round3_scope_update_guard
        BEFORE UPDATE OF root_directory_key, directory_key, scope_proven ON index_directory_work
        WHEN NOT EXISTS (
            SELECT 1 FROM index_sessions s
            JOIN index_session_roots r ON r.session_id = s.session_id AND r.generation = s.generation
            WHERE s.session_id = OLD.session_id AND s.generation = OLD.generation
            AND s.scope_initialization = 'ROOT_COMMITTED'
            AND NEW.root_directory_key = r.authoritative_root_directory_key
            AND (NEW.scope_proven = 0 OR
                (NEW.directory_key = NEW.root_directory_key AND NEW.scope_proven = 1)))
        BEGIN SELECT RAISE(ABORT, 'directory work exceeds authoritative scope'); END
        """,
        """
        CREATE TRIGGER index_directory_work_round3_claim_authorization_guard
        BEFORE UPDATE OF claim_owner_id, claim_fencing_token, access_revision ON index_directory_work
        WHEN NEW.claim_owner_id IS NOT NULL AND (
            NEW.claim_owner_id IS NOT OLD.claim_owner_id OR
            NEW.claim_fencing_token IS NOT OLD.claim_fencing_token OR
            NEW.access_revision IS NOT OLD.access_revision) AND NOT EXISTS (
            SELECT 1 FROM index_sessions s
            JOIN index_source_runtime rt ON rt.provider_id = s.provider_id AND rt.source_id = s.source_id
            JOIN index_session_access p ON p.session_id = s.session_id AND p.generation = s.generation
            JOIN index_session_access_snapshots snap ON snap.session_id = p.session_id
                AND snap.generation = p.generation AND snap.access_revision = p.access_revision
            WHERE s.session_id = OLD.session_id AND s.generation = OLD.generation
            AND s.state = 'RUNNING' AND s.owner_id = NEW.claim_owner_id
            AND s.scope_initialization = 'ROOT_COMMITTED'
            AND rt.active_session_id = s.session_id AND rt.generation = s.generation
            AND rt.fencing_token = s.fencing_token
            AND p.access_revision = NEW.access_revision
            AND p.access_revision = (SELECT MAX(latest.access_revision)
                FROM index_session_access_snapshots latest
                WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
            AND snap.access_state = 'ACCESSIBLE' AND snap.coverage_granted = 1
            AND snap.coverage_root_directory_key = s.legacy_requested_root_directory_key
            AND snap.coverage_requested_scope = s.access_scope
            AND NEW.claim_fencing_token = OLD.claim_fencing_token + 1
            AND NEW.claim_lease_expires_at_epoch_millis >
                CAST(strftime('%s', 'now') AS INTEGER) * 1000
            AND (OLD.claim_owner_id IS NULL OR
                (OLD.claim_lease_expires_at_epoch_millis IS NOT NULL AND
                    OLD.claim_lease_expires_at_epoch_millis <=
                    CAST(strftime('%s', 'now') AS INTEGER) * 1000)))
        BEGIN SELECT RAISE(ABORT, 'directory claim requires current ownership and access'); END
        """,
        """
        CREATE TRIGGER index_directory_work_round3_claim_takeover_guard
        BEFORE UPDATE OF claim_owner_id, claim_lease_expires_at_epoch_millis,
            claim_fencing_token, access_revision ON index_directory_work
        WHEN (NEW.claim_owner_id IS NOT OLD.claim_owner_id AND NEW.claim_owner_id IS NOT NULL AND
                NEW.claim_fencing_token > OLD.claim_fencing_token AND
                OLD.claim_owner_id IS NOT NULL AND OLD.claim_lease_expires_at_epoch_millis IS NOT NULL AND
                OLD.claim_lease_expires_at_epoch_millis >
                    CAST(strftime('%s', 'now') AS INTEGER) * 1000) OR
            (NEW.claim_lease_expires_at_epoch_millis IS NOT OLD.claim_lease_expires_at_epoch_millis AND
                NEW.claim_lease_expires_at_epoch_millis > OLD.claim_lease_expires_at_epoch_millis AND
                NEW.claim_fencing_token = OLD.claim_fencing_token AND OLD.claim_owner_id IS NOT NULL) OR
            (NEW.claim_lease_expires_at_epoch_millis IS NOT OLD.claim_lease_expires_at_epoch_millis AND
                NEW.claim_lease_expires_at_epoch_millis > OLD.claim_lease_expires_at_epoch_millis AND
                OLD.claim_owner_id IS NOT NULL AND OLD.claim_lease_expires_at_epoch_millis IS NOT NULL AND
                OLD.claim_lease_expires_at_epoch_millis >
                    CAST(strftime('%s', 'now') AS INTEGER) * 1000) OR
            (NEW.access_revision IS NOT OLD.access_revision AND NEW.claim_owner_id IS NOT NULL AND
                NOT (OLD.access_revision IS NULL AND OLD.claim_owner_id IS NULL) AND
                OLD.claim_lease_expires_at_epoch_millis IS NOT NULL AND
                OLD.claim_lease_expires_at_epoch_millis >
                    CAST(strftime('%s', 'now') AS INTEGER) * 1000)
        BEGIN SELECT RAISE(ABORT, 'directory claim takeover requires expiry'); END
        """,
        """
        CREATE TRIGGER index_reconciliation_runs_round3_evidence_guard
        BEFORE INSERT ON index_reconciliation_runs
        WHEN NEW.evidence_state = 'VERIFIED' AND NOT EXISTS (
            SELECT 1 FROM index_reconciliation_eligibility_round3 e
            WHERE e.session_id = NEW.session_id AND e.generation = NEW.generation
            AND e.session_id = (SELECT session_id FROM index_sessions s
                WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation))
        BEGIN SELECT RAISE(ABORT, 'reconciliation proof lacks current eligibility'); END
        """,
        """
        CREATE TRIGGER index_sessions_round3_completion_guard
        BEFORE UPDATE OF state, reconciliation_result, reconciliation_proof_id ON index_sessions
        WHEN NEW.state = 'COMPLETED' AND NEW.reconciliation_result = 'COMPLETED' AND (
            NEW.reconciliation_proof_id IS NULL OR NOT EXISTS (
                SELECT 1 FROM index_reconciliation_runs p
                WHERE p.proof_id = NEW.reconciliation_proof_id
                AND p.session_id = NEW.session_id AND p.generation = NEW.generation
                AND p.evidence_state = 'VERIFIED') OR NOT EXISTS (
                SELECT 1 FROM index_reconciliation_eligibility_round3 e
                WHERE e.session_id = NEW.session_id AND e.generation = NEW.generation))
        BEGIN SELECT RAISE(ABORT, 'completed session lacks verified reconciliation'); END
        """,
        """
        CREATE TRIGGER indexed_files_round3_stale_insert_guard
        BEFORE INSERT ON indexed_files
        WHEN NEW.lifecycle_state = 'STALE_CANDIDATE' AND (
            NEW.reconciliation_proof_id IS NULL OR NOT EXISTS (
                SELECT 1 FROM index_reconciliation_runs p
                WHERE p.proof_id = NEW.reconciliation_proof_id
                AND p.session_id = NEW.reconciliation_session_id
                AND p.generation = NEW.reconciliation_generation
                AND p.evidence_state = 'VERIFIED'))
        BEGIN SELECT RAISE(ABORT, 'stale classification requires verified reconciliation'); END
        """,
        """
        CREATE TRIGGER indexed_files_round3_stale_update_guard
        BEFORE UPDATE OF lifecycle_state, reconciliation_proof_id ON indexed_files
        WHEN NEW.lifecycle_state = 'STALE_CANDIDATE' AND (
            NEW.reconciliation_proof_id IS NULL OR NOT EXISTS (
                SELECT 1 FROM index_reconciliation_runs p
                WHERE p.proof_id = NEW.reconciliation_proof_id
                AND p.session_id = NEW.reconciliation_session_id
                AND p.generation = NEW.reconciliation_generation
                AND p.evidence_state = 'VERIFIED'))
        BEGIN SELECT RAISE(ABORT, 'stale classification requires verified reconciliation'); END
        """,
        """
        CREATE TRIGGER index_conflict_acknowledgments_round3_insert_guard
        BEFORE INSERT ON index_conflict_acknowledgments
        WHEN NEW.evidence_state = 'VERIFIED' AND NOT EXISTS (
            SELECT 1 FROM index_sessions s
            JOIN index_source_runtime rt ON rt.provider_id = s.provider_id AND rt.source_id = s.source_id
            JOIN index_session_access p ON p.session_id = s.session_id AND p.generation = s.generation
            JOIN index_session_access_snapshots snap ON snap.session_id = p.session_id
                AND snap.generation = p.generation AND snap.access_revision = p.access_revision
            WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
            AND s.state = 'RUNNING' AND s.owner_id = NEW.owner_id
            AND s.fencing_token = NEW.session_fencing_token
            AND s.scope_initialization = 'ROOT_COMMITTED'
            AND rt.active_session_id = s.session_id AND rt.generation = s.generation
            AND rt.fencing_token = s.fencing_token
            AND p.access_revision = NEW.access_revision
            AND p.access_revision = (SELECT MAX(latest.access_revision)
                FROM index_session_access_snapshots latest
                WHERE latest.session_id = p.session_id AND latest.generation = p.generation)
            AND snap.access_state = 'ACCESSIBLE' AND snap.coverage_granted = 1
            AND snap.coverage_root_directory_key = s.legacy_requested_root_directory_key
            AND snap.coverage_requested_scope = s.access_scope)
        BEGIN SELECT RAISE(ABORT, 'conflict acknowledgment requires current authorized scope'); END
        """,
        """
        CREATE TRIGGER index_identity_conflicts_round3_acknowledgment_guard
        BEFORE UPDATE OF state, acknowledgment_proof_id ON index_identity_conflicts
        WHEN NEW.state = 'ACKNOWLEDGED' AND (
            NEW.acknowledgment_proof_id IS NULL OR NOT EXISTS (
                SELECT 1 FROM index_conflict_acknowledgments a
                WHERE a.proof_id = NEW.acknowledgment_proof_id
                AND a.conflict_id = NEW.conflict_id AND a.evidence_state = 'VERIFIED'
                AND a.session_id = NEW.session_id AND a.generation = NEW.generation
                AND a.access_revision = (SELECT access_revision FROM index_session_access p
                    WHERE p.session_id = NEW.session_id AND p.generation = NEW.generation)) OR
            NOT EXISTS (
                SELECT 1 FROM index_sessions s
                JOIN index_session_access p ON p.session_id = s.session_id AND p.generation = s.generation
                JOIN index_session_access_snapshots snap ON snap.session_id = p.session_id
                    AND snap.generation = p.generation AND snap.access_revision = p.access_revision
                WHERE s.session_id = NEW.session_id AND s.generation = NEW.generation
                AND s.state = 'RUNNING' AND s.scope_initialization = 'ROOT_COMMITTED'
                AND snap.access_state = 'ACCESSIBLE' AND snap.coverage_granted = 1
                AND snap.coverage_root_directory_key = s.legacy_requested_root_directory_key
                AND snap.coverage_requested_scope = s.access_scope))
        BEGIN SELECT RAISE(ABORT, 'conflict acknowledgment requires current authorized scope'); END
        """,
    )

    internal val round3TriggerStatements: List<String>
        get() = triggerStatements

    fun migrate(
        db: SQLiteDatabase,
        schema4Ddl: List<String>,
        schema5Ddl: List<String>,
        schema4Triggers: List<String>,
        schema5Triggers: List<String>,
        validateUniqueness: (SQLiteDatabase) -> Unit,
        invalidateEvidence: (SQLiteDatabase) -> Unit,
        validateAccess: (SQLiteDatabase) -> Unit,
        validateRoot: (RootMigration) -> Boolean,
    ) {
        val baselineDdl = dedupeDdl(schema4Ddl + schema5Ddl)
        validateUniqueness(db)
        validateOwnershipRows(db)
        ensureDdl(db, baselineDdl)
        validateAccess(db)
        dropObjects(db, baselineDdl, schema4Triggers + schema5Triggers + triggerStatements)
        alterStatements.forEach { statement ->
            val alter = alterRegex.find(statement.trim())!!
            if (!hasColumn(db, alter.groupValues[1], alter.groupValues[2])) db.execSQL(statement)
        }
        invalidateEvidence(db)
        migrateRoots(db, validateRoot)
        db.execSQL("UPDATE index_reconciliation_runs SET evidence_state = 'LEGACY_UNVERIFIED'")
        db.execSQL("UPDATE index_conflict_acknowledgments SET evidence_state = 'LEGACY_UNVERIFIED'")
        db.execSQL("UPDATE index_directory_work SET reconciliation_eligible = 0")
        db.execSQL(
            "UPDATE index_sessions SET legacy_reconciliation_result = " +
                "COALESCE(legacy_reconciliation_result, reconciliation_result), " +
                "reconciliation_result = 'LEGACY_UNVERIFIED' " +
                "WHERE reconciliation_result = 'COMPLETED' OR reconciliation_proof_id IS NOT NULL",
        )
        baselineDdl.forEach { statement ->
            if (viewRegex.containsMatchIn(statement.trim())) db.execSQL(statement)
        }
        (indexStatements + viewStatements).forEach(db::execSQL)
        baselineDdl.forEach { statement ->
            if (indexRegex.containsMatchIn(statement.trim())) db.execSQL(statement)
        }
        (schema4Triggers + schema5Triggers + triggerStatements).forEach(db::execSQL)
        validate(db, baselineDdl, schema4Triggers + schema5Triggers + triggerStatements)
    }

    fun validate(
        db: SQLiteDatabase,
        baselineDdl: List<String> = emptyList(),
        baselineTriggers: List<String> = emptyList(),
    ) {
        val deduplicatedBaselineDdl = dedupeDdl(baselineDdl)
        alterStatements.forEach { statement ->
            val alter = alterRegex.find(statement.trim())!!
            checkColumnDefinition(db, alter.groupValues[1], alter.groupValues[2], alter.groupValues[3])
        }
        (deduplicatedBaselineDdl + indexStatements).forEach { statement ->
            val trimmed = statement.trim()
            val alter = alterRegex.find(trimmed)
            val table = tableRegex.find(trimmed)
            val view = viewRegex.find(trimmed)
            val index = indexRegex.find(trimmed)
            when {
                alter != null -> if (!hasColumn(db, alter.groupValues[1], alter.groupValues[2])) {
                    throw SQLiteException("Missing column ${alter.groupValues[1]}.${alter.groupValues[2]}")
                }
                table != null -> if (!objectExists(db, "table", table.groupValues[1])) {
                    throw SQLiteException("Missing table ${table.groupValues[1]}")
                }
                view != null -> checkObjectSql(db, "view", view.groupValues[1], statement)
                index != null -> checkObjectSql(db, "index", index.groupValues[1], statement)
            }
        }
        viewStatements.forEach { checkObjectSql(db, "view", objectName(it, viewRegex), it) }
        indexStatements.forEach { checkObjectSql(db, "index", objectName(it, indexRegex), it) }
        (baselineTriggers + triggerStatements).forEach { statement ->
            checkObjectSql(db, "trigger", objectName(statement, triggerRegex), statement)
        }
    }

    private fun validateOwnershipRows(db: SQLiteDatabase) {
        data class SessionRow(
            val sessionId: String,
            val providerId: String,
            val sourceId: String,
            val generation: Long,
            val state: String,
            val fencingToken: Long?,
            val ownerId: String?,
            val leaseExpiresAt: Long?,
        )
        val sessions = db.rawQuery(
            "SELECT session_id, provider_id, source_id, generation, state, fencing_token, owner_id, " +
                "lease_expires_at_epoch_millis FROM index_sessions",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        SessionRow(
                            cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3),
                            cursor.getString(4), if (cursor.isNull(5)) null else cursor.getLong(5),
                            if (cursor.isNull(6)) null else cursor.getString(6),
                            if (cursor.isNull(7)) null else cursor.getLong(7),
                        ),
                    )
                }
            }
        }
        val runtimes = db.rawQuery(
            "SELECT provider_id, source_id, generation, active_session_id, fencing_token " +
                "FROM index_source_runtime",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        listOf(
                            cursor.getString(0), cursor.getString(1), cursor.getLong(2),
                            if (cursor.isNull(3)) null else cursor.getString(3),
                            if (cursor.isNull(4)) null else cursor.getLong(4),
                        ),
                    )
                }
            }
        }
        sessions.groupBy { it.providerId to it.sourceId }.forEach { (source, sourceSessions) ->
            if (runtimes.none { it[0] == source.first && it[1] == source.second }) {
                throw SQLiteException("Legacy session has no runtime ownership row")
            }
        }
        sessions.filter { it.state == "RUNNING" }.forEach { session ->
            val runtime = runtimes.singleOrNull { it[0] == session.providerId && it[1] == session.sourceId }
                ?: throw SQLiteException("RUNNING session has no runtime ownership row")
            if (runtime[2] != session.generation || runtime[3] != session.sessionId ||
                runtime[4] != session.fencingToken
            ) {
                throw SQLiteException("RUNNING session and runtime ownership diverge")
            }
        }
        runtimes.forEach { runtime ->
            val activeSessionId = runtime[3] as String? ?: return@forEach
            val session = sessions.singleOrNull {
                it.sessionId == activeSessionId && it.providerId == runtime[0] &&
                    it.sourceId == runtime[1] && it.generation == runtime[2]
            } ?: throw SQLiteException("Runtime references a missing or mismatched session")
            val runtimeFence = runtime[4] as Long?
            if (runtimeFence != session.fencingToken) {
                throw SQLiteException("Runtime and session fencing tokens diverge")
            }
            if (session.state == "RUNNING" &&
                (session.ownerId == null || session.leaseExpiresAt == null || runtimeFence == null)
            ) {
                throw SQLiteException("RUNNING session lacks ownership")
            }
            if (session.state != "RUNNING" &&
                (session.ownerId != null || session.leaseExpiresAt != null)
            ) {
                throw SQLiteException("Terminal session retains ownership")
            }
        }
    }

    private fun migrateRoots(db: SQLiteDatabase, validateRoot: (RootMigration) -> Boolean) {
        val sessions = db.rawQuery(
            "SELECT session_id, generation, provider_id, source_id, access_scope, " +
                "identity_schema_version, directory_schema_version, session_schema_version FROM index_sessions",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        SessionMigration(
                            cursor.getString(0), cursor.getLong(1), cursor.getString(2), cursor.getString(3),
                            cursor.getString(4), cursor.getInt(5), cursor.getInt(6), cursor.getInt(7),
                        ),
                    )
                }
            }
        }
        sessions.forEach { session ->
            val roots = db.rawQuery(
                "SELECT root_directory_key, root_identity_kind, provider_directory_id, volume_id, " +
                    "requested_access_scope, identity_schema_version, directory_schema_version, session_schema_version " +
                    "FROM index_session_roots WHERE session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            ).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        add(
                            RootMigration(
                                session.sessionId, session.generation, session.providerId, session.sourceId,
                                session.accessScope, session.identitySchemaVersion, session.directorySchemaVersion,
                                session.sessionSchemaVersion,
                                if (cursor.isNull(0)) null else cursor.getString(0),
                                if (cursor.isNull(1)) null else cursor.getString(1),
                                if (cursor.isNull(2)) null else cursor.getString(2),
                                if (cursor.isNull(3)) null else cursor.getString(3),
                                if (cursor.isNull(4)) null else cursor.getString(4),
                                if (cursor.isNull(5)) null else cursor.getInt(5),
                                if (cursor.isNull(6)) null else cursor.getInt(6),
                                if (cursor.isNull(7)) null else cursor.getInt(7),
                            ),
                        )
                    }
                }
            }
            val valid = roots.singleOrNull()?.takeIf(validateRoot)
            if (valid == null) {
                db.update(
                    "index_sessions",
                    ContentValues().apply {
                        put("scope_initialization", SCOPE_LEGACY_UNVERIFIED)
                        putNull("legacy_requested_root_directory_key")
                        putNull("legacy_requested_root_identity_kind")
                        putNull("legacy_requested_provider_directory_id")
                        putNull("legacy_requested_volume_id")
                        putNull("legacy_requested_access_scope")
                    },
                    "session_id = ? AND generation = ?",
                    arrayOf(session.sessionId, session.generation.toString()),
                )
                return@forEach
            }
            db.update(
                "index_session_roots",
                ContentValues().apply {
                    put("authoritative_root_directory_key", valid.rootDirectoryKey)
                    put("authoritative_root_identity_kind", valid.rootIdentityKind)
                    put("authoritative_provider_directory_id", valid.providerDirectoryId)
                    put("authoritative_volume_id", valid.volumeId)
                    put("authoritative_access_scope", valid.requestedAccessScope)
                },
                "session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            )
            db.update(
                "index_sessions",
                ContentValues().apply {
                    put("scope_initialization", SCOPE_ROOT_COMMITTED)
                    put("legacy_requested_root_directory_key", valid.rootDirectoryKey)
                    put("legacy_requested_root_identity_kind", valid.rootIdentityKind)
                    put("legacy_requested_provider_directory_id", valid.providerDirectoryId)
                    put("legacy_requested_volume_id", valid.volumeId)
                    put("legacy_requested_access_scope", valid.requestedAccessScope)
                },
                "session_id = ? AND generation = ?",
                arrayOf(session.sessionId, session.generation.toString()),
            )
        }
    }

    private fun dedupeDdl(statements: List<String>): List<String> {
        val objects = LinkedHashMap<String, String>()
        statements.forEach { statement ->
            val trimmed = statement.trim()
            val key = when {
                alterRegex.containsMatchIn(trimmed) -> {
                    val alter = alterRegex.find(trimmed)!!
                    "column:${alter.groupValues[1]}.${alter.groupValues[2]}"
                }
                tableRegex.containsMatchIn(trimmed) -> "table:${objectName(trimmed, tableRegex)}"
                viewRegex.containsMatchIn(trimmed) -> "view:${objectName(trimmed, viewRegex)}"
                indexRegex.containsMatchIn(trimmed) -> "index:${objectName(trimmed, indexRegex)}"
                else -> trimmed
            }
            objects[key] = statement
        }
        return objects.values.toList()
    }

    private fun ensureDdl(db: SQLiteDatabase, statements: List<String>) {
        statements.forEach { statement ->
            val trimmed = statement.trim()
            val alter = alterRegex.find(trimmed)
            val table = tableRegex.find(trimmed)
            val view = viewRegex.find(trimmed)
            val index = indexRegex.find(trimmed)
            when {
                alter != null && !hasColumn(db, alter.groupValues[1], alter.groupValues[2]) -> db.execSQL(statement)
                table != null && !objectExists(db, "table", table.groupValues[1]) -> db.execSQL(statement)
                view != null && !objectExists(db, "view", view.groupValues[1]) -> db.execSQL(statement)
                index != null && !objectExists(db, "index", index.groupValues[1]) -> db.execSQL(statement)
            }
        }
    }

    private fun dropObjects(db: SQLiteDatabase, ddl: List<String>, triggers: List<String>) {
        triggers.forEach { db.execSQL("DROP TRIGGER IF EXISTS ${objectName(it, triggerRegex)}") }
        ddl.forEach { statement ->
            objectNameOrNull(statement, viewRegex)?.let { db.execSQL("DROP VIEW IF EXISTS $it") }
            objectNameOrNull(statement, indexRegex)?.let { db.execSQL("DROP INDEX IF EXISTS $it") }
        }
        viewStatements.forEach { db.execSQL("DROP VIEW IF EXISTS ${objectName(it, viewRegex)}") }
        indexStatements.forEach { db.execSQL("DROP INDEX IF EXISTS ${objectName(it, indexRegex)}") }
    }

    private fun checkColumnDefinition(db: SQLiteDatabase, table: String, column: String, definition: String) {
        val info = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var result: Triple<String, Int, String?>? = null
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == column) {
                    result = Triple(cursor.getString(2), cursor.getInt(3), if (cursor.isNull(4)) null else cursor.getString(4))
                }
            }
            result
        } ?: throw SQLiteException("Missing schema 6 column $table.$column")
        val expectedType = definition.substringBefore(' ').uppercase()
        val expectsNotNull = definition.contains("NOT NULL")
        if (info.first.uppercase() != expectedType || (info.second == 1) != expectsNotNull) {
            throw SQLiteException("Incorrect schema 6 column $table.$column")
        }
        if (definition.contains("DEFAULT")) {
            val expected = definition.substringAfter("DEFAULT").trim().removeSurrounding("'")
            if (expected != info.third?.removeSurrounding("'")) {
                throw SQLiteException("Incorrect schema 6 column default $table.$column")
            }
        }
    }

    private fun checkObjectSql(db: SQLiteDatabase, type: String, name: String, expected: String) {
        val actual = db.rawQuery("SELECT sql FROM sqlite_master WHERE type = ? AND name = ?", arrayOf(type, name)).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) throw SQLiteException("Missing schema object $type $name")
            cursor.getString(0)
        }
        if (normalize(actual) != normalize(expected)) {
            throw SQLiteException("Incorrect schema object definition $type $name")
        }
    }

    private fun normalize(sql: String): String = sql.trim().removeSuffix(";")
        .replace(Regex("\\s+"), " ")
        .replace("IF NOT EXISTS ", "")
        .trim()

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) if (cursor.getString(1) == column) found = true
            found
        }

    private fun objectExists(db: SQLiteDatabase, type: String, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM sqlite_master WHERE type = ? AND name = ?", arrayOf(type, name)).use {
            it.moveToFirst()
        }

    private fun objectName(statement: String, regex: Regex): String =
        objectNameOrNull(statement, regex) ?: throw SQLiteException("Cannot determine schema object name")

    private fun objectNameOrNull(statement: String, regex: Regex): String? =
        regex.find(statement.trim())?.groupValues?.get(1)

    private val alterRegex = Regex("^ALTER TABLE ([A-Za-z0-9_]+) ADD COLUMN ([A-Za-z0-9_]+) (.+)$", RegexOption.DOT_MATCHES_ALL)
    private val tableRegex = Regex("^CREATE TABLE (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
    private val viewRegex = Regex("^CREATE VIEW (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
    private val indexRegex = Regex("^CREATE (?:UNIQUE )?INDEX (?:IF NOT EXISTS )?([A-Za-z0-9_]+)")
    private val triggerRegex = Regex("^CREATE TRIGGER ([A-Za-z_][A-Za-z0-9_]*)")
}
