package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection

/**
 * v58 → v59: a `(sourceId, categoryId)` index on `channels`, `movies` and `series`. The counts beside
 * each category (`WHERE sourceId IN (…) GROUP BY categoryId`) and the "All" count without hidden
 * categories had no index holding both columns, so each one read every row of the selected playlists
 * from the table itself; with it they are index-only scans (checked with EXPLAIN QUERY PLAN).
 * Index-only: no row or column changes. The indexes are in [OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES],
 * so [OwnTVDatabase.healSchema] creates them.
 *
 * It runs [MIGRATION_57_58] again, which is idempotent (`CREATE TABLE IF NOT EXISTS`, then the heal):
 * a build that shipped these indexes as v58 left databases at 58 without `local_file_progress`, and
 * they reach the same v59 as a database that took v58's table. No transaction is opened here — Room
 * already runs the chain inside one. Last hop, so it carries [OwnTVDatabase.healSchema] (standing rule).
 */
val MIGRATION_58_59 = object : Migration(58, 59) {
    override fun migrate(connection: SQLiteConnection) {
        MIGRATION_57_58.migrate(connection)
    }
}
