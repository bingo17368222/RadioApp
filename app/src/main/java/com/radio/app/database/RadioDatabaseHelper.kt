package com.radio.app.database

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.radio.app.models.PlayProgress
import com.radio.app.models.Transcript
import com.radio.app.models.VoiceSegment
import com.radio.app.models.Episode
import com.radio.app.utils.ChromaprintExtractor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// [v2.4.31] Engine info bundle returned to PlayerActivity for subtitle title display.
// Includes the engine name plus the total processing time and audio duration used to
// compute the speed ratio (倍率 = audio_duration / processing_time).
data class TranscriptEngineInfo(
    val engineName: String?,
    val processingTimeMs: Long,
    val audioDurationMs: Long
)

// v2.4.150: Persist audio segmentation engine and timing per episode.
// v3.1.185: 添加version_name字段，记录分段时的版本号
data class SegmentAnalysisInfo(
    val episodeId: String,
    val engineName: String,
    val versionName: String = "",
    val generatedAt: Long,
    val processingTimeMs: Long,
    val audioDurationMs: Long,
    val segmentCount: Int,
    val dryCount: Int,
    val waterCount: Int
)

class RadioDatabaseHelper private constructor(context: Context) : SQLiteOpenHelper(
    context, DATABASE_NAME, null, DATABASE_VERSION
) {

    companion object {
        private const val DATABASE_NAME = "radio_app.db"
        private const val DATABASE_VERSION = 25
        private const val TABLE_PLAY_PROGRESS = "play_progress"
        private const val TABLE_TRANSCRIPTS = "transcripts"
        private const val TABLE_DISLIKED_EPISODES = "disliked_episodes"
        private const val TABLE_VOICE_SEGMENTS_MANUAL = "voice_segments_manual"
        private const val TABLE_VOICE_SEGMENTS_AI = "voice_segments_ai"
        private const val TABLE_SEGMENT_ANALYSIS_INFO = "segment_analysis_info"
        private const val TABLE_EPISODE_INFO = "episode_info"
        // v3.0.2: 音频指纹表，用于存储用户标记的水分片段指纹素材
        private const val TABLE_AUDIO_FINGERPRINTS = "audio_fingerprints"
        // v3.1.6: 指纹分组管理表
        private const val TABLE_FINGERPRINT_GROUPS = "fingerprint_groups"
        private const val TABLE_FINGERPRINT_GROUP_MEMBERS = "fingerprint_group_members"
        // v3.2.2: 候选指纹观察池表
        private const val TABLE_FINGERPRINT_OBSERVATION_POOL = "fingerprint_observation_pool"
        // v3.2.111: 小节目边界人工标注表
        private const val TABLE_SEGMENT_ANNOTATIONS = "segment_annotations"

        // v3.2.111: 标注表建表语句（onCreate 与 onUpgrade 共用，避免两处 DDL 漂移）。
        // 字段：id / episode_id / fingerprint_id（关联 audio_fingerprints.id，不改该表）/
        // program_key（栏目+档位）/ start_ms / end_ms（可空，单点标注只有一端）/
        // anchor（start/end/both）/ src（menu_start/menu_end/menu_full）/ feat_json（标注时即时声学特征）/
        // conf / created_at（标注动作时间）/ episode_date（节目播出日期，v3.2.116）/ deleted（软删除）
        private const val CREATE_TABLE_SEGMENT_ANNOTATIONS =
            "CREATE TABLE IF NOT EXISTS $TABLE_SEGMENT_ANNOTATIONS (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "episode_id TEXT NOT NULL, " +
                "fingerprint_id INTEGER DEFAULT 0, " +
                "program_key TEXT DEFAULT '', " +
                "start_ms INTEGER NOT NULL DEFAULT 0, " +
                "end_ms INTEGER, " +
                "anchor TEXT NOT NULL DEFAULT 'start', " +
                "src TEXT NOT NULL DEFAULT 'menu_start', " +
                "feat_json TEXT DEFAULT '', " +
                "conf TEXT DEFAULT '', " +
                "created_at INTEGER NOT NULL, " +
                "episode_date TEXT, " +
                "deleted INTEGER DEFAULT 0)"

        // v3.2.126: 小节目正式表（长按菜单标注/管理页维护；segment_annotations 保留只读兼容，不再写入新数据）。
        // 字段说明：episode_id 所属节目；program_key 栏目@档位；station_id 电台；
        // start_ms/end_ms 起止毫秒（end_ms 可空=单点）；anchor start/end/both；
        // name 小节目名称；source manual/auto；fingerprint_id 关联指纹；feat_json 标注时声学特征；
        // episode_date 播出日期（模板学习按日期计数用）；slot 档位 HH:00；template_state 预留学习状态
        // （0 未标注 1 可作模板 2 已用于学习）；deleted 软删除；created_at/updated_at 毫秒时间戳。
        // v3.2.128: dedup_group 内容组标识（同一段内容的不同播出实例共用一个组，模板学习样本来源）；
        //           dup_of_id 同一次播出内被判重复软删时指向保留条 id（0=未判重/保留条）。
        private const val TABLE_MINI_PROGRAMS = "mini_programs"
        private const val CREATE_TABLE_MINI_PROGRAMS =
            "CREATE TABLE IF NOT EXISTS $TABLE_MINI_PROGRAMS (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "episode_id TEXT NOT NULL, " +
                "program_key TEXT DEFAULT '', " +
                "station_id TEXT DEFAULT '', " +
                "start_ms INTEGER NOT NULL DEFAULT 0, " +
                "end_ms INTEGER, " +
                "anchor TEXT NOT NULL DEFAULT 'both', " +
                "name TEXT NOT NULL DEFAULT '', " +
                "source TEXT NOT NULL DEFAULT 'manual', " +
                "fingerprint_id INTEGER DEFAULT 0, " +
                "feat_json TEXT DEFAULT '', " +
                "conf TEXT DEFAULT '', " +
                "episode_date TEXT, " +
                "slot TEXT DEFAULT '', " +
                "template_state INTEGER DEFAULT 0, " +
                "deleted INTEGER DEFAULT 0, " +
                "dedup_group TEXT DEFAULT '', " +
                "dup_of_id INTEGER DEFAULT 0, " +
                "created_at INTEGER NOT NULL, " +
                "updated_at INTEGER NOT NULL)"

        // 观察池默认容量上限
        private const val OBSERVATION_POOL_MAX_CAPACITY = 1000

        private var instance: RadioDatabaseHelper? = null

        @Synchronized
        fun getInstance(context: Context): RadioDatabaseHelper {
            return instance ?: RadioDatabaseHelper(context.applicationContext).also { instance = it }
        }

        // v3.2.80: 数据库导出/导入
        private const val SQLITE_HEADER = "SQLite format 3\u0000"

        /**
         * v3.2.80: 导出主数据库到输出流。
         * 先做 WAL checkpoint(TRUNCATE)，把 WAL 内容合并回主库文件，保证导出的单文件完整可恢复。
         * 调用方负责关闭输出流。
         */
        @Synchronized
        fun exportTo(context: Context, out: java.io.OutputStream) {
            val helper = instance ?: getInstance(context)
            val db = helper.writableDatabase
            try {
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null)?.use { c -> c.moveToFirst() }
            } catch (e: Exception) {
                Log.w("RadioDatabaseHelper", "export checkpoint failed: ${e.message}")
            }
            val dbFile = context.getDatabasePath(DATABASE_NAME)
            dbFile.inputStream().use { it.copyTo(out) }
        }

        /**
         * v3.2.80: 从输入流恢复主数据库（覆盖当前库）。
         * 返回 null 表示成功，否则返回中文失败原因。
         * 流程：复制到临时文件 → 校验 SQLite 文件头 → 校验是本应用的库 →
         * 暂存到同目录 → 关闭当前实例并删除旧库/WAL → 原子改名就位。
         * 下一次访问数据库时会自动重新打开新库，并按 user_version 执行必要的升级。
         */
        @Synchronized
        fun importFrom(context: Context, input: java.io.InputStream): String? {
            val helper = instance ?: getInstance(context)
            val dbFile = context.getDatabasePath(DATABASE_NAME)
            val tempFile = java.io.File(context.cacheDir, "db_import_temp")
            val stagingFile = java.io.File(dbFile.path + ".importnew")
            try {
                tempFile.outputStream().use { input.copyTo(it) }
                if (tempFile.length() < 100) return "文件为空或过小"
                val header = ByteArray(16)
                java.io.FileInputStream(tempFile).use { it.read(header) }
                if (String(header, Charsets.US_ASCII) != SQLITE_HEADER) {
                    return "不是有效的数据库文件"
                }
                // 校验确实是本应用的库（至少包含一张核心表），避免误导入其他应用的 SQLite 文件
                var tableCount = 0
                try {
                    android.database.sqlite.SQLiteDatabase.openDatabase(
                        tempFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
                    ).use { tmp ->
                        val c = tmp.rawQuery(
                            "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN " +
                                "('play_progress','episode_info','transcripts','voice_segments_ai')", null
                        )
                        c.use { cur -> if (cur.moveToFirst()) tableCount = cur.getInt(0) }
                    }
                } catch (e: Exception) {
                    return "数据库无法读取: ${e.message}"
                }
                if (tableCount == 0) return "不是本应用的数据库备份"
                // 先暂存到目标同目录，再关闭旧库并改名，避免中途失败损坏现有数据
                tempFile.copyTo(stagingFile, overwrite = true)
                helper.close()
                for (suffix in arrayOf("", "-wal", "-shm", "-journal")) {
                    val f = java.io.File(dbFile.path + suffix)
                    if (f.exists()) f.delete()
                }
                dbFile.parentFile?.mkdirs()
                if (!stagingFile.renameTo(dbFile)) {
                    stagingFile.delete()
                    return "写入数据库文件失败"
                }
                return null
            } catch (e: Exception) {
                stagingFile.delete()
                return "导入失败: ${e.message}"
            } finally {
                tempFile.delete()
            }
        }
    }

    // v3.2.80: 导入更高版本的备份时不再抛异常崩溃（保持备份自带的表结构，老代码按列缺失容错读取）
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        Log.i("RadioDatabaseHelper", "onDowngrade: keep imported schema v$oldVersion (app expects v$newVersion)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE $TABLE_PLAY_PROGRESS (episode_id TEXT PRIMARY KEY, progress INTEGER NOT NULL, recorded_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE $TABLE_TRANSCRIPTS (id INTEGER PRIMARY KEY AUTOINCREMENT, episode_id TEXT NOT NULL, segment_start INTEGER NOT NULL, segment_end INTEGER NOT NULL, text TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_transcripts_episode ON $TABLE_TRANSCRIPTS(episode_id)")
        // [v2.4.12] Store the engine used to generate subtitles for each episode
        // [v2.4.31] Added processing_time_ms & audio_duration_ms for speed ratio display
        db.execSQL("CREATE TABLE IF NOT EXISTS transcript_engine (episode_id TEXT PRIMARY KEY, engine_name TEXT NOT NULL, generated_at INTEGER NOT NULL, is_complete INTEGER DEFAULT 0, processing_time_ms INTEGER DEFAULT 0, audio_duration_ms INTEGER DEFAULT 0)")
        db.execSQL("CREATE TABLE $TABLE_DISLIKED_EPISODES (episode_id TEXT PRIMARY KEY, title TEXT, station_name TEXT, created_at INTEGER)")
        db.execSQL("CREATE TABLE $TABLE_VOICE_SEGMENTS_MANUAL (episode_id TEXT, segment_start INTEGER, segment_end INTEGER, has_voice INTEGER, PRIMARY KEY(episode_id, segment_start))")
        db.execSQL("CREATE TABLE $TABLE_VOICE_SEGMENTS_AI (episode_id TEXT, segment_start INTEGER, segment_end INTEGER, has_voice INTEGER, label TEXT, is_simulated INTEGER, hit_key TEXT, hit_sim INTEGER DEFAULT 0, fallback_split INTEGER DEFAULT 0, PRIMARY KEY(episode_id, segment_start))")
        // v2.4.150: Persist audio segmentation engine and timing per episode.
        // v3.1.185: 添加version_name字段，记录分段时的版本号
        db.execSQL("CREATE TABLE $TABLE_SEGMENT_ANALYSIS_INFO (episode_id TEXT PRIMARY KEY, engine_name TEXT NOT NULL, version_name TEXT DEFAULT '', generated_at INTEGER NOT NULL, processing_time_ms INTEGER DEFAULT 0, audio_duration_ms INTEGER DEFAULT 0, segment_count INTEGER DEFAULT 0, dry_count INTEGER DEFAULT 0, water_count INTEGER DEFAULT 0)")
        // [v2.2.4] Episode metadata cache table
        // v2.4.148: Added start_time/end_time for offline notification time range display.
        db.execSQL("CREATE TABLE $TABLE_EPISODE_INFO (episode_id TEXT PRIMARY KEY, date TEXT NOT NULL, title TEXT, broadcast_at TEXT, duration INTEGER, start_time INTEGER DEFAULT 0, end_time INTEGER DEFAULT 0, audio_url TEXT, station_id TEXT, station_name TEXT, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX idx_episode_info_date_station ON $TABLE_EPISODE_INFO(date, station_id)")
        // v3.0.2: 音频指纹表
        // v3.2.33-fix: CREATE TABLE 补齐 is_gold_standard/last_matched_at 列。
        // 原建表不含这两列，只靠 onUpgrade 的 ALTER 添加——全新安装(onCreate 不经过 onUpgrade)
        // 会得到缺列的表，所有指纹查询抛 SQLiteException、正式库读空、匹配全部失效。
        // v3.2.34: 增加 match_count/saved_time_ms 列（自动指纹匹配统计）
        db.execSQL("CREATE TABLE $TABLE_AUDIO_FINGERPRINTS (id INTEGER PRIMARY KEY AUTOINCREMENT, episode_id TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, fingerprint TEXT NOT NULL, duration_ms INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, note TEXT DEFAULT '', is_gold_standard INTEGER DEFAULT 1, last_matched_at INTEGER DEFAULT 0, match_count INTEGER DEFAULT 0, saved_time_ms INTEGER DEFAULT 0, deleted INTEGER DEFAULT 0)")
        db.execSQL("CREATE INDEX idx_audio_fingerprints_episode ON $TABLE_AUDIO_FINGERPRINTS(episode_id)")

        // v3.1.7: 指纹分组管理表（增加note列）
        db.execSQL("CREATE TABLE $TABLE_FINGERPRINT_GROUPS (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, note TEXT DEFAULT '', created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE $TABLE_FINGERPRINT_GROUP_MEMBERS (id INTEGER PRIMARY KEY AUTOINCREMENT, group_id INTEGER NOT NULL, fingerprint_id INTEGER NOT NULL, is_representative INTEGER DEFAULT 0, manually_removed INTEGER DEFAULT 0, FOREIGN KEY(group_id) REFERENCES $TABLE_FINGERPRINT_GROUPS(id) ON DELETE CASCADE, FOREIGN KEY(fingerprint_id) REFERENCES $TABLE_AUDIO_FINGERPRINTS(id) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX idx_fp_group_members_group ON $TABLE_FINGERPRINT_GROUP_MEMBERS(group_id)")
        db.execSQL("CREATE INDEX idx_fp_group_members_fp ON $TABLE_FINGERPRINT_GROUP_MEMBERS(fingerprint_id)")
        // v3.2.2: 候选指纹观察池表
        db.execSQL("CREATE TABLE $TABLE_FINGERPRINT_OBSERVATION_POOL (id INTEGER PRIMARY KEY AUTOINCREMENT, fingerprint_hash TEXT NOT NULL, fingerprint TEXT NOT NULL, episode_id TEXT NOT NULL, duration_ms INTEGER NOT NULL, start_ms INTEGER DEFAULT 0, end_ms INTEGER DEFAULT 0, similarity REAL NOT NULL DEFAULT 0.82, hit_count INTEGER DEFAULT 1, last_hit_time INTEGER NOT NULL, expired_at INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX idx_fp_obs_pool_hash ON $TABLE_FINGERPRINT_OBSERVATION_POOL(fingerprint_hash)")
        // v3.2.111: 小节目边界人工标注表（片段列表长按菜单写入；end_ms 可空=单点标注）
        db.execSQL(CREATE_TABLE_SEGMENT_ANNOTATIONS)
        db.execSQL("CREATE INDEX idx_segment_annotations_episode ON $TABLE_SEGMENT_ANNOTATIONS(episode_id)")
        // v3.2.126: 小节目正式表
        db.execSQL(CREATE_TABLE_MINI_PROGRAMS)
        db.execSQL("CREATE INDEX idx_mini_programs_episode ON $TABLE_MINI_PROGRAMS(episode_id)")
        db.execSQL("CREATE INDEX idx_mini_programs_date ON $TABLE_MINI_PROGRAMS(episode_date)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_DISLIKED_EPISODES (episode_id TEXT PRIMARY KEY, title TEXT, station_name TEXT, created_at INTEGER)")
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_VOICE_SEGMENTS_MANUAL (episode_id TEXT, segment_start INTEGER, segment_end INTEGER, has_voice INTEGER, PRIMARY KEY(episode_id, segment_start))")
        }
        if (oldVersion < 3) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_VOICE_SEGMENTS_AI (episode_id TEXT, segment_start INTEGER, segment_end INTEGER, has_voice INTEGER, label TEXT, is_simulated INTEGER, PRIMARY KEY(episode_id, segment_start))")
        }
        if (oldVersion < 4) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_EPISODE_INFO (episode_id TEXT PRIMARY KEY, date TEXT NOT NULL, title TEXT, broadcast_at TEXT, duration INTEGER, audio_url TEXT, station_id TEXT, station_name TEXT, updated_at INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_episode_info_date_station ON $TABLE_EPISODE_INFO(date, station_id)")
        }
        // [v2.4.12] Add transcript_engine table for tracking subtitle generation engine
        if (oldVersion < 5) {
            db.execSQL("CREATE TABLE IF NOT EXISTS transcript_engine (episode_id TEXT PRIMARY KEY, engine_name TEXT NOT NULL, generated_at INTEGER NOT NULL, is_complete INTEGER DEFAULT 0)")
        }
        // [v2.4.18] Add is_complete column to existing transcript_engine table
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE transcript_engine ADD COLUMN is_complete INTEGER DEFAULT 0")
        }
        // [v2.4.31] Add processing_time_ms & audio_duration_ms columns for speed ratio display
        if (oldVersion < 7) {
            db.execSQL("ALTER TABLE transcript_engine ADD COLUMN processing_time_ms INTEGER DEFAULT 0")
            db.execSQL("ALTER TABLE transcript_engine ADD COLUMN audio_duration_ms INTEGER DEFAULT 0")
        }
        // v2.4.44: Add segment_count column to episode_info for episode list display
        if (oldVersion < 8) {
            db.execSQL("ALTER TABLE episode_info ADD COLUMN segment_count INTEGER DEFAULT 0")
        }
        // v2.4.148: Add start_time/end_time columns for offline notification time range display.
        if (oldVersion < 9) {
            try { db.execSQL("ALTER TABLE $TABLE_EPISODE_INFO ADD COLUMN start_time INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_EPISODE_INFO ADD COLUMN end_time INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        // v2.4.150: Add segment_analysis_info table for audio segmentation engine & timing persistence.
        if (oldVersion < 10) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_SEGMENT_ANALYSIS_INFO (episode_id TEXT PRIMARY KEY, engine_name TEXT NOT NULL, generated_at INTEGER NOT NULL, processing_time_ms INTEGER DEFAULT 0, audio_duration_ms INTEGER DEFAULT 0, segment_count INTEGER DEFAULT 0, dry_count INTEGER DEFAULT 0, water_count INTEGER DEFAULT 0)")
        }
        // v3.0.2: Add audio_fingerprints table for water segment fingerprint management.
        if (oldVersion < 11) {
            // v3.2.33-fix: 同 onCreate 补齐 is_gold_standard/last_matched_at 列
            // v3.2.34: 增加 match_count/saved_time_ms 列
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_AUDIO_FINGERPRINTS (id INTEGER PRIMARY KEY AUTOINCREMENT, episode_id TEXT NOT NULL, start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL, fingerprint TEXT NOT NULL, duration_ms INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, note TEXT DEFAULT '', is_gold_standard INTEGER DEFAULT 1, last_matched_at INTEGER DEFAULT 0, match_count INTEGER DEFAULT 0, saved_time_ms INTEGER DEFAULT 0)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_audio_fingerprints_episode ON $TABLE_AUDIO_FINGERPRINTS(episode_id)")
        }
        // v3.1.3: Add note column to audio_fingerprints for user remarks.
        if (oldVersion < 12) {
            try { db.execSQL("ALTER TABLE $TABLE_AUDIO_FINGERPRINTS ADD COLUMN note TEXT DEFAULT ''") } catch (_: Exception) {}
        }
        // v3.1.6: Add fingerprint group management tables
        if (oldVersion < 13) {
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_FINGERPRINT_GROUPS (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_FINGERPRINT_GROUP_MEMBERS (id INTEGER PRIMARY KEY AUTOINCREMENT, group_id INTEGER NOT NULL, fingerprint_id INTEGER NOT NULL, is_representative INTEGER DEFAULT 0, manually_removed INTEGER DEFAULT 0, FOREIGN KEY(group_id) REFERENCES $TABLE_FINGERPRINT_GROUPS(id) ON DELETE CASCADE, FOREIGN KEY(fingerprint_id) REFERENCES $TABLE_AUDIO_FINGERPRINTS(id) ON DELETE CASCADE)")
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_fp_group_members_group ON $TABLE_FINGERPRINT_GROUP_MEMBERS(group_id)") } catch (_: Exception) {}
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_fp_group_members_fp ON $TABLE_FINGERPRINT_GROUP_MEMBERS(fingerprint_id)") } catch (_: Exception) {}
        }
        // v3.1.7: Add note column to fingerprint_groups
        if (oldVersion < 14) {
            try { db.execSQL("ALTER TABLE $TABLE_FINGERPRINT_GROUPS ADD COLUMN note TEXT DEFAULT ''") } catch (_: Exception) {}
        }
        // v3.2.2: Add is_gold_standard column to audio_fingerprints and observation pool table
        if (oldVersion < 15) {
            try { db.execSQL("ALTER TABLE $TABLE_AUDIO_FINGERPRINTS ADD COLUMN is_gold_standard INTEGER DEFAULT 1") } catch (_: Exception) {}
            db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE_FINGERPRINT_OBSERVATION_POOL (id INTEGER PRIMARY KEY AUTOINCREMENT, fingerprint_hash TEXT NOT NULL, fingerprint TEXT NOT NULL, episode_id TEXT NOT NULL, duration_ms INTEGER NOT NULL, start_ms INTEGER DEFAULT 0, end_ms INTEGER DEFAULT 0, similarity REAL NOT NULL DEFAULT 0.82, hit_count INTEGER DEFAULT 1, last_hit_time INTEGER NOT NULL, expired_at INTEGER NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)")
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_fp_obs_pool_hash ON $TABLE_FINGERPRINT_OBSERVATION_POOL(fingerprint_hash)") } catch (_: Exception) {}
        }
        // v3.1.41: Add last_matched_at column to audio_fingerprints for expiration mechanism
        if (oldVersion < 16) {
            try { db.execSQL("ALTER TABLE $TABLE_AUDIO_FINGERPRINTS ADD COLUMN last_matched_at INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        // v3.1.185: Add version_name column to segment_analysis_info
        if (oldVersion < 17) {
            try { db.execSQL("ALTER TABLE $TABLE_SEGMENT_ANALYSIS_INFO ADD COLUMN version_name TEXT DEFAULT ''") } catch (_: Exception) {}
        }
        // v3.2.34: Add match_count/saved_time_ms columns to audio_fingerprints (auto fingerprint match statistics)
        if (oldVersion < 18) {
            try { db.execSQL("ALTER TABLE $TABLE_AUDIO_FINGERPRINTS ADD COLUMN match_count INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_AUDIO_FINGERPRINTS ADD COLUMN saved_time_ms INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        // v3.2.36: Add start_ms/end_ms columns to observation pool.
        // 候选指纹此前只存 duration_ms 不存起止；晋升时 promoteObservationPoolToFormalLibrary
        // 只能写死 start_ms=0/end_ms=duration_ms，导致所有自动指纹开始时间显示为 0 分 0 秒。
        if (oldVersion < 19) {
            try { db.execSQL("ALTER TABLE $TABLE_FINGERPRINT_OBSERVATION_POOL ADD COLUMN start_ms INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_FINGERPRINT_OBSERVATION_POOL ADD COLUMN end_ms INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        // v3.2.71: 分段表加命中素材去重key列（片段列表显示+复制）。
        // 放在onUpgrade末尾——必须在所有旧版本CREATE TABLE分支执行之后ALTER，防极老库缺表时先建后加列。
        if (oldVersion < 20) {
            try { db.execSQL("ALTER TABLE $TABLE_VOICE_SEGMENTS_AI ADD COLUMN hit_key TEXT") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_VOICE_SEGMENTS_AI ADD COLUMN hit_sim INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        // v3.2.75: 分段表加兜底切分标记列——兜底等分切开的段在片段列表特殊标注
        if (oldVersion < 21) {
            try { db.execSQL("ALTER TABLE $TABLE_VOICE_SEGMENTS_AI ADD COLUMN fallback_split INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
        // v3.2.111: 小节目边界人工标注表（本轮只做最小实现：记录标注与即时特征，不做模板学习）
        if (oldVersion < 22) {
            db.execSQL(CREATE_TABLE_SEGMENT_ANNOTATIONS)
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_segment_annotations_episode ON $TABLE_SEGMENT_ANNOTATIONS(episode_id)") } catch (_: Exception) {}
        }
        // v3.2.116: 标注表加"节目播出日期"列（YYYY-MM-DD，取自 episode_info.date）。
        // 模板学习后续按"≥2 个不同日期"设门槛，必须用节目自己的播出日期；
        // created_at 只是标注动作时间，隔天补标往期节目会被误算成同一天。
        // 历史记录用 episode_info 对应节目的播出日期回填；查不到日期的保留 NULL（可与"当天"区分，绝不填成当天）。
        // 极老库的 <22 分支刚用最新 DDL 建表（已含该列），这里 ALTER 会失败，忽略即可。
        if (oldVersion < 23) {
            try { db.execSQL("ALTER TABLE $TABLE_SEGMENT_ANNOTATIONS ADD COLUMN episode_date TEXT") } catch (_: Exception) {}
            try {
                db.execSQL(
                    "UPDATE $TABLE_SEGMENT_ANNOTATIONS SET episode_date = (" +
                        "SELECT e.date FROM $TABLE_EPISODE_INFO e " +
                        "WHERE e.episode_id = $TABLE_SEGMENT_ANNOTATIONS.episode_id) " +
                        "WHERE episode_date IS NULL AND EXISTS (" +
                        "SELECT 1 FROM $TABLE_EPISODE_INFO e " +
                        "WHERE e.episode_id = $TABLE_SEGMENT_ANNOTATIONS.episode_id " +
                        "AND e.date IS NOT NULL AND e.date <> '')"
                )
            } catch (_: Exception) {}
        }
        // v3.2.126: 小节目正式表。segment_annotations 原样保留（只读兼容），
        // 历史标注由 migrateSegmentAnnotationsToMiniPrograms() 首启复制过来，不删不改旧表。
        if (oldVersion < 24) {
            db.execSQL(CREATE_TABLE_MINI_PROGRAMS)
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_mini_programs_episode ON $TABLE_MINI_PROGRAMS(episode_id)") } catch (_: Exception) {}
            try { db.execSQL("CREATE INDEX IF NOT EXISTS idx_mini_programs_date ON $TABLE_MINI_PROGRAMS(episode_date)") } catch (_: Exception) {}
        }
        // v3.2.128: 小节目去重与金指纹合并所需的最小字段。
        // mini_programs.dedup_group：同一段内容的不同播出实例归到同一个内容组（模板学习按组取样本）；
        // mini_programs.dup_of_id：同一次播出内被判重复而软删时，指向同组保留条 id（0=未判重/保留条）；
        // audio_fingerprints.deleted：金指纹合并后冗余指纹软删标记（默认 0，老库数据语义不变）。
        // 极老库 <24 分支刚用最新 DDL 建表（已含这些列），这里 ALTER 会失败，忽略即可。
        if (oldVersion < 25) {
            try { db.execSQL("ALTER TABLE $TABLE_MINI_PROGRAMS ADD COLUMN dedup_group TEXT DEFAULT ''") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_MINI_PROGRAMS ADD COLUMN dup_of_id INTEGER DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_AUDIO_FINGERPRINTS ADD COLUMN deleted INTEGER DEFAULT 0") } catch (_: Exception) {}
        }
    }

    // v2.4.183: Enable WAL so readers (segment button navigation on the main thread) are not
    // blocked by writers (pre-segmentation saving segments in the background).
    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        try { db.enableWriteAheadLogging() } catch (_: Exception) {}
    }

    // ===== Play Progress =====

    fun savePlayProgress(progress: PlayProgress) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", progress.episodeId)
            put("progress", progress.progress)
            put("recorded_at", progress.recordedAt)
        }
        db.replace(TABLE_PLAY_PROGRESS, null, values)
    }

    fun getPlayProgress(episodeId: String): PlayProgress? {
        val db = readableDatabase
        val cursor = db.query(TABLE_PLAY_PROGRESS, null, "episode_id = ?", arrayOf(episodeId), null, null, null)
        var progress: PlayProgress? = null
        if (cursor.moveToFirst()) {
            progress = PlayProgress().apply {
                this.episodeId = cursor.getString(0)
                this.progress = cursor.getLong(1)
                this.recordedAt = cursor.getLong(2)
            }
        }
        cursor.close()
        return progress
    }

    // v2.4.86: Delete play progress when episode completes so user can replay from beginning
    fun deletePlayProgress(episodeId: String) {
        try {
            val db = writableDatabase
            db.delete(TABLE_PLAY_PROGRESS, "episode_id = ?", arrayOf(episodeId))
        } catch (_: Exception) {}
    }

    // ===== Transcripts =====

    fun saveTranscript(transcript: Transcript) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", transcript.episodeId)
            put("segment_start", transcript.segmentStart)
            put("segment_end", transcript.segmentEnd)
            put("text", transcript.text)
        }
        db.insert(TABLE_TRANSCRIPTS, null, values)
    }

    fun getTranscripts(episodeId: String): List<Transcript> {
        val transcripts = mutableListOf<Transcript>()
        val db = readableDatabase
        val cursor = db.query(TABLE_TRANSCRIPTS, null, "episode_id = ?", arrayOf(episodeId), null, null, "segment_start ASC")
        while (cursor.moveToNext()) {
            val t = Transcript().apply {
                this.episodeId = cursor.getString(1)
                segmentStart = cursor.getLong(2)
                segmentEnd = cursor.getLong(3)
                text = cursor.getString(4)
            }
            transcripts.add(t)
        }
        cursor.close()
        return transcripts
    }

    fun clearAllTranscripts() {
        val db = writableDatabase
        db.delete(TABLE_TRANSCRIPTS, null, null)
    }

    // [v2.4.12] Save the engine used to generate subtitles for an episode
    fun saveTranscriptEngine(episodeId: String, engineName: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", episodeId)
            put("engine_name", engineName)
            put("generated_at", System.currentTimeMillis())
            put("is_complete", 0)  // [v2.4.18] Mark as incomplete when saving engine (pre-generation)
        }
        db.replace("transcript_engine", null, values)
    }

    // [v2.4.18] Mark subtitles as complete for an episode
    fun markSubtitlesComplete(episodeId: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("is_complete", 1)
            put("generated_at", System.currentTimeMillis())
        }
        db.update("transcript_engine", values, "episode_id = ?", arrayOf(episodeId))
    }

    // [v2.4.18] Check if subtitles are complete for an episode
    fun hasCompleteSubtitles(episodeId: String): Boolean {
        val db = readableDatabase
        val cursor = db.query("transcript_engine", arrayOf("is_complete"), "episode_id = ?", arrayOf(episodeId), null, null, null)
        var isComplete = false
        if (cursor.moveToFirst()) {
            isComplete = cursor.getInt(0) == 1
        }
        cursor.close()
        return isComplete
    }

    // v2.4.83: Get subtitle segment count for an episode (for diagnostic logging)
    fun getSubtitleSegmentCount(episodeId: String): Int {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_TRANSCRIPTS WHERE episode_id = ?", arrayOf(episodeId))
        var count = 0
        if (cursor.moveToFirst()) {
            count = cursor.getInt(0)
        }
        cursor.close()
        return count
    }

    // [v2.4.12] Get the engine used to generate subtitles for an episode
    fun getTranscriptEngine(episodeId: String): String? {
        val db = readableDatabase
        val cursor = db.query("transcript_engine", arrayOf("engine_name"), "episode_id = ?", arrayOf(episodeId), null, null, null)
        var engine: String? = null
        if (cursor.moveToFirst()) {
            engine = cursor.getString(0)
        }
        cursor.close()
        return engine
    }

    // [v2.4.31] Save total processing time & audio duration for an episode's subtitle generation.
    // Called by SubtitleGeneratorService.onComplete after saveTranscriptEngine so the row already exists.
    fun saveTranscriptTiming(episodeId: String, processingTimeMs: Long, audioDurationMs: Long) {
        try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("processing_time_ms", processingTimeMs)
                put("audio_duration_ms", audioDurationMs)
            }
            db.update("transcript_engine", values, "episode_id = ?", arrayOf(episodeId))
        } catch (_: Exception) {}
    }

    // [v2.4.31] Get engine name + timing info for subtitle title display.
    // Used by PlayerActivity when restoring subtitles from DB (cold start / background restore).
    fun getTranscriptEngineInfo(episodeId: String): TranscriptEngineInfo {
        val db = readableDatabase
        val cursor = db.query(
            "transcript_engine",
            arrayOf("engine_name", "processing_time_ms", "audio_duration_ms"),
            "episode_id = ?", arrayOf(episodeId), null, null, null
        )
        var info = TranscriptEngineInfo(null, 0L, 0L)
        if (cursor.moveToFirst()) {
            info = TranscriptEngineInfo(
                if (cursor.isNull(0)) null else cursor.getString(0),
                if (cursor.isNull(1)) 0L else cursor.getLong(1),
                if (cursor.isNull(2)) 0L else cursor.getLong(2)
            )
        }
        cursor.close()
        return info
    }

    // [v2.1.3] Delete transcripts for a specific episode
    fun deleteTranscriptsByEpisode(episodeId: String) {
        val db = writableDatabase
        db.delete(TABLE_TRANSCRIPTS, "episode_id = ?", arrayOf(episodeId))
        // [v2.4.18] Also delete engine record so patrol can regenerate
        db.delete("transcript_engine", "episode_id = ?", arrayOf(episodeId))
    }

    // v2.4.85: Reset subtitle complete status (for manual cache deletion)
    fun resetSubtitlesComplete(episodeId: String) {
        val db = writableDatabase
        db.delete("transcript_engine", "episode_id = ?", arrayOf(episodeId))
    }

    // [v2.1.5] Search transcripts by text content
    // [v2.1.8] Also return episode duration info
    fun searchTranscripts(query: String): List<Transcript> {
        val results = mutableListOf<Transcript>()
        val db = readableDatabase
        val cursor = db.query(
            TABLE_TRANSCRIPTS,
            null,
            "text LIKE ?",
            arrayOf("%$query%"),
            null, null,
            "segment_start ASC",
            "100"  // limit to 100 results
        )
        while (cursor.moveToNext()) {
            val t = Transcript().apply {
                this.episodeId = cursor.getString(1)
                segmentStart = cursor.getLong(2)
                segmentEnd = cursor.getLong(3)
                text = cursor.getString(4)
            }
            results.add(t)
        }
        cursor.close()
        return results
    }

    // [v2.1.8] Get episode info: first/last transcript timestamps for duration
    fun getEpisodeTranscriptInfo(episodeId: String): Pair<Long, Long>? {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT MIN(segment_start), MAX(segment_end) FROM $TABLE_TRANSCRIPTS WHERE episode_id = ?",
            arrayOf(episodeId)
        )
        var result: Pair<Long, Long>? = null
        if (cursor.moveToFirst()) {
            val first = cursor.getLong(0)
            val last = cursor.getLong(1)
            if (first > 0 || last > 0) result = Pair(first, last)
        }
        cursor.close()
        return result
    }

    // [v2.4.20] Get the last transcript end time (in ms) for resume support
    fun getMaxTranscriptEndMs(episodeId: String): Long {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT MAX(segment_end) FROM $TABLE_TRANSCRIPTS WHERE episode_id = ?",
            arrayOf(episodeId)
        )
        var maxEnd = 0L
        if (cursor.moveToFirst()) {
            maxEnd = cursor.getLong(0)
        }
        cursor.close()
        return maxEnd
    }

    // [v2.4.20] Get transcript count for an episode
    fun getTranscriptCount(episodeId: String): Int {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_TRANSCRIPTS WHERE episode_id = ?",
            arrayOf(episodeId)
        )
        var count = 0
        if (cursor.moveToFirst()) {
            count = cursor.getInt(0)
        }
        cursor.close()
        return count
    }

    // ===== Disliked Episodes =====

    fun addDislikedEpisode(episodeId: String, title: String, stationName: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", episodeId)
            put("title", title)
            put("station_name", stationName)
            put("created_at", System.currentTimeMillis())
        }
        db.replace(TABLE_DISLIKED_EPISODES, null, values)
    }

    fun removeDislikedEpisode(episodeId: String) {
        val db = writableDatabase
        db.delete(TABLE_DISLIKED_EPISODES, "episode_id = ?", arrayOf(episodeId))
    }

    fun getAllDislikedEpisodes(): List<PlayProgress> {
        val list = mutableListOf<PlayProgress>()
        val db = readableDatabase
        val cursor = db.query(TABLE_DISLIKED_EPISODES, null, null, null, null, null, "created_at DESC")
        while (cursor.moveToNext()) {
            val p = PlayProgress().apply {
                this.episodeId = cursor.getString(0)
                recordedAt = cursor.getLong(3)
            }
            list.add(p)
        }
        cursor.close()
        return list
    }

    fun isEpisodeDisliked(episodeId: String): Boolean {
        val db = readableDatabase
        val cursor = db.query(TABLE_DISLIKED_EPISODES, null, "episode_id = ?", arrayOf(episodeId), null, null, null)
        val exists = cursor.moveToFirst()
        cursor.close()
        return exists
    }

    // ===== Manual Segment Marks =====

    fun saveManualSegmentMark(episodeId: String, segmentStart: Long, segmentEnd: Long, hasVoice: Boolean) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", episodeId)
            put("segment_start", segmentStart)
            put("segment_end", segmentEnd)
            put("has_voice", if (hasVoice) 1 else 0)
        }
        db.replace(TABLE_VOICE_SEGMENTS_MANUAL, null, values)
    }

    fun getManualSegmentMarks(episodeId: String): Cursor {
        val db = readableDatabase
        return db.query(TABLE_VOICE_SEGMENTS_MANUAL, null, "episode_id = ?", arrayOf(episodeId), null, null, "segment_start ASC")
    }

    fun removeManualSegmentMarks(episodeId: String) {
        val db = writableDatabase
        db.delete(TABLE_VOICE_SEGMENTS_MANUAL, "episode_id = ?", arrayOf(episodeId))
    }

    // ===== AI Voice Segments =====

    fun saveVoiceSegment(episodeId: String, segment: VoiceSegment) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", episodeId)
            put("segment_start", segment.start)
            put("segment_end", segment.end)
            put("has_voice", if (segment.hasVoice) 1 else 0)
            put("label", segment.label ?: "")
            put("is_simulated", if (segment.isSimulated) 1 else 0)
            // v3.2.71: 持久化指纹命中去重key与相似度（片段列表显示+复制）
            put("hit_key", segment.hitKey)
            put("hit_sim", segment.hitSim)
            // v3.2.75: 持久化兜底切分标记
            put("fallback_split", if (segment.isFallbackSplit) 1 else 0)
        }
        db.replace(TABLE_VOICE_SEGMENTS_AI, null, values)
    }

    fun saveVoiceSegments(episodeId: String, segments: List<VoiceSegment>) {
        val db = writableDatabase
        // v2.4.183: Use non-exclusive transaction so concurrent reads on the main thread
        // (e.g. segment button navigation) are not blocked while segments are being saved.
        db.beginTransactionNonExclusive()
        try {
            // 先清除旧数据
            db.delete(TABLE_VOICE_SEGMENTS_AI, "episode_id = ?", arrayOf(episodeId))
            for (segment in segments) {
                val values = ContentValues().apply {
                    put("episode_id", episodeId)
                    put("segment_start", segment.start)
                    put("segment_end", segment.end)
                    put("has_voice", if (segment.hasVoice) 1 else 0)
                    put("label", segment.label ?: "")
                    put("is_simulated", if (segment.isSimulated) 1 else 0)
                    // v3.2.75-fix: 批量保存此前漏写 hit_key/hit_sim（v3.2.71 只加在单条路径），
                    // 主路径走的是本批量函数，导致去重key持久化失效；一并补上并新增兜底切分标记
                    put("hit_key", segment.hitKey)
                    put("hit_sim", segment.hitSim)
                    put("fallback_split", if (segment.isFallbackSplit) 1 else 0)
                }
                db.insert(TABLE_VOICE_SEGMENTS_AI, null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getVoiceSegments(episodeId: String): List<VoiceSegment> {
        val segments = mutableListOf<VoiceSegment>()
        val db = readableDatabase
        val cursor = db.query(TABLE_VOICE_SEGMENTS_AI, null, "episode_id = ?", arrayOf(episodeId), null, null, "segment_start ASC")
        while (cursor.moveToNext()) {
            val seg = VoiceSegment(
                start = cursor.getLong(cursor.getColumnIndexOrThrow("segment_start")),
                end = cursor.getLong(cursor.getColumnIndexOrThrow("segment_end")),
                hasVoice = cursor.getInt(cursor.getColumnIndexOrThrow("has_voice")) == 1,
                label = cursor.getString(cursor.getColumnIndexOrThrow("label")),
                isSimulated = cursor.getInt(cursor.getColumnIndexOrThrow("is_simulated")) == 1,
                hitKey = if (cursor.getColumnIndex("hit_key") >= 0) cursor.getString(cursor.getColumnIndexOrThrow("hit_key")) else null,
                hitSim = if (cursor.getColumnIndex("hit_sim") >= 0) cursor.getInt(cursor.getColumnIndexOrThrow("hit_sim")) else 0,
                isFallbackSplit = cursor.getColumnIndex("fallback_split") >= 0 && cursor.getInt(cursor.getColumnIndexOrThrow("fallback_split")) == 1
            )
            segments.add(seg)
        }
        cursor.close()
        return segments
    }

    /**
     * v3.1.270-fix: 按前缀+时间段查询分段。
     * 用于跨天节目（如henan-private-car-2025-05-12-cross）：跨天ID与当天所有节目共享前缀，
     * 直接LIKE前缀匹配会合并无关节目的分段（用户反馈：分段总数暴涨到300+）。
     * 通过 episode_info.audio_url 中的时间段（如 _0930_1100.mp4）过滤，
     * 只合并属于同一节目时段的分段。分段按segment_start ASC排序返回。
     */
    fun getVoiceSegmentsByPrefixAndTime(episodeIdPrefix: String, timeRange: String): List<VoiceSegment> {
        val segments = mutableListOf<VoiceSegment>()
        if (episodeIdPrefix.isBlank() || timeRange.isBlank()) return segments
        val db = readableDatabase
        val sql = """
            SELECT s.segment_start, s.segment_end, s.has_voice, s.label, s.is_simulated, s.hit_key, s.hit_sim, s.fallback_split
            FROM $TABLE_VOICE_SEGMENTS_AI s
            JOIN $TABLE_EPISODE_INFO e ON s.episode_id = e.episode_id
            WHERE s.episode_id LIKE ? AND e.audio_url LIKE ?
            ORDER BY s.segment_start ASC
        """.trimIndent()
        try {
            val cursor = db.rawQuery(sql, arrayOf("$episodeIdPrefix-%", "%_${timeRange}.%"))
            while (cursor.moveToNext()) {
                segments.add(VoiceSegment(
                    start = cursor.getLong(0),
                    end = cursor.getLong(1),
                    hasVoice = cursor.getInt(2) == 1,
                    label = cursor.getString(3),
                    isSimulated = cursor.getInt(4) == 1,
                    hitKey = if (cursor.getColumnIndex("hit_key") >= 0) cursor.getString(5) else null,
                    hitSim = if (cursor.getColumnIndex("hit_sim") >= 0) cursor.getInt(6) else 0,
                    isFallbackSplit = cursor.getColumnIndex("fallback_split") >= 0 && cursor.getInt(7) == 1
                ))
            }
            cursor.close()
        } catch (_: Exception) {}
        return segments
    }

    fun clearVoiceSegments(episodeId: String) {
        val db = writableDatabase
        db.delete(TABLE_VOICE_SEGMENTS_AI, "episode_id = ?", arrayOf(episodeId))
    }

    // v2.4.150: Persist audio segmentation engine and timing per episode.
    fun saveSegmentAnalysisInfo(info: SegmentAnalysisInfo) {
        try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("episode_id", info.episodeId)
                put("engine_name", info.engineName)
                put("version_name", info.versionName)
                put("generated_at", info.generatedAt)
                put("processing_time_ms", info.processingTimeMs)
                put("audio_duration_ms", info.audioDurationMs)
                put("segment_count", info.segmentCount)
                put("dry_count", info.dryCount)
                put("water_count", info.waterCount)
            }
            db.replace(TABLE_SEGMENT_ANALYSIS_INFO, null, values)
        } catch (_: Exception) {}
    }

    fun getSegmentAnalysisInfo(episodeId: String): SegmentAnalysisInfo? {
        var info: SegmentAnalysisInfo? = null
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_SEGMENT_ANALYSIS_INFO,
                arrayOf("episode_id", "engine_name", "version_name", "generated_at", "processing_time_ms", "audio_duration_ms", "segment_count", "dry_count", "water_count"),
                "episode_id = ?", arrayOf(episodeId), null, null, null
            )
            if (cursor.moveToFirst()) {
                info = SegmentAnalysisInfo(
                    episodeId = cursor.getString(0),
                    engineName = cursor.getString(1),
                    versionName = cursor.getString(2) ?: "",
                    generatedAt = cursor.getLong(3),
                    processingTimeMs = cursor.getLong(4),
                    audioDurationMs = cursor.getLong(5),
                    segmentCount = cursor.getInt(6),
                    dryCount = cursor.getInt(7),
                    waterCount = cursor.getInt(8)
                )
            }
            cursor.close()
        } catch (_: Exception) {}
        return info
    }

    fun deleteSegmentAnalysisInfo(episodeId: String) {
        try {
            val db = writableDatabase
            db.delete(TABLE_SEGMENT_ANALYSIS_INFO, "episode_id = ?", arrayOf(episodeId))
        } catch (_: Exception) {}
    }

    // v2.4.155: Total duration of AI-detected dry segments for an episode.
    fun getDrySegmentsTotalDuration(episodeId: String): Long {
        var total = 0L
        try {
            val db = readableDatabase
            val cursor = db.rawQuery(
                "SELECT segment_start, segment_end FROM $TABLE_VOICE_SEGMENTS_AI WHERE episode_id = ? AND has_voice = 1 ORDER BY segment_start ASC",
                arrayOf(episodeId)
            )
            cursor.use {
                while (it.moveToNext()) {
                    val start = it.getLong(0)
                    val end = it.getLong(1)
                    if (end > start) total += (end - start)
                }
            }
        } catch (_: Exception) {}
        return total
    }

    // v2.4.155: Dry segment duration as a percentage of total audio duration.
    fun getDryPercentage(episodeId: String): Float {
        val info = getSegmentAnalysisInfo(episodeId) ?: return 0f
        if (info.audioDurationMs <= 0) return 0f
        val dryMs = getDrySegmentsTotalDuration(episodeId)
        return dryMs.toFloat() / info.audioDurationMs.toFloat() * 100f
    }

    // v2.4.44: Update segment count for an episode (for episode list display)
    fun updateEpisodeSegmentCount(episodeId: String, count: Int) {
        try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("segment_count", count)
            }
            db.update(TABLE_EPISODE_INFO, values, "episode_id = ?", arrayOf(episodeId))
        } catch (_: Exception) {}
    }

    // v2.4.44: Get segment count for an episode
    fun getEpisodeSegmentCount(episodeId: String): Int {
        try {
            val db = readableDatabase
            val cursor = db.rawQuery(
                "SELECT segment_count FROM $TABLE_EPISODE_INFO WHERE episode_id = ?",
                arrayOf(episodeId)
            )
            cursor.use {
                if (it.moveToFirst()) return it.getInt(0)
            }
        } catch (_: Exception) {}
        return 0
    }

    // v3.2.54-fix: 按 audio_url 反查同节目另一版本的 episode_id。
    // 根因（用户报 09-16-9 节目单只显示已缓存、同页 09-17-1 正常）：
    // 同一音频在 episode_info 可能存在构造版（预缓存序号）与 API 版两条记录，
    // audioUrl 相同但 ID 序号不同（去重注释 v3.1.279 实证）。分段数据存的是
    // 触发分段那个版本的 ID（预缓存序号），节目单去重择优保留的可能是另一版 ID，
    // 按行 ID 查分段三级全空 → 有分段却显示 0。用 audioUrl 关联找到另一版 ID 兜底。
    fun getEpisodeIdByAudioUrl(audioUrl: String, excludeId: String?): String? {
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_EPISODE_INFO, arrayOf("episode_id"),
                "audio_url = ? AND episode_id != ?",
                arrayOf(audioUrl, excludeId ?: ""), null, null, null, "1"
            )
            cursor.use {
                if (it.moveToFirst()) return it.getString(0)
            }
        } catch (_: Exception) {}
        return null
    }

    // ===== Episode Info (v2.2.4) =====

    // [Fix] Returns the effective broadcastAt and title for an episode, filling in the
    // current date and a default title ("广播节目录音_YYYY-MM-DD") when they are blank.
    // This guarantees episode_info rows always carry a non-empty date and title, even for
    // episodes auto-created from background/pre-cache recordings that arrived without them.
    // Uses isNullOrBlank() (rather than isBlank()) because Gson can assign null into a
    // non-nullable Kotlin String field when deserializing, which would NPE on isBlank().
    private fun normalizeEpisodeFields(episode: Episode): Pair<String, String> {
        val currentDate = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        val effectiveBroadcastAt =
            if (episode.broadcastAt.isNullOrBlank()) currentDate else episode.broadcastAt
        val effectiveTitle =
            if (episode.title.isNullOrBlank()) "广播节目录音_$currentDate" else episode.title
        return Pair(effectiveBroadcastAt, effectiveTitle)
    }

    fun saveEpisodeInfo(episode: Episode) {
        try {
            val db = writableDatabase
            // v3.1.279-fix: 防占位标题覆盖（同saveEpisodeInfos逻辑），保留DB已有的有效标题。
            if (!isEffectiveTitle(episode.title)) {
                try {
                    val cursor = db.query(TABLE_EPISODE_INFO, arrayOf("title"),
                        "episode_id = ?", arrayOf(episode.id), null, null, null)
                    if (cursor.moveToFirst()) {
                        val existingTitle = cursor.getString(cursor.getColumnIndexOrThrow("title"))
                        if (isEffectiveTitle(existingTitle)) {
                            episode.title = existingTitle
                        }
                    }
                    cursor.close()
                } catch (_: Exception) {}
            }
            val (effectiveBroadcastAt, effectiveTitle) = normalizeEpisodeFields(episode)
            // v3.1.41-fix: 如果duration为0，尝试保留DB中已有的duration，避免覆盖正确数据
            var finalDuration = episode.duration
            if (finalDuration <= 0) {
                try {
                    val cursor = db.query(TABLE_EPISODE_INFO, arrayOf("duration"),
                        "episode_id = ?", arrayOf(episode.id), null, null, null)
                    if (cursor.moveToFirst()) {
                        val existingDuration = cursor.getLong(cursor.getColumnIndexOrThrow("duration"))
                        if (existingDuration > 0) {
                            finalDuration = existingDuration
                        }
                    }
                    cursor.close()
                } catch (_: Exception) {}
            }
            val values = ContentValues().apply {
                put("episode_id", episode.id)
                put("date", effectiveBroadcastAt.substringBefore("T").take(10))
                put("title", effectiveTitle)
                put("broadcast_at", effectiveBroadcastAt)
                put("duration", finalDuration)
                // v2.4.148: Persist start/end timestamps for offline notification display.
                put("start_time", episode.startTime)
                put("end_time", episode.endTime)
                put("audio_url", episode.audioUrl)
                put("station_id", episode.stationId)
                put("station_name", episode.stationName)
                put("updated_at", System.currentTimeMillis())
            }
            db.replace(TABLE_EPISODE_INFO, null, values)
        } catch (_: Exception) {}
    }

    fun saveEpisodeInfos(episodes: List<Episode>) {
        try {
            val db = writableDatabase
            db.beginTransaction()
            try {
                for (episode in episodes) {
                    // v3.1.119: 不再跳过时长为0的节目。即使API返回duration=0也应入库，
                    // 后续可通过getEpisodeInfo从DB获取到节目信息（含startTime）。
                    // 如果duration为0，尝试保留DB中已有的duration（同saveEpisodeInfo单例版逻辑）。
                    if (episode.broadcastAt.isNullOrBlank()) {
                        continue
                    }
                    var finalDuration = episode.duration
                    if (finalDuration <= 0) {
                        try {
                            val cursor = db.query(TABLE_EPISODE_INFO, arrayOf("duration"),
                                "episode_id = ?", arrayOf(episode.id), null, null, null)
                            if (cursor.moveToFirst()) {
                                val existingDuration = cursor.getLong(cursor.getColumnIndexOrThrow("duration"))
                                if (existingDuration > 0) {
                                    finalDuration = existingDuration
                                }
                            }
                            cursor.close()
                        } catch (_: Exception) {}
                    }
                    // v3.1.279-fix: 防占位标题覆盖。若DB已有同episode_id的有效标题，
                    // 而本次写入的标题为空/占位（构造版"节目"等），保留已有标题，
                    // 避免构造版覆盖API版真实标题导致分段通知标题显示错误。
                    var finalTitle = episode.title
                    if (!isEffectiveTitle(finalTitle)) {
                        try {
                            val cursor = db.query(TABLE_EPISODE_INFO, arrayOf("title"),
                                "episode_id = ?", arrayOf(episode.id), null, null, null)
                            if (cursor.moveToFirst()) {
                                val existingTitle = cursor.getString(cursor.getColumnIndexOrThrow("title"))
                                if (isEffectiveTitle(existingTitle)) {
                                    finalTitle = existingTitle
                                    episode.title = finalTitle
                                }
                            }
                            cursor.close()
                        } catch (_: Exception) {}
                    }
                    val (effectiveBroadcastAt, effectiveTitle) = normalizeEpisodeFields(episode)
                    val values = ContentValues().apply {
                        put("episode_id", episode.id)
                        put("date", effectiveBroadcastAt.substringBefore("T").take(10))
                        put("title", effectiveTitle)
                        put("broadcast_at", effectiveBroadcastAt)
                        put("duration", finalDuration)
                        // v2.4.148: Persist start/end timestamps for offline notification display.
                        put("start_time", episode.startTime)
                        put("end_time", episode.endTime)
                        put("audio_url", episode.audioUrl)
                        put("station_id", episode.stationId)
                        put("station_name", episode.stationName)
                        put("updated_at", System.currentTimeMillis())
                    }
                    db.replace(TABLE_EPISODE_INFO, null, values)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (_: Exception) {}
    }

    /**
     * v3.2.29: 判断一个节目条目是否被某组真实节目完全覆盖（用于清理/过滤占位构造条目）。
     * 覆盖判定两段式：
     *  1) 完全覆盖：真实节目 startTime <= target.startTime 且 endTime >= target.endTime（endTime 有效）；
     *  2) 兜底覆盖：target 开始时间不早于"该日期最后一个真实节目"的开始时间，且该真实节目
     *     endTime 无效（视为延续到末尾）或 endTime 晚于 target 开始时间。
     * 场景：07-18《听朗读》19:00-24:00 为 5 小时整段长节目，若 API 仅返回 beginTime 导致
     * endTime 无效，兜底规则仍能识别其后 21:00-24:00 的占位《节目》为虚假条目。
     */
    fun isCoveredByRealEpisode(target: Episode, realEpisodes: List<Episode>): Boolean {
        if (target.startTime <= 0 || target.endTime <= target.startTime) return false
        // 1) 完全覆盖
        if (realEpisodes.any { o ->
                o.audioUrl != target.audioUrl && o.startTime > 0 && o.endTime > o.startTime &&
                    o.startTime <= target.startTime && o.endTime >= target.endTime
            }) return true
        // 2) 兜底：target 开始时间 >= 当天最后真实节目开始时间
        val lastReal = realEpisodes.filter { it.audioUrl != target.audioUrl && it.startTime > 0 }
            .maxByOrNull { it.startTime }
        if (lastReal != null && lastReal.startTime > 0 && target.startTime >= lastReal.startTime) {
            if (lastReal.endTime <= 0 || lastReal.endTime > target.startTime) return true
        }
        return false
    }

    // v3.2.29-fix: 删除该日期下被真实节目完全覆盖的占位构造条目。
    // 根因：预缓存 URL 构造（如 21:00-24:00《节目》）直接落库（episode_id 为
    // "stationId-date-slotIdx"），手动刷新（forceRefresh）用 API 真实节目
    // saveEpisodeInfos 只覆盖同 episode_id 记录，不同 ID 的虚假条目永远残留，
    // 导致"多次手动刷新后仍然存在"。
    fun deleteCoveredFakeEpisodes(stationId: String, dateStr: String, realEpisodes: List<Episode>) {
        try {
            if (realEpisodes.isEmpty()) return
            val db = writableDatabase
            val cursor = db.query(TABLE_EPISODE_INFO, null, "station_id = ? AND date = ?",
                arrayOf(stationId, dateStr), null, null, null)
            val toDelete = mutableListOf<String>()
            val realUrls = realEpisodes.mapNotNull { it.audioUrl }.toSet()
            while (cursor.moveToNext()) {
                val id = cursor.getString(cursor.getColumnIndexOrThrow("episode_id")) ?: ""
                val title = cursor.getString(cursor.getColumnIndexOrThrow("title")) ?: ""
                val audioUrl = cursor.getString(cursor.getColumnIndexOrThrow("audio_url")) ?: ""
                val startTime = cursor.getLong(cursor.getColumnIndexOrThrow("start_time"))
                val endTime = cursor.getLong(cursor.getColumnIndexOrThrow("end_time"))
                if (id.isBlank() || isEffectiveTitle(title)) continue
                if (startTime <= 0 || endTime <= startTime) continue
                if (audioUrl in realUrls) continue
                val target = Episode(
                    id = id, title = title, audioUrl = audioUrl,
                    startTime = startTime, endTime = endTime
                )
                if (isCoveredByRealEpisode(target, realEpisodes)) toDelete.add(id)
            }
            cursor.close()
            for (id in toDelete) {
                db.delete(TABLE_EPISODE_INFO, "episode_id = ?", arrayOf(id))
            }
            if (toDelete.isNotEmpty()) {
                Log.d("RadioDatabaseHelper", "deleteCoveredFakeEpisodes: deleted ${toDelete.size} covered fake episodes for $stationId $dateStr: $toDelete")
            }
        } catch (_: Exception) {}
    }

    // v3.2.29-fix: 过滤被同列表真实节目完全覆盖的占位条目（显示层用，不落库）
    fun filterCoveredFakeEpisodes(list: List<Episode>): List<Episode> {
        if (list.size < 2) return list
        val realList = list.filter { isEffectiveTitle(it.title) }
        if (realList.isEmpty()) return list
        return list.filter { ep ->
            if (isEffectiveTitle(ep.title)) return@filter true
            if (ep.startTime <= 0 || ep.endTime <= ep.startTime) return@filter true
            !isCoveredByRealEpisode(ep, realList)
        }
    }

    fun deleteEpisodeInfo(episodeId: String): Int {
        return try {
            writableDatabase.delete(TABLE_EPISODE_INFO, "episode_id = ?", arrayOf(episodeId))
        } catch (_: Exception) { 0 }
    }

    // v3.2.130: 删除某电台某日残留的调休虚拟条目（episode_id 以 virt- 开头），返回删除行数。
    // 用于"该日判定不再成立"时清掉旧版本写进 episode_info 的虚拟条目（只删虚拟，不动真实条目）。
    fun deleteVirtualEpisodesByStationDate(stationId: String, date: String): Int {
        return try {
            writableDatabase.delete(
                TABLE_EPISODE_INFO,
                "station_id = ? AND date = ? AND episode_id LIKE 'virt-%'",
                arrayOf(stationId, date)
            )
        } catch (_: Exception) { 0 }
    }

    // v3.2.130: 按 episode_id 批量删除（展示前剔除被真实条目覆盖的虚拟条目时使用）。
    fun deleteEpisodeInfosByIds(ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        return try {
            val placeholders = ids.joinToString(",") { "?" }
            writableDatabase.delete(TABLE_EPISODE_INFO, "episode_id IN ($placeholders)", ids.toTypedArray())
        } catch (_: Exception) { 0 }
    }

    fun getEpisodeInfo(episodeId: String): Episode? {
        try {
            val db = readableDatabase
            val cursor = db.query(TABLE_EPISODE_INFO, null, "episode_id = ?", arrayOf(episodeId), null, null, null)
            var ep: Episode? = null
            if (cursor.moveToFirst()) ep = cursorToEpisode(cursor)
            cursor.close()
            return ep
        } catch (_: Exception) {
            return null
        }
    }

    // v3.2.116: 取节目自己的播出日期（episode_info.date，YYYY-MM-DD）。
    // 标注写入时用它落 episode_date，不能用标注动作时间 created_at 代替；
    // 查不到（无该节目信息 / date 为空）返回 null，由调用方按"未知"处理。
    fun getEpisodeBroadcastDate(episodeId: String): String? {
        if (episodeId.isBlank()) return null
        return try {
            readableDatabase.query(
                TABLE_EPISODE_INFO, arrayOf("date"), "episode_id = ?", arrayOf(episodeId),
                null, null, null
            ).use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    // v2.4.92: Find episode by audio filename (for orphaned cached files not in preCacheList)
    fun getEpisodeByAudioFileName(fileName: String): Episode? {
        try {
            val db = readableDatabase
            val cursor = db.query(TABLE_EPISODE_INFO, null, "audio_url LIKE ?", arrayOf("%$fileName%"), null, null, null)
            var ep: Episode? = null
            if (cursor.moveToFirst()) ep = cursorToEpisode(cursor)
            cursor.close()
            return ep
        } catch (_: Exception) {
            return null
        }
    }

    fun getEpisodesByDateAndStation(stationId: String, date: String): List<Episode> {
        val list = mutableListOf<Episode>()
        try {
            val db = readableDatabase
            val cursor = db.query(TABLE_EPISODE_INFO, null, "station_id = ? AND date = ?",
                arrayOf(stationId, date), null, null, "broadcast_at ASC")
            while (cursor.moveToNext()) list.add(cursorToEpisode(cursor))
            cursor.close()
        } catch (_: Exception) {}
        // v3.1.276-fix: 同一节目槽位可能同时存在"构造版(URL生成)"与"API版"两条记录
        // （audioUrl相同但ID序号不同，episode_id主键无法合并）。按audioUrl去重，
        // 修复节目单出现重复节目及"预缓存节目排最前但无开始时间"的问题。
        // v3.1.279-fix: 去重优先级改为「标题有效 > broadcastAt完整度」。
        // 根因：构造版占位标题（"节目"等）若覆盖API版真实标题，会导致分段通知标题显示错误。
        val byUrl = HashMap<String, Episode>()
        val deduped = mutableListOf<Episode>()
        for (ep in list) {
            val key = ep.audioUrl?.takeIf { it.isNotBlank() } ?: (ep.id ?: "")
            if (key.isBlank()) {
                deduped.add(ep)
                continue
            }
            val existing = byUrl[key]
            if (existing == null) {
                byUrl[key] = ep
                deduped.add(ep)
            } else {
                val existingTitleOk = isEffectiveTitle(existing.title)
                val newTitleOk = isEffectiveTitle(ep.title)
                if (newTitleOk && !existingTitleOk) {
                    // 新版本标题有效而旧版本为占位 → 替换（真实标题优先）
                    val idx = deduped.indexOf(existing)
                    if (idx >= 0) {
                        deduped[idx] = ep
                        byUrl[key] = ep
                    }
                } else if (newTitleOk == existingTitleOk) {
                    // 标题有效性相同 → 再比较broadcastAt完整度（长度>=16可显示HH:mm）
                    val existingFull = (existing.broadcastAt?.length ?: 0) >= 16
                    val newFull = (ep.broadcastAt?.length ?: 0) >= 16
                    if (newFull && !existingFull) {
                        val idx = deduped.indexOf(existing)
                        if (idx >= 0) {
                            deduped[idx] = ep
                            byUrl[key] = ep
                        }
                    }
                }
            }
        }
        return deduped
    }

    /**
     * v3.1.279: 判断标题是否为"有效标题"（非空、非构造占位、非API缺省占位）。
     * 用于去重/防覆盖时的标题优先级比较。
     */
    private fun isEffectiveTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        if (title == "节目" || title == "未知节目") return false
        if (title.startsWith("广播节目录音")) return false
        return true
    }

    /**
     * v3.1.279: 按stationId查询历史节目信息（供槽号映射学习与标题反查）。
     * 按updated_at倒序，取最近的记录。
     */
    fun getEpisodeInfosByStation(stationId: String, limit: Int = 500): List<Episode> {
        val list = mutableListOf<Episode>()
        try {
            val db = readableDatabase
            val cursor = db.query(TABLE_EPISODE_INFO, null, "station_id = ?",
                arrayOf(stationId), null, null, "updated_at DESC LIMIT $limit")
            while (cursor.moveToNext()) list.add(cursorToEpisode(cursor))
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.2.125: 取全表节目的「id + 播出日期」，用于节假日表扩展后的存量全量重判。
     * 只读两列、不新建表、不做迁移；异常时返回空列表（调用方跳过重判）。
     */
    fun getAllEpisodeIdDates(): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        try {
            val db = readableDatabase
            val cursor = db.query(TABLE_EPISODE_INFO, arrayOf("episode_id", "date"),
                null, null, null, null, null)
            while (cursor.moveToNext()) {
                val id = cursor.getString(cursor.getColumnIndexOrThrow("episode_id")) ?: continue
                val date = cursor.getString(cursor.getColumnIndexOrThrow("date")) ?: continue
                if (id.isNotBlank() && date.length >= 10) list.add(Pair(id, date.substring(0, 10)))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    private fun cursorToEpisode(c: Cursor): Episode = Episode().apply {
        id = c.getString(c.getColumnIndexOrThrow("episode_id"))
        title = c.getString(c.getColumnIndexOrThrow("title")).takeIf { !it.isNullOrBlank() } ?: ""
        broadcastAt = c.getString(c.getColumnIndexOrThrow("broadcast_at")).takeIf { !it.isNullOrBlank() } ?: ""
        duration = c.getLong(c.getColumnIndexOrThrow("duration"))
        // v2.4.148: Restore start/end timestamps from DB cache.
        startTime = c.getLong(c.getColumnIndexOrThrow("start_time"))
        endTime = c.getLong(c.getColumnIndexOrThrow("end_time"))
        audioUrl = c.getString(c.getColumnIndexOrThrow("audio_url")).takeIf { !it.isNullOrBlank() } ?: ""
        stationId = c.getString(c.getColumnIndexOrThrow("station_id")).takeIf { !it.isNullOrBlank() } ?: ""
        stationName = c.getString(c.getColumnIndexOrThrow("station_name")).takeIf { !it.isNullOrBlank() } ?: ""
    }

    // ===== Audio Fingerprints (v3.0.2) =====

    fun saveAudioFingerprint(fingerprint: AudioFingerprint): Long {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("episode_id", fingerprint.episodeId)
            put("start_ms", fingerprint.startMs)
            put("end_ms", fingerprint.endMs)
            put("fingerprint", fingerprint.fingerprint)
            put("duration_ms", fingerprint.durationMs)
            put("created_at", fingerprint.createdAt.takeIf { it > 0 } ?: now)
            put("updated_at", now)
            put("note", fingerprint.note)
            put("is_gold_standard", if (fingerprint.isGoldStandard) 1 else 0)
            // v3.1.41: 保存最后匹配时间
            if (fingerprint.lastMatchedAt > 0) {
                put("last_matched_at", fingerprint.lastMatchedAt)
            }
        }
        return db.replace(TABLE_AUDIO_FINGERPRINTS, null, values)
    }

    // v3.1.3: 更新指纹备注
    fun updateFingerprintNote(id: Long, note: String): Int {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("note", note)
            put("updated_at", System.currentTimeMillis())
        }
        return db.update(TABLE_AUDIO_FINGERPRINTS, values, "id = ?", arrayOf(id.toString()))
    }

    fun updateAudioFingerprint(id: Long, episodeId: String, startMs: Long, endMs: Long, fingerprint: String, durationMs: Long): Int {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("episode_id", episodeId)
            put("start_ms", startMs)
            put("end_ms", endMs)
            put("fingerprint", fingerprint)
            put("duration_ms", durationMs)
            put("updated_at", System.currentTimeMillis())
        }
        return db.update(TABLE_AUDIO_FINGERPRINTS, values, "id = ?", arrayOf(id.toString()))
    }

    fun deleteAudioFingerprint(id: Long): Int {
        val db = writableDatabase
        return db.delete(TABLE_AUDIO_FINGERPRINTS, "id = ?", arrayOf(id.toString()))
    }

    fun deleteAudioFingerprintsByEpisode(episodeId: String): Int {
        val db = writableDatabase
        return db.delete(TABLE_AUDIO_FINGERPRINTS, "episode_id = ?", arrayOf(episodeId))
    }

    // v3.0.9: 删除指定 episode 在指定时间范围内的指纹，用于修正时避免重复入库
    fun deleteAudioFingerprintsByRange(episodeId: String, startMs: Long, endMs: Long): Int {
        val db = writableDatabase
        return db.delete(
            TABLE_AUDIO_FINGERPRINTS,
            "episode_id = ? AND start_ms = ? AND end_ms = ?",
            arrayOf(episodeId, startMs.toString(), endMs.toString())
        )
    }

    // v3.1.41: 更新指纹最后匹配时间（第一层指纹快筛命中时调用）
    // v3.2.34: 同时累计匹配次数 match_count 与节约时间 saved_time_ms（命中区间时长）
    fun updateFingerprintLastMatched(fingerprintId: Long, savedMs: Long = 0L) {
        try {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            // v3.2.34: 单条 SQL 自增匹配次数与累计节约时间
            db.execSQL(
                "UPDATE $TABLE_AUDIO_FINGERPRINTS SET last_matched_at = $now, updated_at = $now, match_count = match_count + 1, saved_time_ms = saved_time_ms + $savedMs WHERE id = $fingerprintId"
            )
        } catch (_: Exception) {}
    }

    // v3.1.41: 根据指纹ID批量更新最后匹配时间（第一层滑动窗口批量命中时调用）
    // v3.2.34: 同时累计匹配次数与节约时间
    fun batchUpdateFingerprintLastMatched(fingerprintIds: List<Long>, savedMs: Long = 0L) {
        if (fingerprintIds.isEmpty()) return
        try {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            db.execSQL(
                "UPDATE $TABLE_AUDIO_FINGERPRINTS SET last_matched_at = $now, updated_at = $now, match_count = match_count + 1, saved_time_ms = saved_time_ms + $savedMs WHERE id IN (${fingerprintIds.joinToString(",") { it.toString() }})"
            )
        } catch (_: Exception) {}
    }

    // v3.1.41: 清理过期指纹（连续两个月零匹配的人工指纹，且last_matched_at > 0表示已记录过匹配）
    // v3.2.32-fix: 清理范围扩展到自动晋升指纹。
    // 根因（用户三报"自动指纹晋升后从不匹配"）：观察池晋升的广告/片头内容会随排期下架，
    // 旧自动指纹内容不再播出 → 永久零匹配；而原清理只删金标准(is_gold_standard=1)，
    // 自动指纹(is_gold_standard=0)永不清理 → 死指纹无限累积（正式库469→476还在涨），
    // 每集"X/60命中"里大量是永不复播的死指纹，表现为"全部长时间从未匹配"。
    // 修复：自动指纹同样按2个月零匹配清理——从未匹配过(last_matched_at=0)的按创建时间兜底，
    // 新晋升指纹(created_at<2个月)不会被立即删除。
    fun cleanupExpiredFingerprints(): Int {
        var deleted = 0
        try {
            val db = writableDatabase
            val twoMonthsAgo = System.currentTimeMillis() - 60L * 24 * 60 * 60 * 1000 // 约2个月
            // 删除条件：
            // 1. is_gold_standard = 1（人工指纹）
            // 2. last_matched_at > 0（已经有过匹配记录）
            // 3. last_matched_at < twoMonthsAgo（最后匹配时间在2个月前）
            deleted = db.delete(
                TABLE_AUDIO_FINGERPRINTS,
                "is_gold_standard = 1 AND last_matched_at > 0 AND last_matched_at < ?",
                arrayOf(twoMonthsAgo.toString())
            )
            // v3.2.32-fix: 自动晋升指纹（is_gold_standard=0）：
            // 创建已满2个月 且 2个月内零匹配（last_matched_at < 2个月前，0=从未匹配也满足）→ 清理
            deleted += db.delete(
                TABLE_AUDIO_FINGERPRINTS,
                "is_gold_standard = 0 AND created_at < ? AND last_matched_at < ?",
                arrayOf(twoMonthsAgo.toString(), twoMonthsAgo.toString())
            )
            if (deleted > 0) {
                Log.i("RadioDatabaseHelper", "cleanupExpiredFingerprints: 删除了$deleted 个过期指纹（2个月未匹配，含自动晋升）")
            }
        } catch (e: Exception) {
            Log.e("RadioDatabaseHelper", "cleanupExpiredFingerprints failed: ${e.message}")
        }
        return deleted
    }

    /**
     * v3.2.81-fix: 清理"日期被构造版污染"的节目条目（问题2存量清理）。
     * v3.2.88: 统计 titleDows 时排除构造行；清理覆盖所有日期，不再只限周末。
     * 污染机制：预缓存构造节目时标题从DB历史按时段反查（旧实现不看日期），
     * 拿到别天/别星期排班的标题，以目标日期落库。
     * 判定：构造行（断面 id、占位标题、或 date 与 URL 内嵌日期不一致）直接删除；
     *       非构造行若该电台同标题的真实历史星期集合从不包含本行星期 → 删除。
     */
    fun cleanupMisdatedConstructedEpisodes(): Int {
        var deleted = 0
        try {
            val db = readableDatabase
            // 1) 统计每个电台每个标题出现过的星期集合（排除构造行，避免被污染数据自证）
            // v3.2.89: 同时建立"工作日(周一至周五) 电台|时段|标题"基线。
            // 根因：周末日期下的污染行 URL 内嵌日期与 date 一致、标题也是真实标题，
            // 旧判定认不出它是构造行，于是它把自己星期计入 titleDows，形成自证，永远删不掉。
            // 工作日节目单是可靠基线：周末某行的时段+标题若与工作日完全一致，即为工作日排班搬到周末。
            val titleDows = HashMap<String, HashMap<String, MutableSet<Int>>>()
            val workdaySlotTitles = HashSet<String>()
            val c1 = db.query(
                TABLE_EPISODE_INFO, arrayOf("episode_id", "station_id", "title", "broadcast_at", "date", "audio_url"),
                null, null, null, null, null
            )
            while (c1.moveToNext()) {
                val id = c1.getString(0)
                val st = c1.getString(1) ?: continue
                val ti = c1.getString(2) ?: continue
                val date = (c1.getString(4) ?: "").ifBlank { (c1.getString(3) ?: "").take(10) }
                val url = c1.getString(5)
                val dow = dayOfWeekOfDate(date)
                if (dow <= 0) continue
                if (dow in 2..6) {
                    val slot = extractSlotFromUrlForCleanup(url)
                    if (slot != null) workdaySlotTitles.add("$st|$slot|$ti")
                }
                // 统计真实星期集合时排除所有 jmd 下载/构造行，避免污染数据自证
                if (isConstructedRowForCleanup(id, ti, url, date)) continue
                if (url?.contains("/jmd_") == true) continue
                titleDows.getOrPut(st) { HashMap() }.getOrPut(ti) { HashSet() }.add(dow)
            }
            c1.close()
            // 2) 遍历所有 jmd 行：构造行直接删；真实标题若星期与历史不符也删（不限周末）
            val c2 = db.query(
                TABLE_EPISODE_INFO, arrayOf("episode_id", "station_id", "title", "date", "audio_url"),
                "audio_url LIKE ?", arrayOf("%/jmd_%"), null, null, null
            )
            val toDelete = mutableListOf<String>()
            while (c2.moveToNext()) {
                val id = c2.getString(0) ?: continue
                val st = c2.getString(1) ?: continue
                val ti = c2.getString(2) ?: continue
                val date = c2.getString(3) ?: continue
                val url = c2.getString(4)
                val dow = dayOfWeekOfDate(date)
                val constructed = isConstructedRowForCleanup(id, ti, url, date)
                val realDows = titleDows[st]?.get(ti)
                // v3.2.90: misdated 只用于清理周末行。真实历史样本可能稀疏，
                // 旧条件会据此误删正常工作日节目（实测一次删除 548 条工作日行），
                // 工作日排班本身是可靠基线，不再参与 misdated 删除。
                val misdated = realDows != null && realDows.isNotEmpty() &&
                    (dow == 1 || dow == 7) && !realDows.contains(dow)
                // v3.2.89: 周末行若与工作日排班的(时段,标题)完全一致，判为工作日节目单搬到周末。
                val slot = extractSlotFromUrlForCleanup(url)
                val weekdayMisfit = dow in 1..7 && (dow == 1 || dow == 7) && slot != null &&
                    workdaySlotTitles.contains("$st|$slot|$ti")
                if (constructed || misdated || weekdayMisfit) toDelete.add(id)
            }
            c2.close()
            if (toDelete.isNotEmpty()) {
                val wdb = writableDatabase
                for (id in toDelete) {
                    deleted += wdb.delete(TABLE_EPISODE_INFO, "episode_id = ?", arrayOf(id))
                }
                Log.i(
                    "RadioDatabaseHelper",
                    "cleanupMisdatedConstructedEpisodes: 删除 $deleted 条周末污染构造版: $toDelete"
                )
            }
        } catch (e: Exception) {
            Log.e("RadioDatabaseHelper", "cleanupMisdatedConstructedEpisodes failed: ${e.message}")
        }
        return deleted
    }

    /** v3.2.89: 从 sijiache_YYYYMMDD_HHMM_HHMM.mp4 提取时段键 HHMM_HHMM。 */
    private fun extractSlotFromUrlForCleanup(url: String?): String? {
        val u = url ?: return null
        val name = u.substringAfterLast('/').substringBefore('?').substringBefore('.')
        val parts = name.split('_')
        if (parts.size < 4) return null
        return "${parts[parts.size - 2]}_${parts[parts.size - 1]}"
    }

    /** v3.2.88: 构造行判定（断面 id、占位标题、或 date 与 URL 内嵌日期不一致）。 */
    private fun isConstructedRowForCleanup(id: String?, title: String?, url: String?, date: String?): Boolean {
        val u = url ?: return false
        if (!u.contains("/jmd_")) return false
        if (id?.contains("-cross") == true) return true
        if (title.isNullOrBlank() || title == "节目" || title == "未知节目" || title.startsWith("广播节目录音")) return true
        val m = Regex("/jmd_(\\d{8})/").find(u)?.groupValues?.getOrNull(1) ?: return false
        val urlDate = "${m.substring(0, 4)}-${m.substring(4, 6)}-${m.substring(6, 8)}"
        return !date.isNullOrBlank() && date.take(10) != urlDate
    }

    /** 解析 yyyy-MM-dd 得到 Calendar.DAY_OF_WEEK（北京时间）；失败返回 -1。 */
    private fun dayOfWeekOfDate(dateStr: String): Int {
        if (dateStr.length < 10) return -1
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            sdf.timeZone = java.util.TimeZone.getTimeZone("Asia/Shanghai")
            val d = sdf.parse(dateStr.take(10)) ?: return -1
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))
            cal.time = d
            cal.get(java.util.Calendar.DAY_OF_WEEK)
        } catch (_: Exception) { -1 }
    }

    fun getAudioFingerprintsByEpisode(episodeId: String): List<AudioFingerprint> {
        val list = mutableListOf<AudioFingerprint>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "fingerprint", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "episode_id = ? AND deleted = 0",
                arrayOf(episodeId),
                null, null,
                "created_at DESC"
            )
            while (cursor.moveToNext()) {
                list.add(cursorToAudioFingerprint(cursor))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    fun getAllAudioFingerprints(): List<AudioFingerprint> {
        val list = mutableListOf<AudioFingerprint>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "fingerprint", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "deleted = 0", null, null, null,
                "created_at DESC"
            )
            while (cursor.moveToNext()) {
                list.add(cursorToAudioFingerprint(cursor))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    // v3.2.6-fix: 轻量级列表查询，排除庞大的fingerprint列（base64字符串，每条数KB）
    // 用于指纹管理列表页面显示，避免加载全部指纹字符串导致OOM和UI卡顿
    fun getAudioFingerprintsForList(): List<AudioFingerprint> {
        val list = mutableListOf<AudioFingerprint>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "deleted = 0", null, null, null,
                "created_at DESC"
            )
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val episodeId = cursor.getString(1) ?: ""
                val startMs = cursor.getLong(2)
                val endMs = cursor.getLong(3)
                val durationMs = cursor.getLong(4)
                val createdAt = cursor.getLong(5)
                val updatedAt = cursor.getLong(6)
                val note = cursor.getString(7) ?: ""
                val isGoldStandard = cursor.getInt(8) == 1
                val lastMatchedAt = cursor.getLong(9)
                val matchCount = cursor.getInt(10)
                val savedTimeMs = cursor.getLong(11)
                list.add(AudioFingerprint(
                    id = id, episodeId = episodeId,
                    startMs = startMs, endMs = endMs,
                    fingerprint = "",  // 列表页不需要指纹字符串
                    durationMs = durationMs,
                    createdAt = createdAt, updatedAt = updatedAt,
                    note = note, isGoldStandard = isGoldStandard,
                    lastMatchedAt = lastMatchedAt,
                    matchCount = matchCount, savedTimeMs = savedTimeMs
                ))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    fun getAudioFingerprintCount(): Int {
        var count = 0
        try {
            val db = readableDatabase
            val cursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_AUDIO_FINGERPRINTS WHERE deleted = 0", null)
            if (cursor.moveToFirst()) count = cursor.getInt(0)
            cursor.close()
        } catch (_: Exception) {}
        return count
    }

    // v3.1.3: 读取 note 列（兼容旧数据库无该列的情况）
    // v3.2.2: 读取 is_gold_standard 列（兼容旧数据库无该列的情况）
    // v3.1.41: 读取 last_matched_at 列
    // v3.2.34: 读取 match_count/saved_time_ms 列
    private fun cursorToAudioFingerprint(c: Cursor): AudioFingerprint {
        val noteIdx = c.getColumnIndex("note")
        val goldIdx = c.getColumnIndex("is_gold_standard")
        val matchedIdx = c.getColumnIndex("last_matched_at")
        val matchCountIdx = c.getColumnIndex("match_count")
        val savedTimeIdx = c.getColumnIndex("saved_time_ms")
        return AudioFingerprint(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            episodeId = c.getString(c.getColumnIndexOrThrow("episode_id")),
            startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
            endMs = c.getLong(c.getColumnIndexOrThrow("end_ms")),
            fingerprint = c.getString(c.getColumnIndexOrThrow("fingerprint")),
            durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
            note = if (noteIdx >= 0) c.getString(noteIdx) ?: "" else "",
            isGoldStandard = if (goldIdx >= 0) c.getInt(goldIdx) == 1 else true,
            lastMatchedAt = if (matchedIdx >= 0) c.getLong(matchedIdx) else 0,
            matchCount = if (matchCountIdx >= 0) c.getInt(matchCountIdx) else 0,
            savedTimeMs = if (savedTimeIdx >= 0) c.getLong(savedTimeIdx) else 0
        )
    }

    // ===== Fingerprint Groups (v3.1.6) =====

    /**
     * v3.1.7: 保存或更新指纹分组（支持note字段）。
     */
    fun saveFingerprintGroup(group: FingerprintGroupInfo): Long {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("name", group.name)
            put("note", group.note)
            put("created_at", group.createdAt.takeIf { it > 0 } ?: now)
            put("updated_at", now)
        }
        if (group.id > 0) {
            db.update(TABLE_FINGERPRINT_GROUPS, values, "id = ?", arrayOf(group.id.toString()))
            return group.id
        }
        return db.insert(TABLE_FINGERPRINT_GROUPS, null, values)
    }

    /**
     * 删除指纹分组（级联删除成员）。
     */
    fun deleteFingerprintGroup(groupId: Long) {
        val db = writableDatabase
        db.delete(TABLE_FINGERPRINT_GROUP_MEMBERS, "group_id = ?", arrayOf(groupId.toString()))
        db.delete(TABLE_FINGERPRINT_GROUPS, "id = ?", arrayOf(groupId.toString()))
    }

    /**
     * v3.1.7: 获取所有指纹分组（支持note字段）。
     */
    fun getAllFingerprintGroups(): List<FingerprintGroupInfo> {
        val list = mutableListOf<FingerprintGroupInfo>()
        try {
            val db = readableDatabase
            val cursor = db.query(TABLE_FINGERPRINT_GROUPS, null, null, null, null, null, "created_at ASC")
            while (cursor.moveToNext()) {
                val noteIdx = cursor.getColumnIndex("note")
                list.add(FingerprintGroupInfo(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    name = cursor.getString(cursor.getColumnIndexOrThrow("name")) ?: "",
                    note = if (noteIdx >= 0) cursor.getString(noteIdx) ?: "" else "",
                    createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
                    updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at"))
                ))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.1.129: 获取所有分组的成员列表（跨所有分组）。
     */
    fun getAllGroupMembers(): List<FingerprintGroupMember> {
        val list = mutableListOf<FingerprintGroupMember>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_FINGERPRINT_GROUP_MEMBERS, null,
                "manually_removed = 0",
                null, null, null, null
            )
            while (cursor.moveToNext()) {
                list.add(FingerprintGroupMember(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    groupId = cursor.getLong(cursor.getColumnIndexOrThrow("group_id")),
                    fingerprintId = cursor.getLong(cursor.getColumnIndexOrThrow("fingerprint_id")),
                    isRepresentative = cursor.getInt(cursor.getColumnIndexOrThrow("is_representative")) == 1,
                    manuallyRemoved = cursor.getInt(cursor.getColumnIndexOrThrow("manually_removed")) == 1
                ))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * 获取指定分组的成员列表。
     */
    fun getGroupMembers(groupId: Long): List<FingerprintGroupMember> {
        val list = mutableListOf<FingerprintGroupMember>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_FINGERPRINT_GROUP_MEMBERS, null,
                "group_id = ? AND manually_removed = 0",
                arrayOf(groupId.toString()), null, null, null
            )
            while (cursor.moveToNext()) {
                list.add(FingerprintGroupMember(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    groupId = cursor.getLong(cursor.getColumnIndexOrThrow("group_id")),
                    fingerprintId = cursor.getLong(cursor.getColumnIndexOrThrow("fingerprint_id")),
                    isRepresentative = cursor.getInt(cursor.getColumnIndexOrThrow("is_representative")) == 1,
                    manuallyRemoved = cursor.getInt(cursor.getColumnIndexOrThrow("manually_removed")) == 1
                ))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * 添加成员到分组。
     */
    fun addGroupMember(groupId: Long, fingerprintId: Long, isRepresentative: Boolean = false): Long {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("group_id", groupId)
            put("fingerprint_id", fingerprintId)
            put("is_representative", if (isRepresentative) 1 else 0)
            put("manually_removed", 0)
        }
        return db.insert(TABLE_FINGERPRINT_GROUP_MEMBERS, null, values)
    }

    /**
     * 从分组中移除成员（标记为手动移除）。
     */
    fun removeGroupMember(memberId: Long) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("manually_removed", 1)
        }
        db.update(TABLE_FINGERPRINT_GROUP_MEMBERS, values, "id = ?", arrayOf(memberId.toString()))
    }

    /**
     * 清除所有分组数据（重新计算前使用）。
     */
    fun clearAllGroups() {
        val db = writableDatabase
        db.delete(TABLE_FINGERPRINT_GROUP_MEMBERS, null, null)
        db.delete(TABLE_FINGERPRINT_GROUPS, null, null)
    }

    /**
     * 根据指纹ID获取其所属分组信息。
     */
    fun getFingerprintGroupsByFingerprintId(fingerprintId: Long): List<FingerprintGroupInfo> {
        val list = mutableListOf<FingerprintGroupInfo>()
        try {
            val db = readableDatabase
            val cursor = db.rawQuery(
                "SELECT g.* FROM $TABLE_FINGERPRINT_GROUPS g " +
                "INNER JOIN $TABLE_FINGERPRINT_GROUP_MEMBERS m ON g.id = m.group_id " +
                "WHERE m.fingerprint_id = ? AND m.manually_removed = 0",
                arrayOf(fingerprintId.toString())
            )
            while (cursor.moveToNext()) {
                list.add(FingerprintGroupInfo(
                    id = cursor.getLong(cursor.getColumnIndexOrThrow("id")),
                    name = cursor.getString(cursor.getColumnIndexOrThrow("name")) ?: "",
                    createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
                    updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at"))
                ))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.1.7: 更新分组名称。
     */
    fun updateGroupName(groupId: Long, name: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("name", name)
            put("updated_at", System.currentTimeMillis())
        }
        db.update(TABLE_FINGERPRINT_GROUPS, values, "id = ?", arrayOf(groupId.toString()))
    }

    /**
     * v3.1.7: 更新分组备注。
     */
    fun updateGroupNote(groupId: Long, note: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("note", note)
            put("updated_at", System.currentTimeMillis())
        }
        db.update(TABLE_FINGERPRINT_GROUPS, values, "id = ?", arrayOf(groupId.toString()))
    }

    // ===== 金标准指纹 & 正式指纹库 (v3.2.2) =====

    /**
     * v3.2.2: 获取金标准指纹（人工录入的，is_gold_standard=1）。
     * 仅用于第三层指纹漏判召回。
     */
    fun getGoldStandardFingerprints(): List<AudioFingerprint> {
        val list = mutableListOf<AudioFingerprint>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "fingerprint", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "is_gold_standard = 1 AND deleted = 0",
                null, null, null,
                "created_at DESC"
            )
            while (cursor.moveToNext()) {
                list.add(cursorToAudioFingerprint(cursor))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.2.2: 获取自动晋升指纹（is_gold_standard = 0）。
     * 用于查看和管理自动晋升的指纹。
     */
    fun getAutomaticFingerprints(): List<AudioFingerprint> {
        val list = mutableListOf<AudioFingerprint>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "fingerprint", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "is_gold_standard = 0 AND deleted = 0",
                null, null, null,
                "created_at DESC"
            )
            while (cursor.moveToNext()) {
                list.add(cursorToAudioFingerprint(cursor))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.2.2: 获取自动晋升指纹总数。
     */
    fun getAutomaticFingerprintsCount(): Int {
        var count = 0
        try {
            val db = readableDatabase
            val cursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_AUDIO_FINGERPRINTS WHERE is_gold_standard = 0 AND deleted = 0", null)
            if (cursor.moveToFirst()) count = cursor.getInt(0)
            cursor.close()
        } catch (_: Exception) {}
        return count
    }

    /**
     * v3.2.2: 获取正式指纹库全部指纹（金标准 + 自动晋升）。
     * 用于第一层指纹快筛。
     */
    fun getFormalLibraryFingerprints(): List<AudioFingerprint> {
        // 正式库 = audio_fingerprints 表中所有记录（金标准 + 自动晋升）
        return getAllAudioFingerprints()
    }

    // ===== 候选指纹观察池 (v3.2.2) =====

    /**
     * v3.2.2: 观察池候选指纹数据类。
     */
    data class ObservationPoolCandidate(
        val id: Long = 0,
        val fingerprintHash: String = "",
        val fingerprint: String = "",
        val episodeId: String = "",
        val durationMs: Long = 0,
        // v3.2.36: 候选指纹的原始起止时间（晋升时写入正式库，替代写死的 start_ms=0）
        val startMs: Long = 0,
        val endMs: Long = 0,
        val similarity: Float = 0.82f,
        val hitCount: Int = 1,
        val lastHitTime: Long = System.currentTimeMillis(),
        val expiredAt: Long = System.currentTimeMillis() + 30L * 24 * 60 * 60 * 1000,
        val createdAt: Long = System.currentTimeMillis(),
        val updatedAt: Long = System.currentTimeMillis()
    )

    /**
     * v3.2.2: 保存候选指纹到观察池。
     * 前置条件已校验：时长15s~600s、相似度≥0.82、非重复。
     */
    fun saveObservationPoolCandidate(candidate: ObservationPoolCandidate): Long {
        val db = writableDatabase
        // 先检查是否已达容量上限
        val countCursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_FINGERPRINT_OBSERVATION_POOL", null)
        var currentCount = 0
        if (countCursor.moveToFirst()) currentCount = countCursor.getInt(0)
        countCursor.close()
        if (currentCount >= OBSERVATION_POOL_MAX_CAPACITY) {
            // 容量已满，删除最旧的候选
            db.execSQL("DELETE FROM $TABLE_FINGERPRINT_OBSERVATION_POOL WHERE id IN (SELECT id FROM $TABLE_FINGERPRINT_OBSERVATION_POOL ORDER BY last_hit_time ASC LIMIT ${currentCount - OBSERVATION_POOL_MAX_CAPACITY + 1})")
        }

        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("fingerprint_hash", candidate.fingerprintHash)
            put("fingerprint", candidate.fingerprint)
            put("episode_id", candidate.episodeId)
            put("duration_ms", candidate.durationMs)
            put("start_ms", candidate.startMs)
            put("end_ms", candidate.endMs)
            put("similarity", candidate.similarity)
            put("hit_count", candidate.hitCount)
            put("last_hit_time", candidate.lastHitTime)
            put("expired_at", candidate.expiredAt)
            put("created_at", now)
            put("updated_at", now)
        }
        return db.insert(TABLE_FINGERPRINT_OBSERVATION_POOL, null, values)
    }

    /**
     * v3.2.2: 获取观察池中所有候选指纹。
     */
    fun getAllObservationPoolCandidates(): List<ObservationPoolCandidate> {
        val list = mutableListOf<ObservationPoolCandidate>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_FINGERPRINT_OBSERVATION_POOL,
                null, null, null, null, null,
                "last_hit_time DESC"
            )
            while (cursor.moveToNext()) {
                list.add(cursorToObservationPoolCandidate(cursor))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.2.2: 检查候选指纹是否与正式库或观察池中的指纹重复（相似度 > 0.92）。
     * @return true 表示重复，不应新增
     */
    fun isDuplicateFingerprint(fingerprint: String, threshold: Float = 0.92f): Boolean {
        try {
            // 检查正式库
            val formalFps = getAllAudioFingerprints()
            for (fp in formalFps) {
                val sim = ChromaprintExtractor.compareFingerprints(fingerprint, fp.fingerprint)
                if (sim > threshold) return true
            }
            // 检查观察池
            val poolFps = getAllObservationPoolCandidates()
            for (fp in poolFps) {
                val sim = ChromaprintExtractor.compareFingerprints(fingerprint, fp.fingerprint)
                if (sim > threshold) return true
            }
        } catch (_: Exception) {}
        return false
    }

    /**
     * v3.2.2: 增加观察池候选的跨节目命中计数。
     * v3.1.129: 移除同一节目ID不重复计数的检查。
     * 原检查导致候选广告水段因重复出现而无法晋升（用户反馈9条全部命中一次但长时间无晋升）。
     * 广播广告的同一水位段会在同一节目中重复出现，移除后让同一节目的重复水段也能被识别和计数。
     * @return true 表示命中计数已增加
     */
    fun incrementObservationPoolHit(poolId: Long, episodeId: String, hitCountThreshold: Int = 3): Boolean {
        val db = writableDatabase
        try {
            // 查询当前候选信息
            val cursor = db.query(
                TABLE_FINGERPRINT_OBSERVATION_POOL,
                arrayOf("episode_id", "hit_count"),
                "id = ?", arrayOf(poolId.toString()),
                null, null, null
            )
            if (!cursor.moveToFirst()) { cursor.close(); return false }
            val currentHitCount = cursor.getInt(1)
            cursor.close()

            // v3.1.129: 移除 episodeId 检查，每次命中都增加计数。
            // 广播广告的同一水位段会在同一节目中重复出现，
            // 移除该检查让同一节目的重复水段也能被识别和晋升。

            val now = System.currentTimeMillis()
            val newHitCount = currentHitCount + 1
            val expiredAt = now + 30L * 24 * 60 * 60 * 1000  // 重新计时30天

            val values = ContentValues().apply {
                put("hit_count", newHitCount)
                put("last_hit_time", now)
                put("expired_at", expiredAt)
                put("updated_at", now)
            }
            db.update(TABLE_FINGERPRINT_OBSERVATION_POOL, values, "id = ?", arrayOf(poolId.toString()))

            // 如果达到晋升阈值，自动晋升
            if (newHitCount >= hitCountThreshold) {
                promoteObservationPoolToFormalLibrary(poolId)
            }
            return true
        } catch (_: Exception) { return false }
    }

    /**
     * v3.2.2: 将观察池候选晋升到正式指纹库。
     * 设置 is_gold_standard = 0（自动晋升，非金标准）。
     */
    private fun promoteObservationPoolToFormalLibrary(poolId: Long) {
        try {
            val db = writableDatabase
            val cursor = db.query(
                TABLE_FINGERPRINT_OBSERVATION_POOL,
                arrayOf("fingerprint", "episode_id", "duration_ms", "start_ms", "end_ms"),
                "id = ?", arrayOf(poolId.toString()),
                null, null, null
            )
            if (!cursor.moveToFirst()) { cursor.close(); return }
            val fingerprint = cursor.getString(0)
            val episodeId = cursor.getString(1)
            val durationMs = cursor.getLong(2)
            // v3.2.36: 晋升写入候选的原始起止时间（此前无 start/end 列，只能写死 0~duration，
            // 导致自动指纹开始时间全部显示 0 分 0 秒）；旧候选两列为 0 时回退原行为。
            var startMs = cursor.getLong(3)
            var endMs = cursor.getLong(4)
            if (endMs <= startMs) {
                startMs = 0L
                endMs = durationMs
            }
            cursor.close()

            // 添加到正式指纹库（is_gold_standard = 0）
            val now = System.currentTimeMillis()
            val values = ContentValues().apply {
                put("episode_id", episodeId)
                put("start_ms", startMs)
                put("end_ms", endMs)
                put("fingerprint", fingerprint)
                put("duration_ms", durationMs)
                put("created_at", now)
                put("updated_at", now)
                // 不设置last_matched_at，晋升后第一次在滑动窗口中命中时自然更新
                put("note", "自动晋升（观察池）")
                put("is_gold_standard", 0)
            }
            db.insert(TABLE_AUDIO_FINGERPRINTS, null, values)

            // 从观察池删除
            db.delete(TABLE_FINGERPRINT_OBSERVATION_POOL, "id = ?", arrayOf(poolId.toString()))

            Log.i("RadioDatabaseHelper", "promoteObservationPoolToFormalLibrary: 候选指纹#${poolId}晋升为正式指纹")
        } catch (e: Exception) {
            Log.e("RadioDatabaseHelper", "promoteObservationPoolToFormalLibrary failed: ${e.message}")
        }
    }

    /**
     * v3.2.2: 清理过期观察池候选（30天未命中）。
     */
    fun cleanupExpiredObservationPool() {
        try {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            val deleted = db.delete(TABLE_FINGERPRINT_OBSERVATION_POOL, "expired_at < ?", arrayOf(now.toString()))
            if (deleted > 0) {
                Log.i("RadioDatabaseHelper", "cleanupExpiredObservationPool: 删除了$deleted 个过期候选指纹")
            }
        } catch (e: Exception) {
            Log.e("RadioDatabaseHelper", "cleanupExpiredObservationPool failed: ${e.message}")
        }
    }

    /**
     * v3.2.2: 获取达到晋升条件的观察池候选（hit_count >= threshold）。
     */
    fun getPromotableCandidates(threshold: Int = 3): List<ObservationPoolCandidate> {
        val list = mutableListOf<ObservationPoolCandidate>()
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_FINGERPRINT_OBSERVATION_POOL,
                null,
                "hit_count >= ?",
                arrayOf(threshold.toString()),
                null, null,
                "last_hit_time ASC"
            )
            while (cursor.moveToNext()) {
                list.add(cursorToObservationPoolCandidate(cursor))
            }
            cursor.close()
        } catch (_: Exception) {}
        return list
    }

    /**
     * v3.2.2: 根据指纹hash查找观察池候选。
     */
    fun findObservationPoolCandidateByHash(hash: String): ObservationPoolCandidate? {
        try {
            val db = readableDatabase
            val cursor = db.query(
                TABLE_FINGERPRINT_OBSERVATION_POOL,
                null,
                "fingerprint_hash = ?",
                arrayOf(hash),
                null, null, null
            )
            var candidate: ObservationPoolCandidate? = null
            if (cursor.moveToFirst()) {
                candidate = cursorToObservationPoolCandidate(cursor)
            }
            cursor.close()
            return candidate
        } catch (_: Exception) { return null }
    }

    /**
     * v3.2.2: 获取观察池候选总数。
     */
    fun getObservationPoolCount(): Int {
        var count = 0
        try {
            val db = readableDatabase
            val cursor = db.rawQuery("SELECT COUNT(*) FROM $TABLE_FINGERPRINT_OBSERVATION_POOL", null)
            if (cursor.moveToFirst()) count = cursor.getInt(0)
            cursor.close()
        } catch (_: Exception) {}
        return count
    }

    /**
     * v3.2.2: 按ID删除观察池候选指纹。
     */
    fun deleteObservationPoolCandidate(id: Long) {
        try {
            val db = writableDatabase
            db.delete(TABLE_FINGERPRINT_OBSERVATION_POOL, "id = ?", arrayOf(id.toString()))
        } catch (_: Exception) {}
    }

    // ===== v3.2.111: 小节目边界人工标注 =====

    /**
     * 写入一条边界标注。
     * 单点标注只有一端：anchor=start 时 start_ms=该片段起点、end_ms 为 null；
     * anchor=end 时 start_ms=该片段起点（便于回溯），end_ms=该片段终点；
     * anchor=both（完整小节目）两端必须都有，且来自同一次判断（同一条记录）。
     * @return 新记录 id，失败返回 -1
     */
    fun insertSegmentAnnotation(annotation: SegmentAnnotation): Long {
        return try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("episode_id", annotation.episodeId)
                put("fingerprint_id", annotation.fingerprintId)
                put("program_key", annotation.programKey)
                put("start_ms", annotation.startMs)
                if (annotation.endMs != null) put("end_ms", annotation.endMs) else putNull("end_ms")
                put("anchor", annotation.anchor)
                put("src", annotation.src)
                put("feat_json", annotation.featJson)
                put("conf", annotation.conf)
                put("created_at", if (annotation.createdAt > 0) annotation.createdAt else System.currentTimeMillis())
                // v3.2.116: 节目播出日期（YYYY-MM-DD）；未知写 NULL，保持与"当天"可区分
                val epDate = annotation.episodeDate?.takeIf { it.isNotBlank() }
                if (epDate != null) put("episode_date", epDate) else putNull("episode_date")
                put("deleted", if (annotation.deleted) 1 else 0)
            }
            db.insert(TABLE_SEGMENT_ANNOTATIONS, null, values)
        } catch (e: Exception) {
            Log.w("RadioDatabaseHelper", "insertSegmentAnnotation failed: ${e.message}")
            -1L
        }
    }

    /** 读取某节目的全部有效标注（deleted=0，按时间点升序） */
    // ===== v3.2.126 小节目 mini_programs =====

    /**
     * v3.2.127: 按用户手动时间切分一个已有 AI 分段。
     * 只改动被切的那一段（episode_id + 原 segment_start），其余段不动；
     * 新段继承原段的 has_voice/label/hit_key/hit_sim/fallback_split/is_simulated。
     */
    fun replaceAiSegment(
        episodeId: String,
        oldSegmentStart: Long,
        newSegments: List<com.radio.app.models.VoiceSegment>
    ): Boolean {
        val db = writableDatabase
        return try {
            db.beginTransaction()
            db.delete(TABLE_VOICE_SEGMENTS_AI, "episode_id=? AND segment_start=?",
                arrayOf(episodeId, oldSegmentStart.toString()))
            for (s in newSegments) {
                val cv = ContentValues().apply {
                    put("episode_id", episodeId)
                    put("segment_start", s.start)
                    put("segment_end", s.end)
                    put("has_voice", if (s.hasVoice) 1 else 0)
                    put("label", s.label ?: "")
                    put("is_simulated", if (s.isSimulated) 1 else 0)
                    put("hit_key", s.hitKey ?: "")
                    put("hit_sim", s.hitSim)
                    put("fallback_split", if (s.isFallbackSplit) 1 else 0)
                }
                db.insertWithOnConflict(TABLE_VOICE_SEGMENTS_AI, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
            true
        } catch (e: Exception) {
            android.util.Log.w("RadioDatabaseHelper", "replaceAiSegment failed: ${e.message}")
            false
        } finally {
            try { db.endTransaction() } catch (_: Exception) {}
        }
    }

    fun countAudioFingerprints(): Int {
        val db = readableDatabase
        return try {
            db.rawQuery("SELECT COUNT(*) FROM $TABLE_AUDIO_FINGERPRINTS WHERE deleted = 0", null).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
        } catch (e: Exception) { 0 }
    }

    fun insertMiniProgram(p: MiniProgram): Long {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("episode_id", p.episodeId)
            put("program_key", p.programKey)
            put("station_id", p.stationId)
            put("start_ms", p.startMs)
            if (p.endMs == null) putNull("end_ms") else put("end_ms", p.endMs!!)
            put("anchor", p.anchor)
            put("name", p.name)
            put("source", p.source)
            put("fingerprint_id", p.fingerprintId)
            put("feat_json", p.featJson)
            put("conf", p.conf)
            if (p.episodeDate.isNullOrBlank()) putNull("episode_date") else put("episode_date", p.episodeDate)
            put("slot", p.slot)
            put("template_state", p.templateState)
            put("deleted", 0)
            put("dedup_group", p.dedupGroup)
            put("dup_of_id", p.dupOfId)
            put("created_at", if (p.createdAt > 0) p.createdAt else now)
            put("updated_at", now)
        }
        return try { db.insert(TABLE_MINI_PROGRAMS, null, cv) } catch (e: Exception) { -1L }
    }

    fun updateMiniProgram(p: MiniProgram): Boolean {
        if (p.id <= 0) return false
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("start_ms", p.startMs)
            if (p.endMs == null) putNull("end_ms") else put("end_ms", p.endMs!!)
            put("anchor", p.anchor)
            put("name", p.name)
            if (p.episodeDate.isNullOrBlank()) putNull("episode_date") else put("episode_date", p.episodeDate)
            put("slot", p.slot)
            put("template_state", p.templateState)
            put("updated_at", System.currentTimeMillis())
        }
        return try { db.update(TABLE_MINI_PROGRAMS, cv, "id=?", arrayOf(p.id.toString())) > 0 } catch (e: Exception) { false }
    }

    fun softDeleteMiniProgram(id: Long): Boolean {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("deleted", 1)
            put("updated_at", System.currentTimeMillis())
        }
        return try { db.update(TABLE_MINI_PROGRAMS, cv, "id=?", arrayOf(id.toString())) > 0 } catch (e: Exception) { false }
    }

    fun getMiniProgramById(id: Long): MiniProgram? =
        queryMiniPrograms("id = ? AND deleted = 0", arrayOf(id.toString()), null).firstOrNull()

    /** 某集的小节目（含单点标注），按起点升序 */
    fun getMiniPrograms(episodeId: String): List<MiniProgram> =
        queryMiniPrograms("episode_id = ? AND deleted = 0", arrayOf(episodeId), "start_ms ASC")

    /** 管理页搜索：关键词匹配名称/节目id/栏目标识，source=all/null 不过滤 */
    fun searchMiniPrograms(keyword: String, source: String?): List<MiniProgram> {
        val where = StringBuilder("deleted = 0")
        val args = mutableListOf<String>()
        if (keyword.isNotBlank()) {
            where.append(" AND (name LIKE ? OR episode_id LIKE ? OR program_key LIKE ?)")
            val k = "%$keyword%"
            args += k; args += k; args += k
        }
        if (!source.isNullOrBlank() && source != "all") {
            where.append(" AND source = ?")
            args += source
        }
        return queryMiniPrograms(where.toString(), args.toTypedArray(), "updated_at DESC")
    }

    fun countMiniPrograms(): Int {
        val db = readableDatabase
        return try {
            db.rawQuery("SELECT COUNT(*) FROM $TABLE_MINI_PROGRAMS WHERE deleted = 0", null).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
        } catch (e: Exception) { 0 }
    }

    /** 删除该片段对应的小节目（按起点+终点匹配，端点容差 1ms） */
    fun softDeleteMiniProgramsBySegment(episodeId: String, startMs: Long, endMs: Long?): Int {
        val targets = getMiniPrograms(episodeId).filter {
            it.startMs == startMs && (it.endMs == null || endMs == null || it.endMs == endMs)
        }
        var n = 0
        for (t in targets) if (softDeleteMiniProgram(t.id)) n++
        return n
    }

    // ===== v3.2.128: 完整小节目去重（内容组 / 实例重复 / 金指纹合并） =====

    /** 查重对象：只取"完整小节目"（首尾都记、区间有效、未删） */
    fun getCompleteMiniPrograms(): List<MiniProgram> =
        queryMiniPrograms(
            "deleted = 0 AND anchor = 'both' AND end_ms IS NOT NULL AND end_ms > start_ms",
            emptyArray(), "id ASC"
        )

    /** 组标识 + 保留条指针回写（同一次播出被判重复的记录也在 deleted=1 后保留这两个字段，便于恢复） */
    fun setMiniProgramDedup(id: Long, group: String, dupOfId: Long): Boolean {
        if (id <= 0) return false
        val cv = ContentValues().apply {
            put("dedup_group", group)
            put("dup_of_id", dupOfId)
            put("updated_at", System.currentTimeMillis())
        }
        return try {
            writableDatabase.update(TABLE_MINI_PROGRAMS, cv, "id=?", arrayOf(id.toString())) > 0
        } catch (e: Exception) { false }
    }

    /** 同一次播出内的重复：软删 + 记组标识 + 指向保留条（不物理删） */
    fun softDeleteMiniProgramAsDuplicate(id: Long, group: String, keepId: Long): Boolean {
        if (id <= 0) return false
        val cv = ContentValues().apply {
            put("deleted", 1)
            put("dedup_group", group)
            put("dup_of_id", keepId)
            put("updated_at", System.currentTimeMillis())
        }
        return try {
            writableDatabase.update(TABLE_MINI_PROGRAMS, cv, "id=?", arrayOf(id.toString())) > 0
        } catch (e: Exception) { false }
    }

    /** 让同内容的播出实例共用同一条金指纹 */
    fun setMiniProgramFingerprintId(id: Long, fingerprintId: Long): Boolean {
        if (id <= 0 || fingerprintId <= 0) return false
        val cv = ContentValues().apply {
            put("fingerprint_id", fingerprintId)
            put("updated_at", System.currentTimeMillis())
        }
        return try {
            writableDatabase.update(TABLE_MINI_PROGRAMS, cv, "id=?", arrayOf(id.toString())) > 0
        } catch (e: Exception) { false }
    }

    /** 把指向 fromFp 的小节目全部改指 toFp；返回受影响条数 */
    fun repointMiniProgramFingerprint(fromFp: Long, toFp: Long): Int {
        if (fromFp <= 0 || toFp <= 0 || fromFp == toFp) return 0
        val cv = ContentValues().apply {
            put("fingerprint_id", toFp)
            put("updated_at", System.currentTimeMillis())
        }
        return try {
            writableDatabase.update(TABLE_MINI_PROGRAMS, cv, "fingerprint_id=?", arrayOf(fromFp.toString()))
        } catch (e: Exception) { 0 }
    }

    /** 金指纹合并后冗余指纹软删（deleted=1，保留原始数据可恢复） */
    fun softDeleteAudioFingerprint(id: Long): Boolean {
        if (id <= 0) return false
        val cv = ContentValues().apply {
            put("deleted", 1)
            put("updated_at", System.currentTimeMillis())
        }
        return try {
            writableDatabase.update(TABLE_AUDIO_FINGERPRINTS, cv, "id=?", arrayOf(id.toString())) > 0
        } catch (e: Exception) { false }
    }

    /** 按 id 取未删指纹（查重取比对素材用） */
    fun getAudioFingerprintById(id: Long): AudioFingerprint? {
        if (id <= 0) return null
        return try {
            readableDatabase.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "fingerprint", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "id = ? AND deleted = 0", arrayOf(id.toString()), null, null, null, "1"
            ).use { if (it.moveToFirst()) cursorToAudioFingerprint(it) else null }
        } catch (e: Exception) { null }
    }

    /** 按 episode + 起止（容差 toleranceMs）反查未删指纹；结束差之和最小者优先 */
    fun findAudioFingerprintByRange(episodeId: String, startMs: Long, endMs: Long, toleranceMs: Long = 200L): AudioFingerprint? {
        if (episodeId.isBlank() || endMs <= startMs) return null
        return try {
            readableDatabase.query(
                TABLE_AUDIO_FINGERPRINTS,
                arrayOf("id", "episode_id", "start_ms", "end_ms", "fingerprint", "duration_ms", "created_at", "updated_at", "note", "is_gold_standard", "last_matched_at", "match_count", "saved_time_ms"),
                "episode_id = ? AND deleted = 0 AND ABS(start_ms - ?) <= ? AND ABS(end_ms - ?) <= ?",
                arrayOf(episodeId, startMs.toString(), toleranceMs.toString(), endMs.toString(), toleranceMs.toString()),
                null, null,
                "ABS(start_ms - $startMs) + ABS(end_ms - $endMs) ASC, id ASC", "1"
            ).use { if (it.moveToFirst()) cursorToAudioFingerprint(it) else null }
        } catch (e: Exception) { null }
    }

    private fun queryMiniPrograms(where: String, args: Array<String>, order: String?): List<MiniProgram> {
        val db = readableDatabase
        val out = mutableListOf<MiniProgram>()
        val sql = "SELECT * FROM $TABLE_MINI_PROGRAMS WHERE $where" + (order?.let { " ORDER BY $it" } ?: "")
        try {
            db.rawQuery(sql, args).use { c ->
                val dgIdx = c.getColumnIndex("dedup_group")
                val dupIdx = c.getColumnIndex("dup_of_id")
                while (c.moveToNext()) {
                    out += MiniProgram(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        episodeId = c.getString(c.getColumnIndexOrThrow("episode_id")) ?: "",
                        programKey = c.getString(c.getColumnIndexOrThrow("program_key")) ?: "",
                        stationId = c.getString(c.getColumnIndexOrThrow("station_id")) ?: "",
                        startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
                        endMs = if (c.isNull(c.getColumnIndexOrThrow("end_ms"))) null else c.getLong(c.getColumnIndexOrThrow("end_ms")),
                        anchor = c.getString(c.getColumnIndexOrThrow("anchor")) ?: "both",
                        name = c.getString(c.getColumnIndexOrThrow("name")) ?: "",
                        source = c.getString(c.getColumnIndexOrThrow("source")) ?: "manual",
                        fingerprintId = c.getLong(c.getColumnIndexOrThrow("fingerprint_id")),
                        featJson = c.getString(c.getColumnIndexOrThrow("feat_json")) ?: "",
                        conf = c.getString(c.getColumnIndexOrThrow("conf")) ?: "",
                        episodeDate = c.getString(c.getColumnIndexOrThrow("episode_date")),
                        slot = c.getString(c.getColumnIndexOrThrow("slot")) ?: "",
                        templateState = c.getInt(c.getColumnIndexOrThrow("template_state")),
                        dedupGroup = if (dgIdx >= 0) c.getString(dgIdx) ?: "" else "",
                        dupOfId = if (dupIdx >= 0) c.getLong(dupIdx) else 0,
                        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
                    )
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("RadioDatabaseHelper", "queryMiniPrograms failed: ${e.message}")
        }
        return out
    }

    /**
     * v3.2.126: 把 segment_annotations 的历史标注复制进 mini_programs（幂等，重复启动不会重复插入）。
     * 旧表只读保留，不删除、不改写；按 episode_id + start_ms + anchor 去重。
     * 名称自动生成：栏目（或节目id）+ 起止时间。返回本次新迁移条数。
     */
    fun migrateSegmentAnnotationsToMiniPrograms(): Int {
        val db = writableDatabase
        var n = 0
        val sql = "SELECT a.episode_id, a.program_key, a.start_ms, a.end_ms, a.anchor, a.fingerprint_id, " +
            "a.feat_json, a.conf, a.episode_date, a.created_at, e.station_id, e.title " +
            "FROM $TABLE_SEGMENT_ANNOTATIONS a LEFT JOIN $TABLE_EPISODE_INFO e ON e.episode_id = a.episode_id " +
            "WHERE a.deleted = 0 AND NOT EXISTS (SELECT 1 FROM $TABLE_MINI_PROGRAMS m WHERE m.episode_id = a.episode_id " +
            "AND m.start_ms = a.start_ms AND m.anchor = a.anchor AND m.deleted = 0)"
        try {
            db.beginTransaction()
            db.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val start = c.getLong(2)
                    val end = if (c.isNull(3)) null else c.getLong(3)
                    val anchor = c.getString(4) ?: "start"
                    val programKey = c.getString(1) ?: ""
                    val title = c.getString(11) ?: ""
                    val base = if (title.isNotBlank()) title else if (programKey.isNotBlank()) programKey else c.getString(0) ?: ""
                    val now = System.currentTimeMillis()
                    val cv = ContentValues().apply {
                        put("episode_id", c.getString(0))
                        put("program_key", programKey)
                        put("station_id", c.getString(10) ?: "")
                        put("start_ms", start)
                        if (end == null) putNull("end_ms") else put("end_ms", end)
                        put("anchor", anchor)
                        put("name", com.radio.app.utils.MiniProgramFormat.autoName(base, anchor, start, end))
                        put("source", "manual")
                        put("fingerprint_id", c.getLong(5))
                        put("feat_json", c.getString(6) ?: "")
                        put("conf", c.getString(7) ?: "")
                        if (c.isNull(8)) putNull("episode_date") else put("episode_date", c.getString(8))
                        put("slot", "")
                        put("template_state", 0)
                        put("deleted", 0)
                        put("created_at", c.getLong(9))
                        put("updated_at", now)
                    }
                    if (db.insert(TABLE_MINI_PROGRAMS, null, cv) > 0) n++
                }
            }
            db.setTransactionSuccessful()
        } catch (e: Exception) {
            android.util.Log.w("RadioDatabaseHelper", "migrate segment_annotations failed: ${e.message}")
        } finally {
            try { db.endTransaction() } catch (_: Exception) {}
        }
        return n
    }

    fun getSegmentAnnotations(episodeId: String): List<SegmentAnnotation> {
        val out = mutableListOf<SegmentAnnotation>()
        try {
            val db = readableDatabase
            db.query(
                TABLE_SEGMENT_ANNOTATIONS, null,
                "episode_id = ? AND deleted = 0", arrayOf(episodeId),
                null, null, "start_ms ASC"
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        SegmentAnnotation(
                            id = c.getLong(c.getColumnIndexOrThrow("id")),
                            episodeId = c.getString(c.getColumnIndexOrThrow("episode_id")),
                            fingerprintId = c.getLong(c.getColumnIndexOrThrow("fingerprint_id")),
                            programKey = c.getString(c.getColumnIndexOrThrow("program_key")) ?: "",
                            startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
                            endMs = c.getColumnIndexOrThrow("end_ms").let { if (c.isNull(it)) null else c.getLong(it) },
                            anchor = c.getString(c.getColumnIndexOrThrow("anchor")) ?: "start",
                            src = c.getString(c.getColumnIndexOrThrow("src")) ?: "menu_start",
                            featJson = c.getString(c.getColumnIndexOrThrow("feat_json")) ?: "",
                            conf = c.getString(c.getColumnIndexOrThrow("conf")) ?: "",
                            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                            episodeDate = c.getColumnIndexOrThrow("episode_date").let {
                                if (c.isNull(it)) null else c.getString(it)?.takeIf { s -> s.isNotBlank() }
                            },
                            deleted = c.getInt(c.getColumnIndexOrThrow("deleted")) != 0
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.w("RadioDatabaseHelper", "getSegmentAnnotations failed: ${e.message}")
        }
        return out
    }

    /** 软删除标注（deleted=1，保留原始记录便于复盘） */
    fun softDeleteSegmentAnnotation(id: Long): Boolean {
        return try {
            val db = writableDatabase
            val values = ContentValues().apply { put("deleted", 1) }
            db.update(TABLE_SEGMENT_ANNOTATIONS, values, "id = ?", arrayOf(id.toString())) > 0
        } catch (_: Exception) {
            false
        }
    }

    /** 按去重key（完整指纹字符串）反查 audio_fingerprints.id；查不到返回 0（不改该表） */
    fun findFingerprintIdByDedupKey(key: String?): Long {
        if (key.isNullOrBlank()) return 0L
        return try {
            val db = readableDatabase
            db.query(
                TABLE_AUDIO_FINGERPRINTS, arrayOf("id"), "fingerprint = ? AND deleted = 0", arrayOf(key),
                null, null, "id DESC", "1"
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        } catch (_: Exception) {
            0L
        }
    }

    /**
     * v3.2.2: 游标转ObservationPoolCandidate。
     */
    private fun cursorToObservationPoolCandidate(c: Cursor): ObservationPoolCandidate {
        return ObservationPoolCandidate(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            fingerprintHash = c.getString(c.getColumnIndexOrThrow("fingerprint_hash")) ?: "",
            fingerprint = c.getString(c.getColumnIndexOrThrow("fingerprint")) ?: "",
            episodeId = c.getString(c.getColumnIndexOrThrow("episode_id")) ?: "",
            durationMs = c.getLong(c.getColumnIndexOrThrow("duration_ms")),
            startMs = c.getLong(c.getColumnIndexOrThrow("start_ms")),
            endMs = c.getLong(c.getColumnIndexOrThrow("end_ms")),
            similarity = c.getFloat(c.getColumnIndexOrThrow("similarity")),
            hitCount = c.getInt(c.getColumnIndexOrThrow("hit_count")),
            lastHitTime = c.getLong(c.getColumnIndexOrThrow("last_hit_time")),
            expiredAt = c.getLong(c.getColumnIndexOrThrow("expired_at")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
        )
    }
}

// v3.1.7: 指纹分组数据类（增加note字段）
data class FingerprintGroupInfo(
    val id: Long = 0,
    val name: String = "",
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class FingerprintGroupMember(
    val id: Long = 0,
    val groupId: Long = 0,
    val fingerprintId: Long = 0,
    val isRepresentative: Boolean = false,
    val manuallyRemoved: Boolean = false
)

// v3.0.2: 音频指纹数据类
// v3.1.3: 增加 note 字段，支持用户备注
// v3.2.2: 增加 isGoldStandard 字段，区分人工录入金标准与自动晋升指纹
// v3.2.34: 增加 matchCount/savedTimeMs——自动指纹匹配总次数与累计节约时间
data class AudioFingerprint(
    val id: Long = 0,
    val episodeId: String,
    val startMs: Long,
    val endMs: Long,
    val fingerprint: String,
    val durationMs: Long,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val note: String = "",
    val isGoldStandard: Boolean = true,
    val lastMatchedAt: Long = 0,  // v3.1.41: 最后匹配时间，用于过期删除
    val matchCount: Int = 0,      // v3.2.34: 晋升后第一层命中总次数
    val savedTimeMs: Long = 0     // v3.2.34: 累计节约时间（命中区间时长之和，毫秒）
)

// v3.2.111: 小节目边界人工标注（片段列表长按菜单"标记为小节目开头/结尾/完整小节目"）。
// 单点标注只有一端；"完整小节目"必须两端都有（由同一次判断同时写入，保证首尾同源）。
data class SegmentAnnotation(
    val id: Long = 0,
    val episodeId: String = "",
    val fingerprintId: Long = 0,   // 关联 audio_fingerprints.id（0=该段无指纹命中）
    val programKey: String = "",   // 栏目+档位
    val startMs: Long = 0,
    val endMs: Long? = null,       // 可空：单点标注只有一端
    val anchor: String = "start",  // start / end / both
    val src: String = "menu_start",// menu_start / menu_end / menu_full
    val featJson: String = "",     // 标注时即时算出的声学特征（谷深/落差/通量/MFCC/近静音/数字静音孔）
    val conf: String = "",         // 特征给出的置信度（高/中/低）
    val createdAt: Long = System.currentTimeMillis(),
    // v3.2.116: 节目播出日期（YYYY-MM-DD，来自 episode_info.date）；null=未知（不要用 created_at 代替）
    val episodeDate: String? = null,
    val deleted: Boolean = false   // 软删除
)

// v3.2.126: 小节目正式数据（替代 segment_annotations 写入路径；旧表只读兼容）。
// templateState/slot/episodeDate/programKey 为将来的模板学习预留：按栏目+档位聚合，按播出日期计数。
// v3.2.128: dedupGroup 内容组标识（同一段内容的不同播出实例共用）；dupOfId 重复软删时指向保留条。
data class MiniProgram(
    val id: Long = 0,
    val episodeId: String = "",
    val programKey: String = "",
    val stationId: String = "",
    val startMs: Long = 0,
    val endMs: Long? = null,
    val anchor: String = "both",
    val name: String = "",
    val source: String = "manual",
    val fingerprintId: Long = 0,
    val featJson: String = "",
    val conf: String = "",
    val episodeDate: String? = null,
    val slot: String = "",
    val templateState: Int = 0,
    val dedupGroup: String = "",
    val dupOfId: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)
