package app.ptgallery.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the app is on screen, for the settings that depend on it. */
class AppVisibility {
    private val mutable = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = mutable.asStateFlow()

    fun set(onScreen: Boolean) {
        mutable.value = onScreen
    }
}
