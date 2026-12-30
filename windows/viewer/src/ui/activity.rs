//! What is going on in the background: saving copies of the selection to a folder, and adding
//! files from this PC to the backup.

use super::style;
use crate::{
    app::{App, Screen},
    upload::{Progress, Step},
    util,
};
use eframe::egui::{self, Align2, RichText, vec2};
use std::sync::atomic::Ordering;

/// Draws the progress card while something runs, and the note about how the last batch went.
pub fn draw(app: &mut App, ctx: &egui::Context) {
    saving_card(app, ctx);
    save_report(app, ctx);
    drop_target(app, ctx);
    upload_draft(app, ctx);
    upload_card(app, ctx);
    upload_report(app, ctx);
}

fn saving_card(app: &mut App, ctx: &egui::Context) {
    let Some(batch) = &app.saving else { return };
    let (done, total) = (batch.done, batch.total);
    let name = batch.current.clone();
    let stopping = batch.cancel.load(Ordering::Relaxed);
    let mut cancel = false;
    egui::Area::new(egui::Id::unique("cloud-gallery-saving"))
        .anchor(Align2::RIGHT_BOTTOM, vec2(-16.0, -48.0))
        .order(egui::Order::Foreground)
        .show(ctx, |ui| {
            egui::Frame::popup(ui.style()).fill(style::CARD).show(ui, |ui| {
                ui.set_width(300.0);
                let title = if stopping { "Stopping…".to_owned() } else { format!("Saving copy {} of {total}", (done + 1).min(total)) };
                ui.label(RichText::new(title).strong());
                ui.add(egui::ProgressBar::new(if total == 0 { 0.0 } else { done as f32 / total as f32 }).desired_height(8.0));
                if !name.is_empty() {
                    ui.label(RichText::new(&name).small().color(style::DIM));
                }
                ui.add_enabled_ui(!stopping, |ui| {
                    if ui.button("Cancel").on_hover_text("The file being written is deleted; finished copies stay").clicked() {
                        cancel = true;
                    }
                });
            });
        });
    if cancel {
        app.cancel_saving();
    }
}

fn save_report(app: &mut App, ctx: &egui::Context) {
    let Some(report) = &app.save_report else { return };
    let mut open = true;
    let mut show_folder = false;
    let mut close = false;
    egui::Window::new("Saved copies")
        .open(&mut open)
        .collapsible(false)
        .resizable(true)
        .anchor(Align2::CENTER_CENTER, vec2(0.0, 0.0))
        .default_width(460.0)
        .show(ctx, |ui| {
            let saved = report.saved.len();
            if saved > 0 {
                ui.colored_label(style::GOOD, format!("✓ {saved} verified cop{} saved", if saved == 1 { "y" } else { "ies" }));
                ui.label(RichText::new(report.folder.display().to_string()).small().color(style::DIM));
            }
            if report.cancelled {
                ui.label(format!("Stopped. {} more were not started.", report.skipped));
            }
            if !report.failed.is_empty() {
                ui.add_space(6.0);
                ui.colored_label(style::ERROR, format!("{} could not be saved (nothing was left behind for them):", report.failed.len()));
                egui::ScrollArea::vertical().max_height(180.0).show(ui, |ui| {
                    for (name, reason) in &report.failed {
                        ui.label(RichText::new(name).strong());
                        ui.label(RichText::new(reason).small().color(style::DIM));
                        ui.add_space(2.0);
                    }
                });
            }
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                if saved > 0 && ui.button("Open the folder").clicked() {
                    show_folder = true;
                }
                if ui.button("Close").clicked() {
                    close = true;
                }
            });
        });
    if show_folder {
        util::open_folder(&report.folder);
    }
    if close || !open {
        app.save_report = None;
    }
}

// ------------------------------------------------------------------------------------------
// Adding files from this PC to the backup

/// Accepts files dropped on the window, and shows a hint while something is dragged over it.
fn drop_target(app: &mut App, ctx: &egui::Context) {
    if !matches!(app.screen, Screen::Gallery) || app.library.is_none() {
        return;
    }
    let dropped: Vec<std::path::PathBuf> = ctx.input(|i| i.raw.dropped_files.iter().map(|f| f.path().to_path_buf()).collect());
    if !dropped.is_empty() {
        app.add_to_upload_draft(dropped);
        return;
    }
    if !ctx.input(|i| !i.raw.hovered_files.is_empty()) {
        return;
    }
    let screen = ctx.content_rect();
    let painter = ctx.layer_painter(egui::LayerId::new(egui::Order::Foreground, egui::Id::unique("cloud-gallery-drop")));
    painter.rect_filled(screen, 0.0, style::ACCENT.gamma_multiply(0.35));
    let text = match app.upload_blocker() {
        None => "Drop pictures and videos here to add them to the backup".to_owned(),
        Some(reason) => reason,
    };
    painter.text(screen.center(), Align2::CENTER_CENTER, text, egui::FontId::proportional(22.0), egui::Color32::WHITE);
}

fn kind_word(count: usize, photos: usize) -> String {
    let videos = count - photos;
    match (photos, videos) {
        (p, 0) => format!("{p} picture{}", if p == 1 { "" } else { "s" }),
        (0, v) => format!("{v} video{}", if v == 1 { "" } else { "s" }),
        (p, v) => format!("{p} picture{} and {v} video{}", if p == 1 { "" } else { "s" }, if v == 1 { "" } else { "s" }),
    }
}

/// The list of chosen files, asking for confirmation before anything is sent.
fn upload_draft(app: &mut App, ctx: &egui::Context) {
    if app.upload_draft.is_none() {
        return;
    }
    let destination = app.upload_destination();
    let blocker = app.upload_blocker();
    let mut open = true;
    let (mut start, mut cancel, mut more) = (false, false, false);
    {
        let Some(draft) = &mut app.upload_draft else { return };
        egui::Window::new("Add to the backup")
            .open(&mut open)
            .collapsible(false)
            .resizable(true)
            .anchor(Align2::CENTER_CENTER, vec2(0.0, 0.0))
            .default_width(480.0)
            .show(ctx, |ui| {
                let photos = draft.files.iter().filter(|f| f.kind == ptg_core::MediaKind::Photo).count();
                let bytes: u64 = draft.files.iter().map(|f| f.size).sum();
                if draft.files.is_empty() {
                    ui.label("Nothing here can be uploaded.");
                } else {
                    ui.label(RichText::new(format!("{} · {}", kind_word(draft.files.len(), photos), util::human_size(bytes))).strong());
                    ui.label(format!("They will be encrypted on this PC with your backup key and sent to {destination}."));
                    egui::ScrollArea::vertical().max_height(220.0).id_salt("upload-files").show(ui, |ui| {
                        for file in draft.files.iter().take(200) {
                            ui.horizontal(|ui| {
                                ui.label(RichText::new(if file.kind == ptg_core::MediaKind::Video { "🎞" } else { "🖼" }).color(style::DIM));
                                ui.label(&file.name);
                                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                                    ui.label(RichText::new(util::human_size(file.size)).small().color(style::DIM));
                                });
                            });
                        }
                        if draft.files.len() > 200 {
                            ui.label(RichText::new(format!("…and {} more", draft.files.len() - 200)).color(style::DIM));
                        }
                    });
                    ui.add_space(6.0);
                    ui.horizontal(|ui| {
                        ui.label("Album on the phone (optional):");
                        ui.add(egui::TextEdit::singleline(&mut draft.album).hint_text("none").desired_width(180.0));
                    });
                    ui.label(
                        RichText::new(
                            "The phone lists them by itself (newer app versions; an older one needs Restore → Recovery scan). Files already in the backup are skipped.",
                        )
                        .small()
                        .color(style::DIM),
                    );
                }
                if !draft.rejected.is_empty() {
                    ui.add_space(6.0);
                    egui::CollapsingHeader::new(RichText::new(format!("{} not added", draft.rejected.len())).color(egui::Color32::from_rgb(0xff, 0xc1, 0x4d))).show(ui, |ui| {
                        for (name, reason) in draft.rejected.iter().take(50) {
                            ui.label(format!("{name} {reason}"));
                        }
                    });
                }
                if let Some(reason) = &blocker {
                    ui.colored_label(style::ERROR, reason);
                }
                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    let label = match draft.files.len() {
                        1 => "Upload 1 file".to_owned(),
                        n => format!("Upload {n} files"),
                    };
                    let enabled = !draft.files.is_empty() && blocker.is_none();
                    if ui.add_enabled(enabled, egui::Button::new(RichText::new(label).strong()).fill(style::ACCENT)).clicked() {
                        start = true;
                    }
                    if ui.button("Add more…").clicked() {
                        more = true;
                    }
                    if ui.button("Cancel").clicked() {
                        cancel = true;
                    }
                });
            });
    }
    if start {
        app.start_upload();
    } else if cancel || !open {
        app.upload_draft = None;
    } else if more {
        app.pick_files_to_upload();
    }
}

fn step_text(p: &Progress) -> String {
    match p.step {
        Step::Reading => "Reading".to_owned(),
        Step::Encrypting if p.parts > 1 => format!("Encrypting part {} of {}", p.part + 1, p.parts),
        Step::Encrypting => "Encrypting".to_owned(),
        Step::Sending if p.parts > 1 => format!("Sending part {} of {}", p.part + 1, p.parts),
        Step::Sending => "Sending".to_owned(),
    }
}

fn upload_card(app: &mut App, ctx: &egui::Context) {
    let Some(batch) = &app.uploading else { return };
    let stopping = batch.cancel.load(Ordering::Relaxed);
    let progress = batch.progress.clone();
    let files = batch.files;
    let mut cancel = false;
    egui::Area::new(egui::Id::unique("cloud-gallery-uploading"))
        .anchor(Align2::RIGHT_BOTTOM, vec2(-16.0, -48.0))
        .order(egui::Order::Foreground)
        .show(ctx, |ui| {
            egui::Frame::popup(ui.style()).fill(style::CARD).show(ui, |ui| {
                ui.set_width(320.0);
                match (&progress, stopping) {
                    (_, true) => {
                        ui.label(RichText::new("Stopping…").strong());
                    }
                    (None, _) => {
                        ui.label(RichText::new(format!("Starting to upload {files} file{}", if files == 1 { "" } else { "s" })).strong());
                    }
                    (Some(p), _) => {
                        ui.label(RichText::new(format!("Uploading file {} of {}", p.file + 1, p.files)).strong());
                        ui.label(RichText::new(&p.name).small().color(style::DIM));
                        let fraction = if p.total == 0 { 0.0 } else { (p.done as f32 / p.total as f32).clamp(0.0, 1.0) };
                        ui.add(egui::ProgressBar::new(fraction).desired_height(8.0));
                        ui.label(RichText::new(format!("{} · {} of {}", step_text(p), util::human_size(p.done), util::human_size(p.total))).small().color(style::DIM));
                    }
                }
                ui.add_enabled_ui(!stopping, |ui| {
                    if ui.button("Cancel").on_hover_text("What is being sent is taken back; files already in the backup stay").clicked() {
                        cancel = true;
                    }
                });
            });
        });
    if cancel {
        app.cancel_uploading();
    }
}

fn upload_report(app: &mut App, ctx: &egui::Context) {
    let Some(report) = &app.upload_report else { return };
    let mut open = true;
    let mut close = false;
    egui::Window::new("Upload finished")
        .open(&mut open)
        .collapsible(false)
        .resizable(true)
        .anchor(Align2::CENTER_CENTER, vec2(0.0, 0.0))
        .default_width(460.0)
        .show(ctx, |ui| {
            let done = report.uploaded.len();
            if done > 0 {
                let parts: u32 = report.uploaded.iter().map(|u| u.parts).sum();
                ui.colored_label(style::GOOD, format!("✓ {done} file{} added to the backup", if done == 1 { "" } else { "s" }));
                ui.label(RichText::new(format!("{} encrypted part{} sent to {}", parts, if parts == 1 { "" } else { "s" }, report.destination)).small().color(style::DIM));
                ui.add_space(4.0);
                ui.label("The others went through and appear here now. The phone lists them by itself while its app is open (version 1.10.0 or newer); with an older app open Restore → Recovery scan there.");
            }
            if report.cancelled {
                ui.add_space(4.0);
                ui.label(format!(
                    "Stopped. {} file{} not added. What was being sent was taken back, so nothing partial is left in the backup.",
                    report.skipped,
                    if report.skipped == 1 { " was" } else { "s were" }
                ));
            }
            if !report.duplicates.is_empty() {
                ui.add_space(6.0);
                egui::CollapsingHeader::new(format!("{} already in the backup (skipped)", report.duplicates.len())).show(ui, |ui| {
                    for name in report.duplicates.iter().take(100) {
                        ui.label(name);
                    }
                });
            }
            if !report.failed.is_empty() {
                ui.add_space(6.0);
                ui.colored_label(style::ERROR, format!("{} could not be uploaded:", report.failed.len()));
                egui::ScrollArea::vertical().max_height(180.0).id_salt("upload-failures").show(ui, |ui| {
                    for (name, reason) in &report.failed {
                        ui.label(RichText::new(name).strong());
                        ui.label(RichText::new(reason).small().color(style::DIM));
                        ui.add_space(2.0);
                    }
                });
            }
            if done == 0 && report.failed.is_empty() && !report.cancelled && report.duplicates.is_empty() {
                ui.label("Nothing was uploaded.");
            }
            ui.add_space(8.0);
            if ui.button("Close").clicked() {
                close = true;
            }
        });
    if close || !open {
        app.upload_report = None;
    }
}
