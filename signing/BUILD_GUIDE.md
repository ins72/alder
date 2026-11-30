# Android Build & Deployment Guide - Mewayz

This document contains all the critical configuration and build details for the Mewayz Android application. **Keep this file safe**, as it contains the specific settings required to maintain and update the app on the Google Play Store.

## 📌 Project Overview
- **Project Root**: `/Users/toonmonnens/Documents/Default Project/moviefy-app`
- **Package ID**: `com.moviefy.app`
- **Target SDK**: 36 (Android 15)
- **Minimum SDK**: 28 (Android 9.0) - required by GeckoView 154

## 🔐 Signing Configuration
Every update must be signed with the same keystore, or Google Play will reject the upload.

- **Keystore File**: `/Users/toonmonnens/55/new_upload_keystore.jks`
- **Key Alias**: `upload`
- **Password**: `password`
- **SHA1 Fingerprint**: `E0:67:3A:88:7C:AE:D9:05:DE:50:10:03:4F:7E:A9:9A:E9:49:98:28`

> [!IMPORTANT]
> **Backup the keystore file.** If this file is lost, you cannot update the app without requesting a key reset from Google.

## ⚙️ Google Play Compliance Settings

### 1. 16 KB Memory Page Support
To comply with Google's requirement for 16 KB page support (Deadline: Nov 1, 2025), the following is configured in `app/build.gradle`:
- **NDK ABI Filters**: `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`
- **Packaging Options**: `jniLibs { useLegacyPackaging = false }`

### 2. Advertising ID (AD_ID)
The app does **not** use advertising IDs. To prevent Google Play errors:
- **Manifest**: The permission `com.google.android.gms.permission.AD_ID` is explicitly removed using `tools:node="remove"`.
- **Play Console Declaration**: In **Policy > App content > Advertising ID**, the answer must be set to **"No"**.

## 🚀 Build Process

### How to create a new release:

1. **Increment Version Code**:
   Open `app/build.gradle` and increase the `versionCode` by 1 (e.g., `10004` $\rightarrow$ `10005`).
   
2. **Run the Build**:
   Open a terminal in the project root and run:
   ```bash
   ./gradlew bundleRelease
   ```

3. **Locate the Output**:
   The signed Android App Bundle (AAB) is generated at:
   `/Users/toonmonnens/Documents/Default Project/moviefy-app/app/build/outputs/bundle/normalRelease/app-normal-release.aab`

## 🛠️ Maintenance Checklist
- [ ] **Update Version Code**: Always increase `versionCode` before every upload.
- [ ] **Check Signing**: Ensure the build uses `new_upload_keystore.jks`.
- [ ] **Verify Target SDK**: Ensure `targetSdkVersion` is at least 35.
- [ ] **Verify AD_ID**: Ensure no advertising permissions are accidentally added.
