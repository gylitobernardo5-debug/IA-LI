package com.example.iaii.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "app_index")
data class AppIndexEntity(
    @PrimaryKey val packageName: String,
    val label: String,
    val normalizedLabel: String,
    val categoryHint: String,
    val isLaunchable: Boolean,
    val updatedAtMs: Long
)

@Entity(tableName = "command_logs")
data class CommandLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val commandText: String,
    val engineUsed: String,
    val status: String,
    val summary: String,
    val actionsCount: Int,
    val timestampMs: Long
)

@Entity(tableName = "engine_configs")
data class EngineConfigEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val engineType: String,
    val baseUrl: String,
    val selectedModel: String,
    val enabled: Boolean,
    val priority: Int,
    val lastStatus: String,
    val lastLatencyMs: Long,
    val lastCheckedMs: Long,
    val cooldownUntilMs: Long,
    val availableModelsCsv: String
)

@Entity(tableName = "model_catalog", primaryKeys = ["engineId", "modelId"])
data class ModelCatalogEntity(
    val engineId: String,
    val modelId: String,
    val status: String,
    val latencyMs: Long,
    val errorMessage: String,
    val lastTestedMs: Long,
    val supportsGeneration: Boolean,
    val cooldownUntilMs: Long
)

@Entity(tableName = "error_logs")
data class ErrorLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val module: String,
    val message: String,
    val code: String,
    val timestampMs: Long
)

@Entity(tableName = "failure_memory")
data class FailureMemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskType: String,
    val appPackage: String,
    val appLabel: String,
    val stage: String,
    val failureKind: String,
    val attemptedStrategy: String,
    val successfulStrategy: String = "",
    val failureCount: Int = 1,
    val successCount: Int = 0,
    val lastAttemptMs: Long
)

@Entity(tableName = "navigation_memory")
data class NavigationMemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val appPackage: String,
    val appLabel: String,
    val intentKey: String,
    val screenStage: String,
    val workingSelector: String,
    val strategyUsed: String,
    val errorNote: String,
    val recoveryStrategy: String,
    val interfaceChanged: Boolean = false,
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val lastUpdatedMs: Long
)

@Dao
interface AppIndexDao {
    @Query("SELECT * FROM app_index ORDER BY label COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<AppIndexEntity>>

    @Query("SELECT * FROM app_index ORDER BY label COLLATE NOCASE ASC")
    suspend fun getAll(): List<AppIndexEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<AppIndexEntity>)

    @Query("DELETE FROM app_index WHERE packageName = :packageName")
    suspend fun deleteByPackage(packageName: String)

    @Query("DELETE FROM app_index")
    suspend fun clear()
}

@Dao
interface CommandLogDao {
    @Query("SELECT * FROM command_logs ORDER BY timestampMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<CommandLogEntity>>

    @Insert
    suspend fun insert(entry: CommandLogEntity)

    @Query("DELETE FROM command_logs")
    suspend fun clear()
}

@Dao
interface EngineConfigDao {
    @Query("SELECT * FROM engine_configs ORDER BY priority ASC")
    fun observeAll(): Flow<List<EngineConfigEntity>>

    @Query("SELECT * FROM engine_configs ORDER BY priority ASC")
    suspend fun getAll(): List<EngineConfigEntity>

    @Query("SELECT * FROM engine_configs WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): EngineConfigEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(config: EngineConfigEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(configs: List<EngineConfigEntity>)

    @Query("DELETE FROM engine_configs WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ModelCatalogDao {
    @Query("SELECT * FROM model_catalog ORDER BY engineId ASC, CASE status WHEN 'FUNCTIONAL' THEN 0 WHEN 'TESTING' THEN 1 WHEN 'UNKNOWN' THEN 2 WHEN 'QUOTA_EXHAUSTED' THEN 3 WHEN 'UNAVAILABLE' THEN 4 WHEN 'API_KEY_ERROR' THEN 5 ELSE 6 END, latencyMs ASC, modelId ASC")
    fun observeAll(): Flow<List<ModelCatalogEntity>>

    @Query("SELECT * FROM model_catalog WHERE engineId = :engineId ORDER BY modelId ASC")
    suspend fun getForEngine(engineId: String): List<ModelCatalogEntity>

    @Query("SELECT * FROM model_catalog WHERE engineId = :engineId AND modelId = :modelId LIMIT 1")
    suspend fun getOne(engineId: String, modelId: String): ModelCatalogEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: ModelCatalogEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<ModelCatalogEntity>)

    @Query("DELETE FROM model_catalog WHERE engineId = :engineId")
    suspend fun deleteForEngine(engineId: String)
}

@Dao
interface ErrorLogDao {
    @Query("SELECT * FROM error_logs ORDER BY timestampMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<ErrorLogEntity>>

    @Insert
    suspend fun insert(entry: ErrorLogEntity)

    @Query("DELETE FROM error_logs")
    suspend fun clear()
}

@Dao
interface FailureMemoryDao {
    @Query("SELECT * FROM failure_memory ORDER BY lastAttemptMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<FailureMemoryEntity>>

    @Query("SELECT * FROM failure_memory WHERE taskType = :taskType AND appPackage = :appPackage AND stage = :stage ORDER BY lastAttemptMs DESC LIMIT 10")
    suspend fun getForContext(taskType: String, appPackage: String, stage: String): List<FailureMemoryEntity>

    @Query("SELECT * FROM failure_memory WHERE taskType = :taskType AND appPackage = :appPackage AND stage = :stage AND attemptedStrategy = :strategy LIMIT 1")
    suspend fun findEntry(taskType: String, appPackage: String, stage: String, strategy: String): FailureMemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: FailureMemoryEntity)

    @Query("DELETE FROM failure_memory")
    suspend fun clear()
}

@Dao
interface NavigationMemoryDao {
    @Query("SELECT * FROM navigation_memory ORDER BY lastUpdatedMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<NavigationMemoryEntity>>

    @Query("SELECT * FROM navigation_memory WHERE appPackage = :appPackage ORDER BY (successCount - failureCount) DESC, lastUpdatedMs DESC LIMIT 20")
    suspend fun getForApp(appPackage: String): List<NavigationMemoryEntity>

    @Query("SELECT * FROM navigation_memory WHERE appPackage = :appPackage AND intentKey = :intentKey AND screenStage = :screenStage LIMIT 1")
    suspend fun findEntry(appPackage: String, intentKey: String, screenStage: String): NavigationMemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: NavigationMemoryEntity)

    @Query("DELETE FROM navigation_memory")
    suspend fun clear()
}

@Database(
    entities = [
        AppIndexEntity::class,
        CommandLogEntity::class,
        EngineConfigEntity::class,
        ModelCatalogEntity::class,
        ErrorLogEntity::class,
        FailureMemoryEntity::class,
        NavigationMemoryEntity::class
    ],
    version = 4,
    exportSchema = false
)
abstract class IaIiDatabase : RoomDatabase() {
    abstract fun appIndexDao(): AppIndexDao
    abstract fun commandLogDao(): CommandLogDao
    abstract fun engineConfigDao(): EngineConfigDao
    abstract fun modelCatalogDao(): ModelCatalogDao
    abstract fun errorLogDao(): ErrorLogDao
    abstract fun failureMemoryDao(): FailureMemoryDao
    abstract fun navigationMemoryDao(): NavigationMemoryDao

    companion object {
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `failure_memory` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `taskType` TEXT NOT NULL,
                        `appPackage` TEXT NOT NULL,
                        `appLabel` TEXT NOT NULL,
                        `stage` TEXT NOT NULL,
                        `failureKind` TEXT NOT NULL,
                        `attemptedStrategy` TEXT NOT NULL,
                        `successfulStrategy` TEXT NOT NULL,
                        `failureCount` INTEGER NOT NULL,
                        `successCount` INTEGER NOT NULL,
                        `lastAttemptMs` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `navigation_memory` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `appPackage` TEXT NOT NULL,
                        `appLabel` TEXT NOT NULL,
                        `intentKey` TEXT NOT NULL,
                        `screenStage` TEXT NOT NULL,
                        `workingSelector` TEXT NOT NULL,
                        `strategyUsed` TEXT NOT NULL,
                        `errorNote` TEXT NOT NULL,
                        `recoveryStrategy` TEXT NOT NULL,
                        `interfaceChanged` INTEGER NOT NULL,
                        `successCount` INTEGER NOT NULL,
                        `failureCount` INTEGER NOT NULL,
                        `lastUpdatedMs` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        @Volatile
        private var instance: IaIiDatabase? = null

        fun getInstance(context: Context): IaIiDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    IaIiDatabase::class.java,
                    "iaii_database"
                )
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4)
                    .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = false)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
