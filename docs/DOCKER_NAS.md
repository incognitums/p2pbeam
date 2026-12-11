# p2pbeam — Linux Headless & Synology DS224+ Docker Guide

คู่มือติดตั้งและรัน **p2pbeam Server Console** แบบไม่มีหน้าจอ/ไม่มี Tray (**Headless / LAN Web Console**) ทั้งบน **Linux ทั่วไป (npm + systemd)** และ **Docker / Synology DS224+ (Container Manager)**

---

## 1. ภาพรวมสถาปัตยกรรม (Headless Architecture)

บน Windows ปกติ `p2pbeam` เปิดเฉพาะ `127.0.0.1:18889` เพื่อใช้คู่กับ Tray Icon ส่วนบน **Linux Server / NAS** ใช้โค้ดชุดเดียวกันโดยเพิ่มโหมด **LAN / Headless**:

- เปิด Console Web UI บน `0.0.0.0:18889` (`--host 0.0.0.0`) เข้าถึงจากเบราว์เซอร์ในวง LAN ได้ที่ `http://<SERVER-IP>:18889`
- บังคับ **Strict Same-Origin CSRF check** (`Origin` ต้องตรงกับ `Host`) และ **Console Admin Token** (`>= 8` ตัวอักษร)
  - ถ้าไม่ระบุ `--token` / `P2PBEAM_CONSOLE_TOKEN` ระบบจะสร้าง token 48-hex เก็บไว้ที่ `<stateDir>/console-admin.token` (chmod `0600`) และพิมพ์ใน stdout/container log ตอนเริ่มทำงาน
- รองรับ `--auto-start` (`P2PBEAM_AUTO_START=1`) เพื่อเปิด File Share + `p2pgate` ทันทีที่ boot โดยไม่ต้องกด Start ในเว็บ UI ก่อน
- มี Endpoint `GET /healthz` (ไม่ต้องใส่ token) สำหรับ Docker `HEALTHCHECK` และ systemd / reverse proxy
- รองรับ `--print-pairing` (`P2PBEAM_PRINT_PAIRING=1`) พิมพ์โค้ด `BEAM1...` พร้อม QR แบบ ASCII ลงใน stdout / Docker logs

---

## 2. วิธีที่ A: รันบน Linux โดยตรง (npm + systemd, ไม่มี Docker)

เหมาะสำหรับ Ubuntu / Debian / Raspberry Pi / VPS ที่ต้องการแชร์ไฟล์ P2P และ Air-Drive แบบ native:

### 2.1 ติดตั้ง
```bash
# ต้องการ Node.js >= 20
node -v
npm install -g p2pbeam
# หรือติดตั้งตรงจาก GitHub:
# npm install -g github:incognitums/p2pbeam
# หรือจากซอร์สโค้ดในเครื่อง:
# npm install -g .
```

### 2.2 ทดสอบรันผ่าน CLI
```bash
p2pbeam console \
  --host 0.0.0.0 \
  --port 18889 \
  --name my-linux-server \
  --token "change-me-strong-token" \
  --share-dir "$HOME/beam-share" \
  --access-mode upload \
  --auto-start \
  --print-pairing
```

### 2.3 ตั้งเป็น systemd user service (เปิดอัตโนมัติตอน boot)
คัดลอกไฟล์ unit จาก `deploy/p2pbeam-console.service` ไปที่ `~/.config/systemd/user/p2pbeam-console.service` และสร้างไฟล์ค่าตัวแปร `~/.config/p2pbeam/console.env`:

```ini
P2PBEAM_CONSOLE_HOST=0.0.0.0
P2PBEAM_CONSOLE_PORT=18889
P2PBEAM_CONSOLE_TOKEN=change-me-strong-token
P2PBEAM_HOST_NAME=my-linux-nas
P2PBEAM_SHARE_DIR=/srv/beam-share
P2PBEAM_ACCESS_MODE=upload
P2PBEAM_AUTO_START=1
P2PBEAM_FILES_ONLY=1
P2PBEAM_PRINT_PAIRING=1
```

จากนั้นเปิด service:
```bash
chmod 600 ~/.config/p2pbeam/console.env
mkdir -p ~/.config/systemd/user
cp deploy/p2pbeam-console.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now p2pbeam-console
# ให้ user service รันต่อเนื่องแม้ยังไม่ได้ login (headless boot):
sudo loginctl enable-linger "$USER"
```

ดู logs และ QR สำหรับสแกนเชื่อมกับแอปมือถือ:
```bash
journalctl --user -u p2pbeam-console -n 60 --no-pager
```

---

## 3. วิธีที่ B: Docker & Synology DS224+ (Container Manager)

### ข้อควรระวังสำคัญสำหรับ Synology NAS (`/data` vs `/share`)
1. **`/data` ต้องใช้ Docker Named Volume (`p2pbeam_data:/data`) เท่านั้น** — **ห้าม** bind-mount Shared Folder ของ Synology เข้า `/data` โดยตรง เพราะ Synology ACL / permission `0777` จะทำให้ `p2pgate` ปิด fastpath / ปฏิเสธ `trusted_devices`, `control.sock` และ `lockout-state.json` ด้วยเหตุผลความปลอดภัย (`0700`/`0600` POSIX check)
2. **`/share` คือโฟลเดอร์ไฟล์จริงบน NAS** (เช่น `/volume1/Share:/share`) สามารถ bind-mount Shared Folder ของ Synology ได้ตามปกติ
3. **`network_mode: host`** แนะนำให้เปิดไว้บน DS224+ เพื่อให้ HyperDHT เจาะ NAT / UDP hole-punching ได้ตรง และช่วยให้โหมด **Encrypted LAN Direct (`⚡ LAN`)** มองเห็น Private LAN IP ของ NAS เพื่อเร่งความเร็วภายในวง LAN ผ่าน TLS 1.3 อัตโนมัติ

### 3.1 หา `PUID` และ `PGID` บน Synology (ผ่าน SSH)
```bash
id <synology-admin-username>
# ตัวอย่างผลลัพธ์: uid=1026(adminuser) gid=100(users)
```
นำค่า `uid` -> `PUID`, `gid` -> `PGID` ไปใส่ใน `docker-compose.yml`

### 3.2 รันด้วย Docker Compose / Synology Container Manager -> Project
แก้ไข `docker-compose.yml` (เปลี่ยน `./share:/share` เป็นพาธ Shared Folder จริง เช่น `/volume1/Share:/share` และตั้ง `P2PBEAM_CONSOLE_TOKEN`):

```bash
docker compose up -d --build
docker compose logs -f
```

จากนั้นเปิดเบราว์เซอร์ไปที่ `http://<SYNOLOGY-LAN-IP>:18889` แล้วใส่ **Console Admin Token** (หรือสแกน **QR / BEAM1** ที่พิมพ์ใน `docker compose logs`)

> **หมายเหตุเรื่อง Firewall:**
> - พอร์ต `18889` ใช้เข้าจัดการหน้าเว็บ Console เฉพาะใน LAN (ไม่ต้องเปิด port-forward ออกเน็ต)
> - การเชื่อมต่อจากแอปมือถือเข้ามาผ่าน HyperDHT P2P ตรง ไม่ต้องเปิด port-forward TCP `18894` บน Router เช่นกัน

---

## 4. รายการ Flags และ Environment Variables

| CLI Flag | Environment Variable | Default | คำอธิบาย |
|---|---|---|---|
| `--host` | `P2PBEAM_CONSOLE_HOST` | `127.0.0.1` | Host/IP สำหรับ Web Console (`0.0.0.0` ใน headless/Docker) |
| `--port` | `P2PBEAM_CONSOLE_PORT` | `18889` | พอร์ตของ Web Console |
| `--token` | `P2PBEAM_CONSOLE_TOKEN` | auto (`console-admin.token`) | รหัส admin สำหรับ non-loopback (ต้องยาวอย่างน้อย 8 ตัวอักษร) |
| `--state-dir` | `P2PBEAM_STATE_DIR` | `~/.p2pbeam` (`/data/.p2pbeam`) | โฟลเดอร์เก็บ config, device registry, logs |
| `--name` | `P2PBEAM_HOST_NAME` | `os.hostname()` | ชื่อเครื่องที่จะแสดงในหน้าแอปและ Pairing QR |
| `--auto-start` | `P2PBEAM_AUTO_START` | `false` (`1` ใน Docker) | เปิด File Share และ `p2pgate` ทันทีตอนเริ่มทำงาน |
| `--share-dir` | `P2PBEAM_SHARE_DIR` | `~/beam-share` (`/share`) | โฟลเดอร์สำหรับแชร์ไฟล์ P2P |
| `--access-mode` | `P2PBEAM_ACCESS_MODE` | `upload` | สิทธิ์ไฟล์: `readonly`, `upload`, `full` |
| `--max-file-mb` | `P2PBEAM_MAX_FILE_MB` | `4096` | ขนาดสูงสุดต่อไฟล์ (MB, `0` = ไม่จำกัด) |
| `--daily-quota-mb` | `P2PBEAM_DAILY_QUOTA_MB` | `20480` | โควตาอัปโหลดต่อวัน (MB, `0` = ไม่จำกัด) |
| `--fileshare-port` | `P2PBEAM_FILESHARE_PORT` | `18894` | พอร์ต File Share ภายในของเครื่อง server |
| `--files-only` | `P2PBEAM_FILES_ONLY` | `true` (`1` ใน Docker) | โหมด File-Only เปิดเป็นค่าเริ่มต้นใน `p2pbeam v1` (คง flag นี้ไว้เพื่อความเข้ากันได้กับสคริปต์เดิม) |
| `--print-pairing` | `P2PBEAM_PRINT_PAIRING` | `false` (`1` ใน Docker) | พิมพ์โค้ด `B2.` / `BEAM1.` + ASCII QR ลง stdout เมื่อเริ่ม |
| `--allowed-hosts` | `P2PBEAM_ALLOWED_HOSTS` | *(ว่าง = รับทุก valid Host ใน LAN)* | จำกัดรายชื่อ `Host` header ที่อนุญาต (คั่นด้วยจุลภาค `,`) |
| *(env only)* | `P2PBEAM_SHOW_SYSTEM_FILES` | `0` | ตั้งเป็น `1` หากต้องการแสดงโฟลเดอร์/ไฟล์ระบบที่ซ่อนเป็นค่าเริ่มต้น (`@eaDir`, `#recycle`, `#snapshot`, `.DS_Store`, `Thumbs.db` ฯลฯ) |
| *(env only)* | `P2PBEAM_IGNORE_NAMES` | *(ว่าง)* | เพิ่มชื่อไฟล์/โฟลเดอร์ที่ต้องการซ่อนเพิ่มเติม คั่นด้วยจุลภาค `,` |

### Container Environment เพิ่มเติม (Docker Entrypoint)
- `PUID` (default `1000`), `PGID` (default `1000`): UID/GID สำหรับรันโปรเซสและการเป็นเจ้าของ `/data` + ไฟล์ที่สร้างใหม่ใน `/share`
- `HOME` (default `/data`): ตำแหน่งที่ `p2pgate` ใช้สร้าง `~/.p2pgate` ภายใน Named Volume

---

## 5. แชร์ด่วนใน Terminal โดยไม่ต้องเปิด Web Console (`p2pbeam share`)

สำหรับงานด่วนหรือเครื่อง Linux/SSH/Termux ที่ไม่อยากรันหน้าเว็บ Console ให้เปลือง RAM สามารถใช้คำสั่ง `p2pbeam share` รัน File Share + `p2pgate` ในโปรเซสเดียว แล้วแสดง QR Code กลาง Terminal ทันที:

```bash
# แชร์โฟลเดอร์ปัจจุบันแบบอ่านอย่างเดียว (ค่าเริ่มต้น: กุญแจชั่วคราว ปิดแล้วลบทิ้ง)
p2pbeam share .

# เปิดให้มือถืออัปโหลด/สร้างโฟลเดอร์ได้ และตั้งเวลาปิดอัตโนมัติใน 30 นาที
p2pbeam share /srv/dropbox --upload --ttl 30m --name MY-NAS

# ใช้ key เดิมที่ผูกอุปกรณ์ไว้ (--persist) หรือเข้ารหัส BEAM1E ด้วย passphrase
p2pbeam share /srv/files --full --persist --passphrase "your-secret"
```

- **ไม่เปิดพอร์ต HTTP `18889`** (ไม่มี Web Console และไม่ต้องใช้ `console-admin.token`)
- แสดง **QR Code ขนาดกะทัดรัด `B2.` (33×33)** (หรือส่ง `--beam1` เพื่อใช้รูปแบบยาว `BEAM1.`) และ log การโอนไฟล์สดในหน้าจอเดียว กด `Ctrl+C` เพื่อหยุดได้ทันที
