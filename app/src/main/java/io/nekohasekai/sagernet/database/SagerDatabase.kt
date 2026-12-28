package io.nekohasekai.sagernet.database

import android.os.Process
import android.util.Log
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.database.preference.SettingEntry
import io.nekohasekai.sagernet.utils.PlatformNotifications
import java.io.File
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch

@Database(
    entities = [
        ProxyGroup::class, ProxyEntity::class, RouteProfileEntity::class, RouteRuleEntity::class,
        SettingEntry::class, MarkerEntity::class, IpListEntity::class, IpListEntryEntity::class, IpScanEntity::class,
    ],
    version = 26,
    autoMigrations = [
        AutoMigration(from = 8, to = 9),
        AutoMigration(from = 12, to = 13),
        AutoMigration(from = 13, to = 14),
        AutoMigration(from = 14, to = 15),
        // groups.sort_method / sort_descending (6906912f), route_rules.tls_fragment* / tls_record_fragment (a6d042c2)
        AutoMigration(from = 15, to = 16),
        // route_rules.disabled (23b5bfcb), route_profiles.dns_json / custom_dns (67261f7d)
        AutoMigration(from = 16, to = 17),
    ]
)
@TypeConverters(value = [SubscriptionOptions.Converter::class, SubUserInfo.Converter::class])
abstract class SagerDatabase : RoomDatabase() {

    companion object {

        private const val TAG = "SagerDatabase"

        /** The settings database of v11 and older; its rows are not carried over. */
        private const val LEGACY_SETTINGS_DB = "configuration.db"

        /** 9 -> 10: the profile table is rebuilt around (type, outboundJson); groups, rules and settings are untouched. */
        val MIGRATION_9_10: Migration = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `proxy_entities`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `proxy_entities` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`groupId` INTEGER NOT NULL, `type` TEXT NOT NULL, `outboundJson` TEXT NOT NULL, " +
                        "`userOrder` INTEGER NOT NULL, `tx` INTEGER NOT NULL, `rx` INTEGER NOT NULL, " +
                        "`status` INTEGER NOT NULL, `ping` INTEGER NOT NULL, `uuid` TEXT NOT NULL, `error` TEXT, " +
                        "`speedTestMode` TEXT NOT NULL DEFAULT '', " +
                        "`speedTestDownloadBitsPerSecond` INTEGER NOT NULL DEFAULT 0, " +
                        "`speedTestUploadBitsPerSecond` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `groupId` ON `proxy_entities` (`groupId`)")
            }
        }

        /** 10 -> 11: the flat `rules` table gives way to the desktop's route profiles, seeded with the Default one. */
        val MIGRATION_10_11: Migration = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `rules`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `route_profiles` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL DEFAULT '', `default_outbound_id` INTEGER NOT NULL DEFAULT -1, " +
                        "`is_remote` INTEGER NOT NULL DEFAULT 0, `remote_url` TEXT NOT NULL DEFAULT '', " +
                        "`auto_update` INTEGER NOT NULL DEFAULT 0, `remote_last_update` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `route_rules` (`route_profile_id` INTEGER NOT NULL, " +
                        "`rule_order` INTEGER NOT NULL, `name` TEXT NOT NULL DEFAULT '', `type` INTEGER NOT NULL DEFAULT 0, " +
                        "`ip_version` TEXT NOT NULL DEFAULT '', `network` TEXT NOT NULL DEFAULT '', " +
                        "`protocol` TEXT NOT NULL DEFAULT '', `inbound_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`domain_json` TEXT NOT NULL DEFAULT '[]', `domain_suffix_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`domain_keyword_json` TEXT NOT NULL DEFAULT '[]', `domain_regex_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`source_ip_cidr_json` TEXT NOT NULL DEFAULT '[]', `source_ip_is_private` INTEGER NOT NULL DEFAULT 0, " +
                        "`ip_cidr_json` TEXT NOT NULL DEFAULT '[]', `ip_is_private` INTEGER NOT NULL DEFAULT 0, " +
                        "`source_port_json` TEXT NOT NULL DEFAULT '[]', `source_port_range_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`port_json` TEXT NOT NULL DEFAULT '[]', `port_range_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`process_name_json` TEXT NOT NULL DEFAULT '[]', `process_path_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`process_path_regex_json` TEXT NOT NULL DEFAULT '[]', `package_name_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`rule_set_json` TEXT NOT NULL DEFAULT '[]', `invert` INTEGER NOT NULL DEFAULT 0, " +
                        "`outbound_id` INTEGER NOT NULL DEFAULT -2, `action` TEXT NOT NULL DEFAULT 'route', " +
                        "`reject_method` TEXT NOT NULL DEFAULT '', `no_drop` INTEGER NOT NULL DEFAULT 0, " +
                        "`override_address` TEXT NOT NULL DEFAULT '', `override_port` TEXT NOT NULL DEFAULT '', " +
                        "`sniffers_json` TEXT NOT NULL DEFAULT '[]', `sniff_override_dest` INTEGER NOT NULL DEFAULT 0, " +
                        "`strategy` TEXT NOT NULL DEFAULT '', `wifi_ssid_json` TEXT NOT NULL DEFAULT '[]', " +
                        "`wifi_bssid_json` TEXT NOT NULL DEFAULT '[]', `tls_spoof` TEXT NOT NULL DEFAULT '', " +
                        "`tls_spoof_method` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`route_profile_id`, `rule_order`), " +
                        "FOREIGN KEY(`route_profile_id`) REFERENCES `route_profiles`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL(
                    "INSERT INTO `route_profiles` (`id`, `name`, `default_outbound_id`) VALUES (1, 'Default', -1)"
                )
                db.execSQL(
                    "INSERT INTO `route_rules` (`route_profile_id`, `rule_order`, `name`, `protocol`, `action`) " +
                        "VALUES (1, 0, 'Route DNS', 'dns', 'hijack-dns')"
                )
            }
        }

        /**
         * 11 -> 12: the desktop's `groups` / `profiles` tables replace `proxy_groups` / `proxy_entities` (no data is
         * carried over), `settings` moves in from configuration.db, `markers` is added and `route_profiles` gains the
         * desktop's raw and endpoint columns. The Default group is created as on a fresh install.
         */
        val MIGRATION_11_12: Migration = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `proxy_entities`")
                db.execSQL("DROP TABLE IF EXISTS `proxy_groups`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `groups` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`archive` INTEGER NOT NULL DEFAULT 0, `skip_auto_update` INTEGER NOT NULL DEFAULT 0, " +
                        "`name` TEXT NOT NULL DEFAULT '', `url` TEXT NOT NULL DEFAULT '', `info` TEXT NOT NULL DEFAULT '', " +
                        "`sub_last_update` INTEGER NOT NULL DEFAULT 0, `front_proxy_id` INTEGER NOT NULL DEFAULT -1, " +
                        "`landing_proxy_id` INTEGER NOT NULL DEFAULT -1, `column_width_json` TEXT NOT NULL DEFAULT '', " +
                        "`scroll_last_profile` INTEGER NOT NULL DEFAULT -1, " +
                        "`auto_clear_unavailable` INTEGER NOT NULL DEFAULT 0, `test_sort_by` INTEGER NOT NULL DEFAULT 0, " +
                        "`traffic_sort_by` INTEGER NOT NULL DEFAULT 0, `test_items_to_show` INTEGER NOT NULL DEFAULT 0, " +
                        "`type_sort_by` INTEGER NOT NULL DEFAULT 0, `sub_options_json` TEXT NOT NULL DEFAULT '{}', " +
                        "`display_order` INTEGER NOT NULL DEFAULT 0)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `profiles` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`type` TEXT NOT NULL, `name` TEXT, `gid` INTEGER NOT NULL DEFAULT 0, " +
                        "`user_order` INTEGER NOT NULL DEFAULT 0, `latency` INTEGER NOT NULL DEFAULT 0, " +
                        "`latency_at` INTEGER NOT NULL DEFAULT 0, `dl_speed` TEXT, `ul_speed` TEXT, `test_country` TEXT, " +
                        "`ip_out` TEXT, `outbound_json` TEXT NOT NULL, `traffic_dl` INTEGER NOT NULL DEFAULT 0, " +
                        "`traffic_up` INTEGER NOT NULL DEFAULT 0, `test_error` TEXT, " +
                        "FOREIGN KEY(`gid`) REFERENCES `groups`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_profiles_gid` ON `profiles` (`gid`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `settings` (`key` TEXT NOT NULL, `value` TEXT NOT NULL, PRIMARY KEY(`key`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `markers` (`key` TEXT NOT NULL, " +
                        "`marked_at` INTEGER NOT NULL DEFAULT (strftime('%s','now')), PRIMARY KEY(`key`))"
                )
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `is_raw` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `raw_route` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `prevent_modifications` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `endpoint_profile_ids` TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `inner_hop_endpoint_ids` TEXT NOT NULL DEFAULT '[]'")
                insertDefaultGroup(db)
            }
        }

        /**
         * 17 -> 18: the profiles index (gid) becomes (gid, user_order, id). By hand, because an auto-migration rebuilds
         * the table for an index change, which lowers the AUTOINCREMENT high-water mark and lets deleted ids come back.
         */
        val MIGRATION_17_18: Migration = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_profiles_gid`")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_profiles_gid_user_order_id` ON `profiles` (`gid`, `user_order`, `id`)"
                )
            }
        }

        /** 18 -> 19: groups.route_id / import_sub_route and route_profiles.source_gid (3c7cab39). */
        val MIGRATION_18_19: Migration = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `route_id` INTEGER NOT NULL DEFAULT -1")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `import_sub_route` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `source_gid` INTEGER NOT NULL DEFAULT -1")
            }
        }

        /** 19 -> 20: groups.pinned_json (35abd923) and profiles.service_checks (6e2063c4). */
        val MIGRATION_19_20: Migration = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `pinned_json` TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE `profiles` ADD COLUMN `service_checks` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * 20 -> 21: route_profiles.remote_rules (870c720b), NULL so existing profiles read with the legacy rule origins,
         * and groups.show_services (1c4d920a).
         */
        val MIGRATION_20_21: Migration = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `remote_rules` TEXT")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `show_services` INTEGER NOT NULL DEFAULT 1")
            }
        }

        /**
         * 21 -> 22: profiles / groups.endpoint_json, groups.visible_columns and custom_order_json, route_profiles
         * .display_order (all rows 0, so they keep their id order) and the scanner's IP list tables (GroupsRepo.cpp,
         * RouteRepo.cpp, IpListsRepo.cpp, IpScansRepo.cpp).
         */
        val MIGRATION_21_22: Migration = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `profiles` ADD COLUMN `endpoint_json` TEXT NOT NULL DEFAULT '{}'")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `endpoint_json` TEXT NOT NULL DEFAULT '{}'")
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `visible_columns` INTEGER NOT NULL DEFAULT 79")
                // The columns test_items_to_show showed; unknown values showed everything (TestShowItems.of).
                db.execSQL(
                    "UPDATE `groups` SET `visible_columns` = CASE `test_items_to_show` " +
                        "WHEN 1 THEN 79 WHEN 2 THEN 95 WHEN 3 THEN 111 ELSE 127 END"
                )
                db.execSQL("ALTER TABLE `groups` ADD COLUMN `custom_order_json` TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE `route_profiles` ADD COLUMN `display_order` INTEGER NOT NULL DEFAULT 0")
                IpListSchema.create(db)
            }
        }

        /**
         * 22 -> 23: groups.endpoint_json is cleared, as groups have no endpoint source (f7dfa97c). The column stays:
         * dropping it would rebuild the table.
         */
        val MIGRATION_22_23: Migration = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE `groups` SET `endpoint_json` = '{}' WHERE `endpoint_json` != '{}'")
            }
        }

        /** 23 -> 24: route_rules.resolve_route_only (sing-box 1.15 resolve `route_only`). */
        val MIGRATION_23_24: Migration = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `route_rules` ADD COLUMN `resolve_route_only` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * 24 -> 25: route_rules.tls_fragment_method, which takes over the tls_fragment / tls_record_fragment flags
         * (sing-box 1.15 methods), and gateway_mac_address_json (0f95ae9e).
         */
        val MIGRATION_24_25: Migration = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `route_rules` ADD COLUMN `tls_fragment_method` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `route_rules` ADD COLUMN `gateway_mac_address_json` TEXT NOT NULL DEFAULT '[]'")
                db.execSQL(
                    "UPDATE `route_rules` SET `tls_fragment_method` = CASE WHEN `tls_fragment` != 0 THEN 'segment' " +
                        "ELSE 'record' END, `tls_fragment` = 0, `tls_record_fragment` = 0 " +
                        "WHERE `tls_fragment` != 0 OR `tls_record_fragment` != 0"
                )
            }
        }

        /** 25 -> 26: profiles.handshake_via (9d09369c). */
        val MIGRATION_25_26: Migration = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `profiles` ADD COLUMN `handshake_via` INTEGER NOT NULL DEFAULT -1")
            }
        }

        /** Configs.cpp:35-39: a new database starts with an ordinary group named "Default". */
        private val callback = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                insertDefaultGroup(db)
            }
        }

        /** test_items_to_show 1 (NONE) mirrors the default visible_columns 79. */
        private fun insertDefaultGroup(db: SupportSQLiteDatabase) {
            db.execSQL(
                "INSERT INTO `groups` (`name`, `display_order`, `test_items_to_show`) SELECT ?, 1, 1 " +
                    "WHERE NOT EXISTS (SELECT 1 FROM `groups`)",
                arrayOf<Any?>(defaultGroupName())
            )
        }

        fun defaultGroupName(): String = SagerNet.application.getString(R.string.group_default_name)

        /** Renames the database file and what SQLite keeps beside it; the next opening creates an empty one. */
        fun setFileAside() {
            val path = SagerNet.application.getDatabasePath(Key.DB_PROFILE).path
            val kept = path + ".bak_" + System.currentTimeMillis()
            for (suffix in listOf("", "-wal", "-shm")) File(path + suffix).renameTo(File(kept + suffix))
            Log.e(TAG, "database kept as $kept")
        }

        /** androidx.sqlite deletes a damaged file; here it is renamed, and an empty database takes its place. */
        private val keepDamagedFile = SupportSQLiteOpenHelper.Factory { configuration ->
            val room = configuration.callback
            val callback = object : SupportSQLiteOpenHelper.Callback(room.version) {
                override fun onConfigure(db: SupportSQLiteDatabase) = room.onConfigure(db)
                override fun onCreate(db: SupportSQLiteDatabase) = room.onCreate(db)
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    room.onUpgrade(db, oldVersion, newVersion)

                override fun onDowngrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    room.onDowngrade(db, oldVersion, newVersion)

                override fun onOpen(db: SupportSQLiteDatabase) = room.onOpen(db)
                override fun onCorruption(db: SupportSQLiteDatabase) {
                    // Not open yet while the damage shows in the opening itself.
                    if (db.isOpen) runCatching { db.close() }
                    setFileAside()
                    PlatformNotifications.databaseDamaged(SagerNet.application)
                }
            }
            FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(configuration.context)
                    .name(configuration.name).callback(callback).build()
            )
        }

        private fun buildProfileDatabase(): SagerDatabase =
            Room.databaseBuilder(SagerNet.application, SagerDatabase::class.java, Key.DB_PROFILE)
                .openHelperFactory(keepDamagedFile)
                .addMigrations(
                    MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20,
                    MIGRATION_20_21, MIGRATION_21_22, MIGRATION_22_23, MIGRATION_23_24,
                    MIGRATION_24_25, MIGRATION_25_26,
                )
                // both processes use the file: WAL lets readers in either one run while the other writes
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .enableMultiInstanceInvalidation()
                .fallbackToDestructiveMigration()
                .fallbackToDestructiveMigrationOnDowngrade()
                .buildAccessible()

        @OptIn(DelicateCoroutinesApi::class)
        private fun Builder<SagerDatabase>.buildAccessible(): SagerDatabase = addCallback(callback)
            .allowMainThreadQueries()
            .setQueryExecutor { GlobalScope.launch { it.run() } }
            .build()

        /** Why the database file could not be opened: this run works on an empty database in memory. */
        var openFailure: Exception? = null
            private set

        // Failures are logged with android.util.Log: Logs reads the log level from the settings in this database.
        val instance by lazy {
            SagerNet.application.getDatabasePath(Key.DB_PROFILE).parentFile?.mkdirs()
            val db = buildProfileDatabase()
            // Full storage, an I/O error or a failed migration says nothing against the data: the file stays as it is.
            val opened = try {
                db.openHelper.writableDatabase
                db
            } catch (e: Exception) {
                Log.e(TAG, "open failed", e)
                runCatching { db.close() }
                // The next :bg process tries again; MainActivity tells the user and offers it for the main one.
                if (SagerNet.application.isBgProcess) Process.killProcess(Process.myPid())
                openFailure = e
                Room.inMemoryDatabaseBuilder(SagerNet.application, SagerDatabase::class.java).buildAccessible()
            }
            SagerNet.application.deleteDatabase(LEGACY_SETTINGS_DB)
            runCatching { DataStore.migrateSettings(opened.openHelper.writableDatabase) }
                .onFailure { Log.w(TAG, "settings migration failed", it) }
            opened
        }

        val groupDao get() = instance.groupDao()
        val proxyDao get() = instance.proxyDao()
        val routeDao get() = instance.routeDao()
        val settingsDao get() = instance.settingsDao()
        val markerDao get() = instance.markerDao()
        val ipListDao get() = instance.ipListDao()
        val ipScanDao get() = instance.ipScanDao()

    }

    abstract fun groupDao(): ProxyGroup.Dao
    abstract fun proxyDao(): ProxyEntity.Dao
    abstract fun routeDao(): RouteDao
    abstract fun settingsDao(): SettingEntry.Dao
    abstract fun markerDao(): MarkerEntity.Dao
    abstract fun ipListDao(): IpListDao
    abstract fun ipScanDao(): IpScanDao

}
