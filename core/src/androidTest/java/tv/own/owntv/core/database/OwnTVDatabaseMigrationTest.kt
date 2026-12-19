package tv.own.owntv.core.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import androidx.room.Room
import androidx.room.useWriterConnection
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tv.own.owntv.core.epg.EpgMatcher
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.database.entity.TrendingAttemptStatus
import tv.own.owntv.core.database.entity.TrendingItemEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotEntity
import tv.own.owntv.core.database.entity.TrendingSnapshotStatus

@RunWith(AndroidJUnit4::class)
class OwnTVDatabaseMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val testContext = InstrumentationRegistry.getInstrumentation().context

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun migrateVersion2ToCurrent_preservesUserData_andUnifiesTvProviderAndCatchup() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion2Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = openForAssertions(db)
            assertTableExists(sqlite, "tv_provider_programs")
            assertIndexExists(sqlite, "index_tv_provider_programs_profileId_surface_mediaType_groupId")
            assertColumnExists(sqlite, "channels", "catchup")
            assertColumnExists(sqlite, "channels", "catchupDays")
            assertColumnExists(sqlite, "channels", "catchupSource")

            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "sources", 1)
            assertCount(sqlite, "profile_source", 1)
            assertCount(sqlite, "categories", 3)
            assertCount(sqlite, "channels", 1)
            assertCount(sqlite, "movies", 1)
            assertCount(sqlite, "series", 1)
            assertCount(sqlite, "seasons", 1)
            assertCount(sqlite, "episodes", 1)
            assertCount(sqlite, "watch_history", 3)
            assertCount(sqlite, "playback_progress", 2)
            assertCount(sqlite, "tv_provider_programs", 0)
        } finally {
            db.close()
        }
    }

    /** Dev devices on unreleased main builds (DB v7 with content_order, no contentHash). */
    @Test
    fun migrateVersion7ToCurrent_addsContentHashesAndEpgNaturalKey() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion7Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = openForAssertions(db)
            assertColumnExists(sqlite, "channels", "contentHash")
            assertColumnExists(sqlite, "movies", "contentHash")
            assertColumnExists(sqlite, "series", "contentHash")
            assertColumnExists(sqlite, "epg_programmes", "contentHash")
            assertIndexExists(sqlite, "index_epg_programmes_natural_key")
            assertTableExists(sqlite, "content_order")
            assertIndexExists(sqlite, "index_content_order_profileId_mediaType_contextKey_itemId")
            // v8→v9 truncates the rebuildable programme cache (instant first launch)
            // instead of the old row-wise de-dup; the guide re-downloads on the next EPG sync.
            // epg_channels is untouched.
            assertCount(sqlite, "epg_programmes", 0)
            assertCount(sqlite, "epg_channels", 2)
        } finally {
            db.close()
        }
    }

    /** The public upgrade path: a real v3.2.0 database (DB v3) all the way to the current version. */
    @Test
    fun migrateVersion3ToCurrent_publicUpgradePath_preservesUserData() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion3Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = openForAssertions(db)
            // Structure added along the way.
            assertTableExists(sqlite, "content_order")
            assertIndexExists(sqlite, "index_content_order_profileId_mediaType_contextKey_itemId")
            // v24: custom category membership.
            assertTableExists(sqlite, "custom_category_members")
            assertIndexExists(sqlite, "index_custom_category_members_profileId_mediaType_contextKey_itemId")
            assertColumnExists(sqlite, "channels", "contentHash")
            assertColumnExists(sqlite, "movies", "contentHash")
            assertColumnExists(sqlite, "series", "contentHash")
            assertColumnExists(sqlite, "epg_programmes", "contentHash")
            assertIndexExists(sqlite, "index_channels_sourceId_sortOrder_name")
            assertIndexExists(sqlite, "index_movies_sourceId_remoteId")
            assertIndexExists(sqlite, "index_series_sourceId_remoteId")
            assertIndexExists(sqlite, "index_epg_programmes_natural_key")
            // v50 dropped it again: the natural key serves its reads.
            assertIndexMissing(sqlite, "index_epg_programmes_sourceId_epgChannelId")
            // v52: the catalogue's single-column (sourceId) / (categoryId) indexes, and channels (name).
            for (table in listOf("channels", "movies", "series")) {
                assertIndexMissing(sqlite, "index_${table}_sourceId")
                assertIndexMissing(sqlite, "index_${table}_categoryId")
            }
            assertIndexMissing(sqlite, "index_channels_name")
            // v56: the A–Z indexes moved from name to nameKey.
            assertIndexMissing(sqlite, "index_movies_name")
            assertIndexExists(sqlite, "index_movies_nameKey")
            assertTableExists(sqlite, "metadata_cache")
            assertColumnExists(sqlite, "metadata_cache", "logoPath")
            assertColumnExists(sqlite, "sources", "mac")
            // v25: per-playlist "Pre-buffer" override.
            assertColumnExists(sqlite, "sources", "livePrerollSecs")
            // v26: M3U catch-up style + per-channel HTTP headers.
            assertColumnExists(sqlite, "channels", "catchupType")
            assertColumnExists(sqlite, "channels", "httpHeaders")
            // v27: Xtream session limit read at sync.
            assertColumnExists(sqlite, "sources", "maxConnections")
            assertColumnExists(sqlite, "sources", "stalkerSerialNumber")
            assertColumnExists(sqlite, "sources", "stalkerDeviceId")
            assertColumnExists(sqlite, "sources", "stalkerDeviceId2")
            assertColumnExists(sqlite, "sources", "stalkerSignature")
            assertTableExists(sqlite, "trending_snapshots")
            assertTableExists(sqlite, "trending_items")
            // v34: the per-playlist Live TV engine / latency overrides. All three must arrive meaning
            // "follow the global setting" — nulls for the two modes, the -1 sentinel for the custom
            // buffer — or an upgrade would silently pin every existing playlist to one engine.
            assertColumnExists(sqlite, "sources", "liveEnginePreference")
            assertColumnExists(sqlite, "sources", "liveLatencyMode")
            assertColumnValue(sqlite, "sources", "liveEnginePreference", 10, null)
            assertColumnValue(sqlite, "sources", "liveLatencyMode", 10, null)
            assertColumnValue(sqlite, "sources", "liveLatencyCustomSecs", 10, -1L)
            // v35 added the per-item A/V-sync offset to playback_prefs; v54 dropped it again (since v44 it
            // lives in playback_quirks).
            assertEquals(0L, countRows(sqlite, "SELECT COUNT(*) FROM pragma_table_info('playback_prefs') WHERE name = 'audioDelayMs'"))
            // v36: the deleted-user-data markers local sync merges on. New and empty — an upgrade
            // must not invent deletions.
            assertTableExists(sqlite, "user_data_tombstones")
            assertIndexExists(sqlite, "index_user_data_tombstones_profileId_kind_identity")
            assertCount(sqlite, "user_data_tombstones", 0)
            // v37: when an episode first aired — the provider's date on the episode, TMDB's in the
            // cache. Both must arrive NULL on an upgrade: an invented date would be worse than none,
            // and the real ones fill in on the next refresh.
            assertColumnExists(sqlite, "episodes", "airDateMs")
            assertColumnExists(sqlite, "metadata_cache", "airDate")
            assertColumnValue(sqlite, "episodes", "airDateMs", 70, null)
            // …and the profile picture column, which must arrive empty: an existing profile keeps the
            // drawn avatar it already had until somebody chooses a picture.
            assertColumnExists(sqlite, "profiles", "avatarPath")
            assertColumnValue(sqlite, "profiles", "avatarPath", 1, null)
            // v38: whether a Stalker portal's own guide may be imported. Every existing playlist
            // arrives with it ON — an upgrade must not silently switch a guide off.
            assertColumnExists(sqlite, "sources", "importPortalEpg")
            assertColumnValue(sqlite, "sources", "importPortalEpg", 10, 1L)
            // v39: live recording. Two new tables, both empty — an upgrade must not invent a
            // recording, and it must not have touched anything that was already there. The unique
            // index is the one with teeth: it is what stops pressing Record twice on the same
            // programme from scheduling it twice.
            assertTableExists(sqlite, "recordings")
            assertIndexExists(sqlite, "index_recordings_profileId_channelId_programmeStartMs")
            assertIndexExists(sqlite, "index_recordings_startMs_stopMs")
            assertCount(sqlite, "recordings", 0)
            assertTableExists(sqlite, "recording_rules")
            assertIndexExists(sqlite, "index_recording_rules_profileId_channelId_titleKey")
            assertCount(sqlite, "recording_rules", 0)
            // v40: when the app measured how many streams the provider allows. Every upgraded
            // playlist must arrive at 0 — "never measured" — so the measurement runs once for them
            // rather than being assumed to have already happened. Crucially it must NOT disturb
            // maxConnections: a playlist whose Xtream panel already published its limit keeps it.
            assertColumnExists(sqlite, "sources", "maxConnectionsProbedAt")
            assertColumnValue(sqlite, "sources", "maxConnectionsProbedAt", 10, 0L)
            assertIndexExists(sqlite, "index_movies_sourceId_rating_name")
            // v20: direct-tune index on (sourceId, number).
            assertIndexExists(sqlite, "index_channels_sourceId_number")
            // Channel number column preserved through the full migration chain.
            assertColumnValue(sqlite, "channels", "number", 30, 1L)
            // User data survives.
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "sources", 1)
            assertCount(sqlite, "profile_source", 1)
            assertCount(sqlite, "categories", 3)
            assertCount(sqlite, "channels", 1)
            assertCount(sqlite, "movies", 1)
            assertCount(sqlite, "series", 1)
            assertCount(sqlite, "favorites", 3)
            assertCount(sqlite, "playback_progress", 2)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrateVersion29ToCurrent_addsIndependentTrendingSnapshots_andCascadesSourceDelete() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion29Database()

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertTableExists(sqlite, "trending_snapshots")
            assertTableExists(sqlite, "trending_items")
            assertIndexExists(sqlite, "index_trending_items_sourceId_mediaType_providerItemId")
            assertIndexExists(sqlite, "index_trending_items_mediaType_tmdbId")
            assertCount(sqlite, "sources", 2)

            runBlocking {
                val dao = db.trendingDao()
                dao.replaceSnapshot(
                    trendingState(sourceId = 10, generationId = "source-a-1"),
                    trendingItems(sourceId = 10, generationId = "source-a-1", titlePrefix = "A"),
                )
                dao.replaceSnapshot(
                    trendingState(sourceId = 11, generationId = "source-b-1"),
                    trendingItems(sourceId = 11, generationId = "source-b-1", titlePrefix = "B"),
                )

                val sourceB = dao.getSnapshot(11) ?: error("Source B snapshot missing")
                assertEquals(5, sourceB.items.size)
                assertEquals("B 1", sourceB.items.first().localizedTitle)

                dao.writeBelowThreshold(
                    TrendingSnapshotEntity(
                        sourceId = 10,
                        status = TrendingSnapshotStatus.BELOW_THRESHOLD,
                        metadataLanguage = "de-DE",
                        refreshedAt = 2_000,
                        candidateFetchedAt = 1_900,
                        generationId = "source-a-2",
                        itemCount = 0,
                        matchedItemCount = 2,
                        lastAttemptAt = 2_000,
                        lastAttemptStatus = TrendingAttemptStatus.BELOW_THRESHOLD,
                    ),
                )

                assertEquals(0, dao.getSnapshot(10)?.items?.size)
                assertEquals("source-b-1", dao.getSnapshot(11)?.state?.generationId)
            }

            sqlite.execSQL("DELETE FROM sources WHERE id = 11")
            assertCount(sqlite, "trending_snapshots", 1)
            assertCount(sqlite, "trending_items", 0)
        } finally {
            db.close()
        }
    }

    /**
     * The v23 → v24 hop: custom category membership. A user arriving from a v23 dev
     * build (or the next public release built on it) must gain the table with zero data loss —
     * content_order rows made before the upgrade survive, and the new table is empty but fully
     * indexed. `everyExportedSchemaVersionMigratesToCurrent` covers the schema-validity half of
     * this hop from every start version; this test pins the user-data half.
     */
    @Test
    fun migrateVersion23ToCurrent_addsCustomCategoryMembers() {
        context.deleteDatabase(DB_NAME)
        val db23 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db23, "tv.own.owntv.core.database.OwnTVDatabase/23.json")
            db23.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            // A manual-order row the user made before the upgrade must survive it.
            db23.execSQL("INSERT INTO content_order (profileId, mediaType, contextKey, itemId, position) VALUES (1, '${MediaType.LIVE.name}', '10:cat-live', 30, 0)")
            db23.version = 23
        } finally {
            db23.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertTableExists(sqlite, "custom_category_members")
            assertIndexExists(sqlite, "index_custom_category_members_profileId")
            assertIndexExists(sqlite, "index_custom_category_members_profileId_mediaType_contextKey")
            assertIndexExists(sqlite, "index_custom_category_members_profileId_mediaType_contextKey_itemId")
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "content_order", 1)
            assertCount(sqlite, "custom_category_members", 0)
        } finally {
            db.close()
        }
    }

    /**
     * The v31 → v32 hop: `playback_prefs`, the per-item zoom/volume the player remembers. The table
     * is new and starts empty, so the point of this test is that an upgrade from the current public
     * schema loses nothing and that a profile delete still cascades — a row keyed on a stable
     * content key is never orphaned by a re-sync, but it must not outlive its profile.
     */
    @Test
    fun migrateVersion31ToCurrent_addsPlaybackPrefs_andCascadesProfileDelete() {
        context.deleteDatabase(DB_NAME)
        val db31 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db31, "tv.own.owntv.core.database.OwnTVDatabase/31.json")
            db31.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db31.execSQL("INSERT INTO content_order (profileId, mediaType, contextKey, itemId, position) VALUES (1, '${MediaType.LIVE.name}', '10:cat-live', 30, 0)")
            db31.version = 31
        } finally {
            db31.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertTableExists(sqlite, "playback_prefs")
            assertIndexExists(sqlite, "index_playback_prefs_profileId")
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "content_order", 1)
            assertCount(sqlite, "playback_prefs", 0)

            sqlite.execSQL("PRAGMA foreign_keys = ON")
            sqlite.execSQL(
                "INSERT INTO playback_prefs (profileId, contentKey, zoomMode, volumeBoost, updatedAt) " +
                    "VALUES (1, '10:MOVIE:art-42', 'FILL', 130, 5)",
            )
            assertCount(sqlite, "playback_prefs", 1)
            sqlite.execSQL("DELETE FROM profiles WHERE id = 1")
            assertCount(sqlite, "playback_prefs", 0)
        } finally {
            db.close()
        }
    }

    /**
     * Regression for the 4.0.x → 4.1.0 upgrade crash: an interrupted bulk import leaves
     * BulkInsertHelper's dropped non-unique indexes missing. That drift is invisible while the DB
     * version doesn't change, but the next migration triggers Room's full-schema validation, which
     * used to throw "Migration didn't properly handle" and crash-loop the app at launch. The final
     * migration now runs OwnTVDatabase.healSchema, so opening a drifted v12 database must succeed
     * and end with every expected index back in place.
     */
    @Test
    fun migrateDriftedVersion12ToCurrent_healsDroppedIndexes() {
        context.deleteDatabase(DB_NAME)
        val db12 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db12, "tv.own.owntv.core.database.OwnTVDatabase/12.json")
            db12.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            // Simulate the interrupted-import drift.
            db12.execSQL("DROP INDEX IF EXISTS `index_movies_sourceId_rating_name`")
            db12.execSQL("DROP INDEX IF EXISTS `index_series_categoryId_rating_name`")
            db12.execSQL("DROP INDEX IF EXISTS `index_channels_sourceId_sortOrder_name`")
            db12.execSQL("DROP INDEX IF EXISTS `index_epg_programmes_stopMs`")
            db12.version = 12
        } finally {
            db12.close()
        }

        val db = openWithAllMigrations()
        try {
            // Would throw IllegalStateException here without the heal (validation failure).
            val sqlite = openForAssertions(db)
            assertIndexExists(sqlite, "index_movies_sourceId_rating_name")
            assertIndexExists(sqlite, "index_series_categoryId_rating_name")
            assertIndexExists(sqlite, "index_channels_sourceId_sortOrder_name")
            assertIndexExists(sqlite, "index_epg_programmes_stopMs")
            assertColumnExists(sqlite, "metadata_cache", "logoPath")
            assertColumnExists(sqlite, "sources", "mac")
            assertColumnExists(sqlite, "sources", "syncLive")
            assertColumnExists(sqlite, "sources", "syncMovies")
            assertColumnExists(sqlite, "sources", "syncSeries")
            assertColumnExists(sqlite, "series", "episodesSyncedAt")
            assertCount(sqlite, "profiles", 1)
        } finally {
            db.close()
        }
    }

    /**
     * The tests above each pick one interesting starting version, which leaves the hops in
     * between covered only by accident. A user can arrive from *any* shipped version, so every
     * exported schema must migrate all the way to the current one and pass Room's full-schema
     * validation. This is the test that fails when a new migration is added without its predecessor
     * being reachable, or when a hand-written migration drifts from the entity definitions.
     *
     * Schema-only on purpose: seeding each version would mean hand-maintaining a column list per
     * version, and data preservation is already asserted from v2/v3/v7 above.
     */
    @Test
    fun everyExportedSchemaVersionMigratesToCurrent() {
        MIGRATABLE_START_VERSIONS.forEach { version ->
            context.deleteDatabase(DB_NAME)
            val old = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
            try {
                executeSchemaQueries(old, "tv.own.owntv.core.database.OwnTVDatabase/$version.json")
                old.version = version
            } finally {
                old.close()
            }

            val db = openWithAllMigrations()
            try {
                // Room validates the whole schema while opening; a broken hop throws here.
                val sqlite = openForAssertions(db)
                assertEquals("v$version did not reach the current version", CURRENT_VERSION, userVersionOf(sqlite))
                OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.values.flatten().forEach {
                    assertIndexExists(sqlite, indexNameOf(it))
                }
            } finally {
                db.close()
            }
        }
    }

    /**
     * MIGRATION_4_6 skips version 5 rather than shipping 4→5 and 5→6. That is only safe
     * because v5 never reached a public build: it existed on dev machines for one change to
     * `favorites` that was reverted before release, so 4.json and 6.json describe the identical
     * schema (same identityHash). If a future change ever makes them differ, this no-op hop would
     * silently leave a v4 database malformed — so pin the property the shortcut depends on.
     */
    @Test
    fun migration4to6IsANoOpBecauseVersion5WasNeverPublic() {
        assertEquals(4, OwnTVDatabase.MIGRATION_4_6.startVersion)
        assertEquals(6, OwnTVDatabase.MIGRATION_4_6.endVersion)
        assertEquals(
            "4.json and 6.json describe different schemas — MIGRATION_4_6 can no longer be a no-op",
            identityHashOf(4),
            identityHashOf(6),
        )
    }

    /**
     * [OwnTVDatabase.healSchema] is the last line of defence against the interrupted-import
     * drift that crash-looped 4.0.x → 4.1.0. The test above proves it rescues one drifted upgrade;
     * this one proves it is complete: strip *every* object it claims to guarantee (all non-unique
     * indexes on the bulk-synced tables and all four external-content FTS tables) from a current
     * database, heal, and require the full set back — each FTS table actually queryable, not just
     * present in sqlite_master.
     */
    @Test
    fun healSchemaRestoresEveryGuaranteedIndexAndFtsTable() {
        context.deleteDatabase(DB_NAME)
        val expectedIndexes = OwnTVDatabase.EXPECTED_NON_UNIQUE_INDEXES.values.flatten().map(::indexNameOf)
        val expectedFts = OwnTVDatabase.EXPECTED_FTS_TABLES.keys

        val current = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(current, "tv.own.owntv.core.database.OwnTVDatabase/$CURRENT_VERSION.json")
            current.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            expectedIndexes.forEach { current.execSQL("DROP INDEX IF EXISTS `$it`") }
            expectedFts.forEach { current.execSQL("DROP TABLE IF EXISTS `$it`") }
            current.version = CURRENT_VERSION
        } finally {
            current.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            // Opening at the current version runs no migration, so nothing has healed yet.
            expectedIndexes.forEach { assertMissing(sqlite, "index", it) }
            expectedFts.forEach { assertMissing(sqlite, "table", it) }

            withConnection(db) { OwnTVDatabase.healSchema(it) }

            expectedIndexes.forEach { assertIndexExists(sqlite, it) }
            expectedFts.forEach { fts ->
                assertTableExists(sqlite, fts)
                // A CREATE VIRTUAL TABLE that registered but is unusable (missing shadow tables,
                // content table mismatch) only shows up when something reads from it.
                countRows(sqlite, "SELECT COUNT(*) FROM `$fts`")
            }
            // Idempotent: the app runs this on every drifted open.
            withConnection(db) { OwnTVDatabase.healSchema(it) }
            expectedIndexes.forEach { assertIndexExists(sqlite, it) }
            assertCount(sqlite, "profiles", 1)
        } finally {
            db.close()
        }
    }

    /** `CREATE INDEX IF NOT EXISTS \`name\` ON …` -> `name`. */
    private fun indexNameOf(createSql: String) =
        createSql.substringAfter("IF NOT EXISTS `").substringBefore('`')

    private fun identityHashOf(version: Int): String {
        val asset = "tv.own.owntv.core.database.OwnTVDatabase/$version.json"
        val json = JSONObject(testContext.assets.open(asset).bufferedReader().use { it.readText() })
        return json.getJSONObject("database").getString("identityHash")
    }


    /**
     * v40 → v41: the matcher's normalized names become stored columns, and a time index appears.
     *
     * The upgrade path that matters is the common one: a database already full of guide rows, upgraded
     * in place. What is proved here is that the columns and indexes arrive, that existing rows are
     * backfilled with the same answer [EpgMatcher.normalizeForEpg] would have given, and — the part a
     * schema check cannot see — that no guide row is lost on the way.
     */
    @Test
    fun migrateVersion40To41_addsNormalizedColumnsAndBackfillsExistingChannels() {
        context.deleteDatabase(DB_NAME)
        bootstrapVersion40Database()

        val db = openWithAllMigrations()

        try {
            val sqlite = openForAssertions(db)
            assertColumnExists(sqlite, "epg_channels", "normName")
            assertColumnExists(sqlite, "epg_channels", "normId")
            assertIndexExists(sqlite, "index_epg_channels_normName")
            assertIndexExists(sqlite, "index_epg_programmes_startMs_stopMs")

            // Nothing was dropped on the way through.
            assertEquals(3L, countRows(sqlite, "SELECT COUNT(*) FROM epg_channels", emptyArray()))
            assertEquals(1L, countRows(sqlite, "SELECT COUNT(*) FROM epg_programmes", emptyArray()))

            // Backfilled to exactly what the matcher would compute.
            assertEquals(EpgMatcher.normalizeForEpg("BBC One HD"), normNameOf(sqlite, "bbc1"))
            assertEquals(EpgMatcher.normalizeForEpg("bbc1"), normIdOf(sqlite, "bbc1"))
            assertEquals(EpgMatcher.normalizeForEpg("ПЕРВЫЙ КАНАЛ"), normNameOf(sqlite, "perviy"))

            // A channel the feed never named keeps a null name but still gets its id normalized —
            // otherwise it would drop out of the picker's search.
            assertEquals(null, normNameOf(sqlite, "nameless"))
            assertEquals(EpgMatcher.normalizeForEpg("nameless"), normIdOf(sqlite, "nameless"))
        } finally {
            db.close()
        }
    }

    /**
     * v43 → v44, from the published baseline (core-1.0.57 ships v43). The remembered zoom / volume /
     * delay a user already has must survive: zoom and volume on the row, which v54 then gives its
     * playlist, and the delay on the stream's shared row, where v54 moves it. The new table and every
     * new column must exist, and a new quirk row must be writable.
     */
    @Test
    fun migrateVersion43To44_addsPlaybackQuirksAndPerPlaylistColumns_keepingPrefs() {
        context.deleteDatabase(DB_NAME)
        val db43 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db43, "tv.own.owntv.core.database.OwnTVDatabase/43.json")
            db43.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db43.execSQL(
                "INSERT INTO playback_prefs (profileId, contentKey, zoomMode, volumeBoost, audioDelayMs, updatedAt) " +
                    "VALUES (1, '10:LIVE:bbc-one', 'FILL', 130, 250, 5)",
            )
            db43.version = 43
        } finally {
            db43.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertTableExists(sqlite, "playback_quirks")
            assertIndexExists(sqlite, "index_playback_quirks_sourceId")
            assertIndexExists(sqlite, "index_playback_prefs_sourceId")
            listOf("sourceId", "audioLang", "subtitleLang").forEach { assertColumnExists(sqlite, "playback_prefs", it) }
            listOf("catchupTimezone", "catchupOffsetMin", "vodEnginePreference", "liveTuneTimeoutSecs", "httpReferer")
                .forEach { assertColumnExists(sqlite, "sources", it) }

            // The user's row came through, its playlist learned from its key, the track columns unknown.
            assertCount(sqlite, "playback_prefs", 1)
            sqlite.prepare("SELECT zoomMode, volumeBoost, sourceId, audioLang, subtitleLang FROM playback_prefs").use {
                assertTrue(it.step())
                assertEquals("FILL", it.getText(0))
                assertEquals(130L, it.getLong(1))
                assertEquals(10L, it.getLong(2))
                assertTrue(it.isNull(3))
                assertTrue(it.isNull(4))
            }
            // Its delay is the stream's now.
            assertCount(sqlite, "playback_quirks", 1)
            sqlite.prepare("SELECT sourceId, mediaType, audioDelayMs FROM playback_quirks WHERE contentKey = '10:LIVE:bbc-one'").use {
                assertTrue(it.step())
                assertEquals(10L, it.getLong(0))
                assertEquals("LIVE", it.getText(1))
                assertEquals(250L, it.getLong(2))
            }

            sqlite.execSQL(
                "INSERT INTO playback_quirks (contentKey, sourceId, mediaType, enginePin, audioOnly, audioDelayMs, updatedAt) " +
                    "VALUES ('10:LIVE:bbc-two', 10, 'LIVE', 'MPV', NULL, 250, 6)",
            )
            assertCount(sqlite, "playback_quirks", 2)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrateVersion44To45_addsOriginalLanguage_keepingCachedRows() {
        context.deleteDatabase(DB_NAME)
        val db44 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db44, "tv.own.owntv.core.database.OwnTVDatabase/44.json")
            db44.execSQL(
                "INSERT INTO metadata_cache (`key`, tmdbId, imdbId, type, title, year, overview, posterPath, backdropPath, " +
                    "rating, genresJson, castJson, trailerKey, logoPath, updatedAt, airDate) " +
                    "VALUES ('movie:496243', 496243, NULL, 'movie', 'Parasite', 2019, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 7, NULL)",
            )
            db44.version = 44
        } finally {
            db44.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertColumnExists(sqlite, "metadata_cache", "originalLanguage")
            // The cached row came through; its language is unknown until the title is played.
            assertCount(sqlite, "metadata_cache", 1)
            sqlite.prepare("SELECT title, originalLanguage FROM metadata_cache").use {
                assertTrue(it.step())
                assertEquals("Parasite", it.getText(0))
                assertTrue(it.isNull(1))
            }
        } finally {
            db.close()
        }
    }

    /**
     * v53 → v54 drops `playback_prefs.audioDelayMs`. A delay still in it moves to the stream's shared
     * row first: the newest one where two profiles disagree, never over a shared delay set more
     * recently, a stream-URL key included. A row that remembered only the delay goes; the rest stay.
     */
    @Test
    fun migrateVersion53To54_movesLeftoverDelays_thenDropsTheColumn() {
        context.deleteDatabase(DB_NAME)
        val db53 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db53, "tv.own.owntv.core.database.OwnTVDatabase/53.json")
            db53.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db53.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (2, 'Second', 1122867, 7, 0, NULL, 1)")
            val insert = "INSERT INTO playback_prefs (profileId, contentKey, zoomMode, volumeBoost, audioDelayMs, updatedAt, sourceId, audioLang, subtitleLang) VALUES "
            db53.execSQL(insert + "(1, '10:LIVE:a', 'FILL', NULL, 100, 5, 10, NULL, NULL)")
            db53.execSQL(insert + "(2, '10:LIVE:a', NULL, NULL, 300, 7, 10, NULL, NULL)")
            db53.execSQL(insert + "(1, '20:MOVIE:b', NULL, NULL, 50, 3, -1, NULL, NULL)")
            db53.execSQL(insert + "(1, 'http://example.test/1.ts', NULL, NULL, 70, 4, -1, 'de', NULL)")
            db53.execSQL(
                "INSERT INTO playback_quirks (contentKey, sourceId, mediaType, enginePin, audioOnly, audioDelayMs, updatedAt) " +
                    "VALUES ('20:MOVIE:b', 20, 'MOVIE', NULL, NULL, 999, 9)",
            )
            db53.version = 53
        } finally {
            db53.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertEquals(0L, countRows(sqlite, "SELECT COUNT(*) FROM pragma_table_info('playback_prefs') WHERE name = 'audioDelayMs'"))
            // Profile 1's zoom row and the URL-keyed row with a language stay; the two delay-only rows go.
            assertCount(sqlite, "playback_prefs", 2)
            sqlite.prepare("SELECT zoomMode, sourceId FROM playback_prefs WHERE profileId = 1 AND contentKey = '10:LIVE:a'").use {
                assertTrue(it.step())
                assertEquals("FILL", it.getText(0))
                assertEquals(10L, it.getLong(1))
            }
            fun quirk(key: String): Triple<Long, String, Long> =
                sqlite.prepare("SELECT sourceId, mediaType, audioDelayMs FROM playback_quirks WHERE contentKey = ?").use {
                    it.bindText(1, key)
                    assertTrue(key, it.step())
                    Triple(it.getLong(0), it.getText(1), it.getLong(2))
                }
            assertEquals(Triple(10L, "LIVE", 300L), quirk("10:LIVE:a"))
            assertEquals(Triple(20L, "MOVIE", 999L), quirk("20:MOVIE:b"))
            assertEquals(Triple(-1L, "LIVE", 70L), quirk("http://example.test/1.ts"))
        } finally {
            db.close()
        }
    }

    /** v54 → v55 adds `sources.catchupPreferHls`, off for a playlist that already exists. */
    @Test
    fun migrateVersion54To55_addsCatchupPreferHls_offForExistingPlaylists() {
        context.deleteDatabase(DB_NAME)
        val db54 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db54, "tv.own.owntv.core.database.OwnTVDatabase/54.json")
            db54.execSQL(
                "INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, " +
                    "livePrerollSecs, liveLatencyCustomSecs, maxConnections, maxConnectionsProbedAt, createdAt) " +
                    "VALUES (1, 'Panel', 'XTREAM', 'http://panel.test', 1, 1, 1, 0, 1, -1, -1, 0, 0, 1)",
            )
            db54.version = 54
        } finally {
            db54.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            sqlite.prepare("SELECT preferHls, catchupPreferHls FROM sources WHERE id = 1").use {
                assertTrue(it.step())
                assertEquals(1L, it.getLong(0))
                assertEquals(0L, it.getLong(1))
            }
        } finally {
            db.close()
        }
    }

    /**
     * v55 → v56 fills `nameKey` with the Unicode lowercase name, moves the A–Z indexes onto it and puts
     * the three name FTS tables on `unicode61`, so a lowercase Cyrillic query finds a capitalised name.
     */
    @Test
    fun migrateVersion55To56_fillsNameKeys_andSearchFoldsEveryAlphabet() {
        seedNamedContent(55)
        assertNameKeysAfterUpgrade()
    }

    /** The same upgrade from v54, the schema the last published core shipped. */
    @Test
    fun migrateVersion54To56_fillsNameKeys_andSearchFoldsEveryAlphabet() {
        seedNamedContent(54)
        assertNameKeysAfterUpgrade()
    }

    /** v56 → v57 adds `episodes.imageUrl`, empty for an episode that already exists; the row is kept. */
    @Test
    fun migrateVersion56To57_addsEpisodeImageUrl_keepingEpisodes() {
        context.deleteDatabase(DB_NAME)
        val db56 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db56, "tv.own.owntv.core.database.OwnTVDatabase/56.json")
            db56.execSQL(
                "INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, " +
                    "livePrerollSecs, liveLatencyCustomSecs, maxConnections, maxConnectionsProbedAt, createdAt) " +
                    "VALUES (1, 'Panel', 'XTREAM', 'http://panel.test', 1, 1, 1, 0, 0, -1, -1, 0, 0, 1)",
            )
            db56.execSQL("INSERT INTO series (id, sourceId, name, sortOrder) VALUES (1, 1, 'Show', 0)")
            db56.execSQL(
                "INSERT INTO episodes (id, seriesId, seasonNumber, episodeNumber, name, streamUrl, remoteId) " +
                    "VALUES (7, 1, 1, 2, 'Two', 'http://panel.test/e.mkv', '702')",
            )
            db56.version = 56
        } finally {
            db56.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            sqlite.prepare("SELECT name, remoteId, imageUrl FROM episodes WHERE id = 7").use {
                assertTrue(it.step())
                assertEquals("Two", it.getText(0))
                assertEquals("702", it.getText(1))
                assertTrue(it.isNull(2))
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun migrateVersion57To58_addsLocalProgressAndKeepsProfiles() {
        context.deleteDatabase(DB_NAME)
        context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null).use { previous ->
            executeSchemaQueries(previous, "tv.own.owntv.core.database.OwnTVDatabase/57.json")
            previous.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, createdAt) VALUES (9, 'Viewer', 0, 0, 0, 1)")
            previous.version = 57
        }
        val db = openWithAllMigrations()
        try {
            openForAssertions(db).use { sqlite ->
                sqlite.prepare("SELECT name FROM profiles WHERE id = 9").use {
                    assertTrue(it.step())
                    assertEquals("Viewer", it.getText(0))
                }
                sqlite.prepare("SELECT COUNT(*) FROM local_file_progress").use {
                    assertTrue(it.step())
                    assertEquals(0L, it.getLong(0))
                }
            }
        } finally {
            db.close()
        }
    }

    /** v58 → v59 adds the `(sourceId, categoryId)` count indexes; every catalogue row is kept. */
    @Test
    fun migrateVersion58To59_addsCategoryCountIndexes_keepingCatalogue() {
        seedCatalogueAt58()
        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            for (table in listOf("channels", "movies", "series")) {
                assertIndexExists(sqlite, "index_${table}_sourceId_categoryId")
                assertCount(sqlite, table, 1)
            }
        } finally {
            db.close()
        }
    }

    /** A v58 database from a build that numbered these indexes v58: it has them, but no `local_file_progress`. */
    @Test
    fun migrateVersion58To59_fromTheIndexesAsV58_addsLocalProgress() {
        seedCatalogueAt58 { db58 ->
            db58.execSQL("DROP TABLE local_file_progress")
            for (table in listOf("channels", "movies", "series")) {
                db58.execSQL("CREATE INDEX IF NOT EXISTS `index_${table}_sourceId_categoryId` ON `$table` (`sourceId`, `categoryId`)")
            }
        }
        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertCount(sqlite, "local_file_progress", 0)
            for (table in listOf("channels", "movies", "series")) {
                assertIndexExists(sqlite, "index_${table}_sourceId_categoryId")
                assertCount(sqlite, table, 1)
            }
        } finally {
            db.close()
        }
    }

    private fun seedCatalogueAt58(adjust: (android.database.sqlite.SQLiteDatabase) -> Unit = {}) {
        context.deleteDatabase(DB_NAME)
        val db58 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db58, "tv.own.owntv.core.database.OwnTVDatabase/58.json")
            db58.execSQL(
                "INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, " +
                    "livePrerollSecs, liveLatencyCustomSecs, maxConnections, maxConnectionsProbedAt, createdAt) " +
                    "VALUES (1, 'Panel', 'XTREAM', 'http://panel.test', 1, 1, 1, 0, 0, -1, -1, 0, 0, 1)",
            )
            db58.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, sortOrder) VALUES (4, 1, 'LIVE', 'News', 0)")
            db58.execSQL("INSERT INTO channels (id, sourceId, categoryId, name, streamUrl, sortOrder, catchup, catchupDays) VALUES (1, 1, 4, 'One', 'http://panel.test/1.ts', 0, 0, 0)")
            db58.execSQL("INSERT INTO movies (id, sourceId, name, streamUrl, sortOrder) VALUES (1, 1, 'Film', 'http://panel.test/m.mp4', 0)")
            db58.execSQL("INSERT INTO series (id, sourceId, name, sortOrder) VALUES (1, 1, 'Show', 0)")
            adjust(db58)
            db58.version = 58
        } finally {
            db58.close()
        }
    }

    @Test
    fun localFileProgressUsesProfileAndSizeAndPrunesExpiredRows() = runBlocking {
        val db = ownTVTestDatabase()
        try {
            db.useWriterConnection { connection ->
                connection.usePrepared("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, createdAt) VALUES (1, 'Viewer', 0, 0, 0, 1), (2, 'Guest', 0, 0, 0, 1)") {
                    it.step()
                }
            }
            val dao = db.localFileProgressDao()
            val store = tv.own.owntv.core.files.LocalFileProgressStore(dao)
            val file = tv.own.owntv.core.files.LocalFile("/movie.mp4", "movie.mp4", tv.own.owntv.core.files.LocalFileKind.VIDEO, 120)
            val current = tv.own.owntv.core.files.LocalFileProgress(1, file.location, 120, 10_000, 30_000, System.currentTimeMillis())
            store.save(current)
            dao.upsert(current.copy(path = "/old.mp4", updatedAt = 0))
            store.prune()
            val rows = store.observe(1).first()
            assertEquals(10_000L, store.resumePosition(rows, file))
            assertEquals(null, store.resumePosition(rows, file.copy(sizeBytes = 121)))
            assertTrue(store.observe(2).first().isEmpty())
            assertEquals(listOf(file.location), dao.observe(1, -1).first().map { it.path })
            store.save(current.copy(positionMs = 30_000))
            assertTrue(store.observe(1).first().isEmpty())
        } finally {
            db.close()
        }
    }

    private fun seedNamedContent(version: Int) {
        context.deleteDatabase(DB_NAME)
        val old = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(old, "tv.own.owntv.core.database.OwnTVDatabase/$version.json")
            old.execSQL(
                "INSERT INTO sources (id, name, type, url, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, " +
                    "livePrerollSecs, liveLatencyCustomSecs, maxConnections, maxConnectionsProbedAt, createdAt) " +
                    "VALUES (1, 'Panel', 'XTREAM', 'http://panel.test', 1, 1, 1, 0, 0, -1, -1, 0, 0, 1)",
            )
            val channel = "INSERT INTO channels (id, sourceId, name, streamUrl, sortOrder, catchup, catchupDays) VALUES "
            old.execSQL(channel + "(1, 1, 'ZDFneo', 'http://panel.test/1.ts', 0, 0, 0)")
            old.execSQL(channel + "(2, 1, 'arte', 'http://panel.test/2.ts', 1, 0, 0)")
            old.execSQL(channel + "(3, 1, 'Первый Канал', 'http://panel.test/3.ts', 2, 0, 0)")
            old.execSQL("INSERT INTO movies (id, sourceId, name, streamUrl, sortOrder) VALUES (1, 1, 'ОДИН ДОМА', 'http://panel.test/m.mp4', 0)")
            old.execSQL("INSERT INTO series (id, sourceId, name, sortOrder) VALUES (1, 1, 'Ἰλιάς', 0)")
            old.version = version
        } finally {
            old.close()
        }
    }

    private fun assertNameKeysAfterUpgrade() {
        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            fun texts(sql: String): List<String> = sqlite.prepare(sql).use { s ->
                buildList { while (s.step()) add(s.getText(0)) }
            }
            assertEquals(listOf("arte", "zdfneo", "первый канал"), texts("SELECT nameKey FROM channels ORDER BY nameKey"))
            assertEquals(listOf("один дома"), texts("SELECT nameKey FROM movies"))
            assertEquals(listOf("ἰλιάς"), texts("SELECT nameKey FROM series"))
            assertEquals(listOf("Первый Канал"), texts("SELECT name FROM channels WHERE id IN (SELECT rowid FROM channels_fts WHERE channels_fts MATCH 'первый*')"))
            assertEquals(listOf("ОДИН ДОМА"), texts("SELECT name FROM movies WHERE id IN (SELECT rowid FROM movies_fts WHERE movies_fts MATCH 'один*')"))
            listOf("index_channels_sourceId_nameKey", "index_channels_categoryId_nameKey", "index_movies_nameKey",
                "index_movies_sourceId_nameKey", "index_series_categoryId_nameKey").forEach { assertIndexExists(sqlite, it) }
            listOf("index_channels_sourceId_name", "index_movies_name", "index_series_categoryId_name")
                .forEach { assertIndexMissing(sqlite, it) }
        } finally {
            db.close()
        }
    }

    @Test
    fun migrateVersion45To46_dropsSoftwareDecode_keepingQuirkRows() {
        context.deleteDatabase(DB_NAME)
        val db45 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db45, "tv.own.owntv.core.database.OwnTVDatabase/45.json")
            db45.execSQL(
                "INSERT INTO playback_quirks (contentKey, sourceId, mediaType, enginePin, audioOnly, audioDelayMs, softwareDecode, updatedAt) " +
                    "VALUES ('10:LIVE:bbc-one', 10, 'LIVE', 'MPV', 1, 250, NULL, 6)",
            )
            db45.version = 45
        } finally {
            db45.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertEquals(0L, countRows(sqlite, "SELECT COUNT(*) FROM pragma_table_info('playback_quirks') WHERE name = 'softwareDecode'"))
            assertIndexExists(sqlite, "index_playback_quirks_sourceId")
            // The pin, the sound-only mark and the delay came through untouched.
            sqlite.prepare("SELECT enginePin, audioOnly, audioDelayMs FROM playback_quirks WHERE contentKey = '10:LIVE:bbc-one'").use {
                assertTrue(it.step())
                assertEquals("MPV", it.getText(0))
                assertEquals(1L, it.getLong(1))
                assertEquals(250L, it.getLong(2))
            }
        } finally {
            db.close()
        }
    }

    /** v46 is the public baseline (v5.0.4, core 1.0.61): its guide and user data must come through. */
    @Test
    fun migrateVersion46To47_addsEpgDetailsAndReminders_keepingGuideAndUserData() {
        context.deleteDatabase(DB_NAME)
        val db46 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db46, "tv.own.owntv.core.database.OwnTVDatabase/46.json")
            db46.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db46.execSQL("INSERT INTO content_order (profileId, mediaType, contextKey, itemId, position) VALUES (1, '${MediaType.LIVE.name}', '10:cat-live', 30, 0)")
            db46.execSQL(
                "INSERT INTO epg_programmes (sourceId, epgChannelId, startMs, stopMs, title, description, contentHash) " +
                    "VALUES (10, 'sky.cinema.family', 1000, 2000, 'Toy Story 4', 'Woody and friends', 42)",
            )
            db46.version = 46
        } finally {
            db46.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            listOf("categories", "year", "rating", "lengthMin", "episode").forEach { assertColumnExists(sqlite, "epg_programmes", it) }
            // The guide row came through as it was; its details stay empty until the next sync fills them.
            sqlite.prepare("SELECT title, description, contentHash, categories, year, rating, lengthMin, episode FROM epg_programmes").use {
                assertTrue(it.step())
                assertEquals("Toy Story 4", it.getText(0))
                assertEquals("Woody and friends", it.getText(1))
                assertEquals(42L, it.getLong(2))
                (3..7).forEach { col -> assertTrue(it.isNull(col)) }
            }
            assertCount(sqlite, "profiles", 1)
            assertCount(sqlite, "content_order", 1)

            assertTableExists(sqlite, "programme_reminders")
            assertIndexExists(sqlite, "index_programme_reminders_profileId")
            assertIndexExists(sqlite, "index_programme_reminders_startMs")
            assertIndexExists(sqlite, "index_programme_reminders_profileId_channelId_startMs")
            sqlite.execSQL("PRAGMA foreign_keys = ON")
            sqlite.execSQL(
                "INSERT INTO programme_reminders (profileId, channelId, channelName, epgChannelId, title, startMs, stopMs, leadMinutes, createdAt) " +
                    "VALUES (1, 259, 'Sky Cinema Family', 'sky.cinema.family', 'Toy Story 4', 1000, 2000, 5, 1)",
            )
            assertCount(sqlite, "programme_reminders", 1)
            // A deleted profile takes its reminders with it.
            sqlite.execSQL("DELETE FROM profiles WHERE id = 1")
            assertCount(sqlite, "programme_reminders", 0)
        } finally {
            db.close()
        }
    }

    /** v47 adds nothing a download depends on: every row, failed ones included, comes through with no reason. */
    @Test
    fun migrateVersion47To48_addsDownloadReason_keepingDownloads() {
        context.deleteDatabase(DB_NAME)
        val db47 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db47, "tv.own.owntv.core.database.OwnTVDatabase/47.json")
            db47.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
            db47.execSQL(
                "INSERT INTO downloads (profileId, mediaType, itemId, title, posterUrl, streamUrl, filePath, status, downloadedBytes, totalBytes, createdAt, updatedAt) " +
                    "VALUES (1, '${MediaType.MOVIE.name}', 30, 'Heat', NULL, 'http://example.test/30.mkv', '/x/Heat.mkv', 'FAILED', 250, 1000, 1, 2)",
            )
            db47.version = 47
        } finally {
            db47.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertColumnExists(sqlite, "downloads", "reason")
            assertColumnExists(sqlite, "downloads", "httpCode")
            sqlite.prepare("SELECT title, status, downloadedBytes, totalBytes, reason, httpCode FROM downloads").use {
                assertTrue(it.step())
                assertEquals("Heat", it.getText(0))
                assertEquals("FAILED", it.getText(1))
                assertEquals(250L, it.getLong(2))
                assertEquals(1000L, it.getLong(3))
                assertTrue(it.isNull(4))
                assertTrue(it.isNull(5))
            }
        } finally {
            db.close()
        }
    }

    /**
     * v49: the panel's time zone on the source and the M3U catch-up correction
     * on the channel. Existing rows come through whole and read "not known" (null / 0) — exactly what
     * builds the catch-up URLs they built before — until the next sync fills them.
     */
    @Test
    fun migrateVersion48To49_addsServerTimeZoneAndCatchupCorrection_keepingSourcesAndChannels() {
        context.deleteDatabase(DB_NAME)
        val db48 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db48, "tv.own.owntv.core.database.OwnTVDatabase/48.json")
            db48.execSQL(
                "INSERT INTO sources (id, name, type, url, username, password, syncLive, syncMovies, syncSeries, hlsSupported, " +
                    "preferHls, livePrerollSecs, liveLatencyCustomSecs, maxConnections, maxConnectionsProbedAt, createdAt, catchupTimezone) " +
                    "VALUES (10, 'Playlist', '${SourceType.XTREAM.name}', 'https://example.test', 'user', 'pass', 1, 1, 1, 0, " +
                    "0, -1, -1, 1, 0, 2, 'MANUAL')",
            )
            db48.execSQL(
                "INSERT INTO channels (id, sourceId, name, streamUrl, remoteId, sortOrder, catchup, catchupDays, catchupType, contentHash) " +
                    "VALUES (30, 10, 'News', 'https://example.test/live.ts', 'ch-30', 0, 1, 7, 'shift', 42)",
            )
            db48.version = 48
        } finally {
            db48.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertColumnExists(sqlite, "sources", "serverTimeZone")
            assertColumnExists(sqlite, "channels", "catchupCorrectionMin")
            sqlite.prepare("SELECT name, maxConnections, catchupTimezone, serverTimeZone FROM sources").use {
                assertTrue(it.step())
                assertEquals("Playlist", it.getText(0))
                assertEquals(1L, it.getLong(1))
                assertEquals("MANUAL", it.getText(2))
                assertTrue(it.isNull(3))
            }
            sqlite.prepare("SELECT name, catchupDays, catchupType, contentHash, catchupCorrectionMin FROM channels").use {
                assertTrue(it.step())
                assertEquals("News", it.getText(0))
                assertEquals(7L, it.getLong(1))
                assertEquals("shift", it.getText(2))
                // Unchanged hash: the next resync must not rewrite every channel.
                assertEquals(42L, it.getLong(3))
                assertEquals(0L, it.getLong(4))
            }
            sqlite.execSQL("UPDATE sources SET serverTimeZone = 'Europe/London' WHERE id = 10")
            sqlite.execSQL("UPDATE channels SET catchupCorrectionMin = -60 WHERE id = 30")
        } finally {
            db.close()
        }
    }

    /**
     * v50: the guide's (sourceId) and (sourceId, epgChannelId) indexes are dropped. Every programme
     * comes through untouched, hash included (a changed hash would rewrite the guide on the next sync),
     * and the natural key that now serves those reads is still there.
     */
    @Test
    fun migrateVersion49To50_dropsRedundantGuideIndexes_keepingProgrammes() {
        context.deleteDatabase(DB_NAME)
        val db49 = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db49, "tv.own.owntv.core.database.OwnTVDatabase/49.json")
            db49.execSQL(
                "INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description, contentHash) " +
                    "VALUES (10, -1, 'news', 1000, 2000, 'News One', 'A', 77)",
            )
            db49.version = 49
        } finally {
            db49.close()
        }

        val db = openWithAllMigrations()
        try {
            val sqlite = openForAssertions(db)
            assertIndexMissing(sqlite, "index_epg_programmes_sourceId")
            assertIndexMissing(sqlite, "index_epg_programmes_sourceId_epgChannelId")
            assertIndexExists(sqlite, "index_epg_programmes_natural_key")
            sqlite.prepare("SELECT id, epgChannelId, title, contentHash FROM epg_programmes WHERE sourceId = -1").use {
                assertTrue(it.step())
                assertEquals(10L, it.getLong(0))
                assertEquals("news", it.getText(1))
                assertEquals("News One", it.getText(2))
                assertEquals(77L, it.getLong(3))
            }
        } finally {
            db.close()
        }
    }

    private fun normNameOf(db: SQLiteConnection, epgChannelId: String): String? =
        db.prepare("SELECT normName FROM epg_channels WHERE epgChannelId = ?").use {
            it.bindText(1, epgChannelId)
            if (it.step() && !it.isNull(0)) it.getText(0) else null
        }

    private fun normIdOf(db: SQLiteConnection, epgChannelId: String): String? =
        db.prepare("SELECT normId FROM epg_channels WHERE epgChannelId = ?").use {
            it.bindText(1, epgChannelId)
            if (it.step() && !it.isNull(0)) it.getText(0) else null
        }

    private fun bootstrapVersion40Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/40.json")
            db.execSQL(
                "INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName, iconUrl) VALUES " +
                    "(1, -3, 'bbc1', 'BBC One HD', NULL), " +
                    "(2, -3, 'perviy', 'ПЕРВЫЙ КАНАЛ', NULL), " +
                    "(3, -3, 'nameless', NULL, NULL)",
            )
            db.execSQL(
                "INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description, contentHash) " +
                    "VALUES (1, -3, 'bbc1', 1000, 2000, 'Programme', NULL, 0)",
            )
            db.version = 40
        } finally {
            db.close()
        }
    }

    private fun assertMissing(db: SQLiteConnection, type: String, name: String) {
        assertEquals(
            "$type $name should not exist yet",
            0L,
            countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = ? AND name = ?", arrayOf<Any?>(type, name)),
        )
    }

    private fun openWithAllMigrations() = Room.databaseBuilder(context, OwnTVDatabase::class.java, DB_NAME)
        .addMigrations(*OwnTVDatabase.ALL_MIGRATIONS)
        // Mirrors databaseModule — and it must be the SAME engine, not merely the driver API.
        // Android's own engine intercepts a bare `BEGIN` / `COMMIT` and maps it onto its
        // transaction API; the bundled one hands it to SQLite, which refuses a transaction inside
        // a transaction. A migration issuing its own BEGIN therefore passed here and crashed every
        // launch on a real phone, which is exactly the upgrade this file exists to prove.
        .setDriver(BundledSQLiteDriver())
        .allowMainThreadQueries()
        .build()

    private fun bootstrapVersion2Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/2.json")
            seedVersion2Data(db)
            db.version = 2
        } finally {
            db.close()
        }
    }

    private fun bootstrapVersion7Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/7.json")
            seedVersion7Data(db)
            db.version = 7
        } finally {
            db.close()
        }
    }

    private fun bootstrapVersion29Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/29.json")
            db.execSQL(
                "INSERT INTO sources (id, name, type, url, username, password, mac, " +
                    "stalkerSerialNumber, stalkerDeviceId, stalkerDeviceId2, stalkerSignature, " +
                    "userAgent, epgUrl, syncLive, syncMovies, syncSeries, hlsSupported, preferHls, " +
                    "livePrerollSecs, maxConnections, createdAt, lastSyncAt) VALUES " +
                    "(10, 'Source A', '${SourceType.XTREAM.name}', 'https://a.example', NULL, NULL, NULL, " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, 1, 1, 1, 0, 0, -1, 0, 1, NULL), " +
                    "(11, 'Source B', '${SourceType.XTREAM.name}', 'https://b.example', NULL, NULL, NULL, " +
                    "NULL, NULL, NULL, NULL, NULL, NULL, 1, 1, 1, 0, 0, -1, 0, 1, NULL)",
            )
            db.version = 29
        } finally {
            db.close()
        }
    }

    /** A completed, eligible refresh. The attempt fields are explicit because [TrendingDao] rejects a
     *  replacement that does not describe a successful attempt — they default to "never attempted". */
    private fun trendingState(sourceId: Long, generationId: String) = TrendingSnapshotEntity(
        sourceId = sourceId,
        status = TrendingSnapshotStatus.ELIGIBLE,
        metadataLanguage = "de-DE",
        refreshedAt = 1_000,
        candidateFetchedAt = 900,
        generationId = generationId,
        itemCount = 5,
        matchedItemCount = 5,
        lastAttemptAt = 1_000,
        lastAttemptStatus = TrendingAttemptStatus.SUCCESS,
    )

    private fun trendingItems(sourceId: Long, generationId: String, titlePrefix: String) =
        (0 until 5).map { position ->
            val mediaType = if (position % 2 == 0) MediaType.MOVIE else MediaType.SERIES
            TrendingItemEntity(
                sourceId = sourceId,
                position = position,
                tmdbId = 1_000 + position,
                mediaType = mediaType,
                trendingRank = position + 1,
                providerItemId = 2_000L + position,
                providerRemoteId = "remote-$position",
                providerStableKey = "remote-$position",
                providerRawName = "$titlePrefix ${position + 1}",
                canonicalTitle = "$titlePrefix ${position + 1}",
                providerLanguage = "DE",
                advertisedQuality = "FHD",
                advertisedCapabilities = null,
                localizedTitle = "$titlePrefix ${position + 1}",
                originalTitle = null,
                year = 2026,
                overview = null,
                posterPath = null,
                backdropPath = null,
                rating = 8.0,
                trailerKey = null,
                generationId = generationId,
                refreshedAt = 1_000,
            )
        }

    private fun bootstrapVersion3Database() {
        val db = context.openOrCreateDatabase(DB_NAME, Context.MODE_PRIVATE, null)
        try {
            executeSchemaQueries(db, "tv.own.owntv.core.database.OwnTVDatabase/3.json")
            seedVersion3Data(db)
            db.version = 3
        } finally {
            db.close()
        }
    }

    /** Representative v3.2.0 user data (column lists match 3.json exactly). */
    private fun seedVersion3Data(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
        db.execSQL("INSERT INTO sources (id, name, type, url, username, password, userAgent, epgUrl, createdAt, lastSyncAt) VALUES (10, 'Playlist', '${SourceType.XTREAM.name}', 'https://example.test', 'user', 'pass', NULL, NULL, 2, 3)")
        db.execSQL("INSERT INTO profile_source (profileId, sourceId) VALUES (1, 10)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (20, 10, '${MediaType.LIVE.name}', 'Live', 'cat-live', 0)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (21, 10, '${MediaType.MOVIE.name}', 'Movies', 'cat-movies', 1)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (22, 10, '${MediaType.SERIES.name}', 'Series', 'cat-series', 2)")
        db.execSQL(
            "INSERT INTO channels (id, sourceId, categoryId, name, logoUrl, streamUrl, epgChannelId, number, remoteId, sortOrder, catchup, catchupDays, catchupSource) " +
                "VALUES (30, 10, 20, 'News', 'https://example.test/logo.png', 'https://example.test/live.m3u8', 'news-epg', 1, 'ch-30', 0, 1, 7, 'default')",
        )
        db.execSQL(
            "INSERT INTO movies (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, durationSecs, plot, streamUrl, containerExt, remoteId, addedAt, sortOrder) " +
                "VALUES (40, 10, 21, 'Movie One', 'https://example.test/movie.jpg', NULL, 2026, 8.1, 7200, 'Plot', 'https://example.test/movie.mp4', 'mp4', 'movie-40', 4, 0)",
        )
        db.execSQL(
            "INSERT INTO series (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, plot, remoteId, sortOrder) " +
                "VALUES (50, 10, 22, 'Show One', 'https://example.test/show.jpg', NULL, 2026, 8.4, 'Plot', 'series-50', 0)",
        )
        db.execSQL("INSERT INTO seasons (id, seriesId, seasonNumber, name, remoteId) VALUES (60, 50, 1, 'Season 1', 'season-1')")
        db.execSQL(
            "INSERT INTO episodes (id, seriesId, seasonId, seasonNumber, episodeNumber, name, plot, streamUrl, durationSecs, containerExt, remoteId) " +
                "VALUES (70, 50, 60, 1, 1, 'Episode 1', NULL, 'https://example.test/episode1.mp4', 3600, 'mp4', 'episode-70')",
        )
        db.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (80, 1, '${MediaType.LIVE.name}', 30, 100)")
        db.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (81, 1, '${MediaType.MOVIE.name}', 40, 101)")
        db.execSQL("INSERT INTO favorites (id, profileId, mediaType, itemId, addedAt) VALUES (82, 1, '${MediaType.SERIES.name}', 50, 102)")
        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (85, 1, '${MediaType.MOVIE.name}', 40, 110)")
        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (90, 1, '${MediaType.MOVIE.name}', 40, 120000, 7200000, 200)")
        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (91, 1, '${MediaType.EPISODE.name}', 70, 150000, 3600000, 201)")
        db.execSQL("INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (1, -1, 'news', 'News')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (10, -1, 'news', 1000, 2000, 'News One', 'A')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (11, -1, 'news', 1000, 2000, 'News Duplicate', 'B')")
    }

    private fun executeSchemaQueries(db: SQLiteDatabase, assetPath: String) {
        val json = JSONObject(testContext.assets.open(assetPath).bufferedReader().use { it.readText() })
        val database = json.getJSONObject("database")
        val entities = database.getJSONArray("entities")
        for (entityIndex in 0 until entities.length()) {
            val entity = entities.getJSONObject(entityIndex)
            val tableName = entity.getString("tableName")
            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", tableName))
            val indices = entity.optJSONArray("indices") ?: continue
            for (index in 0 until indices.length()) {
                db.execSQL(indices.getJSONObject(index).getString("createSql").replace("\${TABLE_NAME}", tableName))
            }
        }
        val setupQueries = database.getJSONArray("setupQueries")
        for (index in 0 until setupQueries.length()) {
            db.execSQL(setupQueries.getString(index))
        }
    }

    private fun seedVersion2Data(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO profiles (id, name, avatarColor, avatarId, isKids, pinHash, createdAt) VALUES (1, 'Primary', 1122867, 7, 0, NULL, 1)")
        db.execSQL("INSERT INTO sources (id, name, type, url, username, password, userAgent, epgUrl, createdAt, lastSyncAt) VALUES (10, 'Playlist', '${SourceType.XTREAM.name}', 'https://example.test', 'user', 'pass', NULL, NULL, 2, 3)")
        db.execSQL("INSERT INTO profile_source (profileId, sourceId) VALUES (1, 10)")

        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (20, 10, '${MediaType.LIVE.name}', 'Live', 'cat-live', 0)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (21, 10, '${MediaType.MOVIE.name}', 'Movies', 'cat-movies', 1)")
        db.execSQL("INSERT INTO categories (id, sourceId, mediaType, name, remoteId, sortOrder) VALUES (22, 10, '${MediaType.SERIES.name}', 'Series', 'cat-series', 2)")

        db.execSQL("INSERT INTO channels (id, sourceId, categoryId, name, logoUrl, streamUrl, epgChannelId, number, remoteId, sortOrder) VALUES (30, 10, 20, 'News', 'https://example.test/logo.png', 'https://example.test/live.m3u8', 'news-epg', 1, 'ch-30', 0)")
        db.execSQL("INSERT INTO movies (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, durationSecs, plot, streamUrl, containerExt, remoteId, addedAt, sortOrder) VALUES (40, 10, 21, 'Movie One', 'https://example.test/movie.jpg', NULL, 2026, 8.1, 7200, 'Plot', 'https://example.test/movie.mp4', 'mp4', 'movie-40', 4, 0)")
        db.execSQL("INSERT INTO series (id, sourceId, categoryId, name, posterUrl, backdropUrl, year, rating, plot, remoteId, sortOrder) VALUES (50, 10, 22, 'Series One', 'https://example.test/show.jpg', NULL, 2026, 8.4, 'Plot', 'series-50', 0)")
        db.execSQL("INSERT INTO seasons (id, seriesId, seasonNumber, name, remoteId) VALUES (60, 50, 1, 'Season 1', 'season-1')")
        db.execSQL("INSERT INTO episodes (id, seriesId, seasonId, seasonNumber, episodeNumber, name, plot, streamUrl, durationSecs, containerExt, remoteId) VALUES (70, 50, 60, 1, 1, 'Episode 1', 'Plot', 'https://example.test/episode1.mp4', 3600, 'mp4', 'episode-70')")

        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (80, 1, '${MediaType.LIVE.name}', 30, 100)")
        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (81, 1, '${MediaType.MOVIE.name}', 40, 101)")
        db.execSQL("INSERT INTO watch_history (id, profileId, mediaType, itemId, watchedAt) VALUES (82, 1, '${MediaType.SERIES.name}', 50, 102)")

        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (90, 1, '${MediaType.MOVIE.name}', 40, 120000, 7200000, 200)")
        db.execSQL("INSERT INTO playback_progress (id, profileId, mediaType, itemId, positionMs, durationMs, updatedAt) VALUES (91, 1, '${MediaType.EPISODE.name}', 70, 150000, 3600000, 201)")
    }

    private fun seedVersion7Data(db: SQLiteDatabase) {
        db.execSQL("INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (1, -1, 'news', 'News')")
        db.execSQL("INSERT INTO epg_channels (id, sourceId, epgChannelId, displayName) VALUES (2, -1, 'sports', 'Sports')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (10, -1, 'news', 1000, 2000, 'News One', 'A')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (11, -1, 'news', 1000, 2000, 'News Duplicate', 'B')")
        db.execSQL("INSERT INTO epg_programmes (id, sourceId, epgChannelId, startMs, stopMs, title, description) VALUES (12, -1, 'sports', 3000, 4000, 'Sports One', 'C')")
    }

    private fun assertTableExists(db: SQLiteConnection, table: String) {
        assertEquals(1L, countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?", arrayOf<Any?>(table)))
    }

    private fun assertIndexExists(db: SQLiteConnection, index: String) {
        assertEquals(1L, countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf<Any?>(index)))
    }

    private fun assertIndexMissing(db: SQLiteConnection, index: String) {
        assertEquals(0L, countRows(db, "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = ?", arrayOf<Any?>(index)))
    }

    private fun assertColumnExists(db: SQLiteConnection, table: String, column: String) {
        assertEquals(
            1L,
            countRows(
                db,
                "SELECT COUNT(*) FROM pragma_table_info('$table') WHERE name = ?",
                arrayOf<Any?>(column),
            ),
        )
    }

    private fun assertColumnValue(db: SQLiteConnection, table: String, column: String, rowId: Long, expected: Long?) {
        db.prepare("SELECT `$column` FROM `$table` WHERE id = ?").use { statement ->
            statement.bindLong(1, rowId)
            if (!statement.step()) throw AssertionError("Row $rowId not found in $table")
            val actual = if (statement.isNull(0)) null else statement.getLong(0)
            assertEquals(expected, actual)
        }
    }

    private fun assertCount(db: SQLiteConnection, table: String, expected: Long) {
        assertEquals(expected, countRows(db, "SELECT COUNT(*) FROM `$table`"))
    }

    private fun countRows(db: SQLiteConnection, sql: String, args: Array<Any?> = emptyArray()): Long {
        db.prepare(sql).use { statement ->
            // Binds are 1-based on the driver API; only text and long appear in this file.
            args.forEachIndexed { i, arg ->
                when (arg) {
                    null -> statement.bindNull(i + 1)
                    is Long -> statement.bindLong(i + 1, arg)
                    is Int -> statement.bindInt(i + 1, arg)
                    else -> statement.bindText(i + 1, arg.toString())
                }
            }
            if (!statement.step()) return 0L
            return statement.getLong(0)
        }
    }

    /**
     * A driver connection to the test database file.
     *
     * Production configures a SQLiteDriver, and `RoomDatabase.openHelper` throws once one is set — so
     * this test can no longer reach the file that way, and it should not want to: the driver path
     * is the one users run. Room's public `useWriterConnection`
     * hands back a `Transactor`, which is not a `SQLiteConnection`, so the schema assertions open
     * their own connection to the same file instead.
     */
    /**
     * A driver connection to the migrated database.
     *
     * **Room opens lazily, and touching a connection is what runs the migration chain.** The old
     * code got that for free from `db.openHelper.readableDatabase`; a raw `driver.open(path)` does
     * not — it opens the file exactly as it was on disk. Porting this test to the driver API
     * without the line below made nine of eleven tests read a pre-migration database and report
     * `v2 did not reach the current version expected:<42> but was:<2>`.
     */
    private fun openForAssertions(db: OwnTVDatabase): SQLiteConnection {
        runBlocking { db.useWriterConnection { } }
        val connection = BundledSQLiteDriver().open(context.getDatabasePath(DB_NAME).absolutePath)
        // Foreign keys are OFF by default on a bare SQLite connection; Room turns them on for its
        // own. Without this the cascade assertions silently pass their DELETE and then find the
        // child rows still present — which is how the port first failed, reporting a trending
        // snapshot count of 2 where 1 was expected.
        connection.execSQL("PRAGMA foreign_keys=ON")
        // Room's own connection can still hold the write lock for a moment after opening; a bare
        // connection would answer "database is locked" at once instead of waiting for it.
        connection.execSQL("PRAGMA busy_timeout=5000")
        return connection
    }

    /** `SQLiteConnection` has no `.version`; the schema version is PRAGMA user_version. */
    private fun userVersionOf(db: SQLiteConnection): Int =
        db.prepare("PRAGMA user_version").use { if (it.step()) it.getInt(0) else -1 }

    private fun <R> withConnection(db: OwnTVDatabase, block: (SQLiteConnection) -> R): R =
        openForAssertions(db).use(block)

    companion object {
        private const val DB_NAME = "owntv-migration-test.db"

        /**
         * The end of the migration chain, not a hand-kept number: as a constant this fell three
         * versions behind, and a stale value here does not fail loudly — it quietly stops testing the
         * newest hops, which are exactly the ones nobody has upgraded across yet.
         *
         * `@Database(version = …)` cannot be read back (Room's annotation is not retained at runtime),
         * but this is the better source anyway, because it is self-checking: if the chain ever stops
         * short of the entity version, [everyExportedSchemaVersionMigratesToCurrent] fails on the
         * version it actually reached instead of silently agreeing with itself.
         */
        private val CURRENT_VERSION = OwnTVDatabase.ALL_MIGRATIONS.maxOf { it.endVersion }

        /**
         * Every version with an exported schema that a real database can be sitting at.
         * Deliberate omissions:
         *  - 1 and 8 were never exported, so no database can be reconstructed at them.
         *  - 5 exists on disk but was never public and has no migration out of it (MIGRATION_4_6
         *    jumps over it); see [migration4to6IsANoOpBecauseVersion5WasNeverPublic].
         */
        /** Exported by no release; see [MIGRATABLE_START_VERSIONS]. */
        private val WITHDRAWN_VERSIONS = setOf(37)

        /**
         * Versions a user could actually be upgrading from.
         *
         * 5 and 8 never shipped, and neither did **37**: that version was withdrawn mid-development
         * after it had already run on a test device, and the change was reissued as v38 — so no
         * `37.json` was ever exported. Leaving it in this range made the whole sweep die with
         * `FileNotFoundException: …/37.json`, which meant the one test guarding against wiping a
         * user's profiles and history could not finish. Derived from the schemas that exist rather
         * than from a hand-written range, so the next withdrawn version cannot repeat this.
         */
        private val MIGRATABLE_START_VERSIONS =
            (listOf(2, 3, 4, 6, 7, 9) + (10 until CURRENT_VERSION)) - WITHDRAWN_VERSIONS

    }
}
