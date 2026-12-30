//! Colours and spacing.

use eframe::egui::{self, Color32, CornerRadius, Stroke};

pub const BACKGROUND: Color32 = Color32::from_rgb(0x0e, 0x10, 0x14);
pub const PANEL: Color32 = Color32::from_rgb(0x15, 0x18, 0x1e);
pub const CARD: Color32 = Color32::from_rgb(0x1b, 0x1f, 0x27);
pub const ACCENT: Color32 = Color32::from_rgb(0x4f, 0x8c, 0xff);
pub const DIM: Color32 = Color32::from_rgb(0x9a, 0xa3, 0xb2);
pub const ERROR: Color32 = Color32::from_rgb(0xff, 0x6b, 0x6b);
pub const GOOD: Color32 = Color32::from_rgb(0x5f, 0xd0, 0x8b);
pub const FAVORITE: Color32 = Color32::from_rgb(0xff, 0x5c, 0x8a);

/// Adds Windows' own fonts as fallbacks: symbols and emoji (monochrome), plus scripts the bundled
/// font lacks (Indic, Korean, Chinese), so file and album names in any language display.
fn install_fonts(ctx: &egui::Context) {
    let windir = std::env::var_os("WINDIR").map(std::path::PathBuf::from).unwrap_or_else(|| "C:\\Windows".into());
    let candidates = [
        "segoeui.ttf",   // Latin, Greek, Cyrillic
        "seguisym.ttf",  // symbols and monochrome emoji
        "nirmala.ttf",   // Devanagari, Tamil, Telugu, Bengali and other Indic scripts
        "malgun.ttf",    // Korean
        "msyh.ttc",      // Chinese
        "YuGothR.ttc",   // Japanese
    ];
    let mut fonts = egui::FontDefinitions::default();
    for file in candidates {
        let Ok(bytes) = std::fs::read(windir.join("Fonts").join(file)) else { continue };
        let name = format!("windows-{file}");
        fonts.font_data.insert(name.clone(), std::sync::Arc::new(egui::FontData::from_owned(bytes)));
        for family in [egui::FontFamily::Proportional, egui::FontFamily::Monospace] {
            if let Some(list) = fonts.families.get_mut(&family) {
                list.push(name.clone());
            }
        }
    }
    ctx.set_fonts(fonts);
}

/// Installs the dark theme.
pub fn apply(ctx: &egui::Context) {
    install_fonts(ctx);
    let mut visuals = egui::Visuals::dark();
    visuals.panel_fill = BACKGROUND;
    visuals.window_fill = PANEL;
    visuals.extreme_bg_color = Color32::from_rgb(0x0a, 0x0c, 0x10);
    visuals.faint_bg_color = CARD;
    visuals.window_stroke = Stroke::new(1.0, Color32::from_rgb(0x2a, 0x30, 0x3b));
    visuals.selection.bg_fill = ACCENT.gamma_multiply(0.55);
    visuals.selection.stroke = Stroke::new(1.0, ACCENT);
    visuals.hyperlink_color = ACCENT;
    let radius = CornerRadius::same(8);
    for widget in [
        &mut visuals.widgets.noninteractive,
        &mut visuals.widgets.inactive,
        &mut visuals.widgets.hovered,
        &mut visuals.widgets.active,
        &mut visuals.widgets.open,
    ] {
        widget.corner_radius = radius;
    }
    visuals.widgets.inactive.bg_fill = Color32::from_rgb(0x24, 0x29, 0x33);
    visuals.widgets.inactive.weak_bg_fill = Color32::from_rgb(0x24, 0x29, 0x33);
    visuals.widgets.hovered.bg_fill = Color32::from_rgb(0x2f, 0x36, 0x43);
    visuals.widgets.hovered.weak_bg_fill = Color32::from_rgb(0x2f, 0x36, 0x43);
    ctx.set_visuals(visuals);
    ctx.global_style_mut(|style| {
        style.spacing.item_spacing = egui::vec2(8.0, 8.0);
        style.spacing.button_padding = egui::vec2(12.0, 6.0);
        style.spacing.interact_size.y = 30.0;
    });
}

/// A filled accent button.
pub fn primary(text: impl Into<String>) -> egui::Button<'static> {
    egui::Button::new(egui::RichText::new(text.into()).strong().color(Color32::WHITE)).fill(ACCENT).min_size(egui::vec2(120.0, 34.0))
}
