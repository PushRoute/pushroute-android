# A carousel, and messages of a chat

New in 0.6.0: the public types `PushPicture`, `PushConversation` and `PushPerson`.

## What comes

Under `push`, next to `image` and `buttons`:

- `carousel`: 2 to 5 of `{image, title?, url?}`. One that is wrong is left out, and fewer than 2 are none.
- `conversation`: `{id, title?, isGroup?, sender: {id, name, image?}}`. Without an id or a sender with a name it is none.

Pictures are `https`. A text is cut at 256.

## The carousel

- A layout of the SDK in the frame of the system (`DecoratedCustomViewStyle`), because no style of Android has several pictures. It is about 180 dp high, which is what
  Android 7 to 11 leave with buttons under it.
- The pictures are files in the cache, cut to 800 by 400: a notification with large ones is refused, so only the one that shows goes in it.
- An arrow is a broadcast. It draws the notification again from the one on the screen, only if it is still there and still that message, with
  no alert and with what was left of its time.
- A tap on the picture is an activity with the number of the picture.

## A message of a chat

- `MessagingStyle`, with the messages that the notification of that conversation has already. Nothing is kept anywhere else.
- All of them share the tag `pushroute.conversation.<id>`. A `collapseId` that is not the id of the message wins.
- Android 11 puts among the conversations only those with a long-lived shortcut. Its id has the same prefix, so that a logout or an erasure takes away
  those of the SDK and none of the app's.

## With what is there already

An older SDK shows `image`, or the title and the body: the platform sends both always. An older platform sends neither field.

## Gaps

- The opening that is counted does not say which picture it was.
- No bubbles: they need an activity of the app made for it.
- What each maker does with the layout has to be seen on phones.
