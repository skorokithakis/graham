# Agent instructions

See `ARCHITECTURE.md` for the stack, structure and conventions.

## Publishing

Whenever you commit and push in this project, also build the debug APK and copy it to
`/mnt/htdocs/graham.apk`, replacing any existing file there:

```sh
./gradlew assembleDebug
cp app/build/outputs/apk/debug/app-debug.apk /mnt/htdocs/graham.apk
```

The debug build is used because the release build type has no signing config.

In the Symphony sandbox the home directory is read-only, the default JDK (25) is too new
for the Kotlin compiler, and the shared SDK lacks platform 35 and build-tools 34. Build
with writable locations instead:

```sh
JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 \
GRADLE_USER_HOME=/tmp/opencode/gradle-home \
ANDROID_HOME=/tmp/opencode/android-sdk \
ANDROID_USER_HOME=/tmp/opencode/android-user \
./gradlew assembleDebug
```

Install missing SDK packages into that SDK with
`sdkmanager --sdk_root=/tmp/opencode/android-sdk "platforms;android-35" "build-tools;34.0.0"`.
The debug keystore is then generated in `ANDROID_USER_HOME`. If that directory is lost, the
next APK has a different signature and must be installed after uninstalling the old one.
