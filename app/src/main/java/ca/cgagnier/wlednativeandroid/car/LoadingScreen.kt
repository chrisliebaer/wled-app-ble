package ca.cgagnier.wlednativeandroid.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.Header
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.Template
import ca.cgagnier.wlednativeandroid.R

/**
 * Only a loading list with the device list's title, shown for a moment while the device list changes its rows.
 * Android Auto limit: the car counts a list whose rows change as a new screen, but not the screen after a loading one,
 * and going back from this screen returns the step it took.
 */
internal class LoadingScreen(carContext: CarContext) : Screen(carContext) {
    override fun onGetTemplate(): Template = ListTemplate.Builder()
        .setHeader(
            Header.Builder()
                .setTitle(carContext.getString(R.string.app_name))
                .setStartHeaderAction(Action.APP_ICON)
                .build(),
        )
        .setLoading(true)
        .build()
}
