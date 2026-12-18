# Third-party components

- [Compose Multiplatform 1.13.0](https://github.com/JetBrains/compose-multiplatform/tree/v1.13.0), [Kotlin 2.5.0](https://github.com/JetBrains/kotlin/tree/v2.5.0), and [Skiko](https://github.com/JetBrains/skiko): see upstream licenses and the notice/license files in each JAR.
- [MediaMP 0.6.0](https://github.com/open-ani/mediamp/tree/v0.6.0) is Apache-2.0. Its Windows x64 runtime incorporates libmpv and FFmpeg; the [exact build sources, configuration, and licensing explanation](https://github.com/open-ani/mediamp/tree/v0.6.0#license) are provided by MediaMP. The native runtime is separately packaged in its own JAR, replaceable by the user. No Linux native runtime is redistributed in the Windows ZIP.
- When bundled, the [Eclipse Temurin JRE 21.0.13.1+2](https://github.com/adoptium/temurin21-binaries/releases/tag/jdk-21.0.13.1%2B2) is unmodified. Its legal notices are in `runtime/legal`; see [Temurin 21 source](https://github.com/adoptium/jdk21u).
- [Kotlin serialization JSON 1.9.0](https://github.com/Kotlin/kotlinx.serialization/tree/v1.9.0) is Apache-2.0; see upstream notices.
- The bundled demonstration video and chat are generated fixtures, not Twitch content.

- The optional Windows player helper uses the [Microsoft Edge WebView2 SDK](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.4402.50) and the self-contained [.NET runtime](https://github.com/dotnet/runtime). It uses the installed WebView2 browser runtime rather than bundling a second browser.
