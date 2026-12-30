//! Full-screen viewing of one photo or video.

use super::style;
use crate::{
    app::{App, ThumbSlot},
    error::{AppError, Res},
    images,
    jobs,
    library::Item,
    util,
    video::{PlayState, VideoPlayer},
};
use eframe::egui::{self, Align2, Color32, ColorImage, FontId, Key, Rect, RichText, Sense, TextureHandle, TextureOptions, pos2, vec2};
use ptg_core::{MediaKind, object::ObjectReader};
use std::sync::Arc;

/// What the viewer is showing.
pub enum ViewState {
    /// Downloading and decrypting.
    Loading,
    /// A decoded picture.
    Picture { texture: TextureHandle, original: [u32; 2] },
    /// Cannot be displayed here; shows the thumbnail and a reason.
    Fallback(String),
    /// A playing video.
    Video(Box<VideoPlayer>),
    /// Failed.
    Failed(String),
}

/// The open item.
pub struct Viewer {
    pub index: usize,
    pub item: Arc<Item>,
    pub token: u64,
    pub state: ViewState,
    zoom: f32,
    pan: egui::Vec2,
    video_texture: Option<TextureHandle>,
}

impl App {
    /// Opens the item at `index` of the visible list.
    pub fn open_viewer(&mut self, ctx: &egui::Context, index: usize) {
        let Some(item) = self.gallery.visible.get(index).cloned() else { return };
        let (Some(source), Some(library)) = (self.source.clone(), self.library.clone()) else { return };
        let token = self.new_token();
        self.viewer = Some(Viewer {
            index,
            item: Arc::clone(&item),
            token,
            state: ViewState::Loading,
            zoom: 1.0,
            pan: egui::Vec2::ZERO,
            video_texture: None,
        });
        let vault = library.vault.clone();
        let max_side = ctx.input(|i| i.max_texture_side).clamp(2048, images::MAX_SIDE as usize) as u32;
        match item.kind() {
            MediaKind::Photo => self.jobs.blocking(move |j| jobs::load_picture(j, &source, &item, &vault, token, max_side)),
            MediaKind::Video => self.jobs.blocking(move |j| jobs::load_video(j, &source, &item, &vault, token)),
        }
    }

    /// Steps to the previous or next item.
    pub fn step_viewer(&mut self, ctx: &egui::Context, delta: isize) {
        let Some(viewer) = &self.viewer else { return };
        let target = viewer.index as isize + delta;
        if target >= 0 && (target as usize) < self.gallery.visible.len() {
            self.open_viewer(ctx, target as usize);
        }
    }

    pub fn close_viewer(&mut self) {
        if let Some(viewer) = self.viewer.take() {
            self.gallery.reveal = Some(viewer.index);
        }
    }

    pub(crate) fn on_picture(&mut self, ctx: &egui::Context, token: u64, result: Res<(ColorImage, [u32; 2])>) {
        let Some(viewer) = self.viewer.as_mut().filter(|v| v.token == token) else { return };
        viewer.state = match result {
            Ok((image, original)) => ViewState::Picture {
                texture: ctx.load_texture(format!("full-{}", viewer.item.id), image, TextureOptions::LINEAR),
                original,
            },
            Err(AppError::Image(_)) => ViewState::Fallback(
                "This picture format (for example HEIC) cannot be shown here. Save a copy to open it with another program.".into(),
            ),
            Err(error) => ViewState::Failed(error.to_string()),
        };
    }

    pub(crate) fn on_video_ready(&mut self, ctx: &egui::Context, token: u64, reader: Res<Arc<ObjectReader>>) {
        let Some(viewer) = self.viewer.as_mut().filter(|v| v.token == token) else { return };
        viewer.state = match reader {
            Ok(reader) => match VideoPlayer::new(reader, viewer.item.name(), ctx) {
                Ok(player) => ViewState::Video(Box::new(player)),
                Err(error) => ViewState::Failed(error),
            },
            Err(error) => ViewState::Failed(error.to_string()),
        };
    }

    /// Pulls new video frames into a texture and keeps the window refreshing while playing.
    pub(crate) fn update_video(&mut self, ctx: &egui::Context) {
        let Some(viewer) = self.viewer.as_mut() else { return };
        let ViewState::Video(player) = &mut viewer.state else { return };
        if let Some(frame) = player.poll_frame() {
            match &mut viewer.video_texture {
                Some(texture) if texture.resolution() == frame.resolution() => texture.set(frame, TextureOptions::LINEAR),
                slot => *slot = Some(ctx.load_texture("video-frame", frame, TextureOptions::LINEAR)),
            }
        }
        match player.state() {
            PlayState::Playing | PlayState::Loading => ctx.request_repaint_after(std::time::Duration::from_millis(15)),
            _ => {}
        }
    }

    fn save_current_copy(&mut self) {
        let (Some(viewer), Some(source), Some(library)) = (&self.viewer, self.source.clone(), self.library.clone()) else { return };
        let item = Arc::clone(&viewer.item);
        let default_name = util::safe_file_name(item.name());
        let Some(target) = rfd::FileDialog::new().set_title("Save a decrypted copy").set_file_name(default_name).save_file() else {
            return;
        };
        self.toast("Saving and verifying…", false);
        let vault = library.vault.clone();
        self.jobs.blocking(move |j| jobs::save_copy(j, &source, &item, &vault, target));
    }
}

enum Action {
    Close,
    Step(isize),
    Save,
    ToggleInfo,
}

pub fn draw(app: &mut App, ui: &mut egui::Ui) {
    let ctx = ui.ctx().clone();
    let mut action = None;
    let typing = ctx.egui_wants_keyboard_input();
    if !typing {
        ctx.input(|i| {
            if i.key_pressed(Key::Escape) {
                action = Some(Action::Close);
            } else if i.key_pressed(Key::ArrowLeft) {
                action = Some(Action::Step(-1));
            } else if i.key_pressed(Key::ArrowRight) {
                action = Some(Action::Step(1));
            } else if i.key_pressed(Key::I) {
                action = Some(Action::ToggleInfo);
            }
        });
    }
    let Some(viewer) = app.viewer.as_ref() else { return };
    let (index, total) = (viewer.index, app.gallery.visible.len());
    let item = Arc::clone(&viewer.item);

    egui::Panel::top("viewer-top").frame(egui::Frame::new().fill(style::PANEL).inner_margin(egui::Margin::symmetric(12, 8))).show(ui, |ui| {
        ui.horizontal(|ui| {
            if ui.button("← Back").on_hover_text("Esc").clicked() {
                action = Some(Action::Close);
            }
            ui.label(RichText::new(item.name()).strong());
            ui.label(RichText::new(util::full_date(item.taken_ms())).color(style::DIM));
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui.button("Save copy…").on_hover_text("Decrypt this file, verify it, and save it").clicked() {
                    action = Some(Action::Save);
                }
                if ui.selectable_label(app.info_open, "ℹ Info").on_hover_text("I").clicked() {
                    action = Some(Action::ToggleInfo);
                }
                ui.add_enabled_ui(index + 1 < total, |ui| {
                    if ui.button("▶").on_hover_text("Next (→)").clicked() {
                        action = Some(Action::Step(1));
                    }
                });
                ui.label(RichText::new(format!("{} / {}", index + 1, total)).color(style::DIM));
                ui.add_enabled_ui(index > 0, |ui| {
                    if ui.button("◀").on_hover_text("Previous (←)").clicked() {
                        action = Some(Action::Step(-1));
                    }
                });
            });
        });
    });

    if app.info_open {
        egui::Panel::right("viewer-info")
            .frame(egui::Frame::new().fill(style::PANEL).inner_margin(14))
            .default_size(290.0)
            .show(ui, |ui| info_panel(app, ui, &item));
    }

    // Video controls sit in their own bar.
    if let Some(viewer) = app.viewer.as_mut()
        && let ViewState::Video(player) = &mut viewer.state
    {
        egui::Panel::bottom("viewer-controls").frame(egui::Frame::new().fill(style::PANEL).inner_margin(egui::Margin::symmetric(14, 8))).show(ui, |ui| {
            video_controls(ui, player);
        });
    }

    let thumb = app.thumbs.get(&item.id).and_then(|slot| match slot {
        ThumbSlot::Ready { texture, .. } => Some(texture.clone()),
        _ => None,
    });
    egui::CentralPanel::default().frame(egui::Frame::new().fill(Color32::from_rgb(0x07, 0x08, 0x0a))).show(ui, |ui| {
        if let Some(viewer) = app.viewer.as_mut() {
            media_area(ui, viewer, thumb.as_ref(), &mut action);
        }
    });

    match action {
        Some(Action::Close) => app.close_viewer(),
        Some(Action::Step(delta)) => app.step_viewer(&ctx, delta),
        Some(Action::Save) => app.save_current_copy(),
        Some(Action::ToggleInfo) => app.info_open = !app.info_open,
        None => {}
    }
}

fn fit_in(avail: Rect, size: egui::Vec2, max_scale: f32) -> f32 {
    (avail.width() / size.x).min(avail.height() / size.y).min(max_scale)
}

fn media_area(ui: &mut egui::Ui, viewer: &mut Viewer, thumb: Option<&TextureHandle>, action: &mut Option<Action>) {
    let avail = ui.available_rect_before_wrap();
    let message = |ui: &mut egui::Ui, text: &str, colour: Color32| {
        ui.painter().text(avail.center() + vec2(0.0, 70.0), Align2::CENTER_CENTER, text, FontId::proportional(15.0), colour);
    };
    match &mut viewer.state {
        ViewState::Loading => {
            if let Some(texture) = thumb {
                paint_fitted(ui, avail, texture, 0.55);
            }
            ui.put(Rect::from_center_size(avail.center(), vec2(40.0, 40.0)), egui::Spinner::new().size(36.0));
            message(ui, "Downloading and decrypting…", style::DIM);
        }
        ViewState::Picture { texture, .. } => {
            let size = texture.resolution_vec2();
            let response = ui.allocate_rect(avail, Sense::click_and_drag());
            let fit = fit_in(avail, size, 2.0);
            let old_scale = fit * viewer.zoom;
            if response.hovered() {
                let scroll = ui.input(|i| i.smooth_scroll_delta.y);
                if scroll != 0.0 {
                    let new_zoom = (viewer.zoom * (scroll * 0.0025).exp()).clamp(0.25, 24.0);
                    if let Some(pointer) = response.hover_pos() {
                        let centre = avail.center() + viewer.pan;
                        let relative = (pointer - centre) / old_scale;
                        let new_centre = pointer - relative * (fit * new_zoom);
                        viewer.pan = new_centre - avail.center();
                    }
                    viewer.zoom = new_zoom;
                }
            }
            if response.dragged() {
                viewer.pan += response.drag_delta();
            }
            if response.double_clicked() {
                if (viewer.zoom - 1.0).abs() < 0.01 {
                    viewer.zoom = (1.0 / fit).clamp(1.0, 24.0);
                } else {
                    viewer.zoom = 1.0;
                }
                viewer.pan = egui::Vec2::ZERO;
            }
            ui.input(|i| {
                if i.key_pressed(Key::Num0) || i.key_pressed(Key::F) {
                    viewer.zoom = 1.0;
                    viewer.pan = egui::Vec2::ZERO;
                }
                if i.key_pressed(Key::Plus) || i.key_pressed(Key::Equals) {
                    viewer.zoom = (viewer.zoom * 1.25).min(24.0);
                }
                if i.key_pressed(Key::Minus) {
                    viewer.zoom = (viewer.zoom / 1.25).max(0.25);
                }
            });
            if viewer.zoom <= 1.0 {
                viewer.pan = egui::Vec2::ZERO;
            }
            let scale = fit * viewer.zoom;
            let rect = Rect::from_center_size(avail.center() + viewer.pan, size * scale);
            ui.painter_at(avail).image(texture.id(), rect, Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)), Color32::WHITE);
            ui.painter().text(
                avail.right_bottom() + vec2(-12.0, -10.0),
                Align2::RIGHT_BOTTOM,
                format!("{:.0}%", scale * 100.0),
                FontId::proportional(12.0),
                Color32::from_white_alpha(120),
            );
        }
        ViewState::Fallback(reason) => {
            if let Some(texture) = thumb {
                paint_fitted(ui, avail, texture, 0.9);
            }
            message(ui, reason, Color32::from_rgb(0xe8, 0xc5, 0x7a));
            ui.put(Rect::from_center_size(avail.center() + vec2(0.0, 110.0), vec2(160.0, 32.0)), egui::Button::new("Save copy…"))
                .clicked()
                .then(|| *action = Some(Action::Save));
        }
        ViewState::Failed(reason) => {
            if let Some(texture) = thumb {
                paint_fitted(ui, avail, texture, 0.35);
            }
            message(ui, reason, style::ERROR);
            ui.put(Rect::from_center_size(avail.center() + vec2(0.0, 110.0), vec2(160.0, 32.0)), egui::Button::new("Save copy…"))
                .clicked()
                .then(|| *action = Some(Action::Save));
        }
        ViewState::Video(player) => {
            let response = ui.allocate_rect(avail, Sense::click());
            match (&viewer.video_texture, player.state()) {
                (Some(texture), _) => paint_fitted(ui, avail, texture, 1.0),
                (None, PlayState::Failed(reason)) => {
                    if let Some(texture) = thumb {
                        paint_fitted(ui, avail, texture, 0.35);
                    }
                    message(ui, &reason, style::ERROR);
                    ui.put(Rect::from_center_size(avail.center() + vec2(0.0, 110.0), vec2(160.0, 32.0)), egui::Button::new("Save copy…"))
                        .clicked()
                        .then(|| *action = Some(Action::Save));
                }
                (None, _) => {
                    if let Some(texture) = thumb {
                        paint_fitted(ui, avail, texture, 0.55);
                    }
                    ui.put(Rect::from_center_size(avail.center(), vec2(40.0, 40.0)), egui::Spinner::new().size(36.0));
                }
            }
            if response.clicked() {
                match player.state() {
                    PlayState::Playing => player.pause(),
                    PlayState::Ended => {
                        player.seek(0.0);
                        player.play();
                    }
                    _ => player.play(),
                }
            }
            if ui.input(|i| i.key_pressed(Key::Space)) {
                match player.state() {
                    PlayState::Playing => player.pause(),
                    _ => player.play(),
                }
            }
        }
    }
}

fn paint_fitted(ui: &egui::Ui, avail: Rect, texture: &TextureHandle, opacity: f32) {
    let size = texture.resolution_vec2();
    let scale = fit_in(avail, size, f32::MAX);
    let rect = Rect::from_center_size(avail.center(), size * scale);
    ui.painter_at(avail).image(
        texture.id(),
        rect,
        Rect::from_min_max(pos2(0.0, 0.0), pos2(1.0, 1.0)),
        Color32::from_white_alpha((opacity * 255.0) as u8),
    );
}

fn video_controls(ui: &mut egui::Ui, player: &mut VideoPlayer) {
    ui.horizontal(|ui| {
        let state = player.state();
        let playing = state == PlayState::Playing;
        if ui.button(if playing { "⏸" } else { "▶" }).on_hover_text("Space").clicked() {
            if state == PlayState::Ended {
                player.seek(0.0);
            }
            if playing { player.pause() } else { player.play() }
        }
        let duration = player.duration().max(0.001);
        let mut position = player.position().min(duration);
        ui.label(util::clock(position));
        let slider = ui.add(egui::Slider::new(&mut position, 0.0..=duration).show_value(false).trailing_fill(true));
        if slider.drag_stopped() || (slider.changed() && !slider.dragged()) {
            player.seek(position);
        }
        ui.label(util::clock(duration));
        ui.separator();
        ui.label("🔊");
        let mut volume = player.volume();
        if ui.add(egui::Slider::new(&mut volume, 0.0..=1.0).show_value(false)).changed() {
            player.set_volume(volume);
        }
    });
}

fn info_panel(app: &App, ui: &mut egui::Ui, item: &Item) {
    let meta = &item.object.metadata;
    let row = |ui: &mut egui::Ui, label: &str, value: String| {
        if !value.is_empty() {
            ui.label(RichText::new(label).small().color(style::DIM));
            ui.label(value);
            ui.add_space(4.0);
        }
    };
    egui::ScrollArea::vertical().show(ui, |ui| {
        ui.label(RichText::new("Details").size(17.0).strong());
        ui.add_space(6.0);
        row(ui, "Name", meta.display_name.clone());
        row(ui, "Taken", if item.taken_ms() > 0 { util::full_date(item.taken_ms()) } else { String::new() });
        if item.object.created_at_ms > 0 {
            row(ui, "Backed up", util::full_date(item.object.created_at_ms));
        }
        if meta.date_modified_ms > 0 {
            row(ui, "Modified", util::full_date(meta.date_modified_ms));
        }
        row(ui, "Type", meta.mime_type.clone());
        row(ui, "Size", util::human_size(item.object.plaintext_size));
        let original = app.viewer.as_ref().and_then(|v| match &v.state {
            ViewState::Picture { original, .. } => Some(*original),
            _ => None,
        });
        match original {
            Some([w, h]) => row(ui, "Dimensions", format!("{w} × {h}")),
            None if meta.width > 0 && meta.height > 0 => row(ui, "Dimensions", format!("{} × {}", meta.width, meta.height)),
            None => {}
        }
        if meta.duration_ms > 0 {
            row(ui, "Duration", util::clock(meta.duration_ms as f64 / 1000.0));
        }
        row(ui, "Album", meta.album_name.clone());
        row(ui, "Folder on phone", meta.relative_path.clone());
        if meta.favorite {
            row(ui, "Favourite", "Yes".into());
        }
        ui.separator();
        ui.label(RichText::new("Backup").small().color(style::DIM));
        ui.label(format!("{} encrypted part(s), {} KiB blocks", item.parts.len(), item.object.chunk_size / 1024));
        ui.label(if item.listed { "Listed in the catalog" } else { "Newer than the catalog (found from its header)" });
        ui.label(RichText::new(format!("ID {}", &item.id[..8])).small().color(style::DIM));
        ui.add_space(6.0);
        ui.label(
            RichText::new("Every block is checked while it is read. “Save copy…” checks the whole file against the fingerprint the phone recorded.")
                .small()
                .color(style::DIM),
        );
    });
}
