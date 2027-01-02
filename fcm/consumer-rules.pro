# Added to the R8 rules of every app that uses the SDK.

# Named in the manifest of the library, and started by the system by that name.
-keep class pushroute.PushMessagingService { <init>(); }
-keep class pushroute.NotificationOpenActivity { <init>(); }
-keep class pushroute.PermissionActivity { <init>(); }
-keep class pushroute.NotificationActionReceiver { <init>(); }
-keep class pushroute.PushMediaProvider { <init>(); }
-keep class pushroute.PushSyncJob { <init>(); }

# Listeners are interfaces the app implements; nothing is found by reflection,
# so the rest may be shrunk and renamed.

# An app may take the library of reviews of Google Play out of its build: then no message asks for one.
-dontwarn com.google.android.play.core.review.**
