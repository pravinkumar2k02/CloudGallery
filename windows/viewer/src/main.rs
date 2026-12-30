#![cfg_attr(all(not(debug_assertions), windows), windows_subsystem = "windows")]

use cloudgallery_app::app::App;
use eframe::egui;

fn main() -> eframe::Result {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_title("Cloud Gallery")
            .with_inner_size([1100.0, 660.0])
            .with_min_inner_size([760.0, 520.0]),
        ..Default::default()
    };
    eframe::run_native("Cloud Gallery", options, Box::new(|cc| Ok(Box::new(App::new(cc)))))
}
