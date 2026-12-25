package dev.nikonmultipull.data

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

/** 去重记录实体：dedupeKey = cameraId|objectHandle|filename|size */
@Entity(tableName = "transfer_records")
data class TransferRecordEntity(
    @PrimaryKey val dedupeKey: String,
    val cameraId: String,
    val cameraName: String,
    val objectHandle: Int,
    val originalFilename: String,
    val size: Long,
    val bytes: Long,
    val status: String,
    val tempPath: String?,
    val finalPath: String?,
    val sha256: String?,
    val attempts: Int,
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long,
)

@Dao
interface TransferDao {
    @Query("SELECT * FROM transfer_records ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<TransferRecordEntity>>

    @Query("SELECT * FROM transfer_records")
    suspend fun all(): List<TransferRecordEntity>

    @Query("SELECT * FROM transfer_records WHERE dedupeKey = :key")
    suspend fun find(key: String): TransferRecordEntity?

    @Query("SELECT COUNT(*) FROM transfer_records WHERE finalPath = :finalPath AND dedupeKey != :key")
    suspend fun countByFinalPath(finalPath: String, key: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(e: TransferRecordEntity)

    @Query("DELETE FROM transfer_records WHERE dedupeKey = :key")
    suspend fun delete(key: String)

    @Query("UPDATE transfer_records SET status = :status, attempts = 0, error = NULL, updatedAt = :now WHERE dedupeKey = :key")
    suspend fun requeue(key: String, status: String, now: Long)
}

@Database(entities = [TransferRecordEntity::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun transferDao(): TransferDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null
        fun get(context: Context): AppDatabase = INSTANCE ?: synchronized(this) {
            INSTANCE ?: Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, "nikonmultipull.db")
                .fallbackToDestructiveMigration(false)
                .build().also { INSTANCE = it }
        }
    }
}

fun TransferRecordEntity.toModel() = TransferRecord(
    dedupeKey = dedupeKey, cameraId = cameraId, cameraName = cameraName, objectHandle = objectHandle,
    originalFilename = originalFilename, size = size, bytes = bytes, status = runCatching { TransferStatus.valueOf(status) }.getOrDefault(TransferStatus.QUEUED),
    tempPath = tempPath, finalPath = finalPath, sha256 = sha256, attempts = attempts, error = error,
    createdAt = createdAt, updatedAt = updatedAt,
)

fun TransferRecord.toEntity() = TransferRecordEntity(
    dedupeKey = dedupeKey, cameraId = cameraId, cameraName = cameraName, objectHandle = objectHandle,
    originalFilename = originalFilename, size = size, bytes = bytes, status = status.name,
    tempPath = tempPath, finalPath = finalPath, sha256 = sha256, attempts = attempts, error = error,
    createdAt = createdAt, updatedAt = updatedAt,
)
