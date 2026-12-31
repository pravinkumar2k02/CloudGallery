#![cfg_attr(all(not(debug_assertions), windows), windows_subsystem = "windows")]

use cloudgallery_app::app::App;
use eframe::egui;

/// The logo, for the window's title bar and the taskbar.
fn window_icon() -> egui::IconData {
    let decoded = image::load_from_memory(include_bytes!("../assets/icon-256.png")).map(|picture| picture.into_rgba8());
    match decoded {
        Ok(picture) => {
            let (width, height) = picture.dimensions();
            egui::IconData { rgba: picture.into_raw(), width, height }
        }
        Err(_) => egui::IconData::default(),
    }
}

fn main() -> eframe::Result {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("Cloud Gallery")
            .with_icon(window_icon())
            .with_inner_size([1100.0, 660.0])
            .with_min_inner_size([760.0, 520.0]),
        ..Default::default()
    };
    eframe::run_native("Cloud Gallery", options, Box::new(|cc| Ok(Box::new(App::new(cc)))))
}
