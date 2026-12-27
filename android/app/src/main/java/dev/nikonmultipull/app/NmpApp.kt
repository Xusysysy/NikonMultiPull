package dev.nikonmultipull.app

import android.app.Application
import dev.nikonmultipull.data.AppDatabase
import dev.nikonmultipull.data.CameraProfile
import dev.nikonmultipull.data.CameraProfileStore
import dev.nikonmultipull.data.RoomTransferRepository
import dev.nikonmultipull.data.SettingsRepository
import dev.nikonmultipull.discovery.CameraDiscovery
import dev.nikonmultipull.ptpip.ObjectInfo
import dev.nikonmultipull.ptpip.PtpIpSession
import dev.nikonmultipull.storage.DownloadSink
import dev.nikonmultipull.storage.MediaStoreSink
import dev.nikonmultipull.storage.Naming
import dev.nikonmultipull.transfer.CameraCoordinator
import dev.nikonmultipull.transfer.TransferStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File

/**
 * 应用级依赖容器：DataStore（设置/相机配置）、Room（传输记录）、MediaStore 存储、CameraCoordinator。
 * 前台服务与 UI 都从这里取用，保证多相机 Actor 生命周期独立于 Activity。
 */
class NmpApp : Application() {
    val appScope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val settingsRepo: SettingsRepository by lazy { SettingsRepository(this) }
    val profileStore: CameraProfileStore by lazy { CameraProfileStore(this) }
    val transferRepo: RoomTransferRepository by lazy { RoomTransferRepository(AppDatabase.get(this).transferDao()) }
    val discovery: CameraDiscovery by lazy { CameraDiscovery(this) }
    val storage: TransferStorage by lazy { MediaStoreStorage(this) }
    val coordinator: CameraCoordinator by lazy {
        CameraCoordinator(
            scope = appScope,
            settingsProvider = { settingsRepo.current() },
            repository = transferRepo,
            storage = storage,
            sessionFactory = { host, port, _ -> PtpIpSession(host, port, Dispatchers.IO) },
            onProfilesChanged = { profile -> appScope.launch { profileStore.upsert(profile) } },
        )
    }

    /** 多机照片传到同一个文件夹（设置开关的缓存值，供 MediaStoreStorage 同步读取） */
    @Volatile var singleFolder: Boolean = false

    override fun onCreate() {
        super.onCreate()
        // 应用启动即恢复已配对相机（前台服务未启动时也保证 Actor 存活于 appScope）
        appScope.launch {
            val settings = settingsRepo.current()
            singleFolder = settings.singleFolder
            coordinator.applySettings(settings)
            coordinator.restore(profileStore.all())
        }
        // 设置变化时同步缓存
        appScope.launch { settingsRepo.settings.collect { singleFolder = it.singleFolder } }
    }
}

/**
 * MediaStore 存储后端：.part 放 App 缓存目录（可跨重启续传），完成时写入 MediaStore（Android 10+）
 * 或 App 专用外部目录（Android 8/9）。
 */
class MediaStoreStorage(private val app: NmpApp) : TransferStorage {
    private val partDir: File = File(app.cacheDir, "nmp-part").apply { mkdirs() }

    private fun partFileFor(relPath: String, name: String): File =
        File(partDir, (relPath + name).replace('/', '_').replace('\\', '_') + ".part")

    override fun createSink(profile: CameraProfile, cameraName: String, info: ObjectInfo): Pair<DownloadSink, String> {
        val relPath = Naming.relativePath(cameraName, profile.serial ?: profile.id, singleFolder = app.singleFolder)
        val base = Naming.buildBaseName(info.filename, profile.id)
        // 冲突解析：MediaStore 同名条目或残留 .part 存在时追加 _1/_2…
        var name = base
        var n = 0
        while (true) {
            val probe = MediaStoreSink(app, partFileFor(relPath, name), relPath, name, Naming.mimeType(name))
            if (!probe.existsInMediaStore() && !partFileFor(relPath, name).exists()) break
            n++
            val (stem, ext) = Naming.splitExt(base)
            name = "${stem}_$n$ext"
        }
        val sink = MediaStoreSink(app, partFileFor(relPath, name), relPath, name, Naming.mimeType(name))
        return sink to (relPath + name)
    }

    override fun createSinkForExisting(profile: CameraProfile, cameraName: String, info: ObjectInfo, finalPath: String): DownloadSink {
        val relPath = finalPath.substringBeforeLast('/', "").let { if (it.endsWith("/")) it else "$it/" }
        val name = finalPath.substringAfterLast('/')
        return MediaStoreSink(app, partFileFor(relPath, name), relPath, name, Naming.mimeType(name))
    }

    override fun discardPart(finalPath: String?) {
        if (finalPath.isNullOrBlank()) return
        val relPath = finalPath.substringBeforeLast('/', "").let { if (it.endsWith("/")) it else "$it/" }
        val name = finalPath.substringAfterLast('/')
        runCatching { partFileFor(relPath, name).delete() }
    }
}
