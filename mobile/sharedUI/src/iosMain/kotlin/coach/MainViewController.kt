package coach

import androidx.compose.ui.window.ComposeUIViewController
import platform.Foundation.NSCalendar
import platform.Foundation.NSCalendarUnitDay
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSLocale
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSUserDefaults
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIViewController

private object IosSettings : Settings {
    override fun get(key: String): String? = NSUserDefaults.standardUserDefaults.stringForKey(key)
    override fun set(key: String, value: String) = NSUserDefaults.standardUserDefaults.setObject(value, key)
}

private fun day(fromNow: Int): String =
    NSDateFormatter().apply { dateFormat = "yyyy-MM-dd"; locale = NSLocale("en_US_POSIX") }.stringFromDate(
        NSCalendar.currentCalendar.dateByAddingUnit(NSCalendarUnitDay, fromNow.toLong(), NSDate(), 0u) ?: NSDate(),
    )

private var model: AppModel? = null

private fun model(device: WorkoutDevice) = model ?: AppModel(iosHttpClient(), IosSettings, device, ::day).also { created ->
    model = created
    NSNotificationCenter.defaultCenter.addObserverForName(
        UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue,
    ) { created.onForeground() }
}

/** Launch with `-startAt Coach`, `More` or `Run` (starts a run) to open a screen directly, for simulator runs. */
fun mainViewController(device: WorkoutDevice): UIViewController {
    val model = model(device)
    val startAt = IosSettings.get("startAt")
    if (startAt == "Run") model.startWorkout(null, Sport.Run)
    return ComposeUIViewController { App(model, startAt) }
}
