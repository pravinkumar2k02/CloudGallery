package app.ptgallery.di

import android.content.Context
import app.ptgallery.common.telegram.TelegramGateway

/** Release variant: only the production TDLib implementation exists. */
object TelegramVariant {
    @Suppress("UNUSED_PARAMETER")
    fun gateway(context: Context, production: () -> TelegramGateway): TelegramGateway = production()
}
