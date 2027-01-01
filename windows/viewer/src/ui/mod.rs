//! Drawing the window.

pub mod activity;
pub mod gallery;
pub mod settings;
pub mod setup;
pub mod style;
pub mod toolbar;
pub mod viewer;

use crate::app::{App, Screen};
use eframe::egui;

/// Draws whatever the app currently shows.
pub fn draw(app: &mut App, ui: &mut egui::Ui) {
    match app.screen {
        Screen::Gallery if app.viewer.is_some() => viewer::draw(app, ui),
        Screen::Gallery => gallery::draw(app, ui),
        Screen::AppLock(_) => {
            // Nothing else is drawn: messages and progress windows can name files.
            return setup::draw(app, ui);
        }
        _ => setup::draw(app, ui),
    }
    settings::draw(app, ui.ctx());
    activity::draw(app, ui.ctx());
    draw_toasts(app, ui.ctx());
}

fn draw_toasts(app: &App, ctx: &egui::Context) {
    for (index, toast) in app.toasts.iter().rev().take(3).enumerate() {
        egui::Area::new(egui::Id::unique(("cloud-gallery-toast", index)))
            .anchor(egui::Align2::CENTER_BOTTOM, egui::vec2(0.0, -16.0 - index as f32 * 48.0))
            .order(egui::Order::Tooltip)
            .show(ctx, |ui| {
                egui::Frame::popup(ui.style()).fill(style::CARD).show(ui, |ui| {
                    let colour = if toast.error { style::ERROR } else { style::GOOD };
                    ui.horizontal(|ui| {
                        ui.colored_label(colour, if toast.error { "!" } else { "✓" });
                        ui.label(&toast.text);
                    });
                });
            });
    }
}
