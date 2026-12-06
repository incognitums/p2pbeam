# p2pbeam

รับส่งไฟล์แบบ **Direct P2P (เครื่องต่อเครื่อง)** บน loopback `127.0.0.1` ผ่านท่อเข้ารหัสของ [p2pgate](../p2pgate) — **ไม่ผ่าน Cloud, ไม่ต้องใช้ Tailscale, ไม่ต้องเปิด Port Forwarding**

> เวอร์ชันนี้เป็น **p2pbeam v1 (File-Only)** สำหรับแชร์ไฟล์โดยเฉพาะ (โค้ดเวอร์ชันเดิมที่รวม MCP bridge ถูกเก็บไว้ที่ Git tag `archive-with-mcp`)

> รายละเอียดสถาปัตยกรรมและ Deployment บน Docker/NAS อ่านต่อได้ที่ [docs/SPEC.md](docs/SPEC.md) และ [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)

---

## 1. Quick Terminal Share (`p2pbeam share`)

แชร์โฟลเดอร์จากเทอร์มินัลทันทีโดยไม่ต้องเปิด Web Console พร้อมแสดงรหัสขนาดกะทัดรัด **`B2.`** และ **QR 33×33 บนเทอร์มินัล (ANSI white card)**:

```sh
# แชร์แบบ Read-Only (ค่าเริ่มต้น) พร้อมลบสถานะชั่วคราวเมื่อกด Ctrl+C
p2pbeam share /path/to/folder

# อนุญาตให้อัปโหลด / จัดการไฟล์เต็มรูปแบบ + ตั้งชื่อและอายุลิงก์
p2pbeam share /path/to/folder --upload --name DS224-QUICK --ttl 30m
p2pbeam share /path/to/folder --full --persist --passphrase my-secret
```

---

## 2. Server Console Web UI (`p2pbeam console`)

จัดการโฟลเดอร์แชร์, รหัส Pairing / QR, อุปกรณ์ที่เชื่อถือ (`trusted_devices`) และการ Revoke/Unblock แบบเรียลไทม์:

```sh
p2pbeam console --port 18889 [--open]
# เปิดลิงก์ UI: http://127.0.0.1:18889/#t=<token>
```

- เมื่อกด **Start** ที่ P2P Tunnel (`p2pgate`) ระบบจะ **Auto-start File Share** ให้พร้อมใช้งานทันที
- สร้างรหัส **Pairing & QR** (`B2.` / `BEAM1.` / ไฟล์เข้ารหัส `.p2pbeam`)
- จัดการสิทธิ์อุปกรณ์ (`trusted` fastpath, `scram` password, **Revoke** / **Unblock**) และดู **Live Logs**
- สำหรับรันแบบ Headless / LAN / Docker / Synology NAS ดูขั้นตอนใน [docs/DOCKER_NAS.md](docs/DOCKER_NAS.md)

---

## 3. ฝั่ง Client (Desktop / Linux / Termux / Android APK)

### Client Web UI
```sh
p2pbeam client-ui --port 18888 [--open]
```
วางรหัส `B2.` / `BEAM1.` / `BEAM1E.`, อัปโหลด `.p2pbeam`, หรือกด **Scan QR** แล้วกด **Open Files** ที่ `http://127.0.0.1:18894/`

### One-command CLI Pairing & Doctor
```sh
p2pbeam pair <B2.xxx|BEAM1.xxx> [--port 18894]
p2pbeam pair --from-file p2pbeam-pair.p2pbeam --passphrase <pw>
p2pbeam doctor
```

### Android App
รองรับแอป Android (`v0.4.7-slim`) สแกน QR `B2.` / `BEAM1.` เพื่อเปิดหน้าจัดการไฟล์ผ่านท่อ loopback `127.0.0.1:18894` โดยตรง

---

## พอร์ต Loopback เริ่มต้น

| บริการ | Address | พอร์ตเริ่มต้น | หมายเหตุ |
|---|---|---|---|
| **Server Console UI** | `127.0.0.1` | `18889` | ใช้ `--host 0.0.0.0` เมื่อรัน Headless/NAS (แยกจาก admin port อื่น) |
| **Client Console UI** | `127.0.0.1` | `18888` | วางโค้ด / สแกน QR / เปิดหน้า File Share |
| **File Share Endpoint** | `127.0.0.1` | `18894` | ทั้งฝั่ง Server (`files`) และ Client tunnel |

---

## ทดสอบ

ทุกชุดทดสอบใช้โฟลเดอร์ชั่วคราวและพอร์ตแยก ไม่กระทบ `~/.p2pbeam`, `~/.p2pgate` หรือโปรเซสที่รันอยู่จริง:

```sh
npm run check
npm test
# รันแยกได้: node test-cli.js && node test-console.js && node test-fileshare.js
```
