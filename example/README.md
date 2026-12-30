# Example app

One screen with a button for each call of the SDK, and a line that shows what the SDK knows.

It is not part of the default build, because an app is not part of the SDK and because it is only useful with
a Firebase project and a running platform, which nobody else's machine has. Build it by naming it:

```
./gradlew -Pexample :example:assembleDebug
```

It builds and starts with nothing else. To make it receive something:

1. In the Firebase console, add an Android app whose package name is the application id you will use, and put
   its `google-services.json` in this folder (git ignores it). Without the file the app runs, Firebase is not
   set up, and the SDK logs that there is no push token.
2. Give the platform the service account of the same Firebase project, as its README says.
3. Say which app of the platform this is, in `~/.gradle/gradle.properties` or with `-P`:

```
example.applicationId=com.example.yours     # the package name in google-services.json
example.appId=your-app-id
example.appKey=the-public-key-of-the-app     # never the server key
example.baseUrl=https://api.push.example.com
```

What to send to see the rest (a message of the platform, `POST /v1/apps/{app}/messages`, without its audience):

```json
{"content": {"en": {"title": "A question", "body": "Will you come?"}}, "defaultLanguage": "en", "url": "pushexample://orders/5",
 "buttons": [{"id": "say", "text": "Reply", "reply": true, "placeholder": "Your answer", "icon": "ic_reply"},
             {"id": "no", "text": "No"}, {"id": "go", "text": "See it", "url": "pushexample://orders/6"}]}
```

A tap opens the screen of the example with the link; the reply and "No" open nothing, and show in the log (tag
`example`) and on the screen the next time it opens. The two "Outcome" buttons tell the platform about a
purchase and a sign-up, which count for the message opened last.

"Log in" is refused on purpose: a login needs a proof signed by an app's backend, and this app has none. The
button is there to show what a refused login looks like in the log.

The release build, shrunk by R8, has been started on an emulator, with no server and no Firebase project. It has
not run on a phone.
