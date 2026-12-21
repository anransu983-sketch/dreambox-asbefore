/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.data.store.room

import android.content.Context
import androidx.room3.Room
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL

/**
 * Builds the traffic-statistics Room database and returns its DAO.
 *
 * Keeping construction here confines the `TrafficDatabase` / `RoomDatabase` / `Room` types to
 * `:data`; callers (e.g. `:app` DI wiring) only ever touch [TrafficStatisticsDao], which exposes no
 * Room supertypes in its signatures. This lets `:data` keep Room as an `implementation` dependency
 * without leaking it onto the `:app` compile classpath.
 */
fun createTrafficStatisticsDao(context: Context): TrafficStatisticsDao =
    Room.databaseBuilder(
            context.applicationContext,
            TrafficDatabase::class.java,
            TrafficDatabase.DATABASE_NAME,
        )
        .setDriver(AndroidSQLiteDriver())
        .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
        // Only a downgrade (installing an older build over a newer DB, for
        // which no migration can exist) may recreate the tables. Upgrades
        // must go through the migrations above: previously the blanket
        // destructive fallback silently wiped all traffic history on the
        // v2->v3 upgrade because no 2->3 migration was registered.
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .build()
        .trafficStatisticsDao()

/**
 * v1→v2: Add `slot_index` column to both tables and promote it into the primary key.
 *
 * Primary key changes require table recreation (SQLite cannot ALTER PK).
 * Existing rows are migrated with `slot_index = 0` (best-effort; per-slot breakdown is lost for historical data).
 *
 * The recreated DDL must match the exported schema exactly (no DEFAULT
 * clauses: the entities declare Kotlin defaults, not `@ColumnInfo`
 * defaultValues), otherwise Room's post-migration schema validation fails
 * and — with the old blanket destructive fallback — history was wiped.
 */
private val MIGRATION_1_2 = object : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // --- app_traffic_daily ---
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `app_traffic_daily_new` (
                `date_millis` INTEGER NOT NULL,
                `app_key` TEXT NOT NULL,
                `slot_index` INTEGER NOT NULL,
                `package_name` TEXT,
                `app_name` TEXT NOT NULL,
                `total_upload` INTEGER NOT NULL,
                `total_download` INTEGER NOT NULL,
                `last_active_at` INTEGER NOT NULL,
                PRIMARY KEY(`date_millis`, `app_key`, `slot_index`)
            )
            """.trimIndent()
        )
        connection.execSQL(
            """
            INSERT INTO `app_traffic_daily_new`
                (`date_millis`, `app_key`, `slot_index`, `package_name`, `app_name`,
                 `total_upload`, `total_download`, `last_active_at`)
            SELECT `date_millis`, `app_key`, 0, `package_name`, `app_name`,
                   `total_upload`, `total_download`, `last_active_at`
            FROM `app_traffic_daily`
            """.trimIndent()
        )
        connection.execSQL("DROP TABLE `app_traffic_daily`")
        connection.execSQL("ALTER TABLE `app_traffic_daily_new` RENAME TO `app_traffic_daily`")
        // --- route_traffic_daily ---
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `route_traffic_daily_new` (
                `date_millis` INTEGER NOT NULL,
                `app_key` TEXT NOT NULL,
                `route_key` TEXT NOT NULL,
                `slot_index` INTEGER NOT NULL,
                `route_label` TEXT NOT NULL,
                `total_upload` INTEGER NOT NULL,
                `total_download` INTEGER NOT NULL,
                `last_active_at` INTEGER NOT NULL,
                PRIMARY KEY(`date_millis`, `app_key`, `route_key`, `slot_index`)
            )
            """.trimIndent()
        )
        connection.execSQL(
            """
            INSERT INTO `route_traffic_daily_new`
                (`date_millis`, `app_key`, `route_key`, `slot_index`, `route_label`,
                 `total_upload`, `total_download`, `last_active_at`)
            SELECT `date_millis`, `app_key`, `route_key`, 0, `route_label`,
                   `total_upload`, `total_download`, `last_active_at`
            FROM `route_traffic_daily`
            """.trimIndent()
        )
        connection.execSQL("DROP TABLE `route_traffic_daily`")
        connection.execSQL("ALTER TABLE `route_traffic_daily_new` RENAME TO `route_traffic_daily`")
    }
}

/**
 * v2→v3: Add the `host_traffic_daily` table (per-host daily traffic).
 *
 * `app_traffic_daily` / `route_traffic_daily` are also recreated with the
 * exact v3 DDL and all rows copied over. Their column sets did not change,
 * but installs that reached v2 through the old MIGRATION_1_2 have
 * `DEFAULT 0` clauses the entities never declared; recreating them here
 * guarantees the post-migration schema matches Room's expected schema
 * regardless of how the v2 tables were created, so validation cannot fail
 * (and, with the destructive fallback now downgrade-only, cannot wipe or
 * crash) on upgrade. No rows are dropped.
 */
private val MIGRATION_2_3 = object : Migration(2, 3) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // --- host_traffic_daily (new in v3) ---
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `host_traffic_daily` (
                `date_millis` INTEGER NOT NULL,
                `host_key` TEXT NOT NULL,
                `slot_index` INTEGER NOT NULL,
                `total_upload` INTEGER NOT NULL,
                `total_download` INTEGER NOT NULL,
                `last_active_at` INTEGER NOT NULL,
                PRIMARY KEY(`date_millis`, `host_key`, `slot_index`)
            )
            """.trimIndent()
        )
        // --- app_traffic_daily (recreate with exact v3 DDL, keep all rows) ---
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `app_traffic_daily_new` (
                `date_millis` INTEGER NOT NULL,
                `app_key` TEXT NOT NULL,
                `slot_index` INTEGER NOT NULL,
                `package_name` TEXT,
                `app_name` TEXT NOT NULL,
                `total_upload` INTEGER NOT NULL,
                `total_download` INTEGER NOT NULL,
                `last_active_at` INTEGER NOT NULL,
                PRIMARY KEY(`date_millis`, `app_key`, `slot_index`)
            )
            """.trimIndent()
        )
        connection.execSQL(
            """
            INSERT INTO `app_traffic_daily_new`
                (`date_millis`, `app_key`, `slot_index`, `package_name`, `app_name`,
                 `total_upload`, `total_download`, `last_active_at`)
            SELECT `date_millis`, `app_key`, `slot_index`, `package_name`, `app_name`,
                   `total_upload`, `total_download`, `last_active_at`
            FROM `app_traffic_daily`
            """.trimIndent()
        )
        connection.execSQL("DROP TABLE `app_traffic_daily`")
        connection.execSQL("ALTER TABLE `app_traffic_daily_new` RENAME TO `app_traffic_daily`")
        // --- route_traffic_daily (recreate with exact v3 DDL, keep all rows) ---
        connection.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `route_traffic_daily_new` (
                `date_millis` INTEGER NOT NULL,
                `app_key` TEXT NOT NULL,
                `route_key` TEXT NOT NULL,
                `slot_index` INTEGER NOT NULL,
                `route_label` TEXT NOT NULL,
                `total_upload` INTEGER NOT NULL,
                `total_download` INTEGER NOT NULL,
                `last_active_at` INTEGER NOT NULL,
                PRIMARY KEY(`date_millis`, `app_key`, `route_key`, `slot_index`)
            )
            """.trimIndent()
        )
        connection.execSQL(
            """
            INSERT INTO `route_traffic_daily_new`
                (`date_millis`, `app_key`, `route_key`, `slot_index`, `route_label`,
                 `total_upload`, `total_download`, `last_active_at`)
            SELECT `date_millis`, `app_key`, `route_key`, `slot_index`, `route_label`,
                   `total_upload`, `total_download`, `last_active_at`
            FROM `route_traffic_daily`
            """.trimIndent()
        )
        connection.execSQL("DROP TABLE `route_traffic_daily`")
        connection.execSQL("ALTER TABLE `route_traffic_daily_new` RENAME TO `route_traffic_daily`")
    }
}
