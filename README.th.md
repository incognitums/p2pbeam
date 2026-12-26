<p align="center">
  <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/logo.png" width="128" height="128" alt="p2pbeam logo" />
</p>

<h1 align="center">p2pbeam</h1>

<p align="center">
  รับส่งไฟล์และแชร์ไดรฟ์แบบ Direct P2P ผ่าน HyperDHT + Encrypted LAN Direct<br />
  <strong>ไม่ผ่าน Cloud · ไม่ต้องใช้ Tailscale · ไม่ต้องเปิด Port Forwarding</strong>
</p>

<p align="center">
  <a href="https://www.npmjs.com/package/p2pbeam"><img src="https://img.shields.io/npm/v/p2pbeam.svg" alt="npm version" /></a>
  <a href="https://github.com/incognitums/p2pbeam/releases"><img src="https://img.shields.io/github/v/release/incognitums/p2pbeam" alt="GitHub Release" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=alert_status" alt="Quality Gate Status" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=security_rating" alt="Security Rating" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=reliability_rating" alt="Reliability Rating" /></a>
  <a href="https://sonarcloud.io/summary/new_code?id=incognitums_p2pbeam"><img src="https://sonarcloud.io/api/project_badges/measure?project=incognitums_p2pbeam&metric=sqale_rating" alt="Maintainability Rating" /></a>
  <a href="https://github.com/incognitums/p2pbeam/blob/main/LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License" /></a>
</p>

<p align="center">
  <a href="https://github.com/incognitums/p2pbeam/blob/main/README.md">English</a> · <strong>ภาษาไทย</strong>
</p>

---

รับส่งไฟล์และแชร์ไดรฟ์แบบ **Direct P2P (เครื่องต่อเครื่อง)** บน loopback `127.0.0.1` ผ่านท่อเข้ารหัสของ `p2pgate` (`HyperDHT`) — **ไม่ผ่าน Cloud, ไม่ต้องใช้ Tailscale, ไม่ต้องเปิด Port Forwarding** พร้อมระบบเร่งความเร็ว **Encrypted LAN Direct (`⚡ LAN`)** อัตโนมัติเมื่ออยู่บนเครือข่ายเดียวกัน

> **p2pbeam v1 (File-Only):** มุ่งเน้นการแชร์ไฟล์และ Air-Drive โดยเฉพาะ (โค้ดเวอร์ชันเดิมที่รวม MCP bridge ถูกเก็บไว้ที่ Git tag `archive-with-mcp`)

---

## จุดเด่นหลัก (`v0.6.30` CLI & Desktop / `v0.6.30-slim` Android)

- **แอป Desktop แบบ Native Rust (`p2pbeam-desktop.exe`):** หน้าต่าง Windows แท้ (`eframe`/`egui`, ไฟล์เดียว ~6 MB, รองรับฟอนต์ภาษาไทย), **System Tray** (`Start with Windows` & `Restart Console Server`), Sidebar เลื่อนได้ไม่ทับ footer, **Floating Air-Drive Sync Card** ลากย้ายตำแหน่งได้ และตัวติดตั้ง Shortcut (`desktop/Install-p2pbeam-Desktop.cmd`)
- **USB Direct (`🔌 USB Tethering`):** ตรวจจับอะแดปเตอร์ **Remote NDIS / USB tethering** บน Windows อัตโนมัติ (จัดลำดับความเร็วเหนือ Wi-Fi) พร้อมป้าย `USB Direct` และปุ่มทางลัด **`🔌 USB Tethering`** บน Android
- **Live PC Audio Streaming (PC → Android / Browser):** สตรีมเสียงจาก PC มาฟังบนมือถือหรือเบราว์เซอร์ผ่าน **P2P Tunnel** เข้ารหัสหรือ **LAN Direct** WebSocket proxy พร้อม **Persistent Mini-Bar**, **Saved Channels** (แตะเดียวต่อ P2P อัตโนมัติ) และปุ่มควบคุมหน้า Lock Screen
- **Remote PC Keyboard (`⌨️ Type`):** พิมพ์ไทย/อังกฤษจาก PC (แท็บ `Keyboard`) เข้าแอปใดก็ได้บน Android ผ่านคีย์บอร์ด `p2pbeam Remote Keyboard` IME — มี **สวิตช์ ON/OFF**, **Live Checklist**, ป้าย **`Ready Devices`** คลิกเลือกเครื่องได้, เลือกเครื่องปลายทางรายเครื่อง, **Live Keystroke Mode** และปุ่ม **`Send` (`Ctrl+Enter = Send` + ปุ่ม `➤` บน IME; แนะนำเปิด *"ส่งข้อความด้วยปุ่ม Enter"* ในตั้งค่าแชท LINE)**
- **Clipboard Sync (ประวัติ 10 รายการ + เลือกเครื่องปลายทาง):** แท็บ **`Clipboard`** แยกเฉพาะบน Desktop และหน้าต่าง **`📋 Note`** บน Android พร้อม Copy, Delete, Clear All และการเลือกส่งเจาะจงรายเครื่อง
- **ชุดจัดการไฟล์ครบ & ฟีเจอร์ใช้งานประจำวัน (Zero-Cloud):** **Move / Copy / New Folder** ทั้ง Remote & Local, **แตกไฟล์ `.zip`** (กัน Zip Slip) และ **บีบอัดเป็น `.zip`**, **รายละเอียดไฟล์ & SHA-256**, thumbnail มุมโค้งในหน้ารายการ, **Auto Photo Backup** แบบเพิ่มเฉพาะไฟล์ใหม่ และ **Backup / Restore การตั้งค่า** (`.json`, ไม่ส่งออก token/key ลับ)
- **แท็บ "Connect to Peer" ใน Server Console (Windows ↔ Linux):** วาง Pairing Code (`B2.` / `BEAM1.` / `BEAM1E.`) หรือโหลดไฟล์ `.p2pbeam` จาก PC/NAS/มือถือเครื่องอื่นได้โดยตรงจากหน้า Server Console (`18889`) ไม่ต้องเปิด client UI แยก — พร้อมระบบสลับไปใช้ free loopback port อัตโนมัติเมื่อพอร์ต `18894` ชน, ปุ่มเปิด Web Share, Mount Air-Drive, การ์ดสถานะซิงก์ VFS cache และปุ่ม **Clear Logs**
- **Direct P2P + Encrypted LAN Direct (`⚡ LAN`) + ทางเลือก Iroh QUIC (`--transport iroh`):** เชื่อมข้ามอินเทอร์เน็ตด้วย `HyperDHT` E2EE (ค่าเริ่มต้น) และสลับขึ้นทางด่วนในวง LAN ให้อัตโนมัติผ่าน **TLS 1.3 (ECDSA P-256 + SHA-256 Certificate Pinning + Token 256-bit)** พร้อมสลับกลับ P2P ทันทีโดยไม่หลุดเมื่อย้ายเครือข่าย — พร้อมตัวคัดกรอง Auth error แบบ strict whitelist, serialized tunnel recovery, loopback P2P `keepAlive: false` (แก้ปัญหา stale `ECONNRESET`), การกรอง log เมื่อฝั่ง client ยกเลิก request เอง และแพ็ก `p2pgate-rs` มาให้เสริมในตัว (`--transport iroh` พร้อมหมุน slot รายชั่วโมงและป้าย `🚀 Iroh DIRECT` / `☁️ Iroh RELAY`)
- **Air-Drive (WebDAV `/dav/`, ตัวเลือกอักษรไดรฟ์ `Auto` / `Z:`–`D:`, โหมด `Network` / `Local` และการ์ดสถานะซิงก์ VFS Cache):** แมพโฟลเดอร์ของ PC/NAS เป็นไดรฟ์บนมือถือหรือ PC และแชร์โฟลเดอร์มือถือขึ้น Windows Explorer ได้ในคลิกเดียว พร้อม **ตัวเลือกอักษรไดรฟ์ (`Auto` + `Z:`–`D:`)**, **ตัวเลือกโหมดไดรฟ์บน Windows (`Network Drive (Fast)` ผ่าน `--network-mode` เพื่อเปิดโฟลเดอร์สื่อ/NAS เร็วขึ้นไม่ค้างสแกน ID3 และ `Local Drive (Compat)` สำหรับแอปที่ไม่รองรับ Network Drive)**, **การ์ดสถานะการซิงก์ไฟล์จาก VFS cache (`⏳ Syncing cache → device` / `✓ Cache synced`) พร้อมแจ้งเตือนก่อนถอดไดรฟ์** ผ่าน loopback `rclone --rc` (ทั้งใน Console และ Windows Tray), **แสดงพื้นที่ดิสก์จริงตามมาตรฐาน RFC 4331**, **`🚀 Enable Unlimited (rclone)`** (`rclone + WinFsp` ปรับจูน `--vfs-read-chunk-streams=1`, `--vfs-read-chunk-size=256K` ขยายอัตโนมัติถึง `64M`, `--buffer-size=0`, `--dir-cache-time=5m`, `--attr-timeout=1m`), **`🔓 Unlock 4 GB`**, `SmartLoopbackRouter` และการบันทึก WebDAV `download` เฉพาะเมื่อมีการส่งข้อมูลจริง (`> 512 KB` หรือจบทั้งไฟล์)
- **กรองไฟล์/โฟลเดอร์ระบบ NAS และ OS อัตโนมัติ:** ซ่อนโฟลเดอร์และไฟล์เมทาดาต้าอย่าง `@eaDir`, `#recycle`, `#snapshot`, `.DS_Store`, `._*`, `Thumbs.db`, `desktop.ini` อัตโนมัติทั้งหน้า Web UI, การดาวน์โหลดโฟลเดอร์เป็น `.zip` และ WebDAV Air-Drive (ปิดตัวกรองได้ด้วย `P2PBEAM_SHOW_SYSTEM_FILES=1` หรือเพิ่มชื่อเองผ่าน `P2PBEAM_IGNORE_NAMES`)
- **Android App (`v0.6.30-slim`, ~21 MB, `arm64-v8a` — รวม `p2pgate-rs` Iroh QUIC engine ตัวเล็กในตัว):**
  - **เลือกหลายไฟล์พร้อมกัน & แชร์เข้าแอป (`Share → p2pbeam`):** กดค้างหรือแตะปุ่ม `☑` ในแท็บ **Files** (ทั้ง Remote และ Local) เพื่อ Download / Upload / Delete หลายรายการพร้อมกัน และรองรับกด **Share → p2pbeam** จากแอปอื่น (Gallery, LINE, Telegram) ส่งเข้าคิวอัปโหลดได้ทันที
  - **ดาวน์โหลดทั้งโฟลเดอร์แบบรักษาโครงสร้าง (ไม่ต้อง `.zip`):** กด **Download Folder** ที่โฟลเดอร์เพื่อคิวดาวน์โหลดไฟล์และโฟลเดอร์ย่อยทั้งหมดลง `ALL_FILES`, `SAF_TREE` หรือ `MediaStore` โดยคงลำดับชั้นโฟลเดอร์เดิมไว้ทั้งหมด (รองรับโฟลเดอร์ขนาดใหญ่โดยไม่ติดข้อจำกัด RAM ของ `.zip`)
  - **รองรับดาวน์โหลดชื่อไฟล์ภาษาไทย/Unicode และหน้าต่าง Dark-Navy ทั้งแอป:** ส่ง Header แบบ RFC 5987 `filename*` ทั้ง `/api/download` และ `/api/download-zip` พร้อมใช้ `/dav/` เป็นหลักสำหรับชื่อไฟล์ non-ASCII (ทำงานร่วมกับเซิร์ฟเวอร์รุ่น `<= v0.6.14` ได้), ตัดชื่อไฟล์ temp `.part` กันชน 255 bytes, เพิ่มสวิตช์ **`🐞 Debug Logging`** แบบเลือกเปิดเอง (rotation 1 MB, `crash.log`, เซ็นเซอร์คีย์ลับก่อนแชร์/ส่งออก `.log`) และปรับหน้าต่าง Dialog/ช่องกรอกข้อความเป็นธีม Dark Navy ทั้งหมด
  - ปุ่ม **Download สีเขียว (`#16A34A`)** และ **Upload สีฟ้า (`#0EA5E9`)** พร้อมไอคอนลูกศรเข้า-ออกถาดที่ชัดเจนเหมือนกันทั้งในแอปและหน้า Web View
  - **เครื่องเล่นเสียงพื้นหลังและเครื่องเล่นวิดีโอเต็มจอในตัว** (ไม่เพิ่มไลบรารีภายนอก) รองรับ **transition เสียง fade-out/fade-in และ animation เปลี่ยนเพลงที่นุ่มนวล**, **แสดงภาพปกอัลบั้มที่ฝังในไฟล์เพลง** (Full Player, Mini-Player และ Lock Screen), **ปัดซ้าย-ขวาเต็มจอระหว่าง Player ↔ Playlist**, **กดค้างหรือจับ `⠿` ลากจัดลำดับเพลง**, Lock Screen `MediaStyle`, Mini-Player bar, เลือกความเร็ว/ตั้งเวลาปิด, วิดีโอเต็มจอไร้ขอบบน notch พร้อม `-10s/+10s` และจำตำแหน่งล่าสุด
  - **Bookmark / History โฟลเดอร์และ Custom Playlists เต็มจอ** (เปิด Browse เลือกไฟล์/โฟลเดอร์ทั้ง Local และ Remote จากใน Playlist ได้ตรง ๆ, แถบเพิ่มทั้งโฟลเดอร์ใน 1 แตะ, เรียงลำดับแบบ Natural Sort และลากย้ายลำดับ), แท็บ **Files** จำโฟลเดอร์ล่าสุดข้ามแท็บ, พรีวิวรูปภาพ/PDF/Office/Text และ **Phone Air-Drive** พร้อม **Biometric / Device Credential Security**
- **Quick Terminal Share (`p2pbeam share`):** แชร์ด่วนจาก Terminal ในโปรเซสเดียว แสดงรหัสสั้น **`B2.`** และ **QR 33×33** ทันที
- **Linux Headless / Docker / Synology NAS:** รองรับรันบนเซิร์ฟเวอร์หรือ NAS ไม่มีหน้าจอ ดูขั้นตอนที่ [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)

---

## ภาพหน้าจอ (Screenshots)

### Desktop Server Console

<p align="center">
  <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/console-fileshare.png" width="820" alt="p2pbeam Server Console — File Share" />
</p>

| หน้า Pairing & QR | หน้า Clients, Air-Drive & Security |
| :---: | :---: |
| <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/console-pairing.png" width="420" alt="Pairing & QR Generator" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/console-security.png" width="420" alt="Clients & Security" /> |

### แอป Android (`v0.6.30-slim`)

| Connect & Peers | Remote (`Full · ⚡ LAN`) | Local Upload (`SAF`) | Phone Air-Drive |
| :---: | :---: | :---: | :---: |
| <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-connect.png" width="200" alt="Android Connect" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-remote-lan.png" width="200" alt="Android Remote LAN Direct" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-local-upload.png" width="200" alt="Android Local Upload" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-phone-airdrive.png" width="200" alt="Android Phone Air-Drive" /> |

| เครื่องเล่นเสียง (ธีมมืด) | คิว Playlist | เมนูควบคุม | เลือกความเร็วเล่น |
| :---: | :---: | :---: | :---: |
| <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-player.png" width="200" alt="Android Audio Player" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-playlist.png" width="200" alt="Android Playlist Queue" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-options.png" width="200" alt="Android Audio Player Options" /> | <img src="https://raw.githubusercontent.com/incognitums/p2pbeam/main/assets/screenshots/android-audio-speed.png" width="200" alt="Android Playback Speed Picker" /> |

---

## เริ่มต้นใช้งานอย่างรวดเร็ว (Quick Start)

### สิ่งที่ต้องมี
- **PC / Server:** `Node.js >= 20` (บน Windows แนะนำติดตั้ง **WinFsp** เพิ่มหากต้องการแมพไดรฟ์ผ่าน `rclone` แบบไม่จำกัดขนาดไฟล์)
- **Android:** ดาวน์โหลด `p2pbeam-android-0.6.30-slim.apk` (`arm64-v8a`) ได้จาก [GitHub Releases](https://github.com/incognitums/p2pbeam/releases)

### ติดตั้ง (PC / Linux / macOS / NAS / Termux)
```sh
# ติดตั้งแบบ global จาก npm (แนะนำ — ใช้ได้ทันทีบน Windows / Linux / macOS / Termux)
npm install -g p2pbeam

# หรือรันแชร์ด่วนโดยไม่ต้องติดตั้งถาวรผ่าน npx
npx p2pbeam share ./folder

# หรือติดตั้งตรงจาก GitHub / โคลนซอร์สโค้ดเพื่อพัฒนา
npm install -g github:incognitums/p2pbeam
git clone https://github.com/incognitums/p2pbeam.git && cd p2pbeam && npm install
```

### วิธีที่ 1 — Windows PC ↔ Android
1. **ฝั่ง PC (Server Console):** รัน `p2pbeam tray` (หรือ `start-tray.cmd` / `p2pbeam console --port 18889 --open`) แล้วกด **Start Tunnel** (`File Share` และ `B2.` QR จะทำงานให้อัตโนมัติ)
2. **ฝั่งมือถือ:** เปิดแอป **p2pbeam** ที่แท็บ **Connect** → กด **Scan QR** สแกนโค้ดจากหน้าจอ PC
3. **รับ-ส่งไฟล์:** แตะปุ่มสีเขียวเพื่อดาวน์โหลดไฟล์จาก PC, แตะไฟล์เพื่อพรีวิว หรือสลับแท็บ **Local** เพื่อกดปุ่มสีฟ้าอัปโหลดไฟล์กลับเข้า PC
4. **Phone → PC Air-Drive:** ที่แท็บ **Share** บนมือถือ เปิดสวิตช์ **"Allow connected PC to Web View / Map Drive"** แล้วกด **Start Share** จากนั้นฝั่ง PC ในหน้า **Clients & Security → Live Connected Clients** เลือกอักษรไดรฟ์ (`Auto` หรือ `Z:`–`D:`) แล้วกดเปิด **🌐 Web View** หรือ **💿 Map Drive** ได้ทันที

---

## 1. Quick Terminal Share (`p2pbeam share`)

แชร์โฟลเดอร์จากเทอร์มินัลทันทีโดยไม่ต้องเปิด Web Console พร้อมแสดงรหัสขนาดกะทัดรัด **`B2.`** และ **QR 33×33 บนเทอร์มินัล (ANSI white card)**:

```sh
# แชร์แบบ Read-Only (ค่าเริ่มต้น) พร้อมลบสถานะชั่วคราวเมื่อกด Ctrl+C
p2pbeam share /path/to/folder

# อนุญาตให้อัปโหลด / จัดการไฟล์เต็มรูปแบบ + ตั้งชื่อและอายุลิงก์
p2pbeam share /path/to/folder --upload --name DS224-QUICK --ttl 30m
p2pbeam share /path/to/folder --full --persist --passphrase my-secret

# ใช้รูปแบบ BEAM1. แบบยาวแทน B2. หรือปิด QR / สี
p2pbeam share /path/to/folder --beam1 --no-color
```

---

## 2. Server Console Web UI (`p2pbeam console`)

จัดการโฟลเดอร์แชร์, รหัส Pairing / QR, อุปกรณ์ที่เชื่อถือ (`trusted_devices`), และการ **Revoke / Unblock** แบบเรียลไทม์:

```sh
# Windows: เปิดไอคอน System Tray เพื่อควบคุม Server Console (รันแบบซ่อนหน้าต่าง STA อัตโนมัติ)
p2pbeam tray

# ทุกแพลตฟอร์ม: เปิด Console Web UI ตรงจากเทอร์มินัล
p2pbeam console --port 18889 [--open]
# เปิดลิงก์ UI: http://127.0.0.1:18889/#t=<token>
```

- เมื่อกด **Start** ที่ P2P Tunnel (`p2pgate`) ระบบจะ **Auto-start File Share** และเปิด **Encrypted LAN Direct** ให้พร้อมใช้งานทันที
- สร้างรหัส **Pairing & QR** (`B2.` / `BEAM1.` / ไฟล์เข้ารหัส `.p2pbeam`)
- จัดการสิทธิ์อุปกรณ์ (`Password + Trusted` หรือ `Approved-Only`, **Revoke** / **Unblock**), **Reset Master Key**, และดู **Live Logs**
- ควบคุม **Live Connected Clients** ที่เปิดแชร์กลับ (เปิด **🌐 Web View** หรือแมพไดรฟ์ **💿 Map Drive** พร้อมตัวเลือก `Auto` / `Z:`–`D:`, แสดงพื้นที่ดิสก์จริง และแถบปลดลิมิต Air-Drive บน Windows)
- สำหรับรันแบบ Headless / LAN / Docker / Synology NAS ดูขั้นตอนใน [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)

---

## 3. ฝั่ง Client (Desktop / Linux / Termux / WebDAV Air-Drive)

### Client Web UI
```sh
p2pbeam client-ui --port 18888 [--open]
```
วางรหัส `B2.` / `BEAM1.` / `BEAM1E.`, อัปโหลดไฟล์ `.p2pbeam`, หรือกด **Scan QR** แล้วเลือก **🌐 Web View** (`http://127.0.0.1:18894/`) หรือเลือกอักษรไดรฟ์ (`Auto` / `Z:`–`D:` บน Windows) แล้วกด **💿 Map Drive** ได้ทันทีจากหน้าเว็บ Client Console

### One-command CLI Pairing & Air-Drive (`mount`)
```sh
# เปิด Web UI + WebDAV
p2pbeam pair <B2.xxx|BEAM1.xxx> [--port 18894]
p2pbeam pair --from-file p2pbeam-pair.p2pbeam --passphrase <pw>

# Air-Drive: เลือกอักษรไดรฟ์ว่างบน Windows อัตโนมัติ (หรือระบุเอง เช่น M:) / จุดเชื่อมบน Linux
p2pbeam mount <B2.xxx|BEAM1.xxx>
p2pbeam mount <B2.xxx|BEAM1.xxx> M:
p2pbeam mount <B2.xxx|BEAM1.xxx> ~/phone-drive

# แสดง QR ในเทอร์มินัล / ตรวจสุขภาพเครื่อง / เวอร์ชัน
p2pbeam qr <B2.xxx|BEAM1.xxx|URL>
p2pbeam doctor
p2pbeam --version
```

- **WebDAV (Air-Drive):** `http://127.0.0.1:18894/dav/` ใช้ได้กับ GNOME Files / Dolphin (`dav://127.0.0.1:18894/dav/`), `rclone mount`, หรือ Windows Explorer ตามสิทธิ์ `Read-Only` / `Upload` / `Full` ของฝั่งแชร์
- **ทิปความเร็ว Windows Air-Drive & LAN:**
  - Windows `WebClient` เดิมจำกัดขนาดไฟล์ที่ ~48 MB (`0x800700DF`) — กด **`🚀 Enable Unlimited (rclone)`** ใน Console เพื่อติดตั้ง `~/.p2pbeam/bin/rclone.exe` อัตโนมัติ (ใช้ 4 streams อ่านไฟล์ใหญ่ 4 GB+ ได้ไม่ติดลิมิต และไม่ง้อ UAC เมื่อมี `WinFsp` อยู่แล้ว)
  - หากเปิด **`⚡ LAN Direct`** แล้วได้ ~1–5 MB/s มักเกิดจาก Wi-Fi ย่าน **2.4 GHz** หนาแน่น/มี packet loss — แนะนำให้เชื่อม PC และมือถือบน **Wi-Fi 5 GHz (หรือสาย LAN บน PC)** เพื่อรีดความเร็วเต็มสปีด

---

## 4. Android App (`v0.6.30-slim`)

- **Remote PC Keyboard (`⌨️ Type`), Live PC Audio & Clipboard Sync (`📋 Note`):** เปิด **`p2pbeam Remote Keyboard`** (ปุ่มด่วน `⌨️ Type` พร้อมสวิตช์ ON/OFF และ Live Checklist) เพื่อรับข้อความไทย/อังกฤษและปุ่ม **`Send` (`➤`)** จาก PC, ฟัง **Live PC Audio** พร้อม Saved Channels (แตะเดียวต่อ P2P อัตโนมัติ) และปุ่มควบคุมหน้า Lock Screen, และซิงก์โน้ตผ่าน **`📋 Note`** (ประวัติ 10 รายการ + เลือกเครื่องปลายทางรายเครื่อง)
- **ชุดจัดการไฟล์ครบ, Auto Photo Backup & Settings Backup:** Move, Copy, New Folder, แตกไฟล์ `.zip` (กัน Zip Slip), บีบอัดเป็น `.zip`, รายละเอียดไฟล์ & SHA-256, thumbnail มุมโค้ง, ปุ่มทางลัด **`🔌 USB Tethering`**, **Auto Photo Backup** แบบเพิ่มเฉพาะไฟล์ใหม่ และ **Backup / Restore การตั้งค่า** (`.json`, ไม่ส่งออก token/key ลับ)

- **Multi-Select & System Share-Sheet (`Share → p2pbeam`):** กดปุ่ม `☑` หรือกดค้างในแท็บ **Files** (Remote & Local) เพื่อเลือกหลายไฟล์/โฟลเดอร์แล้ว Download / Upload / Delete พร้อมกัน และรับไฟล์จากแอปอื่นผ่านระบบแชร์ Android (`ACTION_SEND` / `ACTION_SEND_MULTIPLE`) ได้ทันที

- **Distinct Color-Coded Icons & Unified Dark-Navy UI:** แยก **Download (สีเขียว `#16A34A` / `#10B981`)** กับ **Upload (สีฟ้า `#0EA5E9` / `#0284C7`)** พร้อมไอคอนถาดลูกศรเหมือนกันทั้งหน้า List / Compact / Details, Bottom Sheet, Transfer Queue, ตัวพรีวิว (`Save`) และ Web File Share — พร้อมธีม Dialog และช่องกรอกข้อความ Dark Navy เข้าชุดกันทั้งแอป รวมถึงระบบ **ดาวน์โหลดชื่อไฟล์ภาษาไทย/Unicode** (RFC 5987 + `/dav/`-first)
- **Clean 3-Tab Home UI & Opt-In Debug Logging:** แบ่งหน้าหลักเป็น **Connect** / **Share** / **Files** (แท็บ Files จำโฟลเดอร์ล่าสุดที่เปิดค้างไว้เมื่อสลับไปมาข้ามแท็บ) พร้อม **⚙ Settings** (ดู Device Public Key, ตั้งค่า Full Storage Access, โฟลเดอร์ดาวน์โหลด, ล้าง Preview Cache, ตั้งค่า Background & Battery และสวิตช์ **`🐞 Debug Logging`** เก็บ log หมุนเวียน 1 MB, `crash.log` อัตโนมัติ, เซ็นเซอร์ข้อมูลลับก่อนดู/แชร์/ส่งออก `.log`) และป้าย **`· ⚡ LAN`** เมื่อเดินท่อผ่าน LAN Direct
- **Native Background Audio Player:** เครื่องเล่นเสียงในตัว (`MediaPlayer` + `MediaSession`) เล่นได้ทั้งไฟล์ในเครื่องและสตรีม `/dav/` — **transition เสียง fade-out/fade-in พร้อม animation เปลี่ยนเพลง**, **ดึงภาพปกอัลบั้มที่ฝังในไฟล์เพลงมาแสดงบน Full Player, Mini-Player และ Lock Screen**, **ปัดซ้าย-ขวาเต็มจอสลับระหว่าง Player กับ Playlist ที่แก้ไขสดได้**, **กดค้างหรือจับ `⠿` ลากย้ายลำดับเพลง**, **เรียงลำดับอัตโนมัติ**, มีปุ่มควบคุมหน้า **Lock Screen / Quick Settings (`MediaStyle`)**, แถบ **Mini-Player** (กดเปลี่ยนเพลงต่อในแถบเล็กได้โดยไม่เด้งเต็มจอ), Shuffle/Repeat, หน้าเลือก **ความเร็วเล่น (`0.75x–2x`)** และ **Sleep Timer**, พร้อมจำเวลาที่ฟังค้างไว้
- **Native Full-Screen Video Player:** เล่นวิดีโอในตัว (`MP4` / `WebM` / `MKV` / `MOV` ทั้ง Local และสตรีม `/dav/`) แบบเต็มจอสีมืดกลืนถึงขอบ camera cutout, ปุ่มลอยซ่อนอัตโนมัติ, แตะสองครั้ง `-10s/+10s`, เลือกความเร็ว, หมุนจอ, ล็อกหน้าจอ, คิววิดีโอในโฟลเดอร์, จำตำแหน่งล่าสุด และปุ่มเปิดแอปภายนอกสำรอง
- **Folder Bookmarks, Recent History & Full-Screen Custom Playlists:** ปักหมุดโฟลเดอร์ที่ใช้บ่อยทั้ง Remote และ Local, เรียกดูประวัติโฟลเดอร์จากแถบ path, เปิด **Custom Playlists แบบเต็มจอ** ที่กด **`+ Add`** เพื่อ Browse เลือกไฟล์/ทั้งโฟลเดอร์จาก Local (Internal/SD Card) และ Remote ได้ทันที พร้อมแถบ **`+ Playlist`** ในโฟลเดอร์เสียง, เมนูโฟลเดอร์ `⋮ → Add Folder to Playlist`, **Sort** (`ชื่อ A→Z/Z→A`, `ขนาดไฟล์`, `กลับลำดับ`) และลากสลับลำดับเพลงได้อิสระ
- **1-Screen Phone Air-Drive & Internal/SD Card Switcher:** เลือกโฟลเดอร์ (`📱 Internal Storage` / `💾 SD Card` / `📁 This Folder` / `📥 Downloads` / `📷 Camera` / `📂 More…`), สิทธิ์ (`Read-Only` / `+ Upload` / `Full`) และเวลาหยุดอัตโนมัติ (`15m / 30m / 1h / Manual`) พร้อมตรวจจับ **SD Card / USB OTG**, แปลง `SAF → Path` อัตโนมัติ, ตัวหมุน animation **`STARTING…`** ระหว่างรอเปิดแชร์ก่อนขึ้น **`LIVE`**, และส่งข้อมูลพื้นที่ว่างจริงของมือถือผ่าน WebDAV
- **Mobile Security Suite:** ยืนยันตัวตนด้วย **ลายนิ้วมือ / สแกนหน้า / รหัสปลดล็อกเครื่อง (`BiometricPrompt` + Device Credential)** ก่อน Start Share, ยกระดับสิทธิ์, เปิดดู QR (มี Privacy Mask), เปลี่ยนโฟลเดอร์ และ Reset Key Pair พร้อม **Lock App on Open**, **Fresh QR Code ทุกรอบ** และ **Auto-Stop Timer**
- **Live Client Bridge, Keep-Alive & OEM Background Setup:** ถือ `PARTIAL_WAKE_LOCK` และ `WifiLock` ต่อเนื่องตลอดระหว่างที่ session เชื่อมต่ออยู่หรือเปิด Phone Share เพื่อกันเครื่องหลุดเมื่อพับจอ/สลับแอป พร้อมแถบเตือนและหน้า **Background & Wake-Up Setup** แยกตามยี่ห้อ (Xiaomi/HyperOS, Samsung, OPPO/Realme/OnePlus, Vivo/iQOO, Huawei/Honor); เปิดแอปใหม่จะกู้คืน session อัตโนมัติและเชื่อมต่อโฮสต์เดิมต่อโดยไม่ทำให้ Air-Drive บน PC หลุด
- **In-App Previewer:** แตะไฟล์ทั้ง Remote และ Local เพื่อพรีวิว **รูปภาพ** (Pinch/Double-tap Zoom), **Text/Code/Log** (สูงสุด 512 KB), **PDF**, **Office** (`.docx`/`.pptx`/`.xlsx`) และ **Video/Audio** (HTTP Range ผ่าน `/dav/`, LRU cache 80 MiB)

วิธีบิลด์ APK เองดูได้ที่ [android/README.md](android/README.md)

---

## พอร์ต Loopback เริ่มต้น

| บริการ | Address | พอร์ตเริ่มต้น | หมายเหตุ |
|---|---|---|---|
| **Server Console UI** | `127.0.0.1` | `18889` | ใช้ `--host 0.0.0.0` เมื่อรัน Headless/NAS (อ่านใน [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)) |
| **Client Console UI** | `127.0.0.1` | `18888` | วางโค้ด / สแกน QR / เปิดหน้า File Share & Air-Drive |
| **File Share & WebDAV** | `127.0.0.1` | `18894` | Endpoint ทั้งฝั่ง Server (`files`) และ Client tunnel |
| **Encrypted LAN Direct** | Private LAN IP | Ephemeral TLS port | เปิดใช้เฉพาะเมื่ออยู่ LAN เดียวกัน; ยืนยัน SHA-256 pin + Token 256-bit |

---

## เอกสารเพิ่มเติมและการพัฒนา

- **English Documentation:** [README.md](README.md)
- **สถาปัตยกรรมและ API:** [docs/SPEC.md](docs/SPEC.md)
- **Linux Headless / Docker / Synology NAS:** [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)
- **Android Build & โครงสร้างแอป:** [android/README.md](android/README.md)
- **แผนพัฒนา:** [docs/ROADMAP.md](docs/ROADMAP.md)
- **License:** [Apache-2.0](LICENSE)

### การรันชุดทดสอบ (จากซอร์สโค้ดที่โคลนจาก GitHub)

ทุกชุดทดสอบรันในโฟลเดอร์ชั่วคราวและพอร์ตแยก ไม่กระทบ `~/.p2pbeam`, `~/.p2pgate` หรือโปรเซสที่รันอยู่จริง:

```sh
npm run check
npm test
```
