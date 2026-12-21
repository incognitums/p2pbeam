# p2pbeam Desktop (Rust Native Tray Console)

Native Windows system tray desktop console for `p2pbeam`, built with `eframe`/`egui` + `tray-icon` + `muda`.
Connects strictly over loopback (`http://127.0.0.1:<port>`) using the Bearer token from `%USERPROFILE%\.p2pbeam\console.runtime.json`.

## Build

```powershell
cd D:\tunnel\p2pbeam\desktop
cargo check
cargo test
cargo build --release
```

The release binary is produced at:
`D:\tunnel\p2pbeam\desktop\target\release\p2pbeam-desktop.exe`

## Run

Simply launch `p2pbeam-desktop.exe`. If `console-server.js` is not already running, it will spawn `node console-server.js --no-open` hidden (`CREATE_NO_WINDOW`).

- Click the `X` button to hide the window to the Windows System Tray (leaves `console-server.js` running).
- Left-click / double-click the tray icon to restore the window.
- Right-click the tray icon for quick actions (`Open p2pbeam Console`, `Start/Stop Gate`, `Copy Pairing Code`, `Open Web Console in Browser`, `Quit`).
- Set `P2PBEAM_ROOT` if running `p2pbeam-desktop.exe` from outside the `p2pbeam` directory tree.
