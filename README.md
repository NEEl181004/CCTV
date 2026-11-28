# 🔒 Drawer CCTV — Covert Ultra-Low-Power Android Surveillance

A dual-role Android application designed to convert an older Android device (e.g., Samsung Galaxy A7 2016, Android 7.0+) into an ultra-low-power, covert hidden camera for drawers/cabinets, with instant 4G/Wi-Fi notifications and biometric authentication on your daily viewer phone.

---

## 🚀 Key Features

* **Dual-Mode Single APK:** One APK file works for both the **Camera Node** (in-drawer) and the **Viewer Node** (owner's phone).
* **Sensor-First Wake-Up (Ultra-Low Power):** 
  * Camera sensor and display stay **completely OFF** in standby, drawing only ~2–5mA.
  * Accelerometer (`Sensor.TYPE_LINEAR_ACCELERATION`) listens for horizontal drawer sliding.
* **Covert Operation:** Zero camera flash/torch, zero shutter sounds, and pure black screen mode.
* **Instant Remote Alerts & Recording:**
  * Detects drawer opening $\rightarrow$ sends immediate `🚨 Drawer Opened` alert over 4G/Wi-Fi to the viewer.
  * Records high-fidelity video + audio for the entire duration the drawer remains open.
  * When drawer closes $\rightarrow$ stops recording, saves clip, and sends `🔒 Drawer Closed (Duration: Xs)` notification.
* **On-Demand Live Feed:**
  * When the drawer is closed and the camera is in ultra-low power sleep, the viewer can tap **"Wake & View Live Feed"** to inspect the drawer remotely.
  * Powers down automatically when the viewer disconnects.
* **Inbuilt Biometric Verification:**
  * Viewer mode is protected by Android `BiometricPrompt` (Fingerprint / Face Unlock) or master 6-digit PIN.
* **In-App GitHub Releases Auto-Updater:**
  * Checks for new APK releases directly from `NEEl181004/CCTV` releases on GitHub and updates in-place via `FileProvider` without losing configuration.

---

## 📱 Hardware & Compatibility

* **Camera Node:** Android 7.0+ (Tested & optimized for Samsung Galaxy A7 2016 - Exynos 7580).
* **Viewer Node:** Compatible with any newer Android phone (Android 7.0 to Android 15).

---

## 🛠️ Getting Started

### 1. Download & Install APK
Download the compiled APK:
* [DrawerCCTV-v1.0.0.apk](./DrawerCCTV-v1.0.0.apk)

### 2. Configure the Drawer Camera Phone
1. Open **Drawer CCTV**.
2. Enter your custom **Drawer Network Key / Pairing ID** (e.g. `bedroom-drawer-1`).
3. Tap **"Configure as Camera Node"**.
4. Tap **"Disable Battery Optimization"** to allow background sensor processing.
5. *(Recommended)* Put phone into **Airplane Mode**, then turn **Wi-Fi ON** to save >70% idle battery.
6. Tap **"🛡️ Arm Drawer & Start Monitor"** and place the phone inside the drawer facing outward.

### 3. Configure the Viewer Phone
1. Install the APK on your daily phone.
2. Enter the **exact same Pairing ID**.
3. Tap **"Open Viewer Dashboard"**.
4. Verify with your fingerprint or PIN to unlock the live monitor.

---

## 🔄 Releasing Updates via GitHub

To deliver an automatic in-app update to all devices:
1. Bump `versionCode` and `versionName` in `app/build.gradle`.
2. Build release APK with `./gradlew assembleRelease` (or `assembleDebug`).
3. Create a new GitHub Release under `NEEl181004/CCTV` with a version tag (e.g. `v1.0.1`) and attach the `.apk` file to the release assets.
4. Tapping **"Check for App Update"** in the app will automatically download and install the update!
