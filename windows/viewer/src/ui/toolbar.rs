//! The buttons and controls in the gallery's top bar.
//!
//! Every button reacts to the pointer (it lights up when hovered, darkens while pressed, shows a
//! hand cursor and a tooltip), has a text label when there is room for one, and can show state:
//! Select shows how many are selected, Upload shows how far the upload is.

use super::{gallery::Action, style};
use crate::{app::App, upload::Progress};
use eframe::egui::{
    self, Color32, CursorIcon, FontId, Key, Modifiers, Response, RichText, Sense, Stroke, StrokeKind, Ui, style::HandleShape, vec2,
};
use std::time::{Duration, Instant};

/// Smallest and largest thumbnail edge, in points.
pub const MIN_THUMB: f32 = 90.0;
pub const MAX_THUMB: f32 = 320.0;
/// The size the thumbnails start with (and double-clicking the slider returns to).
pub const DEFAULT_THUMB: f32 = 150.0;
/// The sizes the − and + buttons step through.
const THUMB_STEPS: [f32; 9] = [90.0, 110.0, 130.0, 150.0, 180.0, 210.0, 250.0, 290.0, 320.0];
/// How long a changed thumbnail size is kept in memory before it is written to the settings file.
pub const SAVE_AFTER: Duration = Duration::from_millis(700);

/// The next bigger step after `size`.
pub fn bigger(size: f32) -> f32 {
    THUMB_STEPS.iter().copied().find(|step| *step > size + 0.5).unwrap_or(MAX_THUMB)
}

/// The next smaller step before `size`.
pub fn smaller(size: f32) -> f32 {
    THUMB_STEPS.iter().rev().copied().find(|step| *step < size - 0.5).unwrap_or(MIN_THUMB)
}

/// `size` scaled by a zoom gesture's factor (Ctrl + mouse wheel, pinch), kept within the limits.
pub fn zoomed(size: f32, factor: f32) -> f32 {
    if !factor.is_finite() || factor <= 0.0 {
        return size.clamp(MIN_THUMB, MAX_THUMB);
    }
    (size * factor).clamp(MIN_THUMB, MAX_THUMB)
}

/// How far an upload has come, from 0 to 1, counting the files done and the part of the current one.
pub fn upload_fraction(progress: &Progress) -> f32 {
    if progress.files == 0 {
        return 0.0;
    }
    let current = if progress.total == 0 { 0.0 } else { (progress.done as f32 / progress.total as f32).clamp(0.0, 1.0) };
    ((progress.file as f32 + current) / progress.files as f32).clamp(0.0, 1.0)
}

/// What the Upload button says while uploading, e.g. `2 of 5 · 43%`.
pub fn upload_label(progress: Option<&Progress>, files: usize) -> String {
    match progress {
        None => format!("Starting · {files}"),
        Some(p) => format!("{} of {} · {}%", p.file + 1, p.files, (upload_fraction(p) * 100.0).floor() as u32),
    }
}

/// How a toolbar button looks.
#[derive(Default)]
pub struct Look {
    /// Switched on (select mode, an open filter): drawn in the accent colour.
    pub active: bool,
    /// Cannot be used right now.
    pub disabled: bool,
    /// Draws the left part of the button in the accent colour, up to this fraction (a progress bar).
    pub progress: Option<f32>,
    /// Shown after the label: a small ▾ for buttons that open a menu.
    pub menu: bool,
}

/// A toolbar button: an icon and, when `label` is not empty, text beside it.
pub fn tool_button(ui: &mut Ui, icon: &str, label: &str, look: &Look) -> Response {
    let mut text = icon.to_owned();
    if !label.is_empty() {
        text.push_str("  ");
        text.push_str(label);
    }
    if look.menu {
        text.push_str(" ▾");
    }
    let enabled = !look.disabled;
    // A button that shows progress is switched off but must stay readable.
    let colour = if !enabled && look.progress.is_none() {
        style::DIM.gamma_multiply(0.5)
    } else if look.active || look.progress.is_some() {
        Color32::WHITE
    } else {
        Color32::from_rgb(0xe3, 0xe7, 0xee)
    };
    let galley = ui.painter().layout_no_wrap(text.clone(), FontId::proportional(14.5), colour);
    let size = vec2((galley.size().x + 22.0).max(32.0), 30.0);
    let (rect, response) = ui.allocate_exact_size(size, if enabled { Sense::click() } else { Sense::hover() });
    response.widget_info(|| egui::WidgetInfo::labeled(egui::Role::Button, enabled, &text));
    let response = if enabled { response.on_hover_cursor(CursorIcon::PointingHand) } else { response };
    if ui.is_rect_visible(rect) {
        let hover = ui.ctx().animate_bool_with_time(response.id, enabled && response.hovered(), 0.12);
        let pressed = enabled && response.is_pointer_button_down_on();
        let rest = if look.active { style::ACCENT.gamma_multiply(0.7) } else { Color32::from_rgb(0x1f, 0x24, 0x2d) };
        let lit = if look.active { style::ACCENT.gamma_multiply(0.9) } else { Color32::from_rgb(0x2b, 0x32, 0x3f) };
        let mut fill = rest.lerp_to_gamma(lit, hover);
        if pressed {
            fill = fill.gamma_multiply(0.75);
        }
        let outline = Color32::from_rgb(0x2a, 0x30, 0x3b).lerp_to_gamma(style::ACCENT, hover);
        let painter = ui.painter();
        painter.rect_filled(rect, 8.0, fill);
        if let Some(done) = look.progress {
            let bar = egui::Rect::from_min_size(rect.min, vec2(rect.width() * done.clamp(0.0, 1.0), rect.height()));
            painter.with_clip_rect(bar).rect_filled(rect, 8.0, style::ACCENT.gamma_multiply(0.85));
        }
        painter.rect_stroke(rect, 8.0, Stroke::new(1.0, outline), StrokeKind::Inside);
        let at = rect.center() - galley.size() / 2.0;
        painter.galley(at, galley, colour);
        if response.has_focus() {
            painter.rect_stroke(rect.expand(2.0), 9.0, Stroke::new(2.0, style::ACCENT), StrokeKind::Outside);
        }
    }
    response
}

/// Gives a button its tooltip: `enabled_text` normally, `why_not` while it is disabled.
fn tip(response: Response, look: &Look, enabled_text: &str, why_not: Option<&str>) -> Response {
    if look.disabled { response.on_disabled_hover_text(why_not.unwrap_or(enabled_text)) } else { response.on_hover_text(enabled_text) }
}

/// Upload (a menu), Select and Refresh. `labels`: put words beside the icons.
pub(super) fn primary(app: &mut App, ui: &mut Ui, action: &mut Option<Action>, labels: bool) {
    ui.spacing_mut().item_spacing.x = 6.0;
    // ---- Upload
    let blocker = app.upload_blocker();
    let busy = app.uploading.is_some();
    let (label, progress) = match &app.uploading {
        Some(batch) => (upload_label(batch.progress.as_ref(), batch.files), Some(batch.progress.as_ref().map_or(0.0, upload_fraction))),
        None => ("Upload".to_owned(), None),
    };
    let look = Look { disabled: blocker.is_some(), progress, menu: !busy && labels, ..Look::default() };
    let shown = if busy || labels { label.as_str() } else { "" };
    let upload = tool_button(ui, "⬆", shown, &look);
    let upload = tip(
        upload,
        &look,
        "Add pictures and videos from this PC to the backup (Ctrl+U). You can also drop them on the window.",
        blocker.as_deref(),
    );
    if !look.disabled {
        egui::Popup::menu(&upload).show(|ui| {
            ui.set_min_width(210.0);
            if ui.button("Pictures and videos…").clicked() {
                *action = Some(Action::UploadFiles);
            }
            if ui.button("A whole folder…").on_hover_text("Everything in it that is a picture or a video, including its sub-folders").clicked() {
                *action = Some(Action::UploadFolder);
            }
            ui.separator();
            ui.label(RichText::new("Or drop files or folders\nonto this window").small().color(style::DIM));
        });
    }
    // ---- Select
    let selected = app.gallery.selected.len();
    let selecting = app.gallery.select_mode || selected > 0;
    let label = match (labels, selected) {
        (true, 0) => "Select".to_owned(),
        (true, n) => format!("Select · {n}"),
        (false, 0) => String::new(),
        (false, n) => n.to_string(),
    };
    let look = Look { active: selecting, ..Look::default() };
    let button = tool_button(ui, "☑", &label, &look);
    let hint = if selecting {
        "Click to stop selecting (Esc). Ctrl+A selects everything shown."
    } else {
        "Select pictures to save them together. Ctrl-click and Shift-click also select; Ctrl+A selects everything shown."
    };
    if tip(button, &look, hint, None).clicked() {
        if selecting {
            app.gallery.clear_selection();
        } else {
            app.gallery.select_mode = true;
        }
    }
    // ---- Refresh
    let refresh = tool_button(ui, "⟳", if labels { "Refresh" } else { "" }, &Look::default());
    if refresh.on_hover_text("Check for new uploads now (they are also checked every 20 seconds). F5").clicked() {
        *action = Some(Action::Refresh);
    }
}

/// Sort order, thumbnail size and Settings, laid out right to left (Settings is the rightmost).
pub(super) fn view(app: &mut App, ui: &mut Ui, action: &mut Option<Action>, labels: bool) {
    ui.spacing_mut().item_spacing.x = 6.0;
    let settings = tool_button(ui, "⚙", if labels { "Settings" } else { "" }, &Look { active: app.show_settings, ..Look::default() });
    if settings.on_hover_text("Settings (Ctrl+,)").clicked() {
        *action = Some(Action::Settings);
    }
    thumbnail_size(app, ui);
    let (icon, text, hint) = if app.settings.oldest_first {
        ("↑", "Oldest first", "Showing the oldest first. Click to show the newest first.")
    } else {
        ("↓", "Newest first", "Showing the newest first. Click to show the oldest first.")
    };
    if tool_button(ui, icon, if labels { text } else { "" }, &Look::default()).on_hover_text(hint).clicked() {
        app.settings.oldest_first = !app.settings.oldest_first;
        app.save_settings();
    }
}

/// `−  slider  +`: smaller and bigger thumbnails. Double-click the slider to go back to the usual size.
fn thumbnail_size(app: &mut App, ui: &mut Ui) {
    // Right to left, so the + comes first.
    let size = app.settings.thumb_size;
    let columns = app.gallery.columns();
    let tooltip = format!("Thumbnail size {} ({} per row)\nCtrl + mouse wheel over the pictures zooms too. Double-click to reset.", size.round(), columns);
    let mut changed = None;
    let plus = tool_button(ui, "+", "", &Look { disabled: size >= MAX_THUMB - 0.5, ..Look::default() });
    if plus.on_hover_text("Bigger thumbnails").clicked() {
        changed = Some(bigger(size));
    }
    let mut value = size;
    // A small round handle on a thin rail: the handle's size follows the height the slider is given.
    let spacing = ui.spacing_mut();
    let usual_height = std::mem::replace(&mut spacing.interact_size.y, 16.0);
    spacing.slider_width = 70.0;
    spacing.slider_rail_height = 4.0;
    let slider = ui.add(
        egui::Slider::new(&mut value, MIN_THUMB..=MAX_THUMB).show_value(false).handle_shape(HandleShape::Circle).trailing_fill(true),
    );
    ui.spacing_mut().interact_size.y = usual_height;
    let slider = slider.on_hover_cursor(CursorIcon::PointingHand).on_hover_text(tooltip);
    if slider.double_clicked() {
        changed = Some(DEFAULT_THUMB);
    } else if slider.changed() {
        changed = Some(value);
    }
    let minus = tool_button(ui, "−", "", &Look { disabled: size <= MIN_THUMB + 0.5, ..Look::default() });
    if minus.on_hover_text("Smaller thumbnails").clicked() {
        changed = Some(smaller(size));
    }
    if let Some(new_size) = changed {
        app.set_thumb_size(new_size);
    }
}

/// Keyboard shortcuts for the toolbar; none of them while typing in the search box.
pub(super) fn shortcuts(ui: &mut Ui, action: &mut Option<Action>) {
    if ui.ctx().egui_wants_keyboard_input() {
        return;
    }
    let (settings, upload, refresh) = ui.input_mut(|i| {
        (i.consume_key(Modifiers::COMMAND, Key::Comma), i.consume_key(Modifiers::COMMAND, Key::U), i.consume_key(Modifiers::NONE, Key::F5))
    });
    if settings {
        *action = Some(Action::Settings);
    } else if upload {
        *action = Some(Action::UploadFiles);
    } else if refresh {
        *action = Some(Action::Refresh);
    }
}

/// When the thumbnail size last changed and has not been written to the settings file yet.
#[derive(Default)]
pub struct SizeSaver {
    changed: Option<Instant>,
}

impl SizeSaver {
    /// Notes that the size changed just now.
    pub fn touch(&mut self) {
        self.changed = Some(Instant::now());
    }

    /// True once the size has stayed the same for [`SAVE_AFTER`] (once per change).
    /// Returns the time still to wait otherwise, so the caller can ask for a repaint then.
    pub fn due(&mut self) -> Result<bool, Duration> {
        match self.changed {
            None => Ok(false),
            Some(at) if at.elapsed() >= SAVE_AFTER => {
                self.changed = None;
                Ok(true)
            }
            Some(at) => Err(SAVE_AFTER.saturating_sub(at.elapsed())),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::upload::Step;

    fn progress(file: usize, files: usize, done: u64, total: u64) -> Progress {
        Progress { file, files, name: "a.jpg".into(), step: Step::Sending, part: 0, parts: 1, done, total }
    }

    #[test]
    fn steps_walk_through_the_sizes_and_stop_at_the_ends() {
        assert_eq!(bigger(150.0), 180.0);
        assert_eq!(smaller(150.0), 130.0);
        assert_eq!(bigger(MAX_THUMB), MAX_THUMB);
        assert_eq!(smaller(MIN_THUMB), MIN_THUMB);
        // A size between two steps moves to the next step in that direction.
        assert_eq!(bigger(163.0), 180.0);
        assert_eq!(smaller(163.0), 150.0);
        // Walking all the way up and down visits every step once.
        let mut size = MIN_THUMB;
        let mut seen = vec![size];
        while bigger(size) > size {
            size = bigger(size);
            seen.push(size);
        }
        assert_eq!(seen, THUMB_STEPS.to_vec());
        assert!(THUMB_STEPS.contains(&DEFAULT_THUMB));
    }

    #[test]
    fn zooming_scales_and_clamps() {
        assert_eq!(zoomed(150.0, 1.2), 180.0);
        assert_eq!(zoomed(150.0, 100.0), MAX_THUMB);
        assert_eq!(zoomed(150.0, 0.01), MIN_THUMB);
        assert_eq!(zoomed(150.0, f32::NAN), 150.0);
        assert_eq!(zoomed(150.0, -2.0), 150.0);
        assert_eq!(zoomed(1000.0, f32::INFINITY), MAX_THUMB);
    }

    #[test]
    fn upload_progress_counts_finished_files_and_the_part_of_the_current_one() {
        assert_eq!(upload_fraction(&progress(0, 4, 0, 100)), 0.0);
        assert!((upload_fraction(&progress(1, 4, 50, 100)) - 0.375).abs() < 1e-6);
        assert_eq!(upload_fraction(&progress(3, 4, 100, 100)), 1.0);
        assert_eq!(upload_fraction(&progress(0, 0, 0, 0)), 0.0);
        // A step with no bytes yet does not divide by zero.
        assert_eq!(upload_fraction(&progress(2, 4, 0, 0)), 0.5);
    }

    #[test]
    fn upload_label_says_which_file_and_how_far() {
        assert_eq!(upload_label(None, 5), "Starting · 5");
        assert_eq!(upload_label(Some(&progress(1, 5, 43, 100)), 5), "2 of 5 · 28%");
        assert_eq!(upload_label(Some(&progress(4, 5, 100, 100)), 5), "5 of 5 · 100%");
    }

    #[test]
    fn the_size_is_saved_once_it_stops_changing() {
        let mut saver = SizeSaver::default();
        assert_eq!(saver.due(), Ok(false));
        saver.touch();
        assert!(matches!(saver.due(), Err(wait) if wait <= SAVE_AFTER));
        saver.changed = Some(Instant::now() - SAVE_AFTER - Duration::from_millis(1));
        assert_eq!(saver.due(), Ok(true));
        assert_eq!(saver.due(), Ok(false));
    }
}
