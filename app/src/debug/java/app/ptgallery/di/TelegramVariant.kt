package app.ptgallery.di

import android.content.Context
import app.ptgallery.BuildConfig
import app.ptgallery.common.telegram.TelegramGateway
import app.ptgallery.data.telegram.FakeTelegramGateway
import java.io.File

/** Debug variant: the fake is used only when explicitly enabled with ptg.fakeTelegram=true. */
object TelegramVariant {
    fun gateway(context: Context, production: () -> TelegramGateway): TelegramGateway =
        if (BuildConfig.FAKE_TELEGRAM) {
            FakeTelegramGateway(File(context.noBackupFilesDir, "fake_telegram"))
        } else {
            production()
        }
}
