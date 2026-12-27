# iOS TestFlight setup

One-time setup for `.github/workflows/ios-testflight.yml`, which builds the iOS app, signs it
and uploads it to TestFlight. Everything here is done in a browser; no Mac is needed.

## 1. Register the app with Apple

1. [Identifiers](https://developer.apple.com/account/resources/identifiers/list) → **+** →
   **App IDs** → **App**. Choose **Explicit** and enter `com.hoffmanengineering.printlog`.
2. Tick **Push Notifications**, **NFC Tag Reading** and **Sign in with Apple**, then register.
   Signing fails if Push or NFC is missing, because the app asks for both.
3. [App Store Connect](https://appstoreconnect.apple.com/apps) → **+** → **New App**. Platform
   iOS, and pick that bundle ID. The SKU can be anything, such as `printlog-ios`.

## 2. Create the App Store Connect API key

[Users and Access → Integrations → App Store Connect API](https://appstoreconnect.apple.com/access/integrations/api)
→ **Team Keys** → **+**. Give it the **Admin** role: developers report that signing for
distribution with Apple's cloud certificate
[fails with a lesser role](https://developer.apple.com/forums/thread/698117).

Download the `.p8` file. Apple offers it only once. Note the **Key ID** and the **Issuer ID** on
the same page.

## 3. Set up Firebase for iOS push

1. [Keys](https://developer.apple.com/account/resources/authkeys/list) → **+** → **Apple Push
   Notifications service (APNs)**. If asked for an environment, pick **Sandbox & Production**:
   TestFlight and the App Store use production. Download this second `.p8` file.
2. [Firebase console](https://console.firebase.google.com) → the existing 3D Print Log project
   (the one Android uses) → **Project settings** → **Add app** → **iOS**, bundle ID
   `com.hoffmanengineering.printlog`. Download `GoogleService-Info.plist` and skip the SDK steps.
3. **Project settings → Cloud Messaging → Apple app configuration** → upload the APNs key with its
   Key ID and your Team ID. It is used only here; it is not a GitHub secret.

## 4. Add the GitHub secrets

Repository **Settings → Environments → `production` → Environment secrets**:

| Secret | Value |
| --- | --- |
| `APPLE_TEAM_ID` | The 10-character Team ID from [Membership details](https://developer.apple.com/account#MembershipDetailsCard) |
| `APP_STORE_CONNECT_KEY_ID` | Key ID from step 2 |
| `APP_STORE_CONNECT_ISSUER_ID` | Issuer ID from step 2 |
| `APP_STORE_CONNECT_PRIVATE_KEY` | The whole text of the `.p8` file from **step 2**, including the BEGIN and END lines |
| `GOOGLE_SERVICE_INFO_PLIST_BASE64` | `GoogleService-Info.plist`, base64-encoded |

To copy the encoded plist on Windows, in PowerShell:

```powershell
[Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\Downloads\GoogleService-Info.plist")) | Set-Clipboard
```

The workflow runs from `main`. If the `production` environment limits which branches and tags can
deploy, allow `main` there too.

## 5. Build and install

1. **Actions → iOS TestFlight → Run workflow**, on `main`, then approve the deployment.
2. When the upload finishes, Apple processes the build before it shows in App Store Connect
   under **TestFlight**.
3. Under **Internal Testing**, create a group, add yourself and the build. Install Apple's
   **TestFlight** app on the iPhone and accept the invitation.

The build number is `<run number>.<attempt>`, so re-running a failed run is safe.
