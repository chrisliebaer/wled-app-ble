package ca.cgagnier.wlednativeandroid.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.constraints.ConstraintManager
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import ca.cgagnier.wlednativeandroid.service.ShownScreens
import co.touchlab.kermit.Logger
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

/** Android Auto entry point: the app's devices on the car screen (IoT category). */
class WledCarAppService : CarAppService() {
    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            // Debug builds also run in Google's desktop head unit and in test hosts
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }

    override fun onCreateSession(): Session = WledCarSession()
}

class WledCarSession :
    Session(),
    KoinComponent {
    private val shownScreens: ShownScreens by inject()

    init {
        // Started while the WLED car screen is shown, stopped when the driver switches to maps, music, ...
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = shownScreens.shown(ShownScreens.Where.Car)

            override fun onStop(owner: LifecycleOwner) = shownScreens.hidden(ShownScreens.Where.Car)
        })
    }

    override fun onCreateScreen(intent: Intent): Screen {
        logHost()
        return DeviceListScreen(carContext)
    }

    /** What the car allows, for comparing a car with the desktop head unit in the log. */
    private fun logHost() {
        val constraints = carContext.getCarService(ConstraintManager::class.java)
        Logger.withTag("car.Host").i {
            "car API ${carContext.carAppApiLevel}, " +
                "app-driven refresh ${constraints.isAppDrivenRefreshEnabled}, " +
                "list limit ${constraints.getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST)}, " +
                "grid limit ${constraints.getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_GRID)}"
        }
    }
}
