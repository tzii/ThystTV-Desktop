# Third-party components

- [Compose Multiplatform 1.13.0](https://github.com/JetBrains/compose-multiplatform/tree/v1.13.0), [Kotlin 2.5.0](https://github.com/JetBrains/kotlin/tree/v2.5.0), and [Skiko](https://github.com/JetBrains/skiko): see upstream licenses and the notice/license files in each JAR.
- [MediaMP 0.6.0](https://github.com/open-ani/mediamp/tree/v0.6.0) is Apache-2.0. Its Windows x64 runtime incorporates libmpv and FFmpeg; the [exact build sources, configuration, and licensing explanation](https://github.com/open-ani/mediamp/tree/v0.6.0#license) are provided by MediaMP. The native runtime is separately packaged in its own JAR, replaceable by the user. No Linux native runtime is redistributed in the Windows ZIP.
- The ZIP includes a Java runtime with only the modules the app needs, made with `jlink` from the JDK that built it. Previews so far use the [Microsoft Build of OpenJDK 21](https://learn.microsoft.com/java/openjdk/download) ([source](https://github.com/microsoft/openjdk-jdk21u)), licensed under GPL-2.0 with the Classpath Exception; notices are in `runtime/legal`.
- [Kotlin serialization JSON 1.9.0](https://github.com/Kotlin/kotlinx.serialization/tree/v1.9.0) is Apache-2.0; see upstream notices.
- The bundled demonstration video and chat are generated fixtures, not Twitch content.

- The optional Windows player helper uses the [Microsoft Edge WebView2 SDK](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.4402.50) and the self-contained [.NET runtime](https://github.com/dotnet/runtime). It uses the installed WebView2 browser runtime rather than bundling a second browser.
