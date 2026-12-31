# The time of the platform

Whether a message came after its `ttlSeconds` is decided by the time of the platform (`ServerClock`), as the clock of a phone may be
wrong. It needs no permission and no call of its own.

**What.** Every answer of the platform has the header `Date`. The SDK keeps the last one, with what the two clocks of the phone said
then: its time, which the person may change, and the one that counts since the phone started, which nobody changes.

| When a message comes | The time is |
|---|---|
| The phone did not start again since that answer | That `Date` plus what the second clock counted. A change of the phone's time does not matter |
| It started again | The phone's time, corrected by how far it was from the platform; never less than that `Date` plus the time the phone has been on |
| Android 6, which does not say whether it started again | The same, but never less than that `Date` |
| The platform never answered this version | The phone's time |

**Limits.** An answer says the time with one second, and takes up to some seconds to come. Firebase keeps to the life of a message too: this is
for one that the phone had and handed over late.

**What is kept.** `noBackupFilesDir/pushroute/clock`: four values in lines. It is written again when they no longer say the same,
and once an hour at most while they do. It says nothing about the person, and a broken file counts as none.

**An old app and an old server.** An earlier version ignores the file. An answer without the header changes nothing.

**Known gap.** A phone whose time was changed and that then started again, with no answer of the platform in between, is wrong by that
change until the next answer.
