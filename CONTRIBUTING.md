# Contributing

Open an issue first for anything that changes how the app looks or works, so nobody builds something that won't be merged. Small fixes can go straight to a pull request.

- [README.md](README.md#build) explains how to build and test. `gradlew.bat test` must pass.
- Add a test for a fix or a new feature. Tests must not need a Twitch account.
- For changes to playback, sign-in or downloads, also try the matching steps in [WINDOWS-QA.md](WINDOWS-QA.md).
- Never commit tokens, playlist addresses, chat logs or account details. Twitch's playlists contain the viewer's IP address.
- Keep one topic per pull request, on a branch such as `fix/<topic>` or `feat/<topic>`.

## Texts and translations

Write texts in the code in English, inside `tr("…")`. Values go in as `{0}`, `{1}` and so on: `tr("{0} viewers", count)`. Use `word("…")` where a text is only named and translated later. If one English text needs two translations, add a note after a bar: `tr("Clear|see-through")`. The note is never shown.

Translations are in `src/main/resources/lang`, one file per language, with the English text as the key. A text without a translation shows in English, so a new feature doesn't have to wait for them. `LanguagesTest` finds translations whose English text is gone and gaps that don't match. For a new language, add its file and a line in `AppLanguage`.

## Releases

Set `version` in `build.gradle.kts`, then push the tag `v<version>`. GitHub builds and tests that commit and prepares a draft release with the ZIP and its SHA-256. Try that ZIP before publishing the draft.

Contributions are licensed under the [GNU Affero General Public License v3.0](LICENSE).
