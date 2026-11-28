package com.taostudio.tapaccounting.data.local

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * 用 JVM SQLite 执行 v45 -> v46 的归属回填 SQL，再和 Room 导出的 46.json 逐列比对。
 *
 * 不依赖 `MigrationTestHelper`，因此可在 `:app:testDebugUnitTest` 直接拦住 SQL 少列/类型错。
 */
class BillOwnerMigration45To46Test {

    private val localId = "11111111-1111-4111-8111-111111111111"
    private val remoteId1 = "22222222-2222-4222-8222-222222222222"
    private val remoteId2 = "33333333-3333-4333-8333-333333333333"

    @Test
    fun migrationBackfillsOwnerSnapshotOnlyForExternalMembers() {
        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            createV45Tables(connection)
            insertV45Data(connection)
            connection.createStatement().use { statement ->
                BILL_OWNER_MIGRATION_45_46_SQL.forEach { statement.execute(it) }
            }

            assertNull(ownerOf(connection, 1).first)
            assertNull(ownerOf(connection, 1).second)
            assertNull(ownerOf(connection, 2).first)
            assertNull(ownerOf(connection, 2).second)

            assertEquals(remoteId1, ownerOf(connection, 3).first)
            assertEquals("老婆", ownerOf(connection, 3).second)

            assertEquals(remoteId2, ownerOf(connection, 4).first)
            assertEquals("成员3", ownerOf(connection, 4).second)

            // 旧成员：非空昵称或创建者视为已加入；空昵称的旧邀请保持待加入。
            assertEquals(1L, joinedAtOf(connection, localId))
            assertEquals(1L, joinedAtOf(connection, remoteId1))
            assertNull(joinedAtOf(connection, remoteId2))
            assertNull(profileIdOf(connection, remoteId1))
        }
    }

    @Test
    fun migrationColumnsMatchRoomSchema46() {
        val schemaFile = File(
            "schemas/com.taostudio.tapaccounting.data.local.AppDatabase/46.json"
        )
        assertTrue("找不到 Room 导出的 46.json：${schemaFile.absolutePath}", schemaFile.isFile)
        val entities = JSONObject(schemaFile.readText())
            .getJSONObject("database")
            .getJSONArray("entities")
        val entitiesByTable = buildMap {
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                put(entity.getString("tableName"), entity)
            }
        }

        Class.forName("org.sqlite.JDBC")
        DriverManager.getConnection("jdbc:sqlite::memory:").use { connection ->
            createV45Tables(connection)
            connection.createStatement().use { statement ->
                BILL_OWNER_MIGRATION_45_46_SQL.forEach { statement.execute(it) }
            }

            val bills = entitiesByTable.getValue("bills")
            assertColumn(connection, bills, "ownerTag", "TEXT")
            assertColumn(connection, bills, "ownerName", "TEXT")

            val members = entitiesByTable.getValue("shared_member")
            assertColumn(connection, members, "profileId", "TEXT")
            assertColumn(connection, members, "joinedAt", "INTEGER")
        }
    }

    private fun assertColumn(
        connection: Connection,
        entity: JSONObject,
        columnName: String,
        affinity: String
    ) {
        val fields = entity.getJSONArray("fields")
        var schemaField: JSONObject? = null
        for (index in 0 until fields.length()) {
            val field = fields.getJSONObject(index)
            if (field.getString("columnName") == columnName) schemaField = field
        }
        val expected = requireNotNull(schemaField) { "46.json 缺少列 $columnName" }
        assertEquals(affinity, expected.getString("affinity").uppercase())
        assertFalse(expected.optBoolean("notNull", false))

        var actualType: String? = null
        var actualNotNull = true
        connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(`${entity.getString("tableName")}`)").use { cursor ->
                while (cursor.next()) {
                    if (cursor.getString("name") == columnName) {
                        actualType = cursor.getString("type").orEmpty().uppercase()
                        actualNotNull = cursor.getInt("notnull") != 0
                    }
                }
            }
        }
        assertEquals(affinity, actualType)
        assertFalse(actualNotNull)
    }

    private fun createV45Tables(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute(
                "CREATE TABLE `bills` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`bookName` TEXT NOT NULL, " +
                    "`memberId` TEXT, " +
                    "`isShared` INTEGER NOT NULL DEFAULT 0)"
            )
            statement.execute(
                "CREATE TABLE `books` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL)"
            )
            statement.execute(
                "CREATE TABLE `shared_ledger` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`bookId` INTEGER NOT NULL, " +
                    "`localMemberId` TEXT NOT NULL)"
            )
            statement.execute(
                "CREATE TABLE `shared_member` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`ledgerId` INTEGER NOT NULL, " +
                    "`memberId` TEXT NOT NULL, " +
                    "`displayName` TEXT NOT NULL, " +
                    "`joinOrder` INTEGER NOT NULL, " +
                    "`isLocal` INTEGER NOT NULL)"
            )
        }
    }

    private fun insertV45Data(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute("INSERT INTO `books` (id, name) VALUES (1, '家庭')")
            statement.execute(
                "INSERT INTO `shared_ledger` (id, bookId, localMemberId) VALUES (1, 1, '$localId')"
            )
            statement.execute(
                "INSERT INTO `shared_member` (id, ledgerId, memberId, displayName, joinOrder, isLocal) " +
                    "VALUES (1, 1, '$localId', '我', 1, 1)"
            )
            statement.execute(
                "INSERT INTO `shared_member` (id, ledgerId, memberId, displayName, joinOrder, isLocal) " +
                    "VALUES (2, 1, '$remoteId1', '老婆', 2, 0)"
            )
            statement.execute(
                "INSERT INTO `shared_member` (id, ledgerId, memberId, displayName, joinOrder, isLocal) " +
                    "VALUES (3, 1, '$remoteId2', '', 3, 0)"
            )

            statement.execute(
                "INSERT INTO `bills` (id, bookName, memberId, isShared) VALUES (1, '家庭', NULL, 0)"
            )
            statement.execute(
                "INSERT INTO `bills` (id, bookName, memberId, isShared) VALUES (2, '家庭', '$localId', 1)"
            )
            statement.execute(
                "INSERT INTO `bills` (id, bookName, memberId, isShared) VALUES (3, '家庭', '$remoteId1', 1)"
            )
            statement.execute(
                "INSERT INTO `bills` (id, bookName, memberId, isShared) VALUES (4, '家庭', '$remoteId2', 1)"
            )
        }
    }

    private fun ownerOf(connection: Connection, billId: Long): Pair<String?, String?> {
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT ownerTag, ownerName FROM bills WHERE id = $billId"
            ).use { cursor ->
                cursor.next()
                return cursor.getString("ownerTag") to cursor.getString("ownerName")
            }
        }
    }

    private fun joinedAtOf(connection: Connection, memberId: String): Long? {
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT joinedAt FROM shared_member WHERE memberId = '$memberId'"
            ).use { cursor ->
                cursor.next()
                if (cursor.getObject("joinedAt") == null) return null
                return cursor.getLong("joinedAt")
            }
        }
    }

    private fun profileIdOf(connection: Connection, memberId: String): String? {
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT profileId FROM shared_member WHERE memberId = '$memberId'"
            ).use { cursor ->
                cursor.next()
                return cursor.getString("profileId")
            }
        }
    }
}
