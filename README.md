# rakulens-android

Android app for [Rakulens](https://github.com/EncryptedCicada/rakulens-proto): use the phone's camera as a Linux webcam over USB (Android Open Accessory). Kotlin, Camera2 + MediaCodec.

The wire protocol (schema, framing spec, golden vectors) is the `rakulens-proto` git submodule, shared with the Linux host.

```sh
git clone --recurse-submodules git@github.com:EncryptedCicada/rakulens-android.git
nix develop            # JDK 17 + Android SDK 36
./gradlew test         # protocol module against the golden vectors
```

Modules:

* `protocol/`: pure Kotlin/JVM. Wire-generated control messages from `rakulens-proto/proto`, envelope framing, media header, fragmentation. Unit tested on the desktop.
* `app/`: the Android app (coming next: accessory transport, session, Camera2 + MediaCodec streaming).
