# Releases

`.github/workflows/release-app.yml` puts a new version of the app on the release page
each time a change to `android-app/` reaches `main`. It can also be started by hand:
Actions, **Release the Android app**, **Run workflow**. Choose `main`: other branches are
only checked, not published.

Each run does these steps and stops at the first one that fails:

1. Runs the Android unit tests, which include the recorded answers, and builds the release app with the search model inside.
2. Checks that the college data, the company pack and the vocabulary in the app file match
   the repository, and that the model matches the one on the `assets-v1` release.
3. Installs that same file on an Android 11 virtual phone, switches on airplane mode and
   asks one college and one company question. Then it starts the app six more times.
4. Signs it with the upload key and publishes it as `v1.1.<run number>`.

## Set up once: the signing key

Android only installs an update that is signed with the same key as the app it replaces.
So the workflow needs the upload key, and publishes nothing until it has it. The key is
on the computer that holds `android-app/keystore.properties`. There, in PowerShell, from
the repository folder:

```powershell
powershell -ExecutionPolicy Bypass -File scripts\set_signing_secrets.ps1
```

It needs the GitHub CLI, signed in. It sets these repository secrets, which can also be
added by hand under Settings, Secrets and variables, Actions:

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | the `.jks` file, base64 encoded |
| `ANDROID_KEYSTORE_PASSWORD` | `storePassword` |
| `ANDROID_KEY_ALIAS` | `keyAlias` |
| `ANDROID_KEY_PASSWORD` | `keyPassword` |

Keep a copy of the key off that computer. GitHub never shows a secret again, and without
the key no installed app can be updated.

## Notes

- Do not delete the `assets-v1` release. Every build downloads the search model from it.
- Version 1.1 was built before the key was set up, so it is signed with a temporary one.
  Phones that have it must uninstall it once before installing a later version, and that
  removes any documents imported into the app.
