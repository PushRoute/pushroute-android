package pushroute

import android.app.Activity
import com.google.android.play.core.review.ReviewManagerFactory

/**
 * The card of Google Play to review the app, without leaving it. Google decides whether it shows, and does not say it: a phone that had
 * it lately sees nothing. Everything on the main thread.
 */
internal object StoreReview {
    /** Tests replace it. */
    var store: (Activity, begins: () -> Boolean, ended: () -> Unit) -> Unit = { activity, begins, ended -> PlayReview.ask(activity, begins, ended) }

    /** See `InAppStage.askForReview`. */
    fun ask(activity: Activity, begins: () -> Boolean, ended: () -> Unit) {
        try {
            store(activity, begins, ended)
        } catch (error: RuntimeException) {
            failed(error)
            ended()
        } catch (error: LinkageError) {
            // An app that took the library of Google Play out of its build.
            failed(error)
            ended()
        }
    }

    fun failed(error: Throwable?) {
        PushLog.info("Google Play was not asked for a review: ${error?.javaClass?.simpleName ?: "it gave no answer"}")
    }
}

/** Apart: in an app without that library, this class is the one that does not load. */
private object PlayReview {
    fun ask(activity: Activity, begins: () -> Boolean, ended: () -> Unit) {
        val manager = ReviewManagerFactory.create(activity)
        manager.requestReviewFlow().addOnCompleteListener { found ->
            // Without Google Play on the phone, or with one that is too old, it ends here.
            if (!found.isSuccessful) StoreReview.failed(found.exception)
            if (!found.isSuccessful || activity.isFinishing || !begins()) return@addOnCompleteListener ended()
            manager.launchReviewFlow(activity, found.result).addOnCompleteListener { ended() }
        }
    }
}
