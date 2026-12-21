use muda::{CheckMenuItem, Menu, MenuId, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIcon, TrayIconBuilder};

pub struct TrayHandles {
    pub _tray: TrayIcon,
    pub id_open: MenuId,
    pub id_toggle_sync_card: MenuId,
    pub id_toggle_gate: MenuId,
    pub id_restart_server: MenuId,
    pub id_copy_pair: MenuId,
    pub id_open_web: MenuId,
    pub id_start_with_windows: MenuId,
    pub id_open_state: MenuId,
    pub id_hide_tray: MenuId,
    pub id_stop_exit: MenuId,
    toggle_item: MenuItem,
    start_with_windows_item: CheckMenuItem,
}

fn lerp(a: f32, b: f32, t: f32) -> f32 {
    a + (b - a) * t.clamp(0.0, 1.0)
}

fn blend_pixel(rgba: &mut [u8], size: usize, x: usize, y: usize, r: u8, g: u8, b: u8, a: f32) {
    let alpha = a.clamp(0.0, 1.0);
    if alpha <= 0.001 {
        return;
    }
    let idx = (y * size + x) * 4;
    let dst_a = rgba[idx + 3] as f32 / 255.0;
    let out_a = alpha + dst_a * (1.0 - alpha);
    if out_a <= 0.001 {
        return;
    }
    let dst_r = rgba[idx] as f32;
    let dst_g = rgba[idx + 1] as f32;
    let dst_b = rgba[idx + 2] as f32;
    rgba[idx] = ((r as f32 * alpha + dst_r * dst_a * (1.0 - alpha)) / out_a)
        .round()
        .clamp(0.0, 255.0) as u8;
    rgba[idx + 1] = ((g as f32 * alpha + dst_g * dst_a * (1.0 - alpha)) / out_a)
        .round()
        .clamp(0.0, 255.0) as u8;
    rgba[idx + 2] = ((b as f32 * alpha + dst_b * dst_a * (1.0 - alpha)) / out_a)
        .round()
        .clamp(0.0, 255.0) as u8;
    rgba[idx + 3] = (out_a * 255.0).round().clamp(0.0, 255.0) as u8;
}

/// Signed distance to a rounded rectangle centered at (cx, cy) with half-extents (hx, hy) and corner radius r.
fn sd_rounded_rect(x: f32, y: f32, cx: f32, cy: f32, hx: f32, hy: f32, r: f32) -> f32 {
    let qx = (x - cx).abs() - (hx - r);
    let qy = (y - cy).abs() - (hy - r);
    let outside = qx.max(0.0).hypot(qy.max(0.0));
    let inside = qx.max(qy).min(0.0);
    outside + inside - r
}

/// Draw a 32x32 RGBA dual-ring p2pbeam icon matching `tray/p2pbeam-tray.ps1`:
/// rounded dark badge, glowing border (emerald=live, amber=syncing, slate=idle),
/// cyan->emerald beam, dual hollow rings with dark moat and white core, plus amber sync dot.
pub fn build_tray_icon_rgba(online: bool, syncing: bool) -> Vec<u8> {
    let size = 32usize;
    let mut rgba = vec![0u8; size * size * 4];

    let border_col = if syncing {
        (0xF5u8, 0x9Eu8, 0x0Bu8, 0.90)
    } else if online {
        (0x12u8, 0xE0u8, 0x88u8, 0.78)
    } else {
        (0x33u8, 0x41u8, 0x55u8, 0.72)
    };

    for y in 0..size {
        for x in 0..size {
            let fx = x as f32 + 0.5;
            let fy = y as f32 + 0.5;

            // Rounded badge background (1..30)
            let d_bg = sd_rounded_rect(fx, fy, 15.5, 15.5, 14.5, 14.5, 7.0);
            let bg_cov = (0.75 - d_bg).clamp(0.0, 1.0);
            if bg_cov > 0.0 {
                blend_pixel(&mut rgba, size, x, y, 0x14, 0x19, 0x22, bg_cov);
            }

            // Border stroke (~1.4px)
            let border_cov = (1.0 - (d_bg.abs() / 0.95)).clamp(0.0, 1.0);
            if border_cov > 0.0 {
                blend_pixel(
                    &mut rgba,
                    size,
                    x,
                    y,
                    border_col.0,
                    border_col.1,
                    border_col.2,
                    border_col.3 * border_cov,
                );
            }

            if bg_cov <= 0.1 {
                continue;
            }

            let dl = (fx - 9.5).hypot(fy - 16.0);
            let dr = (fx - 22.5).hypot(fy - 16.0);

            if online {
                // Soft outer glows
                if dl <= 7.0 {
                    let g = (1.0 - dl / 7.0) * 0.34;
                    blend_pixel(&mut rgba, size, x, y, 0x38, 0xBD, 0xF8, g);
                }
                if dr <= 7.0 {
                    let g = (1.0 - dr / 7.0) * 0.34;
                    blend_pixel(&mut rgba, size, x, y, 0x12, 0xE0, 0x88, g);
                }

                // Connecting gradient beam (x: 11..21, y: 14.5..17.5)
                if (10.5..=21.5).contains(&fx) && (fy - 16.0).abs() <= 1.8 {
                    let t = (fx - 10.5) / 11.0;
                    let cov = (1.8 - (fy - 16.0).abs()).clamp(0.0, 1.0);
                    blend_pixel(
                        &mut rgba,
                        size,
                        x,
                        y,
                        lerp(0x38 as f32, 0x12 as f32, t) as u8,
                        lerp(0xBD as f32, 0xE0 as f32, t) as u8,
                        lerp(0xF8 as f32, 0x88 as f32, t) as u8,
                        cov,
                    );
                }

                // Left ring (cyan) + dark moat + white core
                let rl = (6.0 - dl).clamp(0.0, 1.0);
                if rl > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x38, 0xBD, 0xF8, rl);
                }
                let ml = (3.7 - dl).clamp(0.0, 1.0);
                if ml > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x12, 0x19, 0x26, ml);
                }
                let cl = (2.3 - dl).clamp(0.0, 1.0);
                if cl > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0xFF, 0xFF, 0xFF, cl);
                }

                // Right ring (emerald) + dark moat + white core
                let rr = (6.0 - dr).clamp(0.0, 1.0);
                if rr > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x12, 0xE0, 0x88, rr);
                }
                let mr = (3.7 - dr).clamp(0.0, 1.0);
                if mr > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x11, 0x1C, 0x21, mr);
                }
                let cr = (2.3 - dr).clamp(0.0, 1.0);
                if cr > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0xFF, 0xFF, 0xFF, cr);
                }
            } else {
                // Idle slate beam & rings
                if (10.5..=21.5).contains(&fx) && (fy - 16.0).abs() <= 1.8 {
                    let cov = (1.8 - (fy - 16.0).abs()).clamp(0.0, 1.0);
                    blend_pixel(&mut rgba, size, x, y, 0x64, 0x74, 0x8B, cov);
                }
                let rl = (6.0 - dl).clamp(0.0, 1.0);
                if rl > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x64, 0x74, 0x8B, rl);
                }
                let ml = (3.7 - dl).clamp(0.0, 1.0);
                if ml > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x12, 0x19, 0x26, ml);
                }
                let cl = (2.3 - dl).clamp(0.0, 1.0);
                if cl > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0xCB, 0xD5, 0xE1, cl);
                }

                let rr = (6.0 - dr).clamp(0.0, 1.0);
                if rr > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x64, 0x74, 0x8B, rr);
                }
                let mr = (3.7 - dr).clamp(0.0, 1.0);
                if mr > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0x11, 0x1C, 0x21, mr);
                }
                let cr = (2.3 - dr).clamp(0.0, 1.0);
                if cr > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0xCB, 0xD5, 0xE1, cr);
                }
            }

            // Amber sync indicator dot at top-right when Air-Drive is syncing
            if syncing {
                let ds = (fx - 25.5).hypot(fy - 6.5);
                let sc = (4.0 - ds).clamp(0.0, 1.0);
                if sc > 0.0 {
                    blend_pixel(&mut rgba, size, x, y, 0xF5, 0x9E, 0x0B, sc);
                }
            }
        }
    }
    rgba
}

fn make_icon(online: bool, syncing: bool) -> Result<Icon, String> {
    let rgba = build_tray_icon_rgba(online, syncing);
    Icon::from_rgba(rgba, 32, 32).map_err(|e| format!("Failed to create tray icon: {e}"))
}

impl TrayHandles {
    pub fn init(online: bool, start_with_windows: bool) -> Result<Self, String> {
        let menu = Menu::new();
        let open_item = MenuItem::new("Open p2pbeam Console", true, None);
        let sync_card_item = MenuItem::new("Show / Hide Sync Card", true, None);
        let toggle_item = MenuItem::new(
            if online {
                "Stop p2pgate Tunnel"
            } else {
                "Start p2pgate Tunnel"
            },
            true,
            None,
        );
        let restart_item = MenuItem::new("Restart Console Server", true, None);
        let copy_item = MenuItem::new("Copy Pairing Code", true, None);
        let web_item = MenuItem::new("Open Web Console in Browser", true, None);
        let start_with_windows_item =
            CheckMenuItem::new("Start with Windows", true, start_with_windows, None);
        let state_item = MenuItem::new("Open State Folder", true, None);
        let hide_tray_item = MenuItem::new("Hide Tray Only", true, None);
        let stop_exit_item = MenuItem::new("Stop Server && Exit", true, None);

        let id_open = open_item.id().clone();
        let id_toggle_sync_card = sync_card_item.id().clone();
        let id_toggle_gate = toggle_item.id().clone();
        let id_restart_server = restart_item.id().clone();
        let id_copy_pair = copy_item.id().clone();
        let id_open_web = web_item.id().clone();
        let id_start_with_windows = start_with_windows_item.id().clone();
        let id_open_state = state_item.id().clone();
        let id_hide_tray = hide_tray_item.id().clone();
        let id_stop_exit = stop_exit_item.id().clone();

        let _ = menu.append(&open_item);
        let _ = menu.append(&sync_card_item);
        let _ = menu.append(&PredefinedMenuItem::separator());
        let _ = menu.append(&toggle_item);
        let _ = menu.append(&restart_item);
        let _ = menu.append(&copy_item);
        let _ = menu.append(&web_item);
        let _ = menu.append(&PredefinedMenuItem::separator());
        let _ = menu.append(&start_with_windows_item);
        let _ = menu.append(&state_item);
        let _ = menu.append(&hide_tray_item);
        let _ = menu.append(&stop_exit_item);

        let icon = make_icon(online, false)?;
        let tray = TrayIconBuilder::new()
            .with_menu(Box::new(menu))
            .with_tooltip("p2pbeam Desktop")
            .with_icon(icon)
            .build()
            .map_err(|e| format!("Failed to build tray icon: {e}"))?;

        Ok(Self {
            _tray: tray,
            id_open,
            id_toggle_sync_card,
            id_toggle_gate,
            id_restart_server,
            id_copy_pair,
            id_open_web,
            id_start_with_windows,
            id_open_state,
            id_hide_tray,
            id_stop_exit,
            toggle_item,
            start_with_windows_item,
        })
    }

    pub fn set_start_with_windows_checked(&self, checked: bool) {
        self.start_with_windows_item.set_checked(checked);
    }

    pub fn set_state(&self, online: bool, syncing: bool, tooltip: &str) {
        if let Ok(icon) = make_icon(online, syncing) {
            let _ = self._tray.set_icon(Some(icon));
        }
        let label = if online {
            "Stop p2pgate Tunnel"
        } else {
            "Start p2pgate Tunnel"
        };
        self.toggle_item.set_text(label);
        let _ = self._tray.set_tooltip(Some(tooltip));
    }
}
