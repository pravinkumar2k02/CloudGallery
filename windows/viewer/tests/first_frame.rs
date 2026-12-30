//! A still picture taken from a video without sound or a window, for gallery cards the phone made
//! no preview for. Uses the clips from `examples/make_demo_media.rs`; skipped when they are absent.

use cloudgallery_app::video::{FrameError, RandomRead, first_frame};
use eframe::egui::ColorImage;
use ptg_core::object::FileSource;
use std::{
    path::{Path, PathBuf},
    sync::Arc,
};

fn clip(name: &str) -> Option<PathBuf> {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..").join("target").join("demo-media").join(name);
    path.is_file().then_some(path)
}

fn source(path: &Path) -> Arc<dyn RandomRead> {
    Arc::new(FileSource::open(path).unwrap())
}

/// Spread of the brightness over the picture: a black or flat frame scores near zero.
fn contrast(image: &ColorImage) -> f32 {
    let values: Vec<f32> = image.pixels().iter().map(|p| (f32::from(p.r()) + f32::from(p.g()) + f32::from(p.b())) / 3.0).collect();
    let mean = values.iter().sum::<f32>() / values.len() as f32;
    (values.iter().map(|v| (v - mean).powi(2)).sum::<f32>() / values.len() as f32).sqrt()
}

#[test]
fn a_clip_gives_an_upright_picture_with_something_in_it() {
    let Some(path) = clip("clip.mp4") else {
        eprintln!("demo clips not built (run make_demo_media); skipping");
        return;
    };
    let frame = first_frame(source(&path), "clip.mp4").expect("a picture from the clip");
    assert_eq!(frame.resolution(), [640, 360]);
    assert!(contrast(&frame) > 5.0, "the picture is not blank: {}", contrast(&frame));
}

#[test]
fn a_phone_rotated_clip_comes_out_upright() {
    let Some(path) = clip("clip_rot90.mp4") else { return };
    let frame = first_frame(source(&path), "clip_rot90.mp4").expect("a picture from the rotated clip");
    assert_eq!(frame.resolution(), [360, 640], "turned the way the phone held it");
}

#[test]
fn something_that_is_not_a_video_is_reported_as_unsupported_not_unreadable() {
    let dir = std::env::temp_dir().join(format!("cg-junk-video-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let path = dir.join("junk.mp4");
    std::fs::write(&path, vec![0x5Au8; 200_000]).unwrap();
    match first_frame(source(&path), "junk.mp4") {
        Err(FrameError::Unsupported(reason)) => assert!(!reason.is_empty()),
        Err(FrameError::Unreadable(reason)) => panic!("a readable junk file must not be retried: {reason}"),
        Ok(_) => panic!("junk is not a video"),
    }
    let _ = std::fs::remove_dir_all(dir);
}
