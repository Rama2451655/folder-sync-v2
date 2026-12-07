# Triovision FolderSync (OneDrive)

Android app: sign in to OneDrive, paste a destination path, pick one or many local folders,
tap **Upload**. Files stream straight to OneDrive - nothing is stored or copied on the phone.

## 1. One-time Azure setup (fixes AADSTS500011)
Entra ID -> App registrations -> app `8fbd7beb-945c-4e8b-b7b8-c83c950f890d`

1. **Authentication -> Add a platform -> Mobile and desktop applications**
   (NOT "Android", NOT "Single-page application").
2. Under *Custom redirect URIs* enter exactly: `folderbridge://auth` -> Configure -> Save.
3. **Advanced settings -> Allow public client flows = Yes** -> Save.
4. **API permissions** (Microsoft Graph, delegated): `Files.ReadWrite`, `offline_access`, `User.Read`.
5. **Supported account types**: if you sign in with both work and personal accounts choose
   "any organizational directory and personal Microsoft accounts". If the app is single-tenant,
   set `TENANT` in `app/build.gradle.kts` to your Tenant ID instead of `common`.

Client ID / tenant / redirect URI live in `app/build.gradle.kts` (`buildConfigField`).

## 2. Build the APK
**Android Studio:** File -> Open this folder -> wait for Gradle sync ->
Build -> Build APK(s). Output: `app/build/outputs/apk/debug/app-debug.apk`.

**No Android Studio:** push this folder to a GitHub repo; the workflow in
`.github/workflows/build.yml` builds the APK (Actions -> latest run -> Artifacts).

## 3. Using the app
1. **Sign in to OneDrive** (once; the session is kept, encrypted).
2. Paste the OneDrive path, e.g. `Documents/Projects/Site1`
   ("Paste path" button, "Check path" tells you if it exists; missing folders are created).
   Leave blank to upload to the OneDrive root.
3. **Add folder** - repeat for as many folders as you want. Each is uploaded with its subfolders.
   Tick "Create a subfolder..." to keep each folder's name under the destination.
4. **Upload**. Progress and failures are shown; **Cancel upload** stops it.

## Technical notes
- OAuth 2.0 authorization code + PKCE, no client secret. Tokens in EncryptedSharedPreferences.
- Files <= 4 MB: single PUT. Larger: Graph upload session in 5 MiB chunks.
- Automatic retry/back-off for network errors, HTTP 429 and 5xx; token refresh on 401.
- Existing files with the same name in OneDrive are replaced.
- Android's folder picker cannot select a storage root or the Download folder; pick a subfolder.
- Keep the app open during upload (screen is kept awake). A background service is a possible next step.
