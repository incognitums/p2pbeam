# p2pbeam

เชื่อม **MCP แบบเครื่องต่อเครื่อง (Local Port Forwarding)** ผ่านท่อ P2P ของ [p2pgate](../p2pgate) บน `127.0.0.1` ทั้งสองฝั่ง — **ไม่ต้องใช้ Tailscale, ไม่เปิด public port, ไม่แก้ `/etc/hosts`**

รองรับทั้ง:
1. **Console UI (Server & Client):** จัดการ target allowlist, สร้าง Pairing (`BEAM1` / ไฟล์เข้ารหัส `.p2pbeam` / QR Code), อนุมัติ/เพิกถอน `trusted_devices`, และเปิดท่อ `--mux` เข้า `http://127.0.0.1:<port>/mcp`
2. **โหมดเบา 6 tools (`server.js`):** MCP server เฉพาะทางสำหรับ workspace เดียว (รันบน Termux/Windows ได้โดยไม่มี dependency ภายนอก)

> รายละเอียดสถาปัตยกรรมและ API ทั้งหมดดูได้ที่ [docs/SPEC.md](docs/SPEC.md)

---

## สถาปัตยกรรมและการแยกพอร์ต (ไม่ชนกับ `winhelm-console-gateway`)

| หน้าที่ | Address | ค่าเริ่มต้น | หมายเหตุ |
|---|---|---|---|
| **Server Console UI** (Windows) | `127.0.0.1` | `18889` | แยกจาก `winhelm-console-gateway` admin (`18789`) |
| **Client Console UI** (`lindesk` / Termux / PC) | `127.0.0.1` | `18888` | วาง `BEAM1`, อัปโหลด `.p2pbeam`, หรือสแกน QR |
| `winhelm` target | `127.0.0.1` | `18790` → client `18890` | ส่ง TCP ตรง (Client/IDE ส่ง Bearer token เอง) |
| `lnwjud` target | `127.0.0.1` | `64465` → client `18891` | Local bridge target |
| `browse` target | `127.0.0.1` | `19989` → client `18892` | Local bridge target |
| `p2pbeam` Lite (6 tools) | `127.0.0.1` | `8787` → client `18893` | MCP server โหมดเบาในโปรเจกต์นี้ |

---

## วิธีใช้งานผ่าน Console UI

### 1. ฝั่ง Server (Windows)
```powershell
node D:\tunnel\p2pbeam\cli.js console --port 18889
# เปิดลิงก์ UI: http://127.0.0.1:18889/#t=<token>
```
ในหน้า Server Console:
1. เลือกเปิด/ปิด target ใน **Target Allowlist** (`winhelm`, `lnwjud`, `browse`, `p2pbeam` หรือเพิ่มพอร์ต `127.0.0.1` เอง)
2. กด **Start** เพื่อรัน `p2pgate server` แบบ background (ใช้ SCRAM + `trusted_devices` ไม่ต้องมี interactive TTY)
3. กด **Generate Pairing** เพื่อสร้าง `BEAM1.` + **QR Code** (หรือใส่ passphrase เพื่อดาวน์โหลดไฟล์เข้ารหัส `.p2pbeam`)
4. จัดการอุปกรณ์ใน **Trusted Devices** (`trusted` fastpath / `scram` / `Revoke`)

### 2. ฝั่ง Client (`lindesk` / Termux / PC อื่น)
```sh
node cli.js client-ui --port 18888
# เปิดลิงก์ UI: http://127.0.0.1:18888/#t=<token>
```
1. วาง `BEAM1.` / `BEAM1E.`, อัปโหลดไฟล์ `.p2pbeam` (+ passphrase), หรือกด **Scan QR**
2. กด **Connect (`--mux`)** — ระบบจะเปิด `http://127.0.0.1:<port>/mcp` พร้อมสร้าง JSON snippet สำหรับ `agy` / IDE ให้คัดลอกได้ทันที
3. ถ้าใช้ `winhelm` (`18890`) ให้ใส่ `Authorization: Bearer <token>` (คัดลอกจากปุ่ม **Copy Token** ใน Server Console) ใน config ของ Client/IDE

---

## วิธีใช้งานผ่าน CLI (One-command Pairing)

```sh
# Server side
node cli.js setup --password <pw> [--pair-out pair.txt]

# Client side (รองรับทั้ง BEAM1 และไฟล์เข้ารหัส .p2pbeam / BEAM1E)
node cli.js pair BEAM1.xxxxx
node cli.js pair --from-file p2pbeam-pair.p2pbeam --passphrase <pw>

# ตรวจสถานะ
node cli.js doctor
```

---

## โหมดเบา 6 Tools (`server.js`)

| tool | ทำอะไร | ขอบเขต |
|---|---|---|
| `sys_info` | platform, arch, node, root, ชื่อ job ที่อนุญาต | — |
| `fs_list` | รายการในโฟลเดอร์ (ชื่อ/ชนิด/ขนาด/mtime) | ใต้ root |
| `fs_read` | อ่านไฟล์ (utf8 หรือ base64, มี offset/length, max 256 KiB) | ใต้ root |
| `fs_write` | เขียน/ต่อท้าย (utf8/base64) | ใต้ root |
| `fs_stat` | ขนาด/ชนิด/mtime/mode | ใต้ root |
| `job_run` | รัน job ที่ประกาศใน config | เฉพาะชื่อใน allowlist |

---

## ทดสอบ

ทุกชุดทดสอบใช้ temp directory และพอร์ตแยก ไม่แตะ `~/.p2pbeam`, `~/.p2pgate` หรือ service ที่รันอยู่จริง:

```sh
node test-cli.js      # pairing string, config helpers, CLI dry-run
node test-console.js  # encrypted pairing, QR, allowlist, devices, Console HTTP APIs
node selftest.js      # server.js protocol, tools, boundary, jobs, hardening
```
