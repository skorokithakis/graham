# Agent instructions

See `ARCHITECTURE.md` for the stack, structure and conventions.

## Publishing

Whenever you commit and push in this project, also build the debug APK and copy it to
`/mnt/htdocs/graham.apk`, replacing any existing file there:

```sh
./gradlew clean assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk /mnt/htdocs/graham.apk
```

The debug build is used because the release build type has no signing config. The build
is clean because incremental packaging updates the old APK in place and leaves the space of
deleted files in it; after the speech models were removed it stayed 68 MB too large.

In the Symphony sandbox the home directory is read-only, the default JDK (25) is too new
for the Kotlin compiler, and the shared SDK lacks platform 35 and build-tools 34. Build
with writable locations instead:

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 \
GRADLE_USER_HOME=/tmp/opencode/gradle-home \
ANDROID_HOME=/tmp/opencode/android-sdk \
ANDROID_USER_HOME=/tmp/opencode/android-user \
./gradlew clean assembleDebug
```

Install missing SDK packages into that SDK with
`ANDROID_USER_HOME=/tmp/opencode/android-user sdkmanager --sdk_root=/tmp/opencode/android-sdk "platforms;android-35" "build-tools;34.0.0"`.
Without `ANDROID_USER_HOME` `sdkmanager` fails with "IO exception while downloading manifest",
because it keeps its state in `~/.android`, which is read-only here.

A fresh clone has to run `./download-models.sh` before its first build: the sherpa-onnx AAR and
the Silero VAD model are downloads and are not in git.

The debug build is signed with the committed `app/debug.keystore`, so every build has the
same signature and installs over the previous one.
