//! Writes sample pictures and a short H.264 video for building a demo vault.
//!
//! `cargo run -p cloudgallery-viewer --example make_demo_media -- <output dir>`
//!
//! Pictures are procedural so every one looks different; the video is encoded with the Windows
//! Media Foundation H.264 encoder, which every Windows 10/11 edition ships.

use image::{ImageEncoder, Rgb, RgbImage, codecs::jpeg::JpegEncoder};
use std::{fs, path::Path};
use windows::{
    Win32::Media::MediaFoundation::*,
    Win32::System::Com::{COINIT_MULTITHREADED, CoInitializeEx, CoUninitialize},
    core::{Result, w},
};

fn pattern(width: u32, height: u32, seed: u32) -> RgbImage {
    let (cx, cy) = (width as f32 * (0.3 + 0.1 * (seed % 5) as f32), height as f32 * 0.45);
    let radius = width.min(height) as f32 * 0.28;
    RgbImage::from_fn(width, height, |x, y| {
        let (fx, fy) = (x as f32 / width as f32, y as f32 / height as f32);
        let wave = ((fx * 9.0 + seed as f32).sin() + (fy * 7.0 - seed as f32 * 0.5).cos()) * 0.5;
        let mut rgb = [
            (255.0 * (0.25 + 0.5 * fx + 0.12 * wave)) as i32,
            (255.0 * (0.2 + 0.5 * fy + 0.1 * wave * (seed as f32).cos())) as i32,
            (255.0 * (0.5 + 0.4 * (1.0 - fx) * fy + 0.1 * wave)) as i32,
        ];
        let d = ((x as f32 - cx).powi(2) + (y as f32 - cy).powi(2)).sqrt();
        if d < radius {
            rgb = [250, (200 - seed as i32 * 12).clamp(60, 230), 60 + seed as i32 * 20];
        } else if d < radius + 4.0 {
            rgb = [255, 255, 255];
        }
        // A corner marker, so a flipped or rotated picture is obvious.
        if x < width / 12 && y < height / 12 {
            rgb = [255, 255, 255];
        }
        Rgb(rgb.map(|v| v.clamp(0, 255) as u8))
    })
}

fn write_jpeg(path: &Path, width: u32, height: u32, seed: u32, quality: u8) {
    let image = pattern(width, height, seed);
    let mut out = Vec::new();
    JpegEncoder::new_with_quality(&mut out, quality)
        .write_image(image.as_raw(), width, height, image::ExtendedColorType::Rgb8)
        .unwrap();
    fs::write(path, out).unwrap();
}

fn pack(high: u32, low: u32) -> u64 {
    (u64::from(high) << 32) | u64::from(low)
}

/// `rotation` is stored only as metadata in the track header, like a phone does for portrait videos;
/// setting it on the sink writer's input type would turn the pixels as well.
fn write_video(path: &Path, rotation: u32) -> Result<()> {
    const WIDTH: u32 = 640;
    const HEIGHT: u32 = 360;
    const FPS: u32 = 30;
    const FRAMES: u32 = 90;
    unsafe {
        MFStartup(MF_VERSION, MFSTARTUP_FULL)?;
        let wide: Vec<u16> = path.to_string_lossy().encode_utf16().chain([0]).collect();
        let writer = MFCreateSinkWriterFromURL(windows::core::PCWSTR(wide.as_ptr()), None, None)?;

        let output: IMFMediaType = MFCreateMediaType()?;
        output.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
        output.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_H264)?;
        output.SetUINT32(&MF_MT_AVG_BITRATE, 900_000)?;
        output.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)?;
        output.SetUINT64(&MF_MT_FRAME_SIZE, pack(WIDTH, HEIGHT))?;
        output.SetUINT64(&MF_MT_FRAME_RATE, pack(FPS, 1))?;
        output.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack(1, 1))?;
        if rotation != 0 {
            output.SetUINT32(&MF_MT_VIDEO_ROTATION, rotation)?;
        }
        let stream = writer.AddStream(&output)?;

        let input: IMFMediaType = MFCreateMediaType()?;
        input.SetGUID(&MF_MT_MAJOR_TYPE, &MFMediaType_Video)?;
        input.SetGUID(&MF_MT_SUBTYPE, &MFVideoFormat_RGB32)?;
        input.SetUINT32(&MF_MT_INTERLACE_MODE, MFVideoInterlace_Progressive.0 as u32)?;
        input.SetUINT64(&MF_MT_FRAME_SIZE, pack(WIDTH, HEIGHT))?;
        input.SetUINT64(&MF_MT_FRAME_RATE, pack(FPS, 1))?;
        input.SetUINT64(&MF_MT_PIXEL_ASPECT_RATIO, pack(1, 1))?;
        input.SetUINT32(&MF_MT_DEFAULT_STRIDE, WIDTH * 4)?;
        writer.SetInputMediaType(stream, &input, None)?;
        writer.BeginWriting()?;

        let duration = 10_000_000i64 / i64::from(FPS);
        for frame in 0..FRAMES {
            let t = frame as f32 / FRAMES as f32;
            let mut bytes = vec![0u8; (WIDTH * HEIGHT * 4) as usize];
            // The background hue sweeps from red through green to blue; a white square crosses the
            // picture from left to right, so any frame identifies its position in time.
            let (r, g, b) = hsv(t * 240.0, 0.75, 0.9);
            let square_x = (t * (WIDTH - 80) as f32) as u32;
            for y in 0..HEIGHT {
                for x in 0..WIDTH {
                    let in_square = (square_x..square_x + 80).contains(&x) && (40..120).contains(&y);
                    let marker = x < 40 && y < 40;
                    let (pr, pg, pb) = if in_square || marker { (255, 255, 255) } else { (r, g, b) };
                    let at = ((y * WIDTH + x) * 4) as usize;
                    bytes[at..at + 4].copy_from_slice(&[pb, pg, pr, 255]);
                }
            }
            let buffer = MFCreateMemoryBuffer(bytes.len() as u32)?;
            let mut target = std::ptr::null_mut();
            buffer.Lock(&mut target, None, None)?;
            std::ptr::copy_nonoverlapping(bytes.as_ptr(), target, bytes.len());
            buffer.Unlock()?;
            buffer.SetCurrentLength(bytes.len() as u32)?;
            let sample = MFCreateSample()?;
            sample.AddBuffer(&buffer)?;
            sample.SetSampleTime(i64::from(frame) * duration)?;
            sample.SetSampleDuration(duration)?;
            writer.WriteSample(stream, &sample)?;
        }
        writer.Finalize()?;
        MFShutdown()?;
    }
    Ok(())
}

fn hsv(h: f32, s: f32, v: f32) -> (u8, u8, u8) {
    let c = v * s;
    let x = c * (1.0 - ((h / 60.0) % 2.0 - 1.0).abs());
    let m = v - c;
    let (r, g, b) = match (h / 60.0) as u32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    (((r + m) * 255.0) as u8, ((g + m) * 255.0) as u8, ((b + m) * 255.0) as u8)
}

fn main() {
    let out = std::env::args().nth(1).expect("usage: make_demo_media <output dir>");
    let out = Path::new(&out);
    fs::create_dir_all(out).unwrap();
    let sizes = [(1600, 1066), (1066, 1600), (1200, 1200), (3000, 800), (800, 600), (1920, 1080), (1280, 960), (1000, 1500)];
    for (i, (w, h)) in sizes.iter().enumerate() {
        write_jpeg(&out.join(format!("photo{}.jpg", i + 1)), *w, *h, i as u32 + 1, 88);
    }
    let png = pattern(640, 480, 9);
    png.save(out.join("graphic.png")).unwrap();
    unsafe { CoInitializeEx(None, COINIT_MULTITHREADED).ok().unwrap() };
    write_video(&out.join("clip.mp4"), 0).expect("video encoding failed");
    for angle in [90, 180, 270] {
        write_video(&out.join(format!("clip_rot{angle}.mp4")), angle).expect("rotated video encoding failed");
    }
    unsafe { CoUninitialize() };
    println!("wrote sample media to {}", out.display());
}

#[allow(dead_code)]
fn _unused() {
    let _ = w!("");
}
