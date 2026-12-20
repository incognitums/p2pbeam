# Privacy Policy for p2pbeam

**Effective Date:** December 20, 2026  
**Developer:** incognitums  
**Application:** p2pbeam (`dev.p2pbeam.app`)

---

## English

### 1. Overview (Zero-Cloud Architecture)
`p2pbeam` is a peer-to-peer (P2P) file transfer, Phone Share, and Air-Drive application designed with a **zero-cloud** architecture.
- **No user accounts:** You do not need to create an account or sign in.
- **No developer servers:** We do not operate servers that store, index, or relay your files or personal data. All transfers occur directly between paired devices over encrypted peer-to-peer connections or your local network.
- **No telemetry, analytics, or advertising:** The app contains no ads, no third-party analytics SDKs, and no tracking beacons.

### 2. Data Stored on Your Device
All configuration data—such as your device identity key pair, saved peer public keys, download destination preferences, and optional debug logs—is stored locally on your device. Android backup (`allowBackup`) is disabled.

### 3. Permissions and Why We Use Them
- **Camera (`CAMERA`):** Used strictly on-device to scan QR codes for pairing with another `p2pbeam` device. No camera images or video frames are saved or transmitted anywhere.
- **Local Storage / All Files Access (`MANAGE_EXTERNAL_STORAGE`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`):** Used to browse, send, receive, and share folders you explicitly select for Phone Share and Air-Drive functionality.
- **Foreground Service (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`):** Used to keep active file transfers, Phone Share / Air-Drive sessions, and background media playback running reliably when the screen is off or the app is in the background.
- **Notifications (`POST_NOTIFICATIONS`):** Used to display ongoing transfer progress and active service status notifications.
- **Network Access (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`):** Used solely to establish direct peer-to-peer connections and detect local LAN connectivity.

### 4. Data Retention & Deletion
Because no data is collected on external servers, you have full control over your data. Clearing the app's storage or uninstalling `p2pbeam` permanently removes all local keys, saved peers, and cached previews.

### 5. Contact
For privacy questions or reports, please open an issue at:  
https://github.com/incognitums/p2pbeam/issues

---

## ภาษาไทย

### 1. ภาพรวม (สถาปัตยกรรม Zero-Cloud)
`p2pbeam` เป็นแอปพลิเคชันรับส่งไฟล์ แชร์โฟลเดอร์ (Phone Share) และ Air-Drive แบบ Peer-to-Peer (P2P) ที่ออกแบบภายใต้แนวคิด **Zero-Cloud**
- **ไม่มีบัญชีผู้ใช้:** ไม่ต้องสมัครสมาชิกหรือเข้าสู่ระบบ
- **ไม่มีเซิร์ฟเวอร์เก็บข้อมูล:** ผู้พัฒนาไม่มีเซิร์ฟเวอร์สำหรับเก็บ ทำดัชนี หรือส่งต่อไฟล์และข้อมูลส่วนตัวของคุณ การรับส่งไฟล์ทั้งหมดเกิดขึ้นโดยตรงระหว่างอุปกรณ์ที่จับคู่กันผ่านการเชื่อมต่อ P2P แบบเข้ารหัสหรือเครือข่ายท้องถิ่น (LAN)
- **ไม่มี Telemetry, Analytics หรือโฆษณา:** แอปไม่มีโฆษณา ไม่มี SDK วิเคราะห์พฤติกรรมผู้ใช้ และไม่มีการติดตามใดๆ

### 2. ข้อมูลที่จัดเก็บบนอุปกรณ์ของคุณ
ข้อมูลการตั้งค่าทั้งหมด เช่น คีย์ตัวตนของอุปกรณ์ (Device Identity Key), รายชื่อ Public Key ของอุปกรณ์ที่บันทึกไว้, โฟลเดอร์ปลายทางสำหรับดาวน์โหลด และบันทึกดีบั๊ก (ถ้าเปิดใช้งาน) จะถูกเก็บไว้เฉพาะในเครื่องของคุณเท่านั้น และปิดการสำรองข้อมูลอัตโนมัติของ Android (`allowBackup="false"`)

### 3. สิทธิ์การใช้งาน (Permissions) และเหตุผลที่จำเป็น
- **กล้อง (`CAMERA`):** ใช้เฉพาะบนเครื่องเพื่อสแกน QR Code สำหรับจับคู่กับอุปกรณ์ `p2pbeam` เครื่องอื่น ไม่มีการบันทึกหรือส่งภาพจากกล้องออกไปภายนอก
- **พื้นที่จัดเก็บข้อมูล / การเข้าถึงไฟล์ทั้งหมด (`MANAGE_EXTERNAL_STORAGE`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`):** ใช้สำหรับเรียกดู รับ ส่ง และแชร์โฟลเดอร์ที่คุณเลือกสำหรับฟีเจอร์ Phone Share และ Air-Drive
- **Foreground Service (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`):** ใช้เพื่อให้การรับส่งไฟล์ การแชร์โฟลเดอร์ และ การเล่นสื่อเสียงทำงานต่อเนื่องได้แม้ปิดหน้าจอหรือสลับไปแอปอื่น
- **การแจ้งเตือน (`POST_NOTIFICATIONS`):** ใช้แสดงความคืบหน้าการรับส่งไฟล์และสถานะการทำงานของบริการในเบื้องหลัง
- **เครือข่าย (`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`):** ใช้เพื่อเชื่อมต่อ P2P โดยตรงและตรวจสอบการเชื่อมต่อเครือข่าย Wi-Fi/LAN

### 4. การจัดเก็บและลบข้อมูล
เนื่องจากไม่มีการส่งข้อมูลไปยังเซิร์ฟเวอร์ภายนอก คุณสามารถลบข้อมูลทั้งหมดได้ตลอดเวลาโดยการล้างข้อมูลแอป (Clear Storage) หรือถอนการติดตั้ง `p2pbeam`

### 5. ช่องทางติดต่อ
หากมีคำถามเกี่ยวกับความเป็นส่วนตัว สามารถติดต่อได้ที่:  
https://github.com/incognitums/p2pbeam/issues
