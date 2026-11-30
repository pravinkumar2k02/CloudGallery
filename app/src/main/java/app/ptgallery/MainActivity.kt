package app.ptgallery

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import app.ptgallery.lock.ActivityHolder
import app.ptgallery.lock.AppLockManager
import app.ptgallery.ui.PtgApp
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

/** The single activity. FragmentActivity is required by BiometricPrompt. */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {
    @Inject lateinit var lock: AppLockManager
    @Inject lateinit var activities: ActivityHolder
    @Inject lateinit var coordinator: AppCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PtgApp() }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch { lock.onStart() }
        coordinator.onForeground()
    }

    override fun onResume() {
        super.onResume()
        activities.activity = this
    }

    override fun onStop() {
        lock.onStop(isChangingConfigurations)
        if (!isChangingConfigurations) coordinator.onBackground()
        super.onStop()
    }
}
