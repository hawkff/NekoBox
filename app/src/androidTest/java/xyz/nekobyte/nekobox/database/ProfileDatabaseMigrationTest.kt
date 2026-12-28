package xyz.nekobyte.nekobox.database

import android.content.ContentValues
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.nekobyte.nekobox.fmt.KryoConverters
import xyz.nekobyte.nekobox.fmt.trojan.TrojanBean

/**
 * Instrumented test proving the ProfileDatabase 8 -> 9 migration PRESERVES user data
 * (it migrates the DB, it does NOT drop-and-recreate it).
 *
 * It guards against a past data loss bug: the DB was declared version = 9 with no 8 -> 9
 * migration and a blanket fallbackToDestructiveMigration(), so an upgrade from a v8 device
 * silently wiped all saved proxy configs/groups/rules.
 *
 * MigrationTestHelper operates on its own throwaway test database (TEST_DB), so this test never
 * touches a real device's profiles.db and is safe to run on a physical device.
 */
@RunWith(AndroidJUnit4::class)
class ProfileDatabaseMigrationTest {

    companion object {
        private const val TEST_DB = "migration-test-profiles"
    }

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        ProfileDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate8To9_preservesExistingRows() {
        // Create the DB at version 8 and insert a representative proxy entity.
        helper.createDatabase(TEST_DB, 8).use { db ->
            val values = ContentValues().apply {
                put("id", 1L)
                put("groupId", 1L)
                put("type", 0)
                put("userOrder", 0L)
                put("tx", 0L)
                put("rx", 0L)
                put("status", 0)
                put("ping", 0)
                put("uuid", "test-uuid-8to9")
            }
            db.insert("proxy_entities", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE, values)
        }

        // Run the auto-migration to version 9 (validateDroppedTables = true catches recreation).
        helper.runMigrationsAndValidate(TEST_DB, 9, true).use { db ->
            // The pre-existing row must survive (DB migrated, not recreated).
            db.query("SELECT id, uuid FROM proxy_entities").use { cursor ->
                assertEquals("row count after 8->9 migration", 1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(cursor.getColumnIndexOrThrow("id")))
                assertEquals("test-uuid-8to9", cursor.getString(cursor.getColumnIndexOrThrow("uuid")))
            }

            // The two columns added in v9 must now exist and be writable as NULL.
            db.query("SELECT masterDnsVpnBean, awgBean FROM proxy_entities WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue("masterDnsVpnBean is nullable", cursor.isNull(0))
                assertTrue("awgBean is nullable", cursor.isNull(1))
            }
        }
    }

    @Test
    fun migrate9To10_preservesExistingRows() {
        // Create the DB at version 9 and insert a representative proxy entity.
        helper.createDatabase(TEST_DB, 9).use { db ->
            val values = ContentValues().apply {
                put("id", 1L)
                put("groupId", 1L)
                put("type", 0)
                put("userOrder", 0L)
                put("tx", 0L)
                put("rx", 0L)
                put("status", 0)
                put("ping", 0)
                put("uuid", "test-uuid-9to10")
            }
            db.insert("proxy_entities", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE, values)
        }

        // Run the auto-migration to version 10 (validateDroppedTables = true catches recreation).
        helper.runMigrationsAndValidate(TEST_DB, 10, true).use { db ->
            db.query("SELECT id, uuid FROM proxy_entities").use { cursor ->
                assertEquals("row count after 9->10 migration", 1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(1L, cursor.getLong(cursor.getColumnIndexOrThrow("id")))
                assertEquals("test-uuid-9to10", cursor.getString(cursor.getColumnIndexOrThrow("uuid")))
            }

            // The column added in v10 must now exist and be writable as NULL.
            db.query("SELECT olcrtcBean FROM proxy_entities WHERE id = 1").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertTrue("olcrtcBean is nullable", cursor.isNull(0))
            }
        }
    }

    @Test
    fun migrate13To14_preservesGroupsAndDefaultsAutoSelectOff() {
        helper.createDatabase(TEST_DB, 13).use { db ->
            // `order` is an SQL keyword, so ContentValues cannot be used for this table.
            db.execSQL(
                "INSERT INTO proxy_groups (id, userOrder, ungrouped, name, type, `order`, isSelector, frontProxy, landingProxy) " +
                    "VALUES (5, 1, 0, 'selector group', 0, 0, 1, -1, -1)",
            )
        }

        helper.runMigrationsAndValidate(TEST_DB, 14, true).use { db ->
            db.query("SELECT id, name, isSelector, autoSelect FROM proxy_groups").use { cursor ->
                assertEquals("row count after 13->14 migration", 1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(5L, cursor.getLong(cursor.getColumnIndexOrThrow("id")))
                assertEquals("selector group", cursor.getString(cursor.getColumnIndexOrThrow("name")))
                assertEquals(1, cursor.getInt(cursor.getColumnIndexOrThrow("isSelector")))
                assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow("autoSelect")))
            }
        }
    }

    @Test
    fun migrate16To17_preservesProfilesAndStartsTheirClearCountAtZero() {
        helper.createDatabase(TEST_DB, 16).use { db ->
            db.execSQL(
                "INSERT INTO proxy_entities (id, groupId, type, userOrder, tx, rx, lifetimeRx, lifetimeTx, status, ping, uuid) " +
                    "VALUES (7, 1, 0, 3, 200, 100, 5000, 6000, 1, 42, 'test-uuid-16to17')",
            )
        }

        helper.runMigrationsAndValidate(TEST_DB, 17, true).use { db ->
            db.query("SELECT id, userOrder, tx, rx, lifetimeRx, lifetimeTx, status, ping, uuid, trafficResets FROM proxy_entities").use { cursor ->
                assertEquals("row count after 16->17 migration", 1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(listOf(7L, 3L, 200L, 100L, 5000L, 6000L, 1L, 42L), (0..7).map { cursor.getLong(it) })
                assertEquals("test-uuid-16to17", cursor.getString(8))
                assertEquals(0L, cursor.getLong(9))
            }
        }
    }

    @Test
    fun migrate17To18_keepsEveryStoredByteAndTheAppReadsTheOldProfiles() {
        // KryoFormatCompatTest's frozen SOCKS profile.
        val socks = "020000003139322e302e322e31b03804000002000000757365f2706173f30101000000676f6c64656e2d736f636bf38181"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        helper.createDatabase(TEST_DB, 17).use { db ->
            db.execSQL(
                "INSERT INTO proxy_groups (id, userOrder, ungrouped, name, type, `order`, isSelector, frontProxy, landingProxy, autoSelect) " +
                    "VALUES (1, 1, 1, 'kept group', 0, 0, 0, -1, -1, 0)",
            )
            db.execSQL(
                "INSERT INTO proxy_entities (id, groupId, type, userOrder, tx, rx, lifetimeRx, lifetimeTx, trafficResets, status, ping, uuid, error, socksBean) " +
                    "VALUES (3, 1, 0, 2, 10, 20, 30, 40, 5, 1, 42, 'test-uuid-17to18', 'kept result', ?)",
                arrayOf<Any>(socks),
            )
        }

        helper.runMigrationsAndValidate(TEST_DB, 18, true).use { db ->
            db.query("SELECT id, groupId, type, userOrder, tx, rx, lifetimeRx, lifetimeTx, trafficResets, status, ping, uuid, error, socksBean, tailcatBean FROM proxy_entities").use { cursor ->
                assertEquals("row count after 17->18 migration", 1, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(listOf(3L, 1L, 0L, 2L, 10L, 20L, 30L, 40L, 5L, 1L, 42L), (0..10).map { cursor.getLong(it) })
                assertEquals("test-uuid-17to18", cursor.getString(11))
                assertEquals("kept result", cursor.getString(12))
                assertArrayEquals(socks, cursor.getBlob(13))
                assertTrue("tailcatBean is nullable", cursor.isNull(14))
            }
        }

        // The app's own database class opens the migrated file and reads the profile as it was stored.
        val database = Room.databaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, ProfileDatabase::class.java, TEST_DB)
            .allowMainThreadQueries().build()
        try {
            val profile = database.proxyDao().getById(3)!!
            assertEquals("golden-socks", profile.displayName())
            assertEquals(ProxyEntity.TYPE_SOCKS, profile.type)
            assertArrayEquals(socks, KryoConverters.serialize(profile.requireBean()))
            assertEquals("kept group", database.groupDao().getById(1)!!.name)
        } finally {
            database.close()
        }
    }

    @Test
    fun migrate18To19_preservesGroupsAndLeavesSelectionPolicyUnset() {
        val subscription = KryoConverters.serialize(
            SubscriptionBean().apply {
                initializeDefaultValues()
                link = "https://subscription.example/profiles"
            },
        )
        helper.createDatabase(TEST_DB, 18).use { db ->
            db.execSQL(
                "INSERT INTO proxy_groups (id, userOrder, ungrouped, name, type, `order`, isSelector, frontProxy, landingProxy, autoSelect, subscription) " +
                    "VALUES (4, 1, 1, NULL, 0, 0, 0, -1, -1, 0, NULL), (9, 2, 0, 'Work', 1, 2, 1, 6, 8, 1, ?)",
                arrayOf<Any>(subscription),
            )
        }
        helper.runMigrationsAndValidate(TEST_DB, 19, true).use { db ->
            db.query("SELECT id, userOrder, ungrouped, type, `order`, isSelector, frontProxy, landingProxy, autoSelect, name, subscription, selectionPolicy FROM proxy_groups ORDER BY id").use { cursor ->
                assertEquals(2, cursor.count)
                assertTrue(cursor.moveToFirst())
                assertEquals(listOf(4L, 1L, 1L, 0L, 0L, 0L, -1L, -1L, 0L), (0..8).map { cursor.getLong(it) })
                assertTrue(cursor.isNull(9) && cursor.isNull(10) && cursor.isNull(11))
                assertTrue(cursor.moveToNext())
                assertEquals(listOf(9L, 2L, 0L, 1L, 2L, 1L, 6L, 8L, 1L), (0..8).map { cursor.getLong(it) })
                assertEquals("Work", cursor.getString(9))
                assertArrayEquals(subscription, cursor.getBlob(10))
                assertTrue(cursor.isNull(11))
            }
        }
    }

    @Test
    fun migrate19To20_guardsNewProfileFieldsWithoutRewritingCredentials() {
        val bean = TrojanBean().apply {
            initializeDefaultValues()
            password = "example-password"
        }
        val payload = KryoConverters.serialize(bean)
        val policy = """{"backups":[],"countries":["DE"],"balance":false}"""
        helper.createDatabase(TEST_DB, 19).use { db ->
            db.execSQL(
                "INSERT INTO proxy_groups (id, userOrder, ungrouped, type, `order`, isSelector, frontProxy, landingProxy, autoSelect, selectionPolicy) " +
                    "VALUES (9, 1, 0, 0, 0, 1, -1, -1, 1, ?)",
                arrayOf<Any>(policy),
            )
            db.execSQL(
                "INSERT INTO proxy_entities (id, groupId, type, userOrder, tx, rx, status, ping, uuid, trojanBean) " +
                    "VALUES (4, 9, ?, 1, 0, 0, 0, 0, 'test-uuid-19to20', ?)",
                arrayOf<Any>(ProxyEntity.TYPE_TROJAN, payload),
            )
        }
        helper.runMigrationsAndValidate(TEST_DB, 20, true).use { db ->
            assertEquals(20, db.version)
            db.query("SELECT trojanBean, selectionPolicy FROM proxy_entities p JOIN proxy_groups g ON p.groupId = g.id WHERE p.id = 4").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertArrayEquals(payload, cursor.getBlob(0))
                assertEquals(bean.password, KryoConverters.trojanDeserialize(cursor.getBlob(0))!!.password)
                assertEquals(policy, cursor.getString(1))
            }
        }
    }

    @Test
    fun migrate17To18_keepsAnArchiveStoredUnderTailcatsTypeId() {
        // Before schema 18, type 29 was unknown: the app could keep such a row only as archive bytes.
        val payload = byteArrayOf(9, 0, -1, 42, 7)
        helper.createDatabase(TEST_DB, 17).use { db ->
            db.execSQL(
                "INSERT INTO proxy_entities (id, groupId, type, userOrder, tx, rx, status, ping, uuid, archivedData) " +
                    "VALUES (4, 1, 29, 1, 0, 0, 0, 0, '', ?)",
                arrayOf<Any>(payload),
            )
        }
        helper.runMigrationsAndValidate(TEST_DB, 18, true).use { db ->
            db.query("SELECT archivedData, tailcatBean FROM proxy_entities WHERE id = 4").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertArrayEquals(payload, cursor.getBlob(0))
                assertTrue(cursor.isNull(1))
            }
        }
        val database = Room.databaseBuilder(InstrumentationRegistry.getInstrumentation().targetContext, ProfileDatabase::class.java, TEST_DB)
            .allowMainThreadQueries().build()
        try {
            val profile = database.proxyDao().getById(4)!!
            val archive = profile.requireBean() as xyz.nekobyte.nekobox.fmt.ArchivedBean
            assertEquals(ProxyEntity.TYPE_TAILCAT, archive.originalType)
            assertArrayEquals(payload, KryoConverters.serialize(archive))
            assertTrue(!profile.canBuild())
        } finally {
            database.close()
        }
    }
}
