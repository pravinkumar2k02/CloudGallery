//! Plays a plain video file through the same player the viewer uses and saves frames as PNG.
//!
//! `cargo run -p cloudgallery-viewer --example video_probe -- <video> <out-dir>`

use cloudgallery_app::video::{PlayState, VideoPlayer};
use eframe::egui;
use ptg_core::object::FileSource;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

fn save(frame: &egui::ColorImage, path: &PathBuf) {
    let [w, h] = frame.resolution();
    let mut bytes = Vec::with_capacity(w * h * 3);
    for px in frame.pixels() {
        bytes.extend_from_slice(&[px.r(), px.g(), px.b()]);
    }
    image::save_buffer(path, &bytes, w as u32, h as u32, image::ColorType::Rgb8).expect("write png");
}

fn main() {
    let mut args = std::env::args().skip(1);
    let video = PathBuf::from(args.next().expect("video path"));
    let out = PathBuf::from(args.next().expect("output folder"));
    std::fs::create_dir_all(&out).expect("create output folder");
    let name = video.file_name().and_then(|n| n.to_str()).unwrap_or("video.mp4").to_string();
    let source = Arc::new(FileSource::open(&video).expect("open video"));
    let ctx = egui::Context::default();
    let created = Instant::now();
    let mut player = VideoPlayer::from_source(source, &name, &ctx).expect("start player");
    println!("player created in {} ms", created.elapsed().as_millis());

    let started = Instant::now();
    let mut frames = 0usize;
    let mut saved = 0usize;
    let mut last_state = String::new();
    let mut sought = false;
    while started.elapsed() < Duration::from_secs(8) {
        let state = format!("{:?}", player.state());
        if state != last_state {
            println!("{:>5} ms  state {state}  duration {:.2}s position {:.2}s", started.elapsed().as_millis(), player.duration(), player.position());
            last_state = state;
        }
        if let PlayState::Failed(message) = player.state() {
            println!("FAILED: {message}");
            std::process::exit(2);
        }
        if let Some(frame) = player.poll_frame() {
            frames += 1;
            if frames == 1 {
                println!("{:>5} ms  first frame {}x{}", started.elapsed().as_millis(), frame.resolution()[0], frame.resolution()[1]);
            }
            if saved < 6 && (frames == 1 || frames % 20 == 0) {
                save(&frame, &out.join(format!("frame-{saved}-t{:.2}.png", player.position())));
                saved += 1;
            }
        }
        if !sought && player.position() > 1.0 {
            sought = true;
            println!("{:>5} ms  seeking back to 0.2s", started.elapsed().as_millis());
            player.seek(0.2);
        }
        if player.state() == PlayState::Ended {
            println!("{:>5} ms  ended after {frames} frames", started.elapsed().as_millis());
            break;
        }
        std::thread::sleep(Duration::from_millis(8));
    }
    println!("total frames {frames}, saved {saved}");
}
