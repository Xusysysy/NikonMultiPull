package dev.nikonmultipull.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** 传输记录仓库接口：Room 实现（RoomTransferRepository）或测试用内存实现 */
interface TransferRepository {
    suspend fun find(key: String): TransferRecord?
    suspend fun upsert(r: TransferRecord)
    suspend fun delete(key: String)
    suspend fun all(): List<TransferRecord>
    suspend fun requeue(key: String)
    suspend fun finalPathTaken(finalPath: String, key: String): Boolean
    val recordsFlow: kotlinx.coroutines.flow.Flow<List<TransferRecord>>
}

/** Room 实现（原 Records.kt 的 TransferRepository 改名） */
class RoomTransferRepository(private val dao: TransferDao) : TransferRepository {
    override suspend fun find(key: String): TransferRecord? = dao.find(key)?.toModel()
    override suspend fun upsert(r: TransferRecord) = dao.upsert(r.toEntity())
    override suspend fun delete(key: String) = dao.delete(key)
    override suspend fun all(): List<TransferRecord> = dao.all().map { it.toModel() }
    override suspend fun requeue(key: String) = dao.requeue(key, TransferStatus.QUEUED.name, System.currentTimeMillis())
    override suspend fun finalPathTaken(finalPath: String, key: String): Boolean = dao.countByFinalPath(finalPath, key) > 0
    override val recordsFlow: kotlinx.coroutines.flow.Flow<List<TransferRecord>> =
        dao.observeAll().map { list -> list.map { it.toModel() } }
}

/** 内存实现（JVM 集成测试用；不依赖 Android/Room） */
class MemoryTransferRepository : TransferRepository {
    private val map = java.util.concurrent.ConcurrentHashMap<String, TransferRecord>()
    private val flow = kotlinx.coroutines.flow.MutableStateFlow<List<TransferRecord>>(emptyList())
    private fun refresh() { flow.value = map.values.sortedByDescending { it.updatedAt } }
    override suspend fun find(key: String): TransferRecord? = map[key]
    override suspend fun upsert(r: TransferRecord) { map[r.dedupeKey] = r; refresh() }
    override suspend fun delete(key: String) { map.remove(key); refresh() }
    override suspend fun all(): List<TransferRecord> = map.values.toList()
    override suspend fun requeue(key: String) {
        map[key]?.let { map[key] = it.copy(status = TransferStatus.QUEUED, attempts = 0, error = null, updatedAt = System.currentTimeMillis()); refresh() }
    }
    override suspend fun finalPathTaken(finalPath: String, key: String): Boolean = map.values.any { it.finalPath == finalPath && it.dedupeKey != key }
    override val recordsFlow: kotlinx.coroutines.flow.Flow<List<TransferRecord>> = flow
}
