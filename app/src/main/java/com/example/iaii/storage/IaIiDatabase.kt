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

@Entity(tableName = "error_logs")
data class ErrorLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val module: String,
    val message: String,
    val code: String,
    val timestampMs: Long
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
interface ErrorLogDao {
    @Query("SELECT * FROM error_logs ORDER BY timestampMs DESC LIMIT 100")
    fun observeRecent(): Flow<List<ErrorLogEntity>>

    @Insert
    suspend fun insert(entry: ErrorLogEntity)

    @Query("DELETE FROM error_logs")
    suspend fun clear()
}

@Database(
    entities = [
        AppIndexEntity::class,
        CommandLogEntity::class,
        EngineConfigEntity::class,
        ErrorLogEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class IaIiDatabase : RoomDatabase() {
    abstract fun appIndexDao(): AppIndexDao
    abstract fun commandLogDao(): CommandLogDao
    abstract fun engineConfigDao(): EngineConfigDao
    abstract fun errorLogDao(): ErrorLogDao

    companion object {
        @Volatile
        private var instance: IaIiDatabase? = null

        fun getInstance(context: Context): IaIiDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    IaIiDatabase::class.java,
                    "iaii_database"
                ).fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
