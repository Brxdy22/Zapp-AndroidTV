# Third-party notices

Zapp-AndroidTV is MIT licensed ([LICENSE](LICENSE)). The APK also ships the open source libraries below. The list
is the resolved `releaseRuntimeClasspath` of the `app` module for version 0.9.6 / 1.0
(`gradle :app:dependencies --configuration releaseRuntimeClasspath`).

All shipped libraries use the **Apache License, Version 2.0**: <https://www.apache.org/licenses/LICENSE-2.0>.
Copyright stays with their authors (The Android Open Source Project, Google LLC, JetBrains s.r.o. and contributors,
ZXing authors). Their NOTICE files, where present, are inside the library artifacts.

## Direct dependencies

| Library | Version | Licence | Project |
|---|---|---|---|
| androidx.media3:media3-exoplayer | 1.11.1 | Apache-2.0 | <https://github.com/androidx/media> |
| androidx.media3:media3-exoplayer-hls | 1.11.1 | Apache-2.0 | <https://github.com/androidx/media> |
| androidx.media3:media3-ui | 1.11.1 | Apache-2.0 | <https://github.com/androidx/media> |
| androidx.media3:media3-common | 1.11.1 | Apache-2.0 | <https://github.com/androidx/media> |
| androidx.security:security-crypto | 1.1.0-alpha06 | Apache-2.0 | <https://developer.android.com/jetpack/androidx/releases/security> |
| androidx.tvprovider:tvprovider | 1.0.0 | Apache-2.0 | <https://developer.android.com/jetpack/androidx/releases/tvprovider> |
| androidx.work:work-runtime | 2.9.1 | Apache-2.0 | <https://developer.android.com/jetpack/androidx/releases/work> |
| com.google.zxing:core | 3.5.3 | Apache-2.0 | <https://github.com/zxing/zxing> |
| org.jetbrains.kotlin:kotlin-stdlib | 2.2.10 | Apache-2.0 | <https://github.com/JetBrains/kotlin> |

## Transitive dependencies

| Library | Version | Licence |
|---|---|---|
| androidx.media3:media3-container | 1.11.1 | Apache-2.0 |
| androidx.media3:media3-database | 1.11.1 | Apache-2.0 |
| androidx.media3:media3-datasource | 1.11.1 | Apache-2.0 |
| androidx.media3:media3-decoder | 1.11.1 | Apache-2.0 |
| androidx.media3:media3-extractor | 1.11.1 | Apache-2.0 |
| androidx.annotation:annotation | 1.6.0 | Apache-2.0 |
| androidx.annotation:annotation-jvm | 1.6.0 | Apache-2.0 |
| androidx.annotation:annotation-experimental | 1.3.1 | Apache-2.0 |
| androidx.arch.core:core-common | 2.1.0 | Apache-2.0 |
| androidx.arch.core:core-runtime | 2.1.0 | Apache-2.0 |
| androidx.collection:collection | 1.1.0 | Apache-2.0 |
| androidx.concurrent:concurrent-futures | 1.2.0 | Apache-2.0 |
| androidx.core:core | 1.9.0 | Apache-2.0 |
| androidx.core:core-ktx | 1.9.0 | Apache-2.0 |
| androidx.customview:customview | 1.0.0 | Apache-2.0 |
| androidx.customview:customview-poolingcontainer | 1.0.0 | Apache-2.0 |
| androidx.exifinterface:exifinterface | 1.3.6 | Apache-2.0 |
| androidx.lifecycle:lifecycle-common | 2.5.1 | Apache-2.0 |
| androidx.lifecycle:lifecycle-livedata | 2.5.1 | Apache-2.0 |
| androidx.lifecycle:lifecycle-livedata-core | 2.5.1 | Apache-2.0 |
| androidx.lifecycle:lifecycle-runtime | 2.5.1 | Apache-2.0 |
| androidx.lifecycle:lifecycle-service | 2.5.1 | Apache-2.0 |
| androidx.recyclerview:recyclerview | 1.3.0 | Apache-2.0 |
| androidx.room:room-common | 2.5.0 | Apache-2.0 |
| androidx.room:room-ktx | 2.5.0 | Apache-2.0 |
| androidx.room:room-runtime | 2.5.0 | Apache-2.0 |
| androidx.sqlite:sqlite | 2.3.0 | Apache-2.0 |
| androidx.sqlite:sqlite-framework | 2.3.0 | Apache-2.0 |
| androidx.startup:startup-runtime | 1.1.1 | Apache-2.0 |
| androidx.tracing:tracing | 1.0.0 | Apache-2.0 |
| androidx.versionedparcelable:versionedparcelable | 1.1.1 | Apache-2.0 |
| com.google.crypto.tink:tink-android | 1.8.0 | Apache-2.0 |
| com.google.code.gson:gson | 2.8.9 | Apache-2.0 |
| com.google.guava:guava | 33.3.1-android | Apache-2.0 |
| com.google.guava:failureaccess | 1.0.2 | Apache-2.0 |
| com.google.guava:listenablefuture | 9999.0-empty-to-avoid-conflict-with-guava | Apache-2.0 |
| org.jetbrains:annotations | 23.0.0 | Apache-2.0 |
| org.jetbrains.kotlin:kotlin-stdlib-common | 2.2.10 | Apache-2.0 |
| org.jetbrains.kotlin:kotlin-stdlib-jdk7 | 1.8.20 | Apache-2.0 |
| org.jetbrains.kotlin:kotlin-stdlib-jdk8 | 1.8.20 | Apache-2.0 |
| org.jetbrains.kotlinx:kotlinx-coroutines-android | 1.7.1 | Apache-2.0 |
| org.jetbrains.kotlinx:kotlinx-coroutines-bom | 1.7.1 | Apache-2.0 |
| org.jetbrains.kotlinx:kotlinx-coroutines-core | 1.7.1 | Apache-2.0 |
| org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm | 1.7.1 | Apache-2.0 |

## Test and build only (not in the APK)

| Library / tool | Version | Licence |
|---|---|---|
| junit:junit | 4.13.2 | Eclipse Public License 1.0 |
| org.json:json | 20240303 | Public Domain |
| Android Gradle Plugin | 8.13.1 | Apache-2.0 |
| Kotlin Gradle plugin | 2.1.21 | Apache-2.0 |
| Gradle | 8.13 | Apache-2.0 |
| Build image ghcr.io/cirruslabs/android-sdk | 36 | Android SDK licence terms apply |

## Other

- The app runs on the device's system WebView (Chromium); it is not bundled in the APK.
- The Zapp logo, icon and banner are part of this project (MIT).
- When you add or update a dependency, regenerate this list with the Gradle command above.
