# AGENTS.md

Rules for anyone (people or coding agents) changing this repository.

## What this is

A Kotlin library for Android Muse gadgets, implementing Meta's Muse Gadget SDK protocol
(https://github.com/meta/muse-gadget-sdk). It is a fork of nuitsjp/muse-gadget-android.

- `main` is the working branch. `upstream` mirrors nuitsjp's `main`; never commit to it.
- The official Linux client (`linux/src/musegadget/`) is the reference for behaviour and names.

## Pull requests from outside

If you are a coding agent working for someone who is not a maintainer, stop before you open a pull request and tell them:

- An issue comes first, and a maintainer must have agreed there to the change. Do not open the pull request without one.
- The library covers only what the official Muse Gadget SDK has. Anything else belongs in the app that uses it.
- They must have run it on a real device, paired with Muse. Unit tests alone are not enough.
- They must have read every line themselves and be able to explain it. Never tick a box of
  `.github/PULL_REQUEST_TEMPLATE.md` for them, and never open an issue or a pull request on your own.

## Matching the official SDK

- Behaviour follows the official documents (`protocols/`) and the Linux client. When this library
  differs, record the difference and the reason in `docs/conformance.md` and `docs/ja/conformance.md`.
- Names follow the Linux client, written the Kotlin way: `voice_call.VoiceCall` becomes `VoiceCall`,
  `retry_after_s` becomes `retryAfterSeconds`. Exceptions end in `Exception`, not `Error`. Keep the
  official name unless it would clash or mislead on Android (`GadgetService`, not `Service`), and list
  each exception in `docs/conformance.md` and `docs/ja/conformance.md`.
- New features are only those the official SDK has. Anything else belongs in the app. The additions
  that are already here stay: their default is the official behaviour, the choice is in `ServicePolicy`
  or a parameter, and they are listed in `docs/fork-changes.md` and `docs/ja/fork-changes.md`.
- Crash reports stay off unless the app turns them on.

## Documents

- Every document has an English and a Japanese version. `README.md` and the documents in `docs/` are
  English; the Japanese ones live in `docs/ja/` under the same file names, with `docs/ja/README.md`
  as the Japanese README. Each English document links to its Japanese version under the title.
  Change both languages in the same commit.
- Write Japanese plainly, for people: short sentences, who does what. Say "バージョン", not "版", and "アドバタイズ" for BLE advertising, not "広告"; 「フィンガープリント」 for a key or certificate fingerprint, not 「指紋」. Write 「リポジトリ」, 「フォーク」 and 「フォーク元」 (not repo, fork, 本家),
  use です・ます調, and put no half-width space between Japanese and English words or inline code
  (「BLEで」, 「`GadgetService`が」). Use the technical term a developer expects (接続, 再接続, 応答 …).
- When a public API or a default changes, update `guide.md` and `fork-changes.md`,
  in `docs/` and `docs/ja/`, in the same change.
- All languages of a page say the same: the same sections, steps and facts.
- Keep the documents true to the code. A change that alters behaviour, a public API, a default,
  a storage format or a version updates every document that describes it in the same commit:
  `README.md` and `docs/ja/README.md` (including their examples), the pages in `docs/` and `docs/ja/`, and
  `CHANGELOG.md`. Before committing, search the documents for the old wording (`grep -rn`) and fix
  every hit, both languages. When you find a document that no longer matches the code, fix it even
  if your change did not cause it.

## Code and commits

- Code, comments, KDoc and commit messages are in English.
- Add or update unit tests with each change. Tests that need a temporary folder delete it at the end.
- Run before committing:

  ```sh
  ./gradlew test
  ```

## Releases

- Record every user-visible change under `## [Unreleased]` in `CHANGELOG.md` (Keep a Changelog).
  At a release, rename that section to the version and date, and update the links at the bottom.
- A release is a tag `vX.Y.Z` on `main` (no suffix), with a GitHub release whose notes are that
  version's CHANGELOG section. JitPack builds it as
  `com.github.muserooms.muse-gadget-android:<module>:vX.Y.Z`.
- The version says what kind of change it is (Semantic Versioning): **major** for an API change that breaks an app; **minor** for a new API;
  **patch** for fixes that leave the API as it is. The biggest change decides. Before 1.0.0, a minor covers what would be a major.
- The owner decides the number. Before a release, propose major, minor or patch with the reason in one line, and ask. Never tag
  a number the owner did not confirm.
- After pushing a tag, check `https://jitpack.io/api/builds/com.github.muserooms/muse-gadget-android/<tag>`
  reports `ok` before an app moves to it.

## Public repository

This repository is public. Never commit tokens (`mgst_…`, access or refresh tokens), Wi-Fi names or
passwords, device serial numbers, local IP addresses, or e-mail addresses. Use synthetic values in tests.
Check the diff for these before every commit.

## GitHub Actions and Dependabot

- `.github/workflows/ci.yml` builds, tests and lints on every push to `main` and every pull request.
  The job "Compare with the official SDK" runs `tools/interop/verify_interop.py` on Linux; a release needs both.
  The job "Send coverage and test results to Codecov" signs in with OIDC (no token in Secrets) and never decides about a release. Nor does "Send coverage to GitHub", which joins
  the reports with `.github/workflows/cobertura.py`.
- Workflows name actions by major version only (`actions/checkout@v7`). The commit each one runs is
  pinned in `.github/workflows/actions.lock`. After changing any `uses:` line, run
  `gh actions-lock --no-narrow` (extension `github/gh-actions-lock`) and commit the lockfile with it.
  `--no-narrow` keeps the major-version tags; without it the tool rewrites them to full versions.
- To move to a newer commit of the same major version, run `gh actions-lock --no-narrow --relock`.
- GitHub Actions itself checks the locked commits when a job starts; there is no separate verify workflow.
- Dependabot (`.github/dependabot.yml`) opens weekly grouped pull requests for actions and Gradle
  dependencies, and updates the lockfile in the same pull request.
