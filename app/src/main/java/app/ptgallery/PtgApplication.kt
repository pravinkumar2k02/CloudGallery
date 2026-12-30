package app.ptgallery

import android.app.Application
import android.util.Log
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import app.ptgallery.backup.work.BackupNotifications
import app.ptgallery.sync.NewUploadsScheduler
import app.ptgallery.update.UpdateNotifications
import app.ptgallery.update.UpdateScheduler
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.memory.MemoryCache
import coil.request.CachePolicy
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class PtgApplication : Application(), Configuration.Provider, ImageLoaderFactory {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var coordinator: AppCoordinator
    @Inject lateinit var notifications: BackupNotifications
    @Inject lateinit var updateNotifications: UpdateNotifications
    @Inject lateinit var updateScheduler: UpdateScheduler
    @Inject lateinit var newUploadsScheduler: NewUploadsScheduler

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).setMinimumLoggingLevel(Log.ERROR).build()

    override fun onCreate() {
        super.onCreate()
        notifications.createChannels()
        updateNotifications.createChannel()
        coordinator.start()
        updateScheduler.start()
        newUploadsScheduler.start()
    }

    /** Thumbnails and decrypted previews are cached in memory only, never written to disk. */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .components { add(VideoFrameDecoder.Factory()) }
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.22).build() }
        .diskCachePolicy(CachePolicy.DISABLED)
        .respectCacheHeaders(false)
        .crossfade(true)
        .build()
}
