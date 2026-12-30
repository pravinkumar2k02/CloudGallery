//! The thumbnail grid.

use super::{style, toolbar};
use crate::{
    app::{App, ThumbSlot},
    library::{Item, Library},
    util,
};
use eframe::egui::{self, Align2, Color32, FontId, Rect, RichText, Sense, Stroke, pos2, vec2};
use ptg_core::MediaKind;
use std::{
    collections::HashSet,
    sync::Arc,
    time::{Duration, Instant},
};

const GAP: f32 = 6.0;
const HEADER_HEIGHT: f32 = 44.0;
/// The strip at the right edge that holds the fast-scroll handle.
const TRACK_WIDTH: f32 = 22.0;
/// Height of the fast-scroll handle.
const HANDLE_HEIGHT: f32 = 44.0;
/// How long the month bubble stays after the scrolling stops.
const BUBBLE_LINGER: Duration = Duration::from_millis(1400);

/// Which items are shown.
#[derive(Clone, Debug, Default, PartialEq)]
pub enum Filter {
    #[default]
    All,
    Photos,
    Videos,
    Favorites,
    /// An album, by id.
    Album(String),
    /// A named person.
    Person(String),
}

enum Row {
    Header { y: f32, label: String },
    Cells { y: f32, start: usize, end: usize },
}

/// Grid state.
#[derive(Default)]
pub struct Gallery {
    pub filter: Filter,
    pub search: String,
    /// What the grid shows, in order; the viewer steps through this list.
    pub visible: Vec<Arc<Item>>,
    built_for: Option<(Filter, String, bool, usize)>,
    rows: Vec<Row>,
    rows_for: Option<(usize, u32, u32)>,
    total_height: f32,
    cell: f32,
    cols: usize,
    /// Scroll so that this index is on screen on the next frame.
    pub reveal: Option<usize>,
    /// Ids of the selected items. Always a subset of what is shown.
    pub selected: HashSet<String>,
    /// Clicking a picture selects it instead of opening it.
    pub select_mode: bool,
    /// Where a Shift-click range starts: an index into `visible`.
    anchor: Option<usize>,
    /// Top of each month's heading (in scroll offset) and its text, in order.
    headers: Vec<(f32, String)>,
    /// Scroll offset at the last frame.
    last_offset: f32,
    /// When the grid last moved, for the month bubble.
    scroll_moved: Option<Instant>,
    /// Writes a changed thumbnail size to the settings once it stops changing.
    pub size_saver: toolbar::SizeSaver,
}

impl Gallery {
    /// Recomputes the visible list when the filter, search, sort order or library changed.
    pub fn refresh(&mut self, library: &Arc<Library>, oldest_first: bool) {
        let key = (self.filter.clone(), self.search.clone(), oldest_first, Arc::as_ptr(library) as usize);
        if self.built_for.as_ref() == Some(&key) {
            return;
        }
        let members: Option<HashSet<&str>> = match &self.filter {
            Filter::Album(id) => library.albums.iter().find(|a| &a.id == id).map(|a| a.object_ids.iter().map(String::as_str).collect()),
            Filter::Person(name) => {
                library.people.iter().find(|p| &p.name == name).map(|p| p.object_ids.iter().map(String::as_str).collect())
            }
            _ => None,
        };
        let needle = self.search.trim().to_lowercase();
        let mut visible: Vec<Arc<Item>> = library
            .items
            .iter()
            .filter(|item| match &self.filter {
                Filter::All => true,
                Filter::Photos => item.kind() == MediaKind::Photo,
                Filter::Videos => item.kind() == MediaKind::Video,
                Filter::Favorites => item.object.metadata.favorite,
                Filter::Album(_) | Filter::Person(_) => members.as_ref().is_some_and(|m| m.contains(item.id.as_str())),
            })
            .filter(|item| {
                needle.is_empty()
                    || item.name().to_lowercase().contains(&needle)
                    || item.object.metadata.album_name.to_lowercase().contains(&needle)
            })
            .cloned()
            .collect();
        if oldest_first {
            visible.reverse();
        }
        self.visible = visible;
        self.built_for = Some(key);
        self.rows_for = None;
        // What is no longer shown (another filter, a search, a deletion) is no longer selected.
        let shown: HashSet<&str> = self.visible.iter().map(|i| i.id.as_str()).collect();
        self.selected.retain(|id| shown.contains(id.as_str()));
        self.anchor = None;
    }

    /// How many pictures fit in a row at the current size.
    pub fn columns(&self) -> usize {
        self.cols.max(1)
    }

    /// Whether clicking selects: select mode is on, or something is already selected.
    pub fn selecting(&self) -> bool {
        self.select_mode || !self.selected.is_empty()
    }

    /// Selects or unselects the item at `index` and makes it the start of the next Shift-click range.
    pub fn toggle(&mut self, index: usize) {
        let Some(item) = self.visible.get(index) else { return };
        if !self.selected.remove(&item.id) {
            self.selected.insert(item.id.clone());
        }
        self.anchor = Some(index);
    }

    /// Selects everything from the last clicked item to `index`.
    pub fn select_range(&mut self, index: usize) {
        let from = self.anchor.unwrap_or(index).min(self.visible.len().saturating_sub(1));
        let (low, high) = (from.min(index), from.max(index));
        for item in self.visible.iter().skip(low).take(high.saturating_sub(low) + 1) {
            self.selected.insert(item.id.clone());
        }
        self.anchor = Some(index);
    }

    /// Selects everything that is shown.
    pub fn select_all(&mut self) {
        self.selected = self.visible.iter().map(|i| i.id.clone()).collect();
    }

    /// Unselects everything and leaves select mode.
    pub fn clear_selection(&mut self) {
        self.selected.clear();
        self.select_mode = false;
        self.anchor = None;
    }

    /// The selected items, in the order the grid shows them.
    pub fn selected_items(&self) -> Vec<Arc<Item>> {
        self.visible.iter().filter(|i| self.selected.contains(&i.id)).cloned().collect()
    }

    /// The month heading that is at the top of the screen when scrolled to `offset`.
    fn month_at(&self, offset: f32) -> Option<&str> {
        let at = self.headers.partition_point(|(y, _)| *y <= offset + 8.0);
        self.headers.get(at.saturating_sub(1)).map(|(_, label)| label.as_str())
    }

    fn layout(&mut self, width: f32, target: f32) {
        let key = (self.visible.len(), width.to_bits(), target.to_bits());
        if self.rows_for == Some(key) {
            return;
        }
        let cols = (((width + GAP) / (target + GAP)).floor() as usize).max(1);
        let cell = (width - GAP * (cols as f32 - 1.0)) / cols as f32;
        self.rows.clear();
        self.headers.clear();
        let mut y = 0.0;
        let mut index = 0;
        let mut label = String::new();
        while index < self.visible.len() {
            let heading = util::month_heading(self.visible[index].taken_ms());
            if heading != label {
                label = heading.clone();
                self.headers.push((y, heading.clone()));
                self.rows.push(Row::Header { y, label: heading });
                y += HEADER_HEIGHT;
            }
            let mut end = index;
            while end < self.visible.len() && end - index < cols && util::month_heading(self.visible[end].taken_ms()) == label {
                end += 1;
            }
            self.rows.push(Row::Cells { y, start: index, end });
            y += cell + GAP;
            index = end;
        }
        self.total_height = y;
        self.cell = cell;
        self.cols = cols;
        self.rows_for = Some(key);
    }
}

pub(super) enum Action {
    Refresh,
    Settings,
    DeepScan,
    /// Choose pictures and videos to upload.
    UploadFiles,
    /// Choose a folder to upload.
    UploadFolder,
}

pub fn draw(app: &mut App, ui: &mut egui::Ui) {
    let Some(library) = app.library.clone() else { return };
    let oldest_first = app.settings.oldest_first;
    app.gallery.refresh(&library, oldest_first);
    let mut action = None;
    top_bar(app, ui, &library, &mut action);
    selection_bar(app, ui);
    status_bar(app, ui, &library, &mut action);
    selection_keys(app, ui);
    toolbar::shortcuts(ui, &mut action);
    match app.gallery.size_saver.due() {
        Ok(true) => app.save_settings(),
        Ok(false) => {}
        Err(wait) => ui.ctx().request_repaint_after(wait),
    }
    egui::CentralPanel::default().show(ui, |ui| grid(app, ui));
    match action {
        Some(Action::Refresh) => app.check_now(),
        Some(Action::Settings) => app.show_settings = true,
        Some(Action::DeepScan) => app.begin_scan(true),
        Some(Action::UploadFiles) => app.pick_files_to_upload(),
        Some(Action::UploadFolder) => app.pick_folder_to_upload(),
        None => {}
    }
}

fn filter_chip(ui: &mut egui::Ui, filter: &mut Filter, value: Filter, label: &str) {
    let selected = *filter == value;
    let text = RichText::new(label).color(if selected { Color32::WHITE } else { style::DIM });
    if ui.add(egui::Button::new(text).fill(if selected { style::ACCENT.gamma_multiply(0.7) } else { Color32::TRANSPARENT })).clicked() {
        *filter = value;
    }
}

fn top_bar(app: &mut App, ui: &mut egui::Ui, library: &Arc<Library>, action: &mut Option<Action>) {
    egui::Panel::top("gallery-top").frame(egui::Frame::new().fill(style::PANEL).inner_margin(egui::Margin::symmetric(14, 8))).show(ui, |ui| {
        // Everything fits on one line, with words on the buttons, from about this width on; below it the
        // buttons get a line of their own, and below a smaller width they are icons only.
        let width = ui.available_width();
        let narrow = width < ONE_ROW_WIDTH;
        let labels = !narrow || width >= LABELS_WIDTH;
        ui.horizontal_wrapped(|ui| {
            ui.label(RichText::new("☁ Cloud Gallery").strong().size(17.0));
            ui.add_space(10.0);
            let g = &mut app.gallery;
            filter_chip(ui, &mut g.filter, Filter::All, "All");
            filter_chip(ui, &mut g.filter, Filter::Photos, "Photos");
            filter_chip(ui, &mut g.filter, Filter::Videos, "Videos");
            filter_chip(ui, &mut g.filter, Filter::Favorites, "♥ Favorites");
            if !library.albums.is_empty() {
                let current = match &g.filter {
                    Filter::Album(id) => library.albums.iter().find(|a| &a.id == id).map(|a| a.name.clone()),
                    _ => None,
                };
                let title = current.clone().unwrap_or_else(|| "Albums".into());
                ui.menu_button(RichText::new(format!("{title} ▾")).color(if current.is_some() { Color32::WHITE } else { style::DIM }), |ui| {
                    for album in &library.albums {
                        if ui.button(format!("{}  ({})", album.name, album.object_ids.len())).clicked() {
                            g.filter = Filter::Album(album.id.clone());
                            ui.close();
                        }
                    }
                });
            }
            if !library.people.is_empty() {
                let current = match &g.filter {
                    Filter::Person(name) => Some(name.clone()),
                    _ => None,
                };
                let title = current.clone().unwrap_or_else(|| "People".into());
                ui.menu_button(RichText::new(format!("{title} ▾")).color(if current.is_some() { Color32::WHITE } else { style::DIM }), |ui| {
                    for person in &library.people {
                        if ui.button(format!("{}  ({})", person.name, person.object_ids.len())).clicked() {
                            g.filter = Filter::Person(person.name.clone());
                            ui.close();
                        }
                    }
                });
            }
            ui.add(egui::TextEdit::singleline(&mut g.search).hint_text("Search").desired_width(120.0)).on_hover_text("Search names and albums");
            if !narrow {
                ui.add_space(8.0);
                controls(app, ui, action, labels);
            }
        });
        if narrow {
            ui.add_space(6.0);
            ui.horizontal(|ui| controls(app, ui, action, labels));
        }
    });
}

/// Below this width the buttons are on a second line.
const ONE_ROW_WIDTH: f32 = 1330.0;
/// Below this width (on the second line) the buttons show only icons.
const LABELS_WIDTH: f32 = 720.0;

/// Upload, Select and Refresh from the left, then sorting, thumbnail size and Settings at the right edge.
fn controls(app: &mut App, ui: &mut egui::Ui, action: &mut Option<Action>, labels: bool) {
    toolbar::primary(app, ui, action, labels);
    ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| toolbar::view(app, ui, action, labels));
}

/// The strip with what is selected and what can be done with it.
fn selection_bar(app: &mut App, ui: &mut egui::Ui) {
    if !app.gallery.selecting() {
        return;
    }
    let count = app.gallery.selected.len();
    let bytes: u64 = app.gallery.visible.iter().filter(|i| app.gallery.selected.contains(&i.id)).map(|i| i.object.plaintext_size).sum();
    let shown = app.gallery.visible.len();
    egui::Panel::top("gallery-selection")
        .frame(egui::Frame::new().fill(style::ACCENT.gamma_multiply(0.25)).inner_margin(egui::Margin::symmetric(14, 6)))
        .show(ui, |ui| {
            ui.horizontal(|ui| {
                if count == 0 {
                    ui.label(RichText::new("Click pictures to select them").strong());
                } else {
                    ui.label(RichText::new(format!("{count} selected  ·  {}", util::human_size(bytes))).strong());
                }
                if count < shown && ui.button(format!("Select all {shown}")).clicked() {
                    app.gallery.select_all();
                }
                if ui.button("Cancel").on_hover_text("Unselect everything (Esc)").clicked() {
                    app.gallery.clear_selection();
                }
                ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                    let label = if count == 1 { "⬇ Save 1 file…".to_owned() } else { format!("⬇ Save {count} files…") };
                    let busy = app.saving.is_some();
                    let button = ui.add_enabled(count > 0 && !busy, egui::Button::new(RichText::new(label).strong()).fill(style::ACCENT));
                    if button.on_hover_text("Choose a folder. Every copy is decrypted and checked; nothing already there is replaced.").clicked() {
                        app.save_selected();
                    }
                });
            });
        });
}

/// Ctrl+A selects everything shown, Esc unselects; neither while typing in the search box.
fn selection_keys(app: &mut App, ui: &egui::Ui) {
    if ui.ctx().egui_wants_keyboard_input() {
        return;
    }
    let (all, escape) = ui.input(|i| (i.modifiers.command && i.key_pressed(egui::Key::A), i.key_pressed(egui::Key::Escape)));
    if all {
        app.gallery.select_mode = true;
        app.gallery.select_all();
    } else if escape && app.gallery.selecting() {
        app.gallery.clear_selection();
    }
}

fn status_bar(app: &mut App, ui: &mut egui::Ui, library: &Arc<Library>, action: &mut Option<Action>) {
    egui::Panel::bottom("gallery-status").frame(egui::Frame::new().fill(style::PANEL).inner_margin(egui::Margin::symmetric(14, 5))).show(ui, |ui| {
        ui.horizontal(|ui| {
            let shown = app.gallery.visible.len();
            let total = library.items.len();
            let mut text = if shown == total { format!("{total} items") } else { format!("{shown} of {total} items") };
            text.push_str(&format!("  ·  catalog #{}", library.catalog_sequence));
            if let Some(title) = &app.settings.chat_title {
                text.push_str(&format!("  ·  {title}"));
            }
            ui.label(RichText::new(text).small().color(style::DIM));
            if let Some(wait) = app.telegram_wait_note(ui.ctx()) {
                ui.label(RichText::new(wait).small().color(egui::Color32::from_rgb(0xff, 0xc1, 0x4d)));
            }
            if library.unlisted > 0 {
                ui.label(
                    RichText::new(format!("{} newer upload(s) not yet in the catalog are included", library.unlisted))
                        .small()
                        .color(style::GOOD),
                );
            }
            if library.missing > 0 {
                ui.label(RichText::new(format!("{} item(s) could not be found", library.missing)).small().color(style::ERROR));
                if matches!(app.source, Some(crate::source::Source::Telegram { .. })) && ui.small_button("Search the whole chat").clicked() {
                    *action = Some(Action::DeepScan);
                }
            }
        });
    });
}

fn grid(app: &mut App, ui: &mut egui::Ui) {
    if app.gallery.visible.is_empty() {
        ui.centered_and_justified(|ui| {
            ui.label(RichText::new("Nothing matches").size(18.0).color(style::DIM));
        });
        return;
    }
    // Ctrl + mouse wheel (or a pinch on a touch pad) over the pictures makes them bigger or smaller.
    let zoom = ui.input(|i| i.zoom_delta());
    if zoom != 1.0 && ui.input(|i| i.pointer.hover_pos()).is_some_and(|p| ui.max_rect().contains(p)) {
        app.set_thumb_size(toolbar::zoomed(app.settings.thumb_size, zoom));
    }
    let target = app.settings.thumb_size;
    // The grid and, at the right edge, the strip with the fast-scroll handle.
    let panel = ui.available_rect_before_wrap();
    let track = Rect::from_min_max(pos2(panel.right() - TRACK_WIDTH, panel.top()), panel.right_bottom());
    let body = Rect::from_min_max(panel.min, pos2(track.left(), panel.bottom()));
    let mut body_ui = ui.new_child(egui::UiBuilder::new().id_salt("gallery-body").max_rect(body).layout(*ui.layout()));
    let width = body.width() - 6.0;
    app.gallery.layout(width, target);

    let visible = std::mem::take(&mut app.gallery.visible);
    let rows = std::mem::take(&mut app.gallery.rows);
    let (cell, total_height) = (app.gallery.cell, app.gallery.total_height);
    let reveal = app.gallery.reveal.take().and_then(|i| app.gallery.y_of_rows(&rows, i));

    // The handle: dragging it, clicking the strip or turning the wheel over it moves the grid.
    let max_scroll = (total_height - panel.height()).max(0.0);
    let mut handle_offset = None;
    let (mut hovering_track, mut dragging_track) = (false, false);
    if max_scroll > 1.0 {
        let strip = ui.interact(track, ui.scope_id().with("fast-scroll"), Sense::click_and_drag());
        hovering_track = strip.hovered() || strip.is_pointer_button_down_on();
        dragging_track = strip.is_pointer_button_down_on();
        if dragging_track && let Some(p) = strip.interact_pointer_pos() {
            let fraction = ((p.y - track.top() - HANDLE_HEIGHT / 2.0) / (track.height() - HANDLE_HEIGHT)).clamp(0.0, 1.0);
            handle_offset = Some(fraction * max_scroll);
        } else if strip.hovered() {
            let wheel = ui.input(|i| i.smooth_scroll_delta.y);
            if wheel != 0.0 {
                handle_offset = Some((app.gallery.last_offset - wheel).clamp(0.0, max_scroll));
            }
        }
    }
    let mut scroll = egui::ScrollArea::vertical().auto_shrink([false, false]).scroll_bar_visibility(egui::scroll_area::ScrollBarVisibility::AlwaysHidden);
    if let Some(y) = handle_offset.or(reveal.map(|y| (y - 60.0).max(0.0))) {
        scroll = scroll.vertical_scroll_offset(y);
    }
    let mut wanted: Vec<Arc<Item>> = Vec::new();
    // The first and last card drawn, to know what lies just beyond the screen.
    let mut drawn: Option<(usize, usize)> = None;
    let mut opened = None;
    // A click that changes the selection is applied once the list is back in the gallery.
    let mut select: Option<(usize, bool)> = None;
    let selecting = app.gallery.selecting();
    let modifiers = ui.input(|i| i.modifiers);
    let pointer = ui.input(|i| i.pointer.hover_pos());
    let shown = scroll.show_viewport(&mut body_ui, |ui, viewport| {
        ui.set_height(total_height);
        let origin = ui.min_rect().min;
        let painter = ui.painter().clone();
        for row in &rows {
            match row {
                Row::Header { y, label } => {
                    if *y + HEADER_HEIGHT < viewport.min.y || *y > viewport.max.y {
                        continue;
                    }
                    painter.text(
                        origin + vec2(4.0, *y + HEADER_HEIGHT - 12.0),
                        Align2::LEFT_BOTTOM,
                        label,
                        FontId::proportional(17.0),
                        Color32::from_rgb(0xe3, 0xe7, 0xee),
                    );
                }
                Row::Cells { y, start, end } => {
                    if *y + cell < viewport.min.y - cell || *y > viewport.max.y + cell {
                        continue;
                    }
                    for (column, index) in (*start..*end).enumerate() {
                        let rect = Rect::from_min_size(origin + vec2(column as f32 * (cell + GAP), *y), vec2(cell, cell));
                        if !ui.is_rect_visible(rect) {
                            continue;
                        }
                        let item = &visible[index];
                        drawn = Some(drawn.map_or((index, index), |(first, last)| (first.min(index), last.max(index))));
                        let cell_id = ui.scope_id().with(("cell", &item.id));
                        let response = ui.interact(rect, cell_id, Sense::click());
                        // The tick box shows while the pointer is over the card or while selecting.
                        let over = pointer.is_some_and(|p| rect.contains(p));
                        let show_tick = selecting || over;
                        let tick = show_tick.then(|| ui.interact(tick_rect(rect), cell_id.with("tick"), Sense::click()));
                        let selected = app.gallery.selected.contains(&item.id);
                        paint_cell(ui, &painter, app, item, rect, response.hovered(), selected, show_tick);
                        if app.thumb_needed(&item.id) {
                            wanted.push(Arc::clone(item));
                        }
                        if tick.as_ref().is_some_and(|t| t.clicked()) {
                            select = Some((index, modifiers.shift));
                        } else if response.clicked() {
                            if modifiers.shift {
                                select = Some((index, true));
                            } else if modifiers.command || selecting {
                                select = Some((index, false));
                            } else {
                                opened = Some(index);
                            }
                        }
                        let mut hover = format!("{}\n{}", item.name(), util::full_date(item.taken_ms()));
                        if let Some(note) = app.thumb_note(&item.id) {
                            hover.push_str("\n\n");
                            hover.push_str(&note);
                        }
                        response.on_hover_text(hover);
                    }
                }
            }
        }
    });
    // Pictures just beyond the screen are fetched in spare slots, except while the grid is racing past them.
    let racing = app.gallery.scroll_moved.is_some_and(|t| t.elapsed() < Duration::from_millis(250));
    let ahead: Vec<Arc<Item>> = match drawn {
        Some((first, last)) if !racing => crate::thumbs::read_ahead(&visible, first, last).into_iter().cloned().collect(),
        _ => Vec::new(),
    };
    app.gallery.visible = visible;
    app.gallery.rows = rows;
    let offset = shown.state.clamped_offset().y;
    if (offset - app.gallery.last_offset).abs() > 0.5 {
        app.gallery.last_offset = offset;
        app.gallery.scroll_moved = Some(Instant::now());
    }
    if max_scroll > 1.0 {
        fast_scroll_handle(app, ui, track, offset, max_scroll, hovering_track, dragging_track);
    }
    match select {
        Some((index, true)) => app.gallery.select_range(index),
        Some((index, false)) => app.gallery.toggle(index),
        None => {}
    }
    app.request_thumbs(ui.ctx(), &wanted, &ahead);
    if let Some(index) = opened {
        app.open_viewer(ui.ctx(), index);
    }
}

/// The handle at the right edge, as in the phone app: it shows where you are in the library, and
/// while it is dragged, hovered or the grid scrolls it names the month (and, while pointing at it,
/// marks where each year starts).
fn fast_scroll_handle(app: &App, ui: &mut egui::Ui, track: Rect, offset: f32, max_scroll: f32, hovering: bool, dragging: bool) {
    let ctx = ui.ctx().clone();
    let since_move = app.gallery.scroll_moved.map(|t| t.elapsed());
    let recent = since_move.is_some_and(|t| t < BUBBLE_LINGER);
    if let (true, Some(t)) = (recent && !hovering && !dragging, since_move) {
        ctx.request_repaint_after(BUBBLE_LINGER.saturating_sub(t) + Duration::from_millis(60));
    }
    let id = ui.scope_id().with("fast-scroll-fade");
    let active = ctx.animate_bool_with_time(id, hovering || dragging || recent, 0.15);
    let pointing = ctx.animate_bool_with_time(id.with("years"), hovering || dragging, 0.15);

    let travel = track.height() - HANDLE_HEIGHT;
    let fraction = (offset / max_scroll).clamp(0.0, 1.0);
    let top = track.top() + fraction * travel;
    let painter = ui.painter();

    // The handle: a thin line that widens into a grip when it is in use.
    let width = 4.0 + 10.0 * active;
    let handle = Rect::from_min_size(pos2(track.right() - 3.0 - width, top), vec2(width, HANDLE_HEIGHT));
    let colour = if dragging { style::ACCENT } else { style::DIM };
    painter.rect_filled(handle, width / 2.0, colour.gamma_multiply(0.4 + 0.6 * active));
    if active > 0.5 {
        for dy in [-4.0, 0.0, 4.0] {
            let y = handle.center().y + dy;
            painter.line_segment([pos2(handle.left() + 3.5, y), pos2(handle.right() - 3.5, y)], Stroke::new(1.5, Color32::from_rgba_unmultiplied(0x0e, 0x10, 0x14, (230.0 * active) as u8)));
        }
    }

    // Where each year starts, only while pointing at the strip.
    if pointing > 0.01 {
        let mut last_y = f32::NEG_INFINITY;
        let mut last_year = "";
        for (y, label) in &app.gallery.headers {
            let year = label.rsplit(' ').next().filter(|w| w.len() == 4 && w.bytes().all(|b| b.is_ascii_digit()));
            let Some(year) = year else { continue };
            if year == last_year {
                continue;
            }
            last_year = year;
            let at = track.top() + HANDLE_HEIGHT / 2.0 + (y / max_scroll).clamp(0.0, 1.0) * travel;
            // Not under the bubble, and not on top of another year.
            if (at - handle.center().y).abs() < 22.0 || at - last_y < 18.0 {
                continue;
            }
            last_y = at;
            painter.text(
                pos2(handle.left() - 10.0, at),
                Align2::RIGHT_CENTER,
                year,
                FontId::proportional(12.0),
                style::DIM.gamma_multiply(pointing),
            );
        }
    }

    // The month bubble.
    if active > 0.01
        && let Some(month) = app.gallery.month_at(offset)
    {
        let galley = painter.layout_no_wrap(month.to_owned(), FontId::proportional(15.0), Color32::from_rgb(0x14, 0x17, 0x1c).gamma_multiply(active));
        let size = galley.size() + vec2(28.0, 16.0);
        let right = handle.left() - 10.0;
        let y = (handle.center().y - size.y / 2.0).clamp(track.top() + 2.0, track.bottom() - size.y - 2.0);
        let bubble = Rect::from_min_size(pos2(right - size.x, y), size);
        painter.rect_filled(bubble.translate(vec2(0.0, 2.0)), 18.0, Color32::from_black_alpha((90.0 * active) as u8));
        painter.rect_filled(bubble, 18.0, Color32::from_rgb(0xe3, 0xe7, 0xee).gamma_multiply(active));
        painter.galley(bubble.min + vec2(14.0, 8.0), galley, Color32::BLACK);
    }
}

/// The round tick box in a card's top-left corner.
fn tick_rect(card: Rect) -> Rect {
    Rect::from_min_size(card.min + vec2(2.0, 2.0), vec2(32.0, 32.0))
}

#[allow(clippy::too_many_arguments)]
fn paint_cell(ui: &egui::Ui, painter: &egui::Painter, app: &mut App, item: &Arc<Item>, rect: Rect, hovered: bool, selected: bool, show_tick: bool) {
    let rounding = 8;
    painter.rect_filled(rect, rounding, style::CARD);
    let frame = app.frame;
    match app.thumbs.get_mut(&item.id) {
        Some(ThumbSlot::Ready { texture, last_used }) => {
            *last_used = frame;
            let [w, h] = texture.resolution();
            let (w, h) = (w as f32, h as f32);
            let uv = if w > h {
                let inset = (1.0 - h / w) / 2.0;
                Rect::from_min_max(pos2(inset, 0.0), pos2(1.0 - inset, 1.0))
            } else {
                let inset = (1.0 - w / h) / 2.0;
                Rect::from_min_max(pos2(0.0, inset), pos2(1.0, 1.0 - inset))
            };
            egui::Image::new((texture.id(), vec2(w, h))).uv(uv).corner_radius(rounding).paint_at(ui, rect);
        }
        Some(ThumbSlot::Missing { .. }) => {
            painter.text(rect.center(), Align2::CENTER_CENTER, "🖼", FontId::proportional(rect.width() * 0.3), style::DIM.gamma_multiply(0.5));
        }
        Some(ThumbSlot::Retry { .. }) => {
            painter.text(rect.center(), Align2::CENTER_CENTER, "⟳", FontId::proportional(rect.width() * 0.3), style::DIM.gamma_multiply(0.5));
        }
        Some(ThumbSlot::Generating { seen, .. }) => *seen = frame,
        Some(ThumbSlot::Loading { .. }) | None => {}
    }
    if selected {
        painter.rect_filled(rect, rounding, style::ACCENT.gamma_multiply(0.22));
        painter.rect_stroke(rect, rounding, Stroke::new(3.0, style::ACCENT), egui::StrokeKind::Inside);
    } else if hovered {
        painter.rect_stroke(rect, rounding, Stroke::new(2.0, style::ACCENT), egui::StrokeKind::Inside);
    }
    if show_tick {
        let centre = tick_rect(rect).center();
        if selected {
            painter.circle_filled(centre, 11.0, style::ACCENT);
            painter.text(centre, Align2::CENTER_CENTER, "✓", FontId::proportional(14.0), Color32::WHITE);
        } else {
            painter.circle_filled(centre, 11.0, Color32::from_black_alpha(110));
            painter.circle_stroke(centre, 11.0, Stroke::new(2.0, Color32::from_white_alpha(220)));
        }
    }
    if item.kind() == MediaKind::Video {
        let label = if item.object.metadata.duration_ms > 0 {
            format!("▶ {}", util::clock(item.object.metadata.duration_ms as f64 / 1000.0))
        } else {
            "▶".to_owned()
        };
        let galley = painter.layout_no_wrap(label, FontId::proportional(12.0), Color32::WHITE);
        let pill = Rect::from_min_size(rect.left_bottom() + vec2(6.0, -galley.size().y - 12.0), galley.size() + vec2(10.0, 6.0));
        painter.rect_filled(pill, 10, Color32::from_black_alpha(160));
        painter.galley(pill.min + vec2(5.0, 3.0), galley, Color32::WHITE);
    }
    if item.object.metadata.favorite {
        painter.text(rect.right_top() + vec2(-8.0, 6.0), Align2::RIGHT_TOP, "♥", FontId::proportional(16.0), style::FAVORITE);
    }
    if !item.listed {
        let galley = painter.layout_no_wrap("NEW".into(), FontId::proportional(10.5), Color32::BLACK);
        // Bottom right: the top-left corner holds the tick box and the bottom left the video length.
        let size = galley.size() + vec2(8.0, 4.0);
        let pill = Rect::from_min_size(rect.right_bottom() - size - vec2(6.0, 6.0), size);
        painter.rect_filled(pill, 8, style::GOOD);
        painter.galley(pill.min + vec2(4.0, 2.0), galley, Color32::BLACK);
    }
}

impl Gallery {
    fn y_of_rows(&self, rows: &[Row], index: usize) -> Option<f32> {
        rows.iter().find_map(|row| match row {
            Row::Cells { y, start, end } if (*start..*end).contains(&index) => Some(*y),
            _ => None,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn gallery_with_months() -> Gallery {
        Gallery {
            headers: vec![(0.0, "June 2026".into()), (300.0, "May 2026".into()), (900.0, "April 2026".into())],
            ..Gallery::default()
        }
    }

    #[test]
    fn the_bubble_names_the_month_at_the_top_of_the_screen() {
        let g = gallery_with_months();
        assert_eq!(g.month_at(0.0), Some("June 2026"));
        assert_eq!(g.month_at(200.0), Some("June 2026"));
        // A heading counts once it is within a few pixels of the top.
        assert_eq!(g.month_at(291.0), Some("June 2026"));
        assert_eq!(g.month_at(293.0), Some("May 2026"));
        assert_eq!(g.month_at(10_000.0), Some("April 2026"));
        assert_eq!(g.month_at(-50.0), Some("June 2026"), "rubber-banding above the top still names the first month");
    }

    #[test]
    fn an_empty_gallery_has_no_month() {
        assert_eq!(Gallery::default().month_at(0.0), None);
    }
}
