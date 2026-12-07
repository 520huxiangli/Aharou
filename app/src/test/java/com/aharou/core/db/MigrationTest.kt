package com.aharou.core.db

import androidx.room.migration.bundle.DatabaseBundle
import androidx.room.migration.bundle.EntityBundle
import androidx.room.migration.bundle.SchemaBundle
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.aharou.feature.agent.data.local.database.AgentDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 基于 [BundledSQLiteDriver]（原生 SQLite 3.46）的真实数据库 Schema、DAO SQL 与历史全量迁移测试。
 *
 * 彻底脱离 Robolectric 与 Android 框架：在 PRoot Alpine aarch64 容器与 CI Ubuntu 上均 100% 真实运行。
 * 覆盖：
 * 1. 最新版 Schema（[AgentDatabase.SCHEMA_VERSION]）全表与索引建库，以及 `AgentMessageDao` / `ChatSessionDao`
 *    核心复杂 SQL（含 6 列 `substr(..., 1, 200000)` 分页截断、变体自连接修复、跨表孤儿级联清理）在真实 SQLite 引擎上的编译与行为断言；
 * 2. 73 → 当前版本的真实升级与 `ai_providers.customIcon` 旧记录空串回填回归；
 * 3. `app/schemas/.../` 下现存全部历史版本（56..85）逐一真实跑完 `(startVer + 1)..SCHEMA_VERSION` 迁移脚本，
 *    通过 `PRAGMA table_info` / `PRAGMA index_list` / `PRAGMA index_info` / `PRAGMA foreign_key_list` 与最新 Schema 严格对账。
 */
class MigrationTest {

    private val schemaDir: File by lazy {
        resolveProjectPath("schemas/com.aharou.feature.agent.data.local.database.AgentDatabase")
    }

    private val migrationsDir: File by lazy {
        resolveProjectPath("src/main/assets/migrations")
    }

    private val migrationsByVersion: Map<Int, Pair<String, List<String>>> by lazy {
        val files = migrationsDir.listFiles { f -> f.isFile && f.name.endsWith(".sql") }
            ?: error("找不到迁移脚本目录：${migrationsDir.absolutePath}")
        files.mapNotNull { file ->
            val ver = file.name.substringBefore('_').toIntOrNull() ?: return@mapNotNull null
            ver to (file.name to SqlScriptSplitter.split(file.readText(Charsets.UTF_8)))
        }.toMap()
    }

    private fun resolveProjectPath(appRelative: String): File {
        val candidates = listOf(
            File(appRelative),
            File("app", appRelative)
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("找不到路径 $appRelative（尝试过：${candidates.map { it.absolutePath }}）")
    }

    private fun loadDatabaseBundle(version: Int): DatabaseBundle {
        val file = File(schemaDir, "$version.json")
        assertTrue("缺少 Schema 文件：${file.absolutePath}", file.isFile)
        return file.inputStream().use { SchemaBundle.deserialize(it).database }
    }

    private fun createSchemaInConnection(conn: SQLiteConnection, bundle: DatabaseBundle) {
        for (query in bundle.buildCreateQueries()) {
            conn.execSQL(query)
        }
    }

    private fun applyMigrations(conn: SQLiteConnection, fromExclusive: Int, toInclusive: Int) {
        for (ver in (fromExclusive + 1)..toInclusive) {
            val (scriptName, statements) = migrationsByVersion[ver]
                ?: error("缺少第 $ver 号迁移脚本")
            conn.execSQL("BEGIN TRANSACTION")
            try {
                conn.execSQL(
                    "CREATE TABLE IF NOT EXISTS migration_history (" +
                        "version INTEGER PRIMARY KEY, " +
                        "script_name TEXT, " +
                        "executed_at INTEGER)"
                )
                for (sql in statements) {
                    try {
                        conn.execSQL(sql)
                    } catch (t: Throwable) {
                        throw AssertionError("执行迁移 $scriptName（v$ver）失败，语句：$sql", t)
                    }
                }
                conn.prepare(
                    "INSERT OR REPLACE INTO migration_history (version, script_name, executed_at) VALUES (?, ?, ?)"
                ).use { stmt ->
                    stmt.bindLong(1, ver.toLong())
                    stmt.bindText(2, scriptName)
                    stmt.bindLong(3, 1_700_000_000_000L + ver)
                    stmt.step()
                }
                conn.execSQL("COMMIT")
            } catch (t: Throwable) {
                runCatching { conn.execSQL("ROLLBACK") }
                throw t
            }
        }
    }

    private data class ColumnActual(
        val name: String,
        val affinity: String,
        val notNull: Boolean,
        val pkOrder: Int
    )

    private data class IndexActual(
        val name: String,
        val unique: Boolean,
        val columns: List<String>
    )

    private data class ForeignKeyActual(
        val table: String,
        val onDelete: String,
        val onUpdate: String,
        val columns: List<String>,
        val referencedColumns: List<String>
    )

    private fun sqlAffinity(declaredType: String): String {
        val upper = declaredType.uppercase()
        return when {
            "INT" in upper -> "INTEGER"
            "CHAR" in upper || "CLOB" in upper || "TEXT" in upper -> "TEXT"
            "BLOB" in upper || upper.isEmpty() -> "BLOB"
            "REAL" in upper || "FLOA" in upper || "DOUB" in upper -> "REAL"
            else -> "NUMERIC"
        }
    }

    private fun assertSchemaMatchesBundle(
        conn: SQLiteConnection,
        expected: DatabaseBundle,
        contextLabel: String
    ) {
        val actualTables = mutableSetOf<String>()
        conn.prepare(
            "SELECT name FROM sqlite_master WHERE type = 'table' " +
                "AND name NOT LIKE 'sqlite_%' " +
                "AND name NOT IN ('room_master_table', 'android_metadata', 'migration_history')"
        ).use { stmt ->
            while (stmt.step()) {
                actualTables += stmt.getText(0)
            }
        }

        val expectedEntities = expected.entities.map { entity ->
            entity as? EntityBundle ?: error("意外的 BaseEntityBundle 子类：${entity::class.java}")
        }
        val expectedTableNames = expectedEntities.map { it.tableName }.toSet()
        assertEquals("[$contextLabel] Entity 表集合不一致", expectedTableNames, actualTables)

        for (entity in expectedEntities) {
            val table = entity.tableName
            val cols = mutableMapOf<String, ColumnActual>()
            conn.prepare("PRAGMA table_info(`$table`)").use { stmt ->
                while (stmt.step()) {
                    val colName = stmt.getText(1)
                    val colType = stmt.getText(2)
                    val notNull = stmt.getLong(3) != 0L
                    val pkOrder = stmt.getLong(5).toInt()
                    cols[colName] = ColumnActual(
                        name = colName,
                        affinity = sqlAffinity(colType),
                        notNull = notNull,
                        pkOrder = pkOrder
                    )
                }
            }

            val expectedFields = entity.fields
            assertEquals(
                "[$contextLabel] 表 $table 列名集合不匹配",
                expectedFields.map { it.columnName }.toSet(),
                cols.keys
            )

            for (field in expectedFields) {
                val actual = cols.getValue(field.columnName)
                assertEquals(
                    "[$contextLabel] 表 $table.${field.columnName} affinity 不匹配",
                    field.affinity.uppercase(),
                    actual.affinity
                )
                // SQLite 中 INTEGER PRIMARY KEY 在 PRAGMA table_info 的 notnull 可能报 0（rowid 别名特性），
                // 但 Room Entity 对主键标 isNonNull=true；对单列主键允许 pkOrder > 0 视为非空。
                val effectiveNotNull = actual.notNull ||
                    (actual.pkOrder == 1 && entity.primaryKey.columnNames.size == 1 && field.columnName == entity.primaryKey.columnNames.first())
                assertEquals(
                    "[$contextLabel] 表 $table.${field.columnName} notNull 约束不匹配",
                    field.isNonNull,
                    effectiveNotNull
                )
            }

            val actualPkColumns = cols.values
                .filter { it.pkOrder > 0 }
                .sortedBy { it.pkOrder }
                .map { it.name }
            assertEquals(
                "[$contextLabel] 表 $table 主键列序不匹配",
                entity.primaryKey.columnNames,
                actualPkColumns
            )

            val actualIndices = mutableMapOf<String, IndexActual>()
            val rawIndices = mutableListOf<Triple<String, Boolean, String>>()
            conn.prepare("PRAGMA index_list(`$table`)").use { stmt ->
                while (stmt.step()) {
                    val idxName = stmt.getText(1)
                    val unique = stmt.getLong(2) != 0L
                    val origin = stmt.getText(3)
                    if (origin == "c" && !idxName.startsWith("sqlite_autoindex_")) {
                        rawIndices += Triple(idxName, unique, origin)
                    }
                }
            }
            for ((idxName, unique, _) in rawIndices) {
                val idxCols = mutableListOf<Pair<Int, String>>()
                conn.prepare("PRAGMA index_info(`$idxName`)").use { stmt ->
                    while (stmt.step()) {
                        idxCols += stmt.getLong(0).toInt() to stmt.getText(2)
                    }
                }
                actualIndices[idxName] = IndexActual(
                    name = idxName,
                    unique = unique,
                    columns = idxCols.sortedBy { it.first }.map { it.second }
                )
            }

            val expectedIndices = entity.indices.associate { idx ->
                idx.name to IndexActual(
                    name = idx.name,
                    unique = idx.isUnique,
                    columns = idx.columnNames.orEmpty()
                )
            }
            assertEquals(
                "[$contextLabel] 表 $table 索引定义不匹配",
                expectedIndices,
                actualIndices
            )

            val fkGroups = linkedMapOf<Int, MutableList<Triple<Int, ForeignKeyActual, Pair<String, String>>>>()
            conn.prepare("PRAGMA foreign_key_list(`$table`)").use { stmt ->
                while (stmt.step()) {
                    val id = stmt.getLong(0).toInt()
                    val seq = stmt.getLong(1).toInt()
                    val refTable = stmt.getText(2)
                    val fromCol = stmt.getText(3)
                    val toCol = stmt.getText(4)
                    val onUpdate = stmt.getText(5)
                    val onDelete = stmt.getText(6)
                    val base = ForeignKeyActual(refTable, onDelete, onUpdate, emptyList(), emptyList())
                    fkGroups.getOrPut(id) { mutableListOf() } += Triple(seq, base, fromCol to toCol)
                }
            }
            val actualFks = fkGroups.values.map { entries ->
                val sorted = entries.sortedBy { it.first }
                val head = sorted.first().second
                head.copy(
                    columns = sorted.map { it.third.first },
                    referencedColumns = sorted.map { it.third.second }
                )
            }.toSet()
            val expectedFks = entity.foreignKeys.map { fk ->
                ForeignKeyActual(
                    table = fk.table,
                    onDelete = fk.onDelete,
                    onUpdate = fk.onUpdate,
                    columns = fk.columns,
                    referencedColumns = fk.referencedColumns
                )
            }.toSet()
            assertEquals(
                "[$contextLabel] 表 $table 外键定义不匹配",
                expectedFks,
                actualFks
            )
        }
    }

    @Test
    fun open_current_schema_passes_All_tables_and_indices() {
        val currentBundle = loadDatabaseBundle(AgentDatabase.SCHEMA_VERSION)
        assertEquals(88, currentBundle.version)

        BundledSQLiteDriver().open(":memory:").use { conn ->
            createSchemaInConnection(conn, currentBundle)
            assertSchemaMatchesBundle(conn, currentBundle, "fresh-v${currentBundle.version}")

            // 插入真实会话、超长消息（>200,000 字符）、变体组与关联子表数据，验证核心 DAO SQL 语法与执行结果
            conn.execSQL(
                """
                INSERT INTO chat_sessions (
                  id, title, createdAt, updatedAt, workspacePath, mode, modeBeforePlan,
                  reasoningEffort, fastMode, providerId, model, totalInputTokens, totalOutputTokens,
                  lastInputTokens, isPinned, parentId, subagentType, goal, goalStatus,
                  goalTurnCount, goalStartInputTokens, goalStartOutputTokens
                ) VALUES (
                  's1', '测试会话', 1000, 2000, '/ws/demo', 'BUILD', NULL,
                  'default', 0, 'p1', 'gpt', 10, 20, 5, 0, NULL, NULL, NULL, NULL, 0, 0, 0
                )
                """.trimIndent()
            )

            val hugeContent = "A".repeat(210_500)
            val hugeToolArgs = "B".repeat(205_000)
            conn.prepare(
                """
                INSERT INTO agent_messages (
                  id, sessionId, role, content, timestamp, toolCallsJson, toolCallId, toolName, toolArgs,
                  isError, reasoning, signature, attachmentsJson, isCompacted, isContextSummary,
                  isCompactionMarker, inputTokens, outputTokens, thinkingBlocksJson, cachedInputTokens,
                  isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 'sig-full', ?, 0, 0, 0, 1, 2, ?, 0, 1, NULL, NULL, 'vg1', 0)
                """.trimIndent()
            ).use { stmt ->
                stmt.bindText(1, "m1")
                stmt.bindText(2, "s1")
                stmt.bindText(3, "USER")
                stmt.bindText(4, hugeContent)
                stmt.bindLong(5, 1500L)
                stmt.bindText(6, "[]")
                stmt.bindNull(7)
                stmt.bindNull(8)
                stmt.bindText(9, hugeToolArgs)
                stmt.bindText(10, "R".repeat(200_100))
                stmt.bindText(11, "[]")
                stmt.bindText(12, "[]")
                stmt.step()
            }

            // 1) 校验 AgentMessageDao 全部复杂查询 SQL 在 SQLite 3.46 上 0 编译/列名错误，且 20 万字符截断生效
            val projectionCols =
                "id, sessionId, role, timestamp, toolCallId, toolName, isError, signature, " +
                    "isCompacted, isContextSummary, isCompactionMarker, inputTokens, outputTokens, cachedInputTokens, " +
                    "isContextExcluded, compactedBySummaryId, error, variantGroupId, variantIndex, " +
                    "substr(content, 1, 200000) AS content, " +
                    "substr(toolCallsJson, 1, 200000) AS toolCallsJson, " +
                    "substr(toolArgs, 1, 200000) AS toolArgs, " +
                    "substr(reasoning, 1, 200000) AS reasoning, " +
                    "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, " +
                    "substr(attachmentsJson, 1, 200000) AS attachmentsJson"

            // getMessagesBySessionPaged（子查询 + 6 列 substr 截断 + 外层升序重排）
            conn.prepare(
                "SELECT * FROM (SELECT $projectionCols FROM agent_messages " +
                    "WHERE sessionId = ? ORDER BY timestamp DESC LIMIT ?) ORDER BY timestamp ASC"
            ).use { stmt ->
                stmt.bindText(1, "s1")
                stmt.bindLong(2, 50L)
                assertTrue(stmt.step())
                assertEquals("m1", stmt.getText(0))
                assertEquals("sig-full", stmt.getText(7))
                assertEquals(200_000, stmt.getText(19).length)
                assertEquals(200_000, stmt.getText(21).length)
                assertEquals(200_000, stmt.getText(22).length)
                assertFalse(stmt.step())
            }

            // getMessagesPageDescending（可空锚点条件 + 6 列 substr）
            conn.prepare(
                "SELECT $projectionCols FROM agent_messages " +
                    "WHERE sessionId = ? AND (? IS NULL OR timestamp < ?) AND (? IS NULL OR timestamp > ?) " +
                    "ORDER BY timestamp DESC LIMIT ?"
            ).use { stmt ->
                stmt.bindText(1, "s1")
                stmt.bindNull(2)
                stmt.bindNull(3)
                stmt.bindNull(4)
                stmt.bindNull(5)
                stmt.bindLong(6, 20L)
                assertTrue(stmt.step())
                assertEquals(200_000, stmt.getText(19).length)
            }

            // getHistoryRowsBySessionOnce（HistoryRow 17 列投影 + 5 列 substr）
            conn.prepare(
                "SELECT id, sessionId, role, substr(content, 1, 200000) AS content, timestamp, " +
                    "substr(toolCallsJson, 1, 200000) AS toolCallsJson, toolCallId, toolName, " +
                    "substr(attachmentsJson, 1, 200000) AS attachmentsJson, " +
                    "substr(reasoning, 1, 200000) AS reasoning, signature, " +
                    "substr(thinkingBlocksJson, 1, 200000) AS thinkingBlocksJson, inputTokens, isCompacted, " +
                    "isContextExcluded, isContextSummary, isCompactionMarker " +
                    "FROM agent_messages WHERE sessionId = ? ORDER BY timestamp ASC"
            ).use { stmt ->
                stmt.bindText(1, "s1")
                assertTrue(stmt.step())
                assertEquals(17, stmt.getColumnCount())
                assertEquals(200_000, stmt.getText(3).length)
            }

            // getPageAfter & getPageBySessionAfter（keyset 复合游标分页）
            conn.prepare(
                "SELECT $projectionCols FROM agent_messages " +
                    "WHERE timestamp > ? OR (timestamp = ? AND id > ?) ORDER BY timestamp ASC, id ASC LIMIT ?"
            ).use { stmt ->
                stmt.bindLong(1, 0L)
                stmt.bindLong(2, 0L)
                stmt.bindText(3, "")
                stmt.bindLong(4, 10L)
                assertTrue(stmt.step())
            }
            conn.prepare(
                "SELECT $projectionCols FROM agent_messages " +
                    "WHERE sessionId = ? AND (timestamp > ? OR (timestamp = ? AND id > ?)) " +
                    "ORDER BY timestamp ASC, id ASC LIMIT ?"
            ).use { stmt ->
                stmt.bindText(1, "s1")
                stmt.bindLong(2, 0L)
                stmt.bindLong(3, 0L)
                stmt.bindText(4, "")
                stmt.bindLong(5, 10L)
                assertTrue(stmt.step())
            }

            // repairSingletonVariantGroups（单版本变体组自连接子查询修复 isContextExcluded = 0）
            conn.prepare(
                """
                UPDATE agent_messages SET isContextExcluded = 0
                WHERE isContextExcluded = 1 AND sessionId = ? AND variantGroupId IS NOT NULL
                  AND variantGroupId IN (
                      SELECT variantGroupId FROM agent_messages
                      WHERE sessionId = ? AND variantGroupId IS NOT NULL
                      GROUP BY variantGroupId HAVING COUNT(DISTINCT variantIndex) = 1
                  )
                """.trimIndent()
            ).use { stmt ->
                stmt.bindText(1, "s1")
                stmt.bindText(2, "s1")
                stmt.step()
            }
            conn.prepare("SELECT isContextExcluded FROM agent_messages WHERE id = 'm1'").use { stmt ->
                assertTrue(stmt.step())
                assertEquals("单版本变体组的 isContextExcluded 应被修复为 0", 0L, stmt.getLong(0))
            }

            // searchInWorkspace（跨表 JOIN + ESCAPE '!' + substr 截断）与 sessionStorageUsage（CAST BLOB 字节聚合）
            conn.prepare(
                """
                SELECT m.id AS messageId, m.sessionId AS sessionId, s.title AS sessionTitle,
                       m.role AS role, substr(m.content, 1, 200000) AS content, m.timestamp AS timestamp
                FROM agent_messages m
                JOIN chat_sessions s ON s.id = m.sessionId
                WHERE s.workspacePath = ?
                  AND m.isCompacted = 0 AND m.isContextSummary = 0 AND m.isCompactionMarker = 0
                  AND m.role IN ('USER', 'ASSISTANT')
                  AND m.content LIKE '%' || ? || '%' ESCAPE '!'
                ORDER BY m.timestamp DESC LIMIT ?
                """.trimIndent()
            ).use { stmt ->
                stmt.bindText(1, "/ws/demo")
                stmt.bindText(2, "AAA")
                stmt.bindLong(3, 10L)
                assertTrue(stmt.step())
                assertEquals(200_000, stmt.getText(4).length)
            }

            conn.prepare(
                """
                SELECT m.sessionId AS sessionId, s.title AS title, COUNT(*) AS messageCount,
                       SUM(
                           LENGTH(CAST(m.content AS BLOB))
                           + LENGTH(CAST(IFNULL(m.toolCallsJson, '') AS BLOB))
                           + LENGTH(CAST(IFNULL(m.toolArgs, '') AS BLOB))
                           + LENGTH(CAST(IFNULL(m.reasoning, '') AS BLOB))
                           + LENGTH(CAST(IFNULL(m.thinkingBlocksJson, '') AS BLOB))
                           + LENGTH(CAST(IFNULL(m.attachmentsJson, '') AS BLOB))
                       ) AS bytes
                FROM agent_messages m
                LEFT JOIN chat_sessions s ON s.id = m.sessionId
                GROUP BY m.sessionId ORDER BY bytes DESC LIMIT ?
                """.trimIndent()
            ).use { stmt ->
                stmt.bindLong(1, 5L)
                assertTrue(stmt.step())
                assertTrue(stmt.getLong(3) > 600_000L)
            }

            // 2) 校验 ChatSessionDao 跨表级联删除与孤儿清理（context_operations / pending_user_questions）
            conn.execSQL(
                """
                INSERT INTO context_operations (
                  id, sessionId, createdAt, kind, summaryMessageId, markerMessageId,
                  removedMessageIds, snapshotJson, snapshotBytes, revoked, revokedAt
                ) VALUES
                  ('op-live', 's1', 1000, 'COMPACT', NULL, NULL, '[]', '{"snap":1}', 10, 1, 1200),
                  ('op-orphan', 's-deleted', 1000, 'COMPACT', NULL, NULL, '[]', '{"snap":2}', 10, 0, NULL)
                """.trimIndent()
            )
            conn.execSQL(
                """
                INSERT INTO pending_user_questions (
                  id, sessionId, questionsJson, status, createdAt, updatedAt, answeredAt, answerJson, resolveReason
                ) VALUES
                  ('q-live', 's1', '[]', 'PENDING', 1000, 1000, NULL, NULL, NULL),
                  ('q-orphan', 's-deleted', '[]', 'PENDING', 1000, 1000, NULL, NULL, NULL)
                """.trimIndent()
            )

            conn.execSQL("UPDATE context_operations SET snapshotJson = NULL WHERE revoked = 1 AND snapshotJson IS NOT NULL")
            conn.prepare("SELECT snapshotJson FROM context_operations WHERE id = 'op-live'").use { stmt ->
                assertTrue(stmt.step())
                assertTrue(stmt.isNull(0))
            }

            conn.prepare(
                "DELETE FROM context_operations " +
                    "WHERE (revoked = 1 AND COALESCE(revokedAt, createdAt) < ?) " +
                    "OR sessionId NOT IN (SELECT id FROM chat_sessions)"
            ).use { stmt ->
                stmt.bindLong(1, 900L) // op-live revokedAt=1200 不超期；op-orphan 因孤儿被删
                stmt.step()
            }
            conn.execSQL("DELETE FROM pending_user_questions WHERE sessionId NOT IN (SELECT id FROM chat_sessions)")

            conn.prepare("SELECT COUNT(*) FROM context_operations WHERE id = 'op-orphan'").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(0L, stmt.getLong(0))
            }
            conn.prepare("SELECT COUNT(*) FROM pending_user_questions WHERE id = 'q-orphan'").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(0L, stmt.getLong(0))
            }

            // 按会话显式级联删除
            conn.prepare("DELETE FROM context_operations WHERE sessionId IN (?)").use { stmt ->
                stmt.bindText(1, "s1")
                stmt.step()
            }
            conn.prepare("DELETE FROM pending_user_questions WHERE sessionId IN (?)").use { stmt ->
                stmt.bindText(1, "s1")
                stmt.step()
            }
            conn.prepare("SELECT COUNT(*) FROM context_operations").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(0L, stmt.getLong(0))
            }
            conn.prepare("SELECT COUNT(*) FROM pending_user_questions").use { stmt ->
                assertTrue(stmt.step())
                assertEquals(0L, stmt.getLong(0))
            }
        }
    }

    /**
     * 回归：v2.39.0 的 74 号迁移用 `ADD COLUMN customIcon TEXT` 建了可空列，而 Entity 是非空 String，
     * 75 号迁移重建表并把 NULL 补成空串。本用例在真 SQLite 上跑完 73 → 88 全部真实 SQL 并核对数据与表结构。
     */
    @Test
    fun migrate_73_to_current_fills_provider_custom_icon() {
        val bundle73 = loadDatabaseBundle(73)
        val currentBundle = loadDatabaseBundle(AgentDatabase.SCHEMA_VERSION)

        BundledSQLiteDriver().open(":memory:").use { conn ->
            createSchemaInConnection(conn, bundle73)
            conn.execSQL(
                """
                INSERT INTO `ai_providers` (
                  `id`, `name`, `type`, `apiKey`, `multiKeyEnabled`, `apiKeys`, `keyRotationStrategy`,
                  `keyFailoverThreshold`, `keyCooldownMinutes`, `keySwitchStatusCodes`, `baseUrl`,
                  `defaultModel`, `models`, `selectedModel`, `isEnabled`, `useFullUrl`, `useResponseApi`,
                  `anthropicCacheBreakpoints`, `openaiChatCacheKey`, `balanceScriptPath`,
                  `balanceRefreshInterval`, `customHeaders`, `sortOrder`, `proxyEnabled`, `proxyType`,
                  `proxyHost`, `proxyPort`, `proxyUsername`, `proxyPassword`, `scriptParams`
                ) VALUES (
                  'p1', 'old', 'OPENAI', 'k', 0, '', 'SEQUENTIAL', 2, 5, '', 'https://example.com',
                  'm', 'm', 'm', 1, 0, 0, 1, 0, '', 5, '', 0, 0, 'HTTP', '', 0, '', '', ''
                )
                """.trimIndent()
            )

            applyMigrations(conn, 73, AgentDatabase.SCHEMA_VERSION)

            conn.prepare("SELECT `customIcon`, `maxConcurrentRequests`, `useResponseWebSocket` FROM `ai_providers` WHERE `id` = 'p1'").use { stmt ->
                assertTrue("升级后旧供应商记录应保留", stmt.step())
                assertEquals("旧行的 customIcon 应补成空串", "", stmt.getText(0))
                assertEquals("86 号迁移默认并发数应为 0", 0L, stmt.getLong(1))
                assertEquals("87 号迁移默认 WebSocket 开关应为 0", 0L, stmt.getLong(2))
            }

            assertSchemaMatchesBundle(conn, currentBundle, "73->${AgentDatabase.SCHEMA_VERSION}")
        }
    }

    /**
     * 遍历 `app/schemas/.../` 下现存的全部历史 Schema 快照（56..85 共 25 个历史版本），
     * 对每一个起始版本在真实 SQLite 3.46 中建表 → 依次执行 `(startVer + 1)..88` 全部迁移脚本 →
     * 严格对齐 `88.json` 的全部 Entity 表、字段类型/非空约束、主键列序、索引及外键。
     */
    @Test
    fun migrate_all_historical_schemas_to_current() {
        val targetVersion = AgentDatabase.SCHEMA_VERSION
        val currentBundle = loadDatabaseBundle(targetVersion)

        val historicalVersions = (schemaDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
            .mapNotNull { it.name.removeSuffix(".json").toIntOrNull() }
            .filter { it < targetVersion }
            .sorted()

        assertTrue(
            "历史 Schema 数量异常（预期至少 25 个，实际 ${historicalVersions.size}：$historicalVersions）",
            historicalVersions.size >= 25
        )
        assertEquals("最早历史 Schema 应为 56", 56, historicalVersions.first())

        for (startVer in historicalVersions) {
            val startBundle = loadDatabaseBundle(startVer)
            BundledSQLiteDriver().open(":memory:").use { conn ->
                createSchemaInConnection(conn, startBundle)
                applyMigrations(conn, startVer, targetVersion)
                assertSchemaMatchesBundle(conn, currentBundle, "v$startVer->v$targetVersion")
            }
        }
    }
}
