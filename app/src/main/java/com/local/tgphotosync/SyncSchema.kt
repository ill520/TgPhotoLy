package com.local.tgphotosync

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** 新装和升级共用的建表、迁移入口。事务和并发打开仍由 SyncDbHelper 负责。 */
internal object SyncSchema {
    const val VERSION = 25
    private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    fun create(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE media_records (
                media_id TEXT PRIMARY KEY,
                file_name TEXT,
                status TEXT NOT NULL,
                detail TEXT,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        createChannelState(db)
        createSyncLog(db)
        createPendingDelivery(db)
        createPendingArchiveMembers(db)
        addLogScopes(db)
        addPendingDiagnostic(db)
        addNumericTargetFlag(db)
        addFileRevisions(db)
        createMediaTraceTable(db)
        addDeveloperLog(db)
        addMediaTraceOrigin(db)
        limitUploadEvents(db)
        createGalleryReviewTables(db)
        addGalleryDeliveryPlans(db)
        addGalleryAlertTarget(db)
        createLiveGalleryQueue(db)
        addLiveCompressDeferral(db)
        createRecordingLedger(db)
        createCloudLedger(db)
    }

    fun upgrade(db: SQLiteDatabase, oldVersion: Int) {
        if (oldVersion < 3) {
            createChannelState(db)
            if (oldVersion == 2) migrateChannelState(db)
        }
        if (oldVersion < 4) {
            createSyncLog(db)
            db.execSQL(
                """
                INSERT INTO sync_log (media_id, file_name, status, detail, updated_at)
                SELECT media_id, file_name, status, detail, updated_at FROM media_records
                WHERE status IN ('ok', 'skip', 'fail')
                  AND NOT (status = 'fail' AND detail IS '手动停止')
                ORDER BY updated_at, media_id
                """.trimIndent()
            )
        }
        if (oldVersion < 5) createPendingDelivery(db)
        if (oldVersion < 6) createPendingArchiveMembers(db)
        if (oldVersion < 7) addLogScopes(db)
        if (oldVersion < 8) addPendingDiagnostic(db)
        if (oldVersion < 9) {
            addNumericTargetFlag(db)
            // 已被明确拒收的请求可安全重试。保留原始日志与手工核对中的发送。
            db.execSQL("""
                UPDATE media_records SET status = 'retry' WHERE status = 'fail' AND (
                    detail LIKE '[TG-401] %' OR detail LIKE '[TG-404] %' OR
                    detail LIKE '[MEDIA-CHANGED] %' OR detail LIKE '[MEDIA-EMPTY] %'
                )
            """.trimIndent())
        }
        if (oldVersion < 10) {
            addFileRevisions(db)
            // v9 没有保存尝试时的修订，升级后给这些可恢复项一次重新核验的机会。
            db.execSQL("UPDATE media_records SET status = 'retry' WHERE status = 'fail' AND " +
                "(detail LIKE '[MEDIA-CHANGED] %' OR detail LIKE '[MEDIA-EMPTY] %')")
        }
        if (oldVersion < 11) createMediaTraceTable(db)
        if (oldVersion < 12) {
            addDeveloperLog(db)
            db.execSQL("""INSERT INTO developer_upload_events(media_id, scope, status, stage, event_at)
                SELECT media_id, log_scope, 'retry', 'queued_retry', 0 FROM media_records WHERE status='retry'""")
        }
        if (oldVersion < 13) addMediaTraceOrigin(db)
        if (oldVersion < 14) {
            // 旧版仅在目标级拒绝的明细末尾附加年份，此时分割线后的原文件尚未提交。
            db.execSQL("""UPDATE media_records SET status='retry' WHERE status='fail' AND (
                detail LIKE '[TG-403] 分割线发送失败（HTTP %，Telegram 403）：%（% 年）'
                OR detail LIKE '[TG-400] 分割线发送失败（HTTP %，Telegram 400）：%（% 年）'
            )""")
        }
        if (oldVersion < 15) limitUploadEvents(db)
        if (oldVersion < 16) {
            createGalleryReviewTables(db)
            requeueOversizedMedia(db)
        }
        if (oldVersion < 18) {
            addGalleryDeliveryPlans(db)
            // 旧版没有记录究竟哪个目标在请求体未写完时断开。只重新检查已冻结的
            // 数字目标计划，已确认项不再排队，任何未知回执留给人工核对。
            db.execSQL("""UPDATE media_records SET status='retry' WHERE status='fail' AND log_scope='realtime'
                AND detail LIKE '[NET-BODY] %'
                AND EXISTS(SELECT 1 FROM gallery_target_delivery t WHERE t.media_id=media_records.media_id AND t.confirmed_at IS NULL)
                AND NOT EXISTS(SELECT 1 FROM pending_delivery p WHERE p.media_id=media_records.media_id)
                AND NOT EXISTS(SELECT 1 FROM pending_archive_members m WHERE m.media_id=media_records.media_id)""")
        }
        if (oldVersion < 19) {
            addGalleryAlertTarget(db)
            recoverRejectedGalleryCaptions(db)
        }
        if (oldVersion < 20) {
            createLiveGalleryQueue(db)
            migrateChangedLiveCheckpoints(db)
        }
        if (oldVersion == 20) {
            db.execSQL("ALTER TABLE live_send_queue ADD COLUMN original_modified INTEGER")
            db.execSQL("ALTER TABLE live_send_queue ADD COLUMN content_digest TEXT")
            createLiveRevisionIndex(db)
        }
        if (oldVersion < 22) addLiveCompressDeferral(db)
        // 23：恢复录音同步，只新增录音发送记录表。
        if (oldVersion < 23) createRecordingLedger(db)
        // 24：保存取回凭证，只新增两张表。升级前已发送的内容没有凭证，可用「查找以前发过的内容」补录。
        if (oldVersion < 24) createCloudLedger(db)
        // 25：取消 3.5 GiB 上限，表结构不变。以前因太大跳过的文件重新排队，已送达或待核对的不动。
        if (oldVersion in 16..24) requeueOversizedMedia(db)
        if (oldVersion in 23..24) db.execSQL("""UPDATE recording_deliveries SET state='unconfirmed', attempts=0
            WHERE state='skipped' AND detail LIKE '%3.5 GiB%'""")
        // 旧版把分卷文件的校验值误存成空内容的校验值，重试时会被当成原件已变化。清空后按实际内容重新登记。
        if (oldVersion in 20..24) db.execSQL("""UPDATE live_send_queue SET retired_revision=NULL, content_digest=NULL
            WHERE retired_revision='$EMPTY_SHA256'""")
    }

    private fun requeueOversizedMedia(db: SQLiteDatabase) {
        db.execSQL("""UPDATE media_records SET status='retry'
            WHERE status='skip' AND detail LIKE '[MEDIA-SIZE] %'
              AND NOT EXISTS (SELECT 1 FROM sync_log l WHERE l.media_id=media_records.media_id AND l.status='ok')
              AND NOT EXISTS (SELECT 1 FROM pending_delivery p WHERE p.media_id=media_records.media_id)
              AND NOT EXISTS (SELECT 1 FROM pending_archive_members a WHERE a.media_id=media_records.media_id)""")
    }

    private fun addGalleryAlertTarget(db: SQLiteDatabase) {
        val existing = db.rawQuery("PRAGMA table_info(sync_log)", null).use { columns ->
            val name = columns.getColumnIndexOrThrow("name")
            generateSequence { if (columns.moveToNext()) columns.getString(name) else null }.toSet()
        }
        if ("alert_target_key" !in existing) db.execSQL("ALTER TABLE sync_log ADD COLUMN alert_target_key TEXT")
        if ("alert_dismissed" !in existing) db.execSQL("ALTER TABLE sync_log ADD COLUMN alert_dismissed INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS gallery_alert_item ON sync_log(media_id,log_scope,status,alert_target_key,log_id)")
    }

    private fun addGalleryDeliveryPlans(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS gallery_target_delivery (
            media_id TEXT NOT NULL, channel_key TEXT NOT NULL, confirmed_at INTEGER,
            PRIMARY KEY(media_id, channel_key))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS gallery_target_failure (
            media_id TEXT NOT NULL, channel_key TEXT NOT NULL, detail TEXT NOT NULL, updated_at INTEGER NOT NULL,
            PRIMARY KEY(media_id, channel_key))""")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS gallery_retry_failed_targets AFTER UPDATE OF status ON media_records
            WHEN OLD.status='fail' AND NEW.status='retry'
            BEGIN DELETE FROM gallery_target_failure WHERE media_id=NEW.media_id; END""")
        // v17 限制每个接收方只能有一条回执，单改内存队列仍会在写下一条时发生唯一约束冲突。
        if (db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='index' AND name='pending_media_target'", null)
                .use { it.moveToFirst() }) return
        val targetScoped = db.rawQuery("PRAGMA table_info(pending_delivery)", null).use { columns ->
            val name = columns.getColumnIndexOrThrow("name")
            generateSequence { if (columns.moveToNext()) columns.getString(name) else null }.any { it == "target_scoped" }
        }
        val lastId = db.rawQuery("SELECT seq FROM sqlite_sequence WHERE name='pending_delivery'", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0
        }
        db.execSQL("DROP TRIGGER IF EXISTS pending_media_not_archived")
        db.execSQL("DROP TRIGGER IF EXISTS pending_archive_member_not_already_held")
        db.execSQL("""CREATE TABLE pending_delivery_v18 (
            id INTEGER PRIMARY KEY AUTOINCREMENT, media_id TEXT NOT NULL, file_name TEXT NOT NULL,
            channel_key TEXT NOT NULL, send_date TEXT NOT NULL, divider INTEGER NOT NULL CHECK(divider IN (0,1)),
            updated_at INTEGER NOT NULL, log_scope TEXT NOT NULL DEFAULT 'legacy'
                CHECK(log_scope IN ('legacy','history','realtime')),
            diagnostic TEXT, numeric_target INTEGER NOT NULL DEFAULT 0,
            target_scoped INTEGER NOT NULL DEFAULT 0 CHECK(target_scoped IN (0,1)))""")
        val fields = "id,media_id,file_name,channel_key,send_date,divider,updated_at,log_scope,diagnostic,numeric_target" +
            if (targetScoped) ",target_scoped" else ""
        db.execSQL("INSERT INTO pending_delivery_v18($fields) SELECT $fields FROM pending_delivery")
        db.execSQL("DROP TABLE pending_delivery")
        db.execSQL("ALTER TABLE pending_delivery_v18 RENAME TO pending_delivery")
        db.execSQL("UPDATE sqlite_sequence SET seq=max(seq,?) WHERE name='pending_delivery'", arrayOf(lastId))
        db.execSQL("INSERT INTO sqlite_sequence SELECT 'pending_delivery',? WHERE NOT EXISTS " +
            "(SELECT 1 FROM sqlite_sequence WHERE name='pending_delivery')", arrayOf(lastId))
        db.execSQL("CREATE INDEX pending_scope_id ON pending_delivery(log_scope, id)")
        db.execSQL("CREATE UNIQUE INDEX pending_media_target ON pending_delivery(media_id, channel_key)")
        db.execSQL("CREATE INDEX pending_divider_date ON pending_delivery(send_date,channel_key) WHERE divider=1")
        db.execSQL("CREATE INDEX developer_pending_time ON pending_delivery(updated_at, id)")
        db.execSQL("""CREATE TRIGGER pending_media_not_archived BEFORE INSERT ON pending_delivery
            WHEN EXISTS(SELECT 1 FROM pending_archive_members WHERE media_id=NEW.media_id)
              OR EXISTS(SELECT 1 FROM pending_delivery WHERE media_id=NEW.media_id
                AND (target_scoped=0 OR NEW.target_scoped=0))
            BEGIN SELECT RAISE(ABORT, 'media already held'); END""")
        db.execSQL("""CREATE TRIGGER pending_archive_member_not_already_held BEFORE INSERT ON pending_archive_members
            WHEN EXISTS(SELECT 1 FROM pending_delivery WHERE media_id=NEW.media_id)
            BEGIN SELECT RAISE(ABORT, 'archive member already held'); END""")
    }

    private fun addDeveloperLog(db: SQLiteDatabase) {
        createDeveloperUploadEvents(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS developer_sync_log_time ON sync_log(updated_at, log_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS developer_pending_time ON pending_delivery(updated_at, id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS developer_trace_time ON media_trace(discovered_ms)")
        db.execSQL("""CREATE TRIGGER IF NOT EXISTS developer_retry AFTER UPDATE OF status ON media_records
            WHEN OLD.status <> 'retry' AND NEW.status = 'retry'
            BEGIN
                INSERT INTO developer_upload_events(media_id, scope, status, stage, event_at)
                VALUES (NEW.media_id, NEW.log_scope, 'retry', 'queued_retry',
                    CAST(strftime('%s','now') AS INTEGER)*1000 + CAST(substr(strftime('%f','now'),4,3) AS INTEGER));
            END""")
    }

    private fun addFileRevisions(db: SQLiteDatabase) {
        for (column in listOf("watch_modified", "watch_size", "watch_generation")) {
            db.execSQL("ALTER TABLE media_records ADD COLUMN $column INTEGER")
        }
        db.execSQL("CREATE INDEX watched_media ON media_records(media_id) WHERE status = 'fail' AND watch_modified IS NOT NULL")
    }

    private fun addNumericTargetFlag(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_delivery ADD COLUMN numeric_target INTEGER NOT NULL DEFAULT 0")
    }

    private fun addPendingDiagnostic(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_delivery ADD COLUMN diagnostic TEXT")
    }

    private fun addLogScopes(db: SQLiteDatabase) {
        // 旧版本未记录同步归属，所有原始记录及发送核对进度统一标记为旧版。
        for (table in listOf("media_records", "sync_log", "pending_delivery")) {
            db.execSQL(
                "ALTER TABLE $table ADD COLUMN log_scope TEXT NOT NULL DEFAULT 'legacy' " +
                    "CHECK (log_scope IN ('legacy', 'history', 'realtime'))"
            )
        }
        db.execSQL("DROP INDEX IF EXISTS sync_log_status_id")
        db.execSQL("CREATE INDEX sync_log_scope_id ON sync_log(log_scope, log_id)")
        db.execSQL("CREATE INDEX sync_log_scope_status_id ON sync_log(log_scope, status, log_id)")
        db.execSQL("CREATE INDEX media_scope_status ON media_records(log_scope, status)")
        db.execSQL("CREATE INDEX media_status ON media_records(status)")
        db.execSQL("CREATE INDEX pending_scope_id ON pending_delivery(log_scope, id)")
    }

    private fun createPendingDelivery(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pending_delivery (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                media_id TEXT NOT NULL UNIQUE,
                file_name TEXT NOT NULL,
                channel_key TEXT NOT NULL UNIQUE,
                send_date TEXT NOT NULL,
                divider INTEGER NOT NULL CHECK (divider IN (0, 1)),
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createPendingArchiveMembers(db: SQLiteDatabase) {
        // 旧版可能仍有分卷等待核对。保留成员记录供确认和发送防重使用。
        db.execSQL(
            """
            CREATE TABLE pending_archive_members (
                delivery_id INTEGER NOT NULL,
                media_id TEXT NOT NULL UNIQUE,
                file_name TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX archive_delivery_members ON pending_archive_members(delivery_id)")
        db.execSQL(
            """
            CREATE TRIGGER pending_media_not_archived BEFORE INSERT ON pending_delivery
            WHEN EXISTS(SELECT 1 FROM pending_archive_members WHERE media_id = NEW.media_id)
            BEGIN SELECT RAISE(ABORT, 'media already held in an archive'); END
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TRIGGER pending_archive_member_not_already_held BEFORE INSERT ON pending_archive_members
            WHEN EXISTS(SELECT 1 FROM pending_delivery WHERE media_id = NEW.media_id)
            BEGIN SELECT RAISE(ABORT, 'archive member already held'); END
            """.trimIndent()
        )
    }

    private fun createSyncLog(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sync_log (
                log_id INTEGER PRIMARY KEY,
                media_id TEXT NOT NULL,
                file_name TEXT,
                status TEXT NOT NULL,
                detail TEXT,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createChannelState(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE channel_sync_state (
                channel_key TEXT PRIMARY KEY NOT NULL,
                last_media_date TEXT,
                last_divider_date TEXT
            )
            """.trimIndent()
        )
    }

    private fun migrateChannelState(db: SQLiteDatabase) {
        val latestDates = mutableMapOf<String, String>()
        db.rawQuery("SELECT channel_id, last_date FROM channel_state", null).use { cursor ->
            while (cursor.moveToNext()) {
                val key = telegramChannelKey(cursor.getString(0))
                val date = cursor.getString(1)
                val previousDate = latestDates[key]
                if (previousDate == null || date > previousDate) latestDates[key] = date
            }
        }
        for ((key, date) in latestDates) {
            // 旧版共用一个日期字段，沿用该日期以避免升级后重复插入分割线。
            db.insertOrThrow("channel_sync_state", null, ContentValues().apply {
                put("channel_key", key)
                put("last_media_date", date)
                put("last_divider_date", date)
            })
        }
        db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        db.execSQL("DROP TABLE channel_state")
    }
}
