package app.ptgallery.di

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.ptgallery.AppCoordinator
import app.ptgallery.BuildConfig
import app.ptgallery.backup.BackupEngine
import app.ptgallery.backup.BackupMaintenance
import app.ptgallery.backup.BackupRepository
import app.ptgallery.backup.CatalogSync
import app.ptgallery.backup.UploadSupervisor
import app.ptgallery.backup.work.BackupNotifications
import app.ptgallery.backup.work.BackupScheduler
import app.ptgallery.backup.work.WorkManagerBackupScheduler
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.db.DatabaseFactory
import app.ptgallery.core.AppVisibility
import app.ptgallery.data.db.PtgDatabase
import app.ptgallery.data.media.MediaScanner
import app.ptgallery.data.media.MediaSource
import app.ptgallery.data.media.MediaStoreSource
import app.ptgallery.data.network.AndroidDeviceConditions
import app.ptgallery.data.network.AndroidNetworkStatus
import app.ptgallery.data.network.DeviceConditionsProvider
import app.ptgallery.data.network.NetworkLeases
import app.ptgallery.data.network.NetworkStatusProvider
import app.ptgallery.preview.AndroidThumbnailMaker
import app.ptgallery.preview.PreviewLoader
import app.ptgallery.preview.ThumbnailMaker
import app.ptgallery.preview.ThumbnailStore
import app.ptgallery.sync.NewUploadsFinder
import app.ptgallery.sync.PendingSecrets
import app.ptgallery.sync.RecoveryEngine
import app.ptgallery.sync.RemoteTaskControl
import app.ptgallery.sync.SyncEngine
import app.ptgallery.data.security.KeystoreCipher
import app.ptgallery.data.security.SecretStore
import app.ptgallery.data.security.VaultProvider
import app.ptgallery.data.security.VaultRepository
import app.ptgallery.data.settings.DataStoreSettings
import app.ptgallery.data.settings.SettingsStore
import app.ptgallery.data.telegram.ApiCredentialsRepository
import app.ptgallery.data.telegram.CredentialStore
import app.ptgallery.data.telegram.SessionMemory
import app.ptgallery.data.telegram.TdlibEnvironment
import app.ptgallery.data.telegram.TdlibGateway
import app.ptgallery.faces.AndroidFrameDecoder
import app.ptgallery.faces.FaceDetectorEngine
import app.ptgallery.faces.FaceEmbedder
import app.ptgallery.faces.FaceIndexer
import app.ptgallery.faces.FrameDecoder
import app.ptgallery.faces.LiteRtFaceEmbedder
import app.ptgallery.faces.MlKitFaceDetector
import app.ptgallery.faces.PeopleRepository
import app.ptgallery.lock.ActivityHolder
import app.ptgallery.lock.AppLockManager
import app.ptgallery.lock.BiometricAuthenticator
import app.ptgallery.lock.SystemBiometricAuthenticator
import app.ptgallery.restore.AndroidLocationStripper
import app.ptgallery.restore.LocationStripper
import app.ptgallery.restore.MediaExporter
import app.ptgallery.restore.MediaStoreExporter
import app.ptgallery.restore.RemoteCatalogService
import app.ptgallery.restore.RestoreEngine
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import java.util.Locale
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ApplicationScope

/** Wall-clock and monotonic time, injectable for tests. */
interface Clock {
    fun now(): Long
    fun elapsed(): Long
}

object SystemAppClock : Clock {
    override fun now(): Long = System.currentTimeMillis()
    override fun elapsed(): Long = SystemClock.elapsedRealtime()
}

/** Every directory holding session data, ciphertext or plaintext is private and never backed up. */
class AppDirectories(context: Context) {
    val secrets = File(context.noBackupFilesDir, "secrets")
    val vaultIndex = File(context.noBackupFilesDir, "vault.json")
    val outgoing = File(context.noBackupFilesDir, "outgoing")
    val restore = File(context.noBackupFilesDir, "restore")
    val catalogWork = File(context.noBackupFilesDir, "catalog")
    val telegramDatabase = File(context.noBackupFilesDir, "tdlib")
    val telegramFiles = File(context.cacheDir, "tdlib-files")

    /** Decrypted items opened for viewing: private cache, which Android may clear at any time. */
    val previews = File(context.cacheDir, "previews")

    /** Small thumbnails of backups, kept until their backup is deleted so that they show at once. */
    val thumbnails = File(context.noBackupFilesDir, "thumbnails")

    /** Where versions up to 1.3.0 kept thumbnails. */
    val cachedThumbnails = File(context.cacheDir, "thumbnails")
    val settings = File(context.filesDir, "datastore/settings.preferences_pb")

    /** A downloaded app update waiting to be installed; deleted afterwards. */
    val updates = File(context.cacheDir, "updates")
}

@Module
@InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton fun clock(): Clock = SystemAppClock

    @Provides @Singleton @ApplicationScope
    fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides @Singleton fun directories(@ApplicationContext context: Context) = AppDirectories(context)

    @Provides @Singleton
    fun settings(directories: AppDirectories): SettingsStore =
        DataStoreSettings(PreferenceDataStoreFactory.create(produceFile = { directories.settings }))

    @Provides @Singleton
    fun secrets(directories: AppDirectories) = SecretStore(directories.secrets, KeystoreCipher(WRAPPING_KEY_ALIAS))

    @Provides @Singleton
    fun vaultRepository(secrets: SecretStore, directories: AppDirectories) =
        VaultRepository(secrets, directories.vaultIndex)

    @Provides fun vaultProvider(repository: VaultRepository): VaultProvider = repository

    @Provides @Singleton
    fun database(@ApplicationContext context: Context, secrets: SecretStore): PtgDatabase =
        DatabaseFactory.create(context, secrets)

    @Provides @Singleton
    fun mediaSource(@ApplicationContext context: Context): MediaSource = MediaStoreSource(context, Dispatchers.IO)

    @Provides @Singleton
    fun scanner(source: MediaSource, database: PtgDatabase, settings: SettingsStore, clock: Clock) =
        MediaScanner(source, database, settings, clock::now)

    @Provides @Singleton
    fun network(@ApplicationContext context: Context): NetworkStatusProvider = AndroidNetworkStatus(context)

    @Provides @Singleton
    fun conditions(@ApplicationContext context: Context): DeviceConditionsProvider = AndroidDeviceConditions(context)

    @Provides @Singleton fun activityHolder() = ActivityHolder()

    @Provides @Singleton
    fun authenticator(@ApplicationContext context: Context, holder: ActivityHolder): BiometricAuthenticator =
        SystemBiometricAuthenticator(context, holder)

    @Provides @Singleton
    fun appLock(settings: SettingsStore, clock: Clock) = AppLockManager(settings, clock::elapsed)

    @Provides @Singleton
    fun apiCredentials(secrets: SecretStore) =
        ApiCredentialsRepository(secrets, BuildConfig.TELEGRAM_API_ID, BuildConfig.TELEGRAM_API_HASH)

    @Provides fun credentialStore(repository: ApiCredentialsRepository): CredentialStore = repository

    @Provides @Singleton
    fun gateway(
        @ApplicationContext context: Context,
        directories: AppDirectories,
        secrets: SecretStore,
        credentials: ApiCredentialsRepository,
        settings: SettingsStore,
        @ApplicationScope scope: CoroutineScope,
    ): TelegramGateway = TelegramVariant.gateway(context) {
        TdlibGateway(
            environment = TdlibEnvironment(
                databaseDirectory = directories.telegramDatabase,
                filesDirectory = directories.telegramFiles,
                systemLanguageCode = Locale.getDefault().toLanguageTag(),
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                systemVersion = "Android ${Build.VERSION.RELEASE}",
                applicationVersion = BuildConfig.VERSION_NAME,
            ),
            credentials = { credentials.load() },
            databaseKey = {
                // A lost device key makes the old session unreadable; a fresh key forces re-login.
                runCatching { secrets.getOrCreate(TDLIB_KEY, 32) }.getOrElse {
                    secrets.delete(TDLIB_KEY)
                    secrets.getOrCreate(TDLIB_KEY, 32)
                }
            },
            memory = object : SessionMemory {
                override suspend fun wasAuthorized() = settings.current().telegramWasAuthorized
                override suspend fun setAuthorized(value: Boolean) =
                    settings.update { it.copy(telegramWasAuthorized = value) }
            },
            scope = scope,
        )
    }

    @Provides @Singleton
    fun backupRepository(database: PtgDatabase, settings: SettingsStore, clock: Clock) =
        BackupRepository(database, settings, clock::now)

    @Provides @Singleton
    fun supervisor(
        gateway: TelegramGateway,
        network: NetworkStatusProvider,
        conditions: DeviceConditionsProvider,
        settings: SettingsStore,
        clock: Clock,
        visibility: AppVisibility,
    ) = UploadSupervisor(gateway, network, conditions, settings, clock::now, appOpen = { visibility.visible.value })

    @Provides @Singleton
    fun remoteCatalog(
        gateway: TelegramGateway,
        vaults: VaultProvider,
        database: PtgDatabase,
        settings: SettingsStore,
        directories: AppDirectories,
        clock: Clock,
    ) = RemoteCatalogService(gateway, vaults, database, settings, directories.catalogWork, Dispatchers.IO, clock::now)

    @Provides @Singleton
    fun catalogSync(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        supervisor: UploadSupervisor,
        remote: RemoteCatalogService,
        settings: SettingsStore,
        directories: AppDirectories,
        clock: Clock,
    ) = CatalogSync(database, repository, gateway, supervisor, remote, settings, directories.outgoing, clock::now)

    @Provides @Singleton
    fun engine(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        vaults: VaultProvider,
        media: MediaSource,
        network: NetworkStatusProvider,
        supervisor: UploadSupervisor,
        catalogSync: CatalogSync,
        settings: SettingsStore,
        directories: AppDirectories,
        clock: Clock,
        thumbnails: ThumbnailStore,
        thumbnailMaker: ThumbnailMaker,
    ) = BackupEngine(
        database, repository, gateway, vaults, media, network, supervisor, catalogSync, settings,
        directories.outgoing, Dispatchers.IO, clock::now, thumbnails, thumbnailMaker,
    )

    @Provides @Singleton fun networkLeases() = NetworkLeases()

    @Provides @Singleton fun appVisibility() = AppVisibility()

    @Provides @Singleton
    fun thumbnailStore(directories: AppDirectories) =
        ThumbnailStore(directories.thumbnails, movedFrom = directories.cachedThumbnails)

    @Provides @Singleton
    fun thumbnailMaker(@ApplicationContext context: Context): ThumbnailMaker =
        AndroidThumbnailMaker(context, Dispatchers.IO)

    @Provides @Singleton
    fun maintenance(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        settings: SettingsStore,
        directories: AppDirectories,
        clock: Clock,
        thumbnails: ThumbnailStore,
        leases: NetworkLeases,
    ) = BackupMaintenance(
        database, repository, gateway, settings, directories.outgoing, clock::now, thumbnails, leases,
    )

    @Provides @Singleton
    fun exporter(@ApplicationContext context: Context): MediaExporter = MediaStoreExporter(context)

    @Provides @Singleton fun locationStripper(): LocationStripper = AndroidLocationStripper()

    @Provides @Singleton
    fun restoreEngine(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        vaults: VaultProvider,
        network: NetworkStatusProvider,
        media: MediaSource,
        exporter: MediaExporter,
        stripper: LocationStripper,
        settings: SettingsStore,
        directories: AppDirectories,
        clock: Clock,
        leases: NetworkLeases,
    ) = RestoreEngine(
        database, repository, gateway, vaults, network, media, exporter, stripper, settings, leases,
        directories.restore, directories.previews, Dispatchers.IO, clock::now,
    )

    @Provides @Singleton
    fun previewLoader(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        catalogs: RemoteCatalogService,
        restore: RestoreEngine,
        network: NetworkStatusProvider,
        leases: NetworkLeases,
        thumbnails: ThumbnailStore,
        maker: ThumbnailMaker,
        clock: Clock,
    ) = PreviewLoader(
        database, repository, gateway, catalogs, restore, network, leases, thumbnails, maker, clock::now,
    )

    @Provides @Singleton fun pendingSecrets() = PendingSecrets()

    @Provides @Singleton
    fun syncEngine(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        catalogs: RemoteCatalogService,
        restore: RestoreEngine,
        network: NetworkStatusProvider,
        settings: SettingsStore,
        leases: NetworkLeases,
        secrets: PendingSecrets,
        previews: PreviewLoader,
        clock: Clock,
    ) = SyncEngine(
        database, repository, gateway, catalogs, restore, network, settings, leases, secrets, previews, clock::now,
    )

    @Provides @Singleton
    fun recoveryEngine(
        database: PtgDatabase,
        repository: BackupRepository,
        gateway: TelegramGateway,
        catalogs: RemoteCatalogService,
        restore: RestoreEngine,
        network: NetworkStatusProvider,
        settings: SettingsStore,
        leases: NetworkLeases,
        secrets: PendingSecrets,
        media: MediaSource,
        scanner: MediaScanner,
        maintenance: BackupMaintenance,
        thumbnails: ThumbnailStore,
        clock: Clock,
    ) = RecoveryEngine(
        database, repository, gateway, catalogs, restore, network, settings, leases, secrets, media, scanner,
        maintenance, thumbnails, clock::now,
    )

    @Provides @Singleton
    fun newUploadsFinder(
        database: PtgDatabase,
        gateway: TelegramGateway,
        catalogs: RemoteCatalogService,
        restore: RestoreEngine,
        network: NetworkStatusProvider,
        settings: SettingsStore,
        leases: NetworkLeases,
        thumbnails: ThumbnailStore,
        engine: Lazy<BackupEngine>,
        clock: Clock,
    ) = NewUploadsFinder(
        database, gateway, catalogs, restore, network, settings, leases, thumbnails, clock::now,
        uploading = { engine.get().isRunning.value },
    )

    @Provides @Singleton
    fun remoteTaskControl(sync: Lazy<SyncEngine>, recovery: Lazy<RecoveryEngine>, scheduler: BackupScheduler) =
        RemoteTaskControl(sync, recovery, scheduler)

    @Provides @Singleton
    fun frameDecoder(@ApplicationContext context: Context): FrameDecoder = AndroidFrameDecoder(context)

    @Provides @Singleton fun faceDetector(): FaceDetectorEngine = MlKitFaceDetector()

    @Provides @Singleton
    fun faceEmbedder(@ApplicationContext context: Context): FaceEmbedder = LiteRtFaceEmbedder(context)

    @Provides @Singleton
    fun faceIndexer(
        database: PtgDatabase,
        frames: FrameDecoder,
        detector: FaceDetectorEngine,
        embedder: FaceEmbedder,
        conditions: DeviceConditionsProvider,
        settings: SettingsStore,
        clock: Clock,
        visibility: AppVisibility,
    ) = FaceIndexer(
        database, frames, detector, embedder, conditions, settings, Dispatchers.Default, clock::now,
        appOpen = { visibility.visible.value },
    )

    @Provides @Singleton
    fun people(database: PtgDatabase, settings: SettingsStore, clock: Clock) =
        PeopleRepository(database, settings, clock::now)

    @Provides @Singleton
    fun scheduler(@ApplicationContext context: Context, settings: SettingsStore): BackupScheduler =
        WorkManagerBackupScheduler(context, settings)

    @Provides @Singleton
    fun notifications(@ApplicationContext context: Context) = BackupNotifications(context)

    @Provides @Singleton
    fun updateNotifications(@ApplicationContext context: Context) = app.ptgallery.update.UpdateNotifications(context)

    @Provides @Singleton
    fun coordinator(
        @ApplicationContext context: Context,
        @ApplicationScope scope: CoroutineScope,
        settings: SettingsStore,
        network: NetworkStatusProvider,
        media: MediaSource,
        scheduler: BackupScheduler,
        gateway: Lazy<TelegramGateway>,
        engine: Lazy<BackupEngine>,
        database: Lazy<PtgDatabase>,
        repository: Lazy<BackupRepository>,
        scanner: Lazy<MediaScanner>,
        maintenance: Lazy<BackupMaintenance>,
        restore: Lazy<RestoreEngine>,
        leases: NetworkLeases,
        faces: Lazy<FaceIndexer>,
        previews: Lazy<PreviewLoader>,
        visibility: AppVisibility,
    ) = AppCoordinator(
        context, scope, settings, network, media, scheduler, gateway, engine, database, repository, scanner,
        maintenance, restore, leases, faces, previews, visibility,
    )

    private const val WRAPPING_KEY_ALIAS = "ptg_wrap_v1"
    private const val TDLIB_KEY = "tdlib_database_key"
}
