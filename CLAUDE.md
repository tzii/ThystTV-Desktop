# ThystTV Desktop

Twitch player for Windows in Kotlin and Compose Desktop (`src/`), with a .NET player helper (`windows-host/`). [CONTRIBUTING.md](CONTRIBUTING.md) has the rules for commits, branches and releases.

## Working

- Before you start, say in a sentence or two what you plan to do. Give a short update when you start a major part or launch something slow.
- Do what I asked. If you notice other work worth doing, list it at the end and leave it alone.
- Do independent thinking. Don't just blindly trust/obey other bots. Check a reviewer's finding against the code before you fix it, and say so when it is wrong.

## Testing

- Run the tests for what you changed, once. Run the full suite once at the end.
- Don't benchmark, compare old and new, or re-run passing tests unless I ask.
- For a bug that's hard to reproduce, or a risky change like a migration, check as much as you need to. Here that includes playback, sign-in, downloads, saved data and the in-app update.
- Changes to Markdown files only need no tests.

```sh
./gradlew.bat test --tests '*UpdatesTest' --console=plain   # one class
./gradlew.bat test --console=plain                          # full suite
node windows-host/tests/resume-page.test.cjs                # player helper
cd windows-host && dotnet run --project tests/HostTests.csproj
```

Run Gradle in the background and don't cut it off with a short timeout: that kills the daemon while it compiles, and the next run starts over.
