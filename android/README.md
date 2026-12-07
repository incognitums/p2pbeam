# p2pbeam Android (`v0.6.9-slim`)

แอป Android แบบ Native Kotlin ครอบ Node.js runtime (`arm64-v8a`) เพื่อรัน `p2pgate` (`HyperDHT`), `console-client.js` และ Phone Share WebDAV/HTTP ได้ในเครื่องเดียว — **ไฟล์ APK Release ประมาณ 18.5 MB**

---

## ข้อมูลแพ็กเกจ (Build Specs)

- **Application ID:** `dev.p2pbeam.app`
- **Current Version:** `versionName = "0.6.9-slim"`, `versionCode = 44`
- **SDK:** `minSdk = 26` (Android 8.0+), `targetSdk = 34`, `compileSdk = 34`
- **ABI:** `arm64-v8a` (R8 minify + resource shrinking + asset pruning ผ่าน `scripts/prune-android-assets.js`)
- **Resources:** `en`, `th`

---

## โครงสร้างซอร์สโค้ดหลัก (`app/src/main/`)

### Kotlin UI & Services (`java/dev/p2pbeam/app/`)
| ไฟล์ | หน้าที่ |
|---|---|
| `MainActivity.kt` | หน้าจอหลัก 3 แท็บ (`Connect` / `Share` / `Files`), File Browser (Remote/Local), Transfer Queue, Settings | 
| `BeamService.kt` | Foreground Service + Heartbeat รักษา Node runtime และ Phone Share ให้ทำงานต่อเนื่องเมื่ออยู่เบื้องหลัง |
| `NodeRuntimeBridge.kt` | JNI bridge สตาร์ท Node.js worker (`console-client.js` / `p2pgate`) บนพอร์ต loopback ภายในแอป |
| `FileViewUi.kt` | คอมโพเนนต์ List / Compact / Details / Icon Grid, Bottom Sheet และปุ่ม/แบดจ์ Download-Upload |
| `FilePreviewUi.kt` | In-App Previewer รองรับรูปภาพ (Zoom), Text/Code/Log, PDF (`PdfRenderer`), Office (`.docx`/`.pptx`/`.xlsx`) และ Media Range Stream |
| `AirDriveSheetUi.kt` | Bottom Sheet 1 หน้าสำหรับตั้งค่า Phone Air-Drive (โฟลเดอร์, สิทธิ์, Auto-Stop Timer) |
| `AuthGuardUi.kt` | Security guard (`BiometricPrompt` + Device Credential fallback, Lock App on Open, Privacy Mask) |
| `LocalStorageManager.kt` | ตรวจจับ Internal Storage / SD Card / USB OTG, แปลง `SAF → Path` เมื่อมี Full Storage Access |
| `TransferManager.kt` | คิว Transfer แบบ multi-channel พร้อมอัปเดตสถานะความคืบหน้าและจัดการ APK SHA-256 prompt |
| `ScanQrActivity.kt` | สแกน QR Code (`B2.` / `BEAM1.` / `BEAM1E.`) สำหรับ Pairing จากหน้าจอ PC/NAS |

### App Icon, Drawables & Embedded Node Assets
- `res/mipmap-anydpi-v26/ic_launcher*.xml` & `res/drawable/ic_launcher_{background,foreground,monochrome}.xml` — Adaptive App Icon (พื้นสีเทาเข้มลายตารางหกเหลี่ยม + โหนด P2P เรืองแสงสีฟ้า-เขียวมรกต พร้อมเวอร์ชัน Monochrome สำหรับ Android 13+)
- `res/drawable/ic_download_tray.xml` — VectorDrawable ไอคอนดาวน์โหลดสีขาวในถาด (ปุ่มสีเขียว `#16A34A` / `#10B981`)
- `res/drawable/ic_upload_tray.xml` — VectorDrawable ไอคอนอัปโหลดสีขาวออกจากถาด (ปุ่มสีฟ้า `#0EA5E9` / `#0284C7`)
- `assets/nodejs-project/` — สำเนาโค้ดฝั่ง Node (`console-client.js`, `ui/client-console.html`, `lib/*.js` รวมถึง `lan-direct.js`, `airdrive.js`, `fileshare.js`, `webdav.js`, `share.js`, `targets.js`)

---

## ฟีเจอร์เด่นใน `v0.6.9-slim`

1. **Green Download / Sky-Blue Upload Icons:** ปุ่มและแบดจ์ทิศทางรับส่งแยกสีชัดเจนทั้งในแอปและหน้า Web File Share
2. **Encrypted LAN Direct (`· ⚡ LAN`):** ส่งรายชื่อ private IPv4 ของมือถือ (`ACCESS_NETWORK_STATE`) เพื่ออัปเกรดการเชื่อมต่อในวง Wi-Fi เดียวกันผ่าน TLS 1.3 + SHA-256 cert pinning และ fallback กลับ HyperDHT P2P อัตโนมัติ
3. **1-Screen Phone Air-Drive + Live Client Bridge:** แชร์โฟลเดอร์มือถือให้ PC เปิด **🌐 Web View** หรือแมพไดรฟ์ **💿 Map Drive (`Z:`)** ได้ในคลิกเดียว พร้อมสั่งหยุดแชร์/ถอนไดรฟ์อัตโนมัติ
4. **Biometric Security Suite & In-App Previewer:** ล็อกการเข้าแอป/เปิดแชร์/ดู QR ด้วยลายนิ้วมือหรือรหัสเครื่อง และพรีวิวไฟล์ได้ก่อนโหลดลงเครื่อง

---

## วิธีติดตั้ง Toolchain และบิลด์ APK (Windows)

### 1. เตรียมเครื่องมือบิลด์ครั้งแรก
รันสคริปต์ติดตั้ง JDK 17, Gradle 8.9 และ Android SDK/NDK ไว้ใต้ `%USERPROFILE%\.p2pbeam\`:
```powershell
powershell -ExecutionPolicy Bypass -File ..\scripts\setup-android-tools.ps1
```

### 2. ซิงค์โค้ด Node (หากมีการแก้ไขไฟล์ JS ร่วมกับ Desktop)
เมื่อแก้ไข `console-client.js`, `ui/client-console.html` หรือโมดูลใน `lib/` ที่รูทโปรเจกต์ ให้คัดลอกมาวางใน `android/app/src/main/assets/nodejs-project/` ให้ตรงกันก่อนบิลด์ APK

### 3. บิลด์ Release APK
> **หมายเหตุ (PowerShell):** อย่าตั้ง `$ErrorActionPreference = 'Stop'` ก่อนเรียก `gradle.bat` เพื่อไม่ให้ warning ทั่วไปหยุดกระบวนการบิลด์

```powershell
cd D:\tunnel\p2pbeam\android
$env:JAVA_HOME = "$env:USERPROFILE\.p2pbeam\jdk-17"
& "$env:USERPROFILE\.p2pbeam\gradle-8.9\bin\gradle.bat" assembleRelease --no-daemon
```

ไฟล์ APK ที่บิลด์เสร็จจะอยู่ที่:
- `android/app/build/outputs/apk/release/app-release.apk`

### Release Keystore Signing
`app/build.gradle.kts` จะโหลดข้อมูลเซ็นต์แอป Release อัตโนมัติจาก:
1. Environment variables: `P2PBEAM_KEYSTORE_FILE`, `P2PBEAM_KEYSTORE_PASSWORD`, `P2PBEAM_KEY_ALIAS`, `P2PBEAM_KEY_PASSWORD`
2. `android/keystore.properties` (อยู่ใน `.gitignore`)
3. `~/.p2pbeam/keystore/keystore.properties`

หากไม่พบการตั้งค่า Release Keystore ระบบจะ fallback ไปเซ็นด้วย `debug` keystore อัตโนมัติเพื่อให้โคลนไปบิลด์ทดสอบได้ทันที
