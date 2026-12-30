package pushroute.core

/** Shared by the modules of the SDK, not for apps: it changes without notice. */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "Internal to the SDK. Use the Push object.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.CONSTRUCTOR)
public annotation class InternalPushApi
