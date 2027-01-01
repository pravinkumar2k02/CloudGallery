//! The settings window.

use super::style;
use crate::{
    app::{App, PasswordForm},
    applock::PasswordTask,
    config::SourceChoice,
};
use eframe::egui::{self, RichText};

/// The program's own password: whether there is one, and the form to set, change or turn it off.
/// True when the form is to be carried out.
fn password_section(ui: &mut egui::Ui, form: &mut Option<PasswordForm>, on: bool) -> bool {
    let Some(open) = form else {
        ui.label(if on { "✔ A password is asked for when the program opens" } else { "Anyone at this PC can open the program" });
        ui.horizontal(|ui| {
            if !on && ui.button("Set a password…").clicked() {
                *form = Some(PasswordForm::new(PasswordTask::Set));
            }
            if on && ui.button("Change password…").clicked() {
                *form = Some(PasswordForm::new(PasswordTask::Change));
            }
            if on && ui.button("Turn off…").clicked() {
                *form = Some(PasswordForm::new(PasswordTask::Remove));
            }
        });
        return false;
    };
    let (mut submit, mut cancel) = (false, false);
    ui.add_enabled_ui(!open.busy, |ui| {
        egui::Grid::new("app-password").num_columns(2).spacing([12.0, 8.0]).show(ui, |ui| {
            let hide = !open.show;
            let nothing_focused = ui.memory(|m| m.focused().is_none());
            let mut first = true;
            let mut field = |ui: &mut egui::Ui, label: &str, text: &mut String| {
                ui.label(label);
                let edit = ui.add(egui::TextEdit::singleline(text).password(hide).desired_width(240.0));
                let entered = edit.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                submit |= entered;
                if std::mem::take(&mut first) && nothing_focused && !entered && text.is_empty() {
                    edit.request_focus();
                }
                ui.end_row();
            };
            if open.task != PasswordTask::Set {
                field(ui, "Current password", &mut open.current);
            }
            if open.task != PasswordTask::Remove {
                field(ui, "New password", &mut open.new);
                field(ui, "New password again", &mut open.repeat);
            }
        });
        ui.checkbox(&mut open.show, "Show what I type");
        if open.task == PasswordTask::Set {
            ui.label(
                RichText::new("This password is only for this program on this PC; it doesn't replace your backup's passphrase. If you forget it, you have to sign in to Telegram again and enter the passphrase or recovery key.")
                    .small()
                    .color(style::DIM),
            );
        }
        if let Some(error) = &open.error {
            ui.colored_label(style::ERROR, error);
        }
        ui.horizontal(|ui| {
            let label = match open.task {
                PasswordTask::Set => "Set password",
                PasswordTask::Change => "Change password",
                PasswordTask::Remove => "Turn off password",
            };
            submit |= ui.add(style::primary(label)).clicked();
            cancel = ui.button("Cancel").clicked();
            if open.busy {
                ui.spinner();
            }
        });
    });
    if cancel {
        *form = None;
    }
    submit && !cancel
}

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
    let mut remember_key = None;
    let mut lock = false;
    let mut submit_password = false;
    let has_password = app.data.lock().is_on();
    egui::Window::new("Settings").open(&mut open).collapsible(false).resizable(false).default_width(430.0).show(ctx, |ui| {
        // Scrolls where the window is too low for all of it.
        let height = (ctx.content_rect().height() - 90.0).max(200.0);
        egui::ScrollArea::vertical().max_height(height).show(ui, |ui| {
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
            ui.label(RichText::new("Security").strong());
            submit_password = password_section(ui, &mut app.password_form, has_password);
            ui.separator();
            ui.label(RichText::new("Privacy").strong());
            let mut remember = app.settings.remember_unlock;
            if ui.checkbox(&mut remember, "Keep this PC unlocked").changed() {
                remember_key = Some(remember);
            }
            ui.label(
                RichText::new(if has_password {
                    "When off, the passphrase or recovery key is asked for each time, after the password. When on, only the password is; the key is stored here, protected by the password and your Windows account."
                } else {
                    "When off, the passphrase or recovery key is asked for each time. When on, the key is stored here, protected by your Windows account."
                })
                    .small()
                    .color(style::DIM),
            );
            if ui
                .button("🔒 Lock now")
                .on_hover_text(if has_password {
                    "Closes the gallery until the password is entered"
                } else {
                    "Forgets the key and asks for the passphrase or recovery key again (also turns off Keep this PC unlocked)"
                })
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
    });
    if !open {
        app.show_settings = false;
        app.password_form = None;
    }
    if submit_password {
        app.submit_password_form();
    }
    if lock {
        app.show_settings = false;
        app.lock();
        return;
    }
    if let Some(remember) = remember_key {
        app.set_remember_unlock(remember);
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
