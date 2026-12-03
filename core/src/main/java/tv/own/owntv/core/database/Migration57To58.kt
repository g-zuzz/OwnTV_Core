package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection

/**
 * v57 → v58: a `(sourceId, categoryId)` index on `channels`, `movies` and `series`. The counts beside
 * each category (`WHERE sourceId IN (…) GROUP BY categoryId`) and the "All" count without hidden
 * categories had no index holding both columns, so each one read every row of the selected playlists
 * from the table itself; with it they are index-only scans (checked with EXPLAIN QUERY PLAN).
 * Index-only: no row or column changes. The indexes are in [OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES],
 * so [OwnTVDatabase.healSchema] creates them. No transaction is opened here — Room already runs the
 * chain inside one. Last hop, so it carries [OwnTVDatabase.healSchema] (standing rule).
 */
val MIGRATION_57_58 = object : Migration(57, 58) {
    override fun migrate(connection: SQLiteConnection) {
        OwnTVDatabase.healSchema(connection)
    }
}
