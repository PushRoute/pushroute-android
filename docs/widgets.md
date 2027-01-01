# Widgets that the backend has drawn again

A silent message may say that the widgets of the app are to be drawn again, now, because what they show has changed. The widget then
gets its content from where it always does. The message brings none, and nothing shows.

## What it does

The platform sends a message of data with `push.refresh`. The SDK sends `ACTION_APPWIDGET_UPDATE` to each provider of the app that has a
widget on the home screen, with its ids, as the system does. The receivers of Glance are providers too. Android lets an app send it
only to itself (`BroadcastController` of AOSP says so where it checks it). The message does not go to the silent listeners: on iOS 26 the
app does not hear of one, and both do the same.

## What the SDK tells the platform

`PUT device/widgets` with `{"widgets": true}` or `false`: that there is one of the app on the home screen, and not which, nor what it shows.
Android has no token for it: the one of the messages serves. It is looked at when the app starts and when it comes to the screen, and
told when it is not what was told last, once a week, and again with each registration of a device that the platform lost. **An app whose widgets nobody placed makes no call.**

## What is kept

The file `widgets`: the id of the device it was told of and which of its registrations, what was told, and until when that is good. `Push.eraseData()` deletes it.

## An old app, and an old server

- An app with an earlier version tells nothing of its widgets, and the platform sends it nothing of this.
- A platform that does not know the call answers 404. The SDK logs it, and tries again a day later.

## Known gaps

- A widget placed or taken away is told the next time the app is opened.
- The system decides when a message of normal priority wakes the app. In Doze it waits.
- One widget of many cannot be chosen: all are drawn again.
