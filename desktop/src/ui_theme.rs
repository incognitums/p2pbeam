use eframe::egui::{
    self, Button, Color32, CornerRadius, Frame, Margin, RichText, Sense, Stroke, Ui, Vec2,
};

pub const BG_MAIN: Color32 = Color32::from_rgb(0x0B, 0x12, 0x20);
pub const BG_SIDEBAR: Color32 = Color32::from_rgb(0x0E, 0x16, 0x28);
pub const BG_CARD: Color32 = Color32::from_rgb(0x11, 0x19, 0x2B);
pub const BG_INPUT: Color32 = Color32::from_rgb(0x0A, 0x10, 0x1D);
pub const BORDER_SUBTLE: Color32 = Color32::from_rgb(0x1F, 0x2D, 0x45);

pub const ACCENT_CYAN: Color32 = Color32::from_rgb(0x38, 0xBD, 0xF8);
pub const ACCENT_EMERALD: Color32 = Color32::from_rgb(0x12, 0xE0, 0x88);
pub const TEXT_PRIMARY: Color32 = Color32::from_rgb(0xE8, 0xEE, 0xFC);
pub const TEXT_MUTED: Color32 = Color32::from_rgb(0x94, 0xA3, 0xB8);
pub const COLOR_WARN: Color32 = Color32::from_rgb(0xFB, 0xBF, 0x24);
pub const COLOR_DANGER: Color32 = Color32::from_rgb(0xF8, 0x71, 0x71);

pub const BTN_PRIMARY: Color32 = Color32::from_rgb(0x25, 0x63, 0xEB);
pub const BTN_SUCCESS: Color32 = Color32::from_rgb(0x15, 0x80, 0x3D);
pub const BTN_DANGER: Color32 = Color32::from_rgb(0xB9, 0x1C, 0x1C);
pub const BTN_SLATE: Color32 = Color32::from_rgb(0x1E, 0x29, 0x3B);

pub fn apply_dark_navy_theme(ctx: &egui::Context) {
    let mut visuals = egui::Visuals::dark();
    visuals.panel_fill = BG_MAIN;
    visuals.window_fill = BG_CARD;
    visuals.extreme_bg_color = BG_INPUT;
    visuals.widgets.noninteractive.bg_fill = BG_CARD;
    visuals.widgets.noninteractive.bg_stroke = Stroke::new(1.0, BORDER_SUBTLE);
    visuals.widgets.noninteractive.fg_stroke = Stroke::new(1.0, TEXT_PRIMARY);
    visuals.widgets.inactive.bg_fill = BTN_SLATE;
    visuals.widgets.inactive.bg_stroke = Stroke::new(1.0, BORDER_SUBTLE);
    visuals.widgets.inactive.corner_radius = CornerRadius::same(8);
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(0x26, 0x35, 0x4D);
    visuals.widgets.hovered.bg_stroke = Stroke::new(1.0, ACCENT_CYAN);
    visuals.widgets.hovered.corner_radius = CornerRadius::same(8);
    visuals.widgets.active.bg_fill = Color32::from_rgb(0x16, 0x4E, 0x63);
    visuals.widgets.active.corner_radius = CornerRadius::same(8);
    visuals.selection.bg_fill = Color32::from_rgba_unmultiplied(0x25, 0x63, 0xEB, 120);
    visuals.selection.stroke = Stroke::new(1.0, ACCENT_CYAN);
    ctx.set_visuals(visuals);

    let mut style = (*ctx.style()).clone();
    style.spacing.button_padding = Vec2::new(14.0, 7.0);
    style.spacing.item_spacing = Vec2::new(8.0, 6.0);
    style.spacing.interact_size.y = 30.0;
    ctx.set_style(style);

    install_system_thai_fallback_font(ctx);
}

#[cfg(windows)]
fn install_system_thai_fallback_font(ctx: &egui::Context) {
    let windir = std::env::var("WINDIR").unwrap_or_else(|_| "C:\\Windows".to_string());
    let fonts_dir = std::path::Path::new(&windir).join("Fonts");
    let candidates = ["LeelawUI.ttf", "leelawad.ttf", "tahoma.ttf"];
    let mut loaded: Option<Vec<u8>> = None;
    for name in candidates {
        let p = fonts_dir.join(name);
        if let Ok(bytes) = std::fs::read(&p) {
            if !bytes.is_empty() {
                loaded = Some(bytes);
                break;
            }
        }
    }
    if let Some(bytes) = loaded {
        let mut fonts = egui::FontDefinitions::default();
        fonts.font_data.insert(
            "thai_fallback".to_owned(),
            std::sync::Arc::new(egui::FontData::from_owned(bytes)),
        );
        fonts
            .families
            .entry(egui::FontFamily::Proportional)
            .or_default()
            .push("thai_fallback".to_owned());
        fonts
            .families
            .entry(egui::FontFamily::Monospace)
            .or_default()
            .push("thai_fallback".to_owned());
        ctx.set_fonts(fonts);
    }
}

#[cfg(not(windows))]
fn install_system_thai_fallback_font(_ctx: &egui::Context) {}

pub fn card_frame() -> Frame {
    Frame::new()
        .fill(BG_CARD)
        .stroke(Stroke::new(1.0, BORDER_SUBTLE))
        .corner_radius(CornerRadius::same(12))
        .inner_margin(Margin::same(14))
}

pub fn inner_row_frame() -> Frame {
    Frame::new()
        .fill(Color32::from_rgb(0x0D, 0x15, 0x26))
        .stroke(Stroke::new(1.0, BORDER_SUBTLE))
        .corner_radius(CornerRadius::same(8))
        .inner_margin(Margin::symmetric(10, 8))
}

/// Vector status dot — avoids Unicode bullet glyphs that render as missing-glyph boxes in default egui fonts.
pub fn status_dot(ui: &mut Ui, color: Color32, radius: f32) {
    let size = Vec2::splat(radius * 2.0 + 2.0);
    let (rect, _) = ui.allocate_exact_size(size, Sense::hover());
    ui.painter().circle_filled(rect.center(), radius, color);
}

pub fn status_pill(ui: &mut Ui, text: &str, fg: Color32, bg: Color32, border: Color32) {
    Frame::new()
        .fill(bg)
        .stroke(Stroke::new(1.0, border))
        .corner_radius(CornerRadius::same(99))
        .inner_margin(Margin::symmetric(8, 3))
        .show(ui, |ui| {
            ui.label(RichText::new(text).size(11.0).strong().color(fg));
        });
}

pub fn pill_live(ui: &mut Ui, text: &str) {
    status_pill(
        ui,
        text,
        ACCENT_EMERALD,
        Color32::from_rgba_unmultiplied(0x12, 0xE0, 0x88, 28),
        Color32::from_rgba_unmultiplied(0x12, 0xE0, 0x88, 110),
    );
}

pub fn pill_idle(ui: &mut Ui, text: &str) {
    status_pill(
        ui,
        text,
        TEXT_MUTED,
        Color32::from_rgba_unmultiplied(0x64, 0x74, 0x8B, 34),
        BORDER_SUBTLE,
    );
}

pub fn pill_info(ui: &mut Ui, text: &str) {
    status_pill(
        ui,
        text,
        ACCENT_CYAN,
        Color32::from_rgba_unmultiplied(0x38, 0xBD, 0xF8, 28),
        Color32::from_rgba_unmultiplied(0x38, 0xBD, 0xF8, 110),
    );
}

pub fn pill_danger(ui: &mut Ui, text: &str) {
    status_pill(
        ui,
        text,
        COLOR_DANGER,
        Color32::from_rgba_unmultiplied(0xF8, 0x71, 0x71, 28),
        Color32::from_rgba_unmultiplied(0xF8, 0x71, 0x71, 110),
    );
}

pub fn styled_button_enabled(ui: &mut Ui, text: &str, fill: Color32, enabled: bool) -> egui::Response {
    let (bg, fg, stroke_col) = if enabled {
        (fill, Color32::WHITE, fill.gamma_multiply(1.25))
    } else {
        (
            fill.gamma_multiply(0.42),
            Color32::from_rgba_unmultiplied(0xE8, 0xEE, 0xFC, 120),
            fill.gamma_multiply(0.35),
        )
    };
    ui.add_enabled(
        enabled,
        Button::new(RichText::new(text).color(fg).strong())
            .fill(bg)
            .stroke(Stroke::new(1.0, stroke_col))
            .corner_radius(CornerRadius::same(8))
            .min_size(Vec2::new(0.0, 30.0)),
    )
}

pub fn primary_button(ui: &mut Ui, text: &str) -> egui::Response {
    styled_button_enabled(ui, text, BTN_PRIMARY, true)
}

pub fn primary_button_enabled(ui: &mut Ui, text: &str, enabled: bool) -> egui::Response {
    styled_button_enabled(ui, text, BTN_PRIMARY, enabled)
}

pub fn success_button(ui: &mut Ui, text: &str) -> egui::Response {
    styled_button_enabled(ui, text, BTN_SUCCESS, true)
}

pub fn success_button_enabled(ui: &mut Ui, text: &str, enabled: bool) -> egui::Response {
    styled_button_enabled(ui, text, BTN_SUCCESS, enabled)
}

pub fn danger_button(ui: &mut Ui, text: &str) -> egui::Response {
    styled_button_enabled(ui, text, BTN_DANGER, true)
}

pub fn danger_button_enabled(ui: &mut Ui, text: &str, enabled: bool) -> egui::Response {
    styled_button_enabled(ui, text, BTN_DANGER, enabled)
}

pub fn slate_button(ui: &mut Ui, text: &str) -> egui::Response {
    slate_button_enabled(ui, text, true)
}

pub fn slate_button_enabled(ui: &mut Ui, text: &str, enabled: bool) -> egui::Response {
    let (bg, fg, stroke_col) = if enabled {
        (
            BTN_SLATE,
            TEXT_PRIMARY,
            Color32::from_rgb(0x47, 0x55, 0x69),
        )
    } else {
        (
            BTN_SLATE.gamma_multiply(0.55),
            Color32::from_rgba_unmultiplied(0xE8, 0xEE, 0xFC, 110),
            BORDER_SUBTLE,
        )
    };
    ui.add_enabled(
        enabled,
        Button::new(RichText::new(text).color(fg))
            .fill(bg)
            .stroke(Stroke::new(1.0, stroke_col))
            .corner_radius(CornerRadius::same(8))
            .min_size(Vec2::new(0.0, 30.0)),
    )
}
