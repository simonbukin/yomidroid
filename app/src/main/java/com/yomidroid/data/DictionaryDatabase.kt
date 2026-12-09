package com.yomidroid.data

import android.content.Context
import androidx.room.*
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class Converters {
    private val gson = Gson()

    @TypeConverter
    fun fromStringList(value: List<String>): String = gson.toJson(value)

    @TypeConverter
    fun toStringList(value: String): List<String> {
        val type = object : TypeToken<List<String>>() {}.type
        return try {
            gson.fromJson(value, type) ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }
}

@Entity(tableName = "grammar_sentences")
data class GrammarSentenceEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "sentence")
    val sentence: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long = System.currentTimeMillis()
)

@Entity(tableName = "lookup_history")
data class LookupHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "word")
    val word: String,

    @ColumnInfo(name = "reading")
    val reading: String,

    @ColumnInfo(name = "definition")
    val definition: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "screenshot_path")
    val screenshotPath: String? = null,

    @ColumnInfo(name = "sentence")
    val sentence: String? = null,

    @ColumnInfo(name = "source_package")
    val sourcePackage: String? = null,

    @ColumnInfo(name = "source_app_label")
    val sourceAppLabel: String? = null,

    @ColumnInfo(name = "source_window_title")
    val sourceWindowTitle: String? = null
)

@Dao
interface LookupHistoryDao {
    @Query("SELECT * FROM lookup_history ORDER BY timestamp DESC")
    suspend fun getAll(): List<LookupHistoryEntity>

    @Query("SELECT * FROM lookup_history ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<LookupHistoryEntity>

    @Query("SELECT * FROM lookup_history WHERE timestamp > :since ORDER BY timestamp DESC")
    suspend fun getSince(since: Long): List<LookupHistoryEntity>

    @Query("SELECT * FROM lookup_history WHERE id = :id")
    suspend fun getById(id: Long): LookupHistoryEntity?

    @Insert
    suspend fun insert(record: LookupHistoryEntity): Long

    @Query("DELETE FROM lookup_history WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM lookup_history")
    suspend fun deleteAll()

    @Query("SELECT * FROM lookup_history WHERE word = :word AND timestamp > :since ORDER BY timestamp DESC LIMIT 1")
    suspend fun findRecentByWord(word: String, since: Long): LookupHistoryEntity?

    @Query("""
        SELECT * FROM lookup_history
        WHERE word LIKE '%' || :query || '%'
           OR reading LIKE '%' || :query || '%'
           OR definition LIKE '%' || :query || '%'
        ORDER BY timestamp DESC
    """)
    suspend fun search(query: String): List<LookupHistoryEntity>

    @Query("SELECT COUNT(*) FROM lookup_history WHERE timestamp > :since")
    suspend fun countSince(since: Long): Int

    @Query("SELECT COUNT(DISTINCT word) FROM lookup_history")
    suspend fun countUniqueWords(): Int

    @Query("SELECT COUNT(*) FROM lookup_history")
    suspend fun count(): Int

    @Query("SELECT * FROM lookup_history ORDER BY timestamp ASC LIMIT :n")
    suspend fun getOldest(n: Int): List<LookupHistoryEntity>

    @Query("SELECT * FROM lookup_history WHERE timestamp < :cutoff")
    suspend fun getOlderThan(cutoff: Long): List<LookupHistoryEntity>

    @Query("DELETE FROM lookup_history WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

@Dao
interface GrammarSentenceDao {
    @Query("SELECT * FROM grammar_sentences ORDER BY timestamp DESC")
    suspend fun getAll(): List<GrammarSentenceEntity>

    @Query("SELECT * FROM grammar_sentences ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<GrammarSentenceEntity>

    @Query("SELECT * FROM grammar_sentences ORDER BY timestamp DESC LIMIT 1")
    suspend fun getMostRecent(): GrammarSentenceEntity?

    @Insert
    suspend fun insert(sentence: GrammarSentenceEntity): Long

    @Query("DELETE FROM grammar_sentences WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM grammar_sentences")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM grammar_sentences WHERE sentence = :sentence")
    suspend fun countBySentence(sentence: String): Int
}

/**
 * A piece of text another app sent to Yomidroid (Hookerino game-text hook,
 * share sheet, PROCESS_TEXT selection menu). Kept as a reading log.
 */
@Entity(
    tableName = "received_texts",
    indices = [Index(value = ["timestamp"])]
)
data class ReceivedTextEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "text")
    val text: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long = System.currentTimeMillis(),

    /** Human label of where it came from, e.g. the game title Hookerino reports. */
    @ColumnInfo(name = "source")
    val source: String? = null,

    @ColumnInfo(name = "speaker")
    val speaker: String? = null,

    /** Sending package, when known (e.g. app.hookerino). */
    @ColumnInfo(name = "source_package")
    val sourcePackage: String? = null,

    /** Which intent delivered it: analyze / send / process_text. */
    @ColumnInfo(name = "via")
    val via: String? = null
)

@Dao
interface ReceivedTextDao {
    @Query("SELECT * FROM received_texts ORDER BY timestamp DESC, id DESC")
    fun observeAll(): kotlinx.coroutines.flow.Flow<List<ReceivedTextEntity>>

    @Query("SELECT * FROM received_texts ORDER BY timestamp DESC, id DESC LIMIT 1")
    suspend fun getMostRecent(): ReceivedTextEntity?

    @Insert
    suspend fun insert(entry: ReceivedTextEntity): Long

    @Query("DELETE FROM received_texts WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM received_texts")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM received_texts")
    suspend fun count(): Int
}

/**
 * Room database for app-managed data (history and grammar sentences).
 * The dictionary is stored separately in DictionaryDb.
 */
@Database(
    entities = [LookupHistoryEntity::class, GrammarSentenceEntity::class, ReceivedTextEntity::class],
    version = 5,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun historyDao(): LookupHistoryDao
    abstract fun grammarSentenceDao(): GrammarSentenceDao
    abstract fun receivedTextDao(): ReceivedTextDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null

        private val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE lookup_history ADD COLUMN sentence TEXT")
            }
        }

        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS grammar_sentences (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        sentence TEXT NOT NULL,
                        timestamp INTEGER NOT NULL
                    )
                """)
            }
        }

        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE lookup_history ADD COLUMN source_package TEXT")
                db.execSQL("ALTER TABLE lookup_history ADD COLUMN source_app_label TEXT")
                db.execSQL("ALTER TABLE lookup_history ADD COLUMN source_window_title TEXT")
            }
        }

        /** Additive only: new received_texts table for the text-intake log. */
        internal val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `received_texts` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `text` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `source` TEXT,
                        `speaker` TEXT,
                        `source_package` TEXT,
                        `via` TEXT
                    )
                """)
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_received_texts_timestamp` ON `received_texts` (`timestamp`)")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "yomidroid_history.db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
