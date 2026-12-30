//! The settings window.

use super::style;
use crate::{app::App, config::SourceChoice};
use eframe::egui::{self, RichText};

pub fn draw(app: &mut App, ctx: &egui::Context) {
    if !app.show_settings {
        return;
    }
    let mut open = true;
    let mut sign_out = false;
    let mut change_source = false;
    let mut reload = false;
    let mut clear_cache = false;
    let mut retry_thumbs = false;
    let mut forget_key = false;
    let mut lock = false;
    egui::Window::new("Settings").open(&mut open).collapsible(false).resizable(false).default_width(430.0).show(ctx, |ui| {
        ui.label(RichText::new("Source").strong());
        match &app.settings.source {
            SourceChoice::Folder(path) => {
                ui.label(format!("Folder: {}", path.display()));
            }
            SourceChoice::Telegram => {
                ui.label(format!("Telegram: {}", app.settings.chat_title.as_deref().unwrap_or("not chosen")));
            }
            SourceChoice::None => {
                ui.label("Not chosen");
            }
        }
        ui.horizontal(|ui| {
            if ui.button("Reload the backup").on_hover_text("Reads the whole index again, which also applies edits and deletions made on the phone").clicked() {
                reload = true;
            }
            if ui.button("Choose another source…").clicked() {
                change_source = true;
            }
            if matches!(app.settings.source, SourceChoice::Telegram) && ui.button("Sign out of Telegram").clicked() {
                sign_out = true;
            }
        });
        ui.separator();
        ui.label(RichText::new("Privacy").strong());
        let mut remember = app.settings.remember_unlock;
        if ui.checkbox(&mut remember, "Keep this PC unlocked").changed() && !remember {
            forget_key = true;
        }
        ui.label(
            RichText::new("When off, the passphrase or recovery key is asked for each time. When on, the key is stored here, protected by your Windows account.")
                .small()
                .color(style::DIM),
        );
        if ui
            .button("🔒 Lock now")
            .on_hover_text("Forgets the key and asks for the passphrase or recovery key again (also turns off Keep this PC unlocked)")
            .clicked()
        {
            lock = true;
        }
        ui.horizontal(|ui| {
            if ui.button("Delete cached thumbnails").clicked() {
                clear_cache = true;
            }
            if ui.button("Retry missing thumbnails").clicked() {
                retry_thumbs = true;
            }
        });
        ui.separator();
        ui.label(RichText::new("About").strong());
        ui.label(format!("Cloud Gallery for Windows {}", env!("CARGO_PKG_VERSION")));
        ui.label(RichText::new(format!("Data folder: {}", app.data.path().display())).small().color(style::DIM));
        ui.horizontal(|ui| {
            if ui.button("Open data folder").clicked() {
                let _ = std::process::Command::new("explorer").arg(app.data.path()).spawn();
            }
            if ui.button("Check for a newer version").clicked() {
                crate::util::open_web_page("https://github.com/pravinkumar2k02/CloudGallery/releases/latest");
            }
        });
        ui.label(RichText::new("Dates and times are shown in this PC's time zone.").small().color(style::DIM));
    });
    if !open {
        app.show_settings = false;
    }
    if lock {
        app.show_settings = false;
        app.lock();
        return;
    }
    if forget_key {
        app.data.forget_vault_key();
        app.settings.remember_unlock = false;
        app.save_settings();
    }
    if retry_thumbs {
        app.retry_failed_thumbs();
        app.toast("Trying the missing thumbnails again", false);
    }
    if clear_cache {
        match app.data.clear_cache() {
            Ok(()) => {
                app.reset_thumbs();
                app.toast("Cached thumbnails deleted", false);
            }
            Err(error) => app.toast(format!("Could not delete the cache: {error}"), true),
        }
    }
    if reload {
        app.show_settings = false;
        app.begin_scan(false);
    }
    if change_source {
        app.show_settings = false;
        app.back_to_welcome();
    }
    if sign_out {
        app.show_settings = false;
        app.sign_out_telegram();
    }
}
